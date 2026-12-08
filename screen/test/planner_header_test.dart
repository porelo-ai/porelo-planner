import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/planning.dart';
import 'package:porelo_planning/src/planning_machines.dart';

import 'support/fake_planning.dart';
import 'support/machine_host.dart';
import 'support/story_work_support.dart';

final _laptop = machineOf('m1', 'Laptop', host: 'laptop');
final _build = machineOf('m2', 'Build box', host: 'buildbox');
final _plain = machineOf('m3', 'Phone');

Map<String, dynamic> _board() => {
  'states': [
    {'name': 'Ready', 'kind': 'WAITING'},
    {'name': 'Done', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'Work',
      'states': ['Ready', 'Done'],
    },
  ],
  'stories': <Map<String, dynamic>>[],
  'revision': 'r1',
};

Future<MachineHost> _show(
  WidgetTester tester,
  List<PlanningProjectEntry>? projects, {
  List<BlockMachine>? machines,
  Size size = const Size(1280, 800),
}) async {
  tester.view
    ..physicalSize = size
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final source = MockPlanningSource()
    ..boards['checkout'] = _board()
    ..boards['other'] = _board();
  final boards = PlanningBoards(
    FakePlanningClient([
      PlanningProvider(name: 'local', connected: true, projects: ['checkout', 'other'], source: source),
    ]),
  );
  addTearDown(() async {
    boards.dispose();
    await source.end();
  });
  final host = MachineHost(machine: _laptop, machines: machines ?? [_laptop, _build], projects: projects);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: planningView(boards: boards, host: host),
      ),
    ),
  );
  await settle(tester);
  return host;
}

PlanningProjectEntry _open(String name, int count) =>
    PlanningProjectEntry(name: name, state: PlanningProjectState.open, needsYou: count);

final _elsewhere = PlanningProjectEntry(name: 'far', state: PlanningProjectState.elsewhere, host: 'buildbox');

Future<void> _openMenu(WidgetTester tester) async {
  await tester.tap(find.byKey(const Key('planning-project')));
  await settle(tester);
}

void main() {
  // Harm: the switcher offers a project of another machine's planner, which this planner does not plan.
  testWidgets('the header names the machine and lists the projects of its planner alone with their counts', (
    tester,
  ) async {
    await _show(tester, [_open('checkout', 3), _open('other', 0)]);

    expect(
      tester.widget<Text>(find.byKey(const Key('planning-machine'))).data,
      'Laptop',
      reason: 'the machine is named',
    );
    expect(find.byKey(const Key('planning-project-count')), findsOneWidget, reason: 'the shown project has its count');
    expect(find.text('3'), findsOneWidget, reason: 'the count is the planner\'s Needs-you count of the shown project');
    await _openMenu(tester);
    expect(find.byKey(const Key('planning-project-item checkout')), findsOneWidget);
    expect(find.byKey(const Key('planning-project-item other')), findsOneWidget);
    expect(find.text('Needs you: 3'), findsOneWidget, reason: 'each project says what needs the person');
    expect(find.text('Needs you: 0'), findsOneWidget, reason: 'a count of none is shown, not left out');
    expect(find.byKey(const Key('planning-project-item far')), findsNothing, reason: 'no other machine\'s project');
  });

  // Harm: a project of another machine stands in the switcher as if this planner plans it, or leads nowhere.
  testWidgets('a project another host plans says which and leads to that machine', (tester) async {
    final host = await _show(tester, [_open('checkout', 1), _elsewhere]);

    await _openMenu(tester);
    expect(find.text('Planned on buildbox'), findsOneWidget, reason: 'the host that plans it is named');
    expect(find.text('Open on Build box'), findsOneWidget, reason: 'the machine of the window it leads to is named');
    await tester.tap(find.byKey(const Key('planning-project-item far')));
    await settle(tester);

    expect(host.led, [(_build, 'far')], reason: 'it leads to the machine that plans it, with the project');
    expect(host.history, isEmpty, reason: 'this machine\'s place does not move to a project it does not plan');
  });

  // Harm: a host without a machine in the window is shown as a link that leads nowhere.
  testWidgets('a project planned by a host no machine of the window carries names the host and leads nowhere', (
    tester,
  ) async {
    final host = await _show(tester, [_open('checkout', 1), _elsewhere], machines: [_laptop, _plain]);

    await _openMenu(tester);
    expect(find.text('Planned on buildbox, a machine this window does not know'), findsOneWidget);
    await tester.tap(find.byKey(const Key('planning-project-item far')), warnIfMissed: false);
    await settle(tester);

    expect(host.led, isEmpty, reason: 'there is no machine to lead to');
  });

  // Harm: a project whose host is not known is offered as one that can be opened.
  testWidgets('a project whose host is not known yet cannot be chosen', (tester) async {
    final host = await _show(tester, [
      _open('checkout', 1),
      PlanningProjectEntry(name: 'later', state: PlanningProjectState.unknown),
    ]);

    await _openMenu(tester);
    expect(find.text('Host not known yet'), findsOneWidget);
    await tester.tap(find.byKey(const Key('planning-project-item later')), warnIfMissed: false);
    await settle(tester);

    expect(host.led, isEmpty);
    expect(host.history, isEmpty);
  });

  // Harm: a planner that does not answer is shown as one that plans nothing.
  testWidgets('a machine whose planner does not answer is unknown, and offers no project to choose', (tester) async {
    await _show(tester, null);

    expect(find.byKey(const Key('planning-planner-unknown')), findsOneWidget);
    expect(find.textContaining('does not answer'), findsOneWidget);
    expect(find.byKey(const Key('planning-project')), findsNothing, reason: 'no switcher over a list nobody gave');
    expect(find.byKey(const Key('planning-no-projects')), findsNothing, reason: 'unknown is not an empty list');
  });

  testWidgets('the list follows the planner\'s changes', (tester) async {
    final host = await _show(tester, [_open('checkout', 1), _open('other', 0)]);

    host.list([_open('checkout', 0), _open('other', 4)]);
    await settle(tester);
    await _openMenu(tester);

    expect(find.text('Needs you: 4'), findsOneWidget, reason: 'a raised count shows without reading anything again');
  });

  // Harm: choosing another project of this planner does not show its board.
  testWidgets('choosing a project of the planner shows its board', (tester) async {
    await _show(tester, [_open('checkout', 1), _open('other', 0)]);

    await _openMenu(tester);
    await tester.tap(find.byKey(const Key('planning-project-item other')));
    await settle(tester);

    expect(
      find.descendant(of: find.byKey(const Key('planning-project')), matching: find.text('other')),
      findsOneWidget,
      reason: 'the header shows the project chosen',
    );
  });

  // Harm: at phone width the header clips its words or overflows its row.
  for (final width in [560.0, 390.0]) {
    testWidgets('at $width wide the header with a long machine and project name does not overflow', (tester) async {
      await _show(
        tester,
        [_open('checkout', 12), _elsewhere],
        machines: [
          machineOf('m1', 'A laptop with a very long name indeed', host: 'laptop'),
          _build,
        ],
        size: Size(width, 800),
      );

      expect(tester.takeException(), isNull, reason: 'nothing overflows');
      await _openMenu(tester);
      expect(tester.takeException(), isNull, reason: 'the menu does not overflow either');
    });
  }
}

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/shared/planning_machines.dart';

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

late MachinePlans _boards;
late MockPlanningSource _source;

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
  final plans = MachinePlans(
    FakePlanningClient([
      PlanningProvider(
        name: 'local',
        connected: true,
        projects: ['checkout', 'other'],
        tracker: source,
        planner: source,
      ),
    ]),
  );
  _boards = plans;
  _source = source;
  addTearDown(() async {
    plans.dispose();
    await source.end();
  });
  final host = MachineHost(machine: _laptop, machines: machines ?? [_laptop, _build], projects: projects);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: planningView(plans: plans, host: host),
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
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-project-count'))).data,
      '0',
      reason: 'the shown board has no items asking the person, whatever the list counted for it',
    );
    await _openMenu(tester);
    expect(find.byKey(const Key('planning-project-item checkout')), findsOneWidget);
    expect(find.byKey(const Key('planning-project-item other')), findsOneWidget);
    expect(
      find.text('Needs you: 0'),
      findsNWidgets(2),
      reason: 'the board supplies its count and the list the hidden one',
    );
    expect(find.byKey(const Key('planning-project-item far')), findsNothing, reason: 'no other machine\'s project');
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-project-item-count checkout'))).data,
      '0',
      reason: 'each project\'s own count stands beside its name',
    );
  });

  // Harm: a project whose count is unknown shows a count of its own, as if none needed the person.
  testWidgets('a project planned elsewhere has no count beside its name', (tester) async {
    await _show(tester, [_open('checkout', 1), _elsewhere]);
    await _openMenu(tester);

    expect(find.byKey(const Key('planning-project-item-count checkout')), findsOneWidget, reason: 'planned here');
    expect(find.byKey(const Key('planning-project-item-count far')), findsNothing, reason: 'its count is unknown');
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

  // Harm: one project listed without a repository turns the whole list into a planner that does not answer, or is
  // offered as one that can be opened.
  testWidgets('a project listed without a repository says it needs one and cannot be chosen', (tester) async {
    final host = await _show(tester, [
      _open('checkout', 1),
      PlanningProjectEntry.fromJson({'name': 'default', 'state': 'noRepository'}),
    ]);

    await _openMenu(tester);
    expect(find.text('Needs a repository'), findsOneWidget);
    await tester.tap(find.byKey(const Key('planning-project-item default')), warnIfMissed: false);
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

  // Harm: one row the contract allows without a count turns the whole list into a planner that does not answer.
  test('reads every row the planner may answer, a count only where its board is read', () {
    final rows = [
      {'name': 'a', 'state': 'open', 'needsYou': 2},
      {'name': 'b', 'state': 'open'},
      {'name': 'c', 'state': 'opening'},
      {'name': 'd', 'state': 'unreadable'},
      {'name': 'e', 'state': 'vaultLocked'},
      {'name': 'f', 'state': 'elsewhere', 'host': 'buildbox'},
      {'name': 'g', 'state': 'unknown'},
    ];

    final entries = [for (final row in rows) PlanningProjectEntry.fromJson(row)];

    expect(entries.map((entry) => entry.needsYou), [2, null, null, null, null, null, null], reason: 'as listed');
    expect(
      () => PlanningProjectEntry.fromJson({'name': 'h', 'state': 'elsewhere', 'host': 'x', 'needsYou': 1}),
      throwsArgumentError,
      reason: 'a project planned elsewhere has no count of this planner',
    );
  });

  // Harm: a missing count reads as none needing the person.
  testWidgets('a project without a count says it is not known yet, never 0', (tester) async {
    await _show(tester, [
      PlanningProjectEntry.fromJson({'name': 'checkout', 'state': 'opening'}),
      PlanningProjectEntry.fromJson({'name': 'other', 'state': 'vaultLocked'}),
    ]);

    expect(find.byKey(const Key('planning-project-count')), findsNothing, reason: 'no number for the shown project');
    await _openMenu(tester);

    expect(find.text('Opening, needs you: not known yet'), findsOneWidget, reason: 'said in words');
    expect(find.text('Porelo-Vault locked, needs you: not known yet'), findsOneWidget, reason: 'said in words');
    expect(find.textContaining('needs you: 0'), findsNothing, reason: 'unknown is not none');
  });

  // Harm: a screen reader says "1 need you".
  testWidgets('a count of one is read as needing the person in the singular', (tester) async {
    await _show(tester, [_open('checkout', 1), _open('other', 5)]);
    _source.push('checkout', {
      ..._board(),
      'stories': [
        {
          'id': 'S1',
          'state': 'Ready',
          'issues': [
            {'id': 'I1', 'state': 'Ready', 'needsYou': true},
          ],
        },
      ],
    });
    await settle(tester);
    await _openMenu(tester);

    Finder labelled(String label) =>
        find.byWidgetPredicate((widget) => widget is Text && widget.semanticsLabel == label);
    expect(labelled('1 needs you'), findsWidgets, reason: 'one needs');
    expect(labelled('5 need you'), findsWidgets, reason: 'five need');
  });

  // Harm: the host with the name of this computer leads to this computer itself.
  testWidgets('a project leads to another machine, never to this one that carries the same host name', (tester) async {
    final here = BlockMachine(
      id: 'm1',
      name: 'Laptop',
      kind: 'local',
      isThisComputer: true,
      current: true,
      watched: true,
      reached: true,
      reach: '',
      host: 'buildbox',
    );
    final host = await _show(tester, [_open('checkout', 1), _elsewhere], machines: [here, _build]);

    await _openMenu(tester);
    await tester.tap(find.byKey(const Key('planning-project-item far')));
    await settle(tester);

    expect(host.led, [(_build, 'far')], reason: 'the machine of that name, not this computer');
  });

  // Harm: leading to another machine drops a move the planner has not taken yet without asking.
  testWidgets('leading to another machine asks first while a move is being sent, and Stay leads nowhere', (
    tester,
  ) async {
    final host = await _show(tester, [_open('checkout', 1), _elsewhere]);
    _source.boards['checkout']!['stories'] = [
      {'id': 'StoryOne', 'title': 'A story', 'state': 'Ready', 'issues': <Map<String, dynamic>>[]},
    ];
    _source.push('checkout', _source.boards['checkout']!);
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    _source.moveGate = Completer<void>();
    final moving = _boards.boards.selected!.move('StoryOne', 'Done');
    await settle(tester);
    expect(_boards.boards.selected!.sendsMoves, isTrue, reason: 'the planner has not answered the move');

    await _openMenu(tester);
    await tester.tap(find.byKey(const Key('planning-project-item far')));
    await settle(tester);
    expect(find.byType(AlertDialog), findsOneWidget, reason: 'the person is asked');
    await tester.tap(find.byKey(const Key('planning-stay')));
    await settle(tester);
    expect(host.led, isEmpty, reason: 'Keep editing leads nowhere');

    _source.moveGate!.complete();
    await moving;
    await settle(tester);
    await _openMenu(tester);
    await tester.tap(find.byKey(const Key('planning-project-item far')));
    await settle(tester);
    expect(find.byType(AlertDialog), findsNothing, reason: 'a move the planner queued asks nothing');
    expect(host.led, [(_build, 'far')], reason: 'it leads there');
  });

  // Harm: a project this planner lists but the window shows no board of is offered, and choosing it changes nothing.
  testWidgets('a listed project no board can show is not offered as a choice', (tester) async {
    await _show(tester, [_open('checkout', 1), _open('ghost', 0)]);

    await _openMenu(tester);
    await tester.tap(find.byKey(const Key('planning-project-item ghost')), warnIfMissed: false);
    await settle(tester);

    expect(find.text('No board of it is shown in this window'), findsOneWidget, reason: 'said in words');
    expect(
      find.descendant(of: find.byKey(const Key('planning-project')), matching: find.text('checkout')),
      findsOneWidget,
      reason: 'the choice did nothing, and says so above',
    );
  });

  // Harm: where the header is not shown the person cannot switch projects at all.
  testWidgets('a host that gives no machine view keeps the project choice', (tester) async {
    tester.view
      ..physicalSize = const Size(1280, 800)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..boards['other'] = _board();
    final plans = MachinePlans(
      FakePlanningClient([
        PlanningProvider(
          name: 'local',
          connected: true,
          projects: ['checkout', 'other'],
          tracker: source,
          planner: source,
        ),
      ]),
    );
    addTearDown(() async {
      plans.dispose();
      await source.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: planningView(plans: plans, host: TestHost()),
        ),
      ),
    );
    await settle(tester);

    expect(find.byKey(const Key('planning-planner-unknown')), findsNothing, reason: 'no header, no false unknown');
    await tester.tap(find.byKey(const Key('planning-project')));
    await settle(tester);
    await tester.tap(find.text('other').last);
    await settle(tester);

    expect(plans.boards.selected?.project, 'other', reason: 'the choice switches the board');
  });

  // Harm: while the window lists no machine that is this computer there is no way to switch projects.
  testWidgets('a machine view without a machine for this computer keeps the project choice', (tester) async {
    tester.view
      ..physicalSize = const Size(1280, 800)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..boards['other'] = _board();
    final plans = MachinePlans(
      FakePlanningClient([
        PlanningProvider(
          name: 'local',
          connected: true,
          projects: ['checkout', 'other'],
          tracker: source,
          planner: source,
        ),
      ]),
    );
    addTearDown(() async {
      plans.dispose();
      await source.end();
    });
    final host = MachineHost(machine: null, machines: [_build], projects: [_open('checkout', 1), _open('other', 0)]);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: planningView(plans: plans, host: host),
        ),
      ),
    );
    await settle(tester);

    expect(find.byKey(const Key('planning-project')), findsOneWidget, reason: 'the old choice stands');
  });

  // Harm: with no board to show the header is gone, so a machine out of reach never reads as unknown.
  testWidgets('the header stands where no board is shown', (tester) async {
    tester.view
      ..physicalSize = const Size(1280, 800)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final plans = MachinePlans(FakePlanningClient([]));
    addTearDown(plans.dispose);
    final host = MachineHost(machine: _laptop, machines: [_laptop], projects: null);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: planningView(plans: plans, host: host),
        ),
      ),
    );
    await settle(tester);

    expect(find.byKey(const Key('planning-planner-unknown')), findsOneWidget, reason: 'unknown, said above');
    expect(find.text('Laptop'), findsOneWidget, reason: 'the machine is named');
  });

  // Harm: a story's page carries no word on which machine's planner it is from.
  testWidgets('the header stands over a story\'s page too', (tester) async {
    final host = await _show(tester, [_open('checkout', 1)]);
    expect(find.byKey(const Key('planning-summary stories')), findsOneWidget, reason: 'the board is shown first');
    host.go(const BoardPlace(project: 'checkout', source: 'local', story: 'S1'));
    await settle(tester);

    expect(find.byKey(const Key('planning-summary stories')), findsNothing, reason: 'the board is left');
    expect(find.byKey(const Key('planning-header')), findsOneWidget, reason: 'over the story');
  });
}

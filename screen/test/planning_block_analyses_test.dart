import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_service.dart';
import 'package:porelo_planning/src/board/board_place.dart';
import 'package:porelo_planning/src/plans/plans_place.dart';

import 'support/both_blocks.dart';
import 'support/own_planner.dart';

BlockMachine _machine(String id, {bool here = false, String? name}) => BlockMachine(
  id: id,
  name: name ?? '$id by name',
  kind: here ? 'local' : 'host',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
  projects: const [BlockProject('demo'), BlockProject('other')],
);

Map<String, Object?> _analysis(String id, {String standing = 'RUNNING', String task = 'task-1', String? plan}) => {
  'analysis': id,
  'stories': ['ST1'],
  'standing': standing,
  // The planner writes its host's own name, which is no name of the window's.
  'tasks': [
    {'machine': 'a-host', 'project': 'demo', 'name': task},
  ],
  'plan': ?plan,
};

Map<String, Object?> _project(String name, List<Map<String, Object?>> analyses) => {
  'name': name,
  'state': 'open',
  'needsYou': 0,
  'analyses': analyses,
};

Future<void> _until(bool Function() done, String what) async {
  for (var wait = 0; wait < 200; wait++) {
    if (done()) return;
    await Future<void>.delayed(const Duration(milliseconds: 25));
  }
  fail('$what did not come within 5 s');
}

/// The bar the window draws the link in, of which the link asks nothing.
class _Context extends Fake implements BuildContext {}

/// The planners of this computer and of the machine `far`, each listing the projects set for it.
class _Window {
  _Window(this.host, this.block, this.listed);

  final FakeBlockHost host;
  final BothBlocks block;
  final Map<String, List<Map<String, Object?>>> listed;

  List<BlockEntry> rowsOf(String machine) => [
    for (final entry in block.entries(machine).value)
      if (entry.id.startsWith('analysis')) entry,
  ];

  WidgetBuilder? linkOf(String machine, String task) =>
      block.decorate(BlockTask(machine: machine, project: 'demo', name: task))[BlockSlot.terminalBar];
}

Future<_Window> _opened(Map<String, List<Map<String, Object?>>> listed, {String? far}) async {
  HttpOverrides.global = null;
  final planners = <String, OwnPlanner>{
    for (final machine in listed.keys)
      machine: await OwnPlanner.start(
        (method, path, _) => (
          HttpStatus.ok,
          jsonEncode(path == '/projects' ? listed[machine] : {'revision': 'r1', 'stories': <Object>[]}),
        ),
      ),
  };
  final host = FakeBlockHost()
    ..limitsAsked = Future.value()
    ..machines.value = [_machine('here', here: true), _machine('far', name: far)];
  LocalPlanner planner(String machine) {
    final place = PlannerPlace()..serve(planners[machine]);
    final made = LocalPlanner(
      service: PlannerService(run: UserService(UserService.missing).run, osRelease: () async => null),
      packagesChangedAt: () async => null,
      connect: place.connect,
      listPeriod: const Duration(milliseconds: 30),
      wait: const Duration(seconds: 5),
      poll: const Duration(milliseconds: 20),
      follow: const Duration(milliseconds: 40),
    );
    unawaited(made.reach());
    return made;
  }

  final clients = {
    for (final machine in ['here', 'far']) machine: planner(machine),
  };
  final block = BothBlocks(host, client: clients['here'], othersOf: (machine) => clients[machine]!);
  addTearDown(() async {
    block.dispose();
    for (final client in clients.values) {
      client.dispose();
    }
    host.dispose();
    for (final planner in planners.values) {
      await planner.server.close(force: true);
    }
  });
  return _Window(host, block, listed);
}

void main() {
  // Harm: an analysis of a project whose board nobody opened runs on, or waits for an answer, and nobody sees it.
  test('the menu names an analysis of a project whose board is not shown, and how it stands', () async {
    final window = await _opened({
      'here': [
        _project('demo', const []),
        _project('other', [_analysis('a1')]),
      ],
    });
    await _until(() => window.rowsOf('here').isNotEmpty, 'the row of the analysis');
    final row = window.rowsOf('here').single;
    expect(row.parent, 'board');
    expect(BoardPlace.of(row.place).project, 'other');
    expect(BoardPlace.of(row.place).analysis, 'a1');

    // Harm: the row says running while the analysis waits for the person.
    window.listed['here'] = [
      _project('demo', const []),
      _project('other', [_analysis('a1', standing: 'QUESTION')]),
    ];
    await _until(() => window.rowsOf('here').single.badge != row.badge, 'the other word');
  });

  // Harm: the menu leads to an analysis that is over.
  test('an analysis accepted or ended leaves the menu, and its task the link', () async {
    final window = await _opened({
      'here': [
        _project('demo', [_analysis('a1'), _analysis('a2', task: 'task-2')]),
      ],
    });
    await _until(() => window.rowsOf('here').length == 2, 'both rows');
    expect(window.linkOf('here', 'task-1'), isNotNull);
    var told = 0;
    window.block.tasks.addListener(() => told++);

    window.listed['here'] = [
      _project('demo', [_analysis('a2', task: 'task-2')]),
    ];
    await _until(() => window.rowsOf('here').length == 1, 'the row gone');
    expect(BoardPlace.of(window.rowsOf('here').single.place).analysis, 'a2');
    expect(window.linkOf('here', 'task-1'), isNull);
    expect(told, greaterThan(0), reason: 'the window draws the bar anew');
  });

  // Harm: the person answers in the wrong analysis, that of another machine.
  test('a task of another machine with the same project and name leads to no analysis but its own', () async {
    final window = await _opened({
      'here': [_project('demo', const [])],
      'far': [
        _project('demo', [_analysis('a1')]),
      ],
    });
    await _until(() => window.rowsOf('far').isNotEmpty, 'the row of the other machine');
    expect(window.rowsOf('here'), isEmpty);
    expect(window.linkOf('here', 'task-1'), isNull);
    expect(window.linkOf('far', 'task-9'), isNull, reason: 'a task of no analysis');

    (window.linkOf('far', 'task-1')!(_Context()) as TextButton).onPressed!();
    expect(window.host.place!.machine, 'far');
    expect(BoardPlace.of(window.host.place!.place).analysis, 'a1');
  });

  // Harm: the same, where the other machine is called what this computer's planner is called.
  test("a machine named as this computer's planner shows its own analyses", () async {
    final window = await _opened({
      'here': [
        _project('demo', [_analysis('a1')]),
      ],
      'far': [
        _project('demo', [_analysis('a2')]),
      ],
    }, far: LocalPlanner.name);
    await _until(() => window.rowsOf('here').isNotEmpty && window.rowsOf('far').isNotEmpty, 'the rows of both');
    expect(BoardPlace.of(window.rowsOf('far').single.place).analysis, 'a2');
    (window.linkOf('far', 'task-1')!(_Context()) as TextButton).onPressed!();
    expect(BoardPlace.of(window.host.place!.place).analysis, 'a2');
  });

  // Harm: the analysis opened from a card, a story or a plan is marked nowhere in the menu, so the person does not see
  // which one they answer.
  test('the row of the analysis shown has the place shown, however it was reached', () async {
    final window = await _opened({
      'here': [
        _project('demo', [_analysis('a1'), _analysis('a2', plan: 'd1')]),
      ],
    });
    await _until(() => window.rowsOf('here').length == 2, 'both rows');
    final [story, draft] = window.rowsOf('here');
    expect(story.parent, 'board');
    expect(draft.parent, 'plans', reason: 'the analysis of a draft opens at its plan');
    final plan = PlansPlace.of(draft.place);
    expect((plan.view, plan.plan, plan.analysis), (PlansView.analysis, 'd1', 'a2'));

    for (final (index, place) in [
      const BoardPlace(project: 'demo', story: 'ST1', filter: PlanningFilter.analysis, analysis: 'a1').written,
      const PlansPlace(project: 'demo', view: PlansView.analysis, plan: 'd1', analysis: 'a2').written,
    ].indexed) {
      window.host.go(BlockPlace(machine: 'here', place: place));
      await _until(() => window.rowsOf('here')[index].place == place, 'the row of the page shown');
    }
  });
}

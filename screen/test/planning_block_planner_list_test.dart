import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_service.dart';
import 'package:porelo_planning/src/block/planning_block.dart';
import 'package:porelo_planning/src/shared/planning_machines.dart';
import 'package:porelo_planning/src/block.dart';

import 'support/own_planner.dart';

BlockMachine _machine(String id, {bool here = false, List<String> listed = const []}) => BlockMachine(
  id: id,
  name: id,
  kind: here ? 'local' : 'host',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
  projects: [for (final name in listed) BlockProject(name)],
);

Future<void> _until(bool Function() done, [String what = 'the condition']) async {
  for (var wait = 0; wait < 200; wait++) {
    if (done()) return;
    await Future<void>.delayed(const Duration(milliseconds: 25));
  }
  fail('$what did not come within 5 s');
}

void main() {
  late PlannerPlace here;
  late FakeBlockHost host;
  final planners = <OwnPlanner>[];
  final disposables = <void Function()>[];

  setUp(() {
    here = PlannerPlace();
    host = FakeBlockHost()..limitsAsked = Future.value();
  });

  tearDown(() async {
    for (final dispose in disposables) {
      dispose();
    }
    disposables.clear();
    host.dispose();
    for (final planner in planners) {
      await planner.server.close(force: true);
    }
    planners.clear();
  });

  Future<OwnPlanner> serving(Object? rows) async {
    final made = await OwnPlanner.start((method, path, _) {
      if (method == 'GET' && path == '/projects') return (HttpStatus.ok, jsonEncode(rows));
      return (HttpStatus.ok, jsonEncode({'revision': 'r1', 'stories': <Object>[]}));
    });
    planners.add(made);
    return made;
  }

  PlanningBlock block() {
    final local = LocalPlanner(
      service: PlannerService(run: UserService(UserService.missing).run, osRelease: () async => null),
      packagesChangedAt: () async => null,
      connect: here.connect,
      listPeriod: const Duration(milliseconds: 30),
      wait: const Duration(seconds: 5),
      poll: const Duration(milliseconds: 20),
      follow: const Duration(milliseconds: 40),
    );
    final made = PlanningBlock(host, client: local);
    disposables
      ..add(made.dispose)
      ..add(local.dispose);
    unawaited(local.reach());
    return made;
  }

  List<String> boardsOf(PlanningBlock planning) => [for (final board in planning.boards.sources) board.project]..sort();

  // Harm: a board opens for a project the planner answers elsewhere or unknown, and answers NoSuchProject.
  test('opens no board for a project the window lists but the planner answers elsewhere or unknown', () async {
    here.serve(
      await serving([
        {'name': 'demo', 'state': 'open', 'needsYou': 1},
        {'name': 'far', 'state': 'elsewhere', 'host': 'build'},
        {'name': 'ghost', 'state': 'unknown'},
      ]),
    );
    host.machines.value = [
      _machine('laptop', here: true, listed: ['demo', 'far', 'ghost']),
    ];
    final planning = block();
    await _until(() => planning.machineProjects.projects != null, 'the planner\'s list');
    await Future<void>.delayed(const Duration(milliseconds: 150));

    expect(boardsOf(planning), ['demo'], reason: 'only the project planned here has a board');
  });

  // Harm: a project the planner plans has no board because the window's list lacks it.
  test('opens a board for a project the planner lists and the window does not', () async {
    here.serve(
      await serving([
        {'name': 'extra', 'state': 'open', 'needsYou': 0},
      ]),
    );
    host.machines.value = [_machine('laptop', here: true)];
    final planning = block();

    await _until(() => boardsOf(planning).contains('extra'), 'the board of the planner\'s project');
  });

  // Harm: boards open before the planner says what it plans, and refuse with NoSuchProject; the header must say so.
  test('opens no board while Porelo has not listed yet, and the header says the projects are being read', () async {
    final unlisted = await OwnPlanner.start(
      (method, path, _) => (
        HttpStatus.serviceUnavailable,
        jsonEncode({
          'type': 'urn:porelo-planner:ProjectsNotAnswered',
          'title': 'ProjectsNotAnswered',
          'status': 503,
          'detail': 'Porelo has not listed the projects yet; ask again.',
          'parameters': <String, Object?>{},
        }),
      ),
    );
    planners.add(unlisted);
    here.serve(unlisted);
    host.machines.value = [
      _machine('laptop', here: true, listed: ['demo']),
    ];
    final planning = block();
    await _until(() => unlisted.calls.any((call) => call.$2 == '/projects'), 'the read of the list');
    await Future<void>.delayed(const Duration(milliseconds: 150));

    expect(boardsOf(planning), isEmpty, reason: 'no board is opened without the planner\'s list');
    expect(planning.machineProjects.projects, isNull, reason: 'the header has no list to show');
    expect(planning.machineProjects.gap, PlanningProjectsGap.notRead, reason: 'the header says it reads the projects');
  });

  // Harm: a planner that answers 500 for no reason the window can tell is shown as one that is being read.
  test('opens no board and says nothing is read while the planner answers a plain failure', () async {
    here.serve(await OwnPlanner.start((method, path, _) => (HttpStatus.internalServerError, '{"title":"broken"}')));
    host.machines.value = [
      _machine('laptop', here: true, listed: ['demo']),
    ];
    final planning = block();
    await Future<void>.delayed(const Duration(milliseconds: 300));

    expect(boardsOf(planning), isEmpty, reason: 'no board is opened without the planner\'s list');
    expect(planning.machineProjects.gap, PlanningProjectsGap.noAnswer, reason: 'a plain failure is no answer');
  });

  // Harm: one lost read of the list closes every board of the planner and drops the moves queued on them.
  test('keeps its boards when a later read of the list fails, and has them again when it succeeds', () async {
    final planner = await serving([
      {'name': 'demo', 'state': 'open', 'needsYou': 0},
    ]);
    here.serve(planner);
    host.machines.value = [_machine('laptop', here: true)];
    final planning = block();
    await _until(() => boardsOf(planning).contains('demo'), 'the board of the planner\'s project');
    final board = planning.boards.sources.single;

    planner.answer = (method, path, _) => path == '/projects'
        ? (HttpStatus.internalServerError, '{"title":"lost"}')
        : (HttpStatus.ok, jsonEncode({'revision': 'r1', 'stories': <Object>[]}));
    final reads = planner.calls.where((call) => call.$2 == '/projects').length;
    await _until(
      () => planner.calls.where((call) => call.$2 == '/projects').length > reads + 1,
      'two failed reads of the list',
    );

    expect(planning.boards.sources, [board], reason: 'the same board stays, with whatever was queued on it');
    expect(boardsOf(planning), ['demo'], reason: 'a failed read closes no board');
  });

  // Harm: porelo's project for work of no project, which has no repository, gets a board that only refuses, and a
  // place in the switcher.
  test('opens no board for the project of no project, which the window marks as its default', () async {
    here.serve(
      await serving([
        {'name': 'default', 'state': 'open', 'needsYou': 0},
        {'name': 'demo', 'state': 'open', 'needsYou': 0},
      ]),
    );
    host.machines.value = [
      BlockMachine(
        id: 'laptop',
        name: 'laptop',
        kind: 'local',
        isThisComputer: true,
        current: true,
        watched: true,
        reached: true,
        reach: '',
        projects: const [BlockProject('default', isDefault: true), BlockProject('demo')],
      ),
    ];
    // The block's own planner, reached through the window as it is in use.
    host.runningOn = (machine, argv) async => const BlockRun(1, '', 'no');
    host.connecting = (machine, service) => here.connect();
    final planning = PlanningBlock(host);
    disposables.add(planning.dispose);
    await _until(() => boardsOf(planning).contains('demo'), 'the board of the planner\'s project');
    await Future<void>.delayed(const Duration(milliseconds: 150));

    expect(boardsOf(planning), ['demo'], reason: 'the project of no project has no board');
  });

  // Harm: another machine's boards follow this computer's planner, so a project only that machine plans has none.
  test('another machine\'s boards follow that machine\'s own planner list', () async {
    here.serve(
      await serving([
        {'name': 'mine', 'state': 'open', 'needsYou': 0},
      ]),
    );
    final remote = await serving([
      {'name': 'theirs', 'state': 'open', 'needsYou': 0},
    ]);
    host.runningOn = (machine, argv) async => const BlockRun(1, '', 'no');
    host.connecting = (machine, service) async => machine == 'b-id'
        ? PlannerWay(remote)
        : throw const BlockConnectRefused(BlockConnectFailure.refused, 'refused', 'No.');
    host.machines.value = [_machine('laptop', here: true), _machine('b-id')];
    final planning = block();

    await _until(() => planning.boardsOfMachine('b-id')?.sources.isNotEmpty ?? false, 'the other machine\'s board');

    expect(
      [for (final board in planning.boardsOfMachine('b-id')!.sources) board.project],
      ['theirs'],
      reason: 'the other machine\'s planner names its projects',
    );
    expect(boardsOf(planning), ['mine'], reason: 'this computer\'s boards follow this computer\'s planner');
  });

  // Harm: a page opened for a machine the window lists but does not watch draws boards that are let go at once, and
  // reaches the planner anew at every redraw.
  test(
    'keeps the boards of a machine whose page is open though it is not watched, and lets them go with the page',
    () async {
      final remote = await serving([
        {'name': 'theirs', 'state': 'open', 'needsYou': 0},
      ]);
      host.runningOn = (machine, argv) async => const BlockRun(1, '', 'no');
      host.connecting = (machine, service) async => PlannerWay(remote);
      final unwatched = BlockMachine(
        id: 'b-id',
        name: 'b-id',
        kind: 'host',
        isThisComputer: false,
        current: false,
        watched: false,
        reached: true,
        reach: '',
      );
      host.machines.value = [_machine('laptop', here: true), unwatched];
      final planning = block();
      host.go(const BlockPlace(machine: 'b-id', place: 'planning?view=board'));
      planning.page(
        const BlockPlace(machine: 'b-id', place: 'planning?view=board'),
        const BlockPageFrame(note: SizedBox(), help: SizedBox()),
      );
      host.machines.value = [_machine('laptop', here: true), unwatched];

      expect(planning.boardsOfMachine('b-id'), isNotNull, reason: 'the open page keeps its machine\'s boards');

      host.go(const BlockPlace(machine: 'laptop', place: 'planning?view=board'));
      expect(planning.boardsOfMachine('b-id'), isNull, reason: 'the boards go when the page does');
    },
  );

  // Harm: a window started again on a kept place of another machine's planning shows that machine's first project, and
  // what the person does there lands on a project they did not choose.
  test('opens the project a kept place of another machine names once that machine\'s projects are read', () async {
    final remote = await serving([
      {'name': 'mcp-one', 'state': 'open', 'needsYou': 0},
      {'name': 'walk-host', 'state': 'open', 'needsYou': 0},
    ]);
    host.runningOn = (machine, argv) async => const BlockRun(1, '', 'no');
    host.connecting = (machine, service) async => machine == 'b-id'
        ? PlannerWay(remote)
        : throw const BlockConnectRefused(BlockConnectFailure.refused, 'refused', 'No.');
    host.go(const BlockPlace(machine: 'b-id', place: '1?project=walk-host&view=board'));
    host.machines.value = [_machine('laptop', here: true), _machine('b-id')];
    final planning = block();
    planning.page(
      const BlockPlace(machine: 'b-id', place: '1?project=walk-host&view=board'),
      const BlockPageFrame(note: SizedBox(), help: SizedBox()),
    );

    await _until(() => planning.boardsOfMachine('b-id')?.projects.length == 2, 'the other machine\'s projects');

    expect(
      planning.boardsOfMachine('b-id')!.selected?.project,
      'walk-host',
      reason: 'the kept place names walk-host on the build box',
    );
  });
}

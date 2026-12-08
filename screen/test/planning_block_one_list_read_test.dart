import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/block/planning_block.dart';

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

void main() {
  late FakeBlockHost host;
  final planners = <OwnPlanner>[];

  setUp(() => host = FakeBlockHost()..limitsAsked = Future.value());
  tearDown(() async {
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

  // Harm: each reader of a machine's list asks its planner again, so one machine is read twice per period.
  testWidgets('reads another machine\'s list once per period with its counts and its board both running', (
    tester,
  ) async {
    HttpOverrides.global = null;
    final remote = await tester.runAsync(
      () => serving([
        {'name': 'demo', 'state': 'open', 'needsYou': 2},
      ]),
    );
    host.runningOn = (machine, argv) async => const BlockRun(1, '', 'no');
    host.connecting = (machine, service) async => machine == 'build'
        ? PlannerWay(remote!)
        : throw const BlockConnectRefused(BlockConnectFailure.unreachable, 'unreachable', 'No planner here.');
    host.machines.value = [_machine('laptop', here: true), _machine('build')];
    tester.view.physicalSize = const Size(900, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final planning = PlanningBlock(host);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: planning.page(
            const BlockPlace(machine: 'build', place: 'planning?view=board'),
            const BlockPageFrame(note: SizedBox(), help: SizedBox()),
          ),
        ),
      ),
    );
    for (var turn = 0; turn < 8; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(milliseconds: 100));
    }

    final reads = remote!.calls.where((call) => call.$1 == 'GET' && call.$2 == '/projects').length;
    expect(reads, 1, reason: 'one read of the machine\'s list serves its counts and its board');
    await tester.pumpWidget(const SizedBox());
    planning.dispose();
    await tester.pump(const Duration(seconds: 1));
  });
}

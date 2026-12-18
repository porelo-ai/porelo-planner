import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';

BlockMachine _machine(String id, String name, {bool here = false}) => BlockMachine(
  id: id,
  name: name,
  kind: here ? 'local' : 'host',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
  projects: const [BlockProject('demo')],
);

Map<String, dynamic> _board(String title) => {
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog', 'Finished'],
    },
  ],
  'work': <dynamic>[],
  'faults': <dynamic>[],
  'stories': [
    {
      'id': 'ST1',
      'title': title,
      'state': 'Backlog',
      'priority': 'High',
      'link': 'https://example.org/stories/ST1',
      'issues': <dynamic>[],
      'work': null,
    },
  ],
  'revision': 'r1',
  'repositories': ['repo'],
};

void main() {
  // Harm: the window's tests of two machines cannot hand the other machine's planner, so they need a planner on a
  // socket; or the block disposes a planner it was handed, which the window still uses.
  testWidgets('another machine\'s planner handed to the block serves that machine\'s boards and stays its giver\'s', (
    tester,
  ) async {
    final host = FakeBlockHost()..limitsAsked = Future.value();
    host.machines.value = [_machine('a-id', 'Laptop', here: true), _machine('b-id', 'Build box')];
    final here = MockPlanningSource()..boards['demo'] = _board('Here');
    final there = MockPlanningSource()..boards['demo'] = _board('There');
    final hereClient = MockPlanningClient.of(here);
    final thereClient = MockPlanningClient.of(there, name: 'b');
    final asked = <String>[];
    final block = PlanningBlock(
      host,
      client: hereClient,
      othersOf: (machine) {
        asked.add(machine);
        return thereClient;
      },
    );
    addTearDown(() async {
      hereClient.dispose();
      thereClient.dispose();
      await tester.runAsync(() async {
        await here.end();
        await there.end();
      });
      host.dispose();
    });
    tester.view.physicalSize = const Size(900, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: block.page(
            const BlockPlace(machine: 'b-id', place: 'planning?view=board'),
            const BlockPageFrame(note: SizedBox(), help: SizedBox()),
          ),
        ),
      ),
    );
    PlanningBoard? board;
    for (var turn = 0; turn < 40 && board == null; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(seconds: 1));
      board = block.boardsOfMachine('b-id')?.sources.firstOrNull;
    }
    expect(board, isNotNull, reason: 'the other machine\'s board opened');
    expect(asked, ['b-id'], reason: 'the handed planner asked for that machine once');
    expect(board!.backend, same(there), reason: 'its board read from the handed planner');

    // The machine leaves the window's list: its boards go, the planner handed for it stays its giver's.
    host.machines.value = [_machine('a-id', 'Laptop', here: true)];
    for (var turn = 0; turn < 5; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
      await tester.pump();
    }
    expect(block.boardsOfMachine('b-id'), isNull, reason: 'the machine that left is let go');
    expect(() => thereClient.addListener(() {}), returnsNormally, reason: 'a leave does not dispose it');

    await tester.pumpWidget(const SizedBox());
    block.dispose();
    expect(() => thereClient.addListener(() {}), returnsNormally, reason: 'the handed planner is not disposed');
  });
}

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/block_place.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';

BlockMachine _machine(String id, {bool here = false}) => BlockMachine(
  id: id,
  name: id,
  kind: here ? 'local' : 'host',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
  projects: const [BlockProject('demo')],
);

void main() {
  // Harm: the window forgets the machine whose story is open, and the block lets go of the planner the page draws at
  // the next change, so the page never says that the window lists the machine no longer, or shows a disposed board.
  testWidgets('a story open on a machine the window forgets says that machine is no longer listed', (tester) async {
    final host = FakeBlockHost()..limitsAsked = Future.value();
    addTearDown(host.dispose);
    host.machines.value = [_machine('laptop', here: true), _machine('build')];
    final laptop = MockPlanningSource()..boards['demo'] = mockPlanningBoard();
    final build = MockPlanningSource()..boards['demo'] = mockPlanningBoard();
    addTearDown(laptop.end);
    addTearDown(build.end);
    final client = MockPlanningClient(
      () => [
        for (final machine in host.machines.value)
          PlanningProvider(
            name: machine.name,
            connected: true,
            projects: const ['demo'],
            tracker: machine.id == 'laptop' ? laptop : build,
            planner: machine.id == 'laptop' ? laptop : build,
          ),
      ],
      changes: host.machines,
      currentProvider: () => host.machines.value.where((each) => each.current).firstOrNull?.name,
    );
    final block = PlanningBlock(host, client: client);
    addTearDown(block.dispose);
    final story = (laptop.boards['demo']!['stories'] as List).cast<Map<String, dynamic>>().first['id'] as String;
    final place = BlockPlace(
      machine: 'laptop',
      place: planningPlaceWritten(BoardPlace(project: 'demo', source: 'laptop', story: story)),
    );
    host.go(place);
    const frame = BlockPageFrame(note: SizedBox(), help: SizedBox());
    Future<void> draw() async {
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: block.page(place, frame))));
      for (var turn = 0; turn < 10; turn++) {
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
        await tester.pump(const Duration(milliseconds: 100));
      }
    }

    await draw();
    expect(find.byKey(const Key('planning-detail')), findsOneWidget, reason: 'the story is open on this computer');

    // The window forgets this computer's machine; the page, which names it, is drawn anew.
    host.machines.value = [_machine('build')];
    await draw();
    // Any later change of the machines reaches the block while the page stands.
    host.machines.value = [...host.machines.value];
    for (var turn = 0; turn < 10; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
      await tester.pump(const Duration(milliseconds: 100));
    }

    expect(block.boardsOfMachine('laptop'), isNotNull, reason: 'the planner the open page draws stays');
    expect(find.textContaining('The window lists no machine for this planner'), findsOneWidget);
    expect(find.byKey(const Key('planning-detail')), findsNothing, reason: 'no board of the forgotten machine');
    expect(tester.takeException(), isNull);
  });
}

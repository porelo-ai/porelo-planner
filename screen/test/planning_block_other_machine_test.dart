import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';

import 'support/both_blocks.dart';

BlockMachine _machine(String id, String name, {bool here = false}) => BlockMachine(
  id: id,
  name: name,
  kind: here ? 'local' : 'host',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
);

void main() {
  late FakeBlockHost host;

  setUp(() {
    host = FakeBlockHost()..limitsAsked = Future.value();
    host.machines.value = [_machine('a-id', 'Laptop', here: true), _machine('b-id', 'Build box')];
    host.runningOn = (machine, argv) async => const BlockRun(1, '', 'no');
    host.connecting = (machine, service) async {
      throw BlockConnectRefused(
        BlockConnectFailure.refused,
        'refused',
        machine == 'b-id' ? 'The build box says no.' : 'The laptop says no.',
      );
    };
  });
  tearDown(() => host.dispose());

  Future<BothBlocks> opened(WidgetTester tester, String? machine) async {
    tester.view.physicalSize = const Size(900, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final block = BothBlocks(host);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: block.page(
            BlockPlace(machine: machine, place: 'planning?view=board'),
            const BlockPageFrame(note: SizedBox(), help: SizedBox()),
          ),
        ),
      ),
    );
    for (var turn = 0; turn < 5; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
      await tester.pump(const Duration(seconds: 1));
    }
    return block;
  }

  // The planners poll on timers of their own, which a test must not leave running.
  Future<void> closed(WidgetTester tester, BothBlocks block) async {
    await tester.pumpWidget(const SizedBox());
    block.dispose();
    await tester.pump(const Duration(seconds: 1));
  }

  // Harm: a board opened from another machine's row shows this computer's projects, and starts work on them.
  testWidgets('a board opened from another machine\'s row asks that machine\'s planner and says its answer', (
    tester,
  ) async {
    final block = await opened(tester, 'b-id');

    await tester.tap(find.byKey(const Key('planning-not-reached-details')));
    await tester.pumpAndSettle();
    expect(find.textContaining('The build box says no.'), findsWidgets, reason: 'its refusal is said on its board');
    expect(
      find.textContaining('The laptop says no.'),
      findsNothing,
      reason: 'this computer\'s planner answers nothing here',
    );
    await closed(tester, block);
  });

  // Harm: this computer's board changes when another machine's is opened.
  testWidgets('this computer\'s row still shows this computer\'s planner', (tester) async {
    final block = await opened(tester, null);

    await tester.tap(find.byKey(const Key('planning-not-reached-details')));
    await tester.pumpAndSettle();
    expect(find.textContaining('The laptop says no.'), findsWidgets, reason: 'its refusal is said on its board');
    expect(
      find.textContaining('The build box says no.'),
      findsNothing,
      reason: 'the build box\'s planner answers nothing here',
    );
    await closed(tester, block);
  });
}

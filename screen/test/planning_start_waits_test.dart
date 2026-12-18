import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/story_work_support.dart';

void main() {
  for (final width in [1280.0, 420.0]) {
    // Harm: a start that waits for the vault or a lifted hold is not said where the person looks.
    testWidgets('the board says a story order that waits, at $width wide', (tester) async {
      tester.view
        ..physicalSize = Size(width, 800)
        ..devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final source = MockPlanningSource();
      final client = MockPlanningClient.of(source);
      final boards = MachineBoards(client);
      addTearDown(() async {
        boards.dispose();
        client.dispose();
        await source.end();
      });
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: PlanningScreen(
              boards: boards,
              host: TestHost(),
              press: (source, project, story, task) async {},
              taskChanges: const NoTasks(),
              agents: FakeAgents(),
            ),
          ),
        ),
      );
      await settle(tester);
      final board = boards.sources.single;

      board.runs.noteStartWaits('ST1', [
        PlanningStartedTask.from({
          'offer': '00000000-0000-4000-8000-000000000001',
          'key': '00000000-0000-4000-8000-000000000001',
          'state': 'waiting',
          'waitsOn': 'vaultLocked',
        }),
      ]);
      await settle(tester);

      expect(
        tester.widget<Text>(find.byKey(const Key('planning-start-waits ST1'))).data,
        contains('Porelo-Vault is locked'),
        reason: 'one line for the story, with what to do',
      );
      await tester.binding.setSurfaceSize(null);
      expect(tester.takeException(), isNull, reason: 'the line fits without an overflow');
    });
  }
}

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';

void main() {
  // Harm: the story page's header row sits on another line and edge than the cards below it, its chip and its id at
  // different heights and its first item touching the bar above.
  testWidgets('the story header lines up with the cards below it', (tester) async {
    final source = MockPlanningSource()..boards['demo'] = smallBoard();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    addTearDown(() async {
      board.dispose();
      await tester.runAsync(source.end);
    });
    tester.view
      ..physicalSize = const Size(1280, 2000)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final detail = ItemDetail(board, 'S1', null);
    addTearDown(detail.dispose);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: ListenableBuilder(
              listenable: detail,
              builder: (_, _) => BoardStoryView(
                detail: detail,
                onIssue: (_) {},
                places: runPlaces(detail.board),
                openLink: (_) async {},
              ),
            ),
          ),
        ),
      ),
    );
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    await settle(tester);

    final head = find.byKey(const Key('planning-story-head S1'));
    expect(head, findsOneWidget);
    final id = tester.getRect(find.descendant(of: head, matching: find.text('S1')));
    final chips = find.descendant(of: head, matching: find.byType(Chip));
    expect(chips, findsWidgets);
    for (final chip in chips.evaluate()) {
      final rect = tester.getRect(find.byWidget(chip.widget));
      expect(id.center.dy, moreOrLessEquals(rect.center.dy, epsilon: 0.5), reason: 'one center line');
    }

    // The Issues card's visible edge, inside its outer margin.
    final issues = find.ancestor(of: find.text('Issues'), matching: find.byType(Card)).first;
    final card = tester.getRect(find.descendant(of: issues, matching: find.byType(Material)).first);
    final row = tester.getRect(head);
    expect(row.left, card.left, reason: 'the header starts where the cards start');
    expect(row.right, card.right, reason: 'and ends where they end');
    expect(row.top, Space.small, reason: 'it does not touch the bar above');
    final title = tester.getRect(find.byKey(const Key('planning-story-title S1')));
    expect(title.left, card.left, reason: 'the title below it starts on the same line');
    for (final each in find.byType(Card).evaluate()) {
      final edge = tester.getRect(
        find.descendant(of: find.byWidget(each.widget), matching: find.byType(Material)).first,
      );
      expect(edge.left, card.left, reason: 'every card of the page on the same line');
    }
  });
}

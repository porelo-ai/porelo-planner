import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/story_work_support.dart';

Map<String, dynamic> _issue(String id, {String? priority, String size = 'S'}) => {
  'id': id,
  'repository': 'repo',
  'title': 'Issue $id',
  'state': 'Backlog',
  'size': size,
  'blockedBy': <String>[],
  'parent': null,
  'link': 'https://example.org/issues/$id',
  'worker': 'AGENT',
  'atWork': false,
  'needsYou': false,
  'readingStopped': false,
  'findings': <Map<String, dynamic>>[],
  'priority': ?priority,
};

/// One story at High priority: its issue PL1 at Medium and of size S, its issue PL2 at none and of no size.
Map<String, dynamic> _board() => {
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Implementing', 'kind': 'WORKING'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog', 'Implementing', 'Finished'],
    },
  ],
  'work': <dynamic>[],
  'faults': <dynamic>[],
  'stories': [
    {
      'id': 'ST1',
      'title': 'A story',
      'state': 'Backlog',
      'priority': 'High',
      'link': 'https://example.org/stories/ST1',
      'issues': [_issue('PL1', priority: 'Medium'), _issue('PL2', size: '')],
      'work': null,
    },
  ],
  'revision': 'r1',
  'repositories': ['repo'],
};

/// The page of story ST1, or of its [issue], [width] wide, and the source it reads.
Future<MockPlanningSource> _show(
  WidgetTester tester, {
  String? issue,
  double width = 1600,
  List<String> priorities = planningPriorities,
}) async {
  final source = MockPlanningSource()..boards['demo'] = {..._board(), 'priorities': priorities};
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  tester.view
    ..physicalSize = Size(width, 2000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final detail = ItemDetail(board, 'ST1', issue);
  addTearDown(() async {
    detail.dispose();
    board.dispose();
    await tester.runAsync(source.end);
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(
          child: ListenableBuilder(
            listenable: detail,
            builder: (_, _) => issue == null
                ? BoardStoryView(
                    detail: detail,
                    onIssue: (_) {},
                    places: runPlaces(detail.board),
                    openLink: (_) async {},
                  )
                : BoardIssueView(
                    detail: detail,
                    onStory: (_) {},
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
  return source;
}

/// Lets the source's answer and the read after it arrive.
Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 10)));
  await settle(tester);
}

String _text(WidgetTester tester, String key) => tester.widget<Text>(find.byKey(Key(key))).data!;

void main() {
  // Harm: a person reading a story cannot tell which of its issues comes first, or takes an issue without a priority
  // for one whose priority failed to load.
  for (final width in [600.0, 1280.0, 1600.0]) {
    testWidgets('a story\'s issue row names its priority, a dash when it has none, at $width px', (tester) async {
      await _show(tester, width: width);

      expect(_text(tester, 'planning-issue-priority-text PL1'), 'Medium', reason: 'the reported priority');
      expect(_text(tester, 'planning-issue-priority-text PL2'), '—', reason: 'no priority is a dash');
      final table = find.byType(DataTable);
      final heading = tester.getRect(find.descendant(of: table, matching: find.text('Priority')));
      for (final id in ['PL1', 'PL2']) {
        final priority = tester.getRect(find.byKey(Key('planning-issue-priority-text $id')));
        expect(priority.left, heading.left, reason: '$id\'s priority stands under the Priority heading');
        final title = tester.getRect(find.text('Issue $id'));
        final menu = tester.getRect(find.byKey(Key('planning-issue-menu $id')));
        expect(title.right, lessThanOrEqualTo(menu.left), reason: 'the menu stands after the title, in its own column');
        expect(menu.left, greaterThan(priority.right), reason: 'the menu is the row\'s last cell');
        expect(
          menu.left,
          greaterThan(tester.getRect(find.byKey(Key('planning-move $id'))).right),
          reason: 'the menu stands after the state, the column before it',
        );
      }
      final titleCell = find.ancestor(of: find.text('Issue PL1'), matching: find.byType(SizedBox)).first;
      expect(tester.getSize(titleCell).width, greaterThanOrEqualTo(240), reason: 'the title keeps its least width');
      expect(tester.takeException(), isNull, reason: 'nothing overflows; the table scrolls at narrow widths');
    });
  }

  // Harm: in a 1280 px window the issue list runs past its card, so the row's menu and state are reached only by
  // scrolling sideways.
  testWidgets('a story\'s issue list needs no sideways scroll at 1280 px', (tester) async {
    await _show(tester, width: 1280);

    final table = find.byType(DataTable).first;
    final room = find
        .ancestor(
          of: table,
          matching: find.byWidgetPredicate(
            (widget) => widget is SingleChildScrollView && widget.scrollDirection == Axis.horizontal,
          ),
        )
        .first;
    expect(
      tester.getSize(table).width,
      lessThanOrEqualTo(tester.getSize(room).width),
      reason: 'the table fits the room its card gives it',
    );
    final titleCell = find.ancestor(of: find.text('Issue PL1'), matching: find.byType(SizedBox)).first;
    expect(tester.getSize(titleCell).width, greaterThanOrEqualTo(240), reason: 'the title keeps its least width');
  });

  // Harm: an issue without a size breaks the narrow Size column mid-word, so its row reads as a size cut in two.
  testWidgets('a story\'s issue row shows a dash for an issue without a size', (tester) async {
    await _show(tester, width: 1280);

    final table = find.byType(DataTable).first;
    final heading = tester.getRect(find.descendant(of: table, matching: find.text('Size')));
    final sizes = [
      for (final element in find.descendant(of: table, matching: find.byType(Text)).evaluate())
        if ((element.renderObject! as RenderBox).localToGlobal(Offset.zero).dx == heading.left &&
            (element.widget as Text).data != 'Size')
          (element.widget as Text).data,
    ];
    expect(sizes, ['S', '—'], reason: 'PL1\'s size, and a dash for PL2, which has none');
  });

  // Harm: an issue's priority can be set only on the board, so a person reading the story leaves it to reorder its
  // issues, or a choice of the issue's own priority is sent again.
  testWidgets('a story\'s issue row sets the issue\'s priority through the board\'s issue menu', (tester) async {
    final source = await _show(tester);

    await tester.tap(find.byKey(const Key('planning-issue-menu PL1')));
    await settle(tester);
    expect(find.byKey(const ValueKey<String>('planning-read-anew PL1')), findsOneWidget, reason: 'Read anew stands');
    expect(find.widgetWithText(SubmenuButton, 'Priority'), findsOneWidget, reason: 'one entry holds the priorities');
    await tester.tap(find.widgetWithText(SubmenuButton, 'Priority'));
    await settle(tester);
    for (final priority in planningPriorities) {
      expect(
        tester.widget<MenuItemButton>(find.byKey(ValueKey<String>('planning-issue-priority PL1 $priority'))).enabled,
        priority != 'Medium',
        reason: 'each of the five is listed, the issue\'s own one not to choose: $priority',
      );
    }
    await tester.tap(find.byKey(const ValueKey<String>('planning-issue-priority PL1 Highest')));
    await _answered(tester);

    expect(
      [for (final call in source.issuePriorityCalls) (call['project'], call['issue'], call['priority'])],
      [('demo', 'PL1', 'Highest')],
      reason: 'one save, of the issue and the priority chosen',
    );
    expect(_text(tester, 'planning-issue-priority-text PL1'), 'Highest', reason: 'the row names the saved priority');
    expect(_text(tester, 'planning-issue-priority-text PL2'), '—', reason: 'the other issue keeps none');
  });

  // Harm: an issue's row offers a priority the tracker has no option for, so the choice is refused after it was made.
  testWidgets('a story\'s issue row offers only the priorities the tracker has', (tester) async {
    final source = await _show(tester, priorities: const ['Highest', 'High', 'Medium', 'Low']);

    await tester.tap(find.byKey(const Key('planning-issue-menu PL1')));
    await settle(tester);
    await tester.tap(find.widgetWithText(SubmenuButton, 'Priority'));
    await settle(tester);
    expect(find.byKey(const ValueKey<String>('planning-issue-priority PL1 Low')), findsOneWidget);
    expect(find.byKey(const ValueKey<String>('planning-issue-priority PL1 Lowest')), findsNothing);

    // A choice still open from before the tracker lost the priority is stopped by the board itself.
    final board = tester.widget<BoardStoryView>(find.byType(BoardStoryView)).detail.board;
    final issue = board.stories.expand((story) => story.issues).firstWhere((issue) => issue.id == 'PL1');
    expect(await board.setIssuePriority(issue, 'Lowest'), isFalse);
    expect(source.issuePriorityCalls, isEmpty, reason: 'nothing reached the planner');
  });

  // Harm: a tracker without priorities still offers to set one, which it can never keep.
  testWidgets('a story\'s issue row offers no priority where the tracker has none', (tester) async {
    await _show(tester, priorities: const []);

    await tester.tap(find.byKey(const Key('planning-issue-menu PL1')));
    await settle(tester);
    expect(find.byKey(const ValueKey<String>('planning-read-anew PL1')), findsOneWidget, reason: 'the menu is open');
    expect(find.widgetWithText(SubmenuButton, 'Priority'), findsNothing);
  });

  // Harm: an issue changed by hand on the tracker is read anew only from the board, not where its story is read.
  testWidgets('a story\'s issue row has the planner read the issue anew', (tester) async {
    final source = await _show(tester);

    await tester.tap(find.byKey(const Key('planning-issue-menu PL2')));
    await settle(tester);
    await tester.tap(find.byKey(const ValueKey<String>('planning-read-anew PL2')));
    await _answered(tester);

    expect(source.itemRefreshes, [('demo', 'PL2')], reason: 'one read anew, of the issue chosen');
  });

  // Harm: the issue's own page hides its priority, so a person must go back to the story to learn it.
  testWidgets('the issue page names the issue\'s priority beside its size and worker', (tester) async {
    await _show(tester, issue: 'PL1');

    final priority = find.byKey(const Key('planning-issue-priority'));
    expect(find.descendant(of: priority, matching: find.text('Priority Medium')), findsOneWidget);
    final size = tester.getRect(find.widgetWithText(Chip, 'Size S'));
    final worker = tester.getRect(find.byKey(const Key('planning-issue-worker')));
    final shown = tester.getRect(priority);
    expect(shown.center.dy, closeTo(size.center.dy, 0.5), reason: 'on the line of the size');
    expect((shown.left > size.right, shown.right < worker.left), (true, true), reason: 'between size and worker');
  });

  // Harm: an issue without a priority reads as one whose priority the page left out.
  testWidgets('the issue page shows a dash for an issue without a priority', (tester) async {
    await _show(tester, issue: 'PL2');

    expect(
      find.descendant(of: find.byKey(const Key('planning-issue-priority')), matching: find.text('Priority —')),
      findsOneWidget,
    );
  });
}

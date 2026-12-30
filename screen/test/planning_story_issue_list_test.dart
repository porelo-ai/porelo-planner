import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/story_work_support.dart';
import 'support/whole_work.dart';

Map<String, dynamic> _issue(String id, String state) => {
  'id': id,
  'repository': 'repo',
  'title': 'Issue $id',
  'state': state,
  'size': 'S',
  'blockedBy': <String>[],
  'link': 'https://example.org/issues/$id',
  'worker': 'MANUAL',
  'atWork': false,
  'needsYou': false,
  'readingStopped': false,
  'findings': <Map<String, dynamic>>[],
};

/// One story of three issues, one in Review and one Finished.
Map<String, dynamic> _board() => {
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Implementing', 'kind': 'WORKING'},
    {'name': 'Review', 'kind': 'REVIEW'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog', 'Implementing', 'Review', 'Finished'],
    },
  ],
  'work': [
    wholeWorkRule({
      'state': 'Implementing',
      'from': ['Backlog'],
      'done': 'Review',
    }),
  ],
  'faults': <dynamic>[],
  'stories': [
    {
      'id': 'ST1',
      'title': 'A story',
      'state': 'Backlog',
      'priority': 'High',
      'link': 'https://example.org/stories/ST1',
      'issues': [_issue('PL1', 'Review'), _issue('PL2', 'Backlog'), _issue('PL3', 'Finished')],
    },
  ],
  'revision': 'r1',
  'repositories': ['repo'],
};

Future<void> _show(WidgetTester tester, ProjectBoard board, {double width = 1280, FocusNode? frame}) async {
  tester.view
    ..physicalSize = Size(width, 2000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final detail = ItemDetail(board, 'ST1', null);
  addTearDown(detail.dispose);
  final page = Scaffold(
    body: SingleChildScrollView(
      child: ListenableBuilder(
        listenable: detail,
        builder: (_, _) =>
            BoardStoryView(detail: detail, onIssue: (_) {}, places: runPlaces(detail.board), openLink: (_) async {}),
      ),
    ),
  );
  await tester.pumpWidget(
    MaterialApp(
      home: frame == null ? page : Focus(focusNode: frame, autofocus: true, child: page),
    ),
  );
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  await settle(tester);
}

void main() {
  for (final width in [600.0, 1280.0]) {
    testWidgets('opening and closing issue search keeps the table in place at width $width', (tester) async {
      final (_, board) = await _open(tester);
      await _show(tester, board, width: width);

      final sort = find.byKey(const Key('planning-issue-sort'));
      final heading = find.ancestor(of: sort, matching: find.byType(Row)).first;
      final firstIssue = find.byKey(const Key('planning-issue PL2'));
      final sortRect = tester.getRect(sort);
      final headingHeight = tester.getSize(heading).height;
      final firstIssueTop = tester.getTopLeft(firstIssue).dy;
      final searchRect = tester.getRect(find.byKey(const Key('planning-issue-search-open')));

      await tester.tap(find.byKey(const Key('planning-issue-search-open')));
      await settle(tester);

      expect(tester.getRect(sort), sortRect, reason: 'opening search leaves sort in place');
      expect(tester.getSize(heading).height, headingHeight, reason: 'opening search keeps the heading height');
      expect(tester.getTopLeft(firstIssue).dy, firstIssueTop, reason: 'opening search leaves the first issue in place');
      expect(
        tester.getRect(find.byKey(const Key('planning-issue-search-close'))),
        searchRect,
        reason: 'close occupies the search button slot, so the field grows only to the left',
      );

      await tester.tap(find.byKey(const Key('planning-issue-search-close')));
      await settle(tester);

      expect(tester.getRect(sort), sortRect, reason: 'closing search leaves sort in place');
      expect(tester.getSize(heading).height, headingHeight, reason: 'closing search keeps the heading height');
      expect(tester.getTopLeft(firstIssue).dy, firstIssueTop, reason: 'closing search leaves the first issue in place');
      expect(
        tester.getRect(find.byKey(const Key('planning-issue-search-open'))),
        searchRect,
        reason: 'the search button returns to the same slot',
      );
    });
  }

  // Harm: in the window, whose frame around every page holds the focus, the filter opens without the cursor, so what the
  // person types goes nowhere until a second click.
  testWidgets('the issue filter takes the cursor from the window\'s frame at each opening', (tester) async {
    final frame = FocusNode(debugLabel: 'frame');
    addTearDown(frame.dispose);
    final (_, board) = await _open(tester);
    await _show(tester, board, frame: frame);

    for (var opening = 1; opening <= 2; opening++) {
      frame.requestFocus();
      await settle(tester);
      expect(frame.hasPrimaryFocus, isTrue, reason: 'the frame holds the focus before the filter opens');

      await tester.tap(find.byKey(const Key('planning-issue-search-open')));
      await settle(tester);
      expect(tester.testTextInput.hasAnyClients, isTrue, reason: 'the open field takes what is typed');
      tester.testTextInput.enterText('no such issue');
      await settle(tester);
      expect(find.text('Nothing matches.'), findsOneWidget, reason: 'typing filters without a second click');

      await tester.tap(find.byKey(const Key('planning-issue-search-close')));
      await settle(tester);
    }
  });

  // Harm: the person comes back to a story whose filter still stands open, and has to click into it to type on.
  testWidgets('a kept filter has the cursor when the story is shown again and nothing else holds the focus', (
    tester,
  ) async {
    final (_, board) = await _open(tester);
    await _show(tester, board);
    await tester.tap(find.byKey(const Key('planning-issue-search-open')));
    await settle(tester);

    final page = tester.widget<MaterialApp>(find.byType(MaterialApp));
    await tester.pumpWidget(const SizedBox());
    await tester.pumpWidget(page);
    await settle(tester);

    expect(find.byKey(const Key('planning-issue-search')), findsOneWidget, reason: 'the kept filter stands open');
    expect(tester.testTextInput.hasAnyClients, isTrue, reason: 'the field takes what is typed');
  });

  // Harm: in a narrow window the sort's name is cut short while the heading has room left, so the person cannot read
  // what the list is sorted by.
  testWidgets('the sort names itself whole in a 360 px window', (tester) async {
    final (_, board) = await _open(tester);
    await _show(tester, board, width: 360);

    final sort = find.byKey(const Key('planning-issue-sort'));
    final label = find.descendant(of: sort, matching: find.byType(Text));
    final text = tester.widget<Text>(label);
    final whole = TextPainter(
      text: TextSpan(text: text.data, style: text.style),
      textDirection: TextDirection.ltr,
    )..layout();
    addTearDown(whole.dispose);
    final heading = tester.getSize(find.ancestor(of: sort, matching: find.byType(Row)).first).width;
    final slot = tester.getSize(find.byKey(const Key('planning-issue-search-open'))).width;
    expect(
      tester.getSize(label).width,
      greaterThanOrEqualTo(whole.width),
      reason:
          '"${text.data}" needs ${whole.width} px; the heading is $heading px, the sort ${tester.getSize(sort)}, '
          'the filter button $slot px',
    );
    expect(tester.takeException(), isNull, reason: 'nothing overflows');
  });

  // Harm: a story whose issues a search hides is read as empty, so its issues are filed twice; and a move of a hidden
  // issue is saved unseen.
  testWidgets('a search that matches no issue says so, and what is still to build still counts all', (tester) async {
    final source = MockPlanningSource()..boards['demo'] = _board();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    addTearDown(() async {
      board.dispose();
      await tester.runAsync(source.end);
    });
    await _show(tester, board);

    await tester.tap(find.byKey(const Key('planning-issue-search-open')));
    await settle(tester);
    await tester.enterText(find.byKey(const Key('planning-issue-search')), 'no such issue');
    await settle(tester);

    expect(find.byKey(const Key('planning-issue PL2')), findsNothing, reason: 'the search hides every row');
    expect(find.text('Nothing matches.'), findsOneWidget, reason: 'the list says the search hides them');
    expect(find.text('No issues yet.'), findsNothing, reason: 'the story is never read as empty');
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-story-left'))).data,
      '1 of 3',
      reason: 'what is still to build counts every issue, the hidden ones too',
    );

    await tester.tap(find.byKey(const Key('planning-issue-search-clear')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-issue-group closed Finished')));
    await settle(tester);
    expect(
      find.byWidgetPredicate(
        (widget) =>
            widget.key is ValueKey<String> && (widget.key! as ValueKey<String>).value.startsWith('planning-issue PL'),
      ),
      findsNWidgets(3),
      reason: 'clearing the filter shows every issue again',
    );
  });

  // Harm: the planner refuses a move of an issue the search hides, and the refusal is shown nowhere.
  testWidgets('a refused move of an issue the search hides is still shown', (tester) async {
    final (source, board) = await _open(tester);
    await _showDetail(tester, board);
    await _search(tester, 'no such issue');
    source.moveFailure = mockRefusal('org.fuin.porelo.Tasks1.MoveNotAllowed', {
      'item': 'PL2',
      'from': 'Backlog',
      'to': 'Review',
      'reason': 'The story is frozen.',
    });

    await tester.runAsync(() => board.moveIssue('PL2', 'Review'));
    await settle(tester);

    expect(source.moveCalls, hasLength(1), reason: 'the move was sent at once');
    expect(find.byKey(const Key('planning-issue PL2')), findsNothing, reason: 'its row stays hidden');
    expect(
      find.descendant(
        of: find.byKey(const Key('planning-move-error')),
        matching: find.textContaining('PL2'),
        matchRoot: true,
      ),
      findsOneWidget,
      reason: 'the refusal is shown outside the table',
    );
  });

  // Harm: a move chosen on a row the search left is staged for another issue.
  testWidgets('a move chosen on the one row a search leaves moves that issue alone', (tester) async {
    final (source, board) = await _open(tester);
    await _showDetail(tester, board);
    await _search(tester, 'PL2');

    await tester.tap(find.descendant(of: find.byType(DataTable), matching: find.byKey(const Key('planning-move PL2'))));
    await settle(tester);
    await tester.tap(find.text('Finished').last);
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    await settle(tester);

    expect(
      [for (final call in source.moveCalls) call['moves']],
      [
        [
          {'issue': 'PL2', 'to': 'Finished'},
        ],
      ],
      reason: 'the row shown is PL2, so PL2 alone is moved, to the state chosen',
    );
  });
}

Future<(MockPlanningSource, ProjectBoard)> _open(WidgetTester tester) async {
  final source = MockPlanningSource()..boards['demo'] = _board();
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  return (source, board);
}

Future<ItemDetail> _showDetail(WidgetTester tester, ProjectBoard board) async {
  await _show(tester, board);
  return tester.state<State<BoardStoryView>>(find.byType(BoardStoryView)).widget.detail;
}

Future<void> _search(WidgetTester tester, String text) async {
  await tester.tap(find.byKey(const Key('planning-issue-search-open')));
  await settle(tester);
  await tester.enterText(find.byKey(const Key('planning-issue-search')), text);
  await settle(tester);
}

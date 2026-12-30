import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';

/// A source whose watch shows a board only when the test sends it.
class _Source extends FakePlanningSource {
  _Source(super.board);

  final watches = <String, StreamController<BoardSnapshot>>{};

  void send(String project) => watches[project]!.add(versioned(board));

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    final watch = StreamController<BoardSnapshot>();
    watches[project] = watch;
    return watch.stream;
  }

  @override
  Future<void> close() async {
    for (final watch in watches.values) {
      if (!watch.isClosed) await watch.close();
    }
    await super.close();
  }
}

/// A source whose read anew answers only once the test completes [held].
class _HeldRefresh extends _Source {
  _HeldRefresh(super.board, this.held);

  final Completer<void> held;

  @override
  Future<String> refreshItem(String project, String item) async {
    await held.future;
    return super.refreshItem(project, item);
  }
}

/// The small board, its first issue at Medium priority.
Map<String, dynamic> _board() {
  final board = smallBoard();
  return {
    ...board,
    'stories': [
      for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
        {
          ...story,
          'issues': [
            for (final issue in (story['issues'] as List).cast<Map<String, dynamic>>())
              issue['id'] == 'I1' ? {...issue, 'priority': 'Medium'} : issue,
          ],
        },
    ],
  };
}

Future<MachinePlans> _showBoard(WidgetTester tester, _Source source) async {
  tester.view
    ..physicalSize = const Size(1280, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final client = FakePlanningClient([provider('local', source)]);
  final plans = MachinePlans(client);
  final host = TestHost();
  addTearDown(() async {
    plans.dispose();
    client.dispose();
    host.dispose();
    await source.close();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: planningView(plans: plans, host: host),
      ),
    ),
  );
  source.send('demo');
  await settle(tester);
  return plans;
}

/// Opens the issue rows of [story]'s card, folded by default.
Future<void> _unfold(WidgetTester tester, String story) async {
  final issue = find.byKey(const Key('planning-issue-menu I1'));
  if (issue.evaluate().isNotEmpty) return;
  await tester.tap(find.byKey(Key('planning-expand $story')));
  await settle(tester);
}

void main() {
  // Harm: a story changed by hand on the tracker is only seen after a read of the whole project.
  testWidgets('a story card\'s Read anew has the planner read that story anew', (tester) async {
    final source = _Source(_board());
    await _showBoard(tester, source);

    await tester.tap(find.byKey(const Key('planning-menu S1')));
    await settle(tester);
    await tester.tap(find.byKey(const ValueKey<String>('planning-read-anew S1')));
    await settle(tester);

    expect(source.itemRefreshes, [('demo', 'S1')], reason: 'one read anew, of the story chosen');
  });

  // Harm: an issue's priority can be set nowhere on the board, or a choice of its own priority is sent again.
  testWidgets('an issue row\'s menu reads the issue anew and sets its priority, its own one not offered', (
    tester,
  ) async {
    final source = _Source(_board());
    final plans = await _showBoard(tester, source);
    await _unfold(tester, 'S1');

    await tester.tap(find.byKey(const Key('planning-issue-menu I1')));
    await settle(tester);
    expect(find.byKey(const ValueKey<String>('planning-read-anew I1')), findsOneWidget, reason: 'Read anew stands');
    expect(find.widgetWithText(SubmenuButton, 'Priority'), findsOneWidget, reason: 'one entry holds the priorities');
    await tester.tap(find.widgetWithText(SubmenuButton, 'Priority'));
    await settle(tester);
    expect(
      tester.widget<MenuItemButton>(find.byKey(const ValueKey<String>('planning-issue-priority I1 Medium'))).enabled,
      isFalse,
      reason: 'the issue\'s own priority cannot be chosen',
    );
    await tester.tap(find.byKey(const ValueKey<String>('planning-issue-priority I1 Highest')));
    await settle(tester);

    expect(source.issuePriorities, [('demo', 'I1', 'Highest', 'r1')], reason: 'sent at the shown revision');
    source.send('demo');
    await settle(tester);
    final issue = plans.boards.selected!.stories.expand((story) => story.issues).firstWhere((each) => each.id == 'I1');
    expect(issue.priority, 'Highest', reason: 'the board carries it');

    await tester.tap(find.byKey(const Key('planning-issue-menu I1')));
    await settle(tester);
    await tester.tap(find.byKey(const ValueKey<String>('planning-read-anew I1')));
    await settle(tester);
    expect(source.itemRefreshes, [('demo', 'I1')], reason: 'one read anew, of the issue chosen');
  });

  // Harm: a refused read anew is taken as read, and the person believes the board shows what the tracker holds.
  testWidgets('a refused read anew is said, and a store read only whole takes the action off the board', (
    tester,
  ) async {
    final source = _Source(_board())
      ..itemRefreshFailure = const PlanningRefusal('NotOffered', {}, 'This store is read whole.', true);
    final plans = await _showBoard(tester, source);
    final board = plans.boards.selected!;

    expect(await board.readAnew('S1'), isFalse, reason: 'not read');
    expect(board.actionProblem, isNotNull, reason: 'the refusal is said');
    expect(board.readAnewUnavailable('S1'), isNotNull, reason: 'not offered again on this board');
  });

  // Harm: a refused priority stays pending or holds the board's other actions, so the person sees a priority the
  // store does not hold, or cannot act again.
  testWidgets('a refused issue priority ends the action and is no longer pending', (tester) async {
    final source = _Source(_board())
      ..issuePriorityFailure = const PlanningRefusal('MoveNotAllowed', {}, 'The story is held.');
    final plans = await _showBoard(tester, source);
    final board = plans.boards.selected!;
    final issue = board.stories.expand((story) => story.issues).firstWhere((each) => each.id == 'I1');

    expect(await board.setIssuePriority(issue, 'Highest'), isFalse, reason: 'not saved');
    expect(board.pendingIssuePriorities, isEmpty, reason: 'nothing pending');
    expect(board.actionBusy, isFalse, reason: 'the action ended');
    expect(board.actionProblem, isNotNull, reason: 'the refusal is said');
    expect(board.issuePriorityUnavailable(issue, 'Highest'), isNull, reason: 'it may be chosen again');
  });

  // Harm: an issue's priority saved but not yet on the board is offered again, as if nothing had been chosen.
  testWidgets('a saved issue priority stays pending until a board carries it', (tester) async {
    final source = _Source(_board());
    final plans = await _showBoard(tester, source);
    final board = plans.boards.selected!;
    final issue = board.stories.expand((story) => story.issues).firstWhere((each) => each.id == 'I1');

    expect(await board.setIssuePriority(issue, 'Highest'), isTrue, reason: 'saved');
    expect(board.pendingIssuePriorities, {'I1': 'Highest'}, reason: 'pending until the board carries it');
    expect(board.issuePriorityUnavailable(issue, 'Highest'), isNotNull, reason: 'the same choice is not offered');
    source.send('demo');
    await settle(tester);
    expect(board.pendingIssuePriorities, isEmpty, reason: 'the board carries it');
  });

  // Harm: a read anew runs twice at once for one item, or holds the others.
  testWidgets('a read anew is held while the same item is read', (tester) async {
    final held = Completer<void>();
    final source = _HeldRefresh(_board(), held);
    final plans = await _showBoard(tester, source);
    final board = plans.boards.selected!;

    final first = board.readAnew('S1');
    expect(board.readingAnew('S1'), isTrue, reason: 'under way');
    expect(board.readAnewUnavailable('S1'), isNotNull, reason: 'not twice at once');
    expect(board.readAnewUnavailable('S2'), isNull, reason: 'another item may be read anew meanwhile');
    held.complete();
    expect(await first, isTrue, reason: 'read');
    expect(board.readAnewUnavailable('S1'), isNull, reason: 'offered again once it ended');
  });

  // Harm: an issue in no story can have no priority set, or one set elsewhere than on itself.
  test('an issue in no story takes its priority, and its story is raised for one in a story', () async {
    final source = MockPlanningSource()
      ..boards['demo'] = {
        ..._board(),
        'issues': [
          {'id': 'I9', 'repository': 'repo', 'title': 'Loose', 'state': 'Backlog', 'blockedBy': <String>[]},
        ],
      };
    final loose = mockItemVersions(source.boards['demo']!)['I9']!;
    await source.setIssuePriority('demo', 'I9', 'Low', {'I9': loose});
    final board = source.boards['demo']!;
    expect(
      (board['issues'] as List).cast<Map<String, dynamic>>().single['priority'],
      'Low',
      reason: 'set on the issue in no story',
    );
    final i1 = mockItemVersions(board)['I1']!;
    await source.setIssuePriority('demo', 'I1', 'Highest', {'I1': i1});
    expect(mockPlanningStory(source.boards['demo']!, 'S1')!['priority'], 'Highest', reason: 'its story is raised');
  });

  // Harm: the story page offers no way to see a change made by hand on the tracker.
  testWidgets('the story page\'s Read anew has the planner read the story anew', (tester) async {
    final source = MockPlanningSource()..boards['demo'] = _board();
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

    await tester.tap(find.byKey(const Key('planning-story-read-anew S1')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 10)));
    await settle(tester);

    expect(source.itemRefreshes, [('demo', 'S1')], reason: 'one read anew, of the story shown');
  });
}

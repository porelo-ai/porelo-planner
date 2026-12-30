import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;
import 'package:porelo_contracts_planner/planner.dart' as planner show State;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';
import 'support/whole_answers.dart';
import 'support/whole_work.dart';

/// A workflow whose review state is named by its work rule alone, so nothing may know it by the name Review.
const _workflow = [
  {'name': 'Backlog', 'kind': 'WAITING'},
  {'name': 'Implementing', 'kind': 'WORKING'},
  {'name': 'Approval', 'kind': 'REVIEW'},
  {'name': 'Finished', 'kind': 'CLOSED'},
];

Map<String, dynamic> _issue(String id, String state, {List<String> blockedBy = const [], num? minutesLeft}) => {
  'id': id,
  'repository': 'repo',
  'title': 'An issue',
  'state': state,
  'size': 'S',
  'blockedBy': blockedBy,
  'minutesLeft': ?minutesLeft,
};

Map<String, dynamic> _story(String id, String state, List<Map<String, dynamic>> issues, {bool whole = true}) => {
  'id': id,
  'title': 'Story $id',
  'state': state,
  'priority': 'High',
  'issues': issues,
  'warnings': [
    if (!whole) {'kind': 'AlsoNeedsNotOnBoard', 'text': 'A line names no issue the board shows.'},
  ],
};

/// Stories with a blocked backlog issue, with review only, with an issue being built, with an issue the board does not
/// hold, and with one free in the backlog.
Map<String, dynamic> _board() => {
  'revision': 'r1',
  'states': _workflow,
  // A phase per state, so every card stands in view side by side.
  'phases': [
    for (final state in _workflow)
      {
        'name': state['name'],
        'states': [state['name']],
      },
  ],
  'work': [
    wholeWorkRule({
      'state': 'Implementing',
      'from': ['Backlog'],
      'done': 'Approval',
      'per': 'ISSUE',
      'modes': <String>[],
      'order': '',
    }),
  ],
  'faults': <Object>[],
  'repositories': ['repo'],
  'stories': [
    _story('SB', 'Backlog', [
      _issue('SB-1', 'Backlog', blockedBy: ['SI-1'], minutesLeft: 30),
    ]),
    _story('SR', 'Approval', [_issue('SR-1', 'Approval'), _issue('SR-2', 'Approval')]),
    _story('SI', 'Implementing', [_issue('SI-1', 'Implementing', minutesLeft: 90)]),
    _story('SN', 'Backlog', [_issue('SN-1', 'Backlog')], whole: false),
    _story('SU', 'Backlog', [_issue('SU-1', 'Backlog')]),
  ],
};

late MachinePlans _boards;

Future<(MockPlanningSource, TestHost)> _show(WidgetTester tester, {PlanningPlace place = const BoardPlace()}) async {
  tester.view
    ..physicalSize = const Size(1600, 1400)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final source = MockPlanningSource()..boards['demo'] = _board();
  final host = TestHost()..go(place);
  host.history.clear();
  final plans = MachinePlans(FakePlanningClient([provider('local', source)]));
  _boards = plans;
  addTearDown(() async {
    plans.dispose();
    await source.end();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: planningView(plans: plans, host: host),
      ),
    ),
  );
  await tester.pumpAndSettle();
  return (source, host);
}

String _text(WidgetTester tester, String key) {
  final widget = tester.widget(find.byKey(Key(key)));
  return switch (widget) {
    Text(:final data?) => data,
    Text(:final textSpan?) => textSpan.toPlainText(),
    _ => throw StateError('$key is no text'),
  };
}

void main() {
  // Harm: new issues disappear from the Idea filter when New is placed as an unknown state.
  test('the New state belongs to the idea kind', () {
    expect(
      planningStateKind(planner.State.fromJson(wholeState({'name': 'New', 'kind': 'WAITING'})), const {}),
      StateGroup.idea,
      reason: 'the workflow first state belongs in the Idea filter',
    );
  });

  final snapshot = boardRead(_board());
  final filter = WorkflowFilter(
    snapshot.states,
    planningReviewStates(snapshot),
    storyReview: planningStoryReviewState(snapshot),
    issues: snapshot.stories.expand((story) => story.issues),
  );
  final stories = {for (final story in snapshot.stories) story.id: story};

  // Harm: a story whose only issue is blocked missing from Blocked, or counted under Backlog, so the person
  // misses blocked work or looks for it in the wrong place.
  test('a blocked backlog issue counts under Blocked and not under its state', () {
    expect(filter.matches(stories['SB']!, PlanningFilter.blocked), isTrue, reason: 'its issue is blocked');
    expect(filter.matches(stories['SB']!, PlanningFilter.backlog), isFalse, reason: 'it counts as blocked only');
  });

  // Harm: Needs your review keeping the wrong stories on a workflow whose review state is not named Review.
  // Harm: a story counted as needing review for issues in review while the story itself is not, though only a
  // story as a whole can be tested, so the count promises reviews that cannot be made.
  test('Needs your review keeps the stories in the state the work rules end in, never by the name Review', () {
    expect(filter.review, {'Approval'}, reason: 'the state the workflow marks for review');
    expect(filter.storyReview, 'Approval', reason: 'the story waits there for review');
    expect(filter.matches(stories['SR']!, PlanningFilter.review), isTrue, reason: 'the story stands in Approval');
    final unread = Story.fromJson(wholeStory(_story('SY', 'Approval', [], whole: false)));
    expect(filter.keeps(unread, PlanningFilter.review), isTrue, reason: 'its state alone says it waits for review');
    expect(filter.counts([unread])[PlanningFilter.review]?.stories, 1, reason: 'counted without its issues');
    expect(filter.counts([unread])[PlanningFilter.review]?.partial, isFalse, reason: 'the count is exact');
    final ruleless = WorkflowFilter(snapshot.states, const {});
    expect(ruleless.usable(PlanningFilter.review), isFalse, reason: 'a workflow without work has no review state');
    final building = Story.fromJson(wholeStory(_story('SX', 'Implementing', [_issue('SX-1', 'Approval')])));
    expect(
      filter.matches(building, PlanningFilter.review),
      isFalse,
      reason: 'issues in review under a story still being built are no story to review',
    );
    expect(filter.matches(stories['SI']!, PlanningFilter.review), isFalse, reason: 'nothing waits for review');
    expect(filter.matches(stories['SI']!, PlanningFilter.implementing), isTrue, reason: 'its issue is being built');
  });

  // Harm: a story whose issues are not all known counted as having none, so its work is lost unseen.
  test('a story whose issues are not all known is in no count over issues and marks the counts partial', () {
    final unknown = stories['SN']!;
    expect(filter.matches(unknown, PlanningFilter.backlog), isNull, reason: 'an issue of it may be missing');
    expect(filter.keeps(unknown, PlanningFilter.backlog), isFalse, reason: 'what is not known matches nothing');
    final counts = filter.counts(snapshot.stories);
    expect(counts[PlanningFilter.backlog]?.stories, 1, reason: 'SU, neither the blocked nor the unknown one');
    expect(counts[PlanningFilter.backlog]?.partial, isTrue, reason: 'one story could not be told');
    expect(counts[PlanningFilter.blocked]?.stories, 1, reason: 'SB alone');
  });

  // Harm: a filter for a state group the workflow lacks kept, showing an empty board as if nothing matched.
  test('a state group the workflow has no state for cannot be used', () {
    expect(filter.usable(PlanningFilter.estimated), isFalse, reason: 'no state is estimated');
    expect(filter.usable(PlanningFilter.backlog), isTrue, reason: 'Backlog is one');
    expect(filter.filters, isNot(contains(PlanningFilter.estimated)), reason: 'the row shows only usable filters');
  });

  // Harm: a state the workflow names itself read as one it is not.
  test('a state the screen cannot place is of no known kind', () {
    expect(
      planningStateKind(planner.State.fromJson(wholeState({'name': 'Waiting on legal', 'kind': 'WAITING'})), const {}),
      StateGroup.other,
      reason: 'a state the screen cannot place gets the neutral mark',
    );
  });

  // Harm: the window's Needs you opening a board that still shows every story, or a tap on a filter lost from the
  // window's history, so Back and a restart do not keep it.
  testWidgets('the place\'s filter keeps only matching cards, and a tap reports the filter through go', (tester) async {
    final (_, host) = await _show(tester, place: const BoardPlace(filter: PlanningFilter.review));

    expect(find.byKey(const Key('planning-card SR')), findsOneWidget, reason: 'it waits for review');
    for (final other in ['SB', 'SI', 'SN', 'SU']) {
      expect(find.byKey(Key('planning-card $other')), findsNothing, reason: '$other has nothing to review');
    }
    expect(
      _text(tester, 'planning-segment-count review'),
      startsWith('1'),
      reason: 'one story, not the two issues in review, and the state alone tells it',
    );

    await tester.tap(find.byKey(const Key('planning-segment blocked')));
    await tester.pumpAndSettle();

    expect((host.history.last as BoardPlace).filter, PlanningFilter.blocked, reason: 'the window holds the new filter');
    expect(find.byKey(const Key('planning-card SB')), findsOneWidget, reason: 'its issue is blocked');
    expect(find.byKey(const Key('planning-card SR')), findsNothing, reason: 'nothing of it is blocked');

    await tester.tap(find.byKey(const Key('planning-stories')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('planning-filter all')));
    await tester.pumpAndSettle();
    expect((host.history.last as BoardPlace).filter, isNull, reason: 'All clears the filter');
    expect(find.byKey(const Key('planning-card SN')), findsOneWidget, reason: 'every story again');
  });

  // Harm: a story opened from a filtered board returning to the bare board, losing what the person chose.
  testWidgets('a story opened from a filtered board keeps the filter for the way back', (tester) async {
    final (_, host) = await _show(tester, place: const BoardPlace(filter: PlanningFilter.implementing));

    await tester.tap(find.byKey(const Key('planning-story SI')));
    await tester.pumpAndSettle();
    expect(host.place.story, 'SI', reason: 'the story is open');
    expect(
      (host.place as BoardPlace).filter,
      PlanningFilter.implementing,
      reason: 'the filter stays on the story place',
    );

    await tester.tap(find.byKey(const Key('planning-crumb 0')));
    await tester.pumpAndSettle();
    expect(host.place.story, isNull, reason: 'back on the board');
    expect((host.place as BoardPlace).filter, PlanningFilter.implementing, reason: 'the board it came from, filtered');
  });

  // Harm: a filter the screen cannot use kept by the window, so the board stays empty and the window's place lies.
  testWidgets('a filter the workflow cannot use falls back to none, reported through go', (tester) async {
    final (_, host) = await _show(tester, place: const BoardPlace(filter: PlanningFilter.estimated));

    expect(host.history, isNotEmpty, reason: 'the screen reported the fallback');
    expect((host.history.last as BoardPlace).filter, isNull, reason: 'no filter');
    expect(find.byKey(const Key('planning-card SB')), findsOneWidget, reason: 'every story is shown');
  });

  // Harm: the last counts shown as current once the board stopped answering, so a count reads as what is open now.
  testWidgets('a stale board tells no count as known and hides no story by it', (tester) async {
    final (source, _) = await _show(tester, place: const BoardPlace(filter: PlanningFilter.review));
    expect(_text(tester, 'planning-segment-count review'), contains('1'), reason: 'SR stands in review');
    expect(_text(tester, 'planning-card-left SR'), isNotEmpty, reason: 'a card tells its figures');

    source.fail(StateError('gone'));
    await tester.pumpAndSettle();

    for (final key in ['planning-segment-count review', 'planning-segment-count blocked']) {
      expect(_text(tester, key), isNot(matches(RegExp(r'\d'))), reason: '$key is not known now');
    }
    expect(find.byKey(const Key('planning-card-left SR')), findsNothing, reason: 'the card tells no figure');
    expect(find.byKey(const Key('planning-card SB')), findsOneWidget, reason: 'no story is hidden by old counts');
  });

  // Harm: a card hiding where its story's issues stand and what is left, or reading 0 or no time for a story whose
  // issues or minutes nobody knows, so the person plans on figures that are not there.
  testWidgets('each card counts its own issues and reads unknown figures as unknown', (tester) async {
    await _show(tester);
    expect(find.byKey(const Key('planning-card-badge SB blocked')), findsOneWidget, reason: 'its issue is blocked');
    expect(find.byKey(const Key('planning-card-badge SB backlog')), findsNothing, reason: 'it counts as blocked only');
    expect(find.byKey(const Key('planning-card-badge SI implementing')), findsOneWidget, reason: 'its issue is built');
    expect(
      find.byKey(const Key('planning-card-badge SR review')),
      findsOneWidget,
      reason: 'its issues wait for review',
    );
    expect(_text(tester, 'planning-card-left SB'), '1 open · 1 S', reason: 'one issue of size S left');
    expect(_text(tester, 'planning-card-time SI'), '≈ 1 h 30', reason: 'the minutes left of its issue');
    expect(_text(tester, 'planning-card-left SR'), 'Nothing left to build', reason: 'review is not left to build');
    expect(_text(tester, 'planning-card-time SR'), isEmpty, reason: 'nothing left to build, so no time');
    expect(_text(tester, 'planning-card-time SU'), isNot(matches(RegExp(r'\d'))), reason: 'its minutes are unknown');
    expect(find.byKey(const Key('planning-card-left SN')), findsNothing, reason: 'its issues are not all known');
    expect(_text(tester, 'planning-card-open SN'), isNot(matches(RegExp(r'\d'))), reason: 'nothing told as known');
  });

  // Harm: a story whose issue waits in a state no work rule measures counted as being built, or a working state the
  // screen does not know by name left out of Implementing.
  test('being built follows the working kind alone, never a state\'s name', () {
    expect(
      planningStateKind(planner.State.fromJson(wholeState({'name': 'Rework', 'kind': 'WAITING'})), const {}),
      isNot(StateGroup.implementing),
      reason: 'a waiting state named Rework',
    );
    expect(
      planningStateKind(planner.State.fromJson(wholeState({'name': 'Polishing', 'kind': 'WORKING'})), const {}),
      StateGroup.implementing,
      reason: 'a working state of any name',
    );
  });

  // Harm: a count once known turns into "?" while a move is out, so it goes blank on every move.
  testWidgets('a move under way keeps the counts known before it', (tester) async {
    final (source, _) = await _show(tester);
    expect(_text(tester, 'planning-segment-count blocked'), '1+', reason: 'SB, and SN is not known');

    source.moveHeld = Completer<void>();
    unawaited(_boards.boards.selected!.moveIssue('SU-1', 'Approval'));
    await tester.pump();
    await tester.pump();

    expect(_text(tester, 'planning-segment-count blocked'), '1+', reason: 'the count known before the move');
    source.moveHeld!.complete();
    await tester.pumpAndSettle();
  });

  // Harm: the board keeps a story under Blocked after its blocker, which stands in another story, was built.
  testWidgets('a story leaves Blocked once its blocker in another story is in review', (tester) async {
    await _show(tester, place: const BoardPlace(filter: PlanningFilter.blocked));
    expect(find.byKey(const Key('planning-card SB')), findsOneWidget, reason: 'SI-1 is being built');

    await tester.runAsync(() => _boards.boards.selected!.moveIssue('SI-1', 'Approval'));
    await tester.pumpAndSettle();

    expect(find.byKey(const Key('planning-card SB')), findsNothing, reason: 'SI-1 holds nothing back any more');
  });
}

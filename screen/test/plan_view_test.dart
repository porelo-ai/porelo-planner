import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/hooks.dart';
import 'package:porelo_planning/src/block/block_place.dart';
import 'package:porelo_planning/src/client.dart';
import 'package:porelo_planning/src/plan/plan_gantt.dart';
import 'package:porelo_planning/src/plan/plan_read.dart';
import 'package:porelo_planning/src/plan/plan_view.dart';
import 'package:porelo_planning/src/planning_board.dart';

import 'support/story_work_support.dart';

/// The planner's mock plan, over the mock board's own made-up stories and issues.
Map<String, dynamic> _plan() =>
    jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>;

/// A board of the mock's stories whose source serves [plan], or no plan.
Future<(MockPlanningSource, PlanningBoard)> _board(WidgetTester tester, {Map<String, dynamic>? plan}) async {
  final source = MockPlanningSource();
  source.boards['demo'] = mockPlanningBoard();
  if (plan != null) source.plans['demo'] = plan;
  final board = PlanningBoard(source, 'demo');
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  return (source, board);
}

/// The plan view of [board] at [width], at 90 minutes into the mock plan.
Future<void> _show(WidgetTester tester, PlanningBoard board, {double width = 1600, VoidCallback? onStartWork}) async {
  tester.view
    ..physicalSize = Size(width, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final start = PlanRead.from(_plan()).placements.first.start!;
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningPlanView(
          board: board,
          now: () => start.add(const Duration(minutes: 90)),
          onStartWork: onStartWork,
        ),
      ),
    ),
  );
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
  await settle(tester);
}

void main() {
  // Harm: the window has no way to the plan, or a place naming it opens the board.
  test('the block names a Plan view, kept in the text of its place', () {
    expect(PlanningView.values, contains(PlanningView.plan));
    final text = planningPlaceWritten(const PlanningPlace(project: 'demo', view: PlanningView.plan));
    expect(planningPlaceOf(text).view, PlanningView.plan);
  });

  // Harm: the plan the planner computed is not what the person sees, by lane and name.
  testWidgets('draws the planner\'s plan with a row per agent and its name', (tester) async {
    final (_, board) = await _board(tester, plan: _plan());
    await _show(tester, board);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    expect(find.text('The mock round'), findsOneWidget);
    for (final lane in ['Core', 'Gorge', 'Machines', 'Frontend', 'Matrix']) {
      expect(find.text(lane), findsOneWidget, reason: lane);
    }
  });

  // Harm: a click on a step shows nothing, the way back to its issue and story is missing, or the chart jumps.
  testWidgets('a step\'s bar opens it beside the chart, its crumbs open its issue and its story', (tester) async {
    final (_, board) = await _board(tester, plan: _plan());
    await _show(tester, board);
    final chart = tester.getTopLeft(find.byKey(const Key('plan-gantt')));
    // The first bar of the first row is the step B540.1 of B540.
    await tester.tapAt(chart + const Offset(30, PlanGantt.axisHeight + 18));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(find.byKey(const Key('plan-panel')), findsOneWidget);
    expect(find.byKey(const Key('plan-crumb story')), findsOneWidget);
    expect(find.byKey(const Key('plan-crumb parent')), findsOneWidget);
    expect(tester.widget<Text>(find.byKey(const Key('plan-crumb issue'))).data, 'B540.1');
    expect(tester.getTopLeft(find.byKey(const Key('plan-gantt'))), chart, reason: 'the chart stays where it was');
    await tester.tap(find.byKey(const Key('plan-crumb parent')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(tester.widget<Text>(find.byKey(const Key('plan-crumb issue'))).data, 'B540');
    await tester.tap(find.byKey(const Key('plan-crumb story')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(find.byKey(const Key('plan-crumb issue')), findsNothing);
  });

  // Harm: the screen lays the plan itself, so the person sees an order the planner never computed.
  testWidgets('a story moved down is sent to the planner as the order and its plan read anew', (tester) async {
    final (source, board) = await _board(tester, plan: _plan());
    await _show(tester, board);
    await tester.tap(find.byKey(const Key('plan-show-details')));
    await settle(tester);
    final before = PlanRead.from(_plan());
    final first = ([...before.stories]..sort((a, b) => a.end.compareTo(b.end))).first.story;
    final reads = source.planReads;
    await tester.tap(find.byKey(Key('plan-story-down $first')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(source.planOrders.single.first, isNot(first));
    expect(source.planOrders.single[1], first);
    expect(source.planReads, reads + 1, reason: 'the plan the planner answers is drawn');
  });

  // Harm: after a refused order every further press sends the same stale revision, and the plan never moves again.
  testWidgets('an order refused as changed reads the plan again, and the next press is taken', (tester) async {
    final (source, board) = await _board(tester, plan: _plan());
    await _show(tester, board);
    await tester.tap(find.byKey(const Key('plan-show-details')));
    await settle(tester);
    // Another writer moved the plan on since the view read it.
    source.plans['demo']!['revision'] = (source.plans['demo']!['revision'] as int) + 5;
    final first = ([...PlanRead.from(_plan()).stories]..sort((a, b) => a.end.compareTo(b.end))).first.story;
    final reads = source.planReads;
    await tester.tap(find.byKey(Key('plan-story-down $first')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(source.planOrders, isEmpty, reason: 'the stale order was refused');
    expect(source.planReads, reads + 1, reason: 'the refusal reads the plan again');
    expect(find.byKey(const Key('plan-order-refused')), findsOneWidget, reason: 'the person is told');
    await tester.tap(find.byKey(Key('plan-story-down $first')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(source.planOrders, hasLength(1), reason: 'the press on the plan read again is taken');
  });

  // Harm: the plan the view shows stays behind a board the planner read anew.
  testWidgets('a board read anew reads the plan again', (tester) async {
    final (source, board) = await _board(tester, plan: _plan());
    await _show(tester, board);
    final reads = source.planReads;
    source.push('demo', {...mockPlanningBoard(), 'revision': 'moved-on'});
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(source.planReads, greaterThan(reads));
  });

  // Harm: a refusal that is the planner's answer is shown as its silence, so the person waits for nothing; an error
  // of another kind leaves the view as if the read went well.
  testWidgets('a read refused by the planner says why, and an error of another kind is shown', (tester) async {
    final (source, board) = await _board(tester, plan: _plan());
    await _show(tester, board);
    source.planReadError = PlanningRefusal('RecordUnavailable', const {}, 'The plan\'s record cannot be read.');
    await tester.tap(find.byKey(const Key('plan-read-again')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    final said = tester.widget<Text>(find.byKey(const Key('plan-stale'))).data!;
    expect(said, contains('The plan\'s record cannot be read.'));
    expect(said, isNot(contains('did not answer')));
    source.planReadError = StateError('broken');
    await tester.tap(find.byKey(const Key('plan-read-again')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(tester.widget<Text>(find.byKey(const Key('plan-stale'))).data, contains('broken'));
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget, reason: 'the last picture stays');
  });

  // Harm: a project without a plan shows an empty chart or an error, with no way to start.
  testWidgets('no plan says so and offers Start work', (tester) async {
    final (_, board) = await _board(tester);
    var started = 0;
    await _show(tester, board, onStartWork: () => started++);
    expect(find.byKey(const Key('plan-none')), findsOneWidget);
    await tester.tap(find.byKey(const Key('plan-start-work')));
    expect(started, 1);
  });

  // Harm: a planner gone for a moment blanks the picture the person was reading.
  testWidgets('a lost planner leaves the last picture with the time it was read', (tester) async {
    final (source, board) = await _board(tester, plan: _plan());
    await _show(tester, board);
    source.planUnreachable = true;
    await tester.tap(find.byKey(const Key('plan-read-again')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    expect(tester.widget<Text>(find.byKey(const Key('plan-stale'))).data, contains('as read at'));
  });

  // Harm: an ended plan looks like the running one, or cannot be read at all.
  testWidgets('an ended plan is drawn and marked ended', (tester) async {
    final (_, board) = await _board(tester, plan: {..._plan(), 'state': 'ENDED'});
    await _show(tester, board);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    expect(find.byKey(const Key('plan-ended')), findsOneWidget);
    await tester.tap(find.byKey(const Key('plan-show-details')));
    await settle(tester);
    final last = PlanRead.from(_plan()).stories.map((s) => s.story).last;
    expect(
      tester.widget<IconButton>(find.byKey(Key('plan-story-up $last'))).onPressed,
      isNull,
      reason: 'an ended plan takes no new order',
    );
  });

  // Harm: an issue of no story in the plan opens as a story that does not exist, or its ends read as a story's.
  // Harm: an answer that breaks the contract by naming both a story and an issue is shown as a story.
  test('a plan story naming both a story and an issue is refused', () {
    final plan = _plan();
    final stories = (plan['stories'] as List).cast<Map<String, dynamic>>();
    stories.first['issue'] = 'B900';
    expect(() => PlanRead.from(plan), throwsFormatException);
  });

  testWidgets('an issue of no story opens under no story, and its ends name it by its reference', (tester) async {
    final read = PlanRead.from(_plan());
    final alone = read.stories.singleWhere((end) => end.alone);
    expect((alone.story, alone.short), ('B900', 'B900'));
    expect(read.placements.singleWhere((placed) => placed.group == 'B900').story, 'B900', reason: 'its own key');
    final (_, board) = await _board(tester, plan: _plan());
    await _show(tester, board, width: 390);
    await tester.tap(find.byKey(const Key('plan-list B900')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(find.byKey(const Key('plan-panel')), findsOneWidget);
    expect(tester.widget<Text>(find.byKey(const Key('plan-crumb story'))).data, 'No story');
    expect(tester.widget<Text>(find.byKey(const Key('plan-crumb issue'))).data, 'B900');
    expect(tester.takeException(), isNull);
  });

  // Harm: a narrow window cuts the chart, and issues on its right go unseen.
  testWidgets('a narrow window shows every placement in a list', (tester) async {
    final (_, board) = await _board(tester, plan: _plan());
    await _show(tester, board, width: 390);
    expect(find.byKey(const Key('plan-list')), findsOneWidget);
    expect(find.byKey(const Key('plan-gantt')), findsNothing);
    for (final placed in PlanRead.from(_plan()).placements) {
      expect(find.byKey(Key('plan-list ${placed.group}')), findsOneWidget, reason: placed.group);
    }
    // Harm: a line of the list opens nothing, though it says it opens as a bar does.
    final step = PlanRead.from(_plan()).placements.singleWhere((p) => p.step != null);
    await tester.tap(find.byKey(Key('plan-list ${step.group}')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(find.byKey(const Key('plan-panel')), findsOneWidget);
    expect(tester.getSize(find.byKey(const Key('plan-panel'))).width, 390, reason: 'the whole width');
    await tester.tap(find.byKey(const Key('plan-panel-close')));
    await settle(tester);
    expect(find.byKey(const Key('plan-panel')), findsNothing);
  });

  testWidgets('the view reads the plan\'s events and durations with the plan, and says when they could not be read', (
    tester,
  ) async {
    // Harm: the shifts and late marks are silently missing, so the person reads a plan on time that is not.
    final (source, board) = await _board(tester, plan: _plan());
    source.planEvents['demo'] = [
      {
        'revision': 1,
        'at': '2026-01-01T14:01:00Z',
        'kind': 'PLACED',
        'maker': {'kind': 'PLANNER'},
        'reason': {'code': 'LANE_FREE', 'text': 'No other group could start.'},
        'subject': 'ST291:B540',
        'change': <String, dynamic>{},
      },
    ];
    await _show(tester, board);
    await tester.tap(find.byKey(const Key('plan-show-events')));
    await settle(tester);
    expect(find.textContaining('No other group could start.'), findsOneWidget);
    source.planEventsRefused['demo'] = const PlanningRefusal('BadAnswer', {}, 'cannot be read');
    await tester.tap(find.byKey(const Key('plan-read-again')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(find.byKey(const Key('plan-events-failed')), findsOneWidget);
    expect(find.byKey(const Key('plan-durations-failed')), findsNothing, reason: 'the durations were read');
    source.planEventsRefused.remove('demo');
    source.durationsRefused['demo'] = const PlanningRefusal('BadAnswer', {}, 'cannot be read');
    await tester.tap(find.byKey(const Key('plan-read-again')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(find.byKey(const Key('plan-events-failed')), findsNothing);
    expect(find.byKey(const Key('plan-durations-failed')), findsOneWidget);
    expect(find.textContaining('No other group could start.'), findsOneWidget, reason: 'the events still show');
  });
}

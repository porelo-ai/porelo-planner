import 'dart:convert';
import 'dart:io';

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/hooks.dart';
import 'package:porelo_planning/src/block/block_place.dart';
import 'package:porelo_planning/src/client.dart';
import 'package:porelo_planning/src/plan/plan_gantt.dart';
import 'package:porelo_planning/src/plan/plan_read.dart';
import 'package:porelo_planning/src/plan/plan_view.dart';
import 'package:porelo_planning/src/planning_board.dart';

import 'support/plan_support.dart';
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

/// The plan view of [board] at [width], at [at], or else at 90 minutes into the mock plan.
Future<void> _show(WidgetTester tester, PlanningBoard board, {double width = 1600, DateTime? at}) async {
  tester.view
    ..physicalSize = Size(width, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final start = PlanRead.from(_plan()).placements.first.start!;
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningPlanView(board: board, now: () => at ?? start.add(const Duration(minutes: 90))),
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
    // The order names the plan's issues by their groups, each story's together.
    final owners = <String>[];
    for (final group in source.planOrders.single) {
      if (!owners.contains(group.split(':').first)) owners.add(group.split(':').first);
    }
    expect(owners.first, isNot(first));
    expect(owners[1], first);
    expect(find.byKey(const Key('plan-order-refused')), findsNothing, reason: 'the order was taken');
    expect(source.plans['demo']!['revision'], before.revision + 1, reason: 'the plan moved one revision on');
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
    final held = source.plans['demo']!['revision'] as int;
    await tester.tap(find.byKey(Key('plan-story-down $first')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(source.planOrders, hasLength(1), reason: 'the press on the plan read again is taken');
    expect(find.byKey(const Key('plan-order-refused')), findsNothing, reason: 'the second order was taken');
    expect(source.plans['demo']!['revision'], held + 1, reason: 'the plan moved one revision on');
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

  // Harm: a project without a plan shows an empty chart or an error, or offers Start work as if it made a plan,
  // though a Start on a story enters no plan.
  testWidgets('no plan says so and offers no Start work', (tester) async {
    final (_, board) = await _board(tester);
    await _show(tester, board);
    expect(find.byKey(const Key('plan-none')), findsOneWidget);
    expect(find.text('Start work'), findsNothing);
    expect(find.text('A plan is made when work starts on its stories.'), findsNothing);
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
  group('a change in the picture', () {
    /// Half an hour into [smallPlanJson].
    final at = DateTime.utc(2026, 1, 1, 8, 30);

    /// Drags the first bar of the first row to the row's right end, with a mouse, and waits for the plan read anew.
    Future<void> dragFirstToEnd(WidgetTester tester) async {
      final chart = tester.getTopLeft(find.byKey(const Key('plan-gantt')));
      final width = tester.getSize(find.byKey(const Key('plan-gantt'))).width;
      const y = PlanGantt.axisHeight + PlanGantt.rowHeight / 2;
      await tester.dragFrom(chart + const Offset(30, y), Offset(width - 36, 0), kind: PointerDeviceKind.mouse);
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await settle(tester);
    }

    // Harm: a moved bar never reaches the planner, or lands on a plan revision the person never saw.
    testWidgets('a bar dragged sends the plan\'s issues in the new order on the revision seen', (tester) async {
      final (source, board) = await _board(tester, plan: smallPlanJson());
      await _show(tester, board, at: at);
      final reads = source.planReads;
      await dragFirstToEnd(tester);
      expect(source.planOrders, [
        ['ST9:A1', 'B900'],
      ]);
      expect(source.plans['demo']!['revision'], 4, reason: 'taken on the revision 3 the view read');
      expect(source.planReads, reads + 1, reason: 'the plan the planner answers is drawn');
      expect(find.byKey(const Key('plan-undo-moves')), findsOneWidget);
    });

    // Harm: a stale revision loses the person's move without a word, or every later move is refused too.
    testWidgets('a move refused as changed is named, the plan read again and the next move taken', (tester) async {
      final (source, board) = await _board(tester, plan: smallPlanJson());
      await _show(tester, board, at: at);
      source.plans['demo']!['revision'] = 8;
      await dragFirstToEnd(tester);
      expect(source.planOrders, isEmpty);
      final words = tester.widget<Text>(find.byKey(const Key('plan-order-refused'))).data!;
      expect(words, contains('Moving B900 was not made: the plan changed since it was read'));
      await dragFirstToEnd(tester);
      expect(source.planOrders, hasLength(1), reason: 'the move on the plan read again is taken');
    });

    // Harm: the person cannot pick issues of two stories and of no story for a plan of their own, or a release
    // changes the plan that runs.
    testWidgets('issues picked of a story and of no story make a draft, which is released into a plan', (tester) async {
      final plan = smallPlanJson();
      (plan['placements'] as List).removeAt(0);
      (plan['stories'] as List).removeAt(1);
      final (source, board) = await _board(tester, plan: plan);
      await _show(tester, board, at: at);
      await tester.tap(find.byKey(const Key('plan-add')));
      await settle(tester);
      await tester.enterText(find.byKey(const Key('plan-pick-search')), 'SL35');
      await settle(tester);
      await tester.tap(find.byKey(const Key('plan-pick-story ST2')));
      await tester.enterText(find.byKey(const Key('plan-pick-search')), 'B900');
      await settle(tester);
      expect(find.text('No story'), findsOneWidget, reason: 'an issue of no story stands in a group of its own');
      await tester.tap(find.byKey(const Key('plan-pick-story no story')));
      await settle(tester);
      await tester.tap(find.byKey(const Key('plan-pick-add')));
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await settle(tester);
      expect(source.drafts['demo'], isNotNull);
      expect(find.byKey(const Key('plan-draft')), findsOneWidget, reason: 'the draft is shown');
      await tester.tap(find.byKey(const Key('plan-draft-release')));
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await settle(tester);
      expect(source.releasedPlans['demo'], hasLength(1));
      expect(
        {for (final placed in source.releasedPlans['demo']!.single['placements'] as List) (placed as Map)['group']},
        {'ST2:SL35', 'B900'},
      );
      expect(find.byKey(const Key('plan-draft-words')), findsOneWidget);
      expect(source.plans['demo']!['revision'], 3, reason: 'the running plan is left as it is');
      expect(find.text('The small round'), findsOneWidget, reason: 'the running plan is drawn again');
    });
  });

  group('a narrow window', () {
    /// Half an hour into [smallPlanJson].
    final at = DateTime.utc(2026, 1, 1, 8, 30);
    const longName =
        'The round that brings the split of app-base and app-model to its end, with the wire and core split after it';

    /// Expects the text drawn by [finder] whole: not cut to its lines and inside the window's [width].
    void whole(WidgetTester tester, Finder finder, double width) {
      final paragraph = tester.renderObject<RenderParagraph>(
        find.descendant(of: finder, matching: find.byType(RichText)).first,
      );
      expect(paragraph.didExceedMaxLines, isFalse, reason: paragraph.text.toPlainText());
      final box = tester.getRect(finder);
      expect(box.right, lessThanOrEqualTo(width), reason: '${paragraph.text.toPlainText()} at $box');
    }

    // Harm: a long plan name runs off the window, cut, and pushes the line beside it out, as at 560 it did.
    testWidgets('a long plan name wraps at 560, and its line stays whole', (tester) async {
      final (_, board) = await _board(tester, plan: smallPlanJson()..['name'] = longName);
      await _show(tester, board, width: 560, at: at);
      expect(tester.takeException(), isNull, reason: 'nothing overflows');
      expect(find.text(longName), findsOneWidget);
      whole(tester, find.byKey(const Key('plan-name')), 560);
      whole(tester, find.byKey(const Key('plan-summary')), 560);
      expect(tester.widget<Text>(find.byKey(const Key('plan-summary'))).data, contains('critical path: '));
    });

    // Harm: the legend's entries are drawn over each other in a narrow window.
    testWidgets('the legend\'s entries stand apart at 560', (tester) async {
      final (_, board) = await _board(tester, plan: smallPlanJson());
      await _show(tester, board, width: 560, at: at);
      final texts = find.descendant(of: find.byKey(const Key('plan-legend')), matching: find.byType(Text));
      final boxes = [for (final element in texts.evaluate()) tester.getRect(find.byWidget(element.widget))];
      expect(boxes, hasLength(greaterThanOrEqualTo(5)));
      for (final (i, a) in boxes.indexed) {
        expect(a.right, lessThanOrEqualTo(560));
        for (final b in boxes.skip(i + 1)) {
          expect(a.overlaps(b), isFalse, reason: '$a over $b');
        }
      }
      expect(tester.takeException(), isNull);
    });

    // Harm: the picker's count and Clear all are cut in a narrow window, and one issue is counted as "1 issues".
    for (final width in [390.0, 560.0]) {
      testWidgets('the picker\'s count wraps at ${width.toInt()} and says one issue so', (tester) async {
        final (_, board) = await _board(tester);
        await _show(tester, board, width: width, at: at);
        await tester.tap(find.byKey(const Key('plan-none-pick')));
        await settle(tester);
        expect(tester.takeException(), isNull, reason: 'nothing overflows');
        whole(tester, find.byKey(const Key('plan-pick-count')), width);
        expect(tester.getRect(find.byKey(const Key('plan-pick-clear'))).right, lessThanOrEqualTo(width));
        await tester.enterText(find.byKey(const Key('plan-pick-search')), 'B900');
        await settle(tester);
        await tester.tap(find.byKey(const Key('plan-pick-story no story')));
        await settle(tester);
        expect(tester.widget<Text>(find.byKey(const Key('plan-pick-count'))).data, startsWith('1 issue of 0 stories'));
        expect(find.text('Add 1 issue'), findsOneWidget);
        await tester.tap(find.byKey(const Key('plan-pick-open no story')));
        await settle(tester);
        expect(tester.takeException(), isNull, reason: 'an opened story\'s issues fit too');
      });
    }
  });
}

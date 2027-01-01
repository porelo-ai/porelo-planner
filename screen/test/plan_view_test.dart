import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/gestures.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDraft, PlanDraftIssue;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/plans/plan_gantt.dart';
import 'package:porelo_planning/src/plans/plan_list.dart';
import 'package:porelo_planning/src/plans/plan_view.dart';
import 'package:porelo_planning/src/board/planning_board.dart';

import 'support/plan_support.dart';
import 'support/story_work_support.dart';
import 'support/both_blocks.dart';
import 'support/whole_answers.dart';

/// The planner's mock plan, over the mock board's own made-up stories and issues.
Map<String, dynamic> _plan() =>
    jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>;

/// A planner that holds back its reads of a draft while [turn] is set, until it is completed.
class _SlowDraft extends MockPlanningSource {
  Completer<void>? turn;

  @override
  Future<PlanDraft> readDraft(String project, String plan) async {
    await turn?.future;
    return super.readDraft(project, plan);
  }
}

/// A board of the mock's stories whose source serves [plan], or no plan.
Future<(MockPlanningSource, ProjectBoard)> _board(
  WidgetTester tester, {
  Map<String, dynamic>? plan,
  MockPlanningSource? over,
}) async {
  final source = over ?? MockPlanningSource();
  source.boards['demo'] = mockPlanningBoard();
  if (plan != null) source.plans['demo'] = plan;
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  return (source, board);
}

/// The plan view of [board] at [width], at [at], or else at 90 minutes into the mock plan.
Future<void> _show(WidgetTester tester, ProjectBoard board, {double width = 1600, DateTime? at, String? plan}) async {
  tester.view
    ..physicalSize = Size(width, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final start = planRead(_plan()).placements.first.start!;
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningPlanView(board: board, now: () => at ?? start.add(const Duration(minutes: 90)), plan: plan),
      ),
    ),
  );
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
  await settle(tester);
}

/// Lets the mock source's answers arrive and the view draw them.
Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
  await settle(tester);
}

/// Releases from the dialog the release opened, until a day from now, with what it proposes.
Future<void> _released(WidgetTester tester) async {
  await _answered(tester);
  await enterEnd(tester, 'plan-release-until', planEndWords(DateTime.now().add(const Duration(days: 1))));
  await settle(tester);
  await tester.ensureVisible(find.byKey(const Key('plan-release-sure')));
  await settle(tester);
  await tester.tap(find.byKey(const Key('plan-release-sure')));
  await _answered(tester);
}

/// Whether the draft's page takes a press on Release.
bool _releasable(WidgetTester tester) =>
    tester.widget<FilledButton>(find.byKey(const Key('plan-draft-release'))).onPressed != null;

/// Picks [issue] in the open picker, found by its id.
Future<void> _pickIssue(WidgetTester tester, String issue) async {
  await tester.enterText(find.byKey(const Key('plan-pick-search')), issue);
  await _answered(tester);
  await tester.tap(find.byKey(Key('plan-pick-issue $issue')));
  await settle(tester);
}

/// The issues of the one draft [source] keeps, by their ids.
List<String> _draftIssues(MockPlanningSource source) => [
  for (final issue in source.drafts.values.single['issues'] as List) (issue as Map)['issue'] as String,
];

void main() {
  // Harm: the window has no way to the plan, or a place naming it opens the board.
  test('the block names a Plan view, kept in the text of its place', () {
    final text = const PlansPlace(project: 'demo', view: PlansView.plan).written;
    expect(placeOf(text), const PlansPlace(project: 'demo', view: PlansView.plan));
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
    final before = planRead(_plan());
    final first = ([...before.stories]..sort((a, b) => a.end!.compareTo(b.end!))).first.story;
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
    expect(source.plans['demo']!['revision'], before.answer.revision + 1, reason: 'the plan moved one revision on');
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
    final first = ([...planRead(_plan()).stories]..sort((a, b) => a.end!.compareTo(b.end!))).first.story;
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

  // Harm: a task that turns out to run without its gate stays shown as it was until something else of the board moves.
  testWidgets('a task\'s protection told with the runs alone reads the plan again, once', (tester) async {
    final (source, board) = await _board(tester, plan: _plan());
    await _show(tester, board);
    final revision = board.snapshot!.revision;
    final MapEntry(key: story, value: work) = board.runs.read!.stories.entries.firstWhere(
      (each) => each.value.tasks.isNotEmpty,
    );
    Future<void> told(Map<String, Object?> protection) async {
      source.pushWork('demo', {
        'stories': [
          {
            'story': story,
            'work': {
              ...work.toJson(),
              'tasks': [
                for (final task in work.tasks) {...task.toJson(), ...protection},
              ],
            },
            'resavable': <String>[],
          },
        ],
      });
      await _answered(tester);
    }

    await told({'weaker': false, 'runtime': 'standard', 'lacks': <String>[]});
    final reads = source.planReads;
    await told({
      'weaker': true,
      'runtime': 'microsandbox',
      'lacks': ['gate'],
    });
    expect(source.planReads, reads + 1);
    await told({
      'weaker': true,
      'runtime': 'microsandbox',
      'lacks': ['gate'],
    });
    expect(source.planReads, reads + 1, reason: 'the same word again');
    expect(board.snapshot!.revision, revision);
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
    final last = planRead(_plan()).stories.map((s) => s.story).last;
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
    expect(() => planRead(plan), throwsFormatException);
  });

  testWidgets('an issue of no story opens under no story, and its ends name it by its reference', (tester) async {
    final read = planRead(_plan());
    final alone = read.stories.singleWhere((end) => end.alone);
    expect((alone.story, alone.short), ('B900', 'B900'));
    expect(read.placements.singleWhere((placed) => placed.answer.group == 'B900').story, 'B900', reason: 'its own key');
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
    for (final placed in planRead(_plan()).placements) {
      expect(find.byKey(Key('plan-list ${placed.answer.group}')), findsOneWidget, reason: placed.answer.group);
    }
    // Harm: a line of the list opens nothing, though it says it opens as a bar does.
    final step = planRead(_plan()).placements.singleWhere((p) => p.answer.step != null);
    await tester.tap(find.byKey(Key('plan-list ${step.answer.group}')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
    await settle(tester);
    expect(find.byKey(const Key('plan-panel')), findsOneWidget);
    expect(tester.getSize(find.byKey(const Key('plan-panel'))).width, 390, reason: 'the whole width');
    await tester.tap(find.byKey(const Key('plan-panel-close')));
    await settle(tester);
    expect(find.byKey(const Key('plan-panel')), findsNothing);
  });

  // Harm: a plan turns to a list at one width and a draft at another, so between them the person sees two pictures.
  for (final (width, list) in [(559.0, true), (560.0, false)]) {
    testWidgets('a plan at $width is ${list ? 'a list' : 'a chart'}', (tester) async {
      final (_, board) = await _board(tester, plan: _plan());
      await _show(tester, board, width: width);
      expect(find.byKey(const Key('plan-list')), list ? findsOneWidget : findsNothing);
      expect(find.byKey(const Key('plan-gantt')), list ? findsNothing : findsOneWidget);
    });
  }

  for (final (width, list) in [(559.0, true), (570.0, false)]) {
    testWidgets('a draft at $width is ${list ? 'a list' : 'a chart'}, as a plan is', (tester) async {
      final (source, board) = await _board(tester);
      final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'B871', story: 'ST296')]);
      await _show(tester, board, plan: draft.id, width: width);
      expect(find.byKey(const Key('plan-draft-view')), findsOneWidget);
      expect(find.byType(PlanList), list ? findsOneWidget : findsNothing);
      expect(find.byKey(const Key('plan-gantt')), list ? findsNothing : findsOneWidget);
    });
  }

  // Harm: in a narrow window a running plan cannot be changed, or an ended one offers changes the planner refuses.
  testWidgets('a running plan at 390 offers its menus and counters, an ended one neither', (tester) async {
    final running = {
      ..._plan(),
      'lanes': [
        {'lane': 'Core', 'subAgentsMost': 3},
      ],
    };
    final (_, board) = await _board(tester, plan: running);
    await _show(tester, board, width: 390);
    expect(find.byKey(const Key('plan-list')), findsOneWidget);
    expect(find.byKey(const Key('plan-list-menu B900')), findsOneWidget);
    expect(find.byKey(const Key('plan-sub-more Core')), findsOneWidget);

    final (_, ended) = await _board(tester, plan: {...running, 'state': 'ENDED'});
    await _show(tester, ended, width: 390);
    expect(find.byKey(const Key('plan-list B900')), findsOneWidget);
    expect(find.byKey(const Key('plan-list-menu B900')), findsNothing);
    expect(find.byKey(const Key('plan-sub-more Core')), findsNothing);
    expect(find.byKey(const Key('plan-sub-less Core')), findsNothing);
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

    // Harm: the person cannot pick issues of two stories and of no story for a plan of their own, releases a draft
    // with a check open, or a release changes the plan that runs.
    testWidgets('issues of two stories and of no story make a draft, released once its open check is settled', (
      tester,
    ) async {
      final plan = smallPlanJson();
      (plan['placements'] as List).removeAt(0);
      (plan['stories'] as List).removeAt(1);
      final (source, board) = await _board(tester, plan: plan);
      await _show(tester, board, at: at);
      await tester.tap(find.byKey(const Key('plan-add')));
      await _answered(tester);
      await _pickIssue(tester, 'B542');
      await _pickIssue(tester, 'F445');
      await tester.enterText(find.byKey(const Key('plan-pick-search')), 'B900');
      await _answered(tester);
      await tester.tap(find.byKey(const Key('plan-pick-story no story')));
      await settle(tester);
      expect(tester.widget<Text>(find.byKey(const Key('plan-pick-count'))).data, startsWith('3 issues of 2 stories'));
      await tester.tap(find.byKey(const Key('plan-pick-add')));
      await _answered(tester);
      expect(_draftIssues(source), ['B542', 'F445', 'B900']);
      expect(find.byKey(const Key('plan-draft-view')), findsOneWidget, reason: 'the draft is shown');
      const check = 'F445 DEPENDENCY_OUTSIDE F444';
      expect(find.byKey(const Key('plan-draft-check $check')), findsOneWidget);
      expect(_releasable(tester), isFalse, reason: 'no release while a check is open');
      expect(find.byKey(const Key('plan-draft-not-ready')), findsOneWidget);
      for (final way in ['TAKE_IN', 'LEAVE_OUT']) {
        expect(find.byKey(Key('plan-draft-settle $check $way')), findsOneWidget, reason: way);
      }
      expect(find.text('Take in F444'), findsOneWidget, reason: 'the way names the issue it takes in');
      await tester.tap(find.byKey(const Key('plan-draft-settle $check TAKE_IN')));
      await _answered(tester);
      expect(_draftIssues(source), ['B542', 'F445', 'B900', 'F444'], reason: 'the blocker is taken in, last');
      expect(find.byKey(const Key('plan-draft-check $check')), findsNothing, reason: 'taking it in settles it');
      await tester.tap(find.byKey(const Key('plan-draft-release')));
      await _released(tester);
      expect(source.releasedPlans['demo'], hasLength(1));
      expect(
        [for (final placed in source.releasedPlans['demo']!.single['placements'] as List) (placed as Map)['group']],
        ['ST291:B542', 'ST292:F445', 'B900', 'ST292:F444'],
      );
      expect(find.byKey(const Key('plan-draft-order ST291')), findsOneWidget);
      expect(find.byKey(const Key('plan-draft-order ST292')), findsOneWidget);
      expect(
        tester.widget<Text>(find.byKey(const Key('plan-draft-order B900'))).data,
        contains('IssueOfNoStory'),
        reason: 'the issue of no story no order took is named',
      );
      expect(source.plans['demo']!['revision'], 3, reason: 'the running plan is left as it is');
      await tester.tap(find.byKey(const Key('plan-draft-show-plan')));
      await _answered(tester);
      expect(find.text('The small round'), findsOneWidget, reason: 'the running plan is drawn again, unchanged');
    });

    // Harm: the issues an ended plan left unstarted cannot be picked into a new draft, since the picker hides every
    // issue the ended plan held.
    testWidgets('an ended plan\'s issues can be picked into a new draft', (tester) async {
      final (source, board) = await _board(tester, plan: smallPlanJson()..['state'] = 'ENDED');
      await _show(tester, board, at: at);
      await tester.tap(find.byKey(const Key('plan-add')));
      await _answered(tester);
      await tester.enterText(find.byKey(const Key('plan-pick-search')), 'B900');
      await _answered(tester);
      expect(find.byKey(const Key('plan-pick-story no story')), findsOneWidget, reason: 'B900 of the ended plan');
    });

    // Harm: the person drafts blind: no picture of the plan before its release, an issue added missing from it, or
    // drawn in another agent's lane.
    testWidgets('a draft shows the plan\'s picture once it holds one, each issue added in its agent\'s lane', (
      tester,
    ) async {
      final (source, board) = await _board(tester);
      final draft = await source.createDraft('demo', const []);
      await _show(tester, board, at: at, plan: draft.id);
      expect(find.byKey(const Key('plan-draft-example')), findsOneWidget, reason: 'an empty draft has no picture');
      expect(find.byKey(const Key('plan-gantt')), findsNothing);
      for (final issue in ['B871', 'F444']) {
        await tester.tap(find.byKey(const Key('plan-draft-add')));
        await _answered(tester);
        await _pickIssue(tester, issue);
        await tester.tap(find.byKey(const Key('plan-pick-add')));
        await _answered(tester);
      }
      expect(find.byKey(const Key('plan-draft-example')), findsNothing);
      final mouse = await tester.createGesture(kind: PointerDeviceKind.mouse);
      addTearDown(mouse.removePointer);
      for (final (lane, title) in [
        ('Porelo', board.snapshot!.stories.expand((s) => s.issues).firstWhere((i) => i.id == 'B871').title),
        ('Frontend', board.snapshot!.stories.expand((s) => s.issues).firstWhere((i) => i.id == 'F444').title),
      ]) {
        final chart = tester.getTopLeft(find.byKey(const Key('plan-gantt')));
        await mouse.moveTo(Offset(chart.dx + 10, tester.getCenter(find.text(lane)).dy));
        await settle(tester);
        final tip = find.byKey(const Key('plan-tip'));
        expect(
          find.descendant(of: tip, matching: find.text(title)),
          findsOneWidget,
          reason: 'the bar in $lane',
        );
      }
    });

    // Harm: an issue without a time is missing from the picture, so the person releases or drops it unseen, or reads a
    // time for it that nobody estimated; or the draft can be dragged as a running plan, which the planner refuses.
    testWidgets('an issue without an estimate and one waiting outside the draft stand in their lanes with why', (
      tester,
    ) async {
      final (source, board) = await _board(tester);
      final draft = await source.createDraft('demo', const [
        PlanDraftIssue(issue: 'B871', story: 'ST296'),
        PlanDraftIssue(issue: 'B885', story: 'ST296'),
        PlanDraftIssue(issue: 'F445', story: 'ST292'),
      ]);
      await _show(tester, board, at: at, plan: draft.id);
      for (final (group, lane, why) in [
        ('ST296:B885', 'Porelo', 'no estimate'),
        ('ST292:F445', 'Frontend', 'waits, no time'),
      ]) {
        final mark = find.byKey(Key('plan-untimed $group'));
        expect(mark, findsOneWidget, reason: group);
        expect(
          find.descendant(of: mark, matching: find.text(why)),
          findsOneWidget,
          reason: group,
        );
        final row = tester.getCenter(mark).dy - tester.getCenter(find.text(lane)).dy;
        expect(row.abs(), lessThan(PlanGantt.rowHeight / 2), reason: '$group in $lane');
      }
      expect(find.byKey(const Key('plan-untimed ST296:B871')), findsNothing, reason: 'it has a time');
      for (final key in ['plan-inputs', 'plan-add', 'plan-name-edit', 'plan-show-events']) {
        expect(find.byKey(Key(key)), findsNothing, reason: 'a draft takes no $key');
      }
    });

    // Harm: the picture of a draft names an end nobody forecast, or calls a story early or late against a promise that
    // was never made.
    test('a draft names no end of a story without an estimated issue in time, and no shift', () {
      final json = smallPlanJson()..['state'] = 'DRAFT';
      for (final story in json['stories'] as List) {
        (story as Map<String, dynamic>)['baseline'] = {'at': '2026-01-01T08:00:00Z', 'end': '2026-01-01T20:00:00Z'};
      }
      final a1 = (json['placements'] as List).last as Map<String, dynamic>;
      Map<String, DateTime?> ends() => {for (final story in planRead(json).stories) story.story: story.end};
      expect([for (final story in planRead(json).stories) ?story.baseline], isEmpty);
      expect(ends()['ST9'], DateTime.utc(2026, 1, 1, 10), reason: 'A1 is estimated and has its time');
      a1['unestimated'] = true;
      expect(ends()['ST9'], isNull, reason: 'nothing of it is estimated');
      a1
        ..remove('unestimated')
        ..remove('start')
        ..remove('end');
      expect(ends()['ST9'], isNull, reason: 'its issue has no time');
      expect(ends()['B900'], DateTime.utc(2026, 1, 1, 9), reason: 'the other keeps its own');
    });

    // Harm: in a narrow window the person sees no picture of the draft, or no reason beside an issue without a time.
    testWidgets('a narrow window lists the draft\'s placed issues with why one has no time', (tester) async {
      final (source, board) = await _board(tester);
      final draft = await source.createDraft('demo', const [
        PlanDraftIssue(issue: 'B871', story: 'ST296'),
        PlanDraftIssue(issue: 'B885', story: 'ST296'),
      ]);
      await _show(tester, board, width: 390, at: at, plan: draft.id);
      expect(tester.takeException(), isNull, reason: 'nothing overflows');
      expect(find.byKey(const Key('plan-gantt')), findsNothing);
      expect(find.byKey(const Key('plan-list ST296:B871')), findsOneWidget);
      expect(
        find.descendant(
          of: find.byKey(const Key('plan-list ST296:B885')),
          matching: find.textContaining('no estimate'),
        ),
        findsOneWidget,
      );
    });

    // Harm: an issue of a running plan without a time, such as one at its gate, is left out of the picture.
    testWidgets('a running plan marks an issue without a time in its lane', (tester) async {
      final plan = smallPlanJson();
      ((plan['placements'] as List).last as Map<String, dynamic>)
        ..remove('start')
        ..remove('end')
        ..['reason'] = {'code': 'WAITS_AT_GATE', 'text': 'Its work waits at its gate, for no known time.'};
      final (_, board) = await _board(tester, plan: plan);
      await _show(tester, board, at: at);
      expect(find.byKey(const Key('plan-untimed ST9:A1')), findsOneWidget);
    });

    // Harm: an issue of no story added to a draft is shown under some story, or lost.
    testWidgets('Add stories in a draft groups an issue of no story under its own group, last', (tester) async {
      final (source, board) = await _board(tester);
      final draft = await source.createDraft('demo', const []);
      await _show(tester, board, at: at, plan: draft.id);
      expect(find.byKey(const Key('plan-draft-example')), findsOneWidget);
      await tester.tap(find.byKey(const Key('plan-draft-add')));
      await _answered(tester);
      await tester.enterText(find.byKey(const Key('plan-pick-search')), 'B900');
      await _answered(tester);
      await tester.tap(find.byKey(const Key('plan-pick-story no story')));
      await settle(tester);
      await _pickIssue(tester, 'B871');
      await tester.tap(find.byKey(const Key('plan-pick-add')));
      await _answered(tester);
      expect(_draftIssues(source), ['B871', 'B900'], reason: 'in the order the picker shows them');
      final group = find.byKey(const Key('plan-draft-group no story'));
      expect(find.descendant(of: group, matching: find.byKey(const Key('plan-draft-issue B900'))), findsOneWidget);
      expect(find.descendant(of: group, matching: find.text('No story')), findsOneWidget);
      expect(
        tester.getTopLeft(group).dy,
        greaterThan(tester.getTopLeft(find.byKey(const Key('plan-draft-group ST296'))).dy),
        reason: 'the stories first, the issues of no story last',
      );
      expect(_releasable(tester), isTrue, reason: 'no check is open');
    });

    // Harm: an issue removed from the draft in another window while the picker is open comes back with Add, or one
    // added there is lost.
    testWidgets('Add joins the draft as it stands when the picker closes', (tester) async {
      final (source, board) = await _board(tester);
      final draft = await source.createDraft('demo', const [
        PlanDraftIssue(issue: 'B553', story: 'ST292'),
        PlanDraftIssue(issue: 'B554', story: 'ST292'),
      ]);
      await _show(tester, board, at: at, plan: draft.id);
      await tester.tap(find.byKey(const Key('plan-draft-add')));
      await _answered(tester);
      await _pickIssue(tester, 'B871');
      await source.putDraft('demo', draft.id, const [
        PlanDraftIssue(issue: 'B554', story: 'ST292'),
        PlanDraftIssue(issue: 'F444', story: 'ST292'),
      ], draft.revision);
      await tester.tap(find.byKey(const Key('plan-pick-add')));
      await _answered(tester);
      expect(_draftIssues(source), ['B554', 'F444', 'B871']);
    });

    // Harm: what was picked is dropped without a word, as the person changed the draft before it was added.
    testWidgets('the draft takes no other change until what was picked is added', (tester) async {
      final slow = _SlowDraft();
      final (source, board) = await _board(tester, over: slow);
      final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'F444', story: 'ST292')]);
      await _show(tester, board, at: at, plan: draft.id);
      await tester.tap(find.byKey(const Key('plan-draft-add')));
      await _answered(tester);
      await _pickIssue(tester, 'B871');
      final turn = slow.turn = Completer<void>();
      await tester.tap(find.byKey(const Key('plan-pick-add')));
      await _answered(tester);
      expect(_releasable(tester), isFalse, reason: 'the page waits for the read');
      turn.complete();
      await _answered(tester);
      expect(_draftIssues(source), ['F444', 'B871']);
      expect(_releasable(tester), isTrue);
    });

    // Harm: a draft on a board without the field Plan is refused as a bad answer, offers a way that settles nothing,
    // or is released.
    testWidgets('a check settled outside the planner shows its words with no way and no release', (tester) async {
      final (source, board) = await _board(tester);
      source.withoutPlanField.add('demo');
      final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'B871', story: 'ST296')]);
      await _show(tester, board, at: at, plan: draft.id);
      const check = 'B871 NO_PLAN_FIELD Plan';
      expect(find.byKey(const Key('plan-draft-check $check')), findsOneWidget);
      expect(
        find.descendant(
          of: find.byKey(const Key('plan-draft-check $check')),
          matching: find.textContaining("The project's board has no text field Plan"),
        ),
        findsOneWidget,
      );
      final ways = find.byWidgetPredicate((widget) => '${widget.key}'.contains('plan-draft-settle'));
      expect(ways, findsNothing, reason: 'no way in the draft settles it');
      expect(_releasable(tester), isFalse, reason: 'no release while it is open');
      expect(find.byKey(const Key('plan-draft-not-ready')), findsNothing, reason: 'the draft cannot settle it');
    });

    // Harm: a draft opened before the board answers takes a blocker in without its story, which the release then
    // refuses as an issue of no story, or removes an issue without asking about the issue that waits for it.
    testWidgets('a draft opened before the board answers waits for it, then takes a blocker in with its story', (
      tester,
    ) async {
      final source = MockPlanningSource()..boardGate = Completer<void>();
      source.boards['demo'] = mockPlanningBoard();
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      addTearDown(() async {
        board.dispose();
        await tester.runAsync(source.end);
      });
      final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'F445', story: 'ST292')]);
      await _show(tester, board, at: at, plan: draft.id);
      expect(board.snapshot, isNull, reason: 'the draft opens before the board answers');
      expect(find.byKey(const Key('plan-draft-view')), findsNothing, reason: 'no draft is drawn without its board');
      source.boardGate!.complete();
      await _answered(tester);
      const check = 'F445 DEPENDENCY_OUTSIDE F444';
      await tester.tap(find.byKey(const Key('plan-draft-settle $check TAKE_IN')));
      await _answered(tester);
      expect(source.drafts.values.single['issues'], [
        {'issue': 'F445', 'story': 'ST292'},
        {'issue': 'F444', 'story': 'ST292'},
      ], reason: 'the blocker is taken in with the story that holds it');
    });

    // Harm: a check the person settles on the board stays open in the draft shown, so the draft is never released
    // until the person leaves it and opens it again.
    testWidgets('a check settled on the board is gone from the open draft once the board moves on', (tester) async {
      final (source, board) = await _board(tester);
      final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'F445', story: 'ST292')]);
      await _show(tester, board, at: at, plan: draft.id);
      const check = 'F445 DEPENDENCY_OUTSIDE F444';
      expect(find.byKey(const Key('plan-draft-check $check')), findsOneWidget);
      expect(_releasable(tester), isFalse);
      final current = source.boards['demo']!;
      source.push('demo', {
        ...current,
        'revision': 'settled',
        'stories': [
          for (final story in (current['stories'] as List).cast<Map<String, dynamic>>())
            {
              ...story,
              'issues': [
                for (final issue in (story['issues'] as List).cast<Map<String, dynamic>>())
                  issue['id'] == 'F445' ? {...issue, 'blockedBy': const <String>[]} : issue,
              ],
            },
        ],
      });
      await _answered(tester);
      expect(find.byKey(const Key('plan-draft-check $check')), findsNothing, reason: 'the draft is read anew');
      expect(_releasable(tester), isTrue);
    });

    // Harm: removing an issue another issue of the draft waits for is done without a word, or cannot be kept.
    testWidgets('a removal another issue waits for is asked first, kept or done', (tester) async {
      final (source, board) = await _board(tester);
      final draft = await source.createDraft('demo', const [
        PlanDraftIssue(issue: 'F444', story: 'ST292'),
        PlanDraftIssue(issue: 'F445', story: 'ST292'),
      ]);
      await _show(tester, board, at: at, plan: draft.id);
      await tester.tap(find.byKey(const Key('plan-draft-remove F444')));
      await settle(tester);
      expect(find.byKey(const Key('plan-draft-waiting')), findsOneWidget);
      expect(find.textContaining('F445 waits for F444'), findsOneWidget);
      await tester.tap(find.byKey(const Key('plan-draft-keep')));
      await _answered(tester);
      expect(_draftIssues(source), ['F444', 'F445'], reason: 'kept');
      await tester.tap(find.byKey(const Key('plan-draft-remove F444')));
      await settle(tester);
      await tester.tap(find.byKey(const Key('plan-draft-remove-anyway')));
      await _answered(tester);
      expect(_draftIssues(source), ['F445']);
      expect(find.byKey(const Key('plan-draft-check F445 DEPENDENCY_OUTSIDE F444')), findsOneWidget);
      expect(source.board('demo')['stories'], isNotEmpty, reason: 'the board is left as it is');
    });

    // Harm: the person cannot choose how a story of the plan is worked, or a choice is lost when the draft changes.
    testWidgets('each story and issue of no story chooses its work mode, kept as the draft changes', (tester) async {
      final (source, board) = await _board(tester);
      source.offeredModes['ST296'] = const ['UNATTENDED'];
      final draft = await source.createDraft('demo', const [
        PlanDraftIssue(issue: 'F444', story: 'ST292'),
        PlanDraftIssue(issue: 'F445', story: 'ST292'),
        PlanDraftIssue(issue: 'B871', story: 'ST296'),
        PlanDraftIssue(issue: 'B900'),
      ]);
      await _show(tester, board, at: at, plan: draft.id);

      final story = find.byKey(const Key('plan-draft-mode ST292'));
      expect(story, findsOneWidget);
      expect(
        find.descendant(of: story, matching: find.text('Unattended')),
        findsOneWidget,
        reason: 'the default',
      );
      expect(find.byKey(const Key('plan-draft-mode ST296')), findsNothing, reason: 'one mode alone is no choice');
      expect(find.byKey(const Key('plan-draft-mode B900')), findsOneWidget, reason: 'an issue of no story has its own');
      await tester.ensureVisible(story);
      await tester.tap(story);
      await settle(tester);
      await tester.tap(find.text('With you').last);
      await _answered(tester);
      expect(source.drafts.values.single['modes'], {'ST292': 'AGENT'}, reason: 'one pick sends one choice');
      expect(
        find.descendant(of: story, matching: find.text('With you')),
        findsOneWidget,
        reason: 'the choice shown',
      );

      await tester.tap(find.byKey(const Key('plan-draft-remove F445')));
      await _answered(tester);
      expect(source.drafts.values.single['modes'], {'ST292': 'AGENT'}, reason: 'kept as the draft changes, alone');
      await tester.tap(find.byKey(const Key('plan-draft-mode B900')));
      await settle(tester);
      await tester.tap(find.text('With you').last);
      await _answered(tester);
      await tester.tap(find.byKey(const Key('plan-draft-remove B900')));
      await _answered(tester);
      expect(source.drafts.values.single['modes'], {'ST292': 'AGENT'}, reason: 'an issue taken out takes its own');
    });

    // Harm: a mode the rules stopped offering after the draft was read is refused at every put, so the draft is stuck.
    testWidgets('a mode refused as the rules changed reads the draft anew, which then takes a mode offered', (
      tester,
    ) async {
      final (source, board) = await _board(tester);
      final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'F444', story: 'ST292')]);
      await _show(tester, board, at: at, plan: draft.id);
      source.offeredModes['ST292'] = const ['UNATTENDED', 'SHELL'];

      final story = find.byKey(const Key('plan-draft-mode ST292'));
      await tester.ensureVisible(story);
      await tester.tap(story);
      await settle(tester);
      await tester.tap(find.text('With you').last);
      await _answered(tester);
      expect(source.drafts.values.single['modes'], isNull, reason: 'refused, nothing kept');
      expect(find.textContaining('The draft was not changed'), findsOneWidget);

      await tester.tap(story);
      await settle(tester);
      expect(find.text('With you'), findsNothing, reason: 'read anew: the modes offered now');
      await tester.tap(find.text('Shell').last);
      await _answered(tester);
      expect(source.drafts.values.single['modes'], {'ST292': 'SHELL'}, reason: 'the draft changes again');
    });

    // Harm: a step leaves the draft while its issue stays, so the draft holds half an issue.
    testWidgets('a step removed takes its issue with it, and the rest stays', (tester) async {
      final (source, board) = await _board(tester);
      final draft = await source.createDraft('demo', const [
        PlanDraftIssue(issue: 'B889', story: 'ST296'),
        PlanDraftIssue(issue: 'B889.1', story: 'ST296'),
        PlanDraftIssue(issue: 'B871', story: 'ST296'),
      ]);
      await _show(tester, board, at: at, plan: draft.id);
      await tester.tap(find.byKey(const Key('plan-draft-remove B889.1')));
      await settle(tester);
      expect(find.textContaining('B889 goes too'), findsOneWidget, reason: 'named before it goes');
      await tester.tap(find.byKey(const Key('plan-draft-remove-anyway')));
      await _answered(tester);
      expect(_draftIssues(source), ['B871']);
    });

    // Harm: a draft the planner deletes stays on the screen, or its deletion is sent unasked.
    testWidgets('a draft deleted after the person confirms it leaves the view to the plan', (tester) async {
      final (source, board) = await _board(tester, plan: smallPlanJson());
      final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'B871', story: 'ST296')]);
      await _show(tester, board, at: at, plan: draft.id);
      await tester.tap(find.byKey(const Key('plan-draft-delete')));
      await settle(tester);
      expect(source.deletedDrafts, isEmpty, reason: 'asked first');
      await tester.tap(find.byKey(const Key('plan-draft-delete-sure')));
      await _answered(tester);
      expect(source.deletedDrafts, ['demo/${draft.id}@1']);
      expect(find.byKey(const Key('plan-draft-view')), findsNothing);
      expect(find.text('The small round'), findsOneWidget);
    });

    // Harm: a place naming a running plan opens an empty draft page instead of the plan.
    testWidgets('a place naming a plan that is no draft shows the plan', (tester) async {
      final (_, board) = await _board(tester, plan: smallPlanJson());
      await _show(tester, board, at: at, plan: 'small');
      await _answered(tester);
      expect(find.byKey(const Key('plan-draft-view')), findsNothing);
      expect(find.text('The small round'), findsOneWidget);
    });

    // Harm: Open on an older plan of the Plans page draws the project's newest plan instead of the one opened.
    testWidgets('a place naming an older plan draws that plan, not the project\'s', (tester) async {
      final (source, board) = await _board(tester, plan: smallPlanJson());
      source.releasedPlans['demo'] = [
        smallPlanJson()
          ..['id'] = 'older'
          ..['name'] = 'The older round'
          ..['state'] = 'ENDED',
      ];
      await _show(tester, board, at: at, plan: 'older');
      await _answered(tester);
      expect(find.byKey(const Key('plan-draft-view')), findsNothing);
      expect(find.text('The older round'), findsOneWidget);
      expect(find.text('The small round'), findsNothing);
    });

    // Harm: a place naming a plan the planner no longer holds leaves the view empty instead of the project's plan.
    testWidgets('a place naming a plan that is gone draws the project\'s plan', (tester) async {
      final (_, board) = await _board(tester, plan: smallPlanJson());
      await _show(tester, board, at: at, plan: 'gone');
      await _answered(tester);
      expect(find.text('The small round'), findsOneWidget);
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
        await _answered(tester);
        expect(tester.takeException(), isNull, reason: 'nothing overflows');
        whole(tester, find.byKey(const Key('plan-pick-count')), width);
        expect(tester.getRect(find.byKey(const Key('plan-pick-clear'))).right, lessThanOrEqualTo(width));
        await tester.enterText(find.byKey(const Key('plan-pick-search')), 'B900');
        await _answered(tester);
        await tester.tap(find.byKey(const Key('plan-pick-story no story')));
        await settle(tester);
        expect(tester.widget<Text>(find.byKey(const Key('plan-pick-count'))).data, '1 issue picked');
        expect(find.text('Add 1 issue'), findsOneWidget);
        expect(tester.takeException(), isNull, reason: 'the issues found fit too');
      });

      // Harm: a check or a way to settle it is cut or runs off a narrow window.
      testWidgets('a draft\'s checks fit at ${width.toInt()}', (tester) async {
        final (source, board) = await _board(tester, plan: smallPlanJson());
        final draft = await source.createDraft('demo', const [
          PlanDraftIssue(issue: 'F445', story: 'ST292'),
          PlanDraftIssue(issue: 'SL35', story: 'ST2'),
          PlanDraftIssue(issue: 'B900'),
        ]);
        await _show(tester, board, width: width, at: at, plan: draft.id);
        for (final kind in ['DEPENDENCY_OUTSIDE', 'NOT_IN_BACKLOG', 'HELD_BY_PLAN']) {
          final fold = find.byKey(Key('plan-draft-checks-fold $kind'));
          await tester.ensureVisible(fold);
          await tester.tap(fold);
          await settle(tester);
        }
        expect(tester.takeException(), isNull, reason: 'nothing overflows');
        for (final check in ['F445 DEPENDENCY_OUTSIDE F444', 'SL35 NOT_IN_BACKLOG Review', 'B900 HELD_BY_PLAN small']) {
          final shown = find.byKey(Key('plan-draft-check $check'));
          expect(shown, findsOneWidget, reason: check);
          for (final text in find.descendant(of: shown, matching: find.byType(Text)).evaluate()) {
            whole(tester, find.byElementPredicate((each) => each == text), width);
          }
        }
      });

      // Harm: the question before a removal another issue waits for is cut or runs off a narrow window, so the
      // person cannot read what is asked or reach either answer.
      testWidgets('a draft\'s wait before a removal fits at ${width.toInt()}', (tester) async {
        final (source, board) = await _board(tester);
        final draft = await source.createDraft('demo', const [
          PlanDraftIssue(issue: 'F444', story: 'ST292'),
          PlanDraftIssue(issue: 'F445', story: 'ST292'),
        ]);
        await _show(tester, board, width: width, at: at, plan: draft.id);
        await tester.ensureVisible(find.byKey(const Key('plan-draft-remove F444')));
        await tester.tap(find.byKey(const Key('plan-draft-remove F444')));
        await settle(tester);
        expect(tester.takeException(), isNull, reason: 'nothing overflows');
        final asked = find.byKey(const Key('plan-draft-waiting'));
        expect(asked, findsOneWidget);
        for (final text in find.descendant(of: asked, matching: find.byType(Text)).evaluate()) {
          whole(tester, find.byWidget(text.widget), width);
        }
        for (final key in ['plan-draft-keep', 'plan-draft-remove-anyway']) {
          whole(tester, find.byKey(Key(key)), width);
        }
      });

      // Harm: what became of each story's order after a release is cut or runs off a narrow window.
      testWidgets('a released draft\'s orders fit at ${width.toInt()}', (tester) async {
        final (source, board) = await _board(tester);
        final draft = await source.createDraft('demo', const [
          PlanDraftIssue(issue: 'B871', story: 'ST296'),
          PlanDraftIssue(issue: 'B900'),
        ]);
        await _show(tester, board, width: width, at: at, plan: draft.id);
        await tester.tap(find.byKey(const Key('plan-draft-release')));
        await _released(tester);
        expect(tester.takeException(), isNull, reason: 'nothing overflows');
        for (final key in ['plan-draft-released-words', 'plan-draft-order ST296', 'plan-draft-order B900']) {
          whole(tester, find.byKey(Key(key)), width);
        }
      });
    }
  });
}

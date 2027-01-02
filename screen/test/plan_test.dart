import 'dart:convert';
import 'dart:math';
import 'dart:io';

import 'dart:async';

import 'package:flutter/gestures.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        PlanDraftCheck,
        PlanDraftIssue,
        PlanDraftSettle,
        PlanInputs,
        PlanInputsRequest,
        PlanReleased,
        PlanSeen,
        PlanTokens;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/shared/client.dart';
import 'package:porelo_planning/src/plans/plan_draft.dart';
import 'package:porelo_planning/src/plans/plan_gantt.dart';
import 'package:porelo_planning/src/plans/plan_list.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';

import 'support/plan_support.dart';
import 'support/whole_answers.dart';

/// The planner's mock plan, over the mock board's own made-up stories and issues, as the planner serves it.
Map<String, dynamic> mockPlanJson() =>
    jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>;

/// [mockPlanJson] read.
PlanRead mockPlan() => planRead(mockPlanJson());

final _until = DateTime.now().toUtc().add(const Duration(days: 2));

/// Releases [plan] of the project `any` seen at [seen], until [_until] and with the tokens the rules propose.
Future<PlanReleased> _release(MockPlanningSource source, String plan, int seen) =>
    source.releasePlan('any', plan, seen, end: _until, tokens: 600000000, deputy: false);

void main() {
  group('the plan read', () {
    test('takes the name, the lanes\' most sub-agents and an issue\'s step with its needs', () {
      // Harm: the picture shows no name, lets "+" past what the analysis allows, or draws a step as an issue.
      final plan = mockPlan();
      expect(plan.answer.name, 'The mock round');
      expect(plan.answer.subAgentsMost['Core'], 2);
      final step = plan.placements.singleWhere((p) => p.answer.step != null);
      expect(step.answer.group, 'ST291:B540:B540.1');
      expect(step.answer.parent, 'ST291:B540');
      expect(step.title, 'B540 · B540.1', reason: 'a step is named by its issue and itself');
      expect(
        plan.placements.where((p) => p.needs.contains(step.answer.group)).map((p) => p.answer.group),
        containsAll(['ST291:B542', 'ST292:F444']),
      );
      expect(plan.placements.where((p) => p.critical), isNotEmpty);
    });

    test('draws one bar per issue, stretched over the steps beside its build, and leaves a kind not known out', () {
      // Harm: the picture draws each reading, VM run, push or forge Build as an issue of its own, or ends an issue's
      // bar at its build though its steps go on.
      final json = mockPlanJson();
      final placements = (json['placements'] as List).cast<Map<String, dynamic>>();
      final issue = placements.firstWhere((p) => p['step'] == null && p['start'] != null && p['end'] != null);
      final start = DateTime.parse(issue['start'] as String);
      final end = DateTime.parse(issue['end'] as String);
      String at(DateTime time) => time.toUtc().toIso8601String();
      final group = issue['group'] as String;
      json['placements'] = [
        ...placements,
        {
          ...issue,
          'group': '$group@PLAN_READING',
          'kind': 'PLAN_READING',
          'subLane': 'readings',
          'parent': group,
          'start': at(start.subtract(const Duration(minutes: 10))),
          'end': at(start),
        },
        {
          ...issue,
          'group': '$group@FORGE_BUILD',
          'kind': 'FORGE_BUILD',
          'parent': group,
          'start': at(end),
          'end': at(end.add(const Duration(minutes: 15))),
        },
        {
          ...issue,
          'group': '$group@SOMETHING_NEW',
          'kind': 'SOMETHING_NEW',
          'parent': group,
          'end': at(end.add(const Duration(hours: 5))),
        },
      ];
      final other = placements.firstWhere((p) => p['group'] != group && p['step'] == null && p['parent'] == null);
      other['needs'] = ['$group@FORGE_BUILD'];
      final plan = planRead(json);
      expect(plan.placements.map((p) => p.answer.group), isNot(contains(startsWith('$group@'))));
      expect(plan.placements, hasLength(placements.length), reason: 'every issue still one bar');
      final bar = plan.placements.singleWhere((p) => p.answer.group == group);
      expect(bar.start, start.subtract(const Duration(minutes: 10)), reason: 'from its plan reading');
      expect(
        bar.end,
        end.add(const Duration(minutes: 15)),
        reason: 'to its forge Build, a kind not known taking no time',
      );
      expect(plan.placements.singleWhere((p) => p.answer.group == other['group']).needs, [
        group,
      ], reason: 'a need of a step is a need of its issue');
    });
  });

  test('an issue worked after its sub-issues leaves its plan reading to its first sub-issue\'s bar', () {
    // Harm: the issue's bar, stretched over its reading, is drawn over its own sub-issue on the same row.
    final json = mockPlanJson();
    final placements = (json['placements'] as List).cast<Map<String, dynamic>>();
    final sub = placements.singleWhere((p) => p['step'] != null);
    final parent = sub['parent'] as String;
    final subStart = DateTime.parse(sub['start'] as String);
    final issue = placements.singleWhere((p) => p['group'] == parent);
    String at(DateTime time) => time.toUtc().toIso8601String();
    json['placements'] = [
      ...placements,
      {
        ...issue,
        'group': '$parent@PLAN_READING',
        'kind': 'PLAN_READING',
        'subLane': 'readings',
        'parent': parent,
        'step': null,
        'start': at(subStart.subtract(const Duration(minutes: 10))),
        'end': at(subStart),
      },
    ];
    final plan = planRead(json);
    expect(
      plan.placements.singleWhere((p) => p.answer.group == parent).start,
      DateTime.parse(issue['start'] as String),
    );
    expect(
      plan.placements.singleWhere((p) => p.answer.group == sub['group']).start,
      subStart.subtract(const Duration(minutes: 10)),
    );
  });

  group('the mock source\'s rename', () {
    test('refuses a stale revision and a name outside its rules, and takes one on', () async {
      // Harm: the window's tests of a rename meet another answer than the planner gives.
      final source = MockPlanningSource()..plans['any'] = mockPlanJson();
      final seen = (await source.readPlan('any')).answer.revision;
      Future<String> refused(String name, int at) async {
        try {
          await source.renamePlan('any', 'mock-plan', name, at);
        } on PlanningRefusal catch (refusal) {
          return refusal.name;
        }
        return 'renamed';
      }

      expect(await refused('A', seen + 1), 'PlanChanged');
      try {
        await source.renamePlan('any', 'another-plan', 'A', seen);
        fail('a plan the mock does not serve was renamed');
      } on PlanningRefusal catch (refusal) {
        expect(refusal.name, 'NoPlan', reason: 'a plan the mock does not serve');
      }
      expect(await refused('  ', seen), 'InvalidInput');
      expect(await refused('a' * 121, seen), 'InvalidInput');
      expect(await refused('two\nlines', seen), 'InvalidInput');
      expect(await refused('a\tb', seen), 'InvalidInput', reason: 'a tab');
      expect(await refused('a\u2028b', seen), 'InvalidInput', reason: 'a line separator');
      expect(await refused('a\u0085b', seen), 'InvalidInput', reason: 'a NEL');
      expect(await refused('a${String.fromCharCode(0xD800)}b', seen), 'InvalidInput', reason: 'a lone surrogate');
      expect(await refused('\u{1F600}' * 121, seen), 'InvalidInput', reason: '121 code points');
      final renamed = await source.renamePlan('any', 'mock-plan', ' Named ', seen);
      expect((renamed.name, renamed.revision), ('Named', seen + 1));
      final emoji = await source.renamePlan('any', 'mock-plan', '\u{1F600}' * 120, seen + 1);
      expect(emoji.name!.runes.length, 120, reason: '120 code points, 240 UTF-16 units, taken');
      expect(renamed.placements, isNull, reason: 'answered without its placements');
    });
  });

  group('the mock source\'s changes', () {
    Future<String> refusal(Future<void> change) async {
      try {
        await change;
      } on PlanningRefusal catch (refusal) {
        return refusal.name;
      }
      return 'taken';
    }

    test('takes an order of issues, leaves out what it leaves out and refuses one it does not hold', () async {
      // Harm: the window's tests of a move or a removal meet another answer than the planner gives.
      final source = MockPlanningSource()..plans['any'] = smallPlanJson();
      expect(await refusal(source.orderPlan('any', 'small', ['ST9:A1', 'B900'], 2)), 'PlanChanged');
      expect(await refusal(source.orderPlan('any', 'small', ['ST9:A2'], 3)), 'InvalidInput');
      expect(await refusal(source.orderPlan('any', 'small', ['B900', 'B900'], 3)), 'InvalidInput');
      await source.orderPlan('any', 'small', ['ST9:A1', 'B900'], 3);
      var plan = await source.readPlan('any');
      expect(plan.answer.revision, 4);
      final byGroup = {for (final placed in plan.placements) placed.answer.group: placed};
      expect(byGroup['ST9:A1']!.start!.isBefore(byGroup['B900']!.start!), isTrue, reason: 'placed in the new order');
      await source.orderPlan('any', 'small', ['B900'], 4);
      plan = await source.readPlan('any');
      expect(plan.placements.map((placed) => placed.answer.group), ['B900']);
      expect(plan.stories.map((end) => end.story), ['B900'], reason: 'a story without an issue left goes');
    });

    test('takes sub-agents, the WIP limit, the end and the usage, and refuses what the planner refuses', () async {
      // Harm: the counter or the inputs work against the mock and fail against the planner, or the other way round.
      final source = MockPlanningSource()..plans['any'] = smallPlanJson();
      Future<String> set(PlanInputsRequest inputs) => refusal(source.setPlanInputs('any', 'small', inputs));
      expect(
        await set(const PlanInputsRequest(subAgents: {'Core': 5}, seen: PlanSeen(revision: 3))),
        'InvalidInput',
        reason: 'above 4',
      );
      expect(
        await set(const PlanInputsRequest(subAgents: {'Gorge': 1}, seen: PlanSeen(revision: 3))),
        'InvalidInput',
        reason: 'no such lane',
      );
      expect(await set(const PlanInputsRequest(wip: 0, seen: PlanSeen(revision: 3))), 'InvalidInput');
      expect(await set(const PlanInputsRequest(wip: 2, seen: PlanSeen(revision: 2))), 'PlanChanged');
      final end = DateTime.utc(2026, 1, 3, 12);
      await source.setPlanInputs(
        'any',
        'small',
        PlanInputsRequest(
          subAgents: const {'Core': 1},
          wip: 2,
          end: planTimeText(end),
          usage: const PlanTokens(tokens: 5),
          seen: const PlanSeen(revision: 3),
        ),
      );
      final plan = await source.readPlan('any');
      expect((plan.answer.revision, plan.answer.endsAt, plan.answer.bounds.tokens), (4, end, 5));
      expect(plan.placements.map((placed) => placed.answer.subLane).toSet(), {null, 'sub-agent 1'});
      expect(source.planInputs.single.wip, 2);
    });

    test('weighs inputs over a copy of the plan, and refuses what the planner refuses', () async {
      // Harm: a variant computed now looks right against the mock and changes the plan, or is refused, at the planner.
      final source = MockPlanningSource()..plans['any'] = smallPlanJson();
      Future<String> weigh(PlanInputs inputs, {int seen = 3}) =>
          refusal(source.previewPlan('any', 'small', inputs, seen));
      expect(await weigh(const PlanInputs(wip: 1), seen: 2), 'PlanChanged');
      expect(await weigh(const PlanInputs(issueOrder: ['GONE'])), 'InvalidInput');
      expect(await weigh(const PlanInputs(issueOrder: ['A1', 'A1'])), 'InvalidInput');
      expect(await weigh(const PlanInputs(subAgents: {'Gorge': 1})), 'InvalidInput');

      final preview = await source.previewPlan('any', 'small', const PlanInputs(issueOrder: ['A1']), 3);
      expect(preview.revision, 3);
      expect(
        {for (final end in preview.ends) end.story ?? end.issue: DateTime.parse(end.endByEstimates)},
        {'ST9': DateTime.utc(2026, 1, 1, 9), 'B900': DateTime.utc(2026, 1, 1, 10)},
        reason: 'the issue named first is built first, the other follows',
      );
      expect(preview.moved.map((move) => move.group), unorderedEquals(['ST9:A1', 'B900']));
      final plan = await source.readPlan('any');
      expect((plan.answer.revision, plan.stories.last.end), (3, DateTime.utc(2026, 1, 1, 10)), reason: 'nothing kept');

      source.plans['any']!['state'] = 'ENDED';
      expect(await weigh(const PlanInputs(wip: 1)), 'NoPlan');
    });

    test('keeps a draft by its id with the checks the planner names, and releases it into a plan of its own', () async {
      // Harm: the window's draft tests meet another answer than the planner's draft routes give: a check left out,
      // a stale change taken, or a release that changes the running plan.
      final source = MockPlanningSource()
        ..boards['any'] = mockPlanningBoard()
        ..plans['any'] = smallPlanJson();
      final draft = await source.createDraft('any', const [
        PlanDraftIssue(issue: 'F445', story: 'ST292'),
        PlanDraftIssue(issue: 'SL35', story: 'ST2'),
        PlanDraftIssue(issue: 'B900'),
        PlanDraftIssue(issue: 'NOPE1'),
      ]);
      expect(await refusal(source.readDraft('any', 'small')), 'NoPlan', reason: 'a running plan is no draft');
      expect((await source.readDraft('any', draft.id)).revision, draft.revision);
      expect(
        [for (final check in draft.checks) (check.issue, check.kind, check.names)],
        [
          ('F445', 'DEPENDENCY_OUTSIDE', 'F444'),
          ('SL35', 'NOT_IN_BACKLOG', 'Review'),
          ('B900', 'HELD_BY_PLAN', 'small'),
          ('NOPE1', 'NOT_ON_BOARD', null),
        ],
      );
      expect(draft.checks.first.settles, [PlanDraftSettle.takeIn, PlanDraftSettle.leaveOut]);
      expect(await refusal(_release(source, draft.id, draft.revision)), 'DraftNotReady');
      expect(
        await refusal(source.putDraft('any', draft.id, const [PlanDraftIssue(issue: 'B542')], draft.revision + 1)),
        'PlanChanged',
      );
      expect(
        await refusal(
          source.putDraft('any', draft.id, const [
            PlanDraftIssue(issue: 'B542'),
            PlanDraftIssue(issue: 'B542'),
          ], draft.revision),
        ),
        'InvalidSettings',
      );
      final settled = await source.putDraft('any', draft.id, const [
        PlanDraftIssue(issue: 'F445', story: 'ST292'),
        PlanDraftIssue(issue: 'F444', story: 'ST292'),
        PlanDraftIssue(issue: 'B871', story: 'ST296'),
      ], draft.revision);
      expect(settled.checks, isEmpty, reason: 'the blocker taken in settles its check');
      expect(source.machinePlans!.singleWhere((plan) => plan['id'] == draft.id)['issues'], 3);
      expect(await refusal(_release(source, draft.id, draft.revision)), 'PlanChanged');
      final released = await _release(source, draft.id, settled.revision);
      expect(released.plan.state, 'RUNNING');
      expect(released.plan.conversation, 'plan-${draft.id}', reason: 'a running plan names its chat');
      expect(released.plan.placements!.map((placed) => placed.group), ['ST292:F445', 'ST292:F444', 'ST296:B871']);
      expect([for (final order in released.orders) (order.run, order.offers.length)], [('ST292', 2), ('ST296', 1)]);
      expect(await refusal(source.readDraft('any', draft.id)), 'NoPlan', reason: 'a released draft is no draft');
      expect((await source.readPlan('any')).answer.revision, 3, reason: 'the running plan is left as it is');
    });

    test('names an issue of no story as not ordered, and deletes a draft on the revision seen', () async {
      // Harm: a release says nothing of an issue no order can take, or a deletion takes a draft changed since.
      final source = MockPlanningSource()..boards['any'] = mockPlanningBoard();
      final draft = await source.createDraft('any', const [
        PlanDraftIssue(issue: 'B871', story: 'ST296'),
        PlanDraftIssue(issue: 'B900'),
      ]);
      final released = await _release(source, draft.id, draft.revision);
      expect([for (final order in released.refused) (order.run, order.refused)], [('B900', 'IssueOfNoStory')]);
      final other = await source.createDraft('any', const []);
      expect(other.releasable, isFalse, reason: 'an empty draft is not released');
      expect(await refusal(source.deleteDraft('any', other.id, other.revision + 1)), 'PlanChanged');
      await source.deleteDraft('any', other.id, other.revision);
      expect(source.deletedDrafts, ['any/${other.id}@${other.revision}']);
      expect(source.machinePlans!.where((plan) => plan['id'] == other.id), isEmpty);
      expect(await refusal(source.readDraft('any', other.id)), 'NoPlan');
    });

    test('refuses the release of a draft whose analysis could not be made with that check and its reason', () async {
      // Harm: the window's tests of such a release meet a draft released without its analysis, or a refusal that names
      // an analysis there is none of.
      final source = MockPlanningSource()..boards['any'] = mockPlanningBoard();
      final draft = await source.createDraft('any', const [PlanDraftIssue(issue: 'B871', story: 'ST296')]);
      source.analysesNotMade['any/${draft.id}'] = "The project's board could not be read";
      try {
        await _release(source, draft.id, draft.revision);
        fail('a draft without its analysis is released');
      } on PlanningRefusal catch (refusal) {
        expect(refusal.name, 'DraftAnalysisNotAccepted');
        expect(refusal.parameters.containsKey('analysis'), isFalse, reason: 'there is none');
        expect(
          [for (final check in planChecksOf(refusal)) (check.kind, check.names)],
          [('ANALYSIS_NOT_MADE', "The project's board could not be read")],
        );
      }
      expect(source.releases, isEmpty);
    });

    test('answers a release, an end and a plan by its id as the contract does', () async {
      // Harm: the window's tests of a release or an end meet another answer than the planner gives: an empty draft or
      // a running plan released, a listed draft refused without its checks, checks left on a running plan, or a plan
      // named by its id answered as the project's.
      Map<String, dynamic> listed(String id, String state, {int issues = 1, List<Object>? checks}) => {
        'id': id,
        'state': state,
        'project': 'any',
        'revision': 2,
        'stories': <Object>[],
        'issues': issues,
        'bounds': wholePlanBounds(),
        'needsYou': 0,
        'lanes': <Object>[],
        'checks': ?checks,
      };
      final source = MockPlanningSource()
        ..boards['any'] = mockPlanningBoard()
        ..plans['any'] = smallPlanJson()
        ..machinePlans = [
          listed('run', 'RUNNING'),
          listed('empty', 'DRAFT', issues: 0, checks: const []),
          listed(
            'open',
            'DRAFT',
            checks: const [
              {'code': 'NO_ESTIMATE', 'text': 'B871 has no estimate.'},
            ],
          ),
          listed('ready', 'DRAFT', checks: const []),
        ];
      expect(await refusal(_release(source, 'run', 2)), 'NoPlan', reason: 'a running plan is no draft');
      expect(await refusal(_release(source, 'empty', 2)), 'DraftEmpty');
      try {
        await _release(source, 'open', 2);
        fail('a draft with a check open is released');
      } on PlanningRefusal catch (refusal) {
        expect(refusal.name, 'DraftNotReady');
        expect([for (final check in planChecksOf(refusal)) check.words], ['B871 has no estimate.']);
      }
      expect((await _release(source, 'ready', 2)).plan.conversation, 'plan-ready');
      final running = source.machinePlans!.singleWhere((plan) => plan['id'] == 'ready');
      expect((running['state'], running.containsKey('checks')), ('RUNNING', false), reason: 'no checks once it runs');

      expect((await source.readPlan('any', plan: 'ready')).answer.id, 'ready', reason: 'the released plan by its id');
      expect((await source.readPlan('any')).answer.id, 'small', reason: 'the project\'s plan when none is named');
      expect(await refusal(source.readPlan('any', plan: 'gone')), 'NoPlan');

      expect(await refusal(source.endPlan('any', 'small', 2)), 'PlanChanged');
      final ended = await source.endPlan('any', 'small', 3);
      expect((ended.state, ended.revision), ('ENDED', 4));
      expect(source.ends, ['any/small@3']);
      expect(await refusal(source.endPlan('any', 'small', 4)), 'NoPlan', reason: 'an ended plan no longer runs');
      expect(await refusal(source.endPlan('any', 'empty', 2)), 'NoPlan', reason: 'a draft does not run');
    });
  });

  group('the list\'s changes', () {
    /// Pumps the plan of [plan] at [width], 390 unless named, with what the person may change.
    Future<void> pump(
      WidgetTester tester,
      PlanRead plan, {
      double width = 390,
      Future<void> Function(List<String> issues)? onOrder,
      Future<void> Function(PlanInputsRequest inputs)? onInputs,
    }) async {
      tester.view.physicalSize = Size(width, 1100);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            // Decided from the width laid out, as the plan's view decides it.
            body: LayoutBuilder(
              builder: (context, box) => PlanGantt(
                plan: plan,
                now: plan.placements.first.start!.add(const Duration(minutes: 30)),
                onOrder: onOrder,
                onInputs: onInputs,
                asList: box.maxWidth < PlanGantt.narrow,
              ),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
    }

    /// Opens the menu of [group]'s line and picks [item].
    Future<void> pick(WidgetTester tester, String group, String item) async {
      await tester.tap(find.byKey(Key('plan-list-menu $group')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(Key(item)));
      await tester.pumpAndSettle();
    }

    testWidgets('an issue moved up in the list is sent as the plan\'s new order', (tester) async {
      // Harm: in a narrow window the person cannot change what comes first, though the wide chart lets them.
      final orders = <List<String>>[];
      await pump(tester, planRead(smallPlanJson()), onOrder: (issues) async => orders.add(issues));
      expect(find.byKey(const Key('plan-gantt')), findsNothing, reason: 'a list, not a chart');
      await tester.tap(find.byKey(const Key('plan-list-menu B900')));
      await tester.pumpAndSettle();
      expect(
        tester.widget<PopupMenuItem<String>>(find.byKey(const Key('plan-list-up'))).enabled,
        isFalse,
        reason: 'the first issue of its lane has nothing above it',
      );
      await tester.tapAt(Offset.zero);
      await tester.pumpAndSettle();
      await pick(tester, 'ST9:A1', 'plan-list-up');
      expect(orders, [
        ['ST9:A1', 'B900'],
      ]);
    });

    testWidgets('an issue moved down in the list is sent as the plan\'s new order', (tester) async {
      // Harm: an issue can be moved up but not down, so the person must move every other one past it.
      final orders = <List<String>>[];
      await pump(tester, planRead(smallPlanJson()), onOrder: (issues) async => orders.add(issues));
      await pick(tester, 'B900', 'plan-list-down');
      expect(orders, [
        ['ST9:A1', 'B900'],
      ]);
    });

    testWidgets('the menu takes an issue out with its step after asking', (tester) async {
      // Harm: in a narrow window an issue cannot leave the plan, or one others wait for goes without a word.
      final orders = <List<String>>[];
      await pump(tester, mockPlan(), onOrder: (issues) async => orders.add(issues));
      await tester.tap(find.byKey(const Key('plan-list-menu ST291:B540:B540.1')));
      await tester.pumpAndSettle();
      expect(find.textContaining('Remove issue B540 from plan, with this sub-issue'), findsOneWidget);
      await tester.tap(find.byKey(const Key('plan-list-remove')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('plan-remove-ask')), findsOneWidget);
      expect(orders, isEmpty, reason: 'nothing is sent before the answer');
      await tester.tap(find.byKey(const Key('plan-remove-sure')));
      await tester.pumpAndSettle();
      expect(orders.single, isNot(contains('ST291:B540')));
      expect(orders.single, containsAll(['ST291:B541', 'ST291:B542', 'B900']));
    });

    testWidgets('the sub-agent count of a lane is sent from the list', (tester) async {
      // Harm: in a narrow window a lane's sub-agents cannot be changed.
      final inputs = <PlanInputsRequest>[];
      await pump(tester, planRead(smallPlanJson(mostSubAgents: 1)), onInputs: (set) async => inputs.add(set));
      expect(tester.widget<Text>(find.byKey(const Key('plan-sub-count Core'))).data, '0/1');
      await tester.tap(find.byKey(const Key('plan-sub-more Core')));
      await tester.pumpAndSettle();
      expect(inputs.single.subAgents, {'Core': 1});
      expect(tester.widget<Text>(find.byKey(const Key('plan-sub-count Core'))).data, '1/1');
      expect(find.text('Core, sub-agent 1'), findsOneWidget, reason: 'the new sub-lane is listed');
    });

    testWidgets('a refused move from the list names the move and why above the list', (tester) async {
      // Harm: a stale revision loses the person's move without a word.
      await pump(
        tester,
        planRead(smallPlanJson()),
        onOrder: (issues) async => throw const PlanningRefusal('PlanChanged', {}, 'The plan changed.'),
      );
      await pick(tester, 'B900', 'plan-list-down');
      final words = tester.widget<Text>(find.byKey(const Key('plan-order-refused'))).data!;
      expect(words, allOf(contains('Moving B900'), contains('the plan changed since it was read')));
      expect(
        tester.getTopLeft(find.byKey(const Key('plan-order-refused'))).dy,
        lessThan(tester.getTopLeft(find.byKey(const Key('plan-list B900'))).dy),
        reason: 'above the list',
      );
    });

    testWidgets('a move sent in the list keeps its state when the window is widened', (tester) async {
      // Harm: widening the window while a move is sent loses its refusal, or sends a second change over it.
      final answer = Completer<void>();
      Future<void> order(List<String> issues) => answer.future;
      final plan = planRead(smallPlanJson(mostSubAgents: 1));
      await pump(tester, plan, onOrder: order, onInputs: (_) async {});
      await pick(tester, 'B900', 'plan-list-down');
      // While the move is sent the chart shows its progress without end, so the window is drawn once, not settled.
      tester.view.physicalSize = const Size(1600, 1100);
      await tester.pump();
      expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
      expect(
        tester.widget<OutlinedButton>(find.byKey(const Key('plan-sub-more Core'))).onPressed,
        isNull,
        reason: 'still sending',
      );
      answer.completeError(const PlanningRefusal('PlanChanged', {}, 'The plan changed.'));
      await tester.pumpAndSettle();
      expect(tester.widget<Text>(find.byKey(const Key('plan-order-refused'))).data, contains('Moving B900'));
    });

    testWidgets('a sub-issue\'s step moves past the lines of its own issue', (tester) async {
      // Harm: moving a step down swaps it with its own issue's next line, so nothing changes, or the order sent breaks
      // the issue apart.
      final orders = <List<String>>[];
      await pump(tester, mockPlan(), onOrder: (issues) async => orders.add(issues));
      await tester.tap(find.byKey(const Key('plan-list-menu ST291:B540')));
      await tester.pumpAndSettle();
      expect(
        tester.widget<PopupMenuItem<String>>(find.byKey(const Key('plan-list-up'))).enabled,
        isFalse,
        reason: 'above it stands only its own sub-issue\'s step',
      );
      await tester.tapAt(Offset.zero);
      await tester.pumpAndSettle();
      await pick(tester, 'ST291:B540:B540.1', 'plan-list-down');
      final order = orders.single;
      expect(order.indexOf('ST291:B540'), order.indexOf('ST291:B543') + 1, reason: 'after the next issue of the lane');
      expect(order.where((group) => group == 'ST291:B540'), hasLength(1), reason: 'the issue once');
    });

    testWidgets('a line without a time is a neighbor in the list like any other', (tester) async {
      // Harm: an issue listed last for want of an estimate cannot be moved, or a move past it is lost.
      final json = smallPlanJson();
      (json['placements'] as List).add({
        'group': 'ST9:A2',
        'lane': 'Core',
        'repository': 'porelo',
        'kind': 'GROUP',
        'order': 2,
        'reason': {'code': 'LANE_FREE', 'text': 'Its lane is free.'},
        'start': '2026-01-01T10:00:00Z',
        'end': '2026-01-01T10:00:00Z',
        'unestimated': true,
        'title': 'An issue nobody estimated',
      });
      final orders = <List<String>>[];
      await pump(tester, planRead(json), onOrder: (issues) async => orders.add(issues));
      await pick(tester, 'ST9:A2', 'plan-list-up');
      await pick(tester, 'ST9:A1', 'plan-list-down');
      expect(orders, [
        ['B900', 'ST9:A2', 'ST9:A1'],
        ['B900', 'ST9:A2', 'ST9:A1'],
      ]);
    });

    testWidgets('a line of a long title keeps its menu in a window 390 wide', (tester) async {
      // Harm: a long title pushes the menu out of the window, so the issue cannot be moved there.
      final json = smallPlanJson();
      ((json['placements'] as List).first as Map)['title'] = 'A very long title ' * 12;
      await pump(tester, planRead(json), onOrder: (issues) async {});
      final menu = tester.getRect(find.byKey(const Key('plan-list-menu B900')));
      expect(menu.left, greaterThanOrEqualTo(0));
      expect(menu.right, lessThanOrEqualTo(390), reason: 'inside the window');
      expect(tester.takeException(), isNull);
    });

    test('lines of one start keep the row\'s own order', () {
      // Harm: lines that start together change places between two builds, so the list jumps under the person's hand.
      final json = smallPlanJson();
      json['placements'] = [
        for (var i = 0; i < 40; i++)
          {
            'group': 'ST9:A$i',
            'lane': 'Core',
            'repository': 'porelo',
            'kind': 'GROUP',
            'order': i,
            'reason': {'code': 'LANE_FREE', 'text': 'Its lane is free.'},
            'start': i.isEven ? '2026-01-01T08:00:00Z' : '2026-01-01T09:00:00Z',
            'end': '2026-01-01T10:00:00Z',
            'title': 'Issue $i',
          },
      ];
      final row = planRows(planRead(json)).single;
      final expected = [for (var i = 0; i < 40; i += 2) 'ST9:A$i', for (var i = 1; i < 40; i += 2) 'ST9:A$i'];
      for (var build = 0; build < 3; build++) {
        expect([for (final placed in planListOrder(row)) placed.answer.group], expected, reason: 'build $build');
      }
      final reversed = PlanRow(row.lane, row.subLane, row.placements.reversed.toList(), row.repository);
      expect(
        [for (final placed in planListOrder(reversed)) placed.answer.group],
        [for (var i = 38; i >= 0; i -= 2) 'ST9:A$i', for (var i = 39; i >= 1; i -= 2) 'ST9:A$i'],
        reason: 'by the start, then in the row\'s own order',
      );
    });

    testWidgets('an ended plan offers no change in the list', (tester) async {
      // Harm: the person changes a plan that has ended, which the planner refuses.
      final json = smallPlanJson(mostSubAgents: 1)..['state'] = 'ENDED';
      await pump(tester, planRead(json));
      expect(find.byKey(const Key('plan-list B900')), findsOneWidget);
      expect(find.byKey(const Key('plan-list-menu B900')), findsNothing);
      expect(find.byKey(const Key('plan-sub-more Core')), findsNothing);
      expect(find.byKey(const Key('plan-sub-less Core')), findsNothing);
    });
  });

  group('a draft\'s check', () {
    test('a story another running plan holds is named with that plan', () {
      // Harm: the person reads a planner code instead of which plan holds the story, and cannot tell why the release
      // is refused or what ends the hold.
      const check = PlanDraftCheck(
        kind: 'STORY_HELD',
        issue: 'B1',
        names: 'small',
        settles: [PlanDraftSettle.leaveOut],
      );
      expect(check.words, "B1's story is held by the running plan small.");
    });

    test('a check that names nothing ends its words without a blank', () {
      // Harm: the person reads a check that breaks off before its period, as if a word were missing.
      for (final kind in ['NOT_IN_STORY', 'HELD_BY_PLAN', 'STORY_HELD']) {
        final check = PlanDraftCheck(kind: kind, issue: 'B1', settles: const [PlanDraftSettle.leaveOut]);
        expect(check.words, isNot(contains(' .')), reason: kind);
        expect(check.words, endsWith('.'), reason: kind);
      }
    });
  });

  group('the chart', () {
    Future<void> pump(WidgetTester tester, PlanRead plan, {Future<void> Function(String name)? onRename}) async {
      tester.view.physicalSize = const Size(1600, 1100);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: PlanGantt(
              plan: plan,
              now: plan.placements.first.start!.add(const Duration(minutes: 30)),
              onRename: onRename,
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
    }

    testWidgets('shows the name and the built end, with timeline, details and critical path off', (tester) async {
      // Harm: the picture opens crowded, or without what tells when the plan is built.
      await pump(tester, mockPlan());
      expect(find.text('The mock round'), findsOneWidget);
      expect(find.textContaining('all built'), findsOneWidget);
      for (final key in ['plan-show-timeline', 'plan-show-details', 'plan-show-critical']) {
        expect(tester.widget<Checkbox>(find.byKey(Key(key))).value, isFalse, reason: key);
      }
      expect(find.byKey(const Key('plan-show-needs')), findsOneWidget);
    });

    testWidgets('drops the story picked and the tip once the plan holds that story no more', (tester) async {
      // Harm: the person picked a story, it leaves the plan, and the whole chart stays dimmed for a story it lacks.
      await pump(tester, planRead(smallPlanJson()));
      await tester.tap(find.byKey(const Key('plan-show-timeline')));
      await tester.pumpAndSettle();
      final mark = tester.getCenter(find.byKey(const Key('plan-story-mark ST9')));
      await tester.tapAt(mark);
      final mouse = await tester.createGesture(kind: PointerDeviceKind.mouse);
      addTearDown(mouse.removePointer);
      await mouse.moveTo(mark);
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('plan-story-clear')), findsOneWidget, reason: 'the story is picked');
      expect(find.byKey(const Key('plan-tip')), findsOneWidget, reason: 'its tip shows');
      final without = smallPlanJson();
      (without['stories'] as List).removeWhere((story) => (story as Map<String, dynamic>)['story'] == 'ST9');
      (without['placements'] as List).removeLast();
      await pump(tester, planRead(without));
      expect(find.byKey(const Key('plan-story-clear')), findsNothing, reason: 'no story is picked');
      expect(find.byKey(const Key('plan-tip')), findsNothing, reason: 'nothing of it is pointed at');
    });

    testWidgets('names the end of the issues with a time alone, as a chart and as a list', (tester) async {
      // Harm: the plan's end is the turn of an issue nobody estimated, while the same line says it is not counted.
      final json = smallPlanJson();
      ((json['placements'] as List).last as Map<String, dynamic>)
        ..['unestimated'] = true
        ..['start'] = '2026-01-01T12:00:00Z'
        ..['end'] = '2026-01-01T12:00:00Z';
      final plan = planRead(json);
      final built = 'all built ${planClock(DateTime.utc(2026, 1, 1, 9))}';
      await pump(tester, plan);
      expect(find.textContaining(built), findsOneWidget, reason: 'the chart');
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(body: PlanList(plan: plan)),
        ),
      );
      expect(find.textContaining(built), findsOneWidget, reason: 'the list');
    });

    testWidgets('renames the plan through the source on the revision it was read at', (tester) async {
      // Harm: the person's name never reaches the planner, or lands on a plan revision they never saw.
      final source = MockPlanningSource()..plans['any'] = mockPlanJson();
      final plan = await source.readPlan('any');
      await pump(
        tester,
        plan,
        onRename: (name) => source.renamePlan('any', plan.answer.id, name, plan.answer.revision),
      );
      await tester.tap(find.byKey(const Key('plan-name-edit')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('plan-name-field')), 'The host round');
      await tester.testTextInput.receiveAction(TextInputAction.done);
      await tester.pumpAndSettle();
      expect(find.text('The host round'), findsOneWidget);
      final read = await source.readPlan('any');
      expect((read.answer.name, read.answer.revision), ('The host round', plan.answer.revision + 1));
    });

    testWidgets('shows the name of a plan read again after a rename', (tester) async {
      // Harm: after a rename the picture keeps the person's old name over a newer one read from the planner.
      final source = MockPlanningSource()..plans['any'] = mockPlanJson();
      final plan = await source.readPlan('any');
      await pump(
        tester,
        plan,
        onRename: (name) => source.renamePlan('any', plan.answer.id, name, plan.answer.revision),
      );
      await tester.tap(find.byKey(const Key('plan-name-edit')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('plan-name-field')), 'The host round');
      await tester.testTextInput.receiveAction(TextInputAction.done);
      await tester.pumpAndSettle();
      await pump(tester, planRead({...mockPlanJson(), 'name': 'Named elsewhere'}));
      expect(find.text('Named elsewhere'), findsOneWidget);
      expect(find.text('The host round'), findsNothing);
    });

    testWidgets('keeps the typed name open and says why when the planner refuses it', (tester) async {
      // Harm: a refused name looks saved, or the person must type it again to change it.
      await pump(
        tester,
        mockPlan(),
        onRename: (name) async =>
            throw const PlanningRefusal('PlanChanged', {}, 'The plan changed since the revision seen.'),
      );
      await tester.tap(find.byKey(const Key('plan-name-edit')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('plan-name-field')), 'The host round');
      await tester.testTextInput.receiveAction(TextInputAction.done);
      await tester.pumpAndSettle();
      expect(tester.widget<TextField>(find.byKey(const Key('plan-name-field'))).controller!.text, 'The host round');
      expect(find.text('The plan changed since the revision seen.'), findsOneWidget);
    });
  });

  group('the chart\'s changes', () {
    /// Pumps the chart of [plan] at 1600 wide, half an hour into it, with what the person may change.
    Future<void> pump(
      WidgetTester tester,
      PlanRead plan, {
      Future<void> Function(List<String> issues)? onOrder,
      Future<void> Function(PlanInputsRequest inputs)? onInputs,
      Future<void> Function(List<String> lanes)? onAnalyze,
      ValueChanged<String>? onIssue,
    }) async {
      tester.view.physicalSize = const Size(1600, 1100);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: PlanGantt(
              plan: plan,
              now: plan.placements.first.start!.add(const Duration(minutes: 30)),
              onOrder: onOrder,
              onInputs: onInputs,
              onAnalyze: onAnalyze,
              onIssue: onIssue,
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
    }

    testWidgets('an agent keeps its color when its stories and its bars are put in another order', (tester) async {
      // Harm: the person follows an agent by its color, and the color goes to another one while the plan runs.
      final json = smallPlanJson();
      final placements = (json['placements'] as List).cast<Map<String, dynamic>>();
      // The story's issue on a lane of its own, whose bar is the longer one.
      placements[1].addAll({'lane': 'Gorge', 'end': '2026-01-01T12:00:00Z'});
      final stories = (json['stories'] as List).cast<Map<String, dynamic>>();
      Future<List<Color>> byLength(List<Map<String, dynamic>> placed, List<Map<String, dynamic>> stories) async {
        await tester.pumpWidget(const SizedBox());
        final plan = planRead({...json, 'placements': placed, 'stories': stories});
        await pump(tester, plan);
        final widest = <Color, double>{};
        expect(
          tester.renderObject(find.byKey(const Key('plan-gantt'))),
          paints..everything((method, arguments) {
            if (method == #drawRRect) {
              final (shape, paint) = (arguments[0] as RRect, arguments[1] as Paint);
              widest.update(paint.color, (width) => max(width, shape.width), ifAbsent: () => shape.width);
            }
            return true;
          }),
        );
        final agents = {for (final color in planLaneColors(plan).values) color.toARGB32()};
        final lanes = [
          for (final color in widest.keys)
            if (agents.contains(color.toARGB32())) color,
        ];
        return lanes..sort((one, other) => widest[one]!.compareTo(widest[other]!));
      }

      final before = await byLength(placements, stories);
      expect(before, hasLength(2));
      expect(await byLength([...placements.reversed], [...stories.reversed]), before);
    });

    /// The names of the story table's rows from the top down, and each row's color.
    Map<String, Color?> storyRows(WidgetTester tester) {
      final rows = [
        for (final name in ['ST9', 'B900']) (tester.getTopLeft(find.byKey(Key('plan-story-up $name'))).dy, name),
      ]..sort((a, b) => a.$1.compareTo(b.$1));
      Color? colorOf(String name) {
        final marks = tester.widgetList<Container>(
          find.descendant(
            of: find.ancestor(of: find.byKey(Key('plan-story-up $name')), matching: find.byType(Row)).at(1),
            matching: find.byType(Container),
          ),
        );
        return [
          for (final mark in marks)
            if (mark.decoration case BoxDecoration(:final color?)) color,
        ].firstOrNull;
      }

      return {for (final (_, name) in rows) name: colorOf(name)};
    }

    testWidgets("the story list stands in the plan's own order, and a story keeps its color in it", (tester) async {
      // Harm: the person moves a story up, the planner keeps it, and the list shows nothing of it.
      final json = smallPlanJson();
      Future<Map<String, Color?>> shown(List<Object?> stories) async {
        await tester.pumpWidget(const SizedBox());
        await pump(tester, planRead({...json, 'stories': stories}), onOrder: (_) async {});
        await tester.tap(find.byKey(const Key('plan-show-details')));
        await tester.pumpAndSettle();
        return storyRows(tester);
      }

      final stories = json['stories'] as List;
      final first = await shown(stories);
      expect(first.keys, ['B900', 'ST9']);
      expect(first.values.toSet(), hasLength(2));
      final turned = await shown([...stories.reversed]);
      // ST9 ends after B900, so an order by the end would show no change.
      expect(turned.keys, ['ST9', 'B900']);
      expect(turned['ST9'], first['ST9']);
      expect(turned['B900'], first['B900']);
    });

    testWidgets('a story whose work starts after its last known end shows a dash for its end and its duration', (
      tester,
    ) async {
      final json = smallPlanJson();
      final placements = (json['placements'] as List).cast<Map<String, dynamic>>();
      placements[1].addAll({'start': '2026-01-01T10:03:00Z', 'end': '2026-01-01T10:09:00Z'});
      final plan = planRead({...json, 'placements': placements});
      expect(plan.stories.last.end, isNull);
      expect(plan.stories.first.end, isNotNull);
      await pump(tester, plan);
      await tester.tap(find.byKey(const Key('plan-show-details')));
      await tester.pumpAndSettle();
      expect(find.textContaining(RegExp(r'^-\d')), findsNothing);
      expect(find.descendant(of: find.byKey(const Key('plan-stories')), matching: find.text('–')), findsNWidgets(2));
    });

    test('one issue that starts after its story\'s last known end is enough to take that end back', () {
      // Harm: the page promises a story for a time at which one of its issues has not even begun.
      final json = smallPlanJson();
      final placements = (json['placements'] as List).cast<Map<String, dynamic>>();
      final plan = planRead({
        ...json,
        'placements': [
          ...placements,
          {
            ...placements.last,
            'group': 'ST9:A2',
            'issue': 'A2',
            'order': 2,
            'start': '2026-01-01T10:03:00Z',
            'end': '2026-01-01T10:09:00Z',
          },
        ],
      });
      expect(plan.stories.last.end, isNull);
      expect(plan.stories.first.end, isNotNull);
    });

    test('an agent whose work is done leaves its color to nobody while the page stands', () {
      final json = smallPlanJson();
      final placements = (json['placements'] as List).cast<Map<String, dynamic>>();
      PlanRead lanes(List<String> names) => planRead({
        ...json,
        'placements': [
          for (final name in names) {...placements.first, 'lane': name},
        ],
      });
      // More agents than a few, so that two names begin at one color.
      final all = [for (var at = 0; at < 16; at++) 'agent $at'];
      final first = planLaneColors(lanes(all));
      expect(first.values.toSet(), hasLength(16), reason: 'no two agents share one while there are enough');
      final left = planLaneColors(lanes(all.sublist(8)), first);
      for (final name in all.sublist(8)) {
        expect(left[name], first[name], reason: name);
      }
      final joined = planLaneColors(lanes([...all.sublist(8), 'another']), left);
      expect({for (final name in all) name: joined[name]}, {for (final name in all) name: first[name]});
    });

    test('an agent keeps its color when another one joins or leaves the plan and the page is opened anew', () {
      // Harm: the person knows an agent by its color, and finds another agent in it after the page was closed.
      final json = smallPlanJson();
      final placements = (json['placements'] as List).cast<Map<String, dynamic>>();
      Map<String, Color> opened(List<String> names) => planLaneColors(
        planRead({
          ...json,
          // The three names begin at one color.
          'agents': ['S', 'J', 'A'],
          'placements': [
            for (final name in names) {...placements.first, 'lane': name},
          ],
        }),
      );
      final two = opened(['J', 'S']);
      expect(two['J'], isNot(two['S']));
      final joined = opened(['J', 'S', 'A']);
      expect([joined['J'], joined['S']], [two['J'], two['S']]);
      expect({joined['J'], joined['S'], joined['A']}, hasLength(3));
      expect(opened(['S'])['S'], two['S']);
      // A repository without an agent is a row of its own; it takes no agent's color.
      final beside = opened(['J', 'S', '8']);
      expect([beside['J'], beside['S']], [two['J'], two['S']]);
      expect({joined['J'], joined['S'], joined['A']}, isNot(contains(beside['8'])));
    });

    /// Where the first bar of the first row stands, and where the row's right end is.
    (Offset, Offset) firstBarAndEnd(WidgetTester tester) {
      final chart = tester.getTopLeft(find.byKey(const Key('plan-gantt')));
      final width = tester.getSize(find.byKey(const Key('plan-gantt'))).width;
      const y = PlanGantt.axisHeight + PlanGantt.rowHeight / 2;
      return (chart + const Offset(30, y), chart + Offset(width - 6, y));
    }

    Future<void> drag(WidgetTester tester, Offset from, Offset to) async {
      // A mouse drags a bar; the chart's scrolling takes touch and trackpad alone.
      await tester.dragFrom(from, to - from, kind: PointerDeviceKind.mouse);
      await tester.pumpAndSettle();
    }

    testWidgets('an issue of no story dragged past the story\'s issue is sent as the new order', (tester) async {
      // Harm: an issue of no story cannot be moved in the plan, or its move never reaches the planner.
      final orders = <List<String>>[];
      await pump(tester, planRead(smallPlanJson()), onOrder: (issues) async => orders.add(issues));
      final (bar, end) = firstBarAndEnd(tester);
      await drag(tester, bar, end);
      expect(orders, [
        ['ST9:A1', 'B900'],
      ]);
    });

    testWidgets('a story\'s issue dragged before the issue of no story is sent as the new order', (tester) async {
      // Harm: a story's issue cannot be moved ahead of an issue of no story.
      final orders = <List<String>>[];
      final plan = planRead(smallPlanJson());
      await pump(tester, plan, onOrder: (issues) async => orders.add(issues));
      final (bar, end) = firstBarAndEnd(tester);
      // The story's bar is the second hour of three; dropped on the first bar's left half it goes before it.
      final story = Offset(bar.dx + (end.dx - bar.dx) / 2, bar.dy);
      await drag(tester, story, bar - const Offset(20, 0));
      expect(orders, [
        ['ST9:A1', 'B900'],
      ]);
    });

    /// The small plan with a second agent, Gorge, all of whose work is done: one issue, built and then reworked.
    Map<String, dynamic> withDone() {
      Map<String, Object?> done(String start, String end) => {
        'group': 'ST9:A7',
        'issue': 'A7',
        'shortName': 'A7',
        'title': 'An issue that is done',
        'size': 'S',
        'lane': 'Gorge',
        'repository': 'porelo-forge-clients',
        'start': '2026-01-01T$start:00Z',
        'end': '2026-01-01T$end:00Z',
      };
      return {
        ...smallPlanJson(),
        'done': [done('06:00', '07:00'), done('07:30', '08:00')],
      };
    }

    /// The middle of the first done bar, whose agent's row is the second one: 06:00 to 07:00 of 06:00 to 10:00.
    Future<Offset> firstDone(WidgetTester tester) async {
      final chart = find.byKey(const Key('plan-gantt'));
      final row = PlanGantt.axisHeight + PlanGantt.rowHeight * 1.5;
      return tester.getTopLeft(chart) + Offset(tester.getSize(chart).width / 8, row);
    }

    testWidgets('an agent whose work is all done keeps its row, and its done issue tells of itself and opens', (
      tester,
    ) async {
      // Harm: the chart loses what the plan achieved, or the person cannot tell or reach what a done bar is.
      final opened = <String>[];
      await pump(tester, planRead(withDone()), onIssue: opened.add);
      expect(find.text('Gorge'), findsOneWidget);
      expect(find.text('done'), findsOneWidget, reason: 'the legend names the bar');
      final bar = await firstDone(tester);
      final mouse = await tester.createGesture(kind: PointerDeviceKind.mouse);
      await mouse.addPointer(location: Offset.zero);
      addTearDown(mouse.removePointer);
      await mouse.moveTo(bar);
      await tester.pumpAndSettle();
      expect(find.text('A7  An issue that is done'), findsOneWidget);
      expect(find.text('Size S'), findsOneWidget);
      expect(find.text('Story ST9 A story of the plan'), findsOneWidget);
      expect(find.textContaining(RegExp(r'^Done: built .* to .*, 1h')), findsOneWidget);
      await tester.tapAt(bar, kind: PointerDeviceKind.mouse);
      await tester.pumpAndSettle();
      expect(opened, ['A7']);
    });

    testWidgets('a done issue is neither moved nor taken out, and counts for nothing that is to come', (tester) async {
      // Harm: a press on finished work changes the order of what is still to come, or asks to remove it.
      final orders = <List<String>>[];
      await pump(tester, planRead(withDone()), onOrder: (issues) async => orders.add(issues));
      final bar = await firstDone(tester);
      final (_, end) = firstBarAndEnd(tester);
      await drag(tester, bar, Offset(end.dx, bar.dy));
      await tester.tapAt(bar, buttons: kSecondaryButton, kind: PointerDeviceKind.mouse);
      await tester.pumpAndSettle();
      expect(orders, isEmpty);
      expect(find.textContaining('Remove'), findsNothing);
      // The issue of the other row still moves, with the done one left out of the order.
      final (first, _) = firstBarAndEnd(tester);
      final width = tester.getSize(find.byKey(const Key('plan-gantt'))).width;
      await drag(tester, first + Offset(width * 0.55, 0), first + Offset(width * 0.97, 0));
      expect(orders, [
        ['ST9:A1', 'B900'],
      ]);
      expect(find.textContaining('without a time'), findsNothing);
    });

    testWidgets('a sub-agent\'s done work counts for none of the sub-agents the lane still has', (tester) async {
      // Harm: with no sub-agent left the page shows one, + sends two and − changes nothing that is seen.
      final json = withDone();
      final done = (json['done'] as List).cast<Map<String, dynamic>>();
      final inputs = <PlanInputsRequest>[];
      await pump(
        tester,
        planRead({
          ...json,
          'done': [
            for (final each in done) {...each, 'lane': 'Core', 'subLane': 'sub-agent 1'},
          ],
        }),
        onInputs: (set) async => inputs.add(set),
      );
      expect(find.text('sub-agent 1'), findsOneWidget, reason: 'its done work keeps its row');
      expect(tester.widget<Text>(find.byKey(const Key('plan-sub-count Core'))).data, '0');
      await tester.tap(find.byKey(const Key('plan-sub-more Core')));
      await tester.pumpAndSettle();
      expect(inputs.single.subAgents, {'Core': 1});
      expect(tester.widget<Text>(find.byKey(const Key('plan-sub-count Core'))).data, '1');
      expect(find.text('sub-agent 1'), findsOneWidget);
    });

    testWidgets('an agent with done work alone keeps its place when new work comes to another one', (tester) async {
      // Harm: two rows change places under the person's hand because one of them was given an issue.
      final json = withDone();
      final done = (json['done'] as List).cast<Map<String, dynamic>>();
      final placements = (json['placements'] as List).cast<Map<String, dynamic>>();
      final both = {
        ...json,
        'done': [
          done.first,
          {...done.last, 'group': 'ST9:A8', 'issue': 'A8', 'shortName': 'A8', 'lane': 'Matrix'},
        ],
      };
      bool gorgeFirst() => tester.getTopLeft(find.text('Gorge')).dy < tester.getTopLeft(find.text('Matrix')).dy;
      await pump(tester, planRead(both));
      expect(gorgeFirst(), isTrue);
      await pump(
        tester,
        planRead({
          ...both,
          'placements': [
            ...placements,
            {...placements.last, 'group': 'ST9:A9', 'issue': 'A9', 'lane': 'Matrix', 'order': 2},
          ],
        }),
      );
      expect(gorgeFirst(), isTrue);
    });

    test('an issue built and then reworked has one bar each under one name, also while it is placed again', () {
      final json = withDone();
      final plan = planRead(json);
      expect([for (final built in plan.done) (built.name, built.start.hour)], [('A7', 6), ('A7', 7)]);
      expect(plan.placements, hasLength(2));
      final placements = (json['placements'] as List).cast<Map<String, dynamic>>();
      final again = planRead({
        ...json,
        'placements': [
          ...placements,
          {...placements.last, 'group': 'ST9:A7', 'issue': 'A7', 'shortName': 'A7', 'order': 2},
        ],
      });
      expect({for (final built in again.done) built.name}, {'A7'});
      expect(again.placements.last.name, 'A7');
    });

    testWidgets('a plan whose work is all done still shows it and does not say that nothing is placed yet', (
      tester,
    ) async {
      // Harm: the last issue lands, and the picture reads as if the plan had never begun.
      tester.view.physicalSize = const Size(1600, 1100);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: PlanGantt(
              plan: planRead({...withDone(), 'placements': <Object>[]}),
              now: DateTime.utc(2026, 1, 1, 9),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('Gorge'), findsOneWidget);
      expect(find.byKey(const Key('plan-empty')), findsNothing);
    });

    testWidgets('undo sends the order that stood before the last move', (tester) async {
      // Harm: a move cannot be taken back, or its undo leaves the plan in the moved order.
      final orders = <List<String>>[];
      await pump(tester, planRead(smallPlanJson()), onOrder: (issues) async => orders.add(issues));
      final (bar, end) = firstBarAndEnd(tester);
      await drag(tester, bar, end);
      await tester.tap(find.byKey(const Key('plan-undo-moves')));
      await tester.pumpAndSettle();
      expect(orders.last, ['B900', 'ST9:A1']);
      expect(find.byKey(const Key('plan-undo-moves')), findsNothing, reason: 'nothing is left to undo');
    });

    testWidgets('a refused move names the move and why', (tester) async {
      // Harm: a stale revision loses the person's move without a word.
      await pump(
        tester,
        planRead(smallPlanJson()),
        onOrder: (issues) async => throw const PlanningRefusal('PlanChanged', {}, 'The plan changed.'),
      );
      final (bar, end) = firstBarAndEnd(tester);
      await drag(tester, bar, end);
      final words = tester.widget<Text>(find.byKey(const Key('plan-order-refused'))).data!;
      expect(words, allOf(contains('Moving B900'), contains('the plan changed since it was read')));
      expect(find.byKey(const Key('plan-undo-moves')), findsNothing, reason: 'a refused move is nothing to undo');
    });

    testWidgets('+ sets a lane\'s sub-agents and stops at the most its agent allows', (tester) async {
      // Harm: the person sets more sub-agents than the lane's agent can use, or the count never reaches the planner.
      final inputs = <PlanInputsRequest>[];
      await pump(tester, planRead(smallPlanJson(mostSubAgents: 1)), onInputs: (set) async => inputs.add(set));
      expect(tester.widget<Text>(find.byKey(const Key('plan-sub-count Core'))).data, '0/1');
      await tester.tap(find.byKey(const Key('plan-sub-more Core')));
      await tester.pumpAndSettle();
      expect(inputs.single.subAgents, {'Core': 1});
      expect(tester.widget<Text>(find.byKey(const Key('plan-sub-count Core'))).data, '1/1');
      expect(tester.widget<OutlinedButton>(find.byKey(const Key('plan-sub-more Core'))).onPressed, isNull);
      expect(tester.widget<OutlinedButton>(find.byKey(const Key('plan-sub-less Core'))).onPressed, isNotNull);
    });

    testWidgets('the WIP limit, the end and the usage are sent as the person sets them', (tester) async {
      // Harm: the plan's bounds cannot be changed in its picture, or a field left alone is sent as changed.
      final inputs = <PlanInputsRequest>[];
      await pump(tester, planRead(smallPlanJson()), onInputs: (set) async => inputs.add(set));
      await tester.tap(find.byKey(const Key('plan-inputs')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('plan-inputs-wip')), '0');
      await tester.tap(find.byKey(const Key('plan-inputs-set')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('plan-inputs-wrong')), findsOneWidget, reason: 'a WIP limit of 0 is said wrong');
      await tester.enterText(find.byKey(const Key('plan-inputs-wip')), '3');
      await tester.enterText(find.byKey(const Key('plan-inputs-tokens')), '2000000');
      await tester.tap(find.byKey(const Key('plan-inputs-set')));
      await tester.pumpAndSettle();
      expect((inputs.single.wip, inputs.single.usage?.tokens, inputs.single.end), (3, 2000000, null));
    });

    testWidgets('Analyze Plan stands beside the name with new issues, is off while it runs and goes after the answer', (
      tester,
    ) async {
      // Harm: issues placed by rough minutes look estimated, or a second analysis starts over a running one.
      final answer = Completer<void>();
      final lanes = <List<String>>[];
      await pump(
        tester,
        planRead(smallPlanJson(notAnalyzed: true)),
        onAnalyze: (asked) {
          lanes.add(asked);
          return answer.future;
        },
      );
      expect(find.text('Analyze Plan · 1 new issue'), findsOneWidget);
      await tester.tap(find.byKey(const Key('plan-analyze')));
      await tester.pump();
      expect(lanes.single, ['Core']);
      expect(find.byKey(const Key('plan-lane-analyzing Core')), findsOneWidget);
      expect(tester.widget<FilledButton>(find.byKey(const Key('plan-analyze'))).onPressed, isNull);
      answer.complete();
      await pump(tester, planRead(smallPlanJson()), onAnalyze: (_) async {});
      expect(find.byKey(const Key('plan-analyze')), findsNothing);
    });

    testWidgets('takes an issue out with its step after asking, as the bar\'s menu offers', (tester) async {
      // Harm: a step is taken out alone, or an issue others wait for goes without the person knowing.
      final orders = <List<String>>[];
      final plan = mockPlan();
      await pump(tester, plan, onOrder: (issues) async => orders.add(issues));
      final (bar, _) = firstBarAndEnd(tester);
      // The first bar of the first row is the step B540.1 of B540, which B542 and F444 wait for.
      await tester.tapAt(bar, buttons: kSecondaryMouseButton);
      await tester.pumpAndSettle();
      expect(find.textContaining('Remove issue B540 from plan, with this sub-issue'), findsOneWidget);
      expect(find.textContaining('Remove whole story ST291 from plan'), findsOneWidget);
      await tester.tap(find.byKey(const Key('plan-bar-remove-issue')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('plan-remove-ask')), findsOneWidget);
      await tester.tap(find.byKey(const Key('plan-remove-sure')));
      await tester.pumpAndSettle();
      expect(orders.single, isNot(contains('ST291:B540')));
      expect(orders.single, containsAll(['ST291:B541', 'ST291:B542', 'B900']));
      expect(orders.single.where((group) => group.startsWith('ST291:B540')), isEmpty, reason: 'the step goes too');
    });

    testWidgets('an issue of no story\'s menu offers no whole story', (tester) async {
      // Harm: the menu offers to remove a story the issue does not belong to.
      await pump(tester, planRead(smallPlanJson()), onOrder: (issues) async {});
      final (bar, _) = firstBarAndEnd(tester);
      await tester.tapAt(bar, buttons: kSecondaryMouseButton);
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('plan-bar-remove-issue')), findsOneWidget);
      expect(find.byKey(const Key('plan-bar-remove-story')), findsNothing);
    });
  });
}

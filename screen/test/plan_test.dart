import 'dart:convert';
import 'dart:io';

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plan/plan_gantt.dart';
import 'package:porelo_planning/src/plan/plan_pick.dart';
import 'package:porelo_planning/src/plan/plan_read.dart';
import 'package:porelo_planning/src/plan/plan_schedule.dart';

/// The planner's mock plan, over the mock board's own made-up stories and issues, as the planner serves it.
PlanRead mockPlan() => PlanRead.from(
  jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>,
);

void main() {
  group('the plan read', () {
    test('takes the name, the lanes\' most sub-agents and an issue\'s step with its needs', () {
      // Harm: the picture shows no name, lets "+" past what the analysis allows, or draws a step as an issue.
      final plan = mockPlan();
      expect(plan.name, 'The mock round');
      expect(plan.subAgentsMost['Core'], 2);
      final step = plan.placements.singleWhere((p) => p.step != null);
      expect(step.group, 'ST291:B540:B540.1');
      expect(step.parent, 'ST291:B540');
      expect(step.title, 'B540 · B540.1', reason: 'a step is named by its issue and itself');
      expect(
        plan.placements.where((p) => p.needs.contains(step.group)).map((p) => p.group),
        containsAll(['ST291:B542', 'ST292:F444']),
      );
      expect(plan.placements.where((p) => p.critical), isNotEmpty);
    });
  });

  group('the draft scheduler', () {
    test('lays an issue\'s step before it on the same row and nothing before what it needs', () {
      // Harm: an issue's remaining work starts before its own step, or an issue starts before what it waits for.
      final plan = mockPlan();
      final laid = planSchedule(
        plan,
        subLanes: {
          'Core': ['sub-agent 1', 'sub-agent 2'],
          'Gorge': ['sub-agent 1'],
        },
        rank: [for (final s in plan.stories) s.story],
      );
      final byGroup = {for (final p in laid.placements) p.group: p};
      final step = byGroup['ST291:B540:B540.1']!;
      final issue = byGroup['ST291:B540']!;
      expect((issue.lane, issue.subLane), (step.lane, step.subLane), reason: 'one row for the issue and its step');
      expect(issue.start!.isBefore(step.end!), isFalse);
      for (final p in laid.placements) {
        for (final need in p.needs) {
          final source = byGroup[need];
          if (source != null) expect(p.start!.isBefore(source.end!), isFalse, reason: '${p.group} needs $need');
        }
      }
    });
  });

  group('the draft scheduler\'s critical path', () {
    test('runs from an issue back through its own step', () {
      // Harm: the issue that ends the plan is marked critical while the step it waited for is not.
      final json = jsonDecode(
        File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync(),
      ) as Map<String, dynamic>;
      json['placements'] = [
        for (final p in (json['placements'] as List).cast<Map<String, dynamic>>())
          if (p['group'] == 'ST291:B540' || p['group'] == 'ST291:B540:B540.1') {...p, 'needs': <String>[]},
      ];
      final plan = PlanRead.from(json);
      final laid = planSchedule(plan, subLanes: const {}, rank: [for (final s in plan.stories) s.story]);
      expect({for (final p in laid.placements) p.group: p.critical}, {'ST291:B540': true, 'ST291:B540:B540.1': true});
    });
  });

  group('the draft scheduler with a step another agent works', () {
    test('lays the issue on its own lane after the step', () {
      // Harm: a step on another agent's lane leaves its issue no row, and the draft cannot be laid at all.
      final json = jsonDecode(
        File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync(),
      ) as Map<String, dynamic>;
      json['placements'] = [
        for (final p in (json['placements'] as List).cast<Map<String, dynamic>>())
          if (p['group'] == 'ST291:B540')
            {...p, 'needs': <String>[]}
          else if (p['group'] == 'ST291:B540:B540.1')
            {...p, 'needs': <String>[], 'lane': 'Frontend', 'subLane': null},
      ];
      final plan = PlanRead.from(json);
      final laid = {
        for (final p in planSchedule(
          plan,
          subLanes: const {},
          rank: [for (final s in plan.stories) s.story],
        ).placements)
          p.group: p,
      };
      final issue = laid['ST291:B540']!;
      expect(issue.lane, 'Core');
      expect(issue.start!.isBefore(laid['ST291:B540:B540.1']!.end!), isFalse);
    });
  });

  group('a story to pick', () {
    test('matches a search when every word is found in it or its issues', () {
      // Harm: a person who types two words finds stories that hold only one of them.
      const story = PlanCandidateStory(
        id: 'ST9',
        title: 'Plan the stories',
        link: null,
        issues: [PlanCandidateIssue(id: 'B1', title: 'A window', repository: 'porelo')],
      );
      expect(story.matches('plan window'), isTrue);
      expect(story.matches('plan door'), isFalse);
      expect(story.matches(''), isTrue);
    });
  });

  group('the chart', () {
    Future<void> pump(WidgetTester tester, PlanRead plan, {List<PlanCandidateStory> candidates = const []}) async {
      tester.view.physicalSize = const Size(1600, 1100);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: PlanGantt(
              plan: plan,
              now: plan.placements.first.start!.add(const Duration(minutes: 30)),
              candidates: candidates,
              onAnalyze: (lanes) async => {for (final lane in lanes) lane: 1},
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

    testWidgets('takes an issue out with its step after asking, as the bar\'s menu offers', (tester) async {
      // Harm: a step is taken out alone, or an issue others wait for goes without the person knowing.
      final plan = mockPlan();
      await pump(tester, plan);
      final gantt = tester.getTopLeft(find.byKey(const Key('plan-gantt')));
      // The first bar of the first row is the step B540.1 of B540, which B542 and F444 wait for.
      await tester.tapAt(gantt + const Offset(30, PlanGantt.axisHeight + 18), buttons: kSecondaryMouseButton);
      await tester.pumpAndSettle();
      expect(find.textContaining('Remove issue B540 from plan, with this sub-issue'), findsOneWidget);
      await tester.tap(find.byKey(const Key('plan-bar-remove-issue')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('plan-remove-ask')), findsOneWidget);
      await tester.tap(find.byKey(const Key('plan-remove-sure')));
      await tester.pumpAndSettle();
      expect(find.textContaining('changed in the draft'), findsOneWidget);
      expect(find.textContaining('B540'), findsNothing);
    });

    testWidgets('keeps picked stories over a new search and clears them all at once', (tester) async {
      // Harm: a person's picks vanish when the search changes, or cannot be undone in one step.
      const candidates = [
        PlanCandidateStory(
          id: 'ST1',
          title: 'Builds on the host',
          link: null,
          issues: [PlanCandidateIssue(id: 'HO1', title: 'Host work', repository: 'porelo-host')],
        ),
        PlanCandidateStory(
          id: 'ST2',
          title: 'Release tools',
          link: null,
          issues: [PlanCandidateIssue(id: 'BT1', title: 'Tool work', repository: 'porelo-buildtools')],
        ),
      ];
      await pump(tester, mockPlan(), candidates: candidates);
      await tester.tap(find.byKey(const Key('plan-add')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('plan-pick-search')), 'host');
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('plan-pick-story ST1')));
      await tester.enterText(find.byKey(const Key('plan-pick-search')), 'release');
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('plan-pick-story ST2')));
      await tester.pumpAndSettle();
      String count() => tester.widget<Text>(find.byKey(const Key('plan-pick-count'))).data!;
      expect(count(), startsWith('2 issues of 2 stories picked'));
      await tester.tap(find.byKey(const Key('plan-pick-clear')));
      await tester.pumpAndSettle();
      expect(count(), startsWith('0 issues'));
    });
  });
}

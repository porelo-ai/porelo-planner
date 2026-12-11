import 'dart:convert';
import 'dart:io';

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/client.dart';
import 'package:porelo_planning/src/plan/plan_gantt.dart';
import 'package:porelo_planning/src/plan/plan_pick.dart';
import 'package:porelo_planning/src/plan/plan_read.dart';
import 'package:porelo_planning/src/plan/plan_schedule.dart';

/// The planner's mock plan, over the mock board's own made-up stories and issues, as the planner serves it.
Map<String, dynamic> mockPlanJson() =>
    jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>;

/// [mockPlanJson] read.
PlanRead mockPlan() => PlanRead.from(mockPlanJson());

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

  group('the mock source\'s rename', () {
    test('refuses a stale revision and a name outside its rules, and takes one on', () async {
      // Harm: the window's tests of a rename meet another answer than the planner gives.
      final source = MockPlanningSource()..plans['any'] = mockPlanJson();
      final seen = (await source.readPlan('any')).revision;
      Future<String> refused(String name, int at) async {
        try {
          await source.renamePlan('any', name, at);
        } on PlanningRefusal catch (refusal) {
          return refusal.name;
        }
        return 'renamed';
      }

      expect(await refused('A', seen + 1), 'PlanChanged');
      expect(await refused('  ', seen), 'InvalidInput');
      expect(await refused('a' * 121, seen), 'InvalidInput');
      expect(await refused('two\nlines', seen), 'InvalidInput');
      expect(await refused('a\tb', seen), 'InvalidInput', reason: 'a tab');
      expect(await refused('a\u2028b', seen), 'InvalidInput', reason: 'a line separator');
      expect(await refused('a\u0085b', seen), 'InvalidInput', reason: 'a NEL');
      expect(await refused('a${String.fromCharCode(0xD800)}b', seen), 'InvalidInput', reason: 'a lone surrogate');
      expect(await refused('\u{1F600}' * 121, seen), 'InvalidInput', reason: '121 code points');
      final renamed = await source.renamePlan('any', ' Named ', seen);
      expect((renamed.name, renamed.revision), ('Named', seen + 1));
      final emoji = await source.renamePlan('any', '\u{1F600}' * 120, seen + 1);
      expect(emoji.name!.runes.length, 120, reason: '120 code points, 240 UTF-16 units, taken');
      expect(renamed.placements, isEmpty, reason: 'answered without its placements');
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
    Future<void> pump(
      WidgetTester tester,
      PlanRead plan, {
      List<PlanCandidateStory> candidates = const [],
      Future<void> Function(String name)? onRename,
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
              candidates: candidates,
              onAnalyze: (lanes) async => {for (final lane in lanes) lane: 1},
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

    testWidgets('renames the plan through the source on the revision it was read at', (tester) async {
      // Harm: the person's name never reaches the planner, or lands on a plan revision they never saw.
      final source = MockPlanningSource()..plans['any'] = mockPlanJson();
      final plan = await source.readPlan('any');
      await pump(tester, plan, onRename: (name) => source.renamePlan('any', name, plan.revision));
      await tester.tap(find.byKey(const Key('plan-name-edit')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('plan-name-field')), 'The host round');
      await tester.testTextInput.receiveAction(TextInputAction.done);
      await tester.pumpAndSettle();
      expect(find.text('The host round'), findsOneWidget);
      final read = await source.readPlan('any');
      expect((read.name, read.revision), ('The host round', plan.revision + 1));
    });

    testWidgets('shows the name of a plan read again after a rename', (tester) async {
      // Harm: after a rename the picture keeps the person's old name over a newer one read from the planner.
      final source = MockPlanningSource()..plans['any'] = mockPlanJson();
      final plan = await source.readPlan('any');
      await pump(tester, plan, onRename: (name) => source.renamePlan('any', name, plan.revision));
      await tester.tap(find.byKey(const Key('plan-name-edit')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('plan-name-field')), 'The host round');
      await tester.testTextInput.receiveAction(TextInputAction.done);
      await tester.pumpAndSettle();
      await pump(tester, PlanRead.from({...mockPlanJson(), 'name': 'Named elsewhere'}));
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

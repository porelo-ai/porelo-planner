import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board/planning_board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_gantt.dart';
import 'package:porelo_planning/src/plans/plan_view.dart';

import 'support/story_work_support.dart';

const _issues = Key('story-bound-issues');
const _minutes = Key('story-bound-minutes');
const _set = Key('story-bound-set');

/// The planner's mock plan with [bounds] of what the assistant may add and [used] of it.
Map<String, dynamic> _plan({Map<String, dynamic>? bounds, Map<String, dynamic>? used}) {
  final plan =
      jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>;
  (plan['bounds'] as Map<String, dynamic>).addAll({'storyBounds': ?bounds, 'storyUsed': ?used});
  return plan;
}

Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
  await settle(tester);
}

/// Shows [plan] and opens its story ST291 in the panel.
Future<MockPlanningSource> _story(WidgetTester tester, Map<String, dynamic> plan) async {
  final source = MockPlanningSource()
    ..boards['demo'] = mockPlanningBoard()
    ..plans['demo'] = plan;
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  tester.view
    ..physicalSize = const Size(1600, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningPlanView(board: board, now: () => DateTime.utc(2026, 1, 1, 15, 30)),
      ),
    ),
  );
  await _answered(tester);
  final chart = tester.getTopLeft(find.byKey(const Key('plan-gantt')));
  await tester.tapAt(chart + const Offset(30, PlanGantt.axisHeight + 18));
  await _answered(tester);
  await tester.tap(find.byKey(const Key('plan-crumb story')));
  await _answered(tester);
  return source;
}

Future<void> _press(WidgetTester tester, String issues, String minutes) async {
  await tester.enterText(find.byKey(_issues), issues);
  await tester.enterText(find.byKey(_minutes), minutes);
  await tester.tap(find.byKey(_set));
  await _answered(tester);
}

Map<String, Object?> _sent(MockPlanningSource source) => {
  for (final each in source.planInputs.last.storyBounds!.entries) each.key: each.value.toJson(),
};

void main() {
  const other = {'issues': 1, 'minutes': 30};

  // Harm: setting one story's bound takes away the bounds of the others, since the planner takes them all at once.
  testWidgets('a bound set for a story leaves the others\' as they are', (tester) async {
    final source = await _story(tester, _plan(bounds: {'ST292': other}));
    expect(find.text('No bound is set: the assistant adds no issue to this story.'), findsOneWidget);
    await _press(tester, '3', '120');
    expect(_sent(source), {
      'ST292': other,
      'ST291': {'issues': 3, 'minutes': 120},
    });
    expect(find.text('Used: 0 of 3 issues, 0 of 120 minutes'), findsOneWidget, reason: 'read anew');
  });

  // Harm: a person cannot take back what they allowed the assistant.
  testWidgets('both fields left empty take the story\'s bound away', (tester) async {
    final source = await _story(
      tester,
      _plan(
        bounds: {
          'ST291': {'issues': 3, 'minutes': 120},
          'ST292': other,
        },
      ),
    );
    await _press(tester, '', '');
    expect(_sent(source), {'ST292': other});
    expect(find.text('No bound is set: the assistant adds no issue to this story.'), findsOneWidget);
  });

  // Harm: half a bound or a typing slip is sent as a bound the person did not mean.
  testWidgets('what is no whole number is sent nowhere', (tester) async {
    final source = await _story(tester, _plan());
    for (final (issues, minutes) in const [('3', ''), ('', '60'), ('-1', '60'), ('two', '60'), ('1', '1.5')]) {
      await _press(tester, issues, minutes);
      expect(source.planInputs, isEmpty, reason: '"$issues" and "$minutes"');
      expect(find.byKey(const Key('story-bound-wrong')), findsOneWidget, reason: '"$issues" and "$minutes"');
    }
  });

  // Harm: a refused bound looks set.
  testWidgets('a refusal is told beside the fields', (tester) async {
    final plan = _plan();
    final source = await _story(tester, plan);
    plan['revision'] = (plan['revision'] as int) + 1;
    await _press(tester, '3', '120');
    expect(source.planInputs, isEmpty);
    expect(
      find.text('The bound was not set: The plan changed since the revision seen.'),
      findsOneWidget,
      reason: 'the planner\'s own words',
    );
  });

  // Harm: the person does not see why the assistant adds nothing more, by issues or by minutes alone.
  for (final (used, reached) in const [
    ({'issues': 1, 'minutes': 40}, false),
    ({'issues': 3, 'minutes': 110}, true),
    ({'issues': 1, 'minutes': 120}, true),
  ]) {
    testWidgets('$used of 3 issues and 120 minutes says ${reached ? '' : 'not '}that the bound is reached', (
      tester,
    ) async {
      await _story(
        tester,
        _plan(
          bounds: {
            'ST291': {'issues': 3, 'minutes': 120},
          },
          used: {'ST291': used},
        ),
      );
      expect(find.text('Used: ${used['issues']} of 3 issues, ${used['minutes']} of 120 minutes'), findsOneWidget);
      expect(
        find.text('The bound is reached: the assistant adds no further issue to this story.'),
        reached ? findsOneWidget : findsNothing,
      );
    });
  }

  // Harm: an ended plan offers a change the planner refuses.
  testWidgets('an ended plan shows what was used and takes no bound', (tester) async {
    final plan = _plan(
      bounds: {
        'ST291': {'issues': 3, 'minutes': 120},
      },
      used: {
        'ST291': {'issues': 2, 'minutes': 75},
      },
    );
    plan['state'] = 'ENDED';
    plan['ended'] = {'code': 'ENDED_BY_PERSON', 'text': 'The person ended the plan.'};
    await _story(tester, plan);
    expect(find.text('Used: 2 of 3 issues, 75 of 120 minutes'), findsOneWidget);
    expect(find.byKey(_set), findsNothing);
    expect(find.byKey(_issues), findsNothing);
  });
}

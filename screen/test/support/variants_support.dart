/// Two running plans of one project, each with variants of its own, for the tests of the variants' page.
library;

import 'dart:convert';
import 'dart:io';

import 'package:porelo_contracts_planner/planner.dart' show PlanInputsRequest, PlanSeen;
import 'package:porelo_planning/planning_fake.dart';

/// The longest name a variant may have, 120 characters, as one word without a blank.
const longWord =
    'AsFirstPlannedBeforeTheServerForTheRehearsalWasRentedForASecondWeekAndBeforeTheRoomMovedToItsNewHostWithItsRecordsWhole!';

/// The planner's mock plan with each story's end at P80 but the last one's, which is not measured, and one long title.
Map<String, dynamic> _measured() {
  final plan =
      jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>;
  final stories = (plan['stories'] as List).cast<Map<String, dynamic>>();
  for (final story in stories.take(stories.length - 1)) {
    story['endWithEveryIssueAtP80'] = DateTime.parse(story['endByEstimates'] as String)
        .add(const Duration(minutes: 95))
        .toIso8601String();
  }
  stories[1]['title'] = 'The host run by a program of its own, built like porelo, tested on every distribution it is delivered for, WSL too';
  stories[4]['title'] = longWord;
  return plan;
}

/// A planner whose project `demo` runs `mock-plan` and `second-plan` beside it: the first keeps the variants
/// `Core with two sub-agents`, [longWord] and `The forge first`, the second `Only of the second plan`.
Future<MockPlanningSource> comparedPlans() async {
  final source = MockPlanningSource()
    ..boards['demo'] = mockPlanningBoard()
    ..plans['demo'] = _measured()
    ..releasedPlans['demo'] = [
      {..._measured(), 'id': 'second-plan', 'name': 'The second round'},
    ];
  await source.keepVariant('demo', 'second-plan', 'Only of the second plan', 1);
  await source.keepVariant('demo', 'mock-plan', longWord, 1);
  await source.setPlanInputs(
    'demo',
    'mock-plan',
    const PlanInputsRequest(subAgents: {'Core': 2}, seen: PlanSeen(revision: 1)),
  );
  await source.keepVariant('demo', 'mock-plan', 'Core with two sub-agents', 2);
  await source.orderPlan('demo', 'mock-plan', const ['ST72', 'ST291', 'ST295', 'ST292', 'ST23', 'B900'], 2);
  await source.keepVariant('demo', 'mock-plan', 'The forge first', 3);
  for (final (index, variant) in source.planVariants['demo/mock-plan']!.indexed) {
    variant['at'] = DateTime.utc(2026, 1, 1, 14 + index, 20).toIso8601String();
  }
  return source;
}

/// Makes each of the lane Core's bars of `mock-plan` [longer] and places the plan anew, one revision on, as measured
/// work does: no input changes, and what the inputs give does.
Future<void> coreTakes(MockPlanningSource source, Duration longer) async {
  final plan = source.plans['demo']!;
  for (final placed in (plan['placements'] as List).cast<Map<String, dynamic>>()) {
    if (placed['lane'] != 'Core' || placed['end'] == null) continue;
    placed['end'] = DateTime.parse(placed['end'] as String).add(longer).toIso8601String();
  }
  await source.setPlanInputs('demo', 'mock-plan', PlanInputsRequest(seen: PlanSeen(revision: plan['revision'] as int)));
}

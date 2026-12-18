import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/shared/client.dart';
import 'package:porelo_planning/src/plans/plan_durations.dart';

void main() {
  group('the durations', () {
    test('give a repository\'s 80th percentile of a size, else the project\'s, else none', () {
      // Harm: a running issue is marked late against another size, or never marked because its repository has few
      // finished issues of its own.
      final durations = PlanDurations.fromRows([
        ['porelo', 'M', 90],
        [null, 'M', 120],
        [null, 'L', 300],
      ]);
      expect(durations.p80('porelo', 'M'), const Duration(minutes: 90));
      expect(durations.p80('porelo-host', 'M'), const Duration(minutes: 120));
      expect(durations.p80('porelo', 'L'), const Duration(minutes: 300));
      expect(durations.p80('porelo', 'XS'), isNull);
    });

    test('refuse a row that is not repository, size and minutes', () {
      // Harm: a changed view marks every bar late, or none, without a word.
      expect(
        () => PlanDurations.fromRows([
          ['porelo', 'M'],
        ]),
        throwsFormatException,
      );
      expect(
        () => PlanDurations.fromRows([
          ['porelo', 'M', 'ninety'],
        ]),
        throwsFormatException,
      );
    });

    test('of the stand-in are read through the query the planner answers', () async {
      // Harm: the screen asks the planner's model a question it refuses, or the stand-in answers none.
      final source = MockPlanningSource()
        ..durations['any'] = [
          [null, 'M', 120],
        ];
      final read = await source.readDurations('any');
      expect(read.p80('porelo', 'M'), const Duration(minutes: 120));
      expect(planDurationsQuery, contains('FROM durations'));
    });

    test('of a project the planner measured nothing of are empty, not a refusal', () async {
      // Harm: a planner in the mock mode, which answers durations with no rows, hides the plan's picture.
      final read = await MockPlanningSource().readDurations('any');
      expect(read.p80('porelo', 'M'), isNull);
      expect(const PlanningRefusal('x').name, 'x');
    });
  });
}

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDeputy, PlanPlacement, PlanPlacementTask, PlanWorkTask;
import 'package:porelo_planning/src/plans/plan_deputy.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';
import 'package:porelo_planning/src/plans/ui/run_widgets.dart';
import 'package:porelo_planning/src/plans/ui/weaker_protection.dart';

import 'support/served_story_work.dart';

const _gate = "A task's work cannot be held at the git gate for a person.";
const _unknown = 'Its runtime is not known, so no protection is certain.';

PlanWorkTask _task(Map<String, Object?> facts) => PlanWorkTask.fromJson(
  servedRunTask()
    ..removeWhere((member, _) => const {'weaker', 'runtime', 'lacks'}.contains(member))
    ..addAll(facts),
);

PlanPlaced _placed(List<PlanPlacementTask>? tasks) => PlanPlaced(
  PlanPlacement.fromJson({
    'group': 'ST1:A1',
    'issue': 'A1',
    'lane': 'Core',
    'kind': 'GROUP',
    'order': 1,
    'reason': {'code': 'AT_WORK', 'text': 'At work.'},
    if (tasks != null) 'tasks': [for (final task in tasks) task.toJson()],
  }),
);

void main() {
  // Harm: a task without a gate, or one nothing is known of, reads as fully protected on its story's and issue's page.
  testWidgets("a task's line names what it lacks, and a whole one has none", (tester) async {
    Future<void> show(Map<String, Object?> facts, {bool opens = true}) => tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: BoardTaskLink(name: 'build', onOpen: () {}, unavailable: null, run: _task(facts), opens: opens),
        ),
      ),
    );

    for (final opens in [true, false]) {
      await show({
        'weaker': true,
        'runtime': 'microsandbox',
        'lacks': ['gate'],
      }, opens: opens);
      expect(find.text('Weaker protection under microsandbox: $_gate'), findsOneWidget);
      expect(find.byIcon(weakerProtectionSign), findsOneWidget);
      await show(const {}, opens: opens);
      expect(find.text(_unknown), findsOneWidget, reason: 'nothing said is never whole');
      await show({'weaker': false, 'runtime': 'gvisor', 'lacks': <String>[]}, opens: opens);
      expect(find.byIcon(weakerProtectionSign), findsNothing, reason: 'gVisor alone is not weaker');
    }
  });

  // Harm: the chart marks a group none of whose tasks is weaker, leaves out one of two, or says what one of them lacks
  // as if it were the other's.
  test("a group says what its weaker tasks lack, by name where there are several, and nothing before one started", () {
    expect(_placed(null).weaker, isEmpty);
    expect(
      _placed(const [
        PlanPlacementTask(task: 'a', weaker: false, runtime: 'standard', lacks: []),
        PlanPlacementTask(task: 'b', weaker: true, runtime: 'microsandbox', lacks: ['gate', 'new_word']),
        PlanPlacementTask(task: 'c'),
      ]).weaker,
      ['b: Weaker protection under microsandbox: $_gate new_word.', 'c: $_unknown'],
    );
    expect(
      _placed(const [
        PlanPlacementTask(task: 'a', weaker: false, runtime: 'standard', lacks: []),
        PlanPlacementTask(task: 'c'),
      ]).weaker,
      [_unknown],
      reason: 'the one marked task needs no name',
    );
  });

  // Harm: a deputy without a gate reads as the one before it.
  test("each time the deputy ran has its own words", () {
    final read = PlanDeputyRead(
      PlanDeputy.fromJson(const {
        'state': 'RUNNING',
        'switches': <Object>[],
        'ran': [
          {
            'since': '2026-01-01T14:02:00Z',
            'until': '2026-01-01T14:20:00Z',
            'weaker': false,
            'runtime': 'standard',
            'lacks': <String>[],
          },
          {
            'since': '2026-01-01T14:28:00Z',
            'weaker': true,
            'runtime': 'microsandbox',
            'lacks': ['gate'],
          },
        ],
        'acts': <Object>[],
      }),
    );
    expect([for (final (_, _, weaker) in read.ran) weaker], [null, 'Weaker protection under microsandbox: $_gate']);
  });
}

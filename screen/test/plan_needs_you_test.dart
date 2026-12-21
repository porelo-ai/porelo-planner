import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/block/needs_you_runs.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';
import 'package:porelo_planning/src/shared/planning_machines.dart';

import 'support/fake_planning.dart';
import 'support/both_blocks.dart';

/// A source whose projects' work names the plans that ask, and whose plans are listed by name and end.
class _Source extends FakePlanningSource {
  _Source() : super(smallBoard());

  final works = <String, Map<String, dynamic>>{};
  final plans = <Map<String, dynamic>>[];

  @override
  Future<ProjectWorkRead> readProjectWork(String project) async =>
      ProjectWorkRead.from(works[project] ?? {'runs': <Object>[], 'needsYou': <Object>[]});

  @override
  Future<PlansList> readPlans() async => PlansList.from({'plans': plans});
}

/// A running plan's stock that asks the person: its released tasks are all started.
Map<String, dynamic> _asking(String plan) => {'plan': plan, 'keysWanted': 8, 'keysLeft': 0, 'needsYou': true};

Map<String, dynamic> _summary(String id, String project, String name) => {
  'id': id,
  'name': name,
  'state': 'RUNNING',
  'project': project,
  'revision': 4,
  'stories': <Object>[],
  'issues': 8,
  'built': 0,
  'bounds': {'end': '2099-01-01T18:00:00Z', 'tokens': 600000000},
  'needsYou': 1,
  'lanes': <Object>[],
};

PlanningProvider _listed(_Source source, {int second = 3}) => PlanningProvider(
  name: 'local',
  connected: true,
  projects: ['first', 'second'],
  tracker: source,
  planner: source,
  projectEntries: [
    PlanningProjectEntry(name: 'first', state: PlanningProjectState.open, needsYou: 1, atWork: 0),
    PlanningProjectEntry(name: 'second', state: PlanningProjectState.open, needsYou: second, atWork: 0),
  ],
);

void main() {
  // Harm: eight issues of one plan waiting for a release are eight rows and eight presses, and a plan stopped at its
  // bound on tokens is counted with no row to raise it from.
  test('a plan that asks is one row in Needs you, for the shown project and the others alike', () async {
    final source = _Source()
      ..works['first'] = {
        'runs': <Object>[],
        // The planner names the issues of a plan that wait for a key as no item of their own.
        'needsYou': <Object>[],
        'planStocks': [_asking('P1')],
      }
      ..works['second'] = {
        'runs': <Object>[],
        'needsYou': <Object>[],
        'planStocks': [_asking('P2'), _asking('P3')],
        'plansOverBound': [
          {
            'plan': 'P4',
            'reached': [
              {'bound': 600000000, 'used': 600100000},
            ],
          },
        ],
      }
      ..plans.addAll([
        _summary('P1', 'first', 'Round 13'),
        _summary('P2', 'second', 'Round 14'),
        _summary('P3', 'second', 'Round 15'),
        _summary('P4', 'second', 'Round 16'),
      ]);
    final client = FakePlanningClient([_listed(source)]);
    final host = FakeBlockHost();
    final block = BothBlocks(host, client: client);
    addTearDown(() async {
      block.dispose();
      host.dispose();
      client.dispose();
      await source.close();
    });
    await pumpEventQueue();
    final rows = block.panels.value.whereType<NeedsYouPlan>().toList();
    expect(
      [for (final row in rows) (row.project, row.name)],
      [('first', 'Round 13'), ('second', 'Round 14'), ('second', 'Round 15'), ('second', 'Round 16')],
    );
    expect(rows.map((row) => row.end), everyElement(DateTime.utc(2099, 1, 1, 18)), reason: 'the plan\'s own end');
    expect(rows.last.asking.overBound?.reached.single.bound, 600000000, reason: 'the bound it reached');
    expect(block.plans.needsCount(block.boards.selected!), 1, reason: 'the shown project\'s plan counts once');
    expect(
      planBoundWords('Round 16', rows.last.asking.overBound!.reached.single),
      'Plan “Round 16” reached its bound of 600 million tokens, so it starts nothing more.',
    );
  });

  // Harm: a plan stopped at its bound whose issue also waits for a key is two rows with one id, counted twice.
  test('a plan both past its bound and waiting for a key is one row, its bound standing', () async {
    final source = _Source()
      ..works['first'] = {
        'runs': <Object>[],
        'needsYou': <Object>[],
        'planStocks': [_asking('P1')],
        'plansOverBound': [
          {
            'plan': 'P1',
            'reached': [
              {'bound': 600000000, 'used': 600100000},
            ],
          },
        ],
      }
      ..plans.add(_summary('P1', 'first', 'Round 13'));
    final client = FakePlanningClient([_listed(source, second: 0)]);
    final host = FakeBlockHost();
    final block = BothBlocks(host, client: client);
    addTearDown(() async {
      block.dispose();
      host.dispose();
      client.dispose();
      await source.close();
    });
    await pumpEventQueue();
    final rows = block.panels.value.whereType<NeedsYouPlan>().toList();
    expect([for (final row in rows) row.name], ['Round 13'], reason: 'one row');
    expect(rows.single.asking.overBound, isNotNull, reason: 'a plan stopped at its bound starts nothing');
    expect(rows.single.asking.stock, isNull, reason: 'so no release is offered beside it');
    expect(block.plans.needsCount(block.boards.selected!), 1, reason: 'counted once');
  });
}

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        Analysis,
        AnalysisRelease,
        OpenAnalysis,
        PlanBoundReached,
        PlansList,
        ProjectRow,
        ProjectRowState,
        ProjectWorkReply;
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/block/needs_you_runs.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/analysis_source.dart';
import 'package:porelo_planning/src/plans/open_analyses.dart';

import 'support/analysis_support.dart';
import 'support/fake_planning.dart';
import 'support/both_blocks.dart';

/// A source whose projects' work names the plans that ask, and whose plans are listed by name and end.
class _Source extends FakePlanningSource {
  _Source() : super(smallBoard());

  final works = <String, Map<String, dynamic>>{};
  final plans = <Map<String, dynamic>>[];

  @override
  Future<ProjectWorkReply> readProjectWork(String project) async =>
      ProjectWorkReply.fromJson(works[project] ?? {'runs': <Object>[], 'needsYou': <Object>[]});

  @override
  Future<PlansList> readPlans() async => PlansList.fromJson({'plans': plans});
}

/// The open analyses of each project.
class _Analyses extends Fake implements AnalysisSource {
  @override
  final open = OpenAnalyses();

  /// What a read answers, by the analysis's id; one not named here cannot be read.
  final answers = <String, Analysis>{};

  /// The ids read, in order.
  final read = <String>[];

  @override
  Future<Analysis> readAnalysis(String project, String analysis) async {
    read.add(analysis);
    final answer = answers[analysis] ?? (throw StateError('$analysis cannot be read'));
    open.told(project, answer);
    return answer;
  }
}

/// A source that also analyzes stories.
class _Analyzing extends _Source implements AnalysesOffered {
  @override
  final _Analyses analyses = _Analyses();
}

/// The analysis [id] of the story S1 in [standing], with the questions [open] and [answered] by their keys.
Analysis _analysis(String id, String standing, {List<String> open = const [], List<String> answered = const []}) =>
    Analysis.fromJson({
      ...analysisOf(
        analysis: id,
        stories: const ['S1'],
        chat: 'analysis-$id',
        state: 'RUNNING',
        bound: 1,
        release: const AnalysisRelease(
          stock: 'planner/analysis/a1',
          tasksWanted: 1,
          releaseRepositories: [],
          wholeProject: false,
          until: '2099-01-01T18:00:00Z',
        ),
      ).toJson(),
      'standing': standing,
      'questions': [
        for (final key in [...open, ...answered])
          {
            'key': key,
            'agent': 'Agent repo',
            'issues': ['I1'],
            'standing': open.contains(key) ? 'OPEN' : 'ANSWERED',
            'text': 'Where?',
            'example': 'Here.',
            'choices': <Object>[],
            if (!open.contains(key)) 'answer': {'question': key, 'text': 'There.'},
          },
      ],
    });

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

PlanningProvider _listed(_Source source, {int second = 3, List<OpenAnalysis>? analyses, String name = 'local'}) =>
    PlanningProvider(
      name: name,
      connected: true,
      projects: ['first', 'second'],
      tracker: source,
      planner: source,
      projectEntries: [
        ProjectRow(name: 'first', state: ProjectRowState.open, needsYou: 1, atWork: 0),
        ProjectRow(name: 'second', state: ProjectRowState.open, needsYou: second, atWork: 0, analyses: analyses),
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
    // Harm: the model refused every request, and the person reads that the plan used up its tokens.
    expect(
      planBoundWords('Round 16', PlanBoundReached(bound: 600000000)),
      'The tokens the tasks of plan “Round 16” used could not be read, as when the model refuses every request, '
      'so it starts nothing more under its bound of 600 million tokens.',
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

  // Harm: an analysis that waits stands nowhere, or once for each of its issues, or goes on asking while it runs.
  test('an analysis that asks is one row and one in the count, in the shown project and in another', () async {
    final source = _Analyzing()
      ..works['second'] = {
        'runs': <Object>[],
        'needsYou': [
          {
            'analysis': {
              'analysis': 'a2',
              'stories': ['S9'],
              'standing': 'STOPPED',
            },
            'since': '2026-12-20T10:00:00Z',
          },
        ],
      };
    final client = FakePlanningClient([_listed(source, second: 1)]);
    final host = FakeBlockHost();
    final block = BothBlocks(host, client: client);
    addTearDown(() async {
      block.dispose();
      host.dispose();
      client.dispose();
      await source.close();
    });
    await pumpEventQueue();
    List<String> rows(String project) => [
      for (final row in block.panels.value)
        if (row.project == project) row.id,
    ];
    int? count() => block.plans.needsCount(block.boards.selected!);
    final before = count()!;
    expect(rows('second'), hasLength(1), reason: 'the other project\'s analysis asks');
    expect(rows('first'), isEmpty);

    final open = source.analyses.open..told('first', _analysis('a1', 'RUNNING'));
    await pumpEventQueue();
    expect(rows('first'), isEmpty, reason: 'a running analysis asks for nothing');
    expect(count(), before);

    for (final standing in ['READY', 'QUESTION', 'STOPPED', 'NOT_STARTED']) {
      open.told('first', _analysis('a1', standing));
      await pumpEventQueue();
      expect(rows('first'), hasLength(1), reason: standing);
      expect(count(), before + 1, reason: standing);
    }

    // Harm: an analysis put away as stopped never asks again, not even once its question waits.
    void seen() => (block.panels.value.singleWhere((row) => row.project == 'first') as NeedsYouAnalysis).onSeen();
    seen();
    await pumpEventQueue();
    expect(rows('first'), isEmpty, reason: 'put away while it asks for the same');
    expect(count(), before, reason: 'and counted no more');
    open.told('first', _analysis('a1', 'QUESTION', open: ['q1']));
    await pumpEventQueue();
    expect(rows('first'), hasLength(1), reason: 'it asks for something else');
    expect(count(), before + 1);
    seen();
    await pumpEventQueue();
    open.told('first', _analysis('a1', 'RUNNING'));
    await pumpEventQueue();
    open.told('first', _analysis('a1', 'QUESTION', open: ['q2'], answered: ['q1']));
    await pumpEventQueue();
    expect(rows('first'), hasLength(1), reason: 'the next question is another one');

    open.told('first', _analysis('a1', 'RUNNING'));
    await pumpEventQueue();
    expect(rows('first'), isEmpty, reason: 'settled, it asks no more');
    expect(count(), before);
  });

  Map<String, dynamic> asks(String standing) => {
    'runs': <Object>[],
    'needsYou': [
      {
        'analysis': {
          'analysis': 'a2',
          'stories': ['S9'],
          'standing': standing,
        },
        'since': '2026-12-20T10:00:00Z',
      },
    ],
  };

  BothBlocks shown(FakePlanningClient client, _Source source) {
    final host = FakeBlockHost();
    final block = BothBlocks(host, client: client);
    addTearDown(() async {
      block.dispose();
      host.dispose();
      client.dispose();
      await source.close();
    });
    return block;
  }

  // Harm: the card of a project not shown goes on saying that a question waits, though the analysis is ready.
  test('an analysis of a project not shown says what it asks for now, though the number stays the same', () async {
    final source = _Analyzing()..works['second'] = asks('STOPPED');
    PlanningProvider listed(String standing) => _listed(
      source,
      second: 1,
      analyses: [
        OpenAnalysis(analysis: 'a2', stories: const ['S9'], standing: standing, tasks: const []),
      ],
    );
    final client = FakePlanningClient([listed('STOPPED')]);
    final block = shown(client, source);
    await pumpEventQueue();
    String standing() => block.panels.value.whereType<NeedsYouAnalysis>().single.need.standing;
    expect(standing(), 'STOPPED');
    source.works['second'] = asks('READY');
    client.providers = [listed('READY')];
    await pumpEventQueue();
    expect(standing(), 'READY');
  });

  // Harm: a question asked after the person put the card away is never shown.
  test('Seen holds for the questions open at the press, and a later one shows the card again', () async {
    final source = _Analyzing()..works['second'] = asks('QUESTION');
    source.analyses.answers['a2'] = _analysis('a2', 'QUESTION', open: ['q1']);
    final block = shown(FakePlanningClient([_listed(source, second: 1)]), source);
    await pumpEventQueue();
    for (final (project, id) in const [('first', 'a1'), ('second', 'a2')]) {
      Iterable<NeedsYouAnalysis> rows() =>
          block.panels.value.whereType<NeedsYouAnalysis>().where((row) => row.project == project);
      Future<void> told({required List<String> open, List<String> answered = const []}) async {
        source.analyses.open.told(project, _analysis(id, 'QUESTION', open: open, answered: answered));
        await pumpEventQueue();
      }

      // The shown project's is told by an event; the other's stands in the work alone, so its questions are read.
      if (project == 'first') await told(open: ['q1']);
      rows().single.onSeen();
      await pumpEventQueue();
      expect(rows(), isEmpty, reason: '$project: put away');
      await told(open: ['q1', 'q2']);
      expect(rows(), hasLength(1), reason: '$project: another question came');
      rows().single.onSeen();
      await pumpEventQueue();
      await told(open: ['q2'], answered: ['q1']);
      expect(rows(), isEmpty, reason: '$project: what is still open was seen');
    }
    expect(source.analyses.read, ['a2'], reason: 'an analysis whose questions no event told is read once');
  });

  // Harm: a card is kept away though nobody knows which questions it stands for.
  test('an analysis whose questions cannot be read stays shown', () async {
    final source = _Analyzing()..works['second'] = asks('QUESTION');
    final block = shown(FakePlanningClient([_listed(source, second: 1)]), source);
    await pumpEventQueue();
    block.panels.value.whereType<NeedsYouAnalysis>().single.onSeen();
    await pumpEventQueue();
    expect(block.panels.value.whereType<NeedsYouAnalysis>(), hasLength(1));
  });

  // Harm: a further question on a machine not shown is known, and its card still does not come back.
  test('a further question on another machine shows the card there again', () async {
    final far = _Analyzing()..works['second'] = asks('QUESTION');
    far.analyses.answers['a2'] = _analysis('a2', 'QUESTION', open: ['q1']);
    final here = _Analyzing();
    final block = shown(FakePlanningClient([_listed(here, second: 0), _listed(far, second: 1, name: 'far')]), here);
    addTearDown(far.close);
    await pumpEventQueue();
    Iterable<NeedsYouAnalysis> rows() => block.panels.value.whereType<NeedsYouAnalysis>();
    rows().single.onSeen();
    await pumpEventQueue();
    expect(rows(), isEmpty);
    far.analyses.open.told('second', _analysis('a2', 'QUESTION', open: ['q1', 'q2']));
    await pumpEventQueue();
    expect(rows(), hasLength(1));
  });

  // Harm: after a restart each analysis the person put away asks again for good, since its mark was dropped before its
  // questions were read.
  test('a card put away stays so over a restart, once its questions are read', () async {
    final host = FakeBlockHost();
    addTearDown(host.dispose);
    Future<(_Analyzing, BothBlocks, FakePlanningClient)> window() async {
      final source = _Analyzing();
      // The list names the analysis of the shown project, and none of its questions.
      source.analyses.open.listed(
        rowsWith('first', [
          const OpenAnalysis(analysis: 'a1', stories: ['S1'], standing: 'QUESTION', tasks: []),
        ]),
        source.analyses.open.now,
      );
      final client = FakePlanningClient([_listed(source, second: 0)]);
      final block = BothBlocks(host, client: client);
      await pumpEventQueue();
      return (source, block, client);
    }

    Iterable<NeedsYouAnalysis> rows(BothBlocks block) => block.panels.value.whereType<NeedsYouAnalysis>();
    for (final round in ['put away', 'restarted']) {
      final (source, block, client) = await window();
      expect(rows(block), hasLength(1), reason: '$round: its questions are not known yet');
      source.analyses.open.told('first', _analysis('a1', 'QUESTION', open: ['q1']));
      await pumpEventQueue();
      if (round == 'put away') rows(block).single.onSeen();
      await pumpEventQueue();
      expect(rows(block), isEmpty, reason: round);
      block.dispose();
      client.dispose();
      await source.close();
    }
  });
}

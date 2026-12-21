import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart' show BlockRelease;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_draft.dart';
import 'package:porelo_planning/src/plans/plan_view.dart';
import 'package:porelo_planning/src/plans/plans_page.dart';
import 'package:porelo_planning/src/plans/plans_read.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';

final _now = DateTime(2030, 1, 15, 9, 7);
final _end = DateTime(2030, 1, 16, 18, 30);

/// The runs of three stories and of one issue of no story of [plan], each wanting two keys of the plan's one stock.
List<Map<String, dynamic>> _runs(String plan, {int count = 4}) => [
  for (var each = 1; each <= count; each++)
    {
      'story': each == 4 ? 'demo#$plan-alone' : 'demo#$plan-$each',
      'run': '$plan-r$each',
      'plan': plan,
      'since': '2030-01-15T08:00:00Z',
      'tasks': <Object>[],
      'keysWanted': 2,
    },
];

/// A project's work whose plans want and hold the keys [stocks] names, wanted before left.
Map<String, dynamic> _work(Map<String, (int, int)> stocks, {List<Map<String, dynamic>>? runs}) => {
  'runs': runs ?? [for (final plan in stocks.keys) ..._runs(plan)],
  'needsYou': <Object>[],
  'planStocks': [
    for (final MapEntry(key: plan, value: (wanted, left)) in stocks.entries)
      {'plan': plan, 'keysWanted': wanted, 'keysLeft': left},
  ],
};

/// A source whose releases and reads of the work can be held until the test answers them.
class _Source extends MockPlanningSource {
  Completer<void>? releaseHeld;
  bool readsHeld = false;
  final reads = <Completer<Map<String, dynamic>>>[];
  int worksRead = 0;

  @override
  Future<PlanReleased> releasePlan(String project, String plan, int seen) async {
    await releaseHeld?.future;
    return super.releasePlan(project, plan, seen);
  }

  @override
  Future<ProjectWorkRead> readProjectWork(String project) async {
    worksRead++;
    if (!readsHeld) return super.readProjectWork(project);
    final held = Completer<Map<String, dynamic>>();
    reads.add(held);
    return ProjectWorkRead.from(await held.future);
  }
}

/// A certifier whose calls end only once the test lets them.
class _Held extends FakeKeyCertifier {
  final gates = <Completer<void>>[];

  @override
  Future<KeysCertified> certify({
    required String machine,
    required String project,
    required String purpose,
    required int count,
    required DateTime until,
    BlockRelease? release,
    void Function(int done, int count)? progress,
  }) async {
    calls.add((machine: machine, project: project, purpose: purpose, count: count, until: until, release: release));
    final gate = Completer<void>();
    gates.add(gate);
    await gate.future;
    return KeysCertified(made: count, count: count, validBefore: until);
  }
}

PlanKeys _keys(KeyCertifier certifier) => PlanKeys(certifier, machineOf: (_, _) => 'laptop', now: () => _now);

Map<String, dynamic> _draft(String id) => {
  'id': id,
  'state': 'DRAFT',
  'project': 'demo',
  'revision': 3,
  'stories': [
    for (var each = 1; each <= 3; each++) {'story': 'demo#$each'},
    {'issue': 'demo#9'},
  ],
  'issues': 4,
  'built': 0,
  'bounds': {'end': _end.toUtc().toIso8601String(), 'tokens': 100},
  'needsYou': 0,
  'lanes': <Object>[],
  'checks': <Object>[],
};

Future<void> _page(WidgetTester tester, _Source source, PlanKeys? keys) async {
  tester.view
    ..physicalSize = const Size(900, 1200)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final plans = PlanningPlans(() => source, clock: () => _now);
  addTearDown(() async {
    plans.dispose();
    await tester.runAsync(source.end);
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlansPage(plans: plans, keys: keys, projects: const ['demo'], onOpen: (_) {}, now: () => _now),
      ),
    ),
  );
  await settle(tester);
}

Future<void> _tap(WidgetTester tester, String key) async {
  await tester.ensureVisible(find.byKey(Key(key)));
  await tester.pump();
  await tester.tap(find.byKey(Key(key)));
  await settle(tester);
}

Future<void> _turn() => Future<void>.delayed(Duration.zero);

Future<void> _released(PlanKeys keys, PlannerSource source, String plan, {int reserve = 0}) =>
    keys.planReleased(source: source, project: 'demo', plan: plan, until: _end, reserve: reserve);

void main() {
  group('the release on the Plans page', () {
    // Harm: each story of a released plan waits for a release of its own, as no key of the plan is made.
    testWidgets('certifies the keys of the whole plan once, in the plan\'s one stock', (tester) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')]
        ..projectWork['demo'] = _work({'p1': (8, 0)});
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      await _page(tester, source, keys);
      await _tap(tester, 'plans-release p1');
      expect(source.releases, isEmpty, reason: 'the person is asked before the planner');
      expect(
        tester.widget<TextFormField>(find.byKey(const Key('plan-release-until'))).initialValue,
        '2030-01-16 18:30',
        reason: 'the plan\'s end is proposed',
      );
      expect(
        tester.widget<TextFormField>(find.byKey(const Key('plan-release-reserve'))).initialValue,
        '20',
        reason: 'the readings and reworks of its four issues',
      );
      await tester.enterText(find.byKey(const Key('plan-release-reserve')), '2');
      await settle(tester);
      await _tap(tester, 'plan-release-sure');

      expect(source.releases, ['demo/p1@3']);
      expect(certifier.calls, hasLength(1), reason: 'three stories and an issue of no story take one certify');
      final call = certifier.calls.single;
      expect((call.purpose, call.count, call.until), ('planner/p1', 10, _end));
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: the window's page never learns where keys are certified, so it releases as if none were.
    testWidgets('asks for the keys on the page the window shows', (tester) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')]
        ..boards['demo'] = _waitingBoard();
      final client = FakePlanningClient([provider('local', source)]);
      final plans = MachinePlans(client, keys: _keys(FakeKeyCertifier()));
      final host = TestHost();
      addTearDown(() async {
        plans.dispose();
        client.dispose();
        host.dispose();
        await tester.runAsync(source.end);
      });
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: PlansPages(plans: plans, host: host, place: const PlansPlace(), placesOf: runPlaces),
          ),
        ),
      );
      await tester.runAsync(_turn);
      await settle(tester);
      await _tap(tester, 'plans-release p1');
      expect(find.byKey(const Key('plan-release-dialog')), findsOneWidget);
      expect(source.releases, isEmpty);
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: a release the person gave up runs the plan or makes keys.
    testWidgets('releases and certifies nothing once cancelled', (tester) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')]
        ..projectWork['demo'] = _work({'p1': (8, 0)});
      final certifier = FakeKeyCertifier();
      await _page(tester, source, _keys(certifier));
      await _tap(tester, 'plans-release p1');
      await _tap(tester, 'plan-release-cancel');
      expect(source.releases, isEmpty);
      expect(certifier.calls, isEmpty);
    });

    // Harm: keys are made for a plan the planner did not release.
    testWidgets('certifies nothing where the planner refused', (tester) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')]
        ..projectWork['demo'] = _work({'p1': (8, 0)});
      final certifier = FakeKeyCertifier();
      await _page(tester, source, _keys(certifier));
      // The draft moves on after the page read it, so the planner refuses the revision seen.
      source.machinePlans!.single['revision'] = 4;
      await _tap(tester, 'plans-release p1');
      await _tap(tester, 'plan-release-sure');
      expect(find.byKey(const Key('plans-said')), findsOneWidget, reason: 'the refusal is said');
      expect(source.releases, isEmpty);
      expect(certifier.calls, isEmpty);
    });

    testWidgets('asks nothing where the window certifies no keys', (tester) async {
      final source = _Source()..machinePlans = [_draft('p1')];
      await _page(tester, source, null);
      await _tap(tester, 'plans-release p1');
      expect(source.releases, ['demo/p1@3']);
    });

    // Harm: the person cannot see that the whole plan waits, or fills the stock of one story.
    testWidgets('the row of a running plan that waits fills the plan\'s stock by one press', (tester) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')..['state'] = 'RUNNING', _draft('p2')..['state'] = 'RUNNING']
        ..projectWork['demo'] = _work({'p1': (8, 3), 'p2': (8, 8)});
      for (final plan in source.machinePlans!) {
        plan.remove('checks');
      }
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      await _page(tester, source, keys);
      keys.workRead(source, 'demo', ProjectWorkRead.from(source.projectWork['demo']!), begun: nextWorkTurn());
      await settle(tester);
      expect(find.byKey(const Key('plan-keys-waiting')), findsOneWidget, reason: 'the plan that waits, and it alone');
      await _tap(tester, 'plan-keys-more');
      expect(
        tester.widget<TextField>(find.byKey(const Key('plan-keys-end'))).controller!.text,
        '2030-01-16 18:30',
        reason: 'no end is kept, so the plan\'s is proposed',
      );
      // The keys made stand in the stock from then on; nothing but the planner's next answer says so.
      source.projectWork['demo'] = _work({'p1': (8, 8), 'p2': (8, 8)});
      await _tap(tester, 'plan-keys-certify');
      expect(certifier.calls.map((call) => (call.purpose, call.count)), [('planner/p1', 8)]);
      expect(find.byKey(const Key('plan-keys-waiting')), findsNothing, reason: 'the plan waits no more');
      expect(find.byKey(const Key('plan-keys-more')), findsNothing, reason: 'and asks for no second press');
      await tester.pumpWidget(const SizedBox());
    });
  });

  // Harm: the other place that releases makes no keys, or makes them for a release given up.
  testWidgets('the draft\'s own view asks, then certifies the plan once and says it there', (tester) async {
    final source = _Source()..boards['demo'] = mockPlanningBoard();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(() async {
      board.dispose();
      await tester.runAsync(source.end);
    });
    await tester.runAsync(_turn);
    final draft = (await tester.runAsync(
      () => source.createDraft('demo', const [PlanDraftIssue(issue: 'B542', story: 'ST291')]), // not-a-citation
    ))!;
    source.projectWork['demo'] = _work({draft.id: (5, 0)});
    final certifier = FakeKeyCertifier();
    board.runs.keys = _keys(certifier);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanningPlanView(board: board, plan: draft.id, now: () => _now),
        ),
      ),
    );
    await settle(tester);
    await _tap(tester, 'plan-draft-release');
    await _tap(tester, 'plan-release-cancel');
    expect(source.releases, isEmpty);
    await _tap(tester, 'plan-draft-release');
    await tester.enterText(find.byKey(const Key('plan-release-until')), '2030-01-16 18:30');
    await settle(tester);
    await _tap(tester, 'plan-release-sure');
    expect(source.releases, hasLength(1));
    expect(certifier.calls.map((call) => (call.purpose, call.count, call.until)), [
      ('planner/${draft.id}', 10, _end),
    ], reason: 'five wanted and the reserve of its one issue');
    expect(find.byKey(const Key('plan-keys-certified')), findsNothing, reason: 'the line after it ended goes');
    await _tap(tester, 'plan-draft-show-plan');
    expect(find.byKey(const Key('plan-draft-view')), findsNothing);
    expect(find.byKey(const Key('plan-keys-waiting')), findsOneWidget, reason: 'the running plan says its keys too');
    await tester.pumpWidget(const SizedBox());
  });

  // Harm: a plan released with the proposal as it stands runs out of keys at its first reading.
  test('the reserve proposed holds the readings and reworks of each issue, within what one stock may hold', () {
    expect(
      [
        for (final issues in [2, 7, 200, 300]) planReserveProposed(issues),
      ],
      [10, 35, 1000, 1000],
    );
  });

  group('the stock of a released plan', () {
    late _Source source;
    late FakeKeyCertifier certifier;
    late PlanKeys keys;
    setUp(() {
      source = _Source()..readsHeld = true;
      certifier = FakeKeyCertifier();
      keys = _keys(certifier);
    });
    tearDown(() async {
      keys.dispose();
      await source.end();
    });

    // Harm: a read made while the planner still orders the stories names too few keys, so later stories wait.
    test('is not counted by a read that began before the release answered', () async {
      final early = nextWorkTurn();
      unawaited(_released(keys, source, 'p1', reserve: 1));
      await _turn();
      expect(source.reads, hasLength(1), reason: 'a read is asked for');
      keys.workRead(source, 'demo', ProjectWorkRead.from(_work({'p1': (2, 0)})), begun: early);
      await _turn();
      expect(certifier.calls, isEmpty, reason: 'the early read names too few');
      source.readsHeld = false;
      source.projectWork['demo'] = _work({'p1': (8, 9)});
      source.reads.single.complete(_work({'p1': (8, 0)}));
      await _turn();
      await _turn();
      expect(certifier.calls.map((call) => call.count), [9]);
    });

    // Harm: the read asked for fails, and the released plan never gets a key.
    test('is certified by a later read where the one asked for failed, and then by none', () async {
      unawaited(_released(keys, source, 'p1'));
      await _turn();
      source.reads.single.completeError(const PlanningRefusal('BoardLoading', {}, 'The board is read.'));
      await _turn();
      expect(certifier.calls, isEmpty);
      source.readsHeld = false;
      for (final wanted in [8, 12]) {
        keys.workRead(source, 'demo', ProjectWorkRead.from(_work({'p1': (wanted, 0)})), begun: nextWorkTurn());
        await _turn();
      }
      expect(certifier.calls.map((call) => call.count), [8], reason: 'a raised number certifies nothing');
    });

    // Harm: keys of one plan are counted or kept for another, so one is short and the other never uses them.
    test('is apart from another plan\'s, each with its own count and end', () async {
      source
        ..readsHeld = false
        ..projectWork['demo'] = _work({'p1': (8, 0), 'p2': (3, 0)});
      final other = _end.add(const Duration(hours: 2));
      await Future.wait([
        _released(keys, source, 'p1', reserve: 1),
        keys.planReleased(source: source, project: 'demo', plan: 'p2', until: other, reserve: 2),
      ]);
      await _turn();
      expect(
        {for (final call in certifier.calls) (call.purpose, call.count, call.until)},
        {('planner/p1', 9, _end), ('planner/p2', 5, other)},
      );
      expect(certifier.calls, hasLength(2));
    });

    // Harm: the window refuses a stock above its limit, so a large plan gets no key at all.
    test('is certified to no more than one stock may hold', () async {
      source
        ..readsHeld = false
        ..projectWork['demo'] = _work({'p1': (12, 0)});
      await _released(keys, source, 'p1', reserve: 1000);
      await _turn();
      expect(certifier.calls.map((call) => call.count), [1000]);
    });

    // Harm: two certifies of one stock ask the person twice.
    test('is certified by one call at a time, the release after the press that is out', () async {
      final held = _Held();
      final keys = _keys(held);
      source
        ..readsHeld = false
        ..projectWork['demo'] = _work({'p1': (2, 0)});
      keys.workRead(source, 'demo', ProjectWorkRead.from(_work({'p1': (2, 0)})), begun: nextWorkTurn());
      unawaited(keys.certifyMore(source: source, project: 'demo', run: 'p1', until: _end));
      source.projectWork['demo'] = _work({'p1': (8, 0)});
      unawaited(_released(keys, source, 'p1'));
      await _turn();
      expect(held.calls.map((call) => call.count), [2], reason: 'one is out');
      held.gates.first.complete();
      await _turn();
      expect(held.calls.map((call) => call.count), [2, 8]);
      held.gates.last.complete();
      await _turn();
      expect(held.calls, hasLength(2));
      keys.dispose();
    });
  });

  // Harm: a press on a story of a plan fills a stock no task draws from, so the plan waits on.
  for (final (plan, purpose, count) in [('p1', 'planner/p1', 8), (null, 'planner/r2', 3)]) {
    testWidgets('Certify more on a Needs you row fills $purpose for a run of plan $plan', (tester) async {
      final source = _Source()
        ..machinePlans = [(_draft('p1')..['state'] = 'RUNNING')..remove('checks')]
        ..boards['demo'] = _waitingBoard();
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      await tester.runAsync(_turn);
      addTearDown(() async {
        board.dispose();
        await tester.runAsync(source.end);
      });
      final certifier = FakeKeyCertifier();
      final keys = board.runs.keys = _keys(certifier);
      source.projectWork['demo'] = {
        ..._work(
          {?plan: (8, 0)},
          runs: [
            {
              'story': 'ST1',
              'run': 'r2',
              'plan': ?plan,
              'since': '2030-01-15T08:00:00Z',
              'tasks': <Object>[],
              'keysWanted': 3,
              if (plan == null) 'keysLeft': 0,
              if (plan == null)
                'releaseRepositories': [
                  {'repository': 'repo', 'wanted': 3, 'left': 0},
                ],
              if (plan == null) 'wholeProject': false,
            },
          ],
        ),
      };
      keys.workRead(source, 'demo', ProjectWorkRead.from(source.projectWork['demo']!), begun: nextWorkTurn());
      final row = board.runs.storyAttention(board.stories.single).firstWhere((row) => row.issue != null);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(
              child: Column(
                children: [
                  PlanKeysNotice(board: board, run: 'r2', story: board.stories.single),
                  StoryWorkAttentionView(row: row, resolved: false, machine: 'local'),
                ],
              ),
            ),
          ),
        ),
      );
      expect(
        find.byKey(const Key('plan-keys-waiting')),
        plan == null ? findsOneWidget : findsNothing,
        reason: 'the keys of a plan are said for the plan alone',
      );
      // The row's own button; the run's page shows the same release beside it.
      await tester.ensureVisible(find.byKey(const Key('plan-certify-more')).last);
      await tester.pump();
      await tester.tap(find.byKey(const Key('plan-certify-more')).last);
      await settle(tester);
      expect(
        tester.widget<TextField>(find.byKey(const Key('plan-keys-end'))).controller!.text,
        plan == null ? '2030-01-15 09:45' : '2030-01-16 18:30',
      );
      await _tap(tester, 'plan-keys-certify');
      expect(certifier.calls.map((call) => (call.purpose, call.count)), [(purpose, count)]);
      await tester.pumpWidget(const SizedBox());
    });
  }
}

/// A board of one story whose issue found no certified key left for its run r2.
Map<String, dynamic> _waitingBoard() => {
  'states': [
    {'name': 'Implementing', 'kind': 'WORKING'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Implementing'],
    },
  ],
  'work': <dynamic>[],
  'faults': <dynamic>[],
  'stories': [
    {
      'id': 'ST1',
      'title': 'A story',
      'state': 'Implementing',
      'priority': 'High',
      'link': 'https://example.org/stories/ST1',
      'issues': [
        {
          'id': 'AA1',
          'repository': 'repo',
          'title': 'Issue AA1',
          'state': 'Implementing',
          'size': 'S',
          'blockedBy': <String>[],
          'parent': null,
          'link': 'https://example.org/issues/AA1',
          'worker': 'AGENT',
          'atWork': false,
          'needsYou': false,
          'readingStopped': false,
          'findings': <Map<String, dynamic>>[],
          'minutesLeft': 30,
        },
      ],
      'work': {
        'run': 'r2',
        'atWork': false,
        'tasks': <Map<String, dynamic>>[],
        'issues': [
          {
            'issue': 'AA1',
            'rounds': 0,
            'roundsMost': 2,
            'atWork': false,
            'needsYou': true,
            'readingStopped': false,
            'findings': <Map<String, dynamic>>[],
            'reason': 'NO_CERTIFIED_KEY',
          },
        ],
      },
    },
  ],
  'revision': 'r1',
  'repositories': ['repo'],
};

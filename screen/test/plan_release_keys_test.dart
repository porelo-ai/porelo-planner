import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDraft, PlanDraftIssue, PlanReleased, ProjectWorkReply;
import 'package:porelo_block/porelo_block.dart' show BlockRelease;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_view.dart';
import 'package:porelo_planning/src/plans/plans_page.dart';
import 'package:porelo_planning/src/plans/plans_read.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';
import 'support/whole_work.dart';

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
Map<String, dynamic> _work(Map<String, (int, int)> stocks, {List<Map<String, dynamic>>? runs}) => wholeProjectWork({
  'runs': runs ?? [for (final plan in stocks.keys) ..._runs(plan)],
  'needsYou': <Object>[],
  'planStocks': [
    for (final MapEntry(key: plan, value: (wanted, left)) in stocks.entries)
      {'plan': plan, 'keysWanted': wanted, 'keysLeft': left},
  ],
});

/// A source whose releases and reads of the work can be held until the test answers them.
class _Source extends MockPlanningSource {
  _Source() {
    now = () => _now;
  }

  Completer<void>? releaseHeld;
  Completer<void>? draftHeld;
  int draftsRead = 0;

  @override
  Future<PlanDraft> readDraft(String project, String plan) async {
    draftsRead++;
    await draftHeld?.future;
    return super.readDraft(project, plan);
  }

  bool readsHeld = false;
  final reads = <Completer<Map<String, dynamic>>>[];
  int worksRead = 0;

  @override
  Future<PlanReleased> releasePlan(
    String project,
    String plan,
    int seen, {
    required DateTime end,
    required int tokens,
    required bool deputy,
  }) async {
    await releaseHeld?.future;
    return super.releasePlan(project, plan, seen, end: end, tokens: tokens, deputy: deputy);
  }

  @override
  Future<ProjectWorkReply> readProjectWork(String project) async {
    worksRead++;
    if (!readsHeld) return super.readProjectWork(project);
    final held = Completer<Map<String, dynamic>>();
    reads.add(held);
    return ProjectWorkReply.fromJson(await held.future);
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
    required BlockRelease release,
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

/// Keeps the draft [id] in [source] as the planner keeps it, over the mock board, so the release reads it: two issues
/// of one story of the mock board in porelo, and [more] beside them.
void _kept(_Source source, String id, {List<Map<String, String>> more = const []}) {
  source.boards['demo'] ??= mockPlanningBoard();
  source.drafts['demo/$id'] = {
    'id': id,
    'revision': 3,
    'issues': [
      {'issue': 'B542', 'story': 'ST291'}, // not-a-citation
      {'issue': 'B543', 'story': 'ST291'}, // not-a-citation
      ...more,
    ],
  };
}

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

/// The release of plan [plan] of [tasks] tasks until [_end], as its sentence names it.
PlanRelease _release(int tasks, {DateTime? until}) => PlanRelease(
  work: 'plan “Round 13”',
  repositories: const ['porelo'],
  wholeProject: false,
  tasks: tasks,
  until: until ?? _end,
  tokens: 600000000,
);

Future<void> _released(PlanKeys keys, PlannerSource source, String plan, {int tasks = 8, DateTime? until}) =>
    keys.planReleased(
      source: source,
      project: 'demo',
      plan: plan,
      release: _release(tasks, until: until),
    );

/// Opens the release of p1 on the page and types the end, which the keys' clock judges.
Future<void> _ask(WidgetTester tester) async {
  await _tap(tester, 'plans-release p1');
  await enterEnd(tester, 'plan-release-until', '2030-01-16 18:30');
  await settle(tester);
}

/// Expects [actual] to hold every value of [expected].
void _same(BlockRelease? actual, BlockRelease expected) {
  expect(
    (actual?.work, actual?.purpose, actual?.wholeProject, actual?.tasks, actual?.until),
    (expected.work, expected.purpose, expected.wholeProject, expected.tasks, expected.until),
  );
  expect(actual?.repositories, expected.repositories);
}

/// Shows what a running plan until [_end] asks, whose stock holds [left] of the [wanted] keys and whose repositories
/// want and hold the keys [repositories] names, wanted before left.
Future<void> _waits(
  WidgetTester tester,
  FakeKeyCertifier certifier,
  Map<String, (int, int)> repositories, {
  required int wanted,
  required int left,
}) async {
  final source = _Source();
  addTearDown(() => tester.runAsync(source.end));
  final keys = _keys(certifier);
  addTearDown(keys.dispose);
  final work = {
    ..._work({'p1': (wanted, left)}),
    'planStocks': [
      {
        'plan': 'p1',
        'keysWanted': wanted,
        'keysLeft': left,
        'needsYou': true,
        'releaseRepositories': [
          for (final MapEntry(key: name, value: (wanted, left)) in repositories.entries)
            {'repository': name, 'wanted': wanted, 'left': left},
        ],
        'wholeProject': false,
      },
    ],
  };
  keys.workRead(source, 'demo', ProjectWorkReply.fromJson(work), begun: nextWorkTurn());
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanStockNotice(keys: keys, source: source, project: 'demo', plan: 'p1', name: 'Round 13', end: _end),
      ),
    ),
  );
}

String _field(WidgetTester tester, String key) => tester.widget<TextField>(find.byKey(Key(key))).controller!.text;

void main() {
  group('the release on the Plans page', () {
    // Harm: the person reads one release and the window signs another, larger or for more repositories.
    testWidgets('releases the whole plan by one sentence and hands the window exactly that sentence', (tester) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')]
        // The planner wants far more than the sentence names, and a repository it does not name.
        ..projectWork['demo'] = _work({'p1': (50, 0)});
      _kept(source, 'p1');
      source.drafts['demo/p1']!['name'] = 'Round 13';
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      await _page(tester, source, keys);
      await _ask(tester);
      expect(source.releases, isEmpty, reason: 'the person is asked before the planner');
      expect(find.text('Until when may it start tasks?'), findsOneWidget);
      expect(find.text('How many tasks at most?'), findsOneWidget);
      expect(find.text('How many tokens at most?'), findsOneWidget);
      expect(
        _field(tester, 'plan-release-tasks'),
        '14',
        reason: 'a first task, two readings and reworks each, and the standing tasks',
      );
      expect(
        find.text('Proposed: 1 first task + 10 for readings and rework + 3 for the deputy and the assistant'),
        findsOneWidget,
      );
      expect(_field(tester, 'plan-release-tokens'), '600,000,000');
      final sentence =
          'Work on plan “Round 13” may start at most 14 tasks until 2030-01-16 18:30 or until it has used 600 million '
          'tokens, in porelo.';
      expect(find.text(sentence, findRichText: true), findsOneWidget);
      await _tap(tester, 'plan-release-sure');

      expect(source.releases, ['demo/p1@3']);
      expect(source.releasedWith, [(_end, 600000000)]);
      expect(certifier.calls, hasLength(1), reason: 'the whole plan takes one release');
      final call = certifier.calls.single;
      expect((call.purpose, call.count, call.until), ('planner/p1', 14, _end));
      _same(call.release, _release(14).toBlock('planner/p1'));
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: a deputy answers for a person who never asked for one, or the one asked for never starts.
    testWidgets('the deputy is off at each opening and goes with the release as it is set', (tester) async {
      final source = _Source()..machinePlans = [_draft('p1')];
      _kept(source, 'p1');
      await _page(tester, source, _keys(FakeKeyCertifier()));
      final deputy = find.byKey(const Key('plan-deputy-switch'));
      bool on() => tester.widget<Switch>(deputy).value;
      await _ask(tester);
      expect(on(), isFalse);
      await _tap(tester, 'plan-deputy-switch');
      expect(on(), isTrue);
      await _tap(tester, 'plan-release-cancel');
      await _ask(tester);
      expect(on(), isFalse, reason: 'what was set before the cancel is not kept');
      await _tap(tester, 'plan-deputy-switch');
      await _tap(tester, 'plan-release-sure');
      expect(source.releasedDeputies, [true]);
    });

    // Harm: the person switches on a deputy the project does not have, and the release is refused for it.
    testWidgets('a project without a deputy is released without being asked about one', (tester) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')]
        ..deputyNamed = false;
      _kept(source, 'p1');
      await _page(tester, source, _keys(FakeKeyCertifier()));
      await _ask(tester);
      expect(find.byKey(const Key('plan-deputy-switch')), findsNothing);
      await _tap(tester, 'plan-release-sure');
      expect(source.releasedDeputies, [false]);
    });

    // Harm: `600` typed for 600 million stops the plan at its first task, and a release past the window's limit is
    // refused whole.
    testWidgets('takes tokens from 1,000,000 to 100,000,000,000 and tasks from 1 to 1000', (tester) async {
      final source = _Source()..machinePlans = [_draft('p1')];
      _kept(source, 'p1');
      await _page(tester, source, _keys(FakeKeyCertifier()));
      await _ask(tester);
      bool open() => tester.widget<FilledButton>(find.byKey(const Key('plan-release-sure'))).onPressed != null;
      for (final (tokens, taken) in [
        ('600', false),
        ('999_999', false),
        ('1_000_000', true),
        ('100 000 000 000', true),
        ('100,000,000,001', false),
      ]) {
        await tester.enterText(find.byKey(const Key('plan-release-tokens')), tokens);
        await settle(tester);
        expect(open(), taken, reason: tokens);
      }
      await tester.enterText(find.byKey(const Key('plan-release-tokens')), '600,000,000');
      for (final (tasks, taken) in [('0', false), ('1000', true), ('1001', false)]) {
        await tester.enterText(find.byKey(const Key('plan-release-tasks')), tasks);
        await settle(tester);
        expect(open(), taken, reason: tasks);
      }
      await tester.enterText(find.byKey(const Key('plan-release-tasks')), '11');
      await tester.enterText(find.byKey(const Key('plan-release-tokens')), '1,500,000');
      await settle(tester);
      expect(find.textContaining('or until it has used 1.5 million tokens', findRichText: true), findsOneWidget);
      await tester.enterText(find.byKey(const Key('plan-release-tokens')), '1,234,567');
      await settle(tester);
      expect(find.textContaining('or until it has used 1,234,567 tokens', findRichText: true), findsOneWidget);
      await _tap(tester, 'plan-release-sure');
      expect(source.releasedWith, [(_end, 1234567)]);
    });

    // Harm: the person releases the plan believing every issue starts, while one a person works never does.
    testWidgets('names under the sentence the issue a person works, which is not started', (tester) async {
      final source = _Source()..machinePlans = [_draft('p1')];
      _kept(
        source,
        'p1',
        more: [
          {'issue': 'HO07', 'story': 'ST23'}, // not-a-citation
        ],
      );
      await _page(tester, source, _keys(FakeKeyCertifier()));
      await _ask(tester);
      expect(find.byKey(const Key('plan-release-by-person')), findsOneWidget);
      expect(
        tester.widget<Text>(find.byKey(const Key('plan-release-by-person'))).data,
        'Not started, as a person works it: HO07 “Planning work”.', // not-a-citation
      );
    });

    // Harm: the dialog opens with an end the planner refuses, and the person has to work out one it takes.
    testWidgets('proposes no end past 168 hours from now', (tester) async {
      final source = _Source()
        ..machinePlans = [
          _draft('p1')..['bounds'] = {'end': DateTime(2030, 1, 30).toUtc().toIso8601String(), 'tokens': 600000000},
        ];
      await _page(tester, source, _keys(FakeKeyCertifier()));
      await _tap(tester, 'plans-release p1');
      expect(_field(tester, 'plan-release-until-date'), '2030-01-22');
      expect(_field(tester, 'plan-release-until-time'), '09:06');
    });

    // Harm: the person cannot tell which project's plan the dialog releases, nor that it starts running.
    testWidgets('names under its title the project and the step from draft to running', (tester) async {
      final source = _Source()..machinePlans = [_draft('p1')];
      _kept(source, 'p1');
      await _page(tester, source, _keys(FakeKeyCertifier()));
      await _ask(tester);
      expect(
        find.descendant(
          of: find.byKey(const Key('plan-release-dialog')),
          matching: find.text('demo · Draft to Running'),
        ),
        findsOneWidget,
      );
    });

    // Harm: a second press while the draft is read opens a second dialog over the first, and two releases are asked.
    testWidgets('a second press while the draft is read opens no second dialog', (tester) async {
      final source = _Source()..machinePlans = [_draft('p1')];
      _kept(source, 'p1');
      await _page(tester, source, _keys(FakeKeyCertifier()));
      source.draftHeld = Completer<void>();
      await tester.tap(find.byKey(const Key('plans-release p1')));
      await tester.pump();
      await tester.tap(find.byKey(const Key('plans-release p1')), warnIfMissed: false);
      await tester.pump();
      source.draftHeld!.complete();
      await settle(tester);
      expect(source.draftsRead, 1, reason: 'the draft is read once');
      expect(find.byKey(const Key('plan-release-dialog')), findsOneWidget);
    });

    // Harm: a dialog opens over a draft the planner will refuse, and the person reads its checks nowhere.
    testWidgets('opens no dialog for a draft with an open check, whose checks stand instead', (tester) async {
      final source = _Source()..machinePlans = [_draft('p1')];
      _kept(
        source,
        'p1',
        more: [
          {'issue': 'ZZ9'},
        ],
      );
      await _page(tester, source, _keys(FakeKeyCertifier()));
      await _tap(tester, 'plans-release p1');
      expect(find.byKey(const Key('plan-release-dialog')), findsNothing);
      expect(find.textContaining('ZZ9'), findsWidgets, reason: 'the check that waits is named');
      expect(source.releases, isEmpty);
    });

    // Harm: the window's page never learns where keys are certified, so it releases as if none were.
    testWidgets('asks on the page the window shows', (tester) async {
      final source = _Source()..machinePlans = [_draft('p1')];
      _kept(source, 'p1');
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
    testWidgets('releases and signs nothing once cancelled', (tester) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')]
        ..projectWork['demo'] = _work({'p1': (8, 0)});
      _kept(source, 'p1');
      final certifier = FakeKeyCertifier();
      await _page(tester, source, _keys(certifier));
      await _ask(tester);
      await _tap(tester, 'plan-release-cancel');
      expect(source.releases, isEmpty);
      expect(certifier.calls, isEmpty);
    });

    // Harm: keys are made for a plan the planner did not release.
    testWidgets('signs nothing where the planner refused', (tester) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')]
        ..projectWork['demo'] = _work({'p1': (8, 0)});
      _kept(source, 'p1');
      final certifier = FakeKeyCertifier();
      await _page(tester, source, _keys(certifier));
      await _ask(tester);
      // The draft moves on while the dialog is open, so the planner refuses the revision read.
      source.drafts['demo/p1']!['revision'] = 4;
      await _tap(tester, 'plan-release-sure');
      expect(find.byKey(const Key('plans-said')), findsOneWidget, reason: 'the refusal is said');
      expect(source.releases, isEmpty);
      expect(certifier.calls, isEmpty);
    });

    // Harm: where the window signs nothing, a plan is released with no end and no bound on its tokens.
    testWidgets('asks the same where the window signs nothing', (tester) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')]
        // Without keys the dialog judges the end by the machine's clock.
        ..now = DateTime.now;
      _kept(source, 'p1');
      await _page(tester, source, null);
      await _tap(tester, 'plans-release p1');
      expect(find.byKey(const Key('plan-release-dialog')), findsOneWidget);
      final end = DateTime.now().add(const Duration(days: 2));
      await enterEnd(tester, 'plan-release-until', planEndWords(end));
      await settle(tester);
      await _tap(tester, 'plan-release-sure');
      expect(source.releases, ['demo/p1@3']);
      expect(source.releasedWith.single.$2, 600000000);
    });

    // Harm: the person cannot see that the whole plan waits, or is asked again for what it holds already.
    testWidgets('the row of a running plan whose tasks are used up tops its stock up by one press', (tester) async {
      final source = _Source()
        ..machinePlans = [
          _draft('p1')
            ..['state'] = 'RUNNING'
            ..['bounds'] = {'end': _end.toUtc().toIso8601String(), 'tokens': 600000000},
          _draft('p2')..['state'] = 'RUNNING',
        ]
        ..projectWork['demo'] = {
          ..._work({'p1': (8, 5), 'p2': (8, 8)}),
          'planStocks': [
            {
              'plan': 'p1',
              'keysWanted': 8,
              'keysLeft': 5,
              'needsYou': true,
              'releaseRepositories': [
                {'repository': 'porelo', 'wanted': 8, 'left': 5},
              ],
              'wholeProject': false,
            },
            {'plan': 'p2', 'keysWanted': 8, 'keysLeft': 8, 'needsYou': false},
          ],
        };
      for (final plan in source.machinePlans!) {
        plan.remove('checks');
      }
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      await _page(tester, source, keys);
      keys.workRead(source, 'demo', ProjectWorkReply.fromJson(source.projectWork['demo']!), begun: nextWorkTurn());
      await settle(tester);
      expect(find.byKey(const Key('plan-keys-waiting')), findsOneWidget, reason: 'the plan that waits, and it alone');
      expect(find.text('porelo has started all its released tasks'), findsOneWidget);
      expect(
        tester.widget<Text>(find.byKey(const Key('plan-release-sentence'))).data,
        'Agents may start 3 more tasks, 8 in all, until ${planEndWords(_end)} or until the plan has used 600 million '
        'tokens, in porelo.',
      );
      // The keys made stand in the stock from then on; nothing but the planner's next answer says so.
      source.projectWork['demo'] = _work({'p1': (8, 8), 'p2': (8, 8)});
      await _tap(tester, 'plan-keys-more');
      final call = certifier.calls.single;
      expect((call.purpose, call.until), ('planner/p1', _end));
      expect(call.count, 8, reason: 'the stock is topped up to the eight unused keys the plan wants');
      expect(call.release.tasks, call.count, reason: 'the release names the count the window tops the stock up to');
      expect(find.byKey(const Key('plan-keys-waiting')), findsNothing, reason: 'the plan waits no more');
      expect(find.byKey(const Key('plan-keys-more')), findsNothing, reason: 'and asks for no second press');
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: a plan whose story reaches a repository not released waits, and the person is asked for the whole plan.
    testWidgets('the row of a running plan that needs a repository more releases that repository alone', (
      tester,
    ) async {
      final source = _Source()
        ..machinePlans = [_draft('p1')..['state'] = 'RUNNING']
        ..projectWork['demo'] = {
          ..._work({'p1': (2, 2)}),
          'planStocks': [
            {
              'plan': 'p1',
              'keysWanted': 4,
              'keysLeft': 4,
              'needsYou': true,
              'releaseRepositories': [
                {'repository': 'porelo', 'wanted': 2, 'left': 4},
                {'repository': 'porelo-frontend', 'wanted': 2, 'left': 0},
              ],
              'wholeProject': false,
            },
          ],
        };
      source.machinePlans!.single.remove('checks');
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      await _page(tester, source, keys);
      keys.workRead(source, 'demo', ProjectWorkReply.fromJson(source.projectWork['demo']!), begun: nextWorkTurn());
      await settle(tester);
      // The name is drawn so that it never breaks at its hyphen; the window gets it as it is.
      expect(find.text('porelo\u2011frontend is not released for this plan'), findsOneWidget);
      expect(find.text('Work on plan “Plan p1” now also needs porelo\u2011frontend.'), findsOneWidget);
      expect(find.text('It may start at most 2 tasks there until ${planEndWords(_end)}.'), findsOneWidget);
      expect(find.text('Release porelo\u2011frontend'), findsOneWidget);
      await _tap(tester, 'plan-keys-more');
      final call = certifier.calls.single;
      expect((call.purpose, call.count), ('planner/p1', 2), reason: 'the two it wants there, none left there');
      expect(call.release.tasks, call.count, reason: 'the release names the count the window tops the stock up to');
      expect(call.release.repositories, ['porelo-frontend'], reason: 'for porelo-frontend alone');
      await tester.pumpWidget(const SizedBox());
    });
  });

  group('the row of a running plan that waits', () {
    // Harm: the person releases eight more tasks by the words and the press makes three.
    testWidgets('says how many tasks the press adds and how many the plan then has', (tester) async {
      await _waits(tester, FakeKeyCertifier(), {'porelo': (5, 5), 'porelo-planner': (3, 0)}, wanted: 8, left: 5);
      expect(
        tester.widget<Text>(find.byKey(const Key('plan-release-sentence'))).data,
        'Agents may start 3 more tasks, 8 in all, until ${planEndWords(_end)}, in porelo and porelo\u2011planner.',
      );
    });

    // Harm: a press that adds a single task reads as if it added several.
    testWidgets('says one more task where the press adds one', (tester) async {
      await _waits(tester, FakeKeyCertifier(), {'porelo': (6, 5)}, wanted: 6, left: 5);
      expect(
        tester.widget<Text>(find.byKey(const Key('plan-release-sentence'))).data,
        'Agents may start 1 more task, 6 in all, until ${planEndWords(_end)}, in porelo.',
      );
    });

    // Harm: the person cannot tell which of the plan's repositories stand still.
    testWidgets('names each repository that is short, and no other', (tester) async {
      await _waits(
        tester,
        FakeKeyCertifier(),
        {'porelo': (2, 0), 'porelo-frontend': (3, 1), 'porelo-mcp': (1, 1), 'porelo-planner': (1, 0)},
        wanted: 7,
        left: 2,
      );
      expect(tester.widget<Text>(find.byKey(const Key('plan-keys-waiting'))).data?.split('\n'), [
        for (final name in ['porelo', 'porelo\u2011frontend', 'porelo\u2011planner'])
          '$name has started all its released tasks',
      ]);
    });

    // Harm: the person presses a dead button and learns nowhere that the plan's end is what holds it.
    testWidgets('says under the disabled button that its end is too late', (tester) async {
      final certifier = FakeKeyCertifier()..latestEnd = DateTime(2030, 1, 16, 12);
      await _waits(tester, certifier, {'porelo': (8, 5)}, wanted: 8, left: 5);
      expect(tester.widget<TextButton>(find.byKey(const Key('plan-keys-more'))).onPressed, isNull);
      expect(find.text('The latest end can be 2030-01-16 12:00 at most.'), findsOneWidget);
    });
  });

  // Harm: the other place that releases makes no keys, or makes them for a release given up.
  testWidgets('the draft\'s own view asks, then releases the plan by its sentence and says it there', (tester) async {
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
    await enterEnd(tester, 'plan-release-until', '2030-01-16 18:30');
    await settle(tester);
    await _tap(tester, 'plan-release-sure');
    expect(source.releases, hasLength(1));
    expect(certifier.calls.map((call) => (call.purpose, call.count, call.until)), [
      ('planner/${draft.id}', 9, _end),
    ], reason: 'a first task, a reading, two rounds of a rework and a reading, and the three standing tasks');
    expect(find.byKey(const Key('plan-keys-certified')), findsNothing, reason: 'the line after it ended goes');
    await tester.pumpWidget(const SizedBox());
  });

  // Harm: a second press while the draft is read opens a second dialog over the first, and two releases are asked.
  testWidgets('a second press in the draft\'s own view while the draft is read opens no second dialog', (tester) async {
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
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanningPlanView(board: board, plan: draft.id, now: () => _now),
        ),
      ),
    );
    await settle(tester);
    final read = source.draftsRead;
    source.draftHeld = Completer<void>();
    await tester.tap(find.byKey(const Key('plan-draft-release')));
    await tester.pump();
    await tester.tap(find.byKey(const Key('plan-draft-release')), warnIfMissed: false);
    await tester.pump();
    source.draftHeld!.complete();
    await settle(tester);
    expect(source.draftsRead - read, 1, reason: 'the draft is read once for the release');
    expect(find.byKey(const Key('plan-release-dialog')), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  group('the release of a running plan', () {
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

    // Harm: the window signs before the plan runs, so a release the planner did not take holds.
    test('is signed by the first read that began after the release answered', () async {
      final early = nextWorkTurn();
      unawaited(_released(keys, source, 'p1', tasks: 9));
      await _turn();
      expect(source.reads, hasLength(1), reason: 'a read is asked for');
      keys.workRead(source, 'demo', ProjectWorkReply.fromJson(_work({'p1': (2, 0)})), begun: early);
      await _turn();
      expect(certifier.calls, isEmpty, reason: 'the early read is from before the plan ran');
      source.readsHeld = false;
      source.projectWork['demo'] = _work({'p1': (8, 9)});
      source.reads.single.complete(_work({'p1': (8, 0)}));
      await _turn();
      await _turn();
      expect(certifier.calls.map((call) => call.count), [9]);
    });

    // Harm: the read asked for fails, and the released plan never gets a key.
    test('is signed by a later read where the one asked for failed, and then by none', () async {
      unawaited(_released(keys, source, 'p1', tasks: 7));
      await _turn();
      source.reads.single.completeError(const PlanningRefusal('BoardLoading', {}, 'The board is read.'));
      await _turn();
      expect(certifier.calls, isEmpty);
      source.readsHeld = false;
      for (final wanted in [8, 12]) {
        keys.workRead(source, 'demo', ProjectWorkReply.fromJson(_work({'p1': (wanted, 0)})), begun: nextWorkTurn());
        await _turn();
      }
      expect(certifier.calls.map((call) => call.count), [7], reason: 'a raised number signs nothing');
    });

    // Harm: one plan's release is counted or kept for another.
    test('is apart from another plan\'s, each with its own count and end', () async {
      source
        ..readsHeld = false
        ..projectWork['demo'] = _work({'p1': (8, 0), 'p2': (3, 0)});
      final other = _end.add(const Duration(hours: 2));
      await Future.wait([
        _released(keys, source, 'p1', tasks: 9),
        _released(keys, source, 'p2', tasks: 5, until: other),
      ]);
      await _turn();
      expect(
        {for (final call in certifier.calls) (call.purpose, call.count, call.until)},
        {('planner/p1', 9, _end), ('planner/p2', 5, other)},
      );
      expect(certifier.calls, hasLength(2));
    });

    // Harm: the window signs what the planner wants, more than the person read in the sentence.
    test('hands the window the sentence the person read, whatever the planner wants', () async {
      source
        ..readsHeld = false
        ..projectWork['demo'] = _work({'p1': (1200, 0)});
      await _released(keys, source, 'p1', tasks: 42);
      await _turn();
      expect(certifier.calls.map((call) => call.count), [42]);
      _same(certifier.calls.single.release, _release(42).toBlock('planner/p1'));
    });

    // Harm: two signings of one plan ask the person twice.
    test('is signed by one call at a time, the release after the press that is out', () async {
      final held = _Held();
      final keys = _keys(held);
      source
        ..readsHeld = false
        ..projectWork['demo'] = _work({'p1': (2, 0)});
      keys.workRead(source, 'demo', ProjectWorkReply.fromJson(_work({'p1': (2, 0)})), begun: nextWorkTurn());
      unawaited(keys.certifyMore(source: source, project: 'demo', run: 'p1', release: _release(2)));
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

  // Harm: the issues of a plan that wait each ask the person, so one press of the plan reads as eight.
  test('an issue of a running plan that waits is no row of its own on its board', () async {
    final source = _Source()
      ..machinePlans = [(_draft('p1')..['state'] = 'RUNNING')..remove('checks')]
      ..boards['demo'] = _waitingBoard();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    await _turn();
    addTearDown(() async {
      board.dispose();
      await source.end();
    });
    final keys = board.runs.keys = _keys(FakeKeyCertifier());
    expect(board.runs.storyAttention(board.stories.single).where((row) => row.issue != null), hasLength(1));
    keys.workRead(
      source,
      'demo',
      ProjectWorkReply.fromJson(
        _work(
          {'p1': (8, 0)},
          runs: [
            {'story': 'ST1', 'run': 'r2', 'plan': 'p1', 'since': '2030-01-15T08:00:00Z', 'tasks': <Object>[]},
          ],
        ),
      ),
      begun: nextWorkTurn(),
    );
    expect(board.runs.storyAttention(board.stories.single).where((row) => row.issue != null), isEmpty);
    expect(board.runs.needing, 0, reason: 'the plan counts once, beside the board');
  });

  // Harm: a press on a run's own stock fills a stock no task draws from, so the run waits on.
  testWidgets('Release on a Needs you row fills the stock of a run of no plan', (tester) async {
    final source = _Source()..boards['demo'] = _waitingBoard();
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
        {},
        runs: [
          {
            'story': 'ST1',
            'run': 'r2',
            'since': '2030-01-15T08:00:00Z',
            'tasks': <Object>[],
            'keysWanted': 3,
            'keysLeft': 0,
            'releaseRepositories': [
              {'repository': 'repo', 'wanted': 3, 'left': 0},
            ],
            'wholeProject': false,
          },
        ],
      ),
    };
    keys.workRead(source, 'demo', ProjectWorkReply.fromJson(source.projectWork['demo']!), begun: nextWorkTurn());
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
    expect(find.byKey(const Key('plan-keys-waiting')), findsOneWidget);
    // The row's own button; the run's page shows the same release beside it.
    await tester.ensureVisible(find.byKey(const Key('plan-certify-more')).last);
    await tester.pump();
    await tester.tap(find.byKey(const Key('plan-certify-more')).last);
    await settle(tester);
    expect(tester.widget<TextField>(find.byKey(const Key('plan-keys-end'))).controller!.text, '2030-01-15 09:45');
    await _tap(tester, 'plan-keys-certify');
    expect(certifier.calls.map((call) => (call.purpose, call.count)), [('planner/r2', 3)]);
    await tester.pumpWidget(const SizedBox());
  });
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

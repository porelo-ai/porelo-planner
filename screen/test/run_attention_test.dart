import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show Analysis, AnalysisRelease, AnalysisStanding, AnalysisState, PlanWorkTask, ReadingReply, Story, TaskEnded;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/analysis_source.dart';
import 'package:porelo_planning/src/plans/open_analyses.dart';

import 'support/analysis_support.dart';
import 'support/read_work.dart';
import 'support/story_work_support.dart';

/// A board whose waiting story has one issue whose reading stopped and one whose run failed, beside a running story.
Map<String, dynamic> _board() => {
  'states': [
    {'name': 'Ready', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
  ],
  'phases': [
    {
      'name': 'Work',
      'states': ['Ready', 'Building'],
    },
  ],
  'stories': [
    {
      'id': 'Held',
      'title': 'A held story',
      'state': 'Ready',
      'issues': [
        {
          'id': 'Stopped',
          'repository': 'repo',
          'state': 'Reading',
          'readingStopped': true,
          'rounds': 2,
          'roundsMost': 2,
        },
        {'id': 'Broken', 'repository': 'repo', 'state': 'Implementing'},
      ],
      'work': {
        'atWork': false,
        'tasks': <Map<String, dynamic>>[],
        'issues': [
          {'issue': 'Stopped', 'reason': 'ROUND_LIMIT', 'readingStopped': true, 'rounds': 2, 'roundsMost': 2},
          {'issue': 'Broken', 'reason': 'FAILED'},
        ],
      },
    },
    {
      'id': 'Running',
      'title': 'A running story',
      'state': 'Building',
      'issues': <Map<String, dynamic>>[],
      'work': {'atWork': true, 'tasks': <Map<String, dynamic>>[], 'issues': <Map<String, dynamic>>[]},
    },
  ],
  'revision': 'r1',
};

/// A source whose reading decisions wait until the test lets them answer.
class _HeldResolve extends MockPlanningSource {
  Completer<void>? held;
  int asked = 0;
  @override
  Future<ReadingReply> resolveIssueReading(
    String project,
    String story,
    String issue,
    int round,
    String choice,
    Map<String, String> seen, {
    String? comment,
    PlanningRework? rework,
  }) async {
    asked++;
    await held?.future;
    return super.resolveIssueReading(project, story, issue, round, choice, seen, comment: comment, rework: rework);
  }
}

/// The project's analyses, as a test tells them.
class _Analyses extends Fake implements AnalysisSource {
  @override
  final open = OpenAnalyses();
}

/// A planner that also analyzes stories.
class _Analyzing extends MockPlanningSource implements AnalysesOffered {
  @override
  final _Analyses analyses = _Analyses();
}

/// The analysis [id] of the story ST1 as it stands, or accepted without a [standing].
Analysis _analysis(String? standing, {String id = 'a1'}) => analysisOf(
  analysis: id,
  stories: const ['ST1'],
  chat: 'analysis-$id',
  state: standing == null ? AnalysisState.accepted : AnalysisState.running,
  standing: standing,
  bound: 1,
  release: const AnalysisRelease(
    stock: 'planner/analysis/a1',
    tasksWanted: 1,
    releaseRepositories: [],
    wholeProject: false,
    until: '2026-12-21T23:00:00Z',
  ),
);

/// A board whose story ST1 has a run with no task and seven issues, each with [reason].
Map<String, dynamic> _sevenHeld(String reason) => {
  ..._board(),
  'stories': [
    {
      'id': 'ST1',
      'title': 'A story',
      'state': 'Ready',
      'issues': [
        for (var i = 1; i <= 7; i++) {'id': 'I$i', 'repository': 'repo', 'state': 'Ready'},
      ],
      'work': {
        'atWork': false,
        'tasks': <Map<String, dynamic>>[],
        'issues': [
          for (var i = 1; i <= 7; i++) {'issue': 'I$i', 'reason': reason, 'needsYou': reason != 'NONE'},
        ],
      },
    },
  ],
};

void _desktop(WidgetTester tester) {
  tester.view
    ..physicalSize = const Size(1600, 1200)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
}

void main() {
  group('a story whose run waits for its analysis', () {
    Future<(_Analyzing, RunPlaces, Story, TestHost, List<String>)> shown(String reason) async {
      final backend = _Analyzing()..boards['checkout'] = _sevenHeld(reason);
      final board = ProjectBoard(backend, 'checkout')..runs.planner = backend;
      await Future<void>.delayed(Duration.zero);
      addTearDown(() async {
        board.dispose();
        await backend.end();
      });
      final host = TestHost();
      final places = RunPlaces(board, hooks: null, host: host, machine: 'local', work: null);
      return (backend, places, board.stories.single, host, <String>[]);
    }

    BoardAction action(RunPlaces places, Story story, String id, List<String> runs) => places
        .actions(() => throw StateError('no page'), story, open: () => runs.add('run'))
        .firstWhere((action) => action.id == '$id ST1');

    BoardLine? lineOf(RunPlaces places, Story story) =>
        places.lines(story).where((line) => line.key == 'planning-analysis ST1').firstOrNull;

    // Harm: the person is led to the run, where nothing can be done, and never to the analysis that waits for them; or
    // a second run is started beside the analysis.
    test('holds the start, says once what the analysis wants and leads to it, not to the run', () async {
      final (backend, places, story, host, runs) = await shown('NONE');
      final told = <String>{};
      for (final standing in AnalysisStanding.values) {
        backend.analyses.open.told('checkout', _analysis(standing));
        told.add(action(places, story, 'planning-start', runs).unavailable!);
      }
      expect(told, hasLength(AnalysisStanding.values.length), reason: 'each standing asks something else');

      action(places, story, 'planning-start', runs).wayOn!.run();
      expect((host.place as BoardPlace).analysis, 'a1');
      expect(runs, isEmpty);
    });

    // Harm: the person cannot end an analysis they no longer want, since its run has no task at work.
    test('can be stopped while its analysis is open', () async {
      final (backend, places, story, _, runs) = await shown('NONE');
      backend.analyses.open.told('checkout', _analysis(AnalysisStanding.running));
      expect(action(places, story, 'planning-stop', runs).unavailable, isNull);
      backend.analyses.open.told('checkout', _analysis(null));
      expect(action(places, story, 'planning-stop', runs).unavailable, isNotNull);
    });

    test('while its issues are held for another reason leads to the run', () async {
      final (backend, places, story, host, runs) = await shown('FAILED');
      backend.analyses.open.told('checkout', _analysis(AnalysisStanding.running));
      action(places, story, 'planning-start', runs).wayOn!.run();
      expect(runs, ['run']);
      expect(host.history, isEmpty);
    });

    // Harm: the card leads to whichever analysis spoke last, so the person answers another one than they meant.
    test("the card's line keeps to the oldest of two analyses, and goes with the last", () async {
      final (backend, places, story, host, _) = await shown('NONE');
      final open = backend.analyses.open;
      open
        ..told('checkout', _analysis(AnalysisStanding.running))
        ..told('checkout', _analysis(AnalysisStanding.running, id: 'a2'));
      final before = lineOf(places, story)!;
      open.told('checkout', _analysis(AnalysisStanding.question));
      expect(lineOf(places, story), isNot(before), reason: 'the card is drawn anew for another standing');
      open.told('checkout', _analysis(AnalysisStanding.ready, id: 'a2'));
      lineOf(places, story)!.open!();
      expect((host.place as BoardPlace).analysis, 'a1');

      open.told('checkout', _analysis(null));
      lineOf(places, story)!.open!();
      expect((host.place as BoardPlace).analysis, 'a2');
      open.told('checkout', _analysis(null, id: 'a2'));
      expect(lineOf(places, story), isNull);
    });

    // Harm: what else of the story needs the person is lost behind the line of its analysis.
    test('another need of the story keeps its line beside the one of the analysis', () async {
      final (backend, places, story, _, _) = await shown('FAILED');
      backend.analyses.open.told('checkout', _analysis(AnalysisStanding.question));
      expect(
        places.lines(story).map((line) => line.key),
        containsAll(['planning-analysis ST1', 'planning-warning ST1']),
      );
    });
  });

  group('the reason a start is held', () {
    late MockPlanningSource backend;
    late ProjectBoard board;
    setUp(() async {
      backend = MockPlanningSource()..boards['checkout'] = _board();
      board = ProjectBoard(backend, 'checkout')..runs.planner = backend;
      await Future<void>.delayed(Duration.zero);
    });
    tearDown(() async {
      board.dispose();
      await backend.end();
    });

    // Harm: the person cannot find which issue holds the work, or why.
    test('a story whose reading stopped names that issue and its reason', () {
      final hold = board.runs.startHold(board.stories.firstWhere((story) => story.id == 'Held'));
      final issues = hold?.attention?.issues ?? const <PlanningIssueAttention>[];
      expect(
        [for (final issue in issues) (issue.issue, issue.reason, issue.readingStopped)],
        [('Stopped', 'ROUND_LIMIT', true), ('Broken', 'FAILED', false)],
        reason: 'the hold names each issue that needs attention with its reported reason',
      );
      for (final issue in issues) {
        expect(hold!.words, contains(issue.issue), reason: 'the words name the issue ${issue.issue}');
        for (final cause in issue.causes) {
          expect(hold.words, contains(cause), reason: 'the words name why ${issue.issue} needs attention');
        }
      }
      expect(
        board.runs.startUnavailable(board.stories.firstWhere((story) => story.id == 'Held')),
        hold!.words,
        reason: 'the menu shows the same words the hold carries',
      );
    });

    // Harm: the reason fills the menu once for each issue, and the person does not find what they are to do.
    test('issues held for one same reason are told once, and different ones by issue', () {
      final failed = [for (var i = 1; i <= 7; i++) PlanningIssueAttention('I$i', reason: 'FAILED')];
      final words = PlanningRunAttention(issues: failed).words;
      expect(planningReasonWords('FAILED').allMatches(words), hasLength(1), reason: 'told once');
      expect(words, isNot(contains('I1')), reason: 'and for no issue alone');

      final mixed = PlanningRunAttention(
        issues: [
          ...failed,
          const PlanningIssueAttention('I8', reason: 'BLOCKED'),
        ],
      );
      for (var i = 1; i <= 8; i++) {
        expect(mixed.words, contains('I$i'), reason: 'different reasons are told by issue');
      }
    });

    // Harm: a task that declared its work blocked or failed, after a run that finished and pushed, is not raised,
    // so its issue is taken as done and nobody opens its why.
    test('a declared blocked or failed end raises its own reason and no other', () {
      PlanWorkTask task(String role, String? outcome) => readRunTask({
        'role': mockRole(role),
        'readLanded': <String>[],
        'issues': ['A'],
        'ended': {
          'at': '2026-01-01T00:00:00Z',
          'finished': true,
          'why': 'A key is missing',
          'answer': 'Findings: none',
          'unpushed': 0,
          'outcome': ?outcome,
        },
      });
      final blocked = task('tester', 'BLOCKED');
      expect(planningEndRaised('BLOCKED', blocked), isTrue, reason: 'the blocked end raises BLOCKED');
      expect(planningEndRaised('INVALID_FINDINGS', blocked), isFalse, reason: 'a blocked reader is no bad reading');
      expect(planningEndRaised('FAILED', blocked), isFalse, reason: 'a blocked end is not a failure');
      expect(planningEndRaised('FAILED', task('author', 'FAILED')), isTrue, reason: 'a declared failure raises FAILED');
      expect(planningEndRaised('BLOCKED', task('author', 'DONE')), isFalse, reason: 'a done end raises nothing');
      expect(planningEndRaised('BLOCKED', task('author', null)), isFalse, reason: 'no outcome raises nothing');
      expect(planningTaskEndReasons, contains('BLOCKED'), reason: "a blocked end's result can be opened");
      final work = readRun({
        'tasks': [
          {
            'role': mockRole('author'),
            'readLanded': <String>[],
            'ended': {
              'at': '',
              'finished': true,
              'why': 'A key is missing',
              'answer': '',
              'unpushed': 0,
              'outcome': 'BLOCKED',
            },
          },
        ],
      });
      expect(work.ended?.why, 'A key is missing', reason: 'the story shows the blocked end and its why');
    });

    // Harm: the person is asked about a task that handed in no work and cannot open what its agent said.
    test('an end that handed in no work opens its result and one that landed does not', () {
      PlanWorkTask task({List<Object>? landed}) => readRunTask({
        'role': mockRole('author'),
        'readLanded': <String>[],
        'issues': ['A'],
        'ended': {
          'at': '2026-01-01T00:00:00Z',
          'finished': true,
          'why': '',
          'answer': 'I made no change.',
          'unpushed': 0,
          'landed': ?landed,
        },
      });
      expect(planningTaskEndReasons, contains('NOTHING_PUSHED'), reason: 'its result can be opened');
      expect(planningEndRaised('NOTHING_PUSHED', task()), isTrue, reason: 'no work was handed in');
      final landed = task(
        landed: [
          {'branch': 'main', 'ref': 'refs/porelo/landed/t/main', 'remote': 'origin/landed/t/main', 'commit': 'a' * 40},
        ],
      );
      expect(planningEndRaised('NOTHING_PUSHED', landed), isFalse, reason: 'its work landed');
    });

    // Harm: the window's declared outcome is lost on the wire, so the planner judges a blocked end done.
    test('a task end sends a declared outcome unchanged and leaves an undeclared one out', () {
      const declared = TaskEnded(at: '', finished: true, why: 'Why', answer: '', unpushed: 0, outcome: 'BLOCKED');
      expect(declared.toJson()['outcome'], 'BLOCKED', reason: 'the declared outcome is sent');
      const none = TaskEnded(at: '', finished: true, why: '', answer: '', unpushed: 0);
      expect(none.toJson().containsKey('outcome'), isFalse, reason: 'a planner without outcomes refuses the field');
    });

    // Harm: a reason is shown as a bare wire name, or as nothing at all.
    test('every reason has words and an unknown one shows its wire name', () {
      const known = [
        'ROUND_LIMIT',
        'FAILED',
        'BLOCKED',
        'UNPUSHED',
        'NOTHING_PUSHED',
        'INVALID_FINDINGS',
        'STOPPED',
        'SAVE_REFUSED',
        'NEXT_STEP_UNAVAILABLE',
        'START_REFUSED',
      ];
      for (final reason in known) {
        final words = planningReasonWords(reason);
        expect(words.trim(), isNotEmpty, reason: '$reason has words');
        expect(words, isNot(contains(reason)), reason: '$reason is said in words, not by its wire name');
      }
      expect(known.map(planningReasonWords).toSet(), hasLength(known.length), reason: 'each reason reads apart');
      expect(planningReasonWords('A_NEW_REASON'), 'A_NEW_REASON', reason: 'an unknown reason shows its wire name');
      expect(
        const PlanningIssueAttention('Issue', readingStopped: true).causes,
        isNotEmpty,
        reason: 'a stopped reading without a reason still names a cause',
      );
    });

    // Harm: a way on is offered for a reason that no attention resolves, leading the person nowhere.
    test('work running carries no attention', () {
      final hold = board.runs.startHold(board.stories.firstWhere((story) => story.id == 'Running'));
      expect(hold, isNotNull, reason: 'running work holds the start');
      expect(hold!.attention, isNull, reason: 'running work is not attention and offers no way on');
    });
  });

  group('the way on', () {
    late MockPlanningSource backend;
    late MachinePlans plans;
    late MockPlanningClient client;
    setUp(() {
      backend = MockPlanningSource()..boards['checkout'] = _board();
      client = MockPlanningClient.of(backend, projects: ['checkout']);
      plans = MachinePlans(client);
    });
    tearDown(() async {
      plans.dispose();
      client.dispose();
      await backend.end();
    });

    // Harm: a held start leaves the person with a dead end instead of the run that holds it.
    testWidgets('an enabled way on opens the story page, which shows the attention row', (tester) async {
      _desktop(tester);
      final host = TestHost();
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: planningView(plans: plans, host: host),
          ),
        ),
      );
      await settle(tester);
      await tester.tap(find.byKey(const Key('planning-menu Held')));
      await settle(tester);
      final start = tester.widget<MenuItemButton>(find.byKey(const ValueKey<String>('planning-start Held')));
      expect(start.enabled, isFalse, reason: 'a held start stays disabled');
      final wayOn = find.byKey(const ValueKey<String>('planning-start Held way-on'));
      expect(wayOn, findsOneWidget, reason: 'the held start offers its way on');
      expect(tester.widget<MenuItemButton>(wayOn).enabled, isTrue, reason: 'the way on can be tapped');
      await tester.tap(wayOn);
      await settle(tester);
      expect(host.place.story, 'Held', reason: 'the way on opens the story page');
      expect(host.place.issue, isNull, reason: 'the story page, not an issue page, is opened');
      final row = find.byKey(const Key('planning-story-attention Stopped'));
      expect(row, findsOneWidget, reason: 'the story page shows the stopped reading');
      expect(find.byType(StoryWorkAttentionView), findsNothing, reason: 'a row loads its detail only when opened');
      await tester.ensureVisible(row);
      await tester.tap(row);
      await settle(tester);
      expect(
        find.byKey(const Key('reading-resolve Stopped REVIEW_ANYWAY')),
        findsOneWidget,
        reason: 'the opened row offers the reading decision',
      );
      expect(backend.work.calls.where((call) => call.$1 == 'GetIssueWork').map((call) => call.$2['issue']), [
        'Stopped',
      ], reason: 'only the opened row read its findings');
    });

    // Harm: a held start runs anyway, starting work over a run that needs attention.
    testWidgets('tapping the disabled start work runs nothing', (tester) async {
      _desktop(tester);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(body: planningView(plans: plans)),
        ),
      );
      await settle(tester);
      await tester.tap(find.byKey(const Key('planning-menu Held')));
      await settle(tester);
      await tester.tap(find.byKey(const ValueKey<String>('planning-start Held')), warnIfMissed: false);
      await settle(tester);
      expect(
        backend.work.calls.map((call) => call.$1).where((method) => method.contains('StoryWork')),
        isEmpty,
        reason: 'a held start neither proposes nor starts work',
      );
      expect(find.byType(StoryWorkWizard), findsNothing, reason: 'a held start opens no start dialog');
    });

    // Harm: a way on read from a board that changed since the menu opened leads somewhere stale.
    testWidgets('a way on whose attention was settled meanwhile runs nothing', (tester) async {
      _desktop(tester);
      final host = TestHost();
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: planningView(plans: plans, host: host),
          ),
        ),
      );
      await settle(tester);
      await tester.tap(find.byKey(const Key('planning-menu Held')));
      await settle(tester);
      final settled = _board();
      final held = (settled['stories'] as List).first as Map<String, dynamic>;
      held['issues'] = [
        {'id': 'Stopped', 'repository': 'repo', 'state': 'Review'},
      ];
      held['work'] = {'atWork': false, 'tasks': <Map<String, dynamic>>[], 'issues': <Map<String, dynamic>>[]};
      settled['revision'] = 'r2';
      backend.push('checkout', settled);
      // The watch was opened outside the test's clock, so its answer arrives on real time.
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      await settle(tester);
      expect(
        plans.boards.selected!.runs.startHold(plans.boards.selected!.stories.first),
        isNull,
        reason: 'the board took the settled run before the way on is tapped',
      );
      final wayOn = find.byKey(const ValueKey<String>('planning-start Held way-on'));
      // The open menu shows the board as it stands: the settled attention offers no way on to tap.
      expect(wayOn, findsNothing, reason: 'the open menu no longer offers the stale way on');
      expect(host.history, isEmpty, reason: 'nothing led anywhere stale');
    });

    // Harm: the way on is offered where no attention holds the start.
    testWidgets('running work offers no way on', (tester) async {
      _desktop(tester);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(body: planningView(plans: plans)),
        ),
      );
      await settle(tester);
      await tester.tap(find.byKey(const Key('planning-menu Running')));
      await settle(tester);
      expect(
        find.byKey(const ValueKey<String>('planning-start Running way-on')),
        findsNothing,
        reason: 'running work has no way on',
      );
    });
  });

  group('one reading decision per board and issue', () {
    late _HeldResolve backend;
    late ProjectBoard board;
    setUp(() {
      backend = _HeldResolve()..boards['checkout'] = _board();
      board = ProjectBoard(backend, 'checkout')..runs.planner = backend;
    });
    tearDown(() async {
      board.dispose();
      await backend.end();
    });

    PlanningAttention row() {
      final story = board.stories.firstWhere((story) => story.id == 'Held');
      return PlanningAttention(
        board,
        story,
        issue: board.runs.attentionIssues(story).firstWhere((issue) => issue.id == 'Stopped'),
      );
    }

    Future<void> views(WidgetTester tester, List<String> names) async {
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: ListView(
              children: [
                for (final name in names)
                  StoryWorkAttentionView(key: Key(name), row: row(), resolved: false, machine: 'local'),
              ],
            ),
          ),
        ),
      );
      await settle(tester);
    }

    Future<void> twoViews(WidgetTester tester) async {
      _desktop(tester);
      await settle(tester);
      await views(tester, ['first', 'second']);
    }

    Finder problemIn(String view) =>
        find.descendant(of: find.byKey(Key(view)), matching: find.byKey(const Key('reading-error Stopped')));

    int reads() => backend.work.calls.where((call) => call.$1 == 'GetIssueWork').length;

    Finder decide(String view) => find.descendant(
      of: find.byKey(Key(view)),
      matching: find.byKey(const Key('reading-resolve Stopped REVIEW_ANYWAY')),
    );

    // Harm: the story page and Needs you both send a decision for the same stopped reading.
    testWidgets('two views of one stopped reading send a single decision', (tester) async {
      backend.work.deferEcho = true;
      await twoViews(tester);
      expect(tester.widget<OutlinedButton>(decide('second')).enabled, isTrue, reason: 'the decision is open at first');
      await tester.tap(decide('first'));
      await settle(tester);
      expect(
        tester.widget<OutlinedButton>(decide('second')).enabled,
        isFalse,
        reason: 'the other view knows the decision was sent',
      );
      await tester.tap(decide('second'), warnIfMissed: false);
      await settle(tester);
      expect(
        backend.work.calls.where((call) => call.$1 == 'ResolveIssueReading'),
        hasLength(1),
        reason: 'one stopped reading takes one decision',
      );
    });

    // Harm: a refused decision is reported in one view while the other still offers it as if it could run.
    testWidgets('a refused decision shows its problem in every view', (tester) async {
      await twoViews(tester);
      backend.work.refusal = 'The round changed on this machine.';
      await tester.tap(decide('first'));
      await settle(tester);
      for (final view in ['first', 'second']) {
        expect(
          find.descendant(of: find.byKey(Key(view)), matching: find.byKey(const Key('reading-error Stopped'))),
          findsOneWidget,
          reason: 'the $view view shows the refusal',
        );
      }
    });

    // Harm: a view opened later clears a refusal from every view, so Needs you no longer shows why the decision failed.
    testWidgets('a view opened after a refusal keeps the refusal and reads nothing', (tester) async {
      _desktop(tester);
      await settle(tester);
      await views(tester, ['first']);
      backend.work.refusal = 'The round changed on this machine.';
      await tester.tap(decide('first'));
      await settle(tester);
      backend.work.refusal = null;
      final before = reads();
      await views(tester, ['first', 'second']);
      for (final view in ['first', 'second']) {
        expect(problemIn(view), findsOneWidget, reason: 'the $view view still shows the refusal');
      }
      expect(reads(), before, reason: 'mounting another view reads no findings again');
    });

    // Harm: a decision in flight while its row is folded away is lost, and a remounted row sends it a second time.
    testWidgets('a decision in flight outlives its views and is not sent twice', (tester) async {
      _desktop(tester);
      await settle(tester);
      await views(tester, ['first']);
      backend.held = Completer<void>();
      await tester.tap(decide('first'));
      await tester.pump();
      await views(tester, []);
      await views(tester, ['again']);
      expect(
        tester.widget<OutlinedButton>(decide('again')).enabled,
        isFalse,
        reason: 'the remounted row knows the decision is in flight',
      );
      await tester.tap(decide('again'), warnIfMissed: false);
      backend.work.refusal = 'The round changed on this machine.';
      backend.held!.complete();
      await settle(tester);
      expect(problemIn('again'), findsOneWidget, reason: 'the refusal of the decision in flight is shown');
      expect(backend.asked, 1, reason: 'one stopped reading takes one decision');
    });
  });
}

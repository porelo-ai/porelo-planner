import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        Analysis,
        AnalysisMade,
        AnalysisRelease,
        AnalysisStanding,
        AnalysisState,
        Moves,
        OpenAnalysis,
        ReleaseRepository,
        StoryWorkOrder,
        StoryWorkProposal,
        StoryWorkReply,
        StoryWorkRequest;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/analysis_entry.dart';
import 'package:porelo_planning/src/plans/analysis_source.dart';
import 'package:porelo_planning/src/plans/open_analyses.dart';

import 'support/analysis_support.dart';
import 'support/fake_planning.dart';
import 'support/read_work.dart';
import 'support/served_story_work.dart';
import 'support/story_work_support.dart';
import 'support/whole_work.dart';

final _now = DateTime(2030, 1, 15, 9, 7);

/// A lane of `repo` and a whole-set reviewer, as the planner proposes them for a start.
const _agents = [
  {
    'name': 'repo',
    'kind': 'LANE',
    'repositories': ['repo'],
    'wholeProject': false,
    'agent': 'an-agent',
    'model': 'model-one',
    'offered': [
      {'agent': 'an-agent', 'model': 'model-one'},
      {'agent': 'other-agent', 'model': 'model-two'},
    ],
  },
  {
    'name': 'Reviewer',
    'kind': 'REVIEWER',
    'repositories': <String>[],
    'wholeProject': true,
    'agent': 'an-agent',
    'model': 'model-one',
    'offered': [
      {'agent': 'an-agent', 'model': 'model-one'},
      {'agent': 'other-agent', 'model': 'model-two'},
    ],
  },
];

Map<String, dynamic> _proposal(
  String to, [
  List<Map<String, Object>> agents = _agents,
  Map<String, Object> left = const {},
]) => {
  ...servedProposal(),
  ...left,
  if (to != 'Building') ...{
    'repositories': <Object>[],
    'releaseRepositories': [
      {'repository': 'repo', 'wanted': 2},
    ],
    'wholeProject': true,
    'analysis': {'agents': agents, 'hours': 1, 'tokensPerIssue': 40000000},
  },
};

const _release = AnalysisRelease(
  stock: 'planner/analysis/a1',
  tasksWanted: 2,
  releaseRepositories: [ReleaseRepository(repository: 'repo', wanted: 2)],
  wholeProject: true,
  until: '2030-01-15T10:07:00Z',
);

/// The open analyses, with how many follow them.
class _Followed extends OpenAnalyses {
  int followers = 0;

  @override
  void addListener(VoidCallback listener) {
    followers++;
    super.addListener(listener);
  }

  @override
  void removeListener(VoidCallback listener) {
    followers--;
    super.removeListener(listener);
  }
}

/// The planner's analyses: `a1` stands as [read] says, and each start of its agents is kept.
class _Analyses extends Fake implements AnalysisSource {
  Analysis read = analysisOf(
    analysis: 'a1',
    stories: const ['ST1'],
    chat: 'analysis-a1',
    state: AnalysisState.made,
    bound: 40000000,
    release: _release,
  );
  @override
  final _Followed open = _Followed();
  late final live = ValueNotifier<Analysis?>(read);
  final started = <String>[];
  Object? startRefused;
  Completer<void>? startHeld;

  @override
  Future<Analysis> readAnalysis(String project, String analysis) async {
    reads++;
    return read;
  }

  /// The stories each analysis was made for.
  final made = <List<String>>[];

  @override
  Future<AnalysisMade> makeAnalysis(String project, List<String> stories, Map<String, String> seen) async {
    made.add(stories);
    return AnalysisMade(analysis: read.analysis, chat: read.chat, agents: read.agents, release: _release);
  }

  /// How often it was read.
  int reads = 0;

  /// Stands in [state] and [standing] from now on, as the planner's event tells it.
  void tell(String state, String standing) => live.value = read = analysisOf(
    analysis: 'a1',
    stories: const ['ST1'],
    chat: 'analysis-a1',
    state: state,
    standing: standing,
    bound: 40000000,
    release: _release,
  );

  @override
  ValueListenable<Analysis?> watchAnalysis(String project, String analysis) => live;

  @override
  Future<void> startAnalysis(String project, String analysis) async {
    started.add(analysis);
    await startHeld?.future;
    if (startRefused case final refusal?) throw refusal;
  }
}

/// A planner whose state `In analysis`, and `Looking closely`, whose name says nothing, ask for an analysis.
class _Source extends MockPlanningSource implements AnalysesOffered {
  _Source({String analyzing = 'In analysis'}) {
    boards['demo'] = {
      'revision': 'r1',
      'states': [
        {'name': 'Accepted', 'kind': 'WAITING'},
        {'name': analyzing, 'kind': 'WORKING'},
        {'name': 'Looking closely', 'kind': 'WORKING'},
        {'name': 'Building', 'kind': 'WORKING'},
      ],
      'phases': <Map<String, dynamic>>[],
      'work': [
        wholeWorkRule({
          'state': analyzing,
          'from': ['Accepted'],
          'done': 'Analyzed',
          'result': 'ANALYSIS',
        }),
      ],
      'stories': [
        {
          'id': 'ST1',
          'title': 'A story',
          'state': 'Accepted',
          'issues': [
            {'id': 'I1', 'repository': 'repo', 'title': 'An issue', 'state': 'Accepted', 'worker': 'AGENT'},
          ],
        },
      ],
      'repositories': ['repo'],
    };
  }

  @override
  final _Analyses analyses = _Analyses();

  /// Whether the proposal is of the other kind than the state's rule says.
  bool turned = false;

  final requests = <StoryWorkRequest>[];

  /// The run standing on the story as the planner answers it.
  String standing = 'r9';

  @override
  Future<StoryWorkReply> getStoryWork(String project, String story) async => readRunReply({
    'work': {'run': standing, 'atWork': true, 'tasks': <Object>[], 'issues': <Object>[]},
  });
  final stops = <String?>[];

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async =>
      StoryWorkProposal.fromJson(_proposal(turned == (to == 'Building') ? 'In analysis' : 'Building', agents, left))
        ..check();

  /// The members of the proposal that say which issues get no agent.
  Map<String, Object> left = const {};

  /// The agents proposed for an analysis.
  List<Map<String, Object>> agents = _agents;

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    requests.add(request);
    // The run stands on the board before the answer comes, as the planner tells it on a stream of its own.
    pushWork('demo', {
      'stories': [
        {
          'story': 'ST1',
          'work': {'run': 'r9', 'atWork': true, 'tasks': <Object>[], 'issues': <Object>[]},
        },
      ],
    });
    return StoryWorkOrder.fromJson({'revision': 'r1', 'tasks': <Object>[], 'starts': <Object>[], 'analysis': 'a1'})
      ..check(request: request, proposal: await proposeStoryWork('demo', 'ST1', request.to));
  }

  @override
  Future<StoryWorkReply> stopStoryWork(
    String project,
    String story, {
    String? run,
    List<String>? tasks,
    List<String>? offers,
    Moves? move,
  }) async {
    stops.add(run);
    return readRunReply({'work': null});
  }
}

void main() {
  late _Source source;
  late ProjectBoard board;
  late FakeKeyCertifier certifier;
  late PlanKeys keys;
  late MockWizards wizards;

  setUp(() async {
    wizards = MockWizards();
    source = _Source();
    certifier = FakeKeyCertifier();
    keys = PlanKeys(certifier, machineOf: (_, _) => 'laptop', now: () => _now);
    board = ProjectBoard(source, 'demo')
      ..runs.planner = source
      ..runs.keys = keys;
    await pumpEventQueue();
  });
  tearDown(() async {
    board.dispose();
    keys.dispose();
    await source.end();
  });

  Future<StoryWork> form([String to = 'In analysis']) async {
    final work = planningStoryWork(board, board.stories.single, to, keys: keys);
    addTearDown(work.dispose);
    await work.load();
    return work;
  }

  /// The story's start opened as a person opens it, in the window's wizard; [target] where the state was named.
  Future<TestHost> opened(WidgetTester tester, {String? target, Map<ProjectBoard, String>? machines}) async {
    final host = TestHost();
    addTearDown(host.dispose);
    final places = RunPlaces(
      board,
      hooks: PlanningStartHooks(
        agents: FakeAgents(),
        machines: (board) => machines ?? {board: 'laptop'},
        unavailableMachines: (_) => const [],
        wizards: wizards,
      ),
      host: host,
      machine: 'local',
      work: null,
    );
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => TextButton(
            onPressed: () => unawaited(
              places.start(
                context,
                board.stories.single,
                target: target == null ? null : board.states.firstWhere((state) => state.name == target),
              ),
            ),
            child: const Text('open'),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await settle(tester);
    return host;
  }

  Future<void> next(WidgetTester tester) async {
    await tester.tap(find.byKey(const Key('mock-wizard-next')));
    await settle(tester);
  }

  // Harm: a start of tasks stays for good in the steps of an analysis, or the other way round, because the planner
  // answered before the wizard was drawn.
  for (final (target, steps) in const [
    ('In analysis', ['Where', 'How', 'Who', 'Reading', 'Limits']),
    ('Building', ['Who', 'Limits']),
  ]) {
    testWidgets('a proposal that comes before the first step is drawn opens its own steps, toward $target', (
      tester,
    ) async {
      source.turned = true;
      await opened(tester, target: target);
      expect(wizards.steps.map((step) => step.title), steps);
      expect(find.byType(AlertDialog), findsOneWidget, reason: 'the wizard of the other steps is closed');
    });
  }

  // Harm: the person starts an analysis and is not told that an issue of the story gets no agent.
  testWidgets('the Who step of an analysis names each issue that stays behind and each a person works', (tester) async {
    source.left = {
      'held': [
        {'issue': 'own#7', 'reason': 'No task works in the project\'s own repository.'},
      ],
      'manual': ['repo#9'],
    };
    await opened(tester, target: 'In analysis');

    expect(find.text('Start work: Who'), findsOneWidget);
    expect(
      tester.widget<Text>(find.byKey(const Key('story-work-held own#7'))).data,
      'own#7: No task works in the project\'s own repository.',
    );
    expect(tester.widget<Text>(find.byKey(const Key('story-work-manual'))).data, contains('with no task: '));
  });

  // Harm: the wizard stays open though the planner took the start, and a second press signs the keys again.
  testWidgets('a start whose answer has no task closes the wizard, and a second press releases nothing twice', (
    tester,
  ) async {
    final host = await opened(tester, target: 'In analysis');
    expect(find.text('Start work: Who'), findsOneWidget);
    await next(tester);
    expect(find.text('Start work: Limits'), findsOneWidget);
    await next(tester);
    final start = find.byKey(const Key('mock-wizard-start'));
    await tester.tap(start);
    await tester.tap(start, warnIfMissed: false);
    await settle(tester);

    expect(start, findsNothing, reason: 'the wizard closed');
    expect(source.requests, hasLength(1));
    expect(certifier.calls, hasLength(1));
    expect(certifier.calls.single.purpose, 'planner/analysis/a1');
    expect(certifier.calls.single.count, 2);
    expect(source.analyses.started, ['a1'], reason: 'the agents start without another press');
    expect((host.history.single as BoardPlace).analysis, 'a1');
  });

  // Harm: a person who does not release the keys leaves a story in analysis that nobody analyzes, and is told nothing.
  test('a release the person cancels ends the run and says why', () async {
    final work = await form();
    certifier.refuses = const PlanningRefusal('Cancelled', {}, 'You cancelled the release.');
    expect(await work.start(), isFalse);
    expect(source.stops, ['r9'], reason: 'the run the start made is stopped');
    expect(source.analyses.started, isEmpty);
    expect(work.problem, contains('You cancelled the release.'));
    expect(board.runs.startPending('ST1'), isFalse, reason: 'the story can be started again');
  });

  // Harm: a person who cancels the release stops the work another window started on the story meanwhile.
  test('a cancelled release stops no run but its own, and says so', () async {
    final work = await form();
    certifier.refuses = const PlanningRefusal('Cancelled', {}, 'You cancelled the release.');
    certifier.asked = () {
      // Another window stopped the run, which ended its analysis, and started one of its own.
      source
        ..standing = 'r10'
        ..analyses.read = analysisOf(
          analysis: 'a1',
          stories: const ['ST1'],
          chat: 'analysis-a1',
          state: AnalysisState.ended,
          bound: 40000000,
          release: _release,
        )
        ..pushWork('demo', {
          'stories': [
            {
              'story': 'ST1',
              'work': {'run': 'r10', 'atWork': true, 'tasks': <Object>[], 'issues': <Object>[]},
            },
          ],
        });
    };
    expect(await work.start(), isFalse);
    expect(source.stops, isEmpty, reason: 'the run standing is the other window\'s');
    expect(work.problem, contains('You cancelled the release.'));
    expect(work.problem, contains('nothing was stopped'));
  });

  // Harm: the window's menu opens the board without naming its project, and the analysis the wizard started there takes
  // the board away.
  testWidgets("an analysis the wizard started on the board the window's menu opened names that board", (tester) async {
    final host = await opened(tester, target: 'In analysis');
    expect(host.place, const BoardPlace(), reason: 'the menu names no project');
    while (find.byKey(const Key('mock-wizard-next')).evaluate().isNotEmpty) {
      await next(tester);
    }
    await tester.tap(find.byKey(const Key('mock-wizard-start')));
    await settle(tester);
    expect(source.analyses.started, ['a1']);
    expect(host.place, const BoardPlace(project: 'demo', source: 'local', analysis: 'a1'));
  });

  // Harm: the page of an analysis started on another machine asks the first one for it, which holds none.
  testWidgets('the analysis opens on the machine Where named, not on the one of the board it started from', (
    tester,
  ) async {
    final other = _Source();
    final second = ProjectBoard(other, 'demo')
      ..runs.planner = other
      ..runs.keys = keys;
    await tester.runAsync(pumpEventQueue);
    final host = await opened(tester, target: 'In analysis', machines: {board: 'laptop', second: 'server'});
    host.go(const BoardPlace(project: 'demo', source: 'laptop', story: 'ST1'));
    await tester.tap(find.byKey(const Key('story-work-machine')));
    await settle(tester);
    await tester.tap(find.text('server').last);
    await settle(tester);
    await settle(tester);
    for (var step = 0; step < 3; step++) {
      await next(tester);
    }
    await tester.tap(find.byKey(const Key('mock-wizard-start')));
    await settle(tester);
    expect(other.analyses.started, ['a1']);
    expect(source.analyses.started, isEmpty);
    final place = host.place as BoardPlace;
    expect((place.source, place.project, place.story, place.analysis), ('server', 'demo', 'ST1', 'a1'));
    await tester.pumpWidget(const SizedBox.shrink());
    second.dispose();
    await tester.runAsync(other.end);
  });

  // Harm: the person lowers the bound, a refusal comes, and the higher one is back without a word.
  test('Retry proposal keeps what the person changed, and an agent only while it is offered', () async {
    final work = await form();
    work
      ..chooseMain('repo', agent: 'other-agent', model: 'typed-model', effort: 'low')
      ..chooseMain('Reviewer', agent: 'other-agent', model: 'typed-model')
      ..setHours('3')
      ..setTokens('5')
      ..setComment('Read the settings first.');
    source.agents = [
      _agents.first,
      {
        ..._agents.last,
        'offered': [
          {'agent': 'an-agent', 'model': 'model-one'},
        ],
      },
    ];
    await work.load();
    expect((work.hoursText, work.tokensText, work.comment), ('3', '5', 'Read the settings first.'));
    expect(work.release!.until, DateTime(2030, 1, 15, 12, 7), reason: 'the end follows the hours kept');
    final kept = work.repositories['repo']!;
    expect((kept.agent, kept.model, kept.effort), ('other-agent', 'typed-model', 'low'));
    expect(work.repositories['Reviewer']!.agent, 'an-agent', reason: 'the other is offered no more');
  });

  // Harm: a person who hears the screen meets two number fields without a name.
  testWidgets('the fields of hours and tokens say their question', (tester) async {
    final semantics = tester.ensureSemantics();
    await opened(tester, target: 'In analysis');
    await next(tester);
    expect(
      tester.getSemantics(find.byKey(const Key('story-work-hours'))).label,
      contains('How many hours may it run?'),
    );
    expect(
      tester.getSemantics(find.byKey(const Key('story-work-tokens'))).label,
      contains('How many million tokens per issue?'),
    );
    semantics.dispose();
  });

  // Harm: keys are signed for repositories or tasks the wizard did not name.
  test('an analysis that asks for other keys than the wizard named gets none', () async {
    final work = await form();
    source.analyses.read = analysisOf(
      analysis: 'a1',
      stories: const ['ST1'],
      chat: 'analysis-a1',
      state: AnalysisState.made,
      bound: 40000000,
      release: const AnalysisRelease(
        stock: 'planner/analysis/a1',
        tasksWanted: 3,
        releaseRepositories: [
          ReleaseRepository(repository: 'repo', wanted: 2),
          ReleaseRepository(repository: 'other', wanted: 1),
        ],
        wholeProject: true,
        until: '2030-01-15T10:07:00Z',
      ),
    );
    expect(await work.start(), isFalse);
    expect(certifier.calls, isEmpty);
    expect(source.stops, ['r9']);
  });

  // Harm: the analysis runs on an agent, a model or limits the person did not choose.
  test('what the person chose for each agent and the limits go into the request', () async {
    final work = await form();
    work
      ..chooseMain('Reviewer', agent: 'other-agent', effort: 'high')
      ..setHours('3')
      ..setTokens('25')
      ..setComment('Look at the tests.');
    expect(work.release!.until, DateTime(2030, 1, 15, 12, 7), reason: 'three hours from now');
    expect(await work.start(), isTrue);
    final request = source.requests.single;
    expect(request.repositories, isNull);
    expect(request.comment, 'Look at the tests.');
    expect(request.analysis!.toJson(), {
      'agents': [
        {'name': 'repo', 'agent': 'an-agent', 'model': 'model-one'},
        {'name': 'Reviewer', 'agent': 'other-agent', 'model': 'model-two', 'effort': 'high'},
      ],
      'hours': 3,
      'tokensPerIssue': 25000000,
    });
  });

  // Harm: a person whose agent the machine does not have is not told that it has to be installed there.
  test('an agent the machine does not list is refused as one not installed there', () async {
    final work = await form();
    work.chooseMain('repo', agent: 'pi', model: 'a-model');
    expect(work.canStart, isFalse);
    expect(work.whoProblem, 'pi cannot work there: this machine does not list it as installed.');
  });

  test('hours and tokens the planner would refuse start nothing', () async {
    final work = await form();
    expect(work.canStart, isTrue);
    for (final hours in ['', '0', '169', '1.5']) {
      work.setHours(hours);
      expect(work.canStart, isFalse, reason: 'hours "$hours"');
    }
    work.setHours('168');
    expect(work.canStart, isTrue);
    for (final tokens in ['', '0', '-1', 'x']) {
      work.setTokens(tokens);
      expect(work.canStart, isFalse, reason: 'tokens "$tokens"');
    }
  });

  // Harm: a state of the other kind keeps steps that ask for what has no effect there.
  testWidgets('a working state of the other kind opens the wizard anew with its own steps', (tester) async {
    await opened(tester);
    expect(find.text('Start work: Where'), findsOneWidget, reason: 'no state was named');
    Future<void> choose(String state) async {
      await tester.tap(find.byKey(const Key('story-work-target')));
      await settle(tester);
      await tester.tap(find.text(state).last);
      await settle(tester);
      await settle(tester);
    }

    Future<List<String>> steps() async {
      final titles = <String>[];
      for (var step = 0; step < 6 && find.byKey(const Key('mock-wizard-next')).evaluate().isNotEmpty; step++) {
        await next(tester);
        titles.add(tester.widget<Text>(find.textContaining('Start work: ')).data!.substring(12));
      }
      for (var step = 0; step < 6; step++) {
        if (tester.widget<TextButton>(find.byKey(const Key('mock-wizard-back'))).onPressed == null) break;
        await tester.tap(find.byKey(const Key('mock-wizard-back')));
        await settle(tester);
      }
      return titles;
    }

    expect(await steps(), ['Who', 'Limits', 'Check and start']);
    await choose('Building');
    expect(await steps(), containsAll(['How', 'Reading']));
    await choose('Looking closely');
    expect(await steps(), ['Who', 'Limits', 'Check and start']);
    await tester.tap(find.byKey(const Key('mock-wizard-cancel')));
    await settle(tester);
    expect(find.textContaining('Start work: '), findsNothing, reason: 'Cancel closes it for good');
    expect(source.requests, isEmpty);
  });

  AnalysisEntry entry(TestHost host, {void Function(String state)? start}) {
    addTearDown(host.dispose);
    final entry = AnalysisEntry(
      board,
      source.analyses,
      host: host,
      keys: keys,
      provider: 'local',
      start: start == null ? null : (_, _, state) async => start(state.name),
    );
    addTearDown(entry.dispose);
    return entry;
  }

  // Harm: the page that opened meanwhile offers Start analysis too, and its press starts the same agents twice.
  testWidgets('the page offers no start of an analysis while the wizard starts its agents', (tester) async {
    source.analyses.startHeld = Completer();
    source.analyses.startRefused = const PlanningRefusal('NoKey', {}, 'No agent could be started.');
    final work = (await tester.runAsync(form))!;
    final pages = entry(TestHost());
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(child: Builder(builder: (context) => pages.page(context, 'a1'))),
        ),
      ),
    );
    await tester.runAsync(work.start);
    await settle(tester);
    expect(source.analyses.started, ['a1']);
    expect(find.byKey(const Key('analysis-start')), findsNothing, reason: 'its agents are being started');

    source.analyses.startHeld!.complete();
    await settle(tester);
    expect(find.byKey(const Key('analysis-start')), findsOneWidget, reason: 'the start failed, so the person may');
    expect(find.text('No agent could be started.'), findsOneWidget);
  });

  // Harm: the first start of a project takes longer than the window waits, and the page says that it failed and offers
  // it again while the agents start.
  for (final (from, lost) in const [
    ('the wizard', PlanningRefusal('TimedOut', {}, 'the planner did not answer within 120 s')),
    ('the page', PlanningRefusal('PlannerUnreachable', {}, 'the planner cannot be reached: Connection reset by peer')),
  ]) {
    testWidgets('a start from $from whose answer is lost stands until the analysis says how it went', (tester) async {
      final analyses = source.analyses..startHeld = Completer();
      final work = (await tester.runAsync(form))!;
      final pages = entry(TestHost());
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(child: Builder(builder: (context) => pages.page(context, 'a1'))),
          ),
        ),
      );
      final start = find.byKey(const Key('analysis-start'));
      Future<void> lose() async {
        analyses
          ..tell(AnalysisState.made, AnalysisStanding.running)
          ..startRefused = lost;
        final before = analyses.reads;
        analyses.startHeld!.complete();
        await settle(tester);
        expect(find.textContaining('the planner'), findsNothing);
        expect(start, findsNothing, reason: 'it may still go on');
        expect(analyses.reads, before + 1, reason: 'an event may have been missed');
      }

      if (from == 'the wizard') {
        await tester.runAsync(work.start);
      } else {
        await tester.tap(start);
      }
      await settle(tester);
      expect(analyses.started, ['a1']);
      await lose();

      // The planner could not start them: the person may start them again, here with the page's own button.
      analyses.tell(AnalysisState.made, AnalysisStanding.notStarted);
      await settle(tester);
      expect(find.text('The analysis is not started yet.'), findsOneWidget);
      expect(start, findsOneWidget);

      analyses.startHeld = Completer();
      await tester.tap(start);
      await settle(tester);
      expect(analyses.started, ['a1', 'a1']);
      await lose();
      analyses.tell(AnalysisState.running, AnalysisStanding.running);
      await settle(tester);
      expect(find.text('Analysis running'), findsOneWidget);
      expect(find.text('The analysis is not started yet.'), findsNothing);
      expect(find.textContaining('the planner'), findsNothing);
      expect(board.runs.analysisStarts.underWay('a1'), isFalse, reason: 'what it asks next is shown');
    });
  }

  // Harm: Analyze starts a story's analysis without asking who analyzes it, or toward a state that takes no such story.
  testWidgets('Analyze opens Start work toward the state whose rule analyzes the story', (tester) async {
    final toward = <String>[];
    final pages = entry(TestHost(), start: toward.add);
    await tester.pumpWidget(const SizedBox());
    await tester.runAsync(() => pages.analyzeStory(tester.element(find.byType(SizedBox)), 'ST1'));
    expect(toward, ['In analysis']);
  });

  // Harm: Analyze of a story without issues opens a Start work the planner refuses, as it has no issue to work.
  testWidgets('Analyze of a story without issues makes its analysis at once', (tester) async {
    (((source.boards['demo']! as Map)['stories'] as List).single as Map)['issues'] = <Object>[];
    final shown = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(shown.dispose);
    await tester.runAsync(pumpEventQueue);
    final host = TestHost();
    final toward = <String>[];
    addTearDown(host.dispose);
    final pages = AnalysisEntry(
      shown,
      source.analyses,
      host: host,
      keys: keys,
      provider: 'local',
      start: (_, _, state) async => toward.add(state.name),
    );
    addTearDown(pages.dispose);
    await tester.pumpWidget(const SizedBox());
    await tester.runAsync(() => pages.analyzeStory(tester.element(find.byType(SizedBox)), 'ST1'));
    expect(toward, isEmpty);
    expect(source.analyses.made, [
      ['ST1'],
    ]);
    expect(host.history, [const BoardPlace(project: 'demo', source: 'local', analysis: 'a1')]);
  });

  // Harm: a story without issues dropped on the box of an analysis opens a start the planner refuses, and dropped there
  // again, it gets a second analysis beside the open one.
  testWidgets('a story without issues started toward an analysis gets one analysis, without the wizard', (
    tester,
  ) async {
    (((source.boards['demo']! as Map)['stories'] as List).single as Map)['issues'] = <Object>[];
    board = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(pumpEventQueue);

    final host = await opened(tester, target: 'In analysis');
    expect(source.analyses.made, [
      ['ST1'],
    ]);
    expect(wizards.steps, isEmpty);
    expect(host.place, const BoardPlace(project: 'demo', source: 'local', analysis: 'a1'));

    source.analyses.open.told('demo', source.analyses.read);
    await tester.pumpWidget(const SizedBox());
    final again = await opened(tester, target: 'In analysis');
    expect(source.analyses.made, hasLength(1));
    expect(again.place, const BoardPlace(project: 'demo', source: 'local', analysis: 'a1'));
  });

  // Harm: a project that names its states its own way gets the steps of a build for an analysis, and no Analyze.
  test('a state of any name is one of an analysis where its rule says so, and none where it does not', () async {
    final own = _Source(analyzing: 'Digging');
    addTearDown(own.end);
    final named = ProjectBoard(own, 'demo')..runs.planner = own;
    addTearDown(named.dispose);
    await pumpEventQueue();
    StoryWork toward(String state) {
      final work = planningStoryWork(named, named.stories.single, state);
      addTearDown(work.dispose);
      return work;
    }

    expect(toward('Digging').analyzes, isTrue);
    expect(toward('Building').analyzes, isFalse);
    expect(named.runs.rules?.analysisFrom('Accepted')?.state, 'Digging');
    expect(named.runs.rules?.analysisFrom('Digging'), isNull);
  });

  // Harm: the person ends an analysis only by waiting for its bound.
  test('Stop work is offered while the analysis of the run is open', () async {
    source.pushWork('demo', {
      'stories': [
        {
          'story': 'ST1',
          'work': {'run': 'r9', 'atWork': false, 'tasks': <Object>[], 'issues': <Object>[]},
        },
      ],
    });
    await pumpEventQueue();
    expect(board.runs.stopUnavailable(board.stories.single), isNotNull);
    source.analyses.open.told(
      'demo',
      Analysis.fromJson({...source.analyses.read.toJson(), 'standing': AnalysisStanding.running}),
    );
    expect(board.runs.stopUnavailable(board.stories.single), isNull);
  });

  // Harm: Start work speaks of the analysis of a plan's draft and leads there, while Stop work ends the run's own.
  test("a run waits for its own analysis, never for that of a plan's draft with the same story", () async {
    source.pushWork('demo', {
      'stories': [
        {
          'story': 'ST1',
          'work': {'run': 'r9', 'atWork': false, 'tasks': <Object>[], 'issues': <Object>[]},
        },
      ],
    });
    await pumpEventQueue();
    final story = board.stories.single;
    final entry = AnalysisEntry(board, source.analyses, host: TestHost(), keys: null, provider: 'local');
    addTearDown(entry.dispose);
    OpenAnalysis open(String analysis, {String? plan}) => OpenAnalysis(
      analysis: analysis,
      stories: const ['ST1'],
      standing: AnalysisStanding.running,
      tasks: const [],
      plan: plan,
    );
    void listed(List<OpenAnalysis> analyses) =>
        source.analyses.open.listed(rowsWith('demo', analyses), source.analyses.open.now);

    listed([open('draft', plan: 'd1')]);
    expect(board.runs.stopUnavailable(story), isNotNull);
    expect(entry.openOf('ST1'), 'draft');

    listed([open('draft', plan: 'd1'), open('own')]);
    expect(board.runs.runAttention(story)?.analysis?.id, 'own');
    expect(board.runs.stopUnavailable(story), isNull);
    expect(entry.openOf('ST1'), 'own');
  });

  // Harm: every board the person closed goes on being told of each analysis for as long as the planner is reached.
  test('a closed board follows the analyses no longer', () async {
    final client = FakePlanningClient([provider('local', source)]);
    addTearDown(client.dispose);
    final plans = MachinePlans(client);
    addTearDown(plans.dispose);
    final host = TestHost();
    addTearDown(host.dispose);
    final places = plans.placesOf(
      plans.boards.sources.single,
      hooks: PlanningStartHooks(agents: FakeAgents(), machines: (_) => const {}, unavailableMachines: (_) => const []),
      host: host,
    );
    final before = source.analyses.open.followers;
    expect(places.analyses, isNotNull);
    expect(source.analyses.open.followers, before + 1);

    client.providers = const [];
    expect(plans.boards.sources, isEmpty);
    expect(source.analyses.open.followers, 0);
  });
}

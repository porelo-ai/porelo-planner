import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show StoryWorkOrder, StoryWorkProposal, StoryWorkRequest;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/ui/planning_start.dart' show openPlanningStart;
import 'package:porelo_planning/src/plans/ui/story_work_wizard.dart' show showStoryWork;

import 'support/answering_source.dart';
import 'support/story_work_support.dart';
import 'support/whole_work.dart';

/// One story with one agent's issue, on a workflow with one working state.
Map<String, dynamic> _board() => {
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Implementing', 'kind': 'WORKING'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog', 'Implementing', 'Finished'],
    },
  ],
  'work': [
    wholeWorkRule({
      'state': 'Implementing',
      'from': ['Backlog'],
      'done': 'Finished',
      'then': 'Reading',
      'per': 'REPOSITORY',
      'modes': ['UNATTENDED', 'AGENT'],
    }),
  ],
  'faults': <dynamic>[],
  'stories': [
    {
      'id': 'ST1',
      'title': 'A story',
      'state': 'Backlog',
      'priority': 'High',
      'link': 'https://example.org/stories/ST1',
      'issues': [
        {
          'id': 'AA1',
          'repository': 'repo',
          'title': 'Issue AA1',
          'state': 'Backlog',
          'size': 'S',
          'blockedBy': <String>[],
          'parent': null,
          'link': 'https://example.org/issues/AA1',
          'worker': 'AGENT',
          'atWork': false,
          'needsYou': false,
          'readingStopped': false,
          'findings': <Map<String, dynamic>>[],
        },
      ],
    },
  ],
  'revision': 'r1',
  'repositories': ['repo'],
};

/// The board of [_board] with a second agent's issue in a second repository.
Map<String, dynamic> _twoRepositories() {
  final board = _board();
  final story = (board['stories'] as List).single as Map<String, dynamic>;
  final first = (story['issues'] as List).single as Map<String, dynamic>;
  story['issues'] = [
    first,
    {...first, 'id': 'AB1', 'repository': 'repo2', 'title': 'Issue AB1', 'link': 'https://example.org/issues/AB1'},
  ];
  board['repositories'] = ['repo', 'repo2'];
  return board;
}

/// The board of [_board] with its story in Review and a Reworking rule that also takes work from there, as the
/// planner's own rules have it.
Map<String, dynamic> _reviewed() {
  final board = _board();
  const states = ['Backlog', 'Implementing', 'Reading', 'Reworking', 'Review', 'Finished'];
  board['states'] = [
    for (final state in states)
      {
        'name': state,
        'kind': state == 'Finished'
            ? 'CLOSED'
            : ['Backlog', 'Review'].contains(state)
            ? 'WAITING'
            : 'WORKING',
      },
  ];
  board['phases'] = [
    {'name': 'All', 'states': states},
  ];
  Map<String, dynamic> rule(String state, List<String> from, {String? then, String? blocked}) => wholeWorkRule({
    'state': state,
    'from': from,
    'done': 'Review',
    'then': then,
    'blocked': blocked,
    'per': 'REPOSITORY',
    'modes': ['UNATTENDED', 'AGENT'],
  });
  board['work'] = [
    rule('Implementing', ['Backlog'], then: 'Reading'),
    rule('Reading', ['Implementing', 'Reworking'], blocked: 'Reworking'),
    rule('Reworking', ['Reading', 'Review'], then: 'Reading'),
  ];
  final story = (board['stories'] as List).single as Map<String, dynamic>;
  story['state'] = 'Review';
  ((story['issues'] as List).single as Map<String, dynamic>)['state'] = 'Review';
  return board;
}

/// A planner that keeps every start it is sent.
class _Kept extends MockPlanningSource {
  final sent = <StoryWorkRequest>[];

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) {
    sent.add(request);
    return super.startStoryWork(request);
  }
}

/// A planner whose proposal leaves the story's issue in Review out, as one holding it back would.
class _WithoutReviewed extends _Kept {
  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async {
    final proposed = await super.proposeStoryWork(project, story, to, issues: issues);
    return StoryWorkProposal.fromJson(
      wholeProposal({
        'modes': proposed.modes,
        'repositories': [
          for (final repository in proposed.repositories)
            {
              ...repository.toJson(),
              'issues': <String>['AA2'],
            },
        ],
        'coordinator': proposed.coordinator,
        'comment': proposed.comment,
        'revision': proposed.revision,
        'readingRounds': proposed.readingRounds,
        'issueReadingRounds': <Object>[],
      }),
    );
  }
}

/// A planner that refuses the first start for findings it needs, in its own words.
class _NeedsFindings extends _Kept {
  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    sent.add(request);
    throw const PlanningRefusal('ReworkNeedsFindings', {
      'issue': 'AA1',
    }, 'A rework from outside a reading needs the person\'s findings to work from.');
  }
}

/// A window's wizard that keeps the steps it was handed and never closes on its own.
class _Wizards implements PlanningWizards {
  List<BlockWizardStep> steps = const [];
  String Function()? head;
  WidgetBuilder? lead;
  final closed = Completer<bool>();

  @override
  Future<bool> show(
    BuildContext context, {
    required String title,
    required List<BlockWizardStep> steps,
    required Listenable changes,
    required String Function() startLabel,
    required Future<bool> Function() start,
    required bool Function() canCancel,
    String Function()? head,
    WidgetBuilder? lead,
  }) {
    this.steps = steps;
    this.head = head;
    this.lead = lead;
    return closed.future;
  }
}

Future<(MockPlanningSource, ProjectBoard)> _open(
  WidgetTester tester, {
  List<String>? modes,
  MockPlanningSource? stand,
}) async {
  final source = (stand ?? MockPlanningSource())..boards['demo'] = _board();
  if (modes != null) {
    final proposal = source.work.call('ProposeStoryWork', {'project': 'demo', 'story': 'ST1', 'to': 'Implementing'});
    source.work.proposals['ST1'] = {...proposal, 'modes': modes};
  }
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  return (source, board);
}

/// The agents a machine offers, listed only once [held] completes, as a window that is still asking.
class _HeldAgents extends FakeAgents {
  _HeldAgents(super.agents);

  final held = Completer<void>();

  @override
  Future<BlockAgents> on(PlannerSource source) async {
    await held.future;
    return BlockAgents(agents);
  }
}

/// Makes the proposal for ST1 offer [offered] for each repository's main, as a planner that names them does.
void _offer(MockPlanningSource source, List<Map<String, String>> offered) {
  final proposal = source.work.call('ProposeStoryWork', {'project': 'demo', 'story': 'ST1', 'to': 'Implementing'});
  source.work.proposals['ST1'] = {
    ...proposal,
    'repositories': [
      for (final repo in (proposal['repositories'] as List).cast<Map<String, dynamic>>())
        {
          ...repo,
          'main': {...(repo['main'] as Map<String, dynamic>), 'offered': offered},
        },
    ],
  };
}

/// A planner whose next proposal is refused for a blocker while an unrelated save moves the board's revision.
class _MovedWhileRefused extends MockPlanningSource {
  bool refuseNext = true;
  int asked = 0;

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async {
    asked++;
    if (!refuseNext) return super.proposeStoryWork(project, story, to, issues: issues);
    refuseNext = false;
    push(project, _board()..['revision'] = 'r2');
    await Future<void>.delayed(const Duration(milliseconds: 5));
    throw mockRefusal('org.fuin.porelo.Tasks1.WorkNotAllowed', {
      'from': 'Backlog',
      'to': to,
      'reason': 'AA1 waits on AA0. Work on it starts once that is done.',
    });
  }
}

const _stale = 'The board changed or is no longer live. Cancel and open Start work again.';

/// A start that closes only when [gate] completes, so the review that says how each task's start stands can be seen:
/// the dialog closes at once when the order was taken.
class _Held extends StoryWork {
  _Held(super.board, super.story, super.to, this.gate, {required super.agentChoices});

  final Future<void> gate;

  @override
  Future<bool> start() async {
    final started = await super.start();
    await gate;
    return started;
  }
}

StoryWork _work(ProjectBoard board, List<BlockAgent> agents) {
  final work = planningStoryWork(board, board.stories.single, 'Implementing', agents: FakeAgents(agents));
  addTearDown(work.dispose);
  return work;
}

Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
  await settle(tester);
}

Future<void> _next(WidgetTester tester) async {
  await tester.tap(find.byKey(const Key('story-work-next')));
  await settle(tester);
}

/// The text the frame's title shows, naming the step.
String _title(WidgetTester tester) =>
    tester.widget<Text>(find.descendant(of: find.byType(AlertDialog), matching: find.byType(Text)).first).data!;

String _problem(WidgetTester tester) => tester.widget<Text>(find.byKey(const Key('story-work-step-problem'))).data!;

bool _canGoOn(WidgetTester tester) =>
    tester.widget<FilledButton>(find.byKey(const Key('story-work-next'))).onPressed != null;

/// The step Who of a story with a task in `repo` and one in `repo2`.
Future<StoryWork> _whoOfTwo(
  WidgetTester tester, {
  List<BlockAgent> agents = const [
    BlockAgent('codex', choice: Text('codex'), efforts: ['low', 'high']),
  ],
}) async {
  final source = MockPlanningSource()..boards['demo'] = _twoRepositories();
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  final work = _work(board, agents);
  await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
  await _answered(tester);
  await _next(tester);
  expect(_title(tester), 'Start work — Who', reason: 'the Who step shows');
  return work;
}

/// Opens the block of [repository] on the step Who.
Future<void> _openRepository(WidgetTester tester, String repository) async {
  final open = find.byKey(Key('story-work-open $repository'));
  await tester.ensureVisible(open);
  await tester.tap(open);
  await settle(tester);
}

void main() {
  // Prevents work started from a story card with no keys certified for it, so its agents stop at their first key.
  testWidgets('Start work from a story card asks for the latest end where the window certifies keys', (tester) async {
    final (_, board) = await _open(tester);
    board.runs.keys = PlanKeys(FakeKeyCertifier(), machineOf: (_, _) => 'laptop');
    final wizards = _Wizards();
    late BuildContext context;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (each) {
            context = each;
            return const SizedBox.shrink();
          },
        ),
      ),
    );
    final shown = openPlanningStart(
      context,
      board,
      board.stories.single,
      board.states.firstWhere((state) => state.kind == 'WORKING'),
      press: null,
      agents: FakeAgents(),
      wizards: wizards,
      machines: const {},
      unavailableMachines: const [],
    );
    expect(wizards.steps.map((step) => step.title), contains('Limits'), reason: 'a release needs an end and a number');
    wizards.closed.complete(false);
    await shown;
    await _answered(tester);
  });

  // Harm: a repository whose task runs with another agent is folded away, so the person starts what they never read.
  testWidgets('Who names the setting most tasks have once and every repository that differs, seven of seven', (
    tester,
  ) async {
    final (source, board) = await _open(tester);
    board.runs.keys = PlanKeys(FakeKeyCertifier(), machineOf: (_, _) => 'laptop');
    final proposal = source.work.call('ProposeStoryWork', {'project': 'demo', 'story': 'ST1', 'to': 'Implementing'});
    final one = (proposal['repositories'] as List).first as Map<String, dynamic>;
    source.work.proposals['ST1'] = {
      ...proposal,
      'repositories': [
        for (var i = 0; i < 7; i++)
          {
            ...one,
            'repository': 'repo$i',
            'main': {...one['main'] as Map<String, dynamic>, 'model': 'model-$i'},
          },
      ],
    };
    final wizards = _Wizards();
    late BuildContext context;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (each) {
            context = each;
            return const SizedBox.shrink();
          },
        ),
      ),
    );
    final shown = openPlanningStart(
      context,
      board,
      board.stories.single,
      board.states.firstWhere((state) => state.kind == 'WORKING'),
      press: null,
      agents: FakeAgents(),
      wizards: wizards,
      machines: const {},
      unavailableMachines: const [],
    );
    await _answered(tester);
    final who = wizards.steps.firstWhere((step) => step.title == 'Who').summary();
    expect(who.first, 'codex · model-0 · effort high', reason: 'with a tie, the first one\'s');
    for (var i = 1; i < 7; i++) {
      expect(who, contains('Different: repo$i: codex · model-$i · effort high'), reason: 'nothing folds');
    }
    expect(wizards.head!(), 'ST1 — ${board.stories.single.title} · ${board.stories.single.state} to Implementing');
    expect(wizards.lead, isNotNull, reason: 'the box You release stands above the rows of the last page');
    wizards.closed.complete(false);
    await shown;
  });

  // Prevents a person from facing a list with one entry, or a step passed over while the proposal is not yet there.
  testWidgets('a single machine, working state and mode show as text and their steps wait for the proposal', (
    tester,
  ) async {
    final (_, board) = await _open(tester, modes: ['UNATTENDED']);
    final work = _work(board, const [BlockAgent('codex', choice: Text('codex'))]);
    final wizards = _Wizards();
    late BuildContext context;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (each) {
            context = each;
            return const SizedBox.shrink();
          },
        ),
      ),
    );
    unawaited(showStoryWork(context, work, wizards: wizards));
    expect(wizards.steps.map((step) => step.title), ['Where', 'How', 'Who', 'Reading'], reason: 'the steps');
    expect(wizards.steps.first.shown(), isTrue, reason: 'the first step is never passed over while it loads');
    expect(wizards.steps.first.check(), isNotNull, reason: 'nobody goes on before the proposal');
    await _answered(tester);
    expect(work.proposal, isNotNull, reason: 'the proposal was read: ${work.problem}');
    expect(wizards.steps[0].shown(), isFalse, reason: 'one machine and one working state leave nothing to choose');
    expect(wizards.steps[1].shown(), isFalse, reason: 'one mode leaves nothing to choose');
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: ListView(children: [for (final step in wizards.steps.take(2)) Builder(builder: step.panel)]),
        ),
      ),
    );
    await settle(tester);
    expect(find.byType(DropdownButton<ProjectBoard>), findsNothing, reason: 'no list of one machine');
    expect(find.byType(DropdownButton<String>), findsNothing, reason: 'no list of one working state');
    expect(find.byKey(const Key('story-work-mode UNATTENDED')), findsNothing, reason: 'no card of one mode');
    expect(find.textContaining('Runs on'), findsNothing, reason: 'one machine is no choice and is not shown');
    expect(find.text('Working state: Implementing'), findsOneWidget, reason: 'the working state is named');
    expect(find.byKey(const Key('story-work-mode-name')), findsOneWidget, reason: 'the mode is named');
    expect(wizards.steps[1].summary(), ['Unattended'], reason: 'the review names the mode');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: a task is said to be started when the planner has not got it going, or a wait is said as another, so the
  // person does not do what the planner waits for.
  for (final (name, answer, words) in <(String, Map<String, dynamic>, String)>[
    ('started', {'state': 'started', 'container': 'c-1', 'machine': 'laptop'}, 'Started in c-1 on laptop'),
    ('starting', {'state': 'starting'}, 'Starting'),
    ('waiting for the vault', {'state': 'waiting', 'waitsOn': 'vaultLocked'}, 'Waiting: the Porelo-Vault is locked'),
    (
      'waiting for memory',
      {'state': 'waiting', 'waitsOn': 'memoryShort'},
      'Waiting: too little of your memory on the host is free; the planner tries again by itself',
    ),
    (
      'waiting for the hold on starts',
      {'state': 'waiting', 'waitsOn': 'startsHeld'},
      'Waiting: Porelo holds the starts on this machine',
    ),
    ('waiting for a key', {'state': 'waiting', 'waitsOn': 'noCertifiedKey'}, 'Waiting for your release'),
    (
      'waiting for a release',
      {'state': 'waiting', 'waitsOn': 'notReleased'},
      'Waiting: its repository is not released',
    ),
    (
      'waiting for functions',
      {
        'state': 'waiting',
        'waitsOn': 'functionNotOffered',
        'functions': ['Gate', 'Machine'],
      },
      'Waiting: this machine\'s Porelo does not offer Gate, Machine',
    ),
  ]) {
    testWidgets('a start that is $name is said in the words of its state under its task', (tester) async {
      // Tall enough that the review lists every task, which the list builds only as far as it is shown.
      tester.view
        ..physicalSize = const Size(1000, 3000)
        ..devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final (_, board) = await _open(tester, stand: AnsweringSource(answer: (offer, index) => answer));
      final gate = Completer<void>();
      final work = _Held(
        board,
        board.stories.single,
        'Implementing',
        gate.future,
        agentChoices: FakeAgents(const [BlockAgent('codex', choice: Text('codex'))]),
      );
      addTearDown(work.dispose);
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
      await _answered(tester);
      await nextUntil(tester, find.byKey(const Key('story-work-start')));
      await tester.tap(find.byKey(const Key('story-work-start')));
      await _answered(tester);

      expect(work.tasks, isNotEmpty, reason: 'the order was taken');
      final texts = tester.widgetList<Text>(find.byType(Text)).map((text) => text.data).toList();
      for (final task in work.tasks) {
        expect(
          find.byKey(Key('story-work-task-start ${task.order.offer}')),
          findsOneWidget,
          reason: 'the start of ${task.order.offer} stands in the review, which shows $texts',
        );
        expect(
          tester.widget<Text>(find.byKey(Key('story-work-task-start ${task.order.offer}'))).data,
          words,
          reason: 'the planner\'s start, in words',
        );
      }
      gate.complete();
      await tester.pumpWidget(const SizedBox.shrink());
    });
  }

  // Harm: a story sent back from Review is reworked with nothing that says what to fix, or the person's findings
  // never reach the planner.
  testWidgets('a rework of a reviewed story asks for the findings first, starts nothing without them and sends them', (
    tester,
  ) async {
    final source = _Kept()..boards['demo'] = _reviewed();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    addTearDown(() async {
      board.dispose();
      await tester.runAsync(source.end);
    });
    final work = planningStoryWork(
      board,
      board.stories.single,
      'Reworking',
      agents: FakeAgents(const [BlockAgent('codex', choice: Text('codex'))]),
    );
    addTearDown(work.dispose);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    expect(work.proposal, isNotNull, reason: 'the proposal was read: ${work.problem}');
    expect(work.needsFindings, isTrue, reason: 'a rework from Review works from the person\'s findings');
    expect(_title(tester), 'Start work — Findings', reason: 'the findings are asked first');
    expect(find.byKey(const Key('story-work-findings')), findsOneWidget, reason: 'the field is shown');
    expect(_canGoOn(tester), isFalse, reason: 'blank findings let nobody go on');
    expect(work.canStart, isFalse, reason: 'nothing starts without findings');

    await tester.enterText(find.byKey(const Key('story-work-findings')), '  The total is off by one.\n');
    await settle(tester);
    expect(_canGoOn(tester), isTrue, reason: 'findings given');
    await nextUntil(tester, find.byKey(const Key('story-work-start')));
    await tester.tap(find.byKey(const Key('story-work-start')));
    await _answered(tester);

    expect(source.sent, hasLength(1), reason: 'one start was sent');
    expect(source.sent.single.findings, 'The total is off by one.', reason: 'the findings as written');
    expect(source.sent.single.toJson()['findings'], 'The total is off by one.', reason: 'on the wire');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: findings asked and sent for a start whose proposal takes no issue from outside its reading, which the planner
  // refuses.
  testWidgets('a proposal that leaves the reviewed issue out asks for no findings and sends none', (tester) async {
    final board0 = _reviewed();
    final story = (board0['stories'] as List).single as Map<String, dynamic>;
    final first = (story['issues'] as List).single as Map<String, dynamic>;
    story['issues'] = [
      first,
      {...first, 'id': 'AA2', 'state': 'Reading', 'title': 'Issue AA2', 'link': 'https://example.org/issues/AA2'},
    ];
    final source = _WithoutReviewed()..boards['demo'] = board0;
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    addTearDown(() async {
      board.dispose();
      await tester.runAsync(source.end);
    });
    final work = planningStoryWork(
      board,
      board.stories.single,
      'Reworking',
      agents: FakeAgents(const [BlockAgent('codex', choice: Text('codex'))]),
    );
    addTearDown(work.dispose);
    expect(work.needsFindings, isTrue, reason: 'before the proposal, the issue in Review asks for findings');
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    expect(work.proposal, isNotNull, reason: 'the proposal was read: ${work.problem}');
    expect(work.needsFindings, isFalse, reason: 'the proposal takes AA2 alone, which stands in its reading');
    expect(find.byKey(const Key('story-work-findings')), findsNothing, reason: 'the Findings step is passed over');
    expect(_title(tester), isNot('Start work — Findings'));
    await nextUntil(tester, find.byKey(const Key('story-work-start')));
    expect(find.text('Findings'), findsNothing, reason: 'the review names no findings');
    await tester.tap(find.byKey(const Key('story-work-start')));
    await _answered(tester);
    expect(source.sent, hasLength(1), reason: 'one start was sent');
    expect(source.sent.single.findings, isNull, reason: 'no findings are sent');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: a start the planner refused for findings it needs leaves the person on the review, with no field to give them.
  testWidgets('a start refused for findings it needs goes back to the Findings step with the planner\'s words', (
    tester,
  ) async {
    final source = _NeedsFindings()..boards['demo'] = _reviewed();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    addTearDown(() async {
      board.dispose();
      await tester.runAsync(source.end);
    });
    final work = planningStoryWork(
      board,
      board.stories.single,
      'Reworking',
      agents: FakeAgents(const [BlockAgent('codex', choice: Text('codex'))]),
    );
    addTearDown(work.dispose);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    await tester.enterText(find.byKey(const Key('story-work-findings')), 'The total is off by one.');
    await settle(tester);
    await nextUntil(tester, find.byKey(const Key('story-work-start')));
    await tester.tap(find.byKey(const Key('story-work-start')));
    await _answered(tester);
    expect(source.sent, hasLength(1), reason: 'the start was sent');
    expect(_title(tester), 'Start work — Findings', reason: 'the form goes back to the findings');
    expect(
      find.textContaining('needs the person\'s findings'),
      findsWidgets,
      reason: 'the planner\'s words are shown on the step',
    );
    expect(work.canStart, isFalse, reason: 'the same findings are not sent again unchanged');
    await tester.enterText(find.byKey(const Key('story-work-findings')), 'The total is off by one on the last page.');
    await settle(tester);
    expect(work.findingsProblem, isNull, reason: 'changed findings may be sent again');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: a start that is no rework sends findings the planner refuses.
  testWidgets('a start that is no rework asks for no findings and sends none', (tester) async {
    final (_, board) = await _open(tester);
    final work = _work(board, const [BlockAgent('codex', choice: Text('codex'))]);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    expect(work.needsFindings, isFalse, reason: 'Implementing from Backlog takes no findings');
    expect(find.byKey(const Key('story-work-findings')), findsNothing, reason: 'no field');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: a Start refused for its blockers reads as a board that changed, and Retry can never ask again, so the person
  // cannot tell why the work does not start nor start it once the blocker is done.
  testWidgets(
    'a refused proposal while the board moves shows the refusal alone and Retry asks on the board as it stands',
    (tester) async {
      final source = _MovedWhileRefused()..boards['demo'] = _board();
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      addTearDown(() async {
        board.dispose();
        await tester.runAsync(source.end);
      });
      final work = _work(board, const [BlockAgent('codex', choice: Text('codex'))]);
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
      await _answered(tester);
      expect(board.snapshot?.revision, 'r2', reason: 'the board moved while the proposal was asked');
      expect(work.problem, contains('AA1 waits on AA0'), reason: 'the refusal');
      expect(_problem(tester), work.problem, reason: 'the step names the refusal');
      expect(find.text(_stale), findsNothing, reason: 'a refused proposal has nothing to go stale');

      await tester.tap(find.byKey(const Key('story-work-retry')));
      await _answered(tester);
      expect(source.asked, 2, reason: 'Retry asked again');
      expect(work.problem, isNull, reason: 'the new answer stands: ${work.problem}');
      expect(work.proposal, isNotNull, reason: 'proposed on the board as it stands');
      expect(work.proposal!.revision, 'r2', reason: 'on the moved board');
      expect(work.current, isTrue, reason: 'the proposal is current');
      expect(work.canStart, isTrue, reason: 'the person can start it');
      await tester.pumpWidget(const SizedBox.shrink());
    },
  );

  // Harm: work starts on a proposal the board has moved past without the person seeing that it went stale.
  testWidgets('a proposal given and then passed by the board still says the board changed', (tester) async {
    final (source, board) = await _open(tester);
    final work = _work(board, const [BlockAgent('codex', choice: Text('codex'))]);
    final wizards = _Wizards();
    late BuildContext context;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (each) {
            context = each;
            return const SizedBox.shrink();
          },
        ),
      ),
    );
    unawaited(showStoryWork(context, work, wizards: wizards));
    await _answered(tester);
    expect(work.proposal, isNotNull, reason: 'the proposal was read: ${work.problem}');
    expect(wizards.steps.first.check(), isNull, reason: 'a current proposal lets the person go on');
    source.push('demo', _board()..['revision'] = 'r2');
    await _answered(tester);
    expect(wizards.steps.first.check(), _stale, reason: 'the stale proposal stops the person, saying why');
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: Builder(builder: wizards.steps.first.panel)),
      ),
    );
    await settle(tester);
    expect(find.text(_stale), findsOneWidget, reason: 'the step says the board changed');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: one agent whose adapter is too old for the machine closes Start work for every other agent.
  testWidgets('an agent that cannot be used is named with why, not offered, and the person goes on', (tester) async {
    final (_, board) = await _open(tester);
    final agents = FakeAgents(const [BlockAgent('codex', choice: Text('codex'))])
      ..failures = {'claude': 'Agent 7.0 in the older form; this Porelo serves Agent 8.0 to 8.2.'};
    final work = planningStoryWork(board, board.stories.single, 'Implementing', agents: agents);
    addTearDown(work.dispose);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    expect(_canGoOn(tester), isTrue, reason: 'the first page lets the person go on');
    await _next(tester);
    expect(_title(tester), 'Start work — Who');
    expect(find.textContaining('claude cannot be used: Agent 7.0 in the older form'), findsOneWidget);
    await tester.tap(find.byKey(const Key('story-work-open repo')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('story-work-main-agent repo')));
    await settle(tester);
    expect(find.text('codex'), findsWidgets, reason: 'the agent that can be used is offered');
    expect(find.text('claude'), findsNothing, reason: 'the one that cannot is not');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: the agent the rule proposes stays in the choice though it cannot be used, and a start with it is refused.
  testWidgets('a proposed agent that cannot be used is not offered beside the one chosen', (tester) async {
    final (source, board) = await _open(tester);
    _offer(source, const [
      {'agent': 'codex', 'model': 'proposed-model'},
      {'agent': 'claude', 'model': 'claude-model'},
    ]);
    const proposed = 'codex';
    const other = 'claude';
    final agents = FakeAgents(const [BlockAgent(other, choice: Text(other))])..failures = {proposed: 'Too old.'};
    final work = planningStoryWork(board, board.stories.single, 'Implementing', agents: agents);
    addTearDown(work.dispose);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    await _next(tester);
    await tester.tap(find.byKey(const Key('story-work-open repo')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('story-work-main-agent repo')));
    await settle(tester);
    expect(find.text(other), findsWidgets);
    expect(find.text(proposed), findsNothing, reason: 'the proposed one cannot be used');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: a proposal with a problem of its own that the board then passes names only one of the two, so the person
  // either starts on a stale proposal or never learns what was wrong with it.
  testWidgets('a proposal with a problem that the board then passed names the problem first, then the stale line', (
    tester,
  ) async {
    final (source, board) = await _open(tester);
    final agents = FakeAgents(const [])..failures = {'claude': 'Its models could not be read.'};
    final work = planningStoryWork(board, board.stories.single, 'Implementing', agents: agents);
    addTearDown(work.dispose);
    final wizards = _Wizards();
    late BuildContext context;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (each) {
            context = each;
            return const SizedBox.shrink();
          },
        ),
      ),
    );
    unawaited(showStoryWork(context, work, wizards: wizards));
    await _answered(tester);
    expect(work.proposal, isNotNull, reason: 'the proposal was read');
    final problem = work.problem!;
    expect(problem, contains('claude'), reason: 'the agent that could not be read');
    expect(wizards.steps.first.check(), problem, reason: 'a current proposal names its problem alone');
    source.push('demo', _board()..['revision'] = 'r2');
    await _answered(tester);
    expect(work.current, isFalse, reason: 'the board moved past the proposal');
    expect(wizards.steps.first.check(), '$problem\n$_stale', reason: 'the problem first, then the stale line');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Prevents a second machine or working state from being out of the person's reach once one choice stands as text.
  testWidgets('two machines and two working states are labeled lists the person chooses from', (tester) async {
    final (_, board) = await _open(tester);
    final data = _board();
    (data['states'] as List).insert(2, {'name': 'Reviewing', 'kind': 'WORKING'});
    ((data['phases'] as List).single as Map)['states'] = ['Backlog', 'Implementing', 'Reviewing', 'Finished'];
    final second = MockPlanningSource()..boards['demo'] = data;
    final other = ProjectBoard(second, 'demo')..runs.planner = second;
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    addTearDown(() async {
      other.dispose();
      await tester.runAsync(second.end);
    });
    final work = planningStoryWork(
      board,
      board.stories.single,
      'Implementing',
      machines: {board: 'first machine', other: 'second machine'},
      agents: FakeAgents(const [BlockAgent('codex', choice: Text('codex'))]),
    );
    addTearDown(work.dispose);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    expect(_title(tester), 'Start work — Where', reason: 'a choice of machine is a step');
    expect(find.text('Runs on'), findsOneWidget, reason: 'the machine list is labeled');

    await tester.tap(find.byKey(const Key('story-work-machine')));
    await settle(tester);
    await tester.tap(find.text('second machine').last);
    await _answered(tester);
    expect(identical(work.board, other), isTrue, reason: 'the second machine can be chosen');
    expect(find.text('Working state'), findsOneWidget, reason: 'the list of two working states is labeled');

    await tester.tap(find.byKey(const Key('story-work-target')));
    await settle(tester);
    await tester.tap(find.text('Reviewing').last);
    await _answered(tester);
    expect(work.to, 'Reviewing', reason: 'the second working state can be chosen');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Prevents a task from starting with a model or effort proposed for another agent than the one chosen.
  testWidgets('choosing another agent starts its model and effort again from the proposal', (tester) async {
    final (_, board) = await _open(tester);
    final work = _work(board, const [
      BlockAgent('codex', choice: Text('codex'), efforts: ['low', 'high']),
      BlockAgent('other-agent', choice: Text('other-agent'), efforts: ['low']),
      BlockAgent('third-agent', choice: Text('third-agent')),
    ]);
    await tester.runAsync(work.load);
    expect(work.repositories['repo']!.effort, 'high', reason: 'the proposed agent lists the proposed effort');

    work.chooseMain('repo', model: 'typed-model', effort: 'low');
    work.chooseMain('repo', agent: 'other-agent');
    expect(work.repositories['repo']!.model, '', reason: 'a model proposed for another agent is not kept');
    expect(work.repositories['repo']!.effort, isNull, reason: 'an effort the agent does not list is dropped');
    work.chooseMain('repo', agent: 'third-agent');
    expect(work.repositories['repo']!.effort, 'high', reason: 'an agent whose efforts are unknown keeps the proposal');
    work.chooseMain('repo', agent: 'codex');
    expect(work.repositories['repo']!.model, 'proposed-model', reason: 'the proposed agent gets the proposed model');
    expect(work.repositories['repo']!.effort, 'high', reason: 'and the proposed effort');
  });

  // Prevents a task started with an agent that cannot work on that machine, preselected for the person.
  testWidgets('an offered agent ready there is preselected with its model and the one passed over is named', (
    tester,
  ) async {
    final (source, board) = await _open(tester);
    _offer(source, const [
      {'agent': 'codex', 'model': 'proposed-model'},
      {'agent': 'claude', 'model': 'claude-model'},
    ]);
    final work = _work(board, const [
      BlockAgent('codex', choice: Text('codex'), unready: 'Not signed in here.'),
      BlockAgent('claude', choice: Text('claude')),
    ]);
    await tester.runAsync(work.load);
    final main = work.repositories['repo']!;
    expect((main.agent, main.model), ('claude', 'claude-model'), reason: 'the first offered agent ready there');
    expect(
      work.passedOver['repo'],
      allOf(contains('codex'), contains('Not signed in here.')),
      reason: 'codex is named as passed over, with the window\'s reason',
    );
    work.chooseMode('AGENT');
    expect(await tester.runAsync(work.start), isTrue, reason: 'the preselection starts as it stands');
    final request = source.work.calls.where((call) => call.$1 == 'StartStoryWork').single.$2;
    final sent = ((request['repositories'] as List).single as Map<String, dynamic>)['main'] as Map<String, dynamic>;
    expect((sent['agent'], sent['model']), ('claude', 'claude-model'), reason: 'the start names the agent ready there');
  });

  // Prevents a task started with an agent that cannot work on that machine, preselected for the person.
  testWidgets('with no offered agent ready there none is preselected and the words say so', (tester) async {
    final (source, board) = await _open(tester);
    _offer(source, const [
      {'agent': 'codex', 'model': 'proposed-model'},
      {'agent': 'claude', 'model': 'claude-model'},
    ]);
    final work = _work(board, const [
      BlockAgent('codex', choice: Text('codex'), unready: 'Not signed in here.'),
      BlockAgent('claude', choice: Text('claude'), unready: 'Not installed here.'),
    ]);
    await tester.runAsync(work.load);
    expect(work.repositories['repo']!.agent, isEmpty, reason: 'no agent is preselected');
    expect(
      work.passedOver['repo'],
      allOf(contains('none is preselected'), contains('Not signed in here.'), contains('Not installed here.')),
      reason: 'the words say none is ready, and why for each',
    );
    expect(work.canStart, isFalse, reason: 'nothing starts until the person chooses');
  });

  // Prevents the preselection from overriding an agent the person chose themselves.
  testWidgets('a person\'s own choice of an agent not ready there stays theirs', (tester) async {
    final (source, board) = await _open(tester);
    _offer(source, const [
      {'agent': 'codex', 'model': 'proposed-model'},
      {'agent': 'claude', 'model': 'claude-model'},
    ]);
    final work = _work(board, const [
      BlockAgent('codex', choice: Text('codex'), unready: 'Not signed in here.'),
      BlockAgent('claude', choice: Text('claude')),
    ]);
    await tester.runAsync(work.load);
    work.chooseMain('repo', agent: 'codex');
    work.chooseMode('AGENT');
    final main = work.repositories['repo']!;
    expect(
      (main.agent, main.model),
      ('codex', 'proposed-model'),
      reason: 'the person\'s choice, with its offered model',
    );
    expect(work.whoProblem, contains('Not signed in here.'), reason: 'the window\'s reason still stands under it');
    work.chooseMain('repo', agent: 'claude');
    final back = work.repositories['repo']!;
    expect(
      (back.agent, back.model),
      ('claude', 'claude-model'),
      reason: 'another offered agent gets its offered model',
    );
  });

  // Prevents the person from seeing, and going on with, an agent that cannot work there as the one preselected.
  testWidgets('the agent picker shows the preselected agent once the window has listed its agents', (tester) async {
    final (source, board) = await _open(tester, modes: ['UNATTENDED']);
    _offer(source, const [
      {'agent': 'codex', 'model': 'proposed-model'},
      {'agent': 'claude', 'model': 'claude-model'},
    ]);
    final agents = _HeldAgents(const [
      BlockAgent('codex', choice: Text('codex'), unready: 'Not signed in here.'),
      BlockAgent('claude', choice: Text('claude')),
    ]);
    final work = planningStoryWork(board, board.stories.single, 'Implementing', agents: agents);
    addTearDown(work.dispose);
    final wizards = _Wizards();
    late BuildContext context;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (each) {
            context = each;
            return const SizedBox.shrink();
          },
        ),
      ),
    );
    unawaited(showStoryWork(context, work, wizards: wizards));
    await _answered(tester);
    expect(work.busy, isTrue, reason: 'the window has not listed its agents yet');
    final who = wizards.steps[2];
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: ListenableBuilder(
            listenable: work,
            builder: (context, _) => ListView(children: [Builder(builder: who.panel)]),
          ),
        ),
      ),
    );
    await settle(tester);
    final early = find.descendant(
      of: find.byKey(const Key('story-work-main-agent repo')),
      matching: find.byType(DropdownButton<String>),
    );
    expect(
      early.evaluate().map((each) => (each.widget as DropdownButton<String>).value),
      isNot(contains('codex')),
      reason: 'while the window still lists its agents, the agent it may pass over is not shown as the choice',
    );
    agents.held.complete();
    await _answered(tester);
    expect(work.repositories['repo']!.agent, 'claude', reason: 'claude is preselected');
    await _openRepository(tester, 'repo');
    final picker = tester.widget<DropdownButton<String>>(
      find.descendant(
        of: find.byKey(const Key('story-work-main-agent repo')),
        matching: find.byType(DropdownButton<String>),
      ),
    );
    expect(picker.value, 'claude', reason: 'the picker shows the agent preselected, not the one passed over');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Prevents an older planner's proposal, without the offered agents, from losing its agent or being refused.
  testWidgets('a proposal without offered agents keeps its agent as before', (tester) async {
    final (_, board) = await _open(tester);
    final work = _work(board, const [
      BlockAgent('codex', choice: Text('codex'), unready: 'Not signed in here.'),
      BlockAgent('claude', choice: Text('claude')),
    ]);
    await tester.runAsync(work.load);
    expect(work.problem, isNull, reason: 'the proposal is read');
    expect(work.repositories['repo']!.agent, 'codex', reason: 'the proposal\'s agent stays preselected');
    expect(work.passedOver, isEmpty, reason: 'nothing is said to be passed over');
  });

  // Harm: a person starts a story's building and is not told which issues stay behind, or why, so a blocked issue
  // looks forgotten; or a held list that repeats an issue stops the Who step drawing.
  testWidgets('the Who step lists each issue a blocker holds back, with its blocker, and none when none is held', (
    tester,
  ) async {
    final (source, board) = await _open(tester);
    final proposal = source.work.call('ProposeStoryWork', {'project': 'demo', 'story': 'ST1', 'to': 'Implementing'});
    source.work.proposals['ST1'] = {
      ...proposal,
      'held': [
        {'issue': 'AA2', 'reason': 'AA2 waits on AA1. Work on it starts once that is done.'},
        {'issue': 'AA2', 'reason': 'again'},
      ],
    };
    final work = _work(board, const [BlockAgent('codex', choice: Text('codex'))]);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    await nextUntil(tester, find.byKey(const Key('story-work-held')));
    expect(
      tester.widget<Text>(find.byKey(const Key('story-work-held AA2'))).data,
      'AA2: AA2 waits on AA1. Work on it starts once that is done.',
      reason: 'the held issue is named with what it waits on',
    );
    expect(
      find.byWidgetPredicate(
        (widget) =>
            widget.key is ValueKey<String> && (widget.key! as ValueKey<String>).value.startsWith('story-work-held '),
      ),
      findsOneWidget,
      reason: 'an issue named twice is listed once, and an entry without an issue not at all',
    );
    await tester.pumpWidget(const SizedBox.shrink());

    source.work.proposals['ST1'] = proposal;
    final plain = _work(board, const [BlockAgent('codex', choice: Text('codex'))]);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(plain))));
    await _answered(tester);
    await nextUntil(tester, find.byKey(const Key('story-work-coordinator')));
    expect(find.byKey(const Key('story-work-held')), findsNothing, reason: 'nothing held, no part');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Prevents the Who step from failing to draw when two of its tasks name the same agent.
  testWidgets('the Who step draws two repositories\' tasks on the same agent', (tester) async {
    final source = MockPlanningSource()..boards['demo'] = _twoRepositories();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    addTearDown(() async {
      board.dispose();
      await tester.runAsync(source.end);
    });
    final work = _work(board, const [
      BlockAgent('codex', choice: Text('codex'), efforts: ['low', 'high']),
    ]);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    expect(work.proposal!.repositories, hasLength(2), reason: 'both repositories get a task');
    work.chooseMain('repo', agent: 'codex', model: 'a-model');
    work.chooseMain('repo2', agent: 'codex', model: 'a-model');
    await _next(tester);
    expect(tester.takeException(), isNull, reason: 'the step draws both effort choices');
    expect(_title(tester), 'Start work — Who', reason: 'the Who step shows');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: a person sees that the step cannot go on, but not which of many repositories is the reason, since its block is
  // closed.
  testWidgets('a closed block says the problem of its repository alone', (tester) async {
    final work = await _whoOfTwo(tester);
    work.chooseMain('repo2', model: '');
    await settle(tester);
    expect(find.byKey(const Key('story-work-main-model repo2')), findsNothing, reason: 'the block is closed');
    expect(
      find.descendant(
        of: find.byKey(const Key('story-work-problem repo2')),
        matching: find.text('Choose a model for repo2.'),
      ),
      findsOneWidget,
      reason: 'its problem stands in its block',
    );
    expect(find.byKey(const Key('story-work-problem repo')), findsNothing, reason: 'the other block has none');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: a person who goes back to the step has to find and open again the repository they were working on.
  // Harm: the agent chosen is not to be read, as what the window knows of its sign-in fills the field.
  testWidgets('the closed Agent field shows the name alone, and its open list what the window says of each', (
    tester,
  ) async {
    await _whoOfTwo(
      tester,
      agents: const [
        BlockAgent('codex', choice: Text('codex, signed in there')),
        BlockAgent('claude', choice: Text('claude, signed in there')),
      ],
    );
    Future<void> named(String what) async {
      final field = find.byKey(Key('story-work-main-agent $what'));
      expect(field, findsOneWidget);
      final chosen = tester
          .widget<DropdownButton<String>>(find.descendant(of: field, matching: find.byType(DropdownButton<String>)))
          .value!;
      expect(
        find.descendant(of: field, matching: find.text(chosen)),
        findsOneWidget,
        reason: what,
      );
      expect(find.descendant(of: field, matching: find.textContaining('signed in')).hitTestable(), findsNothing);
      await tester.tap(field);
      await settle(tester);
      expect(find.text('$chosen, signed in there').hitTestable(), findsOneWidget, reason: 'the open list says it');
      await tester.tap(find.text('$chosen, signed in there').last);
      await settle(tester);
    }

    await _openRepository(tester, 'repo');
    await named('repo');
    await tester.tap(find.byKey(const Key('story-work-all')));
    await settle(tester);
    await named('all');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Harm: work and its cost go to an agent the person did not choose, or an open block shows another one than is sent.
  testWidgets('Set all to… sends its agent, model and effort for every repository, and Cancel changes nothing', (
    tester,
  ) async {
    final work = await _whoOfTwo(
      tester,
      agents: const [
        BlockAgent('codex', choice: Text('codex')),
        BlockAgent('claude', choice: Text('claude')),
        BlockAgent('pi', choice: Text('pi'), unready: 'it is not installed'),
      ],
    );
    List<(String, String, String?)> chosen() => [
      for (final main in work.repositories.values) (main.agent, main.model, main.effort),
    ];
    Future<void> setAll({required String agent, String? model, String? effort}) async {
      await tester.tap(find.byKey(const Key('story-work-all')));
      await settle(tester);
      await tester.tap(find.byKey(const Key('story-work-main-agent all')));
      await settle(tester);
      await tester.tap(find.text(agent).last);
      await settle(tester);
      if (model != null) await tester.enterText(find.byKey(const Key('story-work-main-model all')), model);
      if (effort != null) await tester.enterText(find.byKey(const Key('story-work-main-effort all')), effort);
      await settle(tester);
    }

    final before = chosen();
    await setAll(agent: 'claude', model: 'claude-model', effort: 'low');
    await tester.tap(find.byKey(const Key('set-all-cancel')));
    await settle(tester);
    expect(chosen(), before, reason: 'Cancel changes nothing');

    await setAll(agent: 'pi', model: 'pi-model');
    expect(
      tester.widget<FilledButton>(find.byKey(const Key('set-all-apply'))).onPressed,
      isNull,
      reason: 'an agent that cannot work there is not applied',
    );
    expect(find.text('pi cannot work there: it is not installed'), findsOneWidget);
    await tester.tap(find.byKey(const Key('set-all-cancel')));
    await settle(tester);

    await _openRepository(tester, 'repo2');
    await setAll(agent: 'codex', model: 'all-model', effort: 'low');
    await tester.tap(find.byKey(const Key('set-all-apply')));
    await settle(tester);
    expect(chosen(), [('codex', 'all-model', 'low'), ('codex', 'all-model', 'low')]);
    expect(
      find.descendant(of: find.byKey(const Key('story-work-main-effort repo2')), matching: find.text('low')),
      findsOneWidget,
      reason: 'the open block shows what is sent',
    );
    work.chooseMain('repo2', model: 'own-model');
    expect(await tester.runAsync(work.start), isTrue);
    final source = work.backend as MockPlanningSource;
    final sent = source.work.calls.where((call) => call.$1 == 'StartStoryWork').single.$2;
    expect(
      [
        for (final repo in (sent['repositories'] as List).cast<Map<String, dynamic>>())
          if (repo['main'] case final Map<String, dynamic> main) (main['agent'], main['model'], main['effort']),
      ],
      [('codex', 'all-model', 'low'), ('codex', 'own-model', 'low')],
      reason: 'every repository starts with it, and one changed afterwards keeps its own',
    );
  });

  testWidgets('a block opened stays open when the person goes on and comes back', (tester) async {
    await _whoOfTwo(tester);
    await _openRepository(tester, 'repo2');
    expect(find.byKey(const Key('story-work-main-agent repo2')), findsOneWidget, reason: 'its fields show');
    expect(find.byKey(const Key('story-work-main-agent repo')), findsNothing, reason: 'the other stays closed');
    await _next(tester);
    await tester.tap(find.byKey(const Key('story-work-back')));
    await settle(tester);
    expect(find.byKey(const Key('story-work-main-agent repo2')), findsOneWidget, reason: 'still open');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Prevents a task from starting with another model than the one the person chose or typed.
  testWidgets('a model chosen from the agent\'s list or typed reaches the start', (tester) async {
    final (source, board) = await _open(tester);
    final work = _work(board, const [
      BlockAgent(
        'codex',
        choice: Text('codex'),
        models: [
          BlockModel('model-one', label: 'Model one'),
          BlockModel('proposed-model'),
        ],
      ),
    ]);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    expect(_title(tester), 'Start work — How', reason: 'the first step had nothing to choose');
    await _next(tester);

    await _openRepository(tester, 'repo');
    await tester.tap(find.byKey(const Key('story-work-main-models repo')));
    await settle(tester);
    expect(find.text('proposed-model (proposed)'), findsOneWidget, reason: 'the proposed model is marked');
    await tester.tap(find.text('Model one'));
    await settle(tester);
    expect(work.repositories['repo']!.model, 'model-one', reason: 'the list fills the model');
    expect(
      tester
          .widget<EditableText>(
            find.descendant(
              of: find.byKey(const Key('story-work-main-model repo')),
              matching: find.byType(EditableText),
            ),
          )
          .controller
          .text,
      'model-one',
      reason: 'the field shows the model chosen',
    );
    await tester.enterText(find.byKey(const Key('story-work-main-model repo')), ' typed-model ');
    await _next(tester);
    await _next(tester);
    expect(find.text('codex · typed-model · effort high'), findsOneWidget, reason: 'the review names it');
    await tester.tap(find.byKey(const Key('story-work-start')));
    await _answered(tester);

    final sent = source.work.calls.where((call) => call.$1 == 'StartStoryWork').single.$2;
    final main = ((sent['repositories'] as List).single as Map)['main'] as Map;
    expect(main['model'], 'typed-model', reason: 'the typed model, as one trimmed line, reaches the start');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Prevents a start Porelo refuses: an agent that takes no model is never asked or sent one.
  testWidgets('an agent the planner names as taking no model is asked none and started with none', (tester) async {
    final (source, board) = await _open(tester);
    final proposal = source.work.call('ProposeStoryWork', {'project': 'demo', 'story': 'ST1', 'to': 'Implementing'});
    source.work.proposals['ST1'] = {
      ...proposal,
      'noModel': ['codex'],
    };
    final work = _work(board, const [BlockAgent('codex', choice: Text('codex'))]);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    await _next(tester);
    expect(_title(tester), 'Start work — Who');
    await _openRepository(tester, 'repo');
    expect(find.text('codex takes no model.'), findsWidgets, reason: 'the step says it takes none');
    expect(
      find.descendant(of: find.byKey(const Key('story-work-main-model repo')), matching: find.byType(EditableText)),
      findsNothing,
      reason: 'no model is asked',
    );
    expect(work.whoProblem, isNull, reason: 'no model is no problem for it');
    await _next(tester);
    await _next(tester);
    expect(find.text('codex · no model · effort high'), findsOneWidget, reason: 'the review says none');
    await tester.tap(find.byKey(const Key('story-work-start')));
    await _answered(tester);

    final sent = source.work.calls.where((call) => call.$1 == 'StartStoryWork').single.$2;
    final repo = (sent['repositories'] as List).single as Map;
    expect(
      (repo['main'] as Map)['model'],
      'proposed-model',
      reason: 'the rule\'s model is sent, so the planner\'s check of the order holds; its Start drops it',
    );
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Prevents a task from starting with no model, or on an agent that cannot work on that machine.
  testWidgets('the Who step refuses an empty model and an agent that cannot work there', (tester) async {
    final (_, board) = await _open(tester);
    final work = _work(board, const [
      BlockAgent('codex', choice: Text('codex')),
      BlockAgent('broken', choice: Text('broken'), unready: 'Not signed in.'),
    ]);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    await _next(tester);
    expect(_title(tester), 'Start work — Who');
    expect(_canGoOn(tester), isTrue, reason: 'the proposal goes on');

    await _openRepository(tester, 'repo');
    await tester.enterText(find.byKey(const Key('story-work-main-model repo')), '  ');
    await settle(tester);
    expect(_canGoOn(tester), isFalse, reason: 'an empty model does not go on');
    expect(_problem(tester), contains('Choose a model'), reason: 'the step says why');

    await tester.tap(find.byKey(const Key('story-work-main-agent repo')));
    await settle(tester);
    expect(find.text('Cannot work there: Not signed in.').hitTestable(), findsOneWidget, reason: 'the list says why');
    await tester.tap(find.text('broken').hitTestable().last);
    await settle(tester);
    await tester.enterText(find.byKey(const Key('story-work-main-model repo')), 'a-model');
    await settle(tester);
    expect(_canGoOn(tester), isFalse, reason: 'an agent that cannot work there does not go on');
    expect(_problem(tester), contains('Not signed in.'), reason: 'the step says why in the window\'s words');
    expect(work.canStart, isFalse, reason: 'nor can it start');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  // Prevents a start the person did not see in full.
  testWidgets('the review lists every choice, and a comment written later is in it', (tester) async {
    final (source, board) = await _open(tester);
    final work = _work(board, const [BlockAgent('codex', choice: Text('codex'))]);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _answered(tester);
    await _next(tester);
    await _next(tester);
    await _next(tester);
    expect(_title(tester), 'Start work — Review');
    for (final line in [
      'Unattended',
      'codex · proposed-model · effort high',
      'At most 2 rounds · no comment',
      'With the project coordinator',
    ]) {
      expect(find.text(line), findsOneWidget, reason: 'the review lists $line');
    }
    expect(
      find.textContaining(RegExp(r'^Runs on .+ · working state Implementing$')),
      findsOneWidget,
      reason: 'Where always names the machine, also when there is only one',
    );
    expect(find.byKey(const Key('story-work-change 0')), findsNothing, reason: 'nothing to change where');

    await tester.tap(find.byKey(const Key('story-work-change 2')));
    await settle(tester);
    expect(_title(tester), 'Start work — Who');
    await _next(tester);
    expect(_title(tester), 'Start work — Reading', reason: 'the change goes through the later steps again');
    expect(_canGoOn(tester), isTrue, reason: 'a comment is the person\'s to give');
    await tester.enterText(find.byKey(const Key('story-work-comment')), 'Built by hand.');
    await settle(tester);
    await _next(tester);
    expect(
      find.text('At most 2 rounds · comment: Built by hand.'),
      findsOneWidget,
      reason: 'the review names the comment',
    );
    expect(source.work.calls.where((call) => call.$1 == 'StartStoryWork'), isEmpty, reason: 'nothing started yet');
    await tester.pumpWidget(const SizedBox.shrink());
  });
}

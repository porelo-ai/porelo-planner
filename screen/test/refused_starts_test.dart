import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart' show AssistantStarted, TaskRefusal;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/answering_source.dart';
import 'support/both_blocks.dart';
import 'support/fake_planning.dart';
import 'support/planned_window.dart';
import 'support/read_work.dart';
import 'support/story_work_support.dart';

const _refused = {
  'name': 'SignInNeeded',
  'parameters': {'agent': 'claude'},
  'detail': '',
};

const _words = 'The agent is not signed in on laptop. Sign in to it, then start again.';

const _agents = [
  BlockAgent('codex', choice: Text('codex'), label: 'Codex CLI'),
  BlockAgent('claude', choice: Text('claude'), label: 'Claude Code'),
];

/// What a window was asked to word: the machine, the refusal, its parameters, its words and the agent's label.
typedef _Worded = (String, String, Map<String, Object?>, String?, String?);

/// A window that words refused starts and hands out a sign-in box of its own for each ask, as the real one does.
class _Window extends PlannedWindow {
  _Window() {
    listing = (_) async => const BlockAgents(_agents);
    refusedStart = (machine, name, parameters, detail, agentLabel) {
      worded.add((machine, name, parameters, detail, agentLabel));
      return _words;
    };
  }

  /// The agents not signed in on the machine.
  final notSignedIn = <String>{};

  /// Every box handed out, in order.
  final boxes = <FakeBlockSignIn>[];

  /// The boxes no page let go of.
  List<FakeBlockSignIn> get held => [
    for (final box in boxes)
      if (!box.disposed) box,
  ];

  final worded = <_Worded>[];

  @override
  FakeBlockSignIn signIn(String machine) {
    final box = FakeBlockSignIn()..notSignedIn.addAll(notSignedIn);
    boxes.add(box);
    return box;
  }
}

/// A planner whose every start Porelo refused for a missing sign-in, but for the first of an order.
class _Refusing extends AnsweringSource {
  _Refusing()
    : super(
        answer: (offer, index) => index == 0
            ? {'state': 'started', 'container': 'c-1', 'machine': 'laptop'}
            : {'state': 'refused', 'refusal': _refused},
      );

  @override
  Future<AssistantStarted> startAssistant(
    String project,
    String words, {
    String? agent,
    String? model,
    AssistantStory? story,
    String? requestKey,
  }) async {
    final order = await super.startAssistant(
      project,
      words,
      agent: agent,
      model: model,
      story: story,
      requestKey: requestKey,
    );
    final offer = order.task.offer;
    return AssistantStarted(
      task: order.task,
      start: readStart({'offer': offer, 'key': offer, 'state': 'refused', 'refusal': _refused}),
    );
  }
}

/// One story with an issue in each of three repositories; with [refusal] the first waits because Porelo refused its
/// start with it.
Map<String, dynamic> _board({Map<String, Object>? refusal}) => {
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
  'work': <dynamic>[],
  'faults': <dynamic>[],
  'stories': [
    {
      'id': 'ST1',
      'title': 'A story',
      'state': 'Backlog',
      'priority': 'High',
      'link': 'https://example.org/stories/ST1',
      'issues': [
        for (final (index, repository) in ['repo', 'repo2', 'repo3'].indexed)
          {
            'id': 'AA$index',
            'repository': repository,
            'title': 'Issue AA$index',
            'state': 'Backlog',
            'size': 'S',
            'blockedBy': <String>[],
            'parent': null,
            'link': 'https://example.org/issues/AA$index',
            'worker': 'AGENT',
            'atWork': false,
            'needsYou': refusal != null && index == 0,
            'attention': refusal != null && index == 0 ? 'START_REFUSED' : 'NONE',
            'readingStopped': false,
            'findings': <Map<String, dynamic>>[],
          },
      ],
      if (refusal != null)
        'work': {
          'run': '00000000-0000-4000-9000-0000000000aa',
          'atWork': false,
          'tasks': <Map<String, dynamic>>[],
          'issues': [
            {'issue': 'AA0', 'needsYou': true, 'reason': 'START_REFUSED', 'startRefusal': refusal},
          ],
        },
    },
  ],
  'revision': 'r1',
  'repositories': ['repo', 'repo2', 'repo3'],
};

Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
  await settle(tester);
}

/// Both blocks in a [window] over [source], shown to no one yet.
Future<BothBlocks> _blocks(WidgetTester tester, _Window window, MockPlanningSource source) async {
  tester.view
    ..physicalSize = const Size(1280, 1600)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final block = BothBlocks(window, client: FakePlanningClient([provider('laptop', source)]));
  addTearDown(() async {
    await tester.pumpWidget(const SizedBox.shrink());
    block.dispose();
    window.dispose();
    await tester.runAsync(source.end);
  });
  await _answered(tester);
  return block;
}

/// Every text on the screen.
String _shown(WidgetTester tester) =>
    [for (final text in tester.widgetList<RichText>(find.byType(RichText))) text.text.toPlainText()].join('\n');

void _expectNoName(WidgetTester tester) =>
    expect(_shown(tester), isNot(matches(RegExp('SignInNeeded|START_REFUSED'))), reason: 'no name of a refusal');

Future<void> _tap(WidgetTester tester, String key) async {
  final button = find.byKey(Key(key));
  await tester.ensureVisible(button);
  await tester.tap(button);
  await settle(tester);
}

/// The planning screen of [block]'s boards, whose Start assistant asks [block]'s window for the agents.
Future<void> _showScreen(WidgetTester tester, BothBlocks block) async {
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: planningView(
          plans: block.plans,
          agents: block.boards.sources.single.runs.startHooks!.agents,
          wizards: MockWizards(),
        ),
      ),
    ),
  );
  await _answered(tester);
}

/// Opens Start assistant with [words] typed, on its step Who.
Future<void> _assistantWho(WidgetTester tester, String words) async {
  await _tap(tester, 'planning-start-assistant');
  await tester.enterText(find.byKey(const Key('assistant-words')), words);
  await settle(tester);
  await _tap(tester, 'mock-wizard-next');
}

/// Start work of ST1 over [block]'s window, on its step Who.
Future<StoryWork> _workWho(WidgetTester tester, BothBlocks block) async {
  final board = block.boards.sources.single;
  final agents = board.runs.startHooks!.agents;
  final work = planningStoryWork(board, board.stories.single, 'Implementing', agents: agents);
  await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
  await _answered(tester);
  await nextUntil(tester, find.byKey(const Key('story-work-task repo')));
  return work;
}

bool _enabled(WidgetTester tester, String key) => tester.widget<FilledButton>(find.byKey(Key(key))).onPressed != null;

void main() {
  // Harm: the person reads a name of Porelo's in place of what is wrong and what they can do.
  testWidgets('a refused assistant says the window\'s words and no name, with the words typed kept', (tester) async {
    final window = _Window();
    final block = await _blocks(tester, window, _Refusing());
    await _showScreen(tester, block);
    await _assistantWho(tester, 'Close what is done.');
    await _tap(tester, 'mock-wizard-next');
    await _tap(tester, 'mock-wizard-start');
    await _answered(tester);

    expect(
      find.descendant(of: find.byKey(const Key('assistant-start-line')), matching: find.text(_words)),
      findsOneWidget,
    );
    final (machine, name, parameters, detail, label) = window.worded.last;
    expect((machine, name, label), (PlannedWindow.laptop, 'SignInNeeded', 'Claude Code'));
    expect(parameters, {'agent': 'claude'});
    expect(detail, isNull, reason: 'Porelo gave no words');
    _expectNoName(tester);
    await _tap(tester, 'planning-start-assistant');
    await _answered(tester);
    expect(find.text('Close what is done.'), findsOneWidget, reason: 'the words stand in the form opened again');
  });

  // Harm: as above, for one task of an order beside one that started.
  testWidgets('a refused task of an order says the window\'s words beside the one that started', (tester) async {
    final window = _Window();
    final block = await _blocks(tester, window, _Refusing()..boards['demo'] = _board());
    final work = await _workWho(tester, block);

    expect(await tester.runAsync(work.start), isTrue);

    expect(work.tasks.first.problem, isNull, reason: 'it started');
    expect(work.tasks.last.problem, _words);
    expect(window.worded.last.$5, 'Claude Code', reason: 'the label of the agent the refusal names');
    work.dispose();
  });

  for (final (name, refusal, says) in [
    ('Porelo refused', _refused, _words),
    (
      'the planner did not make',
      const {'name': 'NotStartedByPlanner', 'parameters': <String, String>{}, 'detail': 'The issue moved on.'},
      'The planner did not make the start. The issue moved on.',
    ),
  ]) {
    // Harm: as above, on the page and the row the person is sent to; or the planner's own words are replaced by the
    // window's for a refusal Porelo never gave.
    testWidgets('a start $name is worded on the issue\'s page and under Needs you', (tester) async {
      final window = _Window();
      final block = await _blocks(tester, window, MockPlanningSource()..boards['demo'] = _board(refusal: refusal));
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: ValueListenableBuilder(
              valueListenable: block.panels,
              builder: (context, panels, _) => Column(children: [for (final each in panels) each.build(context)]),
            ),
          ),
        ),
      );
      await _answered(tester);
      expect(tester.widget<Text>(find.byKey(const Key('story-work-start-refused AA0'))).data, says);
      _expectNoName(tester);

      window.go(BlockPlace(machine: PlannedWindow.laptop, place: _issuePlace));
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: ListenableBuilder(
              listenable: window,
              builder: (context, _) =>
                  block.page(window.place!, const BlockPageFrame(note: SizedBox(), help: SizedBox())),
            ),
          ),
        ),
      );
      await _answered(tester);
      expect(tester.widget<Text>(find.byKey(const Key('planning-start-refused AA0'))).data, says);
      _expectNoName(tester);
    });
  }

  // Harm: the window lost the machine, and the person reads the bare name again.
  testWidgets('a refused start no window words says so plainly, with Porelo\'s words', (tester) async {
    final window = _Window();
    final refusal = {..._refused, 'detail': 'Sign in to claude.'};
    final block = await _blocks(tester, window, MockPlanningSource()..boards['demo'] = _board(refusal: refusal));
    window.machines.value = const [];
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: Builder(builder: (context) => block.panels.value.single.build(context))),
      ),
    );
    await _answered(tester);
    expect(
      tester.widget<Text>(find.byKey(const Key('story-work-start-refused AA0'))).data,
      'Porelo refused the start: claude is not signed in on this machine. Sign in to claude.',
    );
    _expectNoName(tester);
  });

  // Harm: a refusal of an agent the window lists no more, or without a label, names no agent at all.
  test('a refused agent without a label is called by its plain name', () {
    final refusal = TaskRefusal.fromJson(_refused);
    expect(refusedAgentLabel(refusal, _agents), 'Claude Code');
    expect(refusedAgentLabel(refusal, const []), 'claude');
    expect(refusedAgentLabel(refusal, const [BlockAgent('claude', choice: Text(''), label: ' ')]), 'claude');
    const nameless = {'name': 'StartFailed', 'parameters': <String, String>{}, 'detail': ''};
    expect(refusedAgentLabel(TaskRefusal.fromJson(nameless), const [], chosen: 'codex'), 'codex');
  });

  group('the step Who', () {
    // Harm: the person signs the agent in, and the step still refuses it by what the window said before.
    testWidgets('of Start work takes an agent signed in there, and still refuses one not ready otherwise', (
      tester,
    ) async {
      final window = _Window()..notSignedIn.add('codex');
      window.listing = (_) async => const BlockAgents([
        BlockAgent(
          'codex',
          choice: Text('codex'),
          label: 'Codex CLI',
          unready: 'Codex CLI is not signed in on laptop.',
        ),
        BlockAgent('claude', choice: Text('claude'), label: 'Claude Code', unready: 'It is not installed there.'),
      ]);
      final block = await _blocks(tester, window, MockPlanningSource()..boards['demo'] = _board());
      final work = await _workWho(tester, block);
      for (final repository in ['repo', 'repo2', 'repo3']) {
        work.chooseMain(repository, agent: 'codex', model: 'a-model');
      }
      await settle(tester);
      expect(work.whoProblem, 'Sign in to Codex CLI first.', reason: 'the window\'s box says it, not the list');

      window.held.single.signedIn('codex');
      await settle(tester);
      expect(work.whoProblem, isNull);
      expect(_enabled(tester, 'story-work-next'), isTrue);
      expect(work.repositories.values.map((main) => main.model).toSet(), {'a-model'}, reason: 'the choice is kept');

      work.chooseMain('repo2', agent: 'claude', model: 'a-model');
      expect(work.whoProblem, 'claude cannot work there: It is not installed there.');
      work.dispose();
    });

    // Harm: a wizard closed while the agents are still read leaves the window's sign-in following an agent for nobody.
    testWidgets('follows no agent once its wizard closed while the agents were read', (tester) async {
      final window = _Window();
      final reading = Completer<BlockAgents>();
      window.listing = (_) => reading.future;
      final block = await _blocks(tester, window, MockPlanningSource()..boards['demo'] = _board());
      final board = block.boards.sources.single;
      final agents = board.runs.startHooks!.agents;
      final work = planningStoryWork(board, board.stories.single, 'Implementing', agents: agents);
      final loading = work.load();
      final form = AssistantForm(
        board,
        machine: agents.assistantOn(board.runs.planner, 'demo'),
        projectFileLines: const [],
      );
      await _answered(tester);
      work.dispose();
      form.dispose();
      reading.complete(const BlockAgents(_agents));
      await tester.runAsync(() => loading);
      await _answered(tester);
      expect(window.held, isEmpty);
      expect([for (final box in window.boxes) ?box.followed], isEmpty);
    });

    // Harm: the person writes everything and learns only from a refused start that the agent is not signed in; or the
    // sign-in costs them what they typed.
    testWidgets('of Start assistant holds an agent not signed in, and keeps what was typed after it', (tester) async {
      final window = _Window()..notSignedIn.add('claude');
      final block = await _blocks(tester, window, MockPlanningSource());
      await _showScreen(tester, block);
      await _assistantWho(tester, 'Close what is done.');
      await tester.enterText(find.byKey(const Key('assistant-model')), 'a-model');
      await settle(tester);

      expect(window.held.single.followed, ('claude', 'Claude Code'));
      expect(find.text('The window\'s sign-in: Sign in to Claude Code first.'), findsOneWidget);
      expect(tester.widget<Text>(find.byKey(const Key('mock-wizard-problem'))).data, 'Sign in to Claude Code first.');
      expect(_enabled(tester, 'mock-wizard-next'), isFalse);

      window.held.single.signedIn('claude');
      await settle(tester);
      expect(find.textContaining('The window\'s sign-in'), findsNothing);
      await _tap(tester, 'mock-wizard-next');
      expect(find.text('Close what is done.'), findsOneWidget);
      expect(find.text('Claude Code · a-model'), findsOneWidget);
      await _tap(tester, 'mock-wizard-cancel');
      expect(window.held, isEmpty, reason: 'let go of once the wizard closed');
    });

    // Harm: two boxes for one agent, a box for an agent nobody starts, or an agent of a second repository whose missing
    // sign-in is told only by the refused start.
    testWidgets('of Start work shows one box for each different agent and lets go of one no longer chosen', (
      tester,
    ) async {
      final window = _Window()..notSignedIn.addAll(['codex', 'claude']);
      final block = await _blocks(tester, window, MockPlanningSource()..boards['demo'] = _board());
      final work = await _workWho(tester, block);
      List<String?> followed() => [for (final box in window.held) box.followed?.$1];
      Finder box(String label) => find.text('The window\'s sign-in: Sign in to $label first.');

      expect(work.repositories.values.map((main) => main.agent).toSet(), {'codex'}, reason: 'as proposed');
      expect(followed(), ['codex'], reason: 'one box for three tasks of one agent');
      expect(box('Codex CLI'), findsOneWidget);
      expect(work.whoProblem, 'Sign in to Codex CLI first.');
      expect(_enabled(tester, 'story-work-next'), isFalse);

      work.chooseMain('repo2', agent: 'claude', model: 'a-model');
      await settle(tester);
      expect(followed(), ['codex', 'claude']);
      expect(box('Codex CLI'), findsOneWidget);
      expect(box('Claude Code'), findsOneWidget);
      expect(
        tester.getTopLeft(box('Claude Code')).dy,
        inExclusiveRange(
          tester.getTopLeft(find.byKey(const Key('story-work-chosen repo2'))).dy,
          tester.getTopLeft(find.byKey(const Key('story-work-task repo3'))).dy,
        ),
        reason: 'under the choice of its repository',
      );

      window.held.first.signedIn('codex');
      await settle(tester);
      expect(work.whoProblem, 'Sign in to Claude Code first.', reason: 'the other still holds the step');
      window.held.last.signedIn('claude');
      await settle(tester);
      expect(work.whoProblem, isNull);
      expect(_enabled(tester, 'story-work-next'), isTrue);
      expect(work.repositories['repo2']!.model, 'a-model', reason: 'the choice is kept');

      work.chooseMain('repo2', agent: 'codex');
      await settle(tester);
      expect(followed(), ['codex'], reason: 'the box of the agent no longer chosen is let go of');
      work.dispose();
      expect(window.held, isEmpty, reason: 'let go of once the wizard closed');
    });
  });
}

final _issuePlace = const BoardPlace(project: 'demo', source: 'laptop', story: 'ST1', issue: 'AA0').written;

import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show AssistantStart, AssistantStarted, PlanningStartTask, StartedTask, StartedTaskState, StartedTaskWaitsOn;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/read_work.dart';
import 'support/story_work_support.dart';

/// The stand-in planner, whose answer about an assistant a test holds back or replaces.
class _Source extends MockPlanningSource {
  /// Holds the answer of a start until a test completes it.
  Completer<void>? gate;

  /// Holds the answer about the project's file until a test completes it.
  Completer<void>? readGate;

  /// What the planner refuses the next start with.
  Object? refusal;

  /// What the planner refuses the reading of the project's file with.
  Object? unread;

  /// The start the planner answers instead of a started one, without its offer.
  Map<String, dynamic>? start;

  /// The start the planner answers, built by hand, for one the planner's own words never make.
  StartedTask Function(String offer)? built;

  /// The words, agent and model of each start asked for.
  final asked = <(String, String?, String?)>[];

  /// The tasks answered.
  final answered = <PlanningStartTask>[];

  @override
  Future<AssistantStart> getAssistantStart(String project) async {
    if (readGate case final gate?) await gate.future;
    if (unread case final unread?) throw unread;
    return super.getAssistantStart(project);
  }

  @override
  Future<AssistantStarted> startAssistant(
    String project,
    String words, {
    String? agent,
    String? model,
    String? requestKey,
  }) async {
    asked.add((words, agent, model));
    if (gate case final gate?) await gate.future;
    if (refusal case final refusal?) throw refusal;
    final order = await super.startAssistant(project, words, agent: agent, model: model, requestKey: requestKey);
    answered.add(order.task);
    final offer = order.task.offer;
    final answer =
        built?.call(offer) ?? (start == null ? order.start : readStart({...?start, 'offer': offer, 'key': offer}));
    return AssistantStarted(task: order.task, start: answer);
  }
}

typedef _Press = ({PlannerSource source, String project, String story, PlanningStartTask task});

const _agents = [
  BlockAgent('claude', choice: Text('Claude Code'), label: 'Claude Code · 2.4.0'),
  BlockAgent('other-agent', choice: Text('other-agent')),
];

const _waiting = {'state': 'waiting', 'waitsOn': 'noCertifiedKey'};

const _lines = ['mcp:', '  - "assistant: porelo-planner"'];

/// The board of the stand-in planner with a window's wizard, and what was pressed on it.
class _Shown {
  _Shown(this.source, this.wizards, this.presses);

  final _Source source;
  final MockWizards wizards;
  final List<_Press> presses;
}

Future<_Shown> _showBoard(
  WidgetTester tester, {
  PlanningPress? press,
  void Function(_Source, FakeAgents)? given,
}) async {
  tester.view
    ..physicalSize = const Size(1280, 900)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final source = _Source();
  final agents = FakeAgents(_agents);
  given?.call(source, agents);
  final client = MockPlanningClient.of(source);
  final plans = MachinePlans(client);
  addTearDown(() async {
    plans.dispose();
    client.dispose();
    await source.end();
  });
  final wizards = MockWizards();
  final presses = <_Press>[];
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningScreen(
          plans: plans,
          host: TestHost(),
          press:
              press ??
              (source, project, story, task) async =>
                  presses.add((source: source, project: project, story: story, task: task)),
          taskChanges: const NoTasks(),
          agents: agents,
          wizards: wizards,
        ),
      ),
    ),
  );
  await settle(tester);
  return _Shown(source, wizards, presses);
}

Future<void> _open(WidgetTester tester) async {
  await tester.tap(find.byKey(const Key('planning-start-assistant')), warnIfMissed: false);
  await settle(tester);
}

Future<void> _press(WidgetTester tester, String button) async {
  await tester.tap(find.byKey(Key('mock-wizard-$button')));
  await settle(tester);
}

/// Goes from the closed wizard to its last page with [words].
Future<void> _toStart(WidgetTester tester, String words) async {
  await _open(tester);
  await tester.enterText(find.byKey(const Key('assistant-words')), words);
  await settle(tester);
  await _press(tester, 'next');
  await _press(tester, 'next');
}

Future<void> _start(WidgetTester tester, String words) async {
  await _toStart(tester, words);
  await _press(tester, 'start');
}

Finder _inLine(String words) =>
    find.descendant(of: find.byKey(const Key('assistant-start-line')), matching: find.textContaining(words));

bool _enabled(WidgetTester tester, String button) =>
    tester.widget<FilledButton>(find.byKey(Key('mock-wizard-$button'))).onPressed != null;

String _problem(WidgetTester tester) => tester.widget<Text>(find.byKey(const Key('mock-wizard-problem'))).data!;

/// Opens the wizard with [given] agents and goes to its step Who.
Future<_Shown> _who(WidgetTester tester, void Function(FakeAgents) given) async {
  final shown = await _showBoard(tester, given: (_, agents) => given(agents));
  await _open(tester);
  await tester.enterText(find.byKey(const Key('assistant-words')), 'Words');
  await settle(tester);
  await _press(tester, 'next');
  return shown;
}

void main() {
  // Harm: the person finds no way to start the assistant.
  testWidgets('the button opens the wizard with the steps What to do and Who', (tester) async {
    final shown = await _showBoard(tester);
    await tester.tap(find.text('Start assistant'));
    await settle(tester);
    expect(shown.wizards.titles, ['Start assistant in demo']);
    expect(shown.wizards.steps.map((step) => step.title), ['What to do', 'Who']);
  });

  // Harm: the person writes their words and learns only then that the project does not let an assistant write.
  testWidgets('lines the project file lacks are shown before any words are asked, and stop the wizard', (tester) async {
    String? copied;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') copied = (call.arguments as Map)['text'] as String;
      return null;
    });
    addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, null));
    final shown = await _showBoard(tester, given: (source, _) => source.projectFileLacks['demo'] = _lines);
    await _open(tester);
    expect(shown.wizards.steps.map((step) => step.title), ['Project file', 'What to do', 'Who']);
    expect(find.byKey(const Key('assistant-words')), findsNothing, reason: 'no words are asked yet');
    expect(find.textContaining(_lines.last), findsOneWidget, reason: 'the lines are shown');
    expect(_enabled(tester, 'next'), isFalse, reason: 'nothing goes on without them');
    await tester.tap(find.byKey(const Key('assistant-copy-lines')));
    await settle(tester);
    expect(copied, _lines.join('\n'), reason: 'the lines are copied as they stand');
  });

  // Harm: another agent or model starts than the one the person chose, or the words are changed on the way.
  testWidgets('the words, the agent and the model of the work rules reach the planner once', (tester) async {
    final shown = await _showBoard(tester);
    await _toStart(tester, 'Close what is done.\nThen tell me.');
    expect(
      find.textContaining('starts in the background on laptop'),
      findsOneWidget,
      reason: 'the last page names the machine',
    );
    expect(find.text('Claude Code · 2.4.0 · model of the work rules'), findsOneWidget);
    await _press(tester, 'start');
    final model = [
      for (final rule in (mockPlanningBoard()['work'] as List).cast<Map<String, dynamic>>())
        if ((rule['models'] as Map?)?['claude'] case final String model) model,
    ].first;
    expect(shown.source.asked, [('Close what is done.\nThen tell me.', 'claude', model)]);
    expect(find.byKey(const Key('mock-wizard-start')), findsNothing, reason: 'the wizard closed');
    expect(shown.presses, isEmpty, reason: 'the planner started it itself');
    expect(find.byKey(const Key('planning-action-error')), findsNothing);
  });

  // Harm: the person's own choice is replaced by the first agent or the rules' model.
  testWidgets('the agent picked and the model typed are the ones started', (tester) async {
    final shown = await _who(tester, (_) {});
    for (final name in ['other-agent', 'Claude Code']) {
      await tester.tap(find.byKey(const Key('assistant-agent')));
      await settle(tester);
      await tester.tap(find.text(name).last);
      await settle(tester);
    }
    await tester.enterText(find.byKey(const Key('assistant-model')), ' a-model ');
    await settle(tester);
    await _press(tester, 'next');
    await _press(tester, 'start');
    expect(shown.source.asked, [('Words', 'claude', 'a-model')]);
    expect(find.byKey(const Key('mock-wizard-start')), findsNothing, reason: 'the wizard closed');
  });

  // Harm: the step stands on an agent that can never start, though another one listed can.
  testWidgets('the first agent a work rule offers is chosen at first', (tester) async {
    final shown = await _who(
      tester,
      (agents) => agents.listing = () async => BlockAgents(_agents.reversed.toList(), {}),
    );
    await _press(tester, 'next');
    await _press(tester, 'start');
    expect(shown.source.asked.single.$2, 'claude');
  });

  // Harm: the person names a model for an agent the planner never takes, and every start is refused.
  testWidgets('an agent no work rule offers cannot start, whatever model is typed', (tester) async {
    await _who(tester, (_) {});
    await tester.tap(find.byKey(const Key('assistant-agent')));
    await settle(tester);
    await tester.tap(find.text('other-agent').last);
    await settle(tester);
    await tester.enterText(find.byKey(const Key('assistant-model')), 'a-model');
    await settle(tester);
    expect(_problem(tester), contains('do not offer other-agent. Choose another agent.'));
    expect(_enabled(tester, 'next'), isFalse);
  });

  // Harm: the words the person wrote are gone after a refused start.
  testWidgets('a refused start says why and keeps the words, and can be tried again', (tester) async {
    final shown = await _showBoard(tester);
    shown.source.refusal = const PlanningRefusal('NoAssistant', {}, 'The project has no sound work rule.');
    await _start(tester, 'Close what is done.');
    expect(find.byKey(const Key('mock-wizard-start')), findsNothing, reason: 'the wizard closed at once');
    expect(_inLine('The project has no sound work rule.'), findsOneWidget, reason: 'the line says why');
    await _open(tester);
    expect(shown.wizards.head, contains('The project has no sound work rule.'));
    expect(
      tester
          .widget<EditableText>(
            find.descendant(of: find.byKey(const Key('assistant-words')), matching: find.byType(EditableText)),
          )
          .controller
          .text,
      'Close what is done.',
      reason: 'the words are still there',
    );
    shown.source.refusal = null;
    await _press(tester, 'next');
    await _press(tester, 'next');
    await _press(tester, 'start');
    expect(shown.source.assistants, [('demo', 'Close what is done.')], reason: 'the second try started it');
  });

  // Harm: the file changed while the person wrote, and the refusal does not say which lines are missing now.
  testWidgets('a start refused for the project file shows the lines it lacks', (tester) async {
    final shown = await _showBoard(tester);
    shown.source.refusal = const PlanningRefusal('ProjectFileLacks', {'projectFileLines': _lines}, 'It lacks lines.');
    await _start(tester, 'Words');
    expect(_inLine('It lacks lines.'), findsOneWidget);
    shown.source.projectFileLacks['demo'] = _lines;
    await _open(tester);
    expect(find.textContaining(_lines.last), findsOneWidget);
    expect(find.byKey(const Key('assistant-copy-lines')), findsOneWidget);
  });

  // Harm: a start Porelo refused reads as started, so the person waits for an assistant that never comes.
  testWidgets('a start Porelo refused shows its words on the line', (tester) async {
    final shown = await _showBoard(tester);
    shown.source.start = {
      'state': 'refused',
      'refusal': {'name': 'NoSuchAgent', 'parameters': <String, dynamic>{}, 'detail': 'No agent claude is installed.'},
    };
    await _start(tester, 'Words');
    expect(_inLine('No agent claude is installed.'), findsOneWidget);
    expect(shown.presses, isEmpty);
  });

  // Harm: an assistant the person turned away is started all the same.
  testWidgets('cancelling asks the planner nothing and shows no error', (tester) async {
    final shown = await _showBoard(tester);
    await _toStart(tester, 'Words');
    await _press(tester, 'cancel');
    expect(shown.source.asked, isEmpty);
    expect(find.byKey(const Key('planning-action-error')), findsNothing);
  });

  // Harm: the file could not be read, and the person takes a button that does nothing for a broken one.
  testWidgets('a project file that cannot be read is said on the board and opens no wizard', (tester) async {
    final shown = await _showBoard(
      tester,
      given: (source, _) =>
          source.unread = const PlanningRefusal('ViewUnavailable', {'view': 'assistant'}, 'Porelo cannot be reached.'),
    );
    await _open(tester);
    expect(shown.wizards.titles, isEmpty);
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-action-error'))).data,
      contains('Porelo cannot be reached.'),
    );
  });

  // Harm: the wizard never opens because the board drew itself anew while the project's file was read.
  testWidgets('the wizard opens though the board was drawn anew while the file was read', (tester) async {
    final gate = Completer<void>();
    final shown = await _showBoard(tester, given: (source, _) => source.readGate = gate);
    await _open(tester);
    final button = tester.element(find.byKey(const Key('planning-start-assistant')));
    final board = shown.source.board('demo');
    shown.source.push('demo', {
      ...board,
      'phases': [
        for (final phase in (board['phases'] as List).cast<Map<String, dynamic>>())
          {...phase, 'name': '${phase['name']} anew'},
      ],
      'revision': 'r-anew',
    });
    await settle(tester);
    expect(button.mounted, isFalse, reason: 'the button pressed is gone');
    gate.complete();
    await settle(tester);
    expect(shown.wizards.titles, hasLength(1));
  });

  // Harm: the person writes everything for a machine that cannot start an assistant, and learns it only after.
  testWidgets('a machine that cannot start one says so and lets nobody go on', (tester) async {
    await _who(tester, (agents) => agents.whyNot = () async => 'It needs a newer Porelo.');
    expect(_problem(tester), 'It needs a newer Porelo.');
    expect(_enabled(tester, 'next'), isFalse);
  });

  // Harm: the person goes on before the machine said it cannot, and learns it only after choosing.
  testWidgets('the step Who waits until the machine said whether it can', (tester) async {
    final answer = Completer<String?>();
    await _who(tester, (agents) => agents.whyNot = () => answer.future);
    expect(_enabled(tester, 'next'), isFalse);
    answer.complete(null);
    await settle(tester);
    expect(_enabled(tester, 'next'), isTrue);
  });

  // Harm: a question the machine could not answer breaks the wizard, or lets the start go ahead unknowing.
  testWidgets('a machine that could not say whether it can lets nobody go on', (tester) async {
    await _who(tester, (agents) => agents.whyNot = () => throw StateError('socket gone'));
    expect(_problem(tester), contains('socket gone'));
    expect(_enabled(tester, 'next'), isFalse);
  });

  // Harm: a machine that cannot list its agents leaves a start with no agent.
  testWidgets('a machine that cannot list its agents says so', (tester) async {
    await _who(tester, (agents) => agents.listing = () async => throw StateError('the machine is gone'));
    expect(_problem(tester), contains('the machine is gone'));
    expect(_enabled(tester, 'next'), isFalse);
  });

  // Harm: an agent missing from the list looks like one never installed.
  testWidgets('an agent that could not be read is named with why', (tester) async {
    await _who(tester, (agents) => agents.failures = {'codex': 'its manifest is broken'});
    expect(find.text('codex could not be read: its manifest is broken'), findsOneWidget);
  });

  // Harm: an assistant that waits for the vault or for a lifted hold looks as if nothing happened.
  for (final (wait, words) in [
    ('vaultLocked', 'Porelo-Vault is locked'),
    ('memoryShort', 'too little of your memory on the host is free'),
    ('startsHeld', 'holds the starts'),
    ('functionNotOffered', 'does not offer Gate, Machine'),
    ('signInNeeded', 'is not signed in on this machine'),
  ]) {
    testWidgets('an assistant that waits on $wait says so on the board', (tester) async {
      final shown = await _showBoard(tester);
      shown.source.start = {
        'state': 'waiting',
        'waitsOn': wait,
        if (wait == 'functionNotOffered') 'functions': ['Gate', 'Machine'],
        if (wait == 'signInNeeded') 'signInAgent': 'claude',
      };
      await _start(tester, 'Words');
      expect(shown.presses, isEmpty, reason: 'no key of the person lifts it');
      expect(tester.widget<Text>(find.byKey(const Key('planning-assistant-waits'))).data, contains(words));
    });
  }

  // Harm: an assistant waiting for the person's key never starts, or is pressed for a story.
  testWidgets('an assistant that waits for a certified key is pressed once, with no story', (tester) async {
    final shown = await _showBoard(tester);
    shown.source.start = _waiting;
    await _start(tester, 'Words');
    final press = shown.presses.single;
    expect(
      [press.source, press.project, press.story, press.task],
      [shown.source, 'demo', '', shown.source.answered.single],
    );
    expect(find.byKey(const Key('planning-assistant-waits')), findsNothing, reason: 'nothing waits on the person');
  });

  // Harm: a key the window refused cannot be asked for again, so the person starts a second assistant.
  testWidgets('a key the window refused is certified again on the person\'s word', (tester) async {
    var presses = 0;
    await _showBoard(
      tester,
      given: (source, _) => source.start = _waiting,
      press: (source, project, story, task) async {
        if (++presses == 1) throw const PlanningRefusal('NotCertified', {}, 'Not certified: declined.');
      },
    );
    await _start(tester, 'Words');
    expect(find.byKey(const Key('planning-action-error')), findsOneWidget, reason: 'the refusal is shown');
    await _open(tester);
    await _press(tester, 'cancel');
    await tester.tap(find.byKey(const Key('planning-certify-again')));
    await settle(tester);
    expect(presses, 2, reason: 'the key was asked for again');
    expect(find.byKey(const Key('planning-action-error')), findsNothing, reason: 'the refusal went');
  });

  // Harm: the person presses Certify again as often as they like, and it can never succeed.
  testWidgets('a key that can never be certified is not offered again', (tester) async {
    await _showBoard(
      tester,
      given: (source, _) => source.start = _waiting,
      press: (source, project, story, task) async =>
          throw const PlanningRefusal(PlanningRefusal.neverCertified, {}, 'Not certified: too long.'),
    );
    await _start(tester, 'Words');
    expect(find.text('Not certified: too long.'), findsOneWidget);
    expect(find.byKey(const Key('planning-certify-again')), findsNothing);
  });

  group('the board', () {
    late _Source source;
    late ProjectBoard board;
    late List<String> presses;

    setUp(() {
      source = _Source();
      board = ProjectBoard(source, 'demo')..runs.planner = source;
      presses = [];
    });
    tearDown(() async {
      board.dispose();
      await source.end();
    });

    Future<StartedTask?> start() =>
        board.runs.startAssistant('Words', press: (source, project, story, task) async => presses.add(project));

    // Harm: a key is certified for a start that is not waiting for one, because it names a wait it does not have.
    test('a start that is not waiting is pressed for no key whatever wait it names', () async {
      source.built = (offer) => StartedTask(
        offer: offer,
        key: offer,
        state: StartedTaskState.started,
        container: 'c',
        machine: 'm',
        waitsOn: StartedTaskWaitsOn.noCertifiedKey,
      );
      await start();
      expect(presses, isEmpty);
    });

    // Harm: a start waits for a key nobody will ever certify, and nothing says so.
    test('a start that waits for a key this window cannot certify says so', () async {
      source.start = _waiting;
      await board.runs.startAssistant('Words');
      expect(board.actionProblem, contains('cannot certify the key'));
    });

    // Harm: a caller asking twice while the first is pending starts two assistants.
    test('asks for one assistant at a time', () async {
      source.gate = Completer<void>();
      final both = [start(), start()];
      source.gate!.complete();
      await Future.wait(both);
      expect(source.asked, hasLength(1));
    });

    // Harm: an assistant asked for on one project is pressed after the person moved to another.
    test('switched to another project presses no assistant asked for before', () async {
      source
        ..gate = Completer<void>()
        ..start = _waiting;
      final pending = start();
      await pumpEventQueue();
      await board.changeProject(source, 'other', bound: () => board.runs.planner = source);
      expect(board.runs.assistantPending, isFalse, reason: 'the other project may start its own');
      source.gate!.complete();
      await pending;
      expect(presses, isEmpty);
      expect(board.runs.assistantPending, isFalse);
      expect(
        board.actionProblem,
        contains('The assistant of demo was not started'),
        reason: 'nobody certifies its key',
      );
    });
  });
}

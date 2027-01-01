import 'dart:async';

import 'package:flutter/rendering.dart' show RenderParagraph;
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show AssistantStart, AssistantStarted, StartedTask, StartedTaskState, StartedTaskWaitsOn, TaskRefusal;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/fake_machine_starts.dart';
import 'support/story_work_support.dart';

/// The stand-in planner whose assistants are being started, as Porelo leaves them after its first pass.
class _Source extends MockPlanningSource {
  /// What the start waits on, or null while it is being started.
  String? waitsOn;

  /// The key of the start answered last, and the words of each start.
  String key = '';
  final asked = <(String, String?, String?)>[];

  /// The newest start as the planner tells it when asked again, and how often it was asked.
  StartedTask? last;
  int reads = 0;

  /// Holds back the answer to a start asked for.
  Completer<void>? gate;

  @override
  Future<AssistantStart> getAssistantStart(String project) async {
    reads++;
    return AssistantStart(projectFileLines: const [], last: last);
  }

  @override
  Future<AssistantStarted> startAssistant(
    String project,
    String words, {
    String? agent,
    String? model,
    AssistantStory? story,
    String? requestKey,
  }) async {
    asked.add((words, agent, model));
    await gate?.future;
    final order = await super.startAssistant(
      project,
      words,
      agent: agent,
      model: model,
      story: story,
      requestKey: requestKey,
    );
    key = order.task.offer;
    return AssistantStarted(
      task: order.task,
      start: StartedTask(
        offer: key,
        key: key,
        state: waitsOn == null ? StartedTaskState.starting : StartedTaskState.waiting,
        waitsOn: waitsOn,
        signInAgent: waitsOn == StartedTaskWaitsOn.signInNeeded ? agent : null,
      ),
    );
  }
}

const _button = Key('planning-start-assistant');
const _line = Key('assistant-start-line');

class _Board {
  _Board(this.source, this.window, this.wizards);

  final _Source source;
  final FakeMachineStarts window;
  final MockWizards wizards;

  /// Tells the machine's one start of this assistant.
  void tell({
    bool failed = false,
    BlockStartStep? step,
    int? done,
    int? of,
    double progress = 0,
    int? secondsLeft,
    String detail = '',
    String? refusal,
    Map<String, Object?> parameters = const {},
  }) {
    if (failed) {
      source.last = StartedTask(
        offer: source.key,
        key: source.key,
        state: StartedTaskState.refused,
        refusal: TaskRefusal(name: refusal ?? 'Unknown', parameters: const {}, detail: detail),
      );
    }
    window.starts.value = [
      BlockStart(
        id: 's1',
        project: 'demo',
        callerKey: source.key,
        failed: failed,
        step: step,
        done: done,
        of: of,
        progress: progress,
        secondsLeft: secondsLeft,
        detail: detail,
        refusal: refusal,
        parameters: parameters,
      ),
    ];
  }

  /// Lets the screen ask the planner what becomes of a try that ended.
  Future<void> judge(WidgetTester tester) async {
    await tester.pump(const Duration(seconds: 1));
    await settle(tester);
  }

  /// Lists the assistant's task as running.
  void run() {
    window.tasks.value = [
      BlockTaskRow(
        task: const BlockTask(machine: 'm', project: 'demo', name: 'c'),
        name: 'assistant',
        running: true,
        callerKey: source.key,
      ),
    ];
    window.starts.value = const [];
  }
}

Future<_Board> _show(
  WidgetTester tester, {
  Size size = const Size(1280, 900),
  void Function(_Source, FakeMachineStarts)? given,
  PlanningPress? press,
}) async {
  tester.view
    ..physicalSize = size
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final source = _Source();
  final client = MockPlanningClient.of(source);
  final window = FakeMachineStarts();
  given?.call(source, window);
  final agents = FakeAgents(const [
    BlockAgent('claude', choice: Text('Claude Code'), label: 'Claude Code'),
    BlockAgent('codex', choice: Text('Codex'), label: 'Codex'),
  ]);
  final wizards = MockWizards();
  final plans = MachinePlans(client, agents: agents, wizards: wizards, starts: (_, _) => window);
  addTearDown(() async {
    plans.dispose();
    client.dispose();
    await source.end();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningScreen(
          plans: plans,
          host: TestHost(),
          press: press,
          taskChanges: const NoTasks(),
          agents: agents,
          wizards: wizards,
        ),
      ),
    ),
  );
  await settle(tester);
  return _Board(source, window, wizards);
}

Future<void> _tap(WidgetTester tester, Key key) async {
  await tester.tap(find.byKey(key));
  await settle(tester);
}

Future<void> _start(WidgetTester tester, String words) async {
  await _tap(tester, _button);
  await tester.enterText(find.byKey(const Key('assistant-words')), words);
  await settle(tester);
  await _tap(tester, const Key('mock-wizard-next'));
  await tester.enterText(find.byKey(const Key('assistant-model')), 'a-model');
  await settle(tester);
  await _tap(tester, const Key('mock-wizard-next'));
  await _tap(tester, const Key('mock-wizard-start'));
}

Finder _in(Key of, String words) => find.descendant(of: find.byKey(of), matching: find.text(words));

/// What the robot above the board says while the pointer stands on it.
String _hover(WidgetTester tester) => tester.widget<IconButton>(find.byKey(_button)).tooltip!;

void main() {
  // Harm: the person sees nothing after Start it and begins a second assistant.
  testWidgets('a start under way stands above the stories shown, and the button begins no second one', (tester) async {
    final board = await _show(tester);
    await _start(tester, 'Words');
    board.tell(step: const BlockStartStep('CHECKOUT'), done: 14, of: 24, progress: 0.52, secondsLeft: 120);
    await settle(tester);
    expect(_in(_line, 'Getting the repositories, read only · 14 of 24'), findsOneWidget);
    expect(_in(_line, 'about 2 minutes left'), findsOneWidget);
    expect(
      tester.widget<LinearProgressIndicator>(find.byKey(const Key('assistant-start-bar'))).value,
      0.52,
      reason: 'the bar is Porelo\'s own progress',
    );
    expect(
      tester.getBottomLeft(find.byKey(_line)).dy,
      lessThanOrEqualTo(tester.getTopLeft(find.byKey(const Key('planning-summary'))).dy),
    );
    expect(_hover(tester), contains('Getting the repositories'));
    await _tap(tester, _button);
    expect(board.wizards.titles, hasLength(1), reason: 'the wizard of the first start alone');
    expect(board.source.asked, hasLength(1));
  });

  // Harm: the form stands still while Porelo looks at the start, and the person does not know whether it was taken.
  testWidgets('the form closes at once and the line stands before the planner answers', (tester) async {
    final board = await _show(tester, given: (source, _) => source.gate = Completer<void>());
    await _start(tester, 'Words');
    expect(find.byKey(const Key('mock-wizard-start')), findsNothing);
    expect(_in(_line, 'Assistant is starting'), findsOneWidget);
    expect(_in(_line, 'Checking whether it can start'), findsOneWidget);
    expect(find.byKey(const Key('assistant-start-stop')), findsNothing, reason: 'nothing is there to stop');
    await _tap(tester, _button);
    expect(board.wizards.titles, hasLength(1), reason: 'no second start is begun meanwhile');
    board.source.gate!.complete();
    await settle(tester);
    board.tell(step: const BlockStartStep('CHECKOUT'), done: 1, of: 24);
    await settle(tester);
    expect(_in(_line, 'Getting the repositories, read only · 1 of 24'), findsOneWidget);
    board.run();
  });

  // Harm: a start that lacked its sign-in needs a key later, and nobody asks the person for one.
  testWidgets('a start that needs its key only after the sign-in offers to certify it', (tester) async {
    final pressed = <String>[];
    final board = await _show(
      tester,
      given: (source, _) => source.waitsOn = StartedTaskWaitsOn.signInNeeded,
      press: (source, project, story, task) async => pressed.add(task.offer),
    );
    await _start(tester, 'Words');
    expect(find.textContaining('is not signed in on this machine'), findsOneWidget);
    board.source.last = StartedTask(
      offer: board.source.key,
      key: board.source.key,
      state: StartedTaskState.waiting,
      waitsOn: StartedTaskWaitsOn.noCertifiedKey,
    );
    await tester.pump(const Duration(seconds: 20));
    await settle(tester);
    expect(find.textContaining('needs a key that you certify'), findsOneWidget);
    expect(pressed, isEmpty, reason: 'the person is not asked before they press');
    await _tap(tester, const Key('assistant-start-remedy'));
    expect(pressed, [board.source.key]);
    expect(_in(_line, 'Assistant is starting'), findsOneWidget, reason: 'it goes on by itself');
    board.run();
  });

  // Harm: a bar nobody measured is trusted.
  testWidgets('no bar and no Stop stand before the machine lists the start', (tester) async {
    final board = await _show(tester);
    await _start(tester, 'Words');
    expect(find.byKey(_line), findsOneWidget);
    expect(find.byKey(const Key('assistant-start-bar')), findsNothing);
    expect(find.byKey(const Key('assistant-start-stop')), findsNothing);
    board.run();
  });

  // Harm: the start goes on although the person stopped it, or the button stays closed after it.
  testWidgets('Stop stops this start, and the board offers a new one', (tester) async {
    final board = await _show(tester);
    await _start(tester, 'Words');
    board.tell();
    await settle(tester);
    await _tap(tester, const Key('assistant-start-stop'));
    expect(board.window.stopped, ['s1']);
    expect(_in(_line, 'Assistant is stopping'), findsOneWidget);
    expect(tester.widget<OutlinedButton>(find.byKey(const Key('assistant-start-stop'))).onPressed, isNull);
    board.window.starts.value = const [];
    await settle(tester);
    expect(find.byKey(_line), findsNothing);
    expect(_hover(tester), contains('Start Assistant'));
  });

  // Harm: the person finds no way to the assistant that waits for them.
  for (final (name, press) in [('line', const Key('assistant-start-open')), ('button', _button)]) {
    testWidgets('the $name of a ready assistant opens its terminal', (tester) async {
      final board = await _show(tester);
      await _start(tester, 'Words');
      board.run();
      await settle(tester);
      expect(board.window.opened, isEmpty, reason: 'nothing opens unasked');
      await _tap(tester, press);
      expect(board.window.opened, ['c']);
      expect(find.byKey(_line), findsNothing);
    });
  }

  // Harm: after a failed start the person writes everything again.
  testWidgets('See why opens the start again with everything typed and the reason', (tester) async {
    final board = await _show(tester);
    final shown = board.source.board('demo');
    board.source.push('demo', {
      ...shown,
      'work': [
        for (final rule in (shown['work'] as List).cast<Map<String, dynamic>>())
          {
            ...rule,
            'models': {...?rule['models'] as Map<String, dynamic>?, 'codex': 'a-codex-model'},
          },
      ],
      'revision': 'r-codex',
    });
    await settle(tester);
    await _tap(tester, _button);
    await tester.enterText(find.byKey(const Key('assistant-words')), 'Close what is done.');
    await settle(tester);
    await _tap(tester, const Key('mock-wizard-next'));
    await _tap(tester, const Key('assistant-agent'));
    await tester.tap(find.text('Codex').last);
    await settle(tester);
    await tester.enterText(find.byKey(const Key('assistant-model')), 'a-model');
    await settle(tester);
    await _tap(tester, const Key('mock-wizard-next'));
    await _tap(tester, const Key('mock-wizard-start'));
    board.tell(failed: true, refusal: 'SignInNeeded', parameters: const {'agent': 'codex'});
    await settle(tester);
    expect(find.text('The assistant did not start'), findsNothing, reason: 'the planner has not said so yet');
    await board.judge(tester);
    const why = 'Codex is not signed in on this machine, so nothing was started.';
    expect(_in(_line, why), findsOneWidget);
    await _tap(tester, const Key('assistant-start-remedy'));
    expect(board.window.signedIn, ['codex']);
    await _tap(tester, _button);
    expect(board.wizards.head, why);
    await _tap(tester, const Key('mock-wizard-next'));
    await _tap(tester, const Key('mock-wizard-next'));
    await _tap(tester, const Key('mock-wizard-start'));
    expect(board.source.asked.first, ('Close what is done.', 'codex', 'a-model'));
    expect(board.source.asked.last, board.source.asked.first, reason: 'what was typed starts again');
    expect(_in(_line, why), findsNothing, reason: 'a new start began');
    board.run();
  });

  // Harm: the button of a narrow window lies outside it, or the reason is cut.
  for (final size in [const Size(390, 900), const Size(1280, 900)]) {
    testWidgets('at a width of ${size.width.round()} nothing of the line is cut', (tester) async {
      final board = await _show(tester, size: size);
      await _start(tester, 'Words');
      board.tell(step: const BlockStartStep('CHECKOUT'), done: 14, of: 24, progress: 0.52, secondsLeft: 120);
      await settle(tester);
      expect(tester.takeException(), isNull);
      final line = tester.getRect(find.byKey(_line));
      final stop = tester.getRect(find.byKey(const Key('assistant-start-stop')));
      final step = tester.getRect(_in(_line, 'Getting the repositories, read only · 14 of 24'));
      expect(line.expandToInclude(stop).expandToInclude(step), line, reason: 'all of it stands in the line');
      expect(stop.top >= step.bottom, size.width < 600, reason: 'the button goes below the text where it is narrow');
      board.tell(failed: true, detail: 'A long reason of the machine. ' * 12);
      await settle(tester);
      await board.judge(tester);
      expect(tester.takeException(), isNull);
      expect(
        tester
            .renderObject<RenderParagraph>(
              find.descendant(of: find.byKey(_line), matching: find.textContaining('A long reason')),
            )
            .didExceedMaxLines,
        isFalse,
      );
    });
  }

  // Harm: a person who cannot see the line is not told that the assistant is ready.
  testWidgets('the line is a status a screen reader tells', (tester) async {
    final semantics = tester.ensureSemantics();
    final board = await _show(tester);
    await _start(tester, 'Words');
    board.run();
    await settle(tester);
    expect(tester.getSemantics(find.byKey(_line)), isSemantics(isLiveRegion: true));
    semantics.dispose();
  });

  // Harm: a folded column hides that an assistant waits.
  testWidgets('a folded column shows the state too', (tester) async {
    final board = await _show(tester);
    await _start(tester, 'Words');
    board.run();
    await settle(tester);
    final fold = find.byWidgetPredicate((widget) => widget.key.toString().contains('planning-fold-phase'));
    await tester.tap(fold.first);
    await settle(tester);
    expect(tester.takeException(), isNull);
    expect(_hover(tester), contains('Ready, open its terminal'));
  });

  StartedTask answer(String state, {String key = 'k', String? waitsOn}) =>
      StartedTask(offer: key, key: key, state: state, waitsOn: waitsOn);

  // Harm: the person unlocks the vault, and the board says for good that it waits for it.
  testWidgets('a waiting start is asked of the planner again after a while', (tester) async {
    final board = await _show(tester);
    board.source.waitsOn = StartedTaskWaitsOn.vaultLocked;
    await _start(tester, 'Words');
    expect(find.byKey(const Key('planning-assistant-waits')), findsOneWidget);
    final reads = board.source.reads;
    board.source.last = answer(StartedTaskState.starting, key: board.source.key);
    await tester.pump(const Duration(seconds: 19));
    expect(board.source.reads, reads, reason: 'not before the period is over');
    await tester.pump(const Duration(seconds: 2));
    await settle(tester);
    expect(board.source.reads, reads + 1);
    expect(_in(_line, 'Assistant is starting'), findsOneWidget);
    board.tell();
    await settle(tester);
    await tester.pump(const Duration(minutes: 5));
    expect(board.source.reads, reads + 1, reason: 'the machine lists it now, so nobody asks the planner');
  });

  // Harm: the person reads that a sign-in is missing and finds no way to it, or is told to start again after it.
  testWidgets('a start that waits for a sign-in names the agent and opens its sign-in', (tester) async {
    final board = await _show(tester);
    board.source.waitsOn = StartedTaskWaitsOn.signInNeeded;
    await _start(tester, 'Words');
    expect(
      _in(
        _line,
        'The assistant waits: Claude Code is not signed in on this machine. It starts by itself after '
        'the sign-in.',
      ),
      findsOneWidget,
    );
    expect(_in(_line, 'Sign in to Claude Code'), findsOneWidget);
    expect(_hover(tester), contains('Assistant waits'), reason: 'the button says what the line says');
    await _tap(tester, const Key('assistant-start-remedy'));
    expect(board.window.signedIn, ['claude']);
    board.tell();
    await settle(tester);
    expect(_in(_line, 'Assistant is starting'), findsOneWidget, reason: 'it goes on by itself');
    expect(board.source.asked, hasLength(1), reason: 'nobody started a second one');
  });

  // Harm: a second window offers a start that is under way and begins another assistant.
  for (final (name, last, listed, taken) in [
    ('being started and listed', answer(StartedTaskState.starting), true, true),
    ('being started and not listed', answer(StartedTaskState.starting), false, true),
    ('waiting for the vault', answer(StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.vaultLocked), false, true),
    ('waiting for a key', answer(StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.noCertifiedKey), false, false),
    ('started', answer(StartedTaskState.started), true, false),
  ]) {
    void given(FakeMachineStarts window) =>
        window.starts.value = [if (listed) const BlockStart(id: 's1', project: 'demo', callerKey: 'k')];

    testWidgets('a newest start $name is ${taken ? '' : 'not '}shown as the board opens', (tester) async {
      final board = await _show(
        tester,
        given: (source, window) {
          source.last = last;
          given(window);
        },
      );
      expect(find.byKey(_line), taken ? findsOneWidget : findsNothing);
      board.source.key = 'k';
      board.run();
    });

    testWidgets('a newest start $name ${taken ? 'takes the place of' : 'leaves'} the wizard on the press', (
      tester,
    ) async {
      final board = await _show(tester);
      board.source.last = last;
      given(board.window);
      await _tap(tester, _button);
      expect(board.wizards.titles, hasLength(taken ? 0 : 1));
      expect(find.byKey(_line), taken ? findsOneWidget : findsNothing);
      board.source.key = 'k';
      board.run();
    });
  }
}

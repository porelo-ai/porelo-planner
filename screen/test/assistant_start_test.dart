import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show StartedTask, StartedTaskState, StartedTaskWaitsOn, TaskRefusal;
import 'package:porelo_planning/src/plans/assistant_start.dart';

import 'support/fake_machine_starts.dart';

StartedTask _answer({String key = 'k', String state = StartedTaskState.starting, String? waitsOn, String? container}) =>
    StartedTask(offer: key, key: key, state: state, waitsOn: waitsOn, container: container);

BlockStart _start({
  String id = 's1',
  String project = 'demo',
  String key = 'k',
  bool failed = false,
  BlockStartStep? step,
  int? done,
  int? of,
  double progress = 0,
  int? secondsLeft,
  String reason = '',
  String detail = '',
  String? refusal,
  Map<String, Object?> parameters = const {},
}) => BlockStart(
  id: id,
  project: project,
  callerKey: key,
  failed: failed,
  step: step,
  done: done,
  of: of,
  progress: progress,
  secondsLeft: secondsLeft,
  reason: reason,
  detail: detail,
  refusal: refusal,
  parameters: parameters,
);

BlockTaskRow _row({String project = 'demo', String key = 'k', bool running = true, String name = 'c'}) => BlockTaskRow(
  task: BlockTask(machine: 'm', project: project, name: name),
  name: 'assistant',
  running: running,
  callerKey: key,
);

void main() {
  late FakeMachineStarts window;
  late AssistantStart start;

  setUp(() {
    window = FakeMachineStarts();
    start = AssistantStart('demo');
  });
  tearDown(() => start.dispose());

  void take(StartedTask answer) => start.take(answer, window: window);

  /// Has the planner say that the start is refused for good.
  void end([String name = 'Unknown']) => start.hear(
    StartedTask(
      offer: 'k',
      key: 'k',
      state: StartedTaskState.refused,
      refusal: TaskRefusal(name: name, parameters: const {}, detail: ''),
    ),
  );

  // Harm: the person reads that nothing started and starts a second one, while the first waits and goes on by itself.
  test('a try that was refused is no end until the planner says so', () async {
    var certified = 0;
    Future<void> certify() async {
      certified++;
      start.certified('k');
    }

    start.take(_answer(), window: window, certify: certify);
    window.starts.value = [
      _start(id: 'a', failed: true, refusal: 'SignInNeeded', parameters: const {'agent': 'claude'}),
    ];
    expect([start.state, start.undecided], [AssistantStartState.starting, true]);
    start.hear(
      const StartedTask(
        offer: 'k',
        key: 'k',
        state: StartedTaskState.waiting,
        waitsOn: StartedTaskWaitsOn.signInNeeded,
        signInAgent: 'claude',
      ),
    );
    expect([start.state, start.undecided], [AssistantStartState.waiting, false]);
    expect(start.waitWords, contains('is not signed in on this machine'));
    expect(start.toldByPlanner, isTrue, reason: 'the planner is asked on, since the start goes on by itself');

    // After the sign-in the next try finds no key, and nobody was asked for one before.
    window.starts.value = [_start(id: 'b')];
    expect(start.state, AssistantStartState.starting);
    window.starts.value = [_start(id: 'b', failed: true, refusal: 'NoCertifiedKey')];
    expect([start.state, start.undecided], [AssistantStartState.starting, true]);
    start.hear(_answer(state: StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.noCertifiedKey));
    expect(start.state, AssistantStartState.waiting);
    expect(start.waitWords, contains('needs a key that you certify'));
    expect(start.remedy?.label, 'Certify again');
    await start.remedy!.run();
    expect([certified, start.state], [1, AssistantStartState.starting]);
  });

  // Harm: a start the person stopped goes on by itself, is told as ready, and spends what they meant to save.
  test('another try of a stopped start is stopped too', () async {
    take(_answer());
    window.starts.value = [_start(id: 'a')];
    await start.stop();
    window.starts.value = const [];
    expect(start.state, AssistantStartState.none);
    window.starts.value = [_start(id: 'b')];
    await pumpEventQueue();
    expect(window.stopped, ['a', 'b']);
    window.starts.value = [_start(id: 'b')];
    await pumpEventQueue();
    expect(window.stopped, ['a', 'b'], reason: 'each try is stopped once');
    window.starts.value = const [];
    expect(start.state, AssistantStartState.none);
  });

  // Harm: the person stops the start and reads in red that it did not start.
  test('a refusal that says the start was stopped is no failure', () {
    take(_answer());
    start.hear(
      const StartedTask(
        offer: 'k',
        key: 'k',
        state: StartedTaskState.refused,
        refusal: TaskRefusal(name: 'StartFailed', parameters: {'reason': 'start_stopped'}, detail: 'stopped'),
      ),
    );
    expect(start.state, AssistantStartState.none);
  });

  // Harm: the last reason is not the one the person has to put right.
  test('a refusal the planner tells later wins over an older try', () {
    take(_answer());
    window.starts.value = [
      _start(failed: true, refusal: 'SignInNeeded', parameters: const {'agent': 'claude'}),
    ];
    end('VaultLocked');
    expect(start.failure, 'The words of VaultLocked.');
  });

  // Harm: a first start is refused for the key, and the one that runs after it shows no step to its end.
  test('a start refused for its key first shows the steps of the one that runs after it', () {
    final refused = _start(id: 'a', failed: true, detail: 'no certified key');
    window.starts.value = [refused];
    start.certified('k');
    take(_answer(state: StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.noCertifiedKey));
    expect([start.state, start.step], [AssistantStartState.starting, 'Key certified, starting again']);
    window.starts.value = [refused, _start(id: 'b', step: const BlockStartStep('CHECKOUT'), done: 2, of: 24)];
    expect([start.state, start.step], [AssistantStartState.starting, 'Getting the repositories, read only · 2 of 24']);
    start.hear(_answer(state: StartedTaskState.starting));
    expect(start.step, 'Getting the repositories, read only · 2 of 24');
    expect(start.canStop, isTrue);
  });

  // Harm: the person sees nothing while Porelo works for minutes, and starts a second assistant.
  test('a start under way tells its step, count, progress and time as the machine gives them', () {
    take(_answer());
    expect(start.state, AssistantStartState.starting, reason: 'the planner said so before the machine lists it');
    window.starts.value = [
      _start(step: const BlockStartStep('CHECKOUT'), done: 14, of: 24, progress: 0.52, secondsLeft: 100),
    ];
    expect(start.state, AssistantStartState.starting);
    expect(start.step, 'Getting the repositories, read only · 14 of 24');
    expect(start.shortStep, 'Getting the repositories');
    expect(start.progress, 0.52);
    expect(start.timeLeft, 'about 2 minutes left');
    expect(start.canStop, isTrue);
  });

  // Harm: the person trusts a figure nobody measured.
  test('what the machine does not give is not told', () {
    take(_answer());
    expect([start.step, start.progress, start.timeLeft, start.canStop], ['Accepted, not begun yet', null, null, false]);
    window.starts.value = [_start(done: 3, progress: 1.7)];
    expect(start.state, AssistantStartState.starting);
    expect(
      [start.step, start.progress, start.timeLeft],
      ['Starting', null, null],
      reason: 'no step, half a count and a figure out of range',
    );
    window.starts.value = null;
    expect(start.state, AssistantStartState.starting);
    expect(start.canStop, isFalse, reason: 'nobody knows the start now');
  });

  // Harm: another project's start or another starter's reads as this assistant.
  test('a start or task of another project or key is not taken for it', () {
    take(_answer());
    window.starts.value = [
      _start(project: 'other', step: const BlockStartStep('AGENT'), progress: 0.9),
      _start(key: 'else', failed: true),
    ];
    window.tasks.value = [_row(project: 'other'), _row(key: 'else'), _row(key: '')];
    expect(start.state, AssistantStartState.starting);
    expect(start.progress, isNull);
  });

  // Harm: the line goes between the start's end and its task, and the person begins a second one.
  test('the task listed makes it ready without a gap', () {
    take(_answer());
    window.starts.value = [_start()];
    final seen = <AssistantStartState>[];
    start.addListener(() => seen.add(start.state));
    window.tasks.value = [_row()];
    window.starts.value = const [];
    expect(seen.toSet(), {AssistantStartState.ready});
    window.tasks.value = null;
    expect(start.state, AssistantStartState.ready, reason: 'not known now is no end');
  });

  // Harm: a terminal opens unasked, or the way to it stays after it was gone.
  test('the terminal opens on the press alone, and then nothing more is shown', () {
    take(_answer(state: StartedTaskState.started, container: 'c'));
    window.tasks.value = [_row(key: '')];
    expect(start.state, AssistantStartState.ready, reason: 'its container names it where no key is kept');
    expect(window.opened, isEmpty);
    start.openTerminal();
    expect(window.opened, ['c']);
    window.tasks.value = [_row()];
    expect(start.state, AssistantStartState.none);
  });

  // Harm: the button does nothing and does not say why.
  test('a terminal that cannot be opened is said and stays offered', () {
    window
      ..notOpen = 'The machine is not reached.'
      ..tasks.value = [_row()];
    take(_answer());
    start.openTerminal();
    expect(
      [start.state, start.problem, window.opened],
      [AssistantStartState.ready, 'The machine is not reached.', isEmpty],
    );
  });

  // Harm: a way is offered into a task that is gone.
  for (final (name, rows) in [
    ('gone', <BlockTaskRow>[]),
    ('down', [_row(running: false)]),
  ]) {
    test('a ready one whose task is $name shows nothing more', () {
      take(_answer());
      window.tasks.value = [_row()];
      window.tasks.value = rows;
      expect(start.state, AssistantStartState.none);
    });
  }

  // Harm: a start is lost without a word, or the button never starts an assistant again.
  test('a start that left the list without a task stays until the planner tells its end', () {
    for (final (key, end, state) in [
      ('k', StartedTaskState.refused, AssistantStartState.failed),
      ('l', StartedTaskState.started, AssistantStartState.none),
    ]) {
      take(_answer(key: key));
      window.starts.value = [_start(key: key)];
      window.starts.value = const [];
      expect(
        [start.state, start.step, start.toldByPlanner],
        [AssistantStartState.starting, 'Accepted, not begun yet', true],
      );
      final last = StartedTask(
        offer: key,
        key: key,
        state: end,
        refusal: end == StartedTaskState.refused
            ? const TaskRefusal(name: 'NotStartedByPlanner', parameters: {}, detail: 'Lost.')
            : null,
      );
      start.hear(last);
      start.hear(last);
      expect(start.state, state);
    }
  });

  // Harm: a start that failed looks as if it still ran, or its reason is lost with the machine's list.
  test('a failed start says why until a new one begins', () {
    take(_answer());
    window.starts.value = [
      _start(failed: true, step: const BlockStartStep('CHECKOUT'), detail: 'intellij did not answer'),
    ];
    end();
    window.starts.value = const [];
    expect(start.state, AssistantStartState.failed);
    expect(start.failure, 'Getting the repositories, read only: intellij did not answer');
    expect(start.remedy, isNull, reason: 'the window has nothing for it');
    take(_answer(key: 'k2'));
    expect(start.state, AssistantStartState.starting);
  });

  // Harm: a raw code of the machine stands before the person.
  test('a failure without words says that, never its code', () {
    take(_answer());
    window.starts.value = [_start(failed: true, reason: 'process_gone')];
    end();
    expect(start.failure, isNot(contains('process_gone')));
    expect(start.failure, isNotEmpty);
  });

  // Harm: the person reads what is wrong and finds no way to put it right.
  test('a refused sign-in names the agent in words and opens its sign-in', () async {
    start.take(_answer(), window: window, typed: (words: 'w', agent: 'claude', agentWords: 'Claude Code', model: ''));
    window.starts.value = [
      _start(failed: true, refusal: 'SignInNeeded', parameters: const {'agent': 'claude'}),
    ];
    end('SignInNeeded');
    expect(start.failure, 'Claude Code is not signed in on this machine, so nothing was started.');
    expect(start.remedy?.label, 'Sign in to Claude Code');
    await start.remedy!.run();
    expect(window.signedIn, ['claude']);
  });

  test('a locked vault offers its unlock', () async {
    take(_answer());
    window.starts.value = [_start(failed: true, refusal: 'VaultLocked', parameters: const {})];
    end('VaultLocked');
    await start.remedy!.run();
    expect(window.unlocked, 1);
  });

  // Harm: the person stopped it, and it reads as a failure.
  test('a stopped start shows nothing more', () async {
    take(_answer());
    window.starts.value = [_start(failed: true, reason: 'start_stopped')];
    expect(start.state, AssistantStartState.none);
    take(_answer(key: 'k2'));
    window.starts.value = [_start(id: 's2', key: 'k2')];
    await start.stop();
    expect(window.stopped, ['s2']);
    window.starts.value = [_start(id: 's2', key: 'k2', failed: true, reason: 'start_stopped')];
    expect(start.state, AssistantStartState.none);
  });

  // Harm: the person believes it stopped while it goes on.
  test('a refused stop is said and the start stays', () async {
    window.stopRefusal = const BlockRefusal('NoSuchStart', 'It ended already.');
    take(_answer());
    window.starts.value = [_start()];
    await start.stop();
    expect([start.state, start.problem, start.busy], [AssistantStartState.starting, 'It ended already.', false]);
  });

  // Harm: the person waits for a start that waits for them.
  test('a waiting start says what for, and goes on once the machine lists it', () {
    window.starts.value = [_start(failed: true, refusal: 'VaultLocked', parameters: const {})];
    take(_answer(state: StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.vaultLocked));
    expect(start.state, AssistantStartState.waiting, reason: 'what was refused before the answer is what it waits for');
    expect(start.waitWords, contains('Porelo-Vault is locked'));
    expect(start.canStop, isFalse);
    window.starts.value = [_start(id: 's2')];
    expect(start.state, AssistantStartState.starting);
  });

  // Harm: a start whose key the person declined blocks the next one for good.
  test('a start that waits for a key is under way only once the key is certified', () {
    take(_answer(state: StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.noCertifiedKey));
    expect(start.state, AssistantStartState.none);
    start.certified('k');
    expect(start.state, AssistantStartState.starting);
  });

  // Harm: the person certified a key, the start still finds none, and nobody ever says so.
  test('a start that still finds no key after one was certified says so', () {
    final waits = _answer(state: StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.noCertifiedKey);
    take(waits);
    start.certified('k');
    start.hear(waits);
    expect(start.state, AssistantStartState.starting, reason: 'the planner may not have tried the new key yet');
    start.hear(waits);
    expect([start.state, start.waitWords], [AssistantStartState.waiting, contains('found no certified key')]);
    start.hear(_answer());
    expect(start.state, AssistantStartState.starting);
  });

  // Harm: a window that tells no starts blocks the button for good, since the end never comes.
  test('without the machine\'s starts only a wait is told', () {
    start.take(_answer(state: StartedTaskState.started, container: 'c'));
    expect(start.state, AssistantStartState.none);
  });

  // Harm: text of the machine turns the line's words around.
  test('text of the machine is shown without control characters', () {
    take(_answer());
    window.starts.value = [_start(failed: true, detail: 'a\u202eb')];
    end();
    expect(start.failure, 'ab');
  });

  // Harm: a list that is not read yet reads as an end, and the person begins a second assistant.
  test('a gap in the lists keeps it starting, without figures and without Stop', () {
    take(_answer());
    window.starts.value = [_start(progress: 0.5)];
    for (final (starts, tasks) in [(null, const <BlockTaskRow>[]), (const <BlockStart>[], null), (null, null)]) {
      window.tasks.value = tasks;
      window.starts.value = starts;
      expect(
        [start.state, start.progress, start.canStop, start.toldByPlanner],
        [AssistantStartState.starting, null, false, true],
      );
    }
  });

  // Harm: the bar runs on beside a task that waits for the person.
  test('a running task wins over an entry still listed', () {
    take(_answer());
    window
      ..tasks.value = [_row()]
      ..starts.value = [_start(progress: 0.9)];
    expect([start.state, start.progress, start.canStop], [AssistantStartState.ready, null, false]);
  });

  // Harm: the person presses Stop again and again, or believes it is over while it runs on.
  test('a stop is said until the machine lists the start no more', () async {
    take(_answer());
    window.starts.value = [_start()];
    await start.stop();
    expect([start.state, start.stopping, start.canStop], [AssistantStartState.starting, true, false]);
    await start.stop();
    expect(window.stopped, ['s1'], reason: 'a second press asks nothing');
    window.starts.value = const [];
    expect([start.state, start.stopping], [AssistantStartState.none, false]);
  });

  // Harm: a task that runs is hidden from the person who stopped its start too late.
  test('a task that runs by the time of the stop is ready', () async {
    take(_answer());
    window.starts.value = [_start()];
    await start.stop();
    window
      ..tasks.value = [_row()]
      ..starts.value = const [];
    expect([start.state, start.stopping], [AssistantStartState.ready, false]);
  });

  // Harm: the late answer of an old stop ends the new assistant.
  test('a stop that ends late changes nothing of a newer start', () async {
    for (final refusal in [null, const BlockRefusal('NoSuchStart', 'It ended already.')]) {
      window
        ..stopGate = Completer<void>()
        ..stopRefusal = refusal
        ..starts.value = [_start()];
      take(_answer());
      final stopping = start.stop();
      take(_answer(key: 'k2'));
      window.starts.value = [_start(id: 's2', key: 'k2')];
      window.stopGate!.complete();
      await stopping;
      expect(
        [start.state, start.stopping, start.problem, start.canStop],
        [AssistantStartState.starting, false, null, true],
      );
      window.starts.value = null;
      expect(start.state, AssistantStartState.starting, reason: 'nobody stopped this one');
    }
  });

  // Harm: the line waits for the vault for good although the planner gave up or went on.
  test('what the planner says later of the same start is taken, of another one not', () {
    take(_answer(state: StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.vaultLocked));
    start.hear(_answer(key: 'k2'));
    expect(start.state, AssistantStartState.waiting);
    start.hear(_answer());
    expect(start.state, AssistantStartState.starting);
    start.hear(
      StartedTask(
        offer: 'k',
        key: 'k',
        state: StartedTaskState.refused,
        refusal: const TaskRefusal(name: 'VaultLocked', parameters: {}, detail: ''),
      ),
    );
    expect([start.state, start.failure], [AssistantStartState.failed, 'The words of VaultLocked.']);
  });

  // Harm: an assistant that ended before the window saw it blocks the button for good.
  test('a started one that no list knows is over once the planner says so again', () {
    take(_answer(state: StartedTaskState.started, container: 'c'));
    expect(start.state, AssistantStartState.starting, reason: 'the list may be behind');
    start.hear(_answer(state: StartedTaskState.started, container: 'c'));
    expect(start.state, AssistantStartState.none);
  });

  // Harm: a model that is gone still follows the machine.
  test('it lets go of the machine at its end', () {
    final gone = AssistantStart('demo')..take(_answer(), window: window);
    gone.dispose();
    window
      ..starts.value = [_start()]
      ..tasks.value = [_row()];
    expect(gone.state, AssistantStartState.starting, reason: 'it heard nothing more');
  });
}

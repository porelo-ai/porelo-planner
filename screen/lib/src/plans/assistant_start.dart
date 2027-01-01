import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show StartedTask, StartedTaskState, StartedTaskWaitsOn;

import '../board/planning_board.dart' show planningFailureWords;
import '../shared/client.dart';
import '../shared/reading.dart';
import 'start_hooks.dart';
import 'story_work_order.dart';

/// Where the person's assistant is between its start and its terminal.
enum AssistantStartState {
  /// Nothing to show.
  none,

  /// It is being started.
  starting,

  /// The planner offered it, and Porelo starts it once the person did something there.
  waiting,

  /// It runs, and the person has not opened its terminal yet.
  ready,

  /// Its start failed.
  failed,
}

/// What the person typed for a start, so that it can be opened again with it.
typedef AssistantTyped = ({String words, String? agent, String agentWords, String model});

/// The button that puts a failed start right.
typedef AssistantRemedy = ({String label, Future<void> Function() run});

/// The start of the person's assistant in one project: what the planner answered, joined by its key with the starts and
/// tasks of the machine it runs on. Nothing here moves by itself: each change comes from the machine, the planner or
/// the person.
class AssistantStart extends ChangeNotifier {
  /// The assistant of [project], none until [take].
  AssistantStart(this.project);

  /// The project.
  final String project;

  StartedTask? _answer;

  /// The machine it runs on, as the window tells it; null where the window tells none.
  MachineStarts? get window => _window;
  MachineStarts? _window;

  /// The key of the start taken last; null before one.
  String? get key => _answer?.key;

  /// The start as the machine lists it, or listed it last where it failed.
  BlockStart? _entry;

  /// Whether its task was known to stand, so that missing from both lists means it is over.
  bool _seen = false;

  /// The task, once it ran.
  BlockTask? _task;

  /// Whether nothing more is shown of this start.
  bool _over = false;

  /// Whether the machine took the person's stop.
  bool _stopped = false;

  /// The try the person's stop was sent for.
  String? _stoppedTry;
  bool _disposed = false;

  /// What the person typed for it; null where this window did not ask for it.
  AssistantTyped? get typed => _typed;
  AssistantTyped? _typed;

  /// The story without issues whose pre-analysis it is; null for an assistant of no story, and where this window did
  /// not ask for it.
  String? get story => _story;
  String? _story;

  /// Why the last press on it did nothing, in words; null once it goes on.
  String? get problem => _problem;
  String? _problem;

  /// Whether a press on it is under way.
  bool get busy => _busy;
  bool _busy = false;

  /// Whether the person stopped it and the machine still lists it.
  bool get stopping => _stopping && state == AssistantStartState.starting;
  bool _stopping = false;

  /// The key of the start whose certificate the window made last.
  String? _certified;

  bool get _keyCertified => _certified != null && _certified == key;

  /// The key of the start whose certificate the window is making.
  String? _certifying;

  bool get _keyInWork => _certifying != null && _certifying == key;

  /// Takes that the window certifies the key the start [key] waits for, until [certifyingEnded].
  void certifying(String key) {
    _certifying = key;
    _changed();
  }

  /// Takes that the window no longer certifies the key of the start [key], whether it made it or not.
  void certifyingEnded(String key) {
    if (_certifying != key) return;
    _certifying = null;
    _changed();
  }

  /// How often the planner said after that key that the start still waits for one; the first may be older than the key.
  int _keyMissed = 0;

  /// Takes that the window certified the key the start [key] waits for, which may be told before that start is taken.
  void certified(String key) {
    _certified = key;
    _keyMissed = 0;
    _changed();
  }

  /// Whether the planner was asked for it and has not answered.
  bool get sending => _sent;
  bool _sent = false;

  /// Why the planner took no start, in words; null where it took one.
  String? _refused;

  /// Where it is.
  AssistantStartState get state {
    if (_sent) return AssistantStartState.starting;
    if (_refused != null) return AssistantStartState.failed;
    final answer = _answer;
    if (answer == null || _over) return AssistantStartState.none;
    if (_task != null) return AssistantStartState.ready;
    if (answer.refusal?.parameters['reason'] == _stoppedReason) return AssistantStartState.none;
    if (_entry case final entry?) {
      if (!entry.failed) return AssistantStartState.starting;
      if (entry.reason == _stoppedReason) return AssistantStartState.none;
      if (answer.isStarted) return AssistantStartState.failed;
      if (undecided) return AssistantStartState.starting;
    }
    if (answer.refusal != null) return AssistantStartState.failed;
    // A list that is not known says nothing of it, so only both of them together say that it is over.
    final listed = _window?.starts.value != null && _window?.tasks.value != null;
    if (_stopped || _seen && listed) return AssistantStartState.none;
    if (waitWords != null) return AssistantStartState.waiting;
    // Without the machine's starts nobody would tell its end, and without its key it begins nothing.
    final accepted = _window != null && (!answer.waitsForKey || _keyCertified || _keyInWork);
    return accepted ? AssistantStartState.starting : AssistantStartState.none;
  }

  /// Whether the machine lists a try that ended, of which the planner has not said yet whether it goes on by itself.
  bool get undecided {
    final (answer, entry) = (_answer, _entry);
    if (answer == null || entry == null || _over || _task != null) return false;
    final ended = entry.failed && entry.reason != _stoppedReason;
    return ended && entry.id != _judged && answer.refusal == null && !answer.isStarted;
  }

  /// The try that ended of which the planner said what becomes of the start.
  String? _judged;

  /// The machine's reason of a start the person stopped.
  static const _stoppedReason = 'start_stopped';

  /// Whether a change of it may be known to the planner alone, since the machine lists neither its task nor a try under
  /// way: the planner begins a new try after one that was refused for what the person can put right.
  bool get toldByPlanner =>
      _answer != null &&
      _entry?.failed != false &&
      (state == AssistantStartState.starting || state == AssistantStartState.waiting);

  /// The start under way, as the machine lists it.
  BlockStart? get _underWay => state == AssistantStartState.starting && _entry?.failed == false ? _entry : null;

  /// What it does now and how far that is, in words; null where the machine does not say.
  String? get step {
    if (_sent) return 'Checking whether it can start';
    final start = _underWay;
    if (start == null) return state == AssistantStartState.starting ? _unlistedStep : null;
    final words = _line(startStepWords(start, readOnly: true));
    final (done, of) = (start.done, start.of);
    return done == null || of == null || done < 0 || of <= 0 ? words : '$words · $done of $of';
  }

  /// What it waits for while the machine lists no try of it under way.
  String? get _unlistedStep {
    if (_keyInWork) return 'Certifying its key';
    if (_window?.starts.value == null) return null;
    // The try that found no key is no news once the key is there.
    if (undecided && !(_keyCertified && _entry?.refusal == 'NoCertifiedKey')) {
      return 'The last try ended, checking whether it goes on';
    }
    return _keyCertified ? 'Key certified, starting again' : 'Accepted, not begun yet';
  }

  /// What it does now in fewer words, for a narrow place.
  String? get shortStep => switch (_underWay) {
    final start? => _line(startStepWords(start)),
    null => null,
  };

  /// How much of the start is done, from 0 to 1; null where the machine does not say.
  double? get progress => switch (_underWay?.progress) {
    final share? when share >= 0 && share <= 1 => share,
    _ => null,
  };

  /// How long it still takes, in words; null where the machine does not say.
  String? get timeLeft => switch (_underWay) {
    final start? => startTimeLeftWords(start),
    null => null,
  };

  /// Has the window certify the key the start waits for; null where the window was asked for it already, or cannot.
  Future<void> Function()? _certify;

  /// What it waits for, where the person has to know it; null otherwise. The key a start waits for from its beginning is
  /// certified by the window at once, so it is said only where that key did not help, or where the start needs one later.
  String? get waitWords => switch (_answer?.waiting) {
    StartedTaskWaitsOn.vaultLocked => 'The assistant waits: the Porelo-Vault is locked. Unlock it in Porelo.',
    StartedTaskWaitsOn.startsHeld =>
      'The assistant waits: Porelo holds the starts on this machine. Lift the hold in Porelo.',
    StartedTaskWaitsOn.functionNotOffered =>
      'The assistant waits: this machine\'s Porelo does not offer ${_answer!.missingFunctions}.',
    StartedTaskWaitsOn.conversationUnreachable =>
      'The assistant waits: its chat cannot be reached. The planner tries again by itself.',
    StartedTaskWaitsOn.notReleased => 'The assistant waits: this machine holds no release for it.',
    StartedTaskWaitsOn.memoryShort =>
      'The assistant waits: too little of your memory on the host is free. The planner tries again by '
          'itself.',
    StartedTaskWaitsOn.noCertifiedKey when _keyMissed > 1 && !_keyInWork =>
      'The assistant waits: this machine found no certified key for it, although one was certified.',
    StartedTaskWaitsOn.noCertifiedKey when _certify != null && !_keyCertified && !_keyInWork =>
      'The assistant waits: it needs a key that you certify. It starts by itself after that.',
    StartedTaskWaitsOn.signInNeeded =>
      'The assistant waits: ${_line(_wordsOf(_answer!.signInAgent!))} is not signed in on this machine. '
          'It starts by itself after the sign-in.',
    _ => null,
  };

  /// Why it failed, in words; never the machine's own name of a reason.
  String get failure {
    if (_refused case final words?) return _line(words);
    final entry = _ended;
    final said = [entry?.detail, entry?.step?.cause, _answer?.refusal?.detail];
    final detail = said.where((words) => words != null && words.trim().isNotEmpty).firstOrNull;
    if (_refusal case (final name, final parameters)) {
      return _line(
        _window?.refusedWords(name, parameters: parameters, detail: detail, agentLabel: _agentWords(parameters)) ??
            planningFailureWords(PlanningRefusal(name, parameters, detail ?? '')),
      );
    }
    final words = detail == null ? 'Porelo did not say why.' : _line(detail);
    return entry?.step == null ? words : '${_line(startStepWords(entry!, readOnly: true))}: $words';
  }

  /// The try it ended with, as the machine lists it; null where the planner names another refusal, which came later.
  BlockStart? get _ended => switch ((_entry?.refusal, _answer?.refusal?.name)) {
    (final listed?, final told?) when listed != told => null,
    _ => _entry,
  };

  /// The name and the parameters of the refusal it ended with.
  (String, Map<String, Object?>)? get _refusal => switch ((_ended, _answer?.refusal)) {
    (BlockStart(refusal: final name?, :final parameters), _) => (name, parameters),
    (null, final refusal?) => (refusal.name, refusal.parameters),
    _ => null,
  };

  /// The refused agent in words, where the person chose that one.
  String? _agentWords(Map<String, Object?> parameters) => _chosenWords(_agentOf(parameters));

  String? _chosenWords(String? agent) => _typed != null && agent == _typed!.agent ? _typed!.agentWords : null;

  String _wordsOf(String agent) => _chosenWords(agent) ?? agent;

  static String? _agentOf(Map<String, Object?> parameters) => switch (parameters['agent']) {
    final String agent when agent.isNotEmpty => agent,
    _ => null,
  };

  /// What puts a failure right, or ends the wait for a sign-in; null where the window has nothing for it.
  AssistantRemedy? get remedy {
    final window = _window;
    if (window == null) return null;
    if (state == AssistantStartState.waiting) {
      return switch ((_answer?.signInAgent, _certify)) {
        (final agent?, _) => _signIn(window, agent),
        (null, final certify?) when _answer!.waitsForKey && !_keyCertified => (
          label: 'Certify again',
          run: () => _press(() async {
            // One the window refuses is said on the board, which offers it again and lets another assistant begin.
            await certify();
            if (_story == null) _certify = null;
          }),
        ),
        _ => null,
      };
    }
    if (state != AssistantStartState.failed) return null;
    switch (_refusal) {
      case ('SignInNeeded', final parameters):
        final agent = _agentOf(parameters);
        return agent == null ? null : _signIn(window, agent);
      case ('VaultLocked', _):
        return (label: 'Unlock the vault', run: () => _press(window.unlockVault));
      default:
        return null;
    }
  }

  AssistantRemedy _signIn(MachineStarts window, String agent) => (
    label: 'Sign in to ${_line(_wordsOf(agent))}',
    run: () => _press(() => window.signIn(agent, label: _chosenWords(agent))),
  );

  /// Whether it can be stopped now: only a start the machine lists can, and once.
  bool get canStop => _underWay != null && !_stopping;

  /// Takes that the planner of the machine [window] tells is asked for a start with what the person [typed], until
  /// [take], [refuse] or [forget] says what became of it; [story] as [AssistantStart.story].
  void send(AssistantTyped typed, {MachineStarts? window, String? story}) {
    _unlisten();
    _answer = null;
    _window = window;
    _anew(typed, story);
    _sent = true;
    _changed();
  }

  /// Takes [words] as why the planner took no start.
  void refuse(String words) {
    _sent = false;
    _refused = words;
    _changed();
  }

  /// Takes that nothing is shown here of the start asked for.
  void forget() {
    _sent = false;
    _changed();
  }

  void _anew(AssistantTyped? typed, String? story) {
    _entry = null;
    _seen = false;
    _task = null;
    _over = false;
    _stopped = false;
    _stoppedTry = null;
    _stopping = false;
    _keyMissed = 0;
    _problem = null;
    _sent = false;
    _refused = null;
    _judged = null;
    _certify = null;
    _typed = typed;
    _story = story;
  }

  /// Takes [answer] of the planner, whose machine [window] tells; an answer of another key begins anew, with what the
  /// person [typed] for it; [story] as [AssistantStart.story]. A refused one shows as failed. [certify] has the window
  /// certify a key the start turns out to need later.
  void take(
    StartedTask answer, {
    MachineStarts? window,
    AssistantTyped? typed,
    String? story,
    Future<void> Function()? certify,
  }) {
    _unlisten();
    if (answer.key != _answer?.key) _anew(typed, story);
    _certify = certify;
    _answer = answer;
    _window = window;
    window?.starts.addListener(_look);
    window?.tasks.addListener(_look);
    _read();
    _judge();
    _changed();
  }

  /// Takes that the planner's answer says what becomes of the try listed now; "starting" may be older than its end.
  void _judge() {
    if (_answer!.state != StartedTaskState.starting) _judged = _entry?.id;
  }

  /// Takes that the planner made another start since, so it tells nothing more of this one.
  void replaced() {
    if (!toldByPlanner) return;
    _over = true;
    _changed();
  }

  /// Takes what the planner says later of the same start; what it says of another one changes nothing.
  void hear(StartedTask later) {
    final answer = _answer;
    if (answer == null || later.key != answer.key) return;
    // Porelo made the task a while ago, so one that is listed nowhere has ended.
    if (answer.isStarted && later.isStarted) _seen = true;
    final before = state;
    _keyMissed = _keyCertified && later.waitsForKey ? _keyMissed + 1 : 0;
    _answer = later;
    _read();
    _judge();
    if (state != before) _problem = null;
    _changed();
  }

  /// Stops the start, which goes on where the machine refuses that.
  Future<void> stop() async {
    if (!canStop) return;
    final id = _entry!.id;
    final (key, window) = (this.key, _window!);
    _stopping = true;
    _stoppedTry = id;
    try {
      await _press(() async {
        await window.stop(id);
        if (this.key == key) _stopped = true;
      });
    } finally {
      if (this.key == key && !_stopped) _stopping = false;
      _changed();
    }
  }

  /// Opens its terminal, after which nothing more is shown of it; why it could not be stands in [problem].
  void openTerminal() {
    final (window, task) = (_window, _task);
    if (window == null || task == null || _over) return;
    try {
      _problem = window.whyNotOpen(task);
      if (_problem == null) {
        window.openTerminal(task);
        _over = true;
      }
    } catch (error) {
      _problem = planningFailureWords(error);
    }
    _changed();
  }

  /// Runs [act] once at a time; what it is refused with stands in [problem], unless the start went on meanwhile.
  Future<void> _press(Future<void> Function() act) async {
    if (_busy) return;
    final (key, before) = (this.key, state);
    _busy = true;
    _problem = null;
    _changed();
    try {
      await act();
    } catch (error) {
      if (this.key == key && state == before) _problem = planningFailureWords(error);
    } finally {
      _busy = false;
      _changed();
    }
  }

  void _look() {
    final (state, entry) = (this.state, _entry);
    _read();
    if (_stopped && _entry?.failed == false && _entry!.id != _stoppedTry) {
      // The person stopped the start, so another try of it is stopped too; one that cannot be is shown.
      _stopped = false;
      _stopping = false;
      unawaited(stop());
    }
    if (this.state != state) _problem = null;
    // The machine's lists change for every other task too.
    if (this.state != state || !identical(_entry, entry)) _changed();
  }

  void _read() {
    _readTask();
    final mine = _window?.starts.value?.where((start) => start.project == project && start.callerKey == key);
    final now = mine?.where((start) => !start.failed).lastOrNull ?? mine?.lastOrNull;
    if (now != null) {
      _entry = now;
    } else if (_entry?.failed != true) {
      _entry = null;
    }
  }

  void _readTask() {
    final rows = _window?.tasks.value?.where(_isMine);
    if (rows == null) return;
    if (rows.isNotEmpty) _seen = true;
    final up = rows.where((row) => row.running && row.agentEnd == null).firstOrNull;
    if (up != null) {
      _task = up.task;
    } else if (_task != null || rows.any((row) => row.agentEnd != null)) {
      _over = true;
    }
  }

  /// Whether [row] is this start's task: by its key, or by its container where the machine keeps no key.
  bool _isMine(BlockTaskRow row) =>
      row.task.project == project &&
      (row.callerKey.isEmpty
          ? row.task.name == (_answer!.container ?? _entry?.container)
          : row.callerKey == _answer!.key);

  static String _line(String text) => planningShown(text, multiline: false);

  void _unlisten() {
    _window?.starts.removeListener(_look);
    _window?.tasks.removeListener(_look);
  }

  void _changed() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _unlisten();
    super.dispose();
  }
}

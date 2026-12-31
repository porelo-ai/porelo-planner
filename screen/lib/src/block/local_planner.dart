import 'dart:async';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectRow;

import '../shared/client.dart';
import '../shared/http/planner_connection.dart';
import '../shared/planning_limits.dart';
import '../shared/planning_machines.dart';
import 'planner_build.dart';
import 'planner_log_level.dart';
import 'planner_project_list.dart';
import 'planner_service.dart';
import '../plans/planning_client.dart';
import '../board/http_tracker_source.dart';
import '../plans/http_planner_source.dart';

/// What the planning place says where [machine] has no planner service: what the planner is, and that a task needs none.
String plannerNotInstalled(String machine) =>
    'The planner is not installed on $machine. It shows your project\'s stories and issues as a board and plans the '
    'agents\' work. You do not need it to start a task.';

/// What the planning place says where the planner's service is installed but does not run.
const plannerServiceStopped = 'The planner is installed, but it does not run. Start it to plan here.';

/// What the planning place says where the planner's service is installed and its last run failed.
const plannerServiceFailed = 'The planner is installed, but its last run failed. Start it again to plan here.';

/// What the planning place says while the planner's service runs but its socket does not answer yet.
const plannerServiceComing = 'The planner runs, but it does not answer yet.';

/// What the planning place says where the planner did not start for a folder, [refusal] naming it and what to do.
String plannerServiceRefused(String refusal) =>
    'The planner is installed, but it does not start because of a folder. Mend the folder, then start the planner '
    'again to plan here.\n\n$refusal';

/// Where the planner's own words of a run are found.
const plannerJournal = '`journalctl --user -u porelo-planner` on that machine shows what the planner says.';

/// What the person is told before the planner's service is started for good: what then stays running and open, and
/// how to stop it again.
const plannerServiceStartWords =
    'Porelo starts the porelo-planner service now and at every sign-in, and lets this account linger: its services, '
    'the planner among them, then start with the machine and keep running while nobody is signed in.\n\n'
    'A Porelo-Vault unlocked without --for then stays open until it is locked with porelo vault lock or the machine '
    'restarts, also while nobody is signed in. This window\'s own unlock opens it without --for.\n\n'
    'To stop it again: systemctl --user disable --now porelo-planner, then loginctl disable-linger "\$(id -un)".';

/// What the planning place says while the window looks for the planner or waits for the one it started.
const plannerLookedFor = 'Looking for porelo-planner…';

/// What the planning place says while this computer's Porelo has not given the limits the planner follows.
const plannerWaitsForLimits =
    'Planning waits until this computer\'s Porelo gives its limits and the person\'s settings, which the planner '
    'follows; its machine\'s details say why they are not given.';

/// Opens the planner's board reads over the sockets [open] gives.
typedef OpenPlanner = PlannerConnection Function({required PlannerOpen open});

/// Holds the window's way to this computer's planner, such as [BlockHost.connect] to its socket: throws a
/// [BlockRefusal] where the window does not connect.
typedef ConnectPlanner = Future<BlockConnection> Function();

/// The window lists no machine for the planner: it asks for the machine, and a planner for a machine that is gone is
/// asked for no more.
class PlannerMachineGone extends BlockRefusal {
  /// Says that the window lists no machine for the planner.
  const PlannerMachineGone() : super('MachineGone', 'The window lists no machine for this planner.');
}

/// The window has not listed the planner's machine yet, which it may still do.
class PlannerMachineNotListed extends BlockConnectRefused {
  /// Says that the window lists no machine for the planner yet.
  const PlannerMachineNotListed()
    : super(BlockConnectFailure.unreachable, 'unreachable', 'The window lists no machine for this planner yet.');
}

/// A planning client that may not have reached its planning yet, and says why.
abstract interface class PlanningReach implements Listenable {
  /// What the planning place says instead of a board, or null once planning is reached.
  String? get notReached;

  /// The technical words behind [notReached], which the planning place shows folded; null where there are none.
  String? get notReachedDetails;

  /// Tries again to reach planning, as when the person refreshes.
  Future<void> reach();
}

/// A planner that runs as the account's user service: the block starts none of its own, and offers the service's own
/// commands.
abstract interface class OffersThePlannerService implements PlanningReach {
  /// Where the service stood when last read; null before it was read.
  PlannerServiceState? get serviceState;

  /// The command that installs the package on this distribution, typed into a terminal for the person; null where the
  /// service is there, or this distribution is none the package is built for.
  String? get installLine;

  /// The running planner's version and the installed package's, where both are known and differ; null otherwise.
  ({String running, String installed})? get restartOffered;

  /// Whether [restartOffered] is the same pair a restart from the window just left answering: the restart did not
  /// change the running build, so it is not offered once more.
  bool get restartUnchanged;

  /// Whether a start or restart of the service is under way.
  bool get serviceBusy;

  /// Starts the service for good, the account lingering, as the person confirmed; answers null, or the refusal in
  /// its words.
  Future<String?> startService();

  /// Restarts the service, so the installed package runs; answers null, or the refusal in its words.
  Future<String?> restartService();
}

/// This computer's planner as the block's one provider of planning: reached through the window's connection to its
/// socket, and reached again once the window lets that connection go. It is the account's user service.
class LocalPlanner extends ChangeNotifier implements PlanningClient, PlanningReach, OffersThePlannerService {
  /// Takes the window's changes in [changes]; [connect] holds the window's way to the planner's
  /// socket. [limits] are this computer's factors as they stand, [logLevel] is the level the window logs at, and [log]
  /// writes into its log. [reached] tells whether the window reaches the planner's machine, read on each change.
  LocalPlanner({
    required this._service,
    this._changes,
    this._reached,
    this._chosen,
    required this._connect,
    OpenPlanner? open,
    this.wait = const Duration(seconds: 20),
    this.poll = const Duration(milliseconds: 200),
    this.follow = const Duration(seconds: 2),
    this.listPeriod = const Duration(seconds: 20),
    this.listUnlisted = const Duration(seconds: 1),
    String Function()? machineName,
    this._logLevel,
    this._tell,
    this._ask,
    this._limitsAsked,
    this._unplanned,
    PlanningLimits Function()? limits,
    void Function(BlockLogLevel level, String words)? log,
    this._machineId,
    Future<DateTime?> Function()? packagesChangedAt,
  }) : _packagesChangedAt = packagesChangedAt ?? _packageDatabaseChangedAt,
       _limits = limits ?? _ones,
       _write = log ?? _writesNothing,
       _machineName = machineName ?? _thisComputer,
       _given = open {
    _wasReached = _reached?.call() ?? false;
    _seenMachine = _machineId?.call();
    _changes?.addListener(notifyListeners);
    _changes?.addListener(_machineChanged);
    // The boards open and close with the planner's own list.
    projectList.addListener(notifyListeners);
  }

  /// The provider's name, shown beside its answers.
  static const name = 'porelo-planner';

  final bool Function()? _reached;

  /// Whether the window reached the planner's machine at the last change.
  bool _wasReached = false;

  /// Names the machine the planner is of as the window lists it now; null while it lists none.
  final String? Function()? _machineId;

  /// The machine last listed, kept while the window lists none.
  String? _seenMachine;

  /// Counts the machines the planner was of, so an answer asked of the one before is dropped.
  int _machines = 0;

  /// Another machine in the planner's place, as a Lima VM that becomes this computer, is asked for its own planner, and
  /// nothing of the one before stays. A machine the window has just reached is looked at in full at once, not after the
  /// wait the looks that found no planner have grown to.
  void _machineChanged() {
    if (_disposed) return;
    final now = _reached?.call() ?? false;
    final turned = now && !_wasReached;
    _wasReached = now;
    final id = _machineId?.call();
    final moved = id != null && _seenMachine != null && id != _seenMachine;
    _seenMachine = id ?? _seenMachine;
    if (moved) {
      _machines++;
      _letGo();
      _lostTimer?.cancel();
      _reaching = null;
      _serviceState = null;
      _installLine = null;
      _restartOffered = null;
      _restartedFrom = null;
      _versionsRead++;
      _running = null;
      _log = null;
      _say(plannerLookedFor);
    } else if (!turned || _source != null) {
      return;
    }
    _missed = 0;
    _lookAfter = null;
    unawaited(_lookInFull());
  }

  /// Looks once a look under way ended, which may have begun before the machine was reached.
  Future<void> _lookInFull() async {
    await _reaching;
    if (!_disposed && _source == null) await reach();
  }

  /// How long the block waits for a planner whose service it started to answer.
  final Duration wait;

  /// How often it looks for that planner meanwhile.
  final Duration poll;

  /// How often the window looks again: for a planner where none is reached, and for an installed package that
  /// changed where one is.
  final Duration follow;

  /// The shortest time between two reads of the planner's list of projects, before the limits' polling factor.
  final Duration listPeriod;

  /// The wait before the list is asked again of a planner that Porelo has not listed the projects to yet, before the
  /// limits' retries factor.
  final Duration listUnlisted;

  /// The projects the planner reached lists: null while none answers.
  late final projectList = PlannerProjectList(
    period: () => _limits().pollingOf(listPeriod),
    polls: true,
    unlisted: () => _limits().retryPauseOf(listUnlisted),
  );

  final ConnectPlanner _connect;

  /// The name of the machine the planner runs on, as a refusal names it.
  final String Function() _machineName;

  final Listenable? _changes;
  final String? Function()? _chosen;
  final OpenPlanner? _given;
  final PlanningLimits Function() _limits;
  final void Function(BlockLogLevel level, String words) _write;

  /// The account's planner service.
  final PlannerService _service;

  @override
  PlannerServiceState? get serviceState => _serviceState;
  PlannerServiceState? _serviceState;

  @override
  String? get installLine => _installLine;
  String? _installLine;

  @override
  ({String running, String installed})? get restartOffered => _restartOffered;
  ({String running, String installed})? _restartOffered;

  @override
  bool get restartUnchanged => _restartOffered != null && _restartOffered == _restartedFrom;

  /// The pair offered when the window last restarted the service, until a read offers another.
  ({String running, String installed})? _restartedFrom;

  /// When the package database stood changed at the last read of the installed version, once one was read.
  DateTime? _packagesSeen;
  bool _packagesKnown = false;

  @override
  bool get serviceBusy => _serviceBusy;
  bool _serviceBusy = false;

  /// When this computer's package database last changed, as a cheap sign that the installed version may have.
  final Future<DateTime?> Function() _packagesChangedAt;

  /// Counts the version reads, so an answer overtaken by a later read is dropped.
  int _versionsRead = 0;

  final ValueListenable<BlockLogLevel>? _logLevel;
  final TellPlannerLevel? _tell;
  final AskPlannerBuild? _ask;
  int _levelsTold = 0;

  /// Done when the level call last made is answered, so the next is sent after it.
  Future<void> _levelOnItsWay = Future<void>.value();

  /// How many level calls are on their way or waiting for one.
  int _levelsOpen = 0;

  Future<void>? _reaching;
  PlannerConnection? _source;

  /// The two sources over [_source], made anew with it.
  ({HttpTrackerSource tracker, HttpPlannerSource planner})? _sides;

  /// The window's way to the planner the source calls through.
  BlockConnection? _connection;
  Timer? _following;

  /// Looks again after a lost connection, once its wait is over.
  Timer? _lostTimer;

  /// How long the wait was that the last lost connection set, null before one was lost.
  Duration? _lostWait;

  /// How long the connection held now has stood.
  final Stopwatch _held = Stopwatch();
  bool _checking = false;

  /// How many follows in a row found no planner, and when the next one may look again.
  int _missed = 0;
  DateTime? _lookAfter;
  String? _notReached = plannerLookedFor;
  bool _disposed = false;

  @override
  String? get notReached => _notReached;

  @override
  String? get notReachedDetails => _notReachedDetails;
  String? _notReachedDetails;

  /// [notReached] with its technical words, for a place that folds nothing, such as the status line.
  String get _whyNotReached => switch ([?_notReached, ?_notReachedDetails]) {
    [] => 'porelo-planner is not reached.',
    final words => words.join(' '),
  };

  /// The log file the planner named when it was last asked: kept once that planner has gone, whose log tells why.
  String? get log => _log;

  String? _log;

  /// Finds the planner; asked while it looks, it answers that look's end, and after a failed look, it looks again.
  @override
  Future<void> reach() {
    if (_reaching case final under?) return under;
    final machine = _machines;
    return _reaching = _reach().whenComplete(() {
      if (_source == null && machine == _machines) _reaching = null;
    });
  }

  /// What the planner's source waits for: this computer's own machine asked for its factors, so it follows them from
  /// the start; null where nothing gives them.
  final Future<void> Function()? _limitsAsked;

  Future<void> _reach() async {
    final machine = _machines;
    if (_limitsAsked case final asked?) {
      var given = false;
      unawaited(
        Future<void>.delayed(Duration.zero, () {
          if (!given && machine == _machines) _say(plannerWaitsForLimits);
        }),
      );
      await asked();
      given = true;
    }
    if (_disposed || machine != _machines) return;
    final found = await _look();
    if (_disposed || machine != _machines) return;
    if (found == _Look.notRunning) return _reachTheService();
    if (found == _Look.refused || found == _Look.refusedForGood) {
      // What the service said before the refused look may no longer hold: nothing is offered from it.
      _serviceState = null;
      _installLine = null;
      notifyListeners();
    }
  }

  /// Where no planner answers: says where the account's user service stands, and offers its own commands; none is ever
  /// started here but by those. The planner is looked for again whatever the service said, so one the service started
  /// outside the block, or one run by hand, is found.
  Future<void> _reachTheService() async {
    _following ??= Timer.periodic(_limits().pollingOf(follow), (_) => unawaited(_follow()));
    final machine = _machines;
    final state = await _service.read();
    if (_disposed || machine != _machines) return;
    _serviceState = state;
    switch (state) {
      case PlannerServiceRunning():
        _installLine = null;
        _say(plannerServiceComing, details: plannerJournal);
      case PlannerServiceStopped(failed: false):
        _installLine = null;
        _say(plannerServiceStopped);
      case PlannerServiceStopped(:final refusal?):
        _installLine = null;
        _say(plannerServiceRefused(refusal), details: plannerJournal);
      case PlannerServiceStopped(failed: true):
        _installLine = null;
        _say(plannerServiceFailed, details: plannerJournal);
      case PlannerServiceMissing():
        final line = await _service.installLine();
        if (_disposed || machine != _machines) return;
        _installLine = line;
        _say(plannerNotInstalled(_machineName()));
      case PlannerServiceUnclear(:final words):
        _installLine = null;
        _say(_unreached(_machineName()), details: words);
    }
  }

  @override
  Future<String?> startService() => _serviceStep(_service.start, 'started');

  @override
  Future<String?> restartService() => _serviceStep(_service.restart, 'restarted');

  /// Runs one of the service's commands, once at a time, then looks for the planner again; busy until that look ends,
  /// so the place offers no second start while the first one's planner is waited for.
  Future<String?> _serviceStep(Future<String?> Function() step, String done) async {
    if (_serviceBusy || _disposed) return null;
    _serviceBusy = true;
    notifyListeners();
    try {
      return await _stepAndLook(step, done);
    } finally {
      _serviceBusy = false;
      if (!_disposed) notifyListeners();
    }
  }

  Future<String?> _stepAndLook(Future<String?> Function() step, String done) async {
    final machine = _machines;
    final refused = await step();
    if (_disposed || machine != _machines) return refused;
    if (refused != null) {
      // Where no planner answers, said where the place stands, beside the offer to try again. Where one answers, as
      // for a restart, its board stays: the refusal is answered to the caller, which tells the person who asked.
      if (_source == null) _say('The planner could not be $done.', details: refused);
      return refused;
    }
    _write(BlockLogLevel.info, 'The porelo-planner service was $done from the window.');
    // A restart that leaves the same pair answering did not help: the next read says so in place of the same offer.
    _restartedFrom = _restartOffered;
    _restartOffered = null;
    // systemctl took the step: the service no longer stands stopped, so nothing offers to start it meanwhile.
    _serviceState = const PlannerServiceRunning();
    notifyListeners();
    // The planner held is the one the service replaces: it is let go, and the new one reached anew. A look that hangs
    // holds the step no longer than the start's own bound.
    await _reaching?.timeout(_limits().machinesOf(wait), onTimeout: () {});
    if (_disposed || machine != _machines) return null;
    _letGo();
    _reaching = null;
    _say(plannerServiceComing);
    // systemctl answers once the unit is started, before the planner listens, and a unit that fails at once answers
    // the same: the planner is waited for within the start's bound, then the service read again.
    final waited = Stopwatch()..start();
    while (!_disposed && machine == _machines && waited.elapsed < _limits().machinesOf(wait)) {
      switch (await _look(quietly: true)) {
        case _Look.found:
          return null;
        case _Look.refusedForGood:
          // The refusal is said; waiting for a planner that is refused would only repeat it.
          return _whyNotReached;
        case _Look.notRunning || _Look.refused:
      }
      await Future<void>.delayed(_limits().pollingOf(poll));
    }
    if (_disposed || machine != _machines) return null;
    final state = await _service.read();
    if (_disposed || machine != _machines) return null;
    _serviceState = state;
    if (state case PlannerServiceStopped(:final refusal?)) {
      final words = plannerServiceRefused(refusal);
      _say(words, details: plannerJournal);
      return words;
    }
    final words =
        'The porelo-planner service was $done, but its planner did not answer within '
        '${_limits().machinesOf(wait).inSeconds} s; ${_stateWords(state)} '
        '`journalctl --user -u porelo-planner` says why.';
    _say('The planner was $done, but it did not answer in time.', details: words);
    return words;
  }

  /// Where [state] says the service stands, in one clause.
  static String _stateWords(PlannerServiceState state) => switch (state) {
    PlannerServiceRunning() => 'systemctl says it runs.',
    PlannerServiceStopped(failed: true) => 'systemctl says it failed.',
    PlannerServiceStopped() => 'systemctl says it does not run.',
    PlannerServiceMissing() => 'systemctl no longer finds it.',
    PlannerServiceUnclear(:final words) => '$words.',
  };

  /// Reads the running planner's version and the installed package's, once for each planner reached, and offers the
  /// restart only where the service runs and its planner is an older build than the package: a planner newer than the
  /// package is never restarted to it. One account's planners share one socket and lock, so while the service runs,
  /// the planner that answers is the service's: a planner run by hand holds the lock, and the service's start fails.
  Future<void> _readTheVersions() async {
    final read = ++_versionsRead;
    // Kept, so a follow reads the installed version again only once the package database changed since.
    _packagesSeen = await _packagesChangedAt();
    _packagesKnown = true;
    final (running, installed, state) = await (build(), _service.installedVersion(), _service.read()).wait;
    if (_disposed || read != _versionsRead) return;
    _serviceState = state;
    _running = running;
    _log = running?.log ?? _log;
    _runningRead = true;
    final offered = switch ((running?.version, installed, state)) {
      (final running?, final installed?, PlannerServiceRunning(mainPid: _?))
          when plannerVersionOlder(running, installed) == true =>
        (running: running, installed: installed),
      _ => null,
    };
    final changed = offered != _restartOffered;
    _restartOffered = offered;
    if (offered != _restartedFrom) _restartedFrom = null;
    // Told also where the offer stays as it was, since the service's state was read anew.
    if (changed && offered != null) {
      _write(
        BlockLogLevel.info,
        'The porelo-planner service runs ${offered.running}, older than the package installed, ${offered.installed}; '
        'the planning place offers its restart.',
      );
    }
    notifyListeners();
  }

  /// Connects to the planner through the window; only a machine that serves no such socket means no planner runs,
  /// every other failure is said, but [quietly] where the board of the planner found still stands and says what
  /// fails. A refusal that no new try mends is said whatever [quietly] says, and ends the looking again.
  Future<_Look> _look({bool quietly = false}) async {
    final BlockConnection connection;
    final machine = _machines;
    final name = _machineName();
    try {
      connection = await _connect();
    } on PlannerMachineNotListed catch (unlisted) {
      if (machine != _machines) return _Look.refused;
      return _refused(unlisted.words, quietly, forGood: false, plain: true);
    } on BlockConnectRefused catch (refused) {
      if (machine != _machines) return _Look.refused;
      if (refused.failure == BlockConnectFailure.absent) return _Look.notRunning;
      return _refused(
        plannerRefusalOf(refused, machine: name).description,
        quietly,
        forGood: switch (refused.failure) {
          BlockConnectFailure.refused || BlockConnectFailure.notProven || BlockConnectFailure.wrongUse => true,
          BlockConnectFailure.unreachable || BlockConnectFailure.absent => false,
        },
      );
    } on PlannerMachineGone catch (gone) {
      if (machine != _machines) return _Look.refused;
      return _refused(gone.words, quietly, forGood: true, plain: true);
    } on BlockRefusal catch (refusal) {
      if (machine != _machines) return _Look.refused;
      return _refused(plannerRefusalOfBlock(refusal, machine: name).description, quietly, forGood: refusal.notOffered);
    } on Object catch (error) {
      if (machine != _machines) return _Look.refused;
      return _refused('the planner on $name cannot be reached: $error', quietly, forGood: false);
    }
    if (_disposed) {
      connection.close();
      return _Look.found;
    }
    if (machine != _machines) {
      connection.close();
      return _Look.refused;
    }
    final source = _open(connection.open);
    // The boards move to the new source when told, so the old one is closed only after.
    final oldSource = _source;
    final oldConnection = _connection;
    _source = source;
    _connection = connection;
    _runningRead = false;
    _notReached = null;
    _notReachedDetails = null;
    final sides = _sides = (tracker: HttpTrackerSource(source), planner: HttpPlannerSource(source));
    projectList.use(() => sides.planner.analyses.listing(source.listProjects));
    sides.tracker
      ..boardsMoved.addListener(projectList.renew)
      // A stream lost and opened again may have missed the end of an analysis, which only the list tells then.
      ..addListener(projectList.renew);
    notifyListeners();
    oldSource?.close();
    oldConnection?.close();
    // A way the window ended with an error is as lost as one it ended.
    unawaited(connection.done.then((_) => _lost(connection), onError: (Object _) => _lost(connection)));
    _held
      ..reset()
      ..start();
    _following ??= Timer.periodic(_limits().pollingOf(follow), (_) => unawaited(_follow()));
    _missed = 0;
    _lookAfter = null;
    // A planner found, or found anew after a restart, is told the level the person chose.
    unawaited(_tellTheLevel());
    // A planner found anew, as after an upgrade's restart, may run another build than the one installed.
    unawaited(_readTheVersions());
    return _Look.found;
  }

  /// Says why the planner was not reached, unless [quietly]; a refusal [forGood] is said anyway and stops the looking
  /// again, until the person asks to look again.
  /// The words stand folded behind a plain sentence, unless they are [plain] themselves.
  _Look _refused(String words, bool quietly, {required bool forGood, bool plain = false}) {
    void say() => plain ? _say(words) : _say(_unreached(_machineName()), details: words);
    if (forGood) {
      _following?.cancel();
      _following = null;
      _lostTimer?.cancel();
      say();
      return _Look.refusedForGood;
    }
    if (!quietly) say();
    return _Look.refused;
  }

  /// Lets [connection] go once the window did: its source is closed, and the planner looked for anew.
  void _lost(BlockConnection connection) {
    if (_disposed || !identical(connection, _connection)) return;
    _letGo();
    _reaching = null;
    _say(plannerLookedFor);
    // Each loss in a row waits longer than the one before, up to the follow period, so a connection the window keeps
    // ending is not asked for in a loop; one that held for that long starts the waits over.
    final base = _limits().pollingOf(poll);
    final most = _limits().pollingOf(follow);
    final last = _lostWait;
    final doubled = last == null || _held.elapsed >= most ? base : last * 2;
    final wait = doubled > most && most > base ? most : doubled;
    _lostWait = wait;
    _lostTimer?.cancel();
    _lostTimer = Timer(wait, () {
      if (!_disposed && _source == null) unawaited(reach());
    });
  }

  /// Closes the source and lets the window's way to the planner go.
  void _letGo() {
    final source = _source;
    final sides = _sides;
    final connection = _connection;
    _source = null;
    _sides = null;
    _connection = null;
    projectList.use(null);
    sides?.tracker
      ?..boardsMoved.removeListener(projectList.renew)
      ..removeListener(projectList.renew);
    source?.close();
    connection?.close();
  }

  /// Looks again where no planner is reached, quietly, so a planner the service started outside the block is found;
  /// where one is, reads its versions again once the installed package changed.
  Future<void> _follow() async {
    if (_disposed || _checking) return;
    _checking = true;
    try {
      if (_source == null) {
        if (_reaching != null) return;
        // Each look that finds none waits longer than the one before, up to the list's period, so a machine with no
        // planner is not connected to at every follow.
        if (_lookAfter case final after? when DateTime.now().isBefore(after)) return;
        final machine = _machines;
        final found = await _look(quietly: true);
        if (_disposed || machine != _machines) return;
        if (found == _Look.found) {
          _reaching = Future<void>.value();
        } else if (_source == null) {
          // Said before was that the machine is not reached, which this look found to hold no longer.
          if (found == _Look.notRunning && _serviceState == null) await _reachTheService();
          final most = _limits().pollingOf(listPeriod);
          final every = _limits().pollingOf(follow);
          final wait = every * (1 << (_missed < 16 ? _missed + 1 : 16));
          _missed++;
          _lookAfter = DateTime.now().add(wait > most && most > every ? most : wait);
        }
        return;
      }
      await _readAgainWhereInstalled();
    } finally {
      _checking = false;
    }
  }

  /// Reads the versions again where the package database changed since they were read, as an upgrade while the same
  /// planner answers does: the package does not restart the service, so the same planner keeps answering and only
  /// this shows it.
  Future<void> _readAgainWhereInstalled() async {
    if (!_packagesKnown) return;
    final now = await _packagesChangedAt();
    if (_disposed || now == _packagesSeen) return;
    _packagesSeen = now;
    await _readTheVersions();
  }

  /// Asks the planner found what it was built as; null without asking where no planner is reached, and null where the
  /// ask failed, said in the window's log.
  Future<PlannerBuild?> build() async {
    if (_source == null) return null;
    try {
      if (_ask case final ask?) return await ask();
      return await askPlannerBuild(open: _openSocket, limits: _limits());
    } on Object catch (error) {
      _write(BlockLogLevel.warn, 'The window could not ask porelo-planner what it was built as: $error');
      return null;
    }
  }

  /// What About says of the planner that answers: its build, asked when it was found and by [refresh].
  String get about =>
      _source != null && !_runningRead ? 'planner: asking…' : plannerInAbout(_source == null ? null : _running);

  /// The build of the planner that answers, as it said last; null where it was not reached.
  PlannerBuild? _running;
  bool _runningRead = false;

  /// Looks for the planner again where none is reached, and asks the one that answers for its build anew.
  Future<void> refresh() => _source == null ? reach() : _readTheVersions();

  /// Tells the planner reached [level], which the person chose for the window's log.
  Future<BlockLevelAnswer> level(BlockLogLevel level) async {
    if (_source == null || _disposed) {
      return BlockLevelAnswer(null, whyNot: _whyNotReached);
    }
    final told = ++_levelsTold;
    final before = _levelOnItsWay;
    final waits = _levelsOpen > 0;
    _levelsOpen++;
    final answeredAt = Completer<void>();
    _levelOnItsWay = answeredAt.future;
    // Two levels sent at once may reach the planner in either order, so one goes after the other is answered, and a
    // level that waited and was passed by a newer choice is not sent at all.
    await before;
    final passed = waits && told != _levelsTold;
    final lost = _source == null || _disposed;
    if (passed || lost) {
      _levelsOpen--;
      answeredAt.complete();
      // A passed level says nothing: the newer choice says it. A planner lost while it waited is said as at the top.
      if (passed) return const BlockLevelAnswer(null);
      return BlockLevelAnswer(null, whyNot: _whyNotReached);
    }
    BlockLogLevel? answered;
    String? problem;
    try {
      answered = switch (_tell) {
        final tell? => await tell(level),
        null => await tellPlannerLevel(level, open: _openSocket, limits: _limits()),
      };
    } on PlannerLevelRefused catch (refusal) {
      problem = refusal.words;
    } on PlanningRefusal catch (refusal) {
      problem = refusal.toString();
    } on Object catch (error) {
      problem = '$error';
    } finally {
      _levelsOpen--;
      answeredAt.complete();
    }
    // A level chosen while this one was on its way is sent after it, so this answer says nothing that holds, and no
    // reason: the later one says it.
    if (told != _levelsTold) return const BlockLevelAnswer(null);
    if (problem != null) return BlockLevelAnswer(null, whyNot: problem);
    return BlockLevelAnswer(
      answered,
      whyNot: answered == level ? null : 'The planner keeps the level ${answered!.name.toUpperCase()}.',
    );
  }

  /// Tells the planner found the level the window logs at; why it did not take it stands in the window's log.
  Future<void> _tellTheLevel() async {
    final wanted = _logLevel?.value;
    if (wanted == null) return;
    try {
      final answer = await level(wanted);
      if (_disposed || answer.whyNot == null) return;
      _write(BlockLogLevel.warn, 'The planner did not take the window\'s log level: ${answer.whyNot}');
    } on Object catch (error) {
      if (!_disposed) _write(BlockLogLevel.warn, 'The planner did not take the window\'s log level: $error');
    }
  }

  /// A socket to the planner reached, through the window's way to it.
  Future<Socket> _openSocket() async {
    final connection = _connection;
    if (connection == null) throw const PlanningRefusal('PlannerUnreachable', {}, 'porelo-planner is not reached');
    try {
      return await connection.open();
    } on BlockRefusal catch (refusal) {
      throw plannerRefusalOfBlock(refusal, machine: _machineName());
    }
  }

  PlannerConnection _open(PlannerOpen open) => switch (_given) {
    final given? => given(open: open),
    null => PlannerConnection(open, machine: _machineName(), limits: _limits()),
  };

  /// What the planning place says where the planner of [machine] is not reached and nothing plainer is known.
  static String _unreached(String machine) => 'The planner on $machine cannot be reached.';

  void _say(String words, {String? details}) {
    if (_disposed) return;
    _notReached = words;
    _notReachedDetails = details;
    notifyListeners();
  }

  @override
  List<PlanningProvider> get providers => switch (_sides) {
    final sides? => [
      PlanningProvider(
        name: name,
        connected: true,
        projects: _plannedHere(),
        tracker: sides.tracker,
        planner: sides.planner,
        projectEntries: projectList.value ?? const [],
      ),
    ],
    null => const [],
  };

  /// The names of the projects the window knows to have no planning of their own, as the one for work of no project.
  final Iterable<String> Function()? _unplanned;

  /// The projects this planner plans, from its own list; none while the list is not read, so no board asks it for a
  /// project it did not name.
  List<String> _plannedHere() {
    final skipped = _unplanned?.call().toSet() ?? const <String>{};
    return [
      for (final row in projectList.value ?? const <ProjectRow>[])
        if (row.plannedHere && !skipped.contains(row.name)) row.name,
    ];
  }

  @override
  String? get currentProvider => _source == null ? null : name;

  @override
  String? get chosenProject => _chosen?.call();

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _following?.cancel();
    _lostTimer?.cancel();
    _changes?.removeListener(notifyListeners);
    _changes?.removeListener(_machineChanged);
    _letGo();
    projectList.removeListener(notifyListeners);
    projectList.dispose();
    super.dispose();
  }

  /// When dpkg's or rpm's database last changed, as an install or upgrade writes it; null where neither is here.
  static Future<DateTime?> _packageDatabaseChangedAt() async {
    for (final path in const ['/var/lib/dpkg/status', '/var/lib/rpm/rpmdb.sqlite', '/var/lib/rpm/Packages']) {
      final stat = await FileStat.stat(path);
      if (stat.type != FileSystemEntityType.notFound) return stat.modified;
    }
    return null;
  }

  static PlanningLimits _ones() => PlanningLimits.ones;

  static String _thisComputer() => 'this computer';

  static void _writesNothing(BlockLogLevel level, String words) {}
}

enum _Look { found, notRunning, refused, refusedForGood }

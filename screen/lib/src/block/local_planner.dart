import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../http/planner_source.dart';
import '../models.dart';
import '../planning_limits.dart';
import 'planner_build.dart';
import 'planner_log_level.dart';
import 'planner_service.dart';
import 'report_at_planner.dart';

/// What the planning place says where this computer has no planner service.
const plannerNotInstalled =
    'Planning comes from porelo-planner, which is not installed on this computer. '
    'Install the porelo-planner package; the planning place finds its service once it runs.';

/// What the planning place says where the planner's service is installed but does not run.
const plannerServiceStopped =
    'Planning comes from the porelo-planner service, which is installed but does not run. Start it to plan here.';

/// What the planning place says where the planner's service is installed and its last run failed.
const plannerServiceFailed =
    'Planning comes from the porelo-planner service, whose last run failed; journalctl --user -u porelo-planner '
    'says why. Start it again to plan here.';

/// What the planning place says while the planner's service runs but has not said where it answers yet.
const plannerServiceComing = 'The porelo-planner service runs, but has not said where it answers yet.';

/// What the person is told before the planner's service is started for good: what then stays running and open, and
/// how to stop it again.
const plannerServiceStartWords =
    'Porelo starts the porelo-planner service now and at every sign-in, and lets this account linger: its services, '
    'the planner among them, then start with the machine and keep running while nobody is signed in.\n\n'
    'A Porelo-Vault unlocked without --for then stays open until it is locked with porelo vault lock or the machine '
    'restarts, also while nobody is signed in. This window\'s own unlock opens it without --for.\n\n'
    'To stop it again: systemctl --user disable --now porelo-planner, then loginctl disable-linger.';

/// What the planning place says while the window looks for the planner or waits for the one it started.
const plannerLookedFor = 'Looking for porelo-planner…';

/// What the planning place says while this computer's Porelo has not given the limits the planner follows.
const plannerWaitsForLimits =
    'Planning waits until this computer\'s Porelo gives its limits and the person\'s settings, which the planner '
    'follows; its machine\'s details say why they are not given.';

/// Reports a change of a task the window started, through the offer it keeps for it.
typedef PlanningReport = Future<void> Function(
  String project,
  String task,
  PlanningTaskEvent event, {
  required String offer,
  required String container,
  required String machine,
  PlanningTaskEnded? ended,
  List<PlanningLanding> landed,
});

/// Opens the planner's board reads from the address file under [runtimeDirectory].
typedef OpenPlanner = Future<HttpPlanningSource> Function(PlannerProjects projects, {required String runtimeDirectory});

/// The planner this account runs, as [HttpPlanningSource.fromAddressFile] calls it, telling each task report it sends
/// of what came of it, so a report sent through the planning screen's run is known taken or not.
class OwnPlannerSource extends HttpPlanningSource implements TellsTaskReports {
  /// Calls the planner at [base] under [token], as [HttpPlanningSource] does.
  OwnPlannerSource(super.base, super.token, super.projects, {super.label, super.address, super.limits});

  /// Calls the planner whose address file is under [runtimeDirectory], read again before each proof, its waits
  /// following [limits].
  static Future<HttpPlanningSource> fromAddressFile(
    PlannerProjects projects, {
    required String runtimeDirectory,
    PlanningLimits limits = PlanningLimits.ones,
  }) async {
    final first = await PlannerAddress.read(runtimeDirectory: runtimeDirectory);
    return OwnPlannerSource(
      first.base,
      first.token,
      projects,
      address: () => PlannerAddress.read(runtimeDirectory: runtimeDirectory),
      limits: limits,
    );
  }

  @override
  Future<TaskEventResolution> taskEvent(
    String project,
    String task,
    PlanningTaskEvent event, {
    required String offer,
    required String container,
    required String machine,
    PlanningTaskEnded? ended,
    List<PlanningLanding> landed = const [],
    PlanningStartRefusal? refusal,
  }) => ReportAtPlanner.told(
    offer,
    () => super.taskEvent(
      project,
      task,
      event,
      offer: offer,
      container: container,
      machine: machine,
      ended: ended,
      landed: landed,
      refusal: refusal,
    ),
  );
}

/// The log file [address], the text of the planner's `planner.json`, names: null where it names none, or names it
/// as anything but an absolute path.
String? plannerLogOf(String address) {
  try {
    if (jsonDecode(address) case {'log': final String log}
        when log.trim().isNotEmpty && log.startsWith('/') && !_control.hasMatch(log)) {
      return log;
    }
  } on FormatException {
    // Not the planner's address: it names no log.
  }
  return null;
}

final _control = RegExp(r'[\x00-\x1f]');

/// A planning client that may not have reached its planning yet, and says why.
abstract interface class PlanningReach implements Listenable {
  /// What the planning place says instead of a board, or null once planning is reached.
  String? get notReached;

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

/// This computer's planner as the block's one provider of planning: found by its address file, told each project's
/// repository as the window knows it, and followed to a new address when the planner writes one, as after a restart on
/// another port. It is the account's user service, whose address is read only while it runs.
class LocalPlanner extends ChangeNotifier implements PlanningClient, PlanningReach, OffersThePlannerService {
  /// Takes the projects the window knows and their repositories, told of by [changes]; [runtimeDirectory] is the one
  /// the planner writes its address under, and where it is null or blank no planner is looked for. [limits] are this
  /// computer's factors as they stand, [logLevel] is the level the window logs at, and [log] writes into its log.
  LocalPlanner({
    required this._projects,
    required this._repositories,
    required this._service,
    this._changes,
    this._chosen,
    String? runtimeDirectory,
    OpenPlanner? open,
    this.wait = const Duration(seconds: 20),
    this.poll = const Duration(milliseconds: 200),
    this.follow = const Duration(seconds: 2),
    this.probeWait = const Duration(seconds: 2),
    this._logLevel,
    this._tell,
    this._ask,
    this._limitsAsked,
    PlanningLimits Function()? limits,
    void Function(BlockLogLevel level, String words)? log,
    Future<DateTime?> Function()? packagesChangedAt,
    this._addressStat,
  }) : _packagesChangedAt = packagesChangedAt ?? _packageDatabaseChangedAt,
       _limits = limits ?? _ones,
       _write = log ?? _writesNothing,
       runtimeDirectory = runtimeDirectory == null || runtimeDirectory.trim().isEmpty ? null : runtimeDirectory,
       _given = open {
    _changes?.addListener(notifyListeners);
  }

  /// The provider's name, shown beside its answers.
  static const name = 'porelo-planner';

  /// The runtime directory the planner writes its address under, or null where there is none.
  final String? runtimeDirectory;

  /// How long the block waits for a planner whose service it started to write its address.
  final Duration wait;

  /// How often it looks for that address meanwhile.
  final Duration poll;

  /// How often the address file of a planner found is read again, to follow the planner to a new address.
  final Duration follow;

  /// How long a connection to the port an address file names may take before the planner there is taken for alive.
  final Duration probeWait;

  final List<String> Function() _projects;
  final PlannerProjects _repositories;
  final Listenable? _changes;
  final String? Function()? _chosen;
  final OpenPlanner? _given;
  final PlanningLimits Function() _limits;
  final void Function(BlockLogLevel level, String words) _write;

  /// Reads each path's owner and mode for the address file's checks; null reads them from the system.
  final Future<List<({int owner, int mode})>?> Function(List<String> paths)? _addressStat;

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
  HttpPlanningSource? _source;

  /// The address file's text the source was opened from, and how the window keeps reading it.
  String? _address;
  Timer? _following;
  bool _checking = false;
  int _missing = 0;
  String? _notReached = plannerLookedFor;
  bool _disposed = false;

  @override
  String? get notReached => _notReached;

  /// The log file the planner's address file named when it was read last naming one: kept once that planner has gone,
  /// whose log tells why.
  String? get log => _log;

  String? _log;

  /// Finds the planner; asked while it looks, it answers that look's end, and asked after a failed look, it looks again.
  @override
  Future<void> reach() => _reaching ??= _reach().whenComplete(() {
    if (_source == null) _reaching = null;
  });

  /// What the planner's source waits for: this computer's own machine asked for its factors, so it follows them from
  /// the start; null where nothing gives them.
  final Future<void> Function()? _limitsAsked;

  Future<void> _reach() async {
    if (_limitsAsked case final asked?) {
      var given = false;
      unawaited(
        Future<void>.delayed(Duration.zero, () {
          if (!given) _say(plannerWaitsForLimits);
        }),
      );
      await asked();
      given = true;
    }
    if (_disposed) return;
    final found = await _look();
    if (_disposed) return;
    if (found == _Look.notRunning) return _reachTheService();
    if (found == _Look.refused) {
      // What the service said before the refused look may no longer hold: nothing is offered from it.
      _serviceState = null;
      _installLine = null;
      notifyListeners();
    }
  }

  /// Where no planner answers: says where the account's user service stands, and offers its own commands; none is ever
  /// started here but by those. The address is followed whatever the service said, so a planner that
  /// writes one, the service started outside the block or one run by hand, is found.
  Future<void> _reachTheService() async {
    final runtime = runtimeDirectory;
    if (runtime == null) {
      // Started, it would write its address where this window never reads it: nothing is asked of its service.
      return _say('porelo-planner cannot be reached: this window names no runtime directory.');
    }
    if (!runtime.startsWith('/')) {
      return _say('porelo-planner cannot be reached: its runtime directory $runtime is not an absolute path.');
    }
    _following ??= Timer.periodic(_limits().pollingOf(follow), (_) => unawaited(_follow()));
    final state = await _service.read();
    if (_disposed) return;
    _serviceState = state;
    switch (state) {
      case PlannerServiceRunning():
        _installLine = null;
        _say(plannerServiceComing);
      case PlannerServiceStopped(failed: false):
        _installLine = null;
        _say(plannerServiceStopped);
      case PlannerServiceStopped(failed: true):
        _installLine = null;
        _say(plannerServiceFailed);
      case PlannerServiceMissing():
        final line = await _service.installLine();
        if (_disposed) return;
        _installLine = line;
        _say(plannerNotInstalled);
      case PlannerServiceUnclear(:final words):
        _installLine = null;
        _say('porelo-planner cannot be reached: $words');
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
    final refused = await step();
    if (_disposed) return refused;
    if (refused != null) {
      // Where no planner answers, said where the place stands, beside the offer to try again. Where one answers, as
      // for a restart, its board stays: the refusal is answered to the caller, which tells the person who asked.
      if (_source == null) _say('The porelo-planner service could not be $done: $refused');
      return refused;
    }
    _write(BlockLogLevel.info, 'The porelo-planner service was $done from the window.');
    // A restart that leaves the same pair answering did not help: the next read says so in place of the same offer.
    _restartedFrom = _restartOffered;
    _restartOffered = null;
    // systemctl took the step: the service no longer stands stopped, so nothing offers to start it meanwhile.
    _serviceState = const PlannerServiceRunning();
    notifyListeners();
    // The planner held is the one the service replaces: it is let go, and the new one found by its new address. A
    // look that hangs holds the step no longer than the start's own bound.
    await _reaching?.timeout(_limits().machinesOf(wait), onTimeout: () {});
    if (_disposed) return null;
    final gone = _source;
    _source = null;
    _address = null;
    _reaching = null;
    _notReached = plannerServiceComing;
    notifyListeners();
    gone?.close();
    // systemctl answers once the unit is started, before the planner writes its address, and a unit that fails at
    // once answers the same: the address is waited for within the start's bound, then the service read again.
    final waited = Stopwatch()..start();
    while (!_disposed && waited.elapsed < _limits().machinesOf(wait)) {
      if (await _look(quietly: true) == _Look.found) return null;
      await Future<void>.delayed(_limits().pollingOf(poll));
    }
    if (_disposed) return null;
    final state = await _service.read();
    if (_disposed) return null;
    _serviceState = state;
    final words =
        'The porelo-planner service was $done, but its planner did not say where it answers within '
        '${_limits().machinesOf(wait).inSeconds} s; ${_stateWords(state)} `journalctl --user -u porelo-planner` says why.';
    _say(words);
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

  /// Reads the running planner's version and the installed package's, once for each address found, and offers the
  /// restart only where the planner that answers is the service's own process and an older build than the package:
  /// a planner run by hand, or one newer than the package, is never restarted to it.
  Future<void> _readTheVersions() async {
    final read = ++_versionsRead;
    final answering = switch (_address) {
      final address? => _pidOf(address),
      null => null,
    };
    // Kept, so a follow reads the installed version again only once the package database changed since.
    _packagesSeen = await _packagesChangedAt();
    _packagesKnown = true;
    final (running, installed, state) = await (build(), _service.installedVersion(), _service.read()).wait;
    if (_disposed || read != _versionsRead) return;
    _serviceState = state;
    _running = running;
    _runningRead = true;
    final offered = switch ((running?.version, installed, state)) {
      (final running?, final installed?, PlannerServiceRunning(:final mainPid?))
          when mainPid == answering && plannerVersionOlder(running, installed) == true =>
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

  /// Reads the planner's address; only a missing one means no planner runs, every other failure is said, but
  /// [quietly] where the board of the planner found still stands and says what fails.
  Future<_Look> _look({bool quietly = false}) async {
    try {
      var address = await _addressNow();
      // An address file a planner left when it ended names no planner: it is taken away.
      if (address != null && await _removedIfStale(address)) return _Look.notRunning;
      final runtime = runtimeDirectory;
      if (runtime == null) return _Look.notRunning;
      final source = await _open(runtime);
      // A planner may write its address between the two reads; the address opened is then read once more.
      address ??= await _addressNow();
      if (_disposed) {
        source.close();
        return _Look.found;
      }
      // The boards move to the new source when told, so the old one is closed only after.
      final old = _source;
      _source = source;
      _runningRead = false;
      _address = address;
      if (address != null) _log = plannerLogOf(address) ?? _log;
      _missing = 0;
      _notReached = null;
      notifyListeners();
      old?.close();
      if (_disposed) return _Look.found;
      _following ??= Timer.periodic(_limits().pollingOf(follow), (_) => unawaited(_follow()));
      // A planner found, or found anew after a restart, is told the level the person chose.
      unawaited(_tellTheLevel());
      // A planner found anew, as after an upgrade's restart, may run another build than the one installed.
      unawaited(_readTheVersions());
      return _Look.found;
    } on PlanningRefusal catch (refusal) {
      if (refusal.name == 'NoAddress') return _Look.notRunning;
      if (!quietly) _say('porelo-planner cannot be reached: $refusal');
      return _Look.refused;
    } on Object catch (error) {
      if (!quietly) _say('porelo-planner cannot be reached: $error');
      return _Look.refused;
    }
  }

  /// The planner's address file as it reads now, or null where there is none to read: read only after its owner,
  /// mode and place are checked as [PlannerAddress.read] checks them, so a file another account could have placed is
  /// refused, never read, trusted or taken away.
  Future<String?> _addressNow() async {
    final runtime = runtimeDirectory;
    if (runtime == null) return null;
    try {
      return await switch (_addressStat) {
        final stat? => PlannerAddress.readText(runtimeDirectory: runtime, stat: stat),
        null => PlannerAddress.readText(runtimeDirectory: runtime),
      };
    } on PlanningRefusal catch (refusal) {
      if (refusal.name == 'NoAddress') return null;
      rethrow;
    }
  }

  /// Whether [address], the address file's text, names a planner that is gone, and if so takes the file away: its
  /// process no longer runs, where the file names one, or nothing listens on its loopback port. The
  /// file is removed only while it still reads as [address], so a planner that wrote a new one meanwhile keeps it.
  Future<bool> _removedIfStale(String address) async {
    if (!await _gone(address)) return false;
    final runtime = runtimeDirectory;
    if (runtime == null) return false;
    // Checked again just before it is moved: only a file that passes the checks, and still reads as [address], is
    // ever renamed or deleted.
    final String? checked;
    try {
      checked = await _addressNow();
    } on PlanningRefusal catch (refusal) {
      _write(BlockLogLevel.warn, 'The window left the planner\'s address file in place: $refusal');
      return false;
    }
    if (checked == null) return _tookAway();
    if (checked != address) return false;
    final file = File('$runtime/porelo-planner/planner.json');
    // Taken aside by one rename before it is read, so a new planner's file written between a read and a delete is
    // never the one deleted: a file taken aside that is not the gone planner's goes back where no newer one stands
    // yet. A planner writing in the moment between that look and the move back can still lose its file, which the
    // next follow then finds missing.
    final aside = File('${file.path}.gone-$pid');
    try {
      await file.rename(aside.path);
    } on PathNotFoundException {
      // Gone meanwhile, as when the planner took it away at its end, or taken aside by another window for a moment:
      // only a file still missing on a second look is gone.
      return await file.exists() ? false : _tookAway();
    } on FileSystemException catch (error) {
      _write(BlockLogLevel.warn, 'The window could not take away the address file of a planner that is gone: $error');
      return false;
    }
    final String taken;
    try {
      taken = await aside.readAsString();
    } on Object catch (error) {
      _write(BlockLogLevel.warn, 'The window could not read the planner\'s address file it took aside: $error');
      await _putBack(aside, file);
      return false;
    }
    if (taken != address) {
      await _putBack(aside, file);
      return false;
    }
    try {
      await aside.delete();
    } on FileSystemException catch (error) {
      _write(
        BlockLogLevel.warn,
        'The window could not delete the address file of a planner that is gone, set aside: $error',
      );
    }
    return _tookAway();
  }

  /// Moves [aside], the address file of a planner that may run, back to [file], or deletes it where a newer one
  /// stands there already; says in the window's log what failed.
  Future<void> _putBack(File aside, File file) async {
    try {
      if (await file.exists()) {
        await aside.delete();
      } else {
        await aside.rename(file.path);
      }
    } on FileSystemException catch (error) {
      _write(BlockLogLevel.warn, 'The window could not put the planner\'s address file back in place: $error');
    }
  }

  /// Says that a gone planner's address file was taken away.
  bool _tookAway() {
    _write(BlockLogLevel.info, 'The planner\'s address file named a planner that is gone; the window took it away.');
    return true;
  }

  /// Whether the planner [address] names is gone: its process id names no process, where the file gives one, else
  /// its loopback port refuses a connection. A port that answers, or a check that cannot be made, is
  /// not taken for gone.
  Future<bool> _gone(String address) async {
    final Object? json;
    try {
      json = jsonDecode(address);
    } on FormatException {
      return false;
    }
    if (json is! Map<String, dynamic> || json['port'] is! int) return false;
    // The process id alone decides where the file gives one, so the follow every few seconds opens no
    // connection to the planner.
    final pid = json['pid'];
    if (pid is int && pid > 0) return !await Directory('/proc/$pid').exists();
    final port = json['port'] as int;
    final answer = Completer<bool>();
    // A planner that ends meanwhile resets the connection it took; the reset is then reported once more, outside the
    // call, and is caught here: the port did take the connection.
    runZonedGuarded(
      () async {
        try {
          final socket = await Socket.connect(
            InternetAddress.loopbackIPv4,
            port,
            timeout: _limits().servicesOf(probeWait),
          );
          socket.done.ignore();
          socket.destroy();
          if (!answer.isCompleted) answer.complete(false);
        } on SocketException catch (error) {
          // Refused: nothing listens there. A wait that ran out is no proof the planner is gone.
          if (!answer.isCompleted) answer.complete(error.osError?.errorCode == 111);
        }
      },
      (error, stack) {
        if (!answer.isCompleted) answer.complete(false);
      },
    );
    return answer.future;
  }

  /// The refusal of the address file last said in the window's log, so a follow says it once.
  String? _refusedSaid;

  /// Reads the address file of the planner found again: a new address is opened in place of the old one, and a file
  /// gone at two reads in a row means that planner is gone, so the planner is looked for as at first.
  Future<void> _follow() async {
    if (_disposed || _checking) return;
    _checking = true;
    try {
      final String? address;
      try {
        address = await _addressNow();
      } on PlanningRefusal catch (refusal) {
        // A file another account could have placed is neither trusted nor taken away: the planner held stays, and
        // the refusal is said once until the file reads otherwise.
        final words = '$refusal';
        if (words != _refusedSaid) {
          _refusedSaid = words;
          _write(BlockLogLevel.warn, 'The window does not trust the planner\'s address file: $words');
        }
        return;
      }
      _refusedSaid = null;
      if (_disposed) return;
      // With no planner held, as after a gone one's file was taken away, a planner that
      // writes its address afterwards is found by the next follow.
      if (_source == null) {
        if (address != null && _reaching == null && !await _removedIfStale(address)) await reach();
        return;
      }
      if (address != null && !await _removedIfStale(address)) {
        _missing = 0;
        if (address != _address) {
          await _look(quietly: true);
        } else {
          await _readAgainWhereInstalled();
        }
        return;
      }
      if (_disposed) return;
      // Twice, so a planner writing its file anew is not taken for none; a file of a planner gone is none at once.
      if (address == null && ++_missing < 2) return;
      final gone = _source;
      _source = null;
      _address = null;
      _missing = 0;
      _reaching = null;
      notifyListeners();
      gone?.close();
      await reach();
    } finally {
      _checking = false;
    }
  }

  /// Reads the versions again where the package database changed since they were read, as an upgrade while the same
  /// planner answers does: the package does not restart the service, so the address stays and only this shows it.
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
      if (_ask case final ask?) return await ask(runtimeDirectory: runtimeDirectory);
      return await askPlannerBuild(runtimeDirectory: runtimeDirectory, limits: _limits(), onNotProven: _notProven);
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
      return BlockLevelAnswer(null, whyNot: _notReached ?? 'porelo-planner is not reached.');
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
      return BlockLevelAnswer(null, whyNot: _notReached ?? 'porelo-planner is not reached.');
    }
    BlockLogLevel? answered;
    String? problem;
    try {
      answered = switch (_tell) {
        final tell? => await tell(level, runtimeDirectory: runtimeDirectory),
        null => await tellPlannerLevel(
          level,
          runtimeDirectory: runtimeDirectory,
          limits: _limits(),
          onNotProven: _notProven,
        ),
      };
    } on PlannerLevelRefused catch (refusal) {
      problem = refusal.words;
    } on PlanningRefusal catch (refusal) {
      problem = refusal.toString();
    } on Exception catch (error) {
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
    final answer = await level(wanted);
    if (_disposed || answer.whyNot == null) return;
    _write(BlockLogLevel.warn, 'The planner did not take the window\'s log level: ${answer.whyNot}');
  }

  void _notProven(String words) => _write(BlockLogLevel.warn, words);

  Future<HttpPlanningSource> _open(String runtime) => switch (_given) {
    final open? => open(_repositories, runtimeDirectory: runtime),
    null => OwnPlannerSource.fromAddressFile(_repositories, runtimeDirectory: runtime, limits: _limits()),
  };

  void _say(String words) {
    if (_disposed) return;
    _notReached = words;
    notifyListeners();
  }

  @override
  List<PlanningProvider> get providers => switch (_source) {
    final source? => [PlanningProvider(name: name, connected: true, projects: _projects(), source: source)],
    null => const [],
  };

  @override
  String? get currentProvider => _source == null ? null : name;

  /// Removes [project] from the planner reached, so it neither polls it nor opens it again when it starts; answers
  /// null where it was removed or no planner is installed, and otherwise what the person should know of it, in words.
  Future<String?> forgetProject(String project) async {
    final source = _source;
    if (source == null) {
      // Only an installed service's planner can keep the project; without the package there is none to keep it.
      if (_serviceState == null || _serviceState is PlannerServiceMissing) return null;
      return 'The planner was not reached, so it may still keep the planning of $project and open it again when it '
          'starts.';
    }
    try {
      await source.deleteProject(project);
      return null;
    } on PlanningRefusal catch (refusal) {
      if (refusal.name == 'WorkRecordUnavailable') {
        return 'The planner no longer plans $project; a save of its planning had not ended and goes on alone.';
      }
      return 'The planner did not let go of $project: ${refusal.description}';
    } on Object catch (error) {
      return 'The planner could not be told that $project is gone: $error';
    }
  }

  @override
  String? get chosenProject => _chosen?.call();

  /// How the window reports a task it started.
  PlanningReport? reports;

  /// Reports a task the window started through the offer it keeps for it, to the provider kept with that offer, and
  /// starts what the planner answers: the window's reports, which go through the provider's source since only its
  /// answer carries the follow-up orders. Refused where the window does not report its tasks.
  @override
  Future<void> taskEvent(
    String project,
    String task,
    PlanningTaskEvent event, {
    required String offer,
    required String container,
    required String machine,
    PlanningTaskEnded? ended,
    List<PlanningLanding> landed = const [],
    PlanningStartRefusal? refusal,
  }) async {
    // A refused start is reported by the window itself, never through the screen's run.
    if (refusal != null) {
      throw const PlanningRefusal('TaskEventConflict', {}, 'The window reports a refused start itself.');
    }
    final report = reports;
    if (report == null) {
      throw const PlanningRefusal('NotReporting', {}, 'This window does not report the tasks it starts.');
    }
    await report(
      project,
      task,
      event,
      offer: offer,
      container: container,
      machine: machine,
      ended: ended,
      landed: landed,
    );
  }

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _following?.cancel();
    _changes?.removeListener(notifyListeners);
    _source?.close();
    _source = null;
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

  /// The process id the address file's text [address] names, or null where it names none.
  static int? _pidOf(String address) {
    try {
      if (jsonDecode(address) case {'pid': final int pid} when pid > 0) return pid;
    } on FormatException {
      // Not the planner's address: it names no process.
    }
    return null;
  }

  static PlanningLimits _ones() => PlanningLimits.ones;

  static void _writesNothing(BlockLogLevel level, String words) {}
}

enum _Look { found, notRunning, refused }

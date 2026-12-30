import 'dart:io';

import 'package:porelo_block/porelo_block.dart';

/// Runs a command, its program first, on the machine the service is of, as the person's account there, as the
/// window's `run` does.
typedef RunOnMachine = Future<BlockRun> Function(List<String> argv);

/// The user unit the planner's Linux package installs, which runs the planner from sign-in on.
const plannerUnit = 'porelo-planner';

/// Where the user service of the planner stands, as `systemctl --user show` says it.
sealed class PlannerServiceState {
  const PlannerServiceState();
}

/// The unit is not there: the package is not installed for this computer.
final class PlannerServiceMissing extends PlannerServiceState {
  /// The one answer of a missing unit.
  const PlannerServiceMissing();
}

/// The unit is there and does not run, enabled or not.
final class PlannerServiceStopped extends PlannerServiceState {
  /// The one answer of a unit that does not run; [failed] where systemctl says its last run failed.
  /// [refusal] where the planner itself said why it did not start.
  const PlannerServiceStopped({this.failed = false, this.refusal});

  /// Whether its last run failed, so its journal says why.
  final bool failed;

  /// The folder the planner did not start for and what to do about it, in its own words; null where it said none.
  final String? refusal;
}

/// The unit runs, as the process [mainPid] where systemctl names one.
final class PlannerServiceRunning extends PlannerServiceState {
  /// The answer of a running unit.
  const PlannerServiceRunning({this.mainPid});

  /// The unit's main process, or null where systemctl names none.
  final int? mainPid;
}

/// Anything else systemctl answered, or why it could not be asked, in its own words: never taken for one of the three.
final class PlannerServiceUnclear extends PlannerServiceState {
  /// Keeps [words], which say what was answered.
  const PlannerServiceUnclear(this.words);

  /// What systemctl answered, or why it could not be asked.
  final String words;
}

/// The planner's user service on one machine, read and driven through systemctl and loginctl, never by a shell. What
/// it needs to know of the machine, its distribution and its account, it asks the machine through the same commands.
class PlannerService {
  /// Runs its commands through the runner given, on the machine it is of; [osRelease] reads the machine's
  /// `os-release` and [user] names its account where they are given, and are asked of the machine where they are not.
  PlannerService({required this._run, this._osRelease, this._user});

  /// How its commands are run.
  final RunOnMachine _run;
  final Future<String?> Function()? _osRelease;
  final String? _user;

  /// Where the service stands now.
  Future<PlannerServiceState> read() async {
    final BlockRun ran;
    try {
      ran = await _run(const [
        'systemctl',
        '--user',
        'show',
        plannerUnit,
        '-p',
        'LoadState,UnitFileState,ActiveState,MainPID,ExecMainStatus',
      ]);
    } on Object catch (error) {
      return PlannerServiceUnclear('systemctl could not be asked about $plannerUnit: ${_words(error)}');
    }
    if (ran.exit != 0) {
      return PlannerServiceUnclear(
        'systemctl answered exit code ${ran.exit} about $plannerUnit${_said(ran.err.isEmpty ? ran.out : ran.err)}',
      );
    }
    final state = plannerServiceStateOf(ran.out);
    return state is PlannerServiceStopped && state.failed && _unsafeFolder.hasMatch(ran.out)
        ? PlannerServiceStopped(failed: true, refusal: await _refusal())
        : state;
  }

  /// Why the planner did not start, from the last such line of its journal; null where the journal gives none.
  Future<String?> _refusal() async {
    final said = await _ran('journalctl', const ['--user', '-u', plannerUnit, '-n', '50', '-o', 'cat', '--no-pager']);
    final lines = (said ?? '').split('\n').where((line) => line.startsWith(_notStarted));
    return lines.isEmpty ? null : lines.last.substring(_notStarted.length).trim();
  }

  /// Starts the service for good: the account lingers first, so a refused linger starts nothing, then the unit is
  /// enabled and started. A refused start takes back a linger it turned on, or says that it stays on. Answers null, or
  /// the refusal in its words. The account is named to loginctl, which without a name takes it from the login session,
  /// and WSL has none.
  Future<String?> start() async {
    final user = await _account();
    final named = [?user];
    final lingered = user == null ? null : await _lingers(user);
    if (await _step('loginctl', ['enable-linger', ...named]) case final refused?) return refused;
    final refused = await _step('systemctl', const ['--user', 'enable', '--now', plannerUnit]);
    if (refused == null || lingered == true) return refused;
    if (lingered == false && await _step('loginctl', ['disable-linger', ...named]) == null) return refused;
    final undo = ['loginctl', 'disable-linger', ...named].join(' ');
    return '$refused; this account now lingers, and `$undo` ends that.';
  }

  /// Restarts the running service, as after an upgrade of its package. Answers null, or the refusal in its words.
  Future<String?> restart() => _step('systemctl', const ['--user', 'restart', plannerUnit]);

  /// The installed package's version in the form the planner names its own (`x.y.z` or `x.y.z~snapshot.<run>`),
  /// from dpkg where it holds the package installed, else from rpm; null where neither names one of that form.
  Future<String?> installedVersion() async {
    final dpkg = await _ran('dpkg-query', const ['-W', '-f', r'${db:Status-Abbrev} ${Version}', plannerUnit]);
    if (dpkg != null) {
      // Only `ii`: a package removed with its configuration kept still names a version.
      final [status, ...version] = '$dpkg '.split(' ');
      return status == 'ii' ? plannerPackageVersion(version.join(' ')) : null;
    }
    final rpm = await _ran('rpm', const ['-q', '--qf', '%{VERSION}\n', plannerUnit]);
    if (rpm == null) return null;
    final lines = rpm.trim().split('\n');
    return lines.length == 1 ? plannerPackageVersion(lines.single) : null;
  }

  /// The command that installs the package on this computer's distribution, or null where it is none of those the
  /// package is built for.
  Future<String?> installLine() async => plannerInstallLine(await (_osRelease?.call() ?? _readOsRelease()));

  /// The name of the machine's account, or null where the machine does not say.
  Future<String?> _account() async {
    final user = (_user ?? await _ran('id', const ['-un']))?.trim();
    return user == null || user.isEmpty ? null : user;
  }

  /// Whether [user] lingers now; null where loginctl does not say.
  Future<bool?> _lingers(String user) async {
    return switch ((await _ran('loginctl', ['show-user', user, '-p', 'Linger']))?.trim()) {
      'Linger=yes' => true,
      'Linger=no' => false,
      _ => null,
    };
  }

  /// What [program] printed where it ended with exit code 0, else null.
  Future<String?> _ran(String program, List<String> arguments) async {
    try {
      final ran = await _run([program, ...arguments]);
      return ran.exit == 0 ? ran.out : null;
    } on Object {
      // Not on this computer, or refused: it says nothing.
      return null;
    }
  }

  Future<String?> _step(String program, List<String> arguments) async {
    final command = [program, ...arguments].join(' ');
    try {
      final ran = await _run([program, ...arguments]);
      if (ran.exit == 0) return null;
      return '`$command` was refused with exit code ${ran.exit}${_said(ran.err.isEmpty ? ran.out : ran.err)}';
    } on Object catch (error) {
      return '`$command` could not be run: ${_words(error)}';
    }
  }

  /// The machine's `os-release`, from the first of the two places it is kept in that the machine has.
  Future<String?> _readOsRelease() async {
    for (final path in const ['/etc/os-release', '/usr/lib/os-release']) {
      if (await _ran('cat', [path]) case final text?) return text;
    }
    return null;
  }
}

/// The exit code the planner ends with where a folder on the way to its files is not safe to use.
final _unsafeFolder = RegExp(r'^ExecMainStatus=78$', multiLine: true);

/// What the planner's own line about that folder begins with.
const _notStarted = 'porelo-planner: not started: ';

/// Where the service stands by [shown], what `systemctl --user show -p LoadState,UnitFileState,ActiveState,MainPID`
/// printed: only the three answers known are taken as such; anything else is said as it came.
PlannerServiceState plannerServiceStateOf(String shown) {
  final values = <String, String>{
    for (final line in shown.split('\n'))
      if (line.indexOf('=') case final at when at > 0) line.substring(0, at).trim(): line.substring(at + 1).trim(),
  };
  final load = values['LoadState'];
  final active = values['ActiveState'];
  final file = values['UnitFileState'] ?? '';
  return switch ((load, active)) {
    ('not-found', _) => const PlannerServiceMissing(),
    ('loaded', 'active') => PlannerServiceRunning(
      mainPid: switch (int.tryParse(values['MainPID'] ?? '')) {
        final pid? when pid > 0 => pid,
        _ => null,
      },
    ),
    ('loaded', 'inactive') => const PlannerServiceStopped(),
    ('loaded', 'failed') => const PlannerServiceStopped(failed: true),
    _ => PlannerServiceUnclear(
      'systemctl says $plannerUnit is ${load ?? 'of no load state'}, ${active ?? 'of no active state'}'
      '${file.isEmpty ? '' : ', $file'}.',
    ),
  };
}

/// [answered], a package's version as dpkg or rpm prints it, in the planner's own form, its Debian revision or rpm
/// release dropped; null where it is not of that form, so no restart is offered on a guess.
String? plannerPackageVersion(String answered) {
  final version = answered.trim().replaceFirst(RegExp(r'-[0-9][0-9A-Za-z.+~]*$'), '');
  return _packageVersion.hasMatch(version) ? version : null;
}

/// Whether [running] is an older build than [installed], both in the planner's own form, ordered as dpkg orders them:
/// `x.y.z~snapshot.<run>` before `x.y.z`; null where either is of another form.
bool? plannerVersionOlder(String running, String installed) {
  final a = _versionParts(running);
  final b = _versionParts(installed);
  if (a == null || b == null) return null;
  for (var i = 0; i < a.length; i++) {
    if (a[i] != b[i]) return a[i] < b[i];
  }
  return false;
}

/// A version's parts in order, a release counting after every snapshot of it: `[x, y, z, run]` with run the
/// snapshot's run, or the largest run for a release.
List<int>? _versionParts(String version) {
  final match = _packageVersion.firstMatch(version);
  if (match == null) return null;
  return [
    int.parse(match.group(1)!),
    int.parse(match.group(2)!),
    int.parse(match.group(3)!),
    match.group(4) == null ? 1 << 31 : int.parse(match.group(4)!),
  ];
}

/// The install command for the distribution [osRelease], the text of `/etc/os-release`, names by its `ID` or
/// `ID_LIKE`; null where it names none the package is built for.
String? plannerInstallLine(String? osRelease) {
  if (osRelease == null) return null;
  final ids = <String>{
    for (final line in osRelease.split('\n'))
      if (RegExp(r'^(ID|ID_LIKE)=(.*)$').firstMatch(line.trim()) case final match?)
        ...match.group(2)!.replaceAll('"', '').replaceAll("'", '').split(' ').where((id) => id.isNotEmpty),
  };
  if (ids.intersection(const {'debian', 'ubuntu'}).isNotEmpty) return 'sudo apt install $plannerUnit';
  if (ids.intersection(const {'fedora', 'rhel'}).isNotEmpty) return 'sudo dnf install $plannerUnit';
  return null;
}

final _packageVersion = RegExp(r'^([0-9]{1,9})\.([0-9]{1,9})\.([0-9]{1,9})(?:~snapshot\.([0-9]{1,9}))?$');

String _said(String words) {
  final line = words.trim().split('\n').where((each) => each.trim().isNotEmpty).take(3).join(' ').trim();
  return line.isEmpty ? '.' : ': $line';
}

String _words(Object error) => switch (error) {
  ProcessException(:final message) when message.isNotEmpty => message,
  BlockRefusal(:final words) => words,
  _ => '$error',
};

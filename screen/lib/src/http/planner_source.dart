import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter/foundation.dart';

import '../client.dart';
import '../models.dart';
import '../planning_limits.dart';
import '../seconds.dart';
import '../story_work_order.dart';
import '../task_runs.dart';
import '../work_reply.dart';
import 'planner_link.dart';
import 'windows_access.dart';

export 'planner_link.dart' show PlannerNotProven, PlannerProofFailure;

/// Where a project's planning is kept, as the planner is told it before its first read.
class PlannerProject {
  /// Takes the project's own repository's clone URL and the branch to read, the default branch when null.
  const PlannerProject(this.repository, [this.branch]);

  /// The clone URL of the project's own repository.
  final String repository;

  /// The branch to read and write, or null for the repository's default branch.
  final String? branch;

  Map<String, dynamic> _toJson() => {'repository': repository, 'branch': ?branch};

  @override
  bool operator ==(Object other) => other is PlannerProject && other.repository == repository && other.branch == branch;

  @override
  int get hashCode => Object.hash(repository, branch);
}

/// Answers where [project]'s planning is kept; it may throw when the window knows no repository for it.
typedef PlannerProjects = FutureOr<PlannerProject> Function(String project);

/// The planner's address as the planner writes it in `porelo-planner/planner.json` under the runtime directory: a
/// port on the loopback address and the token every call is signed under; the token itself is never sent.
class PlannerAddress {
  /// Takes a port and a token, refusing what the planner would never have written.
  PlannerAddress(this.port, this.token) {
    if (port < 1 || port > 65535) {
      throw const PlanningRefusal('BadAddress', {}, 'the planner port is out of range');
    }
    if (!_token.hasMatch(token)) {
      throw const PlanningRefusal('BadAddress', {}, 'the planner token is empty or malformed');
    }
  }

  /// Reads the address file's text: `{"port": <int>, "token": "<text>"}`.
  factory PlannerAddress.parse(String text) {
    final Object? json;
    try {
      json = jsonDecode(text);
    } on FormatException {
      throw const PlanningRefusal('BadAddress', {}, 'the planner address file is not JSON');
    }
    if (json is! Map<String, dynamic> || json['port'] is! int || json['token'] is! String) {
      throw const PlanningRefusal('BadAddress', {}, 'the planner address file lacks a port or a token');
    }
    return PlannerAddress(json['port'] as int, json['token'] as String);
  }

  /// Reads the address file the planner of this account wrote under [runtimeDirectory], `XDG_RUNTIME_DIR` when
  /// null; when that is blank, under `<runUser>/<uid>` as the planner falls back, with the uid [uid] answers.
  ///
  /// The file is trusted only when no other account can have placed or swapped it: every directory above the
  /// runtime directory belongs to root or this account, one others may write being sticky as `/tmp` is; the runtime
  /// directory, its `porelo-planner` directory and `planner.json` are this account's, no symbolic link, and closed to
  /// group and others. [stat] answers each path's owner and mode, the link itself for a link.
  ///
  /// On Windows, [windows] by default, the base is [runtimeDirectory], `LOCALAPPDATA` of [environment] when null, and
  /// the file is held to the planner's own rules there, as [WindowsAccess] states them: every directory from the
  /// drive's root down to the base safe from other accounts, the base, `porelo-planner` and `planner.json` the
  /// account's alone. [access] answers the paths in [WindowsAccess]'s form, or null when it cannot; by default
  /// [WindowsAccess.ask] does, and it and the read of the file are given as long as [limits]' `machines` says.
  static Future<PlannerAddress> read({
    String? runtimeDirectory,
    String runUser = '/run/user',
    Future<int?> Function() uid = _ownUid,
    Future<List<({int owner, int mode})>?> Function(List<String> paths) stat = _stat,
    bool? windows,
    Map<String, String>? environment,
    Future<String?> Function(List<String> paths, String systemRoot)? access,
    Future<String?> Function(String path) realPath = _realPath,
    PlanningLimits limits = PlanningLimits.ones,
  }) async {
    if (windows ?? Platform.isWindows) {
      return _readOnWindows(
        runtimeDirectory,
        environment ?? Platform.environment,
        access ?? (paths, systemRoot) => WindowsAccess.ask(paths, systemRoot: systemRoot, limits: limits),
        realPath,
        limits.machinesOf(_windowsRead),
      );
    }
    var runtime = runtimeDirectory ?? Platform.environment['XDG_RUNTIME_DIR'] ?? '';
    if (runtime.trim().isEmpty) {
      final own = await uid();
      if (own == null) {
        throw const PlanningRefusal('NoAddress', {}, 'XDG_RUNTIME_DIR is not set and this account\'s uid is unknown');
      }
      runtime = '$runUser/$own';
    }
    if (!runtime.startsWith('/')) {
      throw const PlanningRefusal('NoAddress', {}, 'XDG_RUNTIME_DIR is not an absolute path');
    }
    final own = await uid();
    if (own == null) {
      throw const PlanningRefusal('NoAddress', {}, 'this account\'s uid is unknown');
    }
    final steps = runtime.split('/').where((step) => step.isNotEmpty).toList();
    // A `.` or `..`, or a trailing `/.`, would let a link stand where the checks below see a directory.
    if (steps.any((step) => step == '.' || step == '..')) {
      throw const PlanningRefusal('BadAddress', {}, 'XDG_RUNTIME_DIR names . or ..');
    }
    final base = '/${steps.join('/')}';
    final above = ['/', for (var count = 1; count < steps.length; count++) '/${steps.take(count).join('/')}'];
    final path = '$base/$directory/$file';
    final paths = [...above, base, '$base/$directory', path];
    final entries = await stat(paths);
    if (entries == null || entries.length != paths.length) {
      throw PlanningRefusal('NoAddress', const {}, 'no planner runs: $path cannot be read');
    }
    for (var index = 0; index < above.length; index++) {
      _above(above[index], entries[index], own);
    }
    _ownOnly(base, entries[above.length], own, _directoryType);
    _ownOnly('$base/$directory', entries[above.length + 1], own, _directoryType);
    _ownOnly(path, entries[above.length + 2], own, _fileType);
    return _readBounded(path);
  }

  static Future<PlannerAddress> _readOnWindows(
    String? runtimeDirectory,
    Map<String, String> environment,
    Future<String?> Function(List<String> paths, String systemRoot) access,
    Future<String?> Function(String path) realPath,
    Duration readLimit,
  ) async {
    final base = runtimeDirectory ?? _variable(environment, 'LOCALAPPDATA');
    if (base.trim().isEmpty) {
      throw const PlanningRefusal('NoAddress', {}, 'LOCALAPPDATA is not set');
    }
    _drivePath(base, 'LOCALAPPDATA');
    final systemRoot = _variable(environment, 'SystemRoot');
    _drivePath(systemRoot, 'SystemRoot');
    // As the planner holds it: a base reached through a link, a substituted drive or a mapped share is not where the
    // checks below look.
    final real = await realPath(base);
    if (real == null) {
      throw PlanningRefusal('NoAddress', const {}, 'no planner runs: $base cannot be resolved');
    }
    if (real != base) {
      throw PlanningRefusal('BadAddress', const {}, '$base is reached through a link or another drive, as $real');
    }
    final steps = base.split('\\').where((step) => step.isNotEmpty).toList();
    // The drive's root down to the base, each held to the rules of a way there, as the planner holds them.
    final above = [
      '${steps.first}\\',
      for (var count = 2; count <= steps.length; count++) steps.take(count).join('\\'),
    ];
    final own = '${above.last}\\$directory';
    final path = '$own\\$file';
    final paths = [...above, own, path];
    final answer = await access(paths, systemRoot);
    if (answer == null) {
      throw PlanningRefusal('NoAddress', const {}, 'no planner runs: Windows could not say who may change $path');
    }
    final WindowsAccess read;
    try {
      read = WindowsAccess.parse(answer, paths.length);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAddress', const {}, error.message);
    }
    final faults = [
      for (var index = 0; index < above.length; index++) read.notSafeAncestor(above[index], index),
      read.notOwnersAlone(above.last, above.length - 1, directory: true, inheriting: false),
      read.notOwnersAlone(own, above.length, directory: true, inheriting: true),
      read.notOwnersAlone(path, above.length + 1, directory: false, inheriting: false),
    ].nonNulls;
    if (faults.isNotEmpty) throw PlanningRefusal('BadAddress', const {}, faults.first);
    return _readBounded(path).timeout(
      readLimit,
      onTimeout: () => throw PlanningRefusal('NoAddress', const {}, 'no planner runs: $path was not read in time'),
    );
  }

  /// How long the address file may take to read on Windows, before the factor `machines`.
  static const _windowsRead = Duration(seconds: 10);

  /// [path] with every link and substituted drive resolved, or null when it cannot be.
  static Future<String?> _realPath(String path) async {
    try {
      return await Directory(path).resolveSymbolicLinks();
    } on FileSystemException {
      return null;
    }
  }

  /// A variable of [environment], its name in any case, as Windows reads it; empty when unset.
  static String _variable(Map<String, String> environment, String name) =>
      environment[name] ??
      environment.entries
          .firstWhere((entry) => entry.key.toLowerCase() == name.toLowerCase(), orElse: () => const MapEntry('', ''))
          .value;

  /// Refuses all but a drive's absolute path in its plain form below the drive's root: no UNC, device or `\\?\`
  /// path, no `/`, no empty, `.` or `..` step, no `:` past the drive, which would name a file's stream, and no control
  /// character.
  static void _drivePath(String value, String name) {
    final steps = value.split('\\');
    if (!_drive.hasMatch(value) || steps.contains('.') || steps.contains('..')) {
      throw PlanningRefusal('BadAddress', const {}, '$name is \'$value\', not an absolute path on a drive');
    }
  }

  static final _drive = RegExp(r'^[A-Za-z]:(\\[^\\\x00-\x1f/:]+)+$');

  /// Reads [path], refusing more than the planner ever writes.
  static Future<PlannerAddress> _readBounded(String path) async {
    RandomAccessFile? opened;
    try {
      opened = await File(path).open();
      final bytes = await opened.read(_addressBytes + 1);
      if (bytes.length > _addressBytes) {
        throw PlanningRefusal('BadAddress', const {}, '$path is too large');
      }
      return PlannerAddress.parse(utf8.decode(bytes, allowMalformed: true));
    } on FileSystemException {
      // Gone or swapped while it was read, as when the planner stops.
      throw PlanningRefusal('NoAddress', const {}, 'no planner runs: $path cannot be read');
    } finally {
      await opened?.close();
    }
  }

  /// Each path's owner and mode from stat(1), which reads a link itself, since Dart's FileStat has no owner; null
  /// when any cannot be read.
  static Future<List<({int owner, int mode})>?> _stat(List<String> paths) async {
    final ProcessResult result;
    try {
      result = await Process.run('/usr/bin/stat', ['--format=%u %f', '--', ...paths], environment: {'LC_ALL': 'C'});
    } on ProcessException {
      return null;
    }
    if (result.exitCode != 0) return null;
    final entries = <({int owner, int mode})>[];
    for (final line in const LineSplitter().convert(result.stdout as String)) {
      final fields = line.split(' ');
      final owner = fields.length == 2 ? int.tryParse(fields[0]) : null;
      final mode = fields.length == 2 ? int.tryParse(fields[1], radix: 16) : null;
      if (owner == null || mode == null) return null;
      entries.add((owner: owner, mode: mode));
    }
    return entries;
  }

  /// Refuses a directory above the runtime directory that another account could change: one not root's or this
  /// account's, or one others may write that is not sticky. A link of root or this account is followed.
  static void _above(String path, ({int owner, int mode}) entry, int own) {
    if (entry.owner != 0 && entry.owner != own) {
      throw PlanningRefusal('BadAddress', const {}, '$path belongs to another account');
    }
    final type = entry.mode & _typeBits;
    if (type == _linkType) return;
    if (type != _directoryType) {
      throw PlanningRefusal('BadAddress', const {}, '$path is not a directory');
    }
    if (entry.mode & _othersWrite != 0 && entry.mode & _sticky == 0) {
      throw PlanningRefusal('BadAddress', const {}, '$path may be changed by other accounts');
    }
  }

  /// Refuses [path] unless it is of [type], not a symbolic link, owned by [own] and with no bit for group or others.
  static void _ownOnly(String path, ({int owner, int mode}) entry, int own, int type) {
    final (:owner, :mode) = entry;
    if (mode & _typeBits != type) {
      throw PlanningRefusal('BadAddress', const {}, '$path is not a ${type == _fileType ? 'file' : 'directory'}');
    }
    if (owner != own) {
      throw PlanningRefusal('BadAddress', const {}, '$path belongs to another account');
    }
    // The planner makes them owner-only; one others may open has leaked its token or was not made by it.
    if (mode & 0x3f != 0) {
      throw PlanningRefusal('BadAddress', const {}, '$path may be read or written by other accounts');
    }
  }

  static const _typeBits = 0xf000;
  static const _directoryType = 0x4000;
  static const _fileType = 0x8000;
  static const _linkType = 0xa000;
  static const _othersWrite = 0x12;
  static const _sticky = 0x200;

  /// This account's uid from the `Uid:` line of `/proc/self/status`, or null when it cannot be read.
  static Future<int?> _ownUid() async {
    try {
      final status = await File('/proc/self/status').readAsLines();
      final line = status.firstWhere((each) => each.startsWith('Uid:'), orElse: () => '');
      return int.tryParse(line.substring(line.isEmpty ? 0 : 4).trim().split(RegExp(r'\s+')).first);
    } on FileSystemException {
      return null;
    }
  }

  /// The directory under the runtime directory.
  static const directory = 'porelo-planner';

  /// The file the planner writes there.
  static const file = 'planner.json';

  static const _addressBytes = 4096;

  // The token68 characters, as the planner writes them.
  static final _token = RegExp(r'^[A-Za-z0-9._~+/=-]+$');

  /// The planner's port on the loopback address.
  final int port;

  /// The token every call is signed under, for the planner's caller alone; never sent.
  final String token;

  /// The planner's base URI.
  Uri get base => Uri(scheme: 'http', host: '127.0.0.1', port: port);

  /// Never the token, so a log line or an error cannot show it.
  @override
  String toString() => 'PlannerAddress($base)';
}

/// One answer of the planner to [callPlanner], its proof checked.
class PlannerAnswer {
  /// Takes the status, the content type's MIME type and the body.
  const PlannerAnswer(this.status, this.type, this.body);

  /// The HTTP status.
  final int status;

  /// The MIME type of the content type, such as `application/json`; null when none or malformed.
  final String? type;

  /// The body as received.
  final Uint8List body;

  /// The body as a JSON object, or null when it is none.
  Map<String, dynamic>? get json => HttpPlanningSource._json(body);
}

/// Calls this account's planner once, as the window's own calls do: reads the address file under [runtimeDirectory]
/// (or takes [address]), has the listener on its port prove the token, then builds, signs and sends [method] on the
/// path [segments] with [json] as its body, in this one function, so what is signed and what is sent cannot differ.
///
/// A 401 proves the planner again from the address file read anew and sends the request once more only when another
/// planner, by port or token, is found. Throws [PlannerNotProven] when the listener is not this account's planner,
/// a [PlanningRefusal] named `NoAddress` or `BadAddress` when the address file cannot be trusted, `PlannerUnreachable`
/// when nothing listens, `TimedOut` past [timeout], and `AnswerTooLarge` past [maxBody]; any other status is
/// answered as it is.
///
/// [timeout], 30 s, and [proofTimeout], 60 s, are times [limits]' `services` unless given; the back-off after a
/// failed proof follows its `retries`, and the address file's read its `machines`.
Future<PlannerAnswer> callPlanner(
  String method,
  List<String> segments, {
  Map<String, Object?>? json,
  String? runtimeDirectory,
  Future<PlannerAddress> Function()? address,
  Duration? timeout,
  Duration? proofTimeout,
  int maxBody = 1024 * 1024,
  PlanningLimits limits = PlanningLimits.ones,
}) async {
  final limit = timeout ?? limits.servicesOf(HttpPlanningSource.defaultTimeout);
  final link = PlannerLink(
    address ?? () => PlannerAddress.read(runtimeDirectory: runtimeDirectory, limits: limits),
    timeout: limit,
    proofTimeout: proofTimeout ?? limits.servicesOf(HttpPlanningSource.defaultProofTimeout),
    backoff: limits.retryPauseOf(HttpPlanningSource.defaultBackoff),
    backoffMost: limits.retryPauseOf(HttpPlanningSource.defaultBackoffMost),
  );
  final body = json == null ? null : utf8.encode(jsonEncode(json));
  try {
    for (var sent = 0; ; sent++) {
      final proven = await link.proven();
      PlannerSigned? signed;
      try {
        final (response, bytes) = await () async {
          signed = await link.open(
            proven,
            method,
            Uri(pathSegments: segments),
            body: body,
            type: body == null ? null : 'application/json',
            headers: const {HttpHeaders.acceptHeader: 'application/json, application/problem+json'},
          );
          final response = await signed!.request.close();
          final bytes = BytesBuilder(copy: false);
          if (response.contentLength > maxBody) {
            await response.listen(null).cancel();
            throw PlanningRefusal('AnswerTooLarge', const {}, 'the planner answered more than $maxBody bytes');
          }
          await for (final chunk in response) {
            bytes.add(chunk);
            if (bytes.length > maxBody) {
              throw PlanningRefusal('AnswerTooLarge', const {}, 'the planner answered more than $maxBody bytes');
            }
          }
          return (response, bytes.takeBytes());
        }().timeout(limit);
        if (response.statusCode == HttpStatus.unauthorized) {
          if (sent == 0 && await link.refused(proven)) continue;
          throw PlannerNotProven(PlannerProofFailure.signatureRefused, proven.address.port);
        }
        if (!PlannerLink.proves(signed!, response, bytes)) throw link.unproven(proven);
        String? type;
        try {
          type = response.headers.contentType?.mimeType;
        } on HttpException {
          type = null;
        }
        return PlannerAnswer(response.statusCode, type, bytes);
      } on TimeoutException {
        signed?.request.abort();
        throw PlanningRefusal(
          signed == null ? 'PlannerUnreachable' : 'TimedOut',
          const {},
          'the planner did not answer within ${secondsOf(limit)} s',
        );
      } on SocketException catch (error) {
        throw PlanningRefusal(
          'PlannerUnreachable',
          const {},
          'the planner cannot be reached: ${error.osError?.message ?? error.message}',
        );
      } on HttpException catch (error) {
        throw PlanningRefusal('PlannerUnreachable', const {}, 'the planner cannot be reached: ${error.message}');
      }
    }
  } finally {
    link.close();
  }
}

/// The planner's board reads over HTTP, as its REST description gives them.
///
/// Before its first read of a project it tells the planner the project's repository (`PUT /projects/{project}`),
/// and again once when a read answers `NoSuchProject`, such as after the planner restarted. An
/// `application/problem+json` answer arrives as a [PlanningRefusal] named after `urn:porelo-planner:`; what the
/// planner does not offer yet - run reads, stops and reading decisions - as [PlanningUnsupported].
class HttpPlanningSource extends ChangeNotifier implements PlanningSource, PlanningReconnect, PlanningLimited {
  /// Calls the planner at [base], a loopback `http` address, signing under [token]; [projects] names each project's
  /// repository.
  ///
  /// Before its first request, and again after a connection error, a timeout, a stream it opens again or a 401, it
  /// has the listener prove the token, waiting at most [proofTimeout]; [address], when given, reads the address
  /// anew for each proof, as [fromAddressFile] reads the address file, and [base] and [token] are only the first.
  ///
  /// Each limit not given is its default times its group's factor in [limits]: [timeout], [writeTimeout] and
  /// [proofTimeout] follow `services`, [backoff] and [backoffMost] follow `retries`. [loadStale] and [silence] are
  /// built on the planner's own fixed intervals and follow none.
  HttpPlanningSource(
    Uri base,
    String token,
    this.projects, {
    this.label = 'planner',
    this.limits = PlanningLimits.ones,
    Duration? timeout,
    Duration? writeTimeout,
    this.loadStale = const Duration(seconds: 20),
    this.maxBody = 16 * 1024 * 1024,
    this.silence = const Duration(seconds: 45),
    Duration? backoff,
    Duration? backoffMost,
    Duration? proofTimeout,
    Future<PlannerAddress> Function()? address,
  }) : _first = base,
       timeout = timeout ?? limits.servicesOf(defaultTimeout),
       writeTimeout = writeTimeout ?? limits.servicesOf(defaultWriteTimeout),
       backoff = backoff ?? limits.retryPauseOf(defaultBackoff),
       backoffMost = backoffMost ?? limits.retryPauseOf(defaultBackoffMost) {
    final host = InternetAddress.tryParse(base.host);
    final bare = base.userInfo.isEmpty && !base.hasQuery && !base.hasFragment && (base.path == '' || base.path == '/');
    if (base.scheme != 'http' || host == null || !host.isLoopback || !base.hasPort || !bare) {
      throw ArgumentError.value(base.toString(), 'base', 'not an http address on the loopback interface');
    }
    if (!PlannerAddress._token.hasMatch(token)) {
      throw ArgumentError('the planner token is empty or malformed', 'token');
    }
    final fixed = PlannerAddress(base.port, token);
    _link = PlannerLink(
      address ?? () async => fixed,
      host: base.host,
      timeout: this.timeout,
      proofTimeout: proofTimeout ?? limits.servicesOf(defaultProofTimeout),
      backoff: this.backoff,
      backoffMost: this.backoffMost,
    );
  }

  /// Calls the planner whose address [address] gives, each limit its default times its group's factor in [limits].
  factory HttpPlanningSource.at(
    PlannerAddress address,
    PlannerProjects projects, {
    String label = 'planner',
    PlanningLimits limits = PlanningLimits.ones,
  }) => HttpPlanningSource(address.base, address.token, projects, label: label, limits: limits);

  /// Calls the planner this account runs, read from its address file under [runtimeDirectory], and read again before
  /// each proof, so a planner started anew on another port or with another token is found; each limit, the address
  /// file's read included, is its default times its group's factor in [limits].
  static Future<HttpPlanningSource> fromAddressFile(
    PlannerProjects projects, {
    String? runtimeDirectory,
    String label = 'planner',
    PlanningLimits limits = PlanningLimits.ones,
  }) async {
    final first = await PlannerAddress.read(runtimeDirectory: runtimeDirectory, limits: limits);
    return HttpPlanningSource(
      first.base,
      first.token,
      projects,
      label: label,
      limits: limits,
      address: () => PlannerAddress.read(runtimeDirectory: runtimeDirectory, limits: limits),
    );
  }

  /// One request's limit before the factor `services`.
  static const defaultTimeout = Duration(seconds: 30);

  /// One write's limit before the factor `services`.
  static const defaultWriteTimeout = Duration(minutes: 2);

  /// The proof's limit before the factor `services`.
  static const defaultProofTimeout = Duration(seconds: 60);

  /// The first wait before the stream is opened again, or after a failed proof, before the factor `retries`.
  static const defaultBackoff = Duration(seconds: 1);

  /// The longest such wait before the factor `retries`.
  static const defaultBackoffMost = Duration(seconds: 30);

  /// The factors this source's limits follow, and those of each board made from it.
  @override
  final PlanningLimits limits;

  final Uri _first;

  /// The planner's base URI: the one proven last, or the first one given.
  Uri get base => _link.port == null ? _first : _first.replace(port: _link.port);

  /// Where each project's planning is kept.
  final PlannerProjects projects;

  @override
  final String label;

  /// How long one HTTP request may take, from connecting to the last byte of its answer; a source call that makes
  /// several requests, such as a snapshot or a retry after `NoSuchProject`, may take several times as long.
  final Duration timeout;

  /// How long a write may take in place of [timeout]: a move of a story with many issues writes each of them at the
  /// forge, and a planner's own answer, its refusal included, must reach the card rather than a wait that ran out.
  final Duration writeTimeout;

  /// How long a read the planner told may go untold before it counts as ended: it tells one every few seconds, and a
  /// read that ended without a word must not hold its bar.
  final Duration loadStale;

  /// The most bytes one answer may have, and one event of the stream.
  final int maxBody;

  /// How long the stream may stay without a line before its connection counts as lost; the planner sends one at
  /// least every 15 s.
  final Duration silence;

  /// The first wait before the stream is opened again; it doubles with each failure up to [backoffMost].
  final Duration backoff;

  /// The longest wait before the stream is opened again.
  final Duration backoffMost;

  /// How long the listener may take to prove it is this account's planner.
  Duration get proofTimeout => _link.proofTimeout;

  late final PlannerLink _link;
  final Set<_Watch> _reconnecting = {};

  @override
  bool isReconnecting(String project) => _reconnecting.any((watch) => watch.project == project);

  void _setReconnecting(_Watch watch, bool value) {
    final before = isReconnecting(watch.project);
    value ? _reconnecting.add(watch) : _reconnecting.remove(watch);
    if (before != isReconnecting(watch.project)) notifyListeners();
  }

  final Map<String, _Given> _given = {};

  /// How often each project was removed, so a call begun before a removal gives the planner the project no more.
  final Map<String, int> _removals = {};

  /// The removals under way, by project; a give of the project waits for its removal to end.
  final Map<String, Future<void>> _removing = {};

  /// The watches open now, by project, so a board read answered BoardLoading tells them how far the read is.
  final Map<String, Set<_Watch>> _watches = {};
  final Map<String, PlannerProject> _readSources = {};
  final Map<(String, String, String, String), (PlannerProject, StoryWorkProposal)> _proposals = {};

  static const _prefix = 'urn:porelo-planner:';
  static final _refusalName = RegExp(r'^[A-Z][A-Za-z]{1,63}$');
  static const _echo = 200;
  static const _parameters = 16;
  static const _key = 64;
  static final _name = RegExp(r'^[a-z0-9][a-z0-9._-]{0,99}$');
  // An id in the mock mode's form or a tracker's reference within the project, as the description gives them.
  static final _storyId = RegExp(r'^(ST[0-9]{1,5}|(?![^#]*\.\.)[a-z0-9][a-z0-9._-]{0,99}#[1-9][0-9]{0,8})$');
  static final _issueId = RegExp(
    r'^([A-Z]{1,4}[0-9]{1,5}(\.[0-9]{1,3})?|(?![^#]*\.\.)[a-z0-9][a-z0-9._-]{0,99}#[1-9][0-9]{0,8})$',
  );
  // An issue's or a story's id, as the versions seen name them.
  static final _itemId = RegExp('${_issueId.pattern}|${_storyId.pattern}');
  // A tracker's reference alone, as an issue made outside the project is named.
  static final _saveId = RegExp(r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$');
  static final _trackerId = RegExp(r'^(?![^#]*\.\.)[a-z0-9][a-z0-9._-]{0,99}#[1-9][0-9]{0,8}$');
  static final _login = RegExp(r'^[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}(?:\[bot\])?$');
  static const _associations = {
    'OWNER',
    'MEMBER',
    'COLLABORATOR',
    'CONTRIBUTOR',
    'FIRST_TIME_CONTRIBUTOR',
    'FIRST_TIMER',
    'MANNEQUIN',
    'NONE',
  };

  /// Closes the connections it holds; calls after it fail.
  void close() {
    _closed = true;
    _link.close();
  }

  /// Whether [close] ran, so a board read waiting for the planner's read asks no more.
  bool _closed = false;

  /// Whether a board read of [project] that the planner answered BoardLoading still has someone to show its progress
  /// to: the source is open and a watch of the project stands.
  bool _stillWatched(String project) => !_closed && (_watches[project]?.isNotEmpty ?? false);

  /// Never the token, so a log line or an error cannot show it.
  @override
  String toString() => 'HttpPlanningSource($label, $base)';

  /// Answers the board at once and again on each new revision, from the planner's event stream, opened again after
  /// a lost connection until the watch is cancelled; a refusal, or a connection not restored within [silence], ends
  /// it with an error.
  @override
  Stream<PlanningSnapshot> watchStories(String project) {
    final watch = _Watch(this, project);
    _watches.putIfAbsent(project, () => {}).add(watch);
    return PlanningWatch(
      watch.replies.stream,
      watch.reconnecting,
      loading: watch.loading,
      tellsReads: true,
      readFailed: watch.readFailed,
    );
  }

  @override
  Future<PlanningSnapshot> planningWorkflow(String project) => _snapshot(project);

  @override
  Future<PlanningSnapshot> stories(String project) => _snapshot(project);

  @override
  Future<PlanStoryDetail> getStory(String project, String story) async {
    final answer = await _read(project, ['stories', _checked('story', story, _storyId)]);
    final PlanStoryDetail detail;
    try {
      detail = PlanStoryDetail.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered a story that cannot be read: ${error.message}',
      );
    }
    _workersNamed(detail.story?.issues ?? const []);
    return detail;
  }

  @override
  Future<PlanIssueList> listStoryIssues(String project, String story) async {
    final list = PlanIssueList.from(await _read(project, ['stories', _checked('story', story, _storyId), 'issues']));
    _workersNamed(list.issues);
    return list;
  }

  @override
  Future<PlanIssueList> listIssues(String project) async {
    final given = await _told(project);
    for (var attempt = 0; attempt < 2; attempt++) {
      try {
        final list = PlanIssueList.from(
          await _pages(project, ['issues'], 'issues', given: given, query: {'story': 'none'}),
        );
        _workersNamed(list.issues);
        return list;
      } on PlanningRefusal catch (refusal) {
        if (refusal.name != 'PageChanged') rethrow;
      }
    }
    throw const PlanningRefusal('RevisionMoved', {}, 'the board changed while it was read; read it again');
  }

  @override
  Future<String> setStoryIssues(String project, String story, List<String> issues, Map<String, String> seen) async {
    final answer = await _write(
      project,
      ['stories', _checked('story', story, _storyId), 'issues'],
      {
        'issues': [for (final issue in issues) _checked('issue', issue, _issueId)],
        'seen': _seen(seen),
      },
      method: 'PUT',
    );
    return answer['revision'] as String;
  }

  @override
  Future<String> addUnlistedIssue(String project, String issue, Map<String, String> seen) async {
    final answer = await _write(
      project,
      ['items'],
      {'issue': _checked('issue', issue, _trackerId), 'seen': _seen(seen)},
    );
    return answer['revision'] as String;
  }

  @override
  Future<String> resendSave(String project, String save) async {
    final answer = await _write(project, ['saves', _checked('save', save, _saveId), 'resend'], null);
    return answer['revision'] as String;
  }

  /// Removes [project] from the planner, so it no longer opens or polls it, not even after its next start, and
  /// forgets what this source told or read of it. A project the planner does not know counts as removed. A save of
  /// it that did not end in time throws [PlanningRefusal] `WorkRecordUnavailable`; the project is removed all the
  /// same and the save goes on alone. The same refusal for a planner that cannot write its kept projects leaves the
  /// project at the planner as it was.
  ///
  /// The planner ends the project's queued saves first, so the call waits as long as a write. A give of the project
  /// under way is awaited first, the project's watches end with `NoSuchProject`, and a call begun before the removal
  /// is refused as `ProjectChanged` where it would give the planner the project again.
  Future<void> deleteProject(String project) async {
    _checked('project', project, _name);
    final removed = Completer<void>();
    _removals[project] = (_removals[project] ?? 0) + 1;
    _removing[project] = removed.future;
    final given = _given.remove(project);
    _readSources.remove(project);
    _proposals.removeWhere((key, _) => key.$1 == project);
    for (final watch in [...?_watches[project]]) {
      watch._removed();
    }
    try {
      try {
        await given?.done;
      } on Object {
        // Told to the call that gave the project; the removal follows it either way.
      }
      await _call('DELETE', _uri(project, const []), null, revision: false, wait: writeTimeout);
    } on PlanningRefusal catch (refusal) {
      if (refusal.name != 'NoSuchProject') rethrow;
    } finally {
      if (identical(_removing[project], removed.future)) _removing.remove(project);
      removed.complete();
    }
  }

  @override
  Future<void> dropSave(String project, String save) async {
    await _write(project, ['saves', _checked('save', save, _saveId)], null, method: 'DELETE', answers: false);
  }

  @override
  Future<PlanningTracker> setItemsDirectory(String project, String? directory, Map<String, String> seen) async {
    if (directory != null) {
      if (planningDirectoryFault(directory) case final fault?) {
        throw PlanningRefusal('ItemsDirectoryRefused', {'project': project}, fault);
      }
    }
    final answer = await _write(
      project,
      ['tracker', 'items'],
      {'directory': directory, 'seen': _seen(seen)},
      method: 'PUT',
      revision: false,
    );
    final tracker = PlanningTracker.from(answer);
    if (tracker == null) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a tracker it cannot name');
    }
    return tracker;
  }

  @override
  Future<PlanIssueDetail> getIssue(String project, String issue) async {
    final detail = PlanIssueDetail.from(await _read(project, ['issues', _checked('issue', issue, _issueId)]));
    _workersNamed([?detail.issue]);
    return detail;
  }

  /// Refuses an answer naming an issue's worker other than the description names; a planner older than the screen
  /// names none, and its issues are read with their worker unknown.
  static void _workersNamed(Iterable<PlanIssue> issues) {
    if (issues.any((issue) => issue.workerMalformed)) {
      throw const PlanningRefusal(
        'BadAnswer',
        {},
        'the planner answered an issue\'s worker other than AGENT or MANUAL',
      );
    }
  }

  @override
  Future<PlanningMovePreview> previewMoves(String project, List<PlanningMove> moves) async {
    final answer = await _write(
      project,
      ['moves', 'preview'],
      {
        'moves': [for (final move in moves) move.toMap()],
      },
    );
    final preview = PlanningMovePreview.from(answer);
    // A preview the window cannot read must never let a move go out unasked.
    if (!_digest.hasMatch(preview.digest) ||
        planningTargets(answer['targets']) == null ||
        preview.targets.values.any((version) => !_version.hasMatch(version)) ||
        answer['issues'] is! List ||
        answer['warnings'] is! List ||
        (answer['warnings'] as List).any((warning) => warning is! Map<String, dynamic>)) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not answer a readable preview of the move.');
    }
    return preview;
  }

  static final _digest = RegExp(r'^[0-9a-f]{64}$');

  /// An item's version as the planner names it: a Git blob id or a SHA-256, in lower-case hexadecimal.
  static final _version = RegExp(r'^([0-9a-f]{40}|[0-9a-f]{64})$');

  /// The versions seen, each id checked as an issue's or a story's and each version as the planner names one.
  static Map<String, String> _seen(Map<String, String> seen) => {
    for (final entry in seen.entries) _checked('item', entry.key, _itemId): _checked('version', entry.value, _version),
  };

  static bool _stoppedReadable(Object? stopped) {
    bool text(Object? value) => value is String && value.trim().isNotEmpty;
    return stopped is List &&
        stopped.every(
          (run) =>
              run is Map<String, dynamic> &&
              text(run['story']) &&
              text(run['run']) &&
              run['tasks'] is List &&
              (run['tasks'] as List).every(
                (task) => task is Map<String, dynamic> && text(task['task']) && text(task['containerId']),
              ),
        );
  }

  @override
  Future<PlanningMoveResult> saveMoves(
    String project,
    List<PlanningMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
  }) async {
    final answer = await _write(
      project,
      ['moves'],
      {
        'seen': _seen(seen),
        'moves': [for (final move in moves) move.toMap()],
        'digest': digest,
        'confirm': confirm,
      },
    );
    final moved = answer['moved'];
    if ((answer['revision'] as String).trim().isEmpty ||
        moved is! List ||
        moved.any((item) => item is! String || !_issueId.hasMatch(item)) ||
        moved.toSet().length != moved.length) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not confirm the saved revision and moved issues.');
    }
    // Every task a confirmed save stopped must be ended, so an answer that names them unreadably is refused whole.
    if (!_stoppedReadable(answer['stopped'])) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not say which runs the save stopped.');
    }
    return PlanningMoveResult.from(answer);
  }

  /// The correction's body as the planner reads it, each field checked before it leaves the window.
  static Map<String, dynamic> _correction(PlanningCorrection correction) => {
    if (correction.story case final story?) 'story': _checked('story', story, _storyId),
    if (correction.issue case final issue?) 'issue': _checked('issue', issue, _issueId),
    if (correction.repository case final repository?) 'repository': _checked('repository', repository, _name),
    'warning': _checked('warning', correction.warning, _kindName),
    if (correction.choice case final choice?) 'choice': _checked('choice', choice, _choiceName),
  };

  static final _kindName = RegExp(r'^[A-Z][A-Za-z]{0,63}$');
  static final _choiceName = RegExp(r'^[A-Za-z][A-Za-z0-9 _-]{0,63}$');

  @override
  Future<PlanningCorrectionPreview> previewCorrection(String project, PlanningCorrection correction) async {
    final answer = await _write(project, ['corrections', 'preview'], _correction(correction));
    final preview = PlanningCorrectionPreview.from(answer);
    // A preview the window cannot read, or one of another change than asked, must never let a correction go out.
    if (!_digest.hasMatch(preview.digest) ||
        planningTargets(answer['targets']) == null ||
        preview.targets.values.any((version) => !_version.hasMatch(version)) ||
        answer['to'] is! String ||
        answer['from'] is! String ||
        // Every call a repository's correction makes is shown before the person confirms it.
        PlanLabelCall.readAll(answer['calls']) == null ||
        !preview.answers(correction)) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not answer a readable preview of the correction.');
    }
    return preview;
  }

  @override
  Future<PlanningCorrectionSaved> saveCorrection(
    String project,
    PlanningCorrection correction,
    Map<String, String> seen, {
    required String digest,
  }) async {
    final answer = await _write(
      project,
      ['corrections'],
      {..._correction(correction), 'seen': _seen(seen), 'digest': _checked('digest', digest, _digest)},
    );
    if ((answer['revision'] as String).trim().isEmpty) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not confirm the saved revision.');
    }
    return PlanningCorrectionSaved.from(answer);
  }

  @override
  Future<PlanningIssueAdded> createIssue(
    String project,
    String repository,
    String title,
    String mustBeTrue,
    String? size,
    Map<String, String> seen, {
    IssueWorker worker = IssueWorker.agent,
    String? task,
    bool confirm = false,
  }) async {
    final answer = await _write(
      project,
      ['issues'],
      {
        'repository': _checked('repository', repository, _name),
        'title': title,
        'mustBeTrue': mustBeTrue,
        'size': ?size,
        'worker': worker.wire,
        'seen': _seen(seen),
        'task': ?task,
        if (confirm) 'confirm': true,
      },
    );
    final id = answer['id'];
    if (id is! String || !_issueId.hasMatch(id)) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not confirm the new issue\'s id.');
    }
    return PlanningIssueAdded(id: id, revision: answer['revision'] as String);
  }

  @override
  Future<String> setPriority(String project, String story, String priority, Map<String, String> seen) async {
    if (!planningPriorities.contains(priority)) {
      throw PlanningRefusal('PriorityNotAllowed', {'story': story}, 'the priority is none of $planningPriorities');
    }
    final answer = await _write(
      project,
      ['stories', _checked('story', story, _storyId), 'priority'],
      {'priority': priority, 'seen': _seen(seen)},
      method: 'PUT',
    );
    return answer['revision'] as String;
  }

  @override
  Future<String> setIssuePriority(String project, String issue, String priority, Map<String, String> seen) async {
    if (!planningPriorities.contains(priority)) {
      throw PlanningRefusal('PriorityNotAllowed', {'issue': issue}, 'the priority is none of $planningPriorities');
    }
    final answer = await _write(
      project,
      ['issues', _checked('issue', issue, _issueId), 'fields'],
      {'priority': priority, 'seen': _seen(seen)},
      method: 'PUT',
    );
    return answer['revision'] as String;
  }

  @override
  Future<String> setLabels(
    String project,
    String item,
    List<String> labels,
    Map<String, String> seen, {
    required bool story,
  }) async {
    final id = story ? _checked('story', item, _storyId) : _checked('issue', item, _issueId);
    final asked = <String>{};
    for (final label in labels) {
      // The planner sets only the topic labels; a name outside them or given twice is never sent.
      if (!planningTopicLabels.contains(label) || !asked.add(label)) {
        throw PlanningRefusal('LabelNotAllowed', {
          'item': item,
          'label': planningTopicLabels.contains(label) ? label : _labelShown(label),
        }, 'the label is none of $planningTopicLabels, or named twice');
      }
    }
    final answer = await _write(
      project,
      [story ? 'stories' : 'issues', id, 'text'],
      {'labels': labels, 'seen': _seen(seen)},
      method: 'PUT',
    );
    return answer['revision'] as String;
  }

  /// [label] as a refusal may name it: a label name the tracker could hold, or empty.
  static String _labelShown(String label) => _labelName.hasMatch(label) ? label : '';

  static final _labelName = RegExp(
    r'^[^\x00-\x1f\x7f-\x9f\xad\u034f\u061c\u180e\u200b-\u200f\u202a-\u202e\u2060-\u2064\u2066-\u206f\ufeff\u2028\u2029\u{e0000}-\u{e007f}]{1,50}$',
    unicode: true,
  );

  @override
  Future<PlanningWorkerSaved> setWorker(
    String project,
    String issue,
    IssueWorker worker,
    Map<String, String> seen,
  ) async {
    final answer = await _write(
      project,
      ['issues', _checked('issue', issue, _issueId), 'worker'],
      {'worker': worker.wire, 'seen': _seen(seen)},
      method: 'PUT',
    );
    return PlanningWorkerSaved(revision: answer['revision'] as String);
  }

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async {
    final answer = await _write(
      project,
      ['stories', _checked('story', story, _storyId), 'proposal'],
      {'to': to, 'issues': ?issues},
    );
    try {
      final proposal = StoryWorkOrder.readProposal(answer);
      _proposals[(project, story, to, _chosen(issues))] = (_given[project]!.source, proposal);
      // The expected defaults must not be changeable through a proposal handed to a caller.
      return StoryWorkOrder.readProposal(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  /// A proposal for chosen issues is kept apart from the story's own, so one never stands for the other.
  static String _chosen(List<String>? issues) => issues == null ? '' : issues.join(' ');

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    // Capture the decision before yielding, since a dialog may keep mutable choice collections.
    _seen(request.seen);
    final body = jsonDecode(jsonEncode(request.toMap())) as Map<String, dynamic>;
    final supplied = StoryWorkProposal.from(
      jsonDecode(
        jsonEncode({
          'revision': '',
          'modes': [request.mode],
          'repositories': [for (final repo in request.proposedRepositories) repo.toMap()],
        }),
      ) as Map<String, dynamic>,
    );
    final project = request.project;
    _checked('story', request.story, _storyId);
    final given = await _bound(project);
    var saved = _proposals[(project, request.story, request.to, _chosen(request.issues))];
    if (saved != null && saved.$1 != given.source) {
      throw const PlanningRefusal('ProjectChanged', {}, 'The proposal belongs to a different project repository.');
    }
    if (saved == null) {
      if (supplied.repositories.isNotEmpty) {
        saved = (given.source, supplied);
      } else {
        await proposeStoryWork(project, request.story, request.to, issues: request.issues);
        saved = _proposals[(project, request.story, request.to, _chosen(request.issues))]!;
      }
    }
    final captured = StoryWorkRequest(
      project: project,
      story: request.story,
      to: request.to,
      mode: request.mode,
      seen: Map.unmodifiable(request.seen),
      subAgents: const [],
      proposedRepositories: body['repositories'] == null
          ? const []
          : (body['repositories'] as List).cast<Map<String, dynamic>>().map(PlanRepositoryWork.from).toList(),
    );
    final answer = await _write(project, ['stories', request.story, 'work'], body);
    try {
      return StoryWorkOrder.from(answer, request: captured, proposal: saved.$2);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<String?> refreshProject(String project) async {
    // A fetch changes no state, so it follows a changed repository as a read does; Reload depends on that.
    final given = await _told(project);
    final uri = _uri(project, const ['refresh']);
    Map<String, dynamic> answer;
    // Its revision is checked here: null only for a tracked project that holds no board yet, whose read goes on and
    // whose board comes on the watch.
    try {
      answer = await _call('POST', uri, null, revision: false);
    } on PlanningRefusal catch (refusal) {
      if (refusal.name != 'NoSuchProject') rethrow;
      await _retell(project, given);
      answer = await _call('POST', uri, null, revision: false);
    }
    await _stillBound(project, given);
    final revision = answer['revision'];
    if (!answer.containsKey('revision') || revision != null && (revision is! String || revision.trim().isEmpty)) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner\'s answer is not a JSON object with a revision');
    }
    return revision as String?;
  }

  @override
  Future<String> refreshItem(String project, String item) async {
    // A read anew changes no state, so it follows a changed repository as a read does, as refreshProject does.
    final given = await _told(project);
    final uri = _uri(project, ['items', _checked('item', item, _itemId), 'refresh']);
    Map<String, dynamic> answer;
    // It may read the whole project first, when no board is held yet or the project's files changed: it waits as
    // long as a write does.
    try {
      answer = await _call('POST', uri, null, wait: writeTimeout);
    } on PlanningRefusal catch (refusal) {
      if (refusal.name != 'NoSuchProject') rethrow;
      await _retell(project, given);
      answer = await _call('POST', uri, null, wait: writeTimeout);
    }
    await _stillBound(project, given);
    return answer['revision'] as String;
  }

  @override
  Future<PlanningTaskOrder> discussIdea(String project, String idea) async {
    // The offer is not bound to the store, so its answer carries no revision.
    final answer = await _write(project, ['ideas', 'discussion'], {'idea': idea}, revision: false);
    try {
      final task = PlanningTaskOrder.from(answer);
      if (!task.discussion) throw const FormatException('The planner answered a task that is no discussion.');
      return task;
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<StoryWorkStatus> getStoryWork(String project, String story) async {
    final answer = await _runRead(project, ['stories', _checked('story', story, _storyId), 'work']);
    final status = _status(answer, nullable: true);
    PlanningRun.on(this, project, story).observe(status.work);
    return status;
  }

  @override
  Future<StoryWorkStatus> stopStoryWork(String project, String story, {String? run}) async {
    _checked('story', story, _storyId);
    final local = PlanningRun.on(this, project, story)..cancel();
    final answer = await _write(
      project,
      ['stories', story, 'work', 'stop'],
      run == null ? null : {'run': run},
      revision: false,
    );
    final status = _status(answer, nullable: true);
    local.observe(status.work);
    return status;
  }

  StoryWorkStatus _status(Map<String, dynamic> answer, {required bool nullable}) {
    try {
      if (!answer.containsKey('work') || !nullable && answer['work'] == null) {
        throw const FormatException('The work record was not reported.');
      }
      if (answer['work'] != null) readWork(answer['work']);
      return StoryWorkStatus.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<PlanningIssueDetail> getPlanningIssue(String project, String issue) async {
    final answer = await _runRead(project, ['issues', _checked('issue', issue, _issueId)], revision: true);
    if (answer['issue'] is! Map<String, dynamic> || (answer['issue'] as Map)['id'] != issue) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner answered a different issue.');
    }
    final detail = PlanningIssueDetail.from(answer);
    _workersNamed([detail.issue]);
    return detail;
  }

  Future<Map<String, dynamic>> _runRead(String project, List<String> path, {bool revision = false}) async {
    final given = await _bound(project);
    Map<String, dynamic> answer;
    try {
      answer = await _call('GET', _uri(project, path), null, revision: revision);
    } on PlanningRefusal catch (error) {
      if (error.name != 'NoSuchProject') rethrow;
      await _stillBound(project, given);
      await _retell(project, given);
      await _stillBound(project, given);
      answer = await _call('GET', _uri(project, path), null, revision: revision);
    }
    await _stillBound(project, given);
    return answer;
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
  }) async {
    // A task is a URL component; the machine is only a JSON value and is preserved verbatim.
    if (!validTaskLabel(task)) throw const PlanningRefusal('InvalidName', {}, 'The task name is invalid.');
    checkLanded(event, landed);
    checkRefused(event, container, refusal);
    final answer = await _write(
      project,
      ['tasks', task, 'events'],
      {
        'offer': offer,
        'event': event.name.toUpperCase(),
        if (event != PlanningTaskEvent.refused) 'container': container,
        'machine': machine,
        if (ended != null) 'ended': ended.toMap(),
        if (event == PlanningTaskEvent.landed) 'landed': [for (final landing in landed) landing.toMap()],
        if (refusal != null) 'refusal': refusal.toMap(),
      },
    );
    try {
      return TaskEventResolution.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<ReadingResolution> resolveIssueReading(
    String project,
    String story,
    String issue,
    int round,
    String choice,
    Map<String, String> seen, {
    String? comment,
    PlanningRework? rework,
  }) async {
    _checked('story', story, _storyId);
    final run = PlanningRun.on(this, project, story);
    try {
      final answer = await _write(
        project,
        ['issues', _checked('issue', issue, _issueId), 'reading'],
        {
          'story': story,
          'round': round,
          'choice': choice,
          'comment': comment ?? '',
          'seen': _seen(seen),
          ...?rework?.wire,
        },
      );
      final resolution = ReadingResolution.from(answer);
      resolution.checkDecision(issue, choice);
      _workersNamed([?resolution.issue]);
      run.observe(resolution.work);
      return resolution;
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    } on PlanningRefusal catch (error) {
      if (error.name == 'SaveRefused') run.cancel();
      rethrow;
    }
  }

  /// The workflow and the stories read at one revision, read once more when the store moved between the two.
  Future<PlanningSnapshot> _snapshot(String project) async {
    final given = await _told(project);
    Map<String, dynamic>? workflow;
    Map<String, dynamic>? board;
    PlanningLoad? told;
    var movedAt = DateTime.now();
    for (var attempt = 0; attempt < 2; attempt++) {
      try {
        final readWorkflow = await _read(project, ['workflow']);
        final readBoard = await _pages(project, ['stories'], 'stories', given: given);
        if (readWorkflow['revision'] != readBoard['revision']) continue;
        workflow = readWorkflow;
        board = readBoard;
        break;
      } on PlanningRefusal catch (refusal) {
        if (refusal.name == 'BoardLoading') {
          // The planner reads the board whole and holds none yet: the read is shown going on, and asked again
          // after the wait the planner names, until its board comes or the read is told no more.
          // Nobody shows the read any more: the caller is gone, so the answer is its own and nothing asks again.
          if (!_stillWatched(project)) rethrow;
          final load = _loadOf(refusal);
          final now = DateTime.now();
          if (load != null && !_sameLoad(load, told)) movedAt = now;
          if (now.difference(movedAt) >= loadStale) rethrow;
          told = load ?? told;
          if (told != null) _toldLoading(project, told);
          await Future<void>.delayed(_retryAfter(refusal));
          if (!_stillWatched(project)) rethrow;
          attempt--;
          continue;
        }
        if (refusal.name != 'PageChanged') rethrow;
      }
    }
    if (workflow == null || board == null) {
      throw const PlanningRefusal('RevisionMoved', {}, 'the board changed while it was read; read it again');
    }
    await _stillBound(project, given);
    _readSources[project] = given.source;
    final PlanningSnapshot snapshot;
    try {
      snapshot = PlanningSnapshot.from({...workflow, 'stories': board['stories'], 'open': board['open']});
    } on FormatException catch (error) {
      // A task whose role cannot be read, which the contract requires, refuses the whole board.
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered a board that cannot be read: ${error.message}',
      );
    }
    if (snapshot.tracker == null) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a workflow without a tracker it can name');
    }
    _workersNamed(snapshot.stories.expand((story) => story.issues));
    return snapshot;
  }

  /// Tells [load] to every watch of [project] the planner's stream has told no read yet, so the board shows the read
  /// going on rather than a failure; the stream's own `load` events and its board take over from it.
  void _toldLoading(String project, PlanningLoad load) {
    for (final watch in [...?_watches[project]]) {
      if (watch.loading.value == null) watch._setLoad(load);
    }
  }

  /// The read a BoardLoading answer names, or null where it names no start.
  static PlanningLoad? _loadOf(PlanningRefusal refusal) {
    final parameters = refusal.parameters;
    final since = parameters['since'] is String ? DateTime.tryParse(parameters['since'] as String) : null;
    if (since == null) return null;
    int? count(Object? value) => value is int && value >= 0 ? value : null;
    final from = parameters['from'];
    return PlanningLoad(
      since: since,
      read: count(parameters['read']),
      total: count(parameters['total']),
      place: from is String && from.isNotEmpty && from.length <= 40 ? from : null,
    );
  }

  static bool _sameLoad(PlanningLoad load, PlanningLoad? other) =>
      other != null && load.since == other.since && load.read == other.read && load.total == other.total;

  /// The wait a BoardLoading answer's Retry-After names, at least a second and at most [_mostRetry].
  static Duration _retryAfter(PlanningRefusal refusal) {
    final seconds = refusal.parameters[_retryAfterKey];
    if (seconds is! int || seconds < 1) return const Duration(seconds: 1);
    final wait = Duration(seconds: seconds);
    return wait < _mostRetry ? wait : _mostRetry;
  }

  /// The longest wait a Retry-After is followed for; the stream tells a read more often than that.
  static const _mostRetry = Duration(seconds: 10);

  /// The key a refusal's Retry-After is kept under among its parameters, one the planner's parameters never use.
  static const _retryAfterKey = '_retryAfter';

  /// The most pages a read follows after the first, so a planner that never ends its pages cannot hold it.
  static const _mostPages = 1000;

  /// Reads every page at one store revision, at most [_mostPages] after the first; callers restart the entire read
  /// after PageChanged.
  Future<Map<String, dynamic>> _pages(
    String project,
    List<String> path,
    String member, {
    required _Given given,
    Map<String, String>? query,
  }) async {
    final first = await _page(project, path, given, query: query);
    var page = first;
    final items = <dynamic>[];
    final seen = <String>{};
    while (true) {
      final listed = page[member];
      if (listed is List) {
        items.addAll(listed);
      } else if (page['next'] != null || seen.isNotEmpty) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a page without its item list');
      }
      final next = page['next'];
      if (next == null) {
        await _stillBound(project, given);
        return {...first, if (listed is List) member: items};
      }
      if (next is! String || next.trim().isEmpty || next.length > 4096 || !seen.add(next)) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner answered an invalid or repeated page cursor');
      }
      if (seen.length > _mostPages) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner answered more pages than a board can have');
      }
      page = await _page(project, path, given, query: {...?query, 'after': next});
      if (page['revision'] != first['revision']) {
        throw const PlanningRefusal('PageChanged', {}, 'the board changed between pages; read it again');
      }
    }
  }

  /// Keeps an in-flight page bound to its original source, including a refused page before a retry.
  Future<Map<String, dynamic>> _page(
    String project,
    List<String> path,
    _Given given, {
    Map<String, String>? query,
  }) async {
    await _stillBound(project, given);
    try {
      return await _read(project, path, query: query);
    } finally {
      await _stillBound(project, given);
    }
  }

  /// Reads `projects/{project}/<path>`, telling the planner the project first, again whenever the window names
  /// another repository or branch for it, and again once on `NoSuchProject`.
  Future<Map<String, dynamic>> _read(String project, List<String> path, {Map<String, String>? query}) async {
    final given = await _told(project);
    final uri = _uri(project, path).replace(queryParameters: query);
    try {
      return await _call('GET', uri, null);
    } on PlanningRefusal catch (refusal) {
      if (refusal.name != 'NoSuchProject') rethrow;
      await _retell(project, given);
      return _call('GET', uri, null);
    }
  }

  Future<_Given> _bound(String project) async {
    _checked('project', project, _name);
    final given = _given[project] ?? await _told(project);
    final wanted = await projects(project);
    if (wanted != given.source || _readSources[project] != null && wanted != _readSources[project]) {
      throw const PlanningRefusal('ProjectChanged', {}, 'The project repository changed; reload planning first.');
    }
    await given.done;
    await _stillBound(project, given);
    return given;
  }

  Future<void> _stillBound(String project, _Given given) async {
    if (await projects(project) != given.source || _given[project]?.source != given.source) {
      throw const PlanningRefusal('ProjectChanged', {}, 'The project repository changed while the call waited.');
    }
  }

  Future<Map<String, dynamic>> _write(
    String project,
    List<String> path,
    Map<String, dynamic>? body, {
    bool revision = true,
    int? most,
    String method = 'POST',
    bool answers = true,
  }) async {
    final given = await _bound(project);
    final uri = _uri(project, path);
    final Map<String, dynamic> answer;
    try {
      answer = await _call(method, uri, body, revision: revision, most: most, answers: answers, wait: writeTimeout);
    } on PlanningRefusal catch (refusal) {
      // Only this explicit refusal proves the planner did not execute the write.
      if (refusal.name != 'NoSuchProject') rethrow;
      await _stillBound(project, given);
      await _retell(project, given);
      await _stillBound(project, given);
      final retried = await _call(
        method,
        uri,
        body,
        revision: revision,
        most: most,
        answers: answers,
        wait: writeTimeout,
      );
      await _stillBound(project, given);
      return retried;
    }
    await _stillBound(project, given);
    return answer;
  }

  /// Tells the planner the project unless it was told where the window keeps it now; answers what it was told.
  Future<_Given> _told(String project) async {
    _checked('project', project, _name);
    for (var removing = _removing[project]; removing != null; removing = _removing[project]) {
      await removing;
    }
    final removal = _removals[project] ?? 0;
    final wanted = await projects(project);
    _notRemovedSince(project, removal);
    var given = _given[project];
    if (given == null || given.source != wanted) given = _tell(project, wanted);
    await given.done;
    return given;
  }

  /// Tells the planner the project again after `NoSuchProject`; calls refused at the same time share one new PUT, as
  /// only the first to see the old one makes it.
  Future<void> _retell(String project, _Given given) async {
    _notRemovedSince(project, given.removal);
    final now = _given[project];
    await (now != null && !identical(now, given) ? now : _tell(project, given.source)).done;
  }

  /// Refuses a call begun when [project] had been removed [removal] times once it was removed again, so the call
  /// gives the planner no project the window removed.
  void _notRemovedSince(String project, int removal) {
    if ((_removals[project] ?? 0) != removal) {
      throw const PlanningRefusal('ProjectChanged', {}, 'The project was removed while the call waited.');
    }
  }

  /// Tells the planner where [project] is kept; reads at the same time wait on the same call.
  _Given _tell(String project, PlannerProject source) {
    final told = (
      source: source,
      done: _call('PUT', _uri(project, const []), source._toJson()),
      removal: _removals[project] ?? 0,
    );
    _given[project] = told;
    told.done.then<void>(
      (_) {},
      onError: (Object _) {
        // The next read tells the planner again instead of trusting a call that failed.
        if (identical(_given[project], told)) _given.remove(project);
      },
    );
    return told;
  }

  static String _checked(String what, String value, RegExp pattern) {
    if (!pattern.hasMatch(value)) {
      throw PlanningRefusal('InvalidName', {what: value}, 'the $what name is not a valid name');
    }
    return value;
  }

  Uri _uri(String project, List<String> path) => base.replace(pathSegments: ['projects', project, ...path]);

  Future<Map<String, dynamic>> _call(
    String method,
    Uri uri,
    Map<String, dynamic>? body, {
    bool revision = true,
    int? most,
    bool answers = false,
    Duration? wait,
  }) async {
    final waited = wait ?? timeout;
    final bytes = body == null ? null : utf8.encode(jsonEncode(body));
    for (var sent = 0; ; sent++) {
      final proven = await _link.proven();
      PlannerSigned? signed;
      try {
        final (response, answer) = await () async {
          signed = await _link.open(
            proven,
            method,
            uri,
            body: bytes,
            type: bytes == null ? null : 'application/json',
            headers: const {HttpHeaders.acceptHeader: 'application/json, application/problem+json'},
          );
          final response = await signed!.request.close();
          return (response, await _bytes(response, most: most));
        }().timeout(waited);
        if (response.statusCode == HttpStatus.unauthorized) {
          // Refused before anything ran, so it is sent again once to a planner that started anew.
          if (sent == 0 && await _link.refused(proven)) continue;
          throw PlannerNotProven(PlannerProofFailure.signatureRefused, proven.address.port);
        }
        if (!PlannerLink.proves(signed!, response, answer)) throw _link.unproven(proven);
        return _answer(method, response, answer, revision: revision, answers: answers);
      } on TimeoutException {
        _link.forget(proven);
        final opened = signed;
        // Without a connection nothing was sent, so nothing can still be under way at the planner.
        if (opened == null) {
          throw PlanningRefusal(
            'PlannerUnreachable',
            const {},
            'the planner cannot be reached: no connection within ${secondsOf(waited)} s',
          );
        }
        opened.request.abort();
        throw PlanningRefusal('TimedOut', const {}, 'the planner did not answer within ${secondsOf(waited)} s');
      } on SocketException catch (error) {
        _link.forget(proven);
        throw PlanningRefusal(
          'PlannerUnreachable',
          const {},
          'the planner cannot be reached: ${error.osError?.message ?? error.message}',
        );
      } on HttpException catch (error) {
        _link.forget(proven);
        throw PlanningRefusal('PlannerUnreachable', const {}, 'the planner cannot be reached: ${error.message}');
      }
    }
  }

  Future<List<int>> _bytes(HttpClientResponse response, {int? most}) async {
    final limit = most == null || most > maxBody ? maxBody : most;
    if (response.contentLength > limit) {
      // Cancelling the unread answer closes its connection; aborting the request no longer does once it answered.
      await response.listen(null).cancel();
      throw _tooLarge(limit);
    }
    final bytes = BytesBuilder(copy: false);
    // Leaving the loop cancels the answer, which closes its connection.
    await for (final chunk in response) {
      bytes.add(chunk);
      if (bytes.length > limit) throw _tooLarge(limit);
    }
    return bytes.takeBytes();
  }

  PlanningRefusal _tooLarge([int? limit]) =>
      PlanningRefusal('AnswerTooLarge', const {}, 'the planner answered more than ${limit ?? maxBody} bytes');

  /// Reads an answer; a PUT answers 204 unless [answers] says it answers a JSON object as a POST does.
  Map<String, dynamic> _answer(
    String method,
    HttpClientResponse response,
    List<int> bytes, {
    bool revision = true,
    bool answers = false,
  }) {
    final status = response.statusCode;
    final String? type;
    try {
      type = response.headers.contentType?.mimeType;
    } on HttpException {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner\'s answer has a malformed content type (HTTP $status)');
    }
    if (status >= 200 && status < 300) {
      if (method == 'PUT' && !answers) {
        if (status == HttpStatus.noContent) return const {};
        throw PlanningRefusal('BadAnswer', const {}, 'the planner answered HTTP $status to naming a project, not 204');
      }
      if (method == 'DELETE' && !answers) {
        if (status == HttpStatus.noContent) return const {};
        throw PlanningRefusal('BadAnswer', const {}, 'the planner answered HTTP $status to a drop, not 204');
      }
      final json = type == 'application/json' ? _json(bytes) : null;
      if (json == null ||
          revision && (json['revision'] is! String || (json['revision'] as String).trim().isEmpty) ||
          json.containsKey('type') ||
          json.containsKey('error')) {
        throw PlanningRefusal(
          'BadAnswer',
          const {},
          'the planner\'s answer is not a JSON object${revision ? ' with a revision' : ''} (HTTP $status)',
        );
      }
      return json;
    }
    if (type == 'application/problem+json') {
      if (_problem(_json(bytes)) case final refusal?) {
        final retry = int.tryParse(response.headers.value(HttpHeaders.retryAfterHeader)?.trim() ?? '');
        // A board that loads is asked for again after the wait the planner names, which rides with the refusal.
        if (refusal.name != 'BoardLoading' || retry == null || retry < 1 || retry > 3600) throw refusal;
        throw PlanningRefusal(
          refusal.name,
          Map.unmodifiable({...refusal.parameters, _retryAfterKey: retry}),
          refusal.description,
          refusal.notOffered,
        );
      }
    }
    throw PlanningRefusal(
      'Http$status',
      const {},
      _bounded('the planner answered HTTP $status ${_text(bytes)}'.trim()),
    );
  }

  PlanningRefusal? _problem(Map<String, dynamic>? json) {
    final type = json?['type'];
    if (json == null || type is! String || !type.startsWith(_prefix)) {
      return null;
    }
    final name = type.substring(_prefix.length);
    if (!_refusalName.hasMatch(name)) return null;
    final parameters = <String, dynamic>{};
    if (json['parameters'] case final Map<String, dynamic> sent) {
      for (final entry in sent.entries) {
        if (entry.key.length > _key || parameters.length == _parameters) continue;
        final value = entry.value;
        if (entry.key == 'directory') {
          // A directory is kept whole or not at all: a shortened path would name another one.
          if (value is String && planningDirectory(value)) parameters['directory'] = value;
        } else if (value is String) {
          parameters[entry.key] = _bounded(value);
        } else if (value is int && value >= 0 && value <= 2147483647) {
          parameters[entry.key] = value;
        } else if (value is List && value.every((item) => item is String)) {
          parameters[entry.key] = List<String>.unmodifiable(value.take(200).cast<String>().map(_bounded));
        }
      }
    }
    final detail = json['detail'] is String ? _bounded(json['detail'] as String) : '';
    return PlanningRefusal(name, Map.unmodifiable(parameters), detail, name == 'NotOffered');
  }

  static Map<String, dynamic>? _json(List<int> bytes) {
    try {
      final json = jsonDecode(utf8.decode(bytes));
      return json is Map<String, dynamic> ? json : null;
    } on FormatException {
      return null;
    }
  }

  static String _text(List<int> bytes) =>
      utf8.decode(bytes.take(_echo).toList(), allowMalformed: true).replaceAll(RegExp(r'[\x00-\x1f\x7f]'), ' ');

  static String _bounded(String text) => text.length <= 1000 ? text : '${text.substring(0, 1000)}...';
}

/// What the planner was told of a project, the call that told it, and how often the project had been removed then.
typedef _Given = ({PlannerProject source, Future<void> done, int removal});

/// A connection lost in a way that opening it again may mend: the failure, kept for when it is not mended.
class _Lost implements Exception {
  const _Lost(this.refusal);

  final PlanningRefusal refusal;
}

/// How one connection to the stream ended: whether it brought a board, whether it should start the waits over, and
/// what ended it.
typedef _Connection = ({bool restored, bool renewed, PlanningRefusal lost});

/// One watch of a project's board over the planner's event stream, opened again after a lost connection.
class _Watch {
  _Watch(this.source, this.project) {
    replies = StreamController<PlanningSnapshot>(onListen: () => unawaited(_run()), onCancel: _cancel);
  }

  final HttpPlanningSource source;
  final String project;
  late final StreamController<PlanningSnapshot> replies;

  // A revision travels back in the Last-Event-ID header, so it must be a short header value.
  static final _revision = RegExp(r'^[\x21-\x7e]{1,200}$');
  static const _idMost = 200;

  // A problem's name as the planner names a refusal: a plain name, never words.
  static final _problemName = RegExp(r'^[A-Z][A-Za-z0-9]{0,63}$');
  static const _newline = 10;
  static const _cancelled = PlanningRefusal('Cancelled', {}, 'the watch was cancelled');

  bool _ended = false;

  /// Whether this watch alone is recovering from a lost connection.
  final ValueNotifier<bool> reconnecting = ValueNotifier(false);

  bool get _reconnecting => reconnecting.value;

  /// How far the planner's read of the board is, as its last `load` event told; null once a board came.
  final ValueNotifier<PlanningLoad?> loading = ValueNotifier(null);

  /// Why the planner's last read after the first board failed, until the next board; the board shown stands.
  final ValueNotifier<PlanningRefusal?> readFailed = ValueNotifier(null);
  Timer? _loadEnds;

  /// Tells the read as the planner last told it; one not told again within the source's `loadStale` counts as ended,
  /// so a read that ended without a word holds no bar.
  void _setLoad(PlanningLoad? load) {
    _loadEnds?.cancel();
    _loadEnds = load == null ? null : Timer(source.loadStale, () => loading.value = null);
    loading.value = load;
  }

  void _reconnect(bool value) {
    reconnecting.value = value;
    source._setReconnecting(this, value);
  }

  /// The revision answered last, null before the first board or after the project moved to another repository.
  String? _last;
  String? _lastBoard;
  PlannerProject? _watched;
  HttpClientRequest? _request;
  StreamSubscription<List<int>>? _reading;

  /// Ends the connection being read now, if any.
  void Function()? _stop;
  Timer? _timer;
  Completer<void>? _waiting;

  void _cancel() {
    _ended = true;
    source._watches[project]?.remove(this);
    _reconnect(false);
    _setLoad(null);
    _close();
  }

  /// Ends the watch as its project was removed: it says so, and its stream is opened no more.
  void _removed() {
    _end(PlanningRefusal('NoSuchProject', {'project': project}, 'the project was removed'));
    _close();
  }

  /// Ends the connection and the wait under way.
  void _close() {
    _request?.abort();
    unawaited(_reading?.cancel());
    _stop?.call();
    _timer?.cancel();
    if (_waiting case final waiting? when !waiting.isCompleted) waiting.complete();
  }

  Future<void> _run() async {
    var wait = source.backoff;
    DateTime? lost;
    while (!_ended) {
      _Connection connection;
      try {
        connection = await _connect();
      } on _Lost catch (error) {
        connection = (restored: false, renewed: false, lost: error.refusal);
      } on PlanningRefusal catch (refusal, stack) {
        return _end(refusal, stack);
      } catch (error, stack) {
        return _end(PlanningRefusal('BadAnswer', const {}, 'the planner\'s stream cannot be read: $error'), stack);
      }
      if (_ended) return;
      // Before any board, a failure is said at once, as a read's would be.
      if (_last == null) return _end(connection.lost);
      // A stream opened again proves the planner again first: the listener on the port may be another one now.
      source._link.forget();
      if (connection.renewed) wait = source.backoff;
      final now = DateTime.now();
      // A connection that brought a board was restored; the time allowed to restore the next starts at its end.
      if (connection.restored || lost == null) lost = now;
      final left = source.silence - now.difference(lost);
      if (left <= Duration.zero) return _end(connection.lost);
      _reconnect(true);
      // Never past half the silence, so a wait a large retries factor stretches still opens the stream again before
      // the silence it waits within runs out.
      final most = source.silence ~/ 2;
      final capped = wait < most ? wait : most;
      await _sleep(capped < left ? capped : left);
      final doubled = wait * 2;
      wait = doubled > source.backoffMost ? source.backoffMost : doubled;
    }
  }

  /// [board] with [delta] applied as the planner's `BoardDelta` says, or null when the delta is malformed or does not
  /// follow the board at [frame] and its revision.
  static Map<String, dynamic>? _merged(Map<String, dynamic> board, int frame, Map<String, dynamic> delta) {
    final after = delta['after'];
    final before = delta['before'];
    final next = delta['frame'];
    if (after is! int || next is! int || next <= after || after != frame || before is! String) return null;
    if (before != board['revision'] || delta['revision'] is! String) return null;
    final stories = _collection(board, delta, 'stories', 'removedStories', 'storyOrder');
    final noStory = _collection(board, delta, 'noStory', 'removedIssues', 'noStoryOrder');
    if (stories == null || noStory == null) return null;
    const patch = {
      'frame',
      'after',
      'before',
      'stories',
      'removedStories',
      'noStory',
      'removedIssues',
      'storyOrder',
      'noStoryOrder',
    };
    return {
      ...board,
      'stories': stories,
      'noStory': noStory,
      for (final entry in delta.entries)
        if (!patch.contains(entry.key)) entry.key: entry.value,
    };
  }

  /// The rows of [member] after [delta]: the rows of each id it supplies replace those held, those of each removed id
  /// go, and the order is the delta's when it gives one; without it the held order stays, a removed id drops out and
  /// a new row follows. Null when the delta is malformed.
  static List<Object?>? _collection(
    Map<String, dynamic> board,
    Map<String, dynamic> delta,
    String member,
    String removed,
    String order,
  ) {
    final held = board[member] ?? const <Object?>[];
    final given = delta[member];
    final gone = delta[removed];
    final sequence = delta[order];
    if (held is! List || given is! List || gone is! List) return null;
    if (sequence != null && (sequence is! List || sequence.any((id) => id is! String))) return null;
    if (gone.any((id) => id is! String)) return null;
    if (given.any((row) => row is! Map || row['id'] is! String)) return null;
    final rows = <String, List<Object?>>{};
    final ids = <String>[];
    for (final row in held) {
      if (row is! Map || row['id'] is! String) return null;
      ids.add(row['id'] as String);
      rows.putIfAbsent(row['id'] as String, () => []).add(row);
    }
    gone.forEach(rows.remove);
    for (final row in given) {
      rows.remove((row as Map)['id']);
    }
    for (final row in given) {
      rows.putIfAbsent((row as Map)['id'] as String, () => []).add(row);
    }
    final used = Set<Object?>.identity();
    final result = <Object?>[];
    void take(String id) {
      final list = rows[id];
      if (list == null || list.isEmpty) return;
      final row = list.removeAt(0);
      used.add(row);
      result.add(row);
    }

    if (sequence is List) {
      for (final id in sequence) {
        if (rows[id as String]?.isEmpty ?? true) return null;
        take(id);
      }
      return result;
    }
    ids.forEach(take);
    for (final row in given) {
      if (!used.contains(row)) result.add(row);
    }
    return result;
  }

  void _end(PlanningRefusal failure, [StackTrace? stack]) {
    if (_ended) return;
    _ended = true;
    source._watches[project]?.remove(this);
    _reconnect(false);
    _setLoad(null);
    replies.addError(failure, stack);
    unawaited(replies.close());
  }

  Future<void> _sleep(Duration wait) {
    final waiting = _waiting = Completer<void>();
    _timer = Timer(wait, () {
      if (!waiting.isCompleted) waiting.complete();
    });
    return waiting.future;
  }

  /// Opens the stream once and follows it until it ends.
  Future<_Connection> _connect() async {
    final _Given given;
    try {
      given = await source._told(project);
    } on PlanningRefusal catch (refusal) {
      throw _transient(refusal) ? _Lost(refusal) : refusal;
    }
    if (_ended) throw const _Lost(_cancelled);
    if (_watched != given.source) {
      // Another repository or branch: its revisions say nothing of the last one.
      _watched = given.source;
      _last = null;
      _lastBoard = null;
    }
    HttpClientResponse response;
    try {
      response = await _open();
    } on PlanningRefusal catch (refusal) {
      if (refusal.name != 'NoSuchProject') rethrow;
      try {
        await source._retell(project, given);
      } on PlanningRefusal catch (again) {
        throw _transient(again) ? _Lost(again) : again;
      }
      if (_ended) throw const _Lost(_cancelled);
      response = await _open();
    }
    return _follow(response);
  }

  static bool _transient(PlanningRefusal refusal) =>
      const {'PlannerUnreachable', 'TimedOut', 'Http503', 'Http504', 'Unreachable'}.contains(refusal.name);

  /// Opens the stream; a refusal is thrown as the reads throw it, a lost connection as [_Lost].
  Future<HttpClientResponse> _open() async {
    for (var sent = 0; ; sent++) {
      final PlannerProven proven;
      try {
        proven = await source._link.proven();
      } on PlanningRefusal catch (refusal) {
        throw _transient(refusal) ? _Lost(refusal) : refusal;
      }
      if (_ended) throw const _Lost(_cancelled);
      final PlannerSigned signed;
      final HttpClientResponse response;
      try {
        (signed, response) = await () async {
          final signed = await source._link.open(proven, 'GET', source._uri(project, const ['events']));
          final request = _request = signed.request;
          if (_ended) {
            request.abort();
            throw const _Lost(_cancelled);
          }
          request.headers.set(HttpHeaders.acceptHeader, 'text/event-stream, application/problem+json');
          if (_last case final last?) request.headers.set('last-event-id', last);
          return (signed, await request.close());
        }().timeout(source.timeout);
      } on TimeoutException {
        _request?.abort();
        source._link.forget(proven);
        throw _Lost(
          PlanningRefusal('TimedOut', const {}, 'the planner did not answer within ${secondsOf(source.timeout)} s'),
        );
      } on SocketException catch (error) {
        source._link.forget(proven);
        throw _Lost(
          PlanningRefusal(
            'PlannerUnreachable',
            const {},
            'the planner cannot be reached: ${error.osError?.message ?? error.message}',
          ),
        );
      } on HttpException catch (error) {
        source._link.forget(proven);
        throw _Lost(PlanningRefusal('PlannerUnreachable', const {}, 'the planner cannot be reached: ${error.message}'));
      }
      final status = response.statusCode;
      String? type;
      try {
        type = response.headers.contentType?.mimeType;
      } on HttpException {
        type = null;
      }
      if (status == HttpStatus.ok && type == 'text/event-stream') {
        if (PlannerLink.proves(signed, response, null)) return response;
        await response.listen(null).cancel();
        throw source._link.unproven(proven);
      }
      final bytes = await _body(response);
      if (status == HttpStatus.unauthorized) {
        // Refused before anything ran, so it is opened again once at a planner that started anew.
        if (sent == 0 && await source._link.refused(proven)) continue;
        throw PlannerNotProven(PlannerProofFailure.signatureRefused, proven.address.port);
      }
      if (!PlannerLink.proves(signed, response, bytes)) throw source._link.unproven(proven);
      if (status >= 200 && status < 300) {
        throw PlanningRefusal('BadAnswer', const {}, 'the planner\'s stream is not text/event-stream (HTTP $status)');
      }
      try {
        source._answer('GET', response, bytes);
      } on PlanningRefusal catch (refusal) {
        // A planner stopping or a store not answering may mend; one too large to read was thrown before.
        if (status == HttpStatus.serviceUnavailable || status == HttpStatus.gatewayTimeout) throw _Lost(refusal);
        rethrow;
      }
      throw PlanningRefusal('Http$status', const {}, 'the planner refused the stream');
    }
  }

  /// A refusal's body, within the bound and the time an answer may take; cancelling the watch ends it.
  Future<List<int>> _body(HttpClientResponse response) {
    final done = Completer<List<int>>();
    final bytes = BytesBuilder(copy: false);
    late final StreamSubscription<List<int>> reading;
    late final Timer deadline;
    void fail(Object failure) {
      deadline.cancel();
      _stop = null;
      unawaited(reading.cancel());
      if (!done.isCompleted) done.completeError(failure);
    }

    deadline = Timer(
      source.timeout,
      () => fail(
        _Lost(
          PlanningRefusal('TimedOut', const {}, 'the planner did not answer within ${secondsOf(source.timeout)} s'),
        ),
      ),
    );
    reading = _reading = response.listen(
      (chunk) {
        bytes.add(chunk);
        if (bytes.length > source.maxBody) fail(source._tooLarge());
      },
      onError: (Object _) =>
          fail(const _Lost(PlanningRefusal('PlannerUnreachable', {}, 'the connection to the planner broke'))),
      onDone: () {
        deadline.cancel();
        _stop = null;
        if (!done.isCompleted) done.complete(bytes.takeBytes());
      },
      cancelOnError: true,
    );
    _stop = () => fail(const _Lost(_cancelled));
    if (response.contentLength > source.maxBody) fail(source._tooLarge());
    return done.future;
  }

  /// Reads the stream's events until it ends, falls silent or breaks a bound.
  Future<_Connection> _follow(HttpClientResponse response) {
    final done = Completer<_Connection>();
    final opened = DateTime.now();
    final line = BytesBuilder(copy: false);
    final data = <String>[];
    var eventBytes = 0;
    String? event;
    var renewed = false;
    var boards = 0;
    // The last board of this connection as its JSON map, and the frame it stands at: 0 for the whole board, then the
    // frame of each change applied to it. A change that does not follow it ends the connection.
    Map<String, dynamic>? heldBoard;
    var frame = 0;
    var gapped = false;
    Timer? quiet;
    Timer? first;

    void close() {
      quiet?.cancel();
      first?.cancel();
      _stop = null;
      unawaited(_reading?.cancel());
    }

    void lose(PlanningRefusal why) {
      if (done.isCompleted) return;
      close();
      // A connection that stayed open for the longest wait with its board starts the waits over too.
      // A connection closed for a change that did not follow its board restored nothing: the silence still runs.
      final stayed = boards > 0 && DateTime.now().difference(opened) >= source.backoffMost;
      done.complete((restored: boards > 0 && !gapped, renewed: !gapped && (renewed || stayed), lost: why));
    }

    void fail(Object failure) {
      if (done.isCompleted) return;
      close();
      done.completeError(failure);
    }

    void heard() {
      quiet?.cancel();
      quiet = Timer(
        source.silence,
        () => lose(
          PlanningRefusal('PlannerSilent', const {}, 'the planner sent no line for ${secondsOf(source.silence)} s'),
        ),
      );
    }

    // Waits for the first board: each word that the read goes on starts the wait again, a keep-alive does not, so a
    // read that keeps telling is waited for to its end and a planner that only keeps the line open is not.
    void armFirst() {
      first?.cancel();
      first = Timer(
        source.timeout,
        () => lose(
          PlanningRefusal('TimedOut', const {}, 'the planner sent no board within ${secondsOf(source.timeout)} s'),
        ),
      );
    }

    // The planner's word on its read of the board. Before the first board, each word restarts the wait for it. A read
    // that failed ends the watch with its words.
    void told(String text) {
      final Object? json;
      try {
        json = jsonDecode(text);
      } on FormatException {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner told its read in a load event that is not JSON');
      }
      if (json is Map<String, dynamic> && json['state'] == 'failed') {
        final failure = json['failure'] is String
            ? HttpPlanningSource._bounded((json['failure'] as String).trim())
            : '';
        // Named as the planner names it where that is a plain name, so a refusal the board answers, such as
        // NoForgeAccess with its forge's address, is answered there as when it came before the stream began.
        final problem = json['problem'];
        final named = problem is String && _problemName.hasMatch(problem) ? problem : 'LoadFailed';
        final given = json['parameters'];
        final refusal = PlanningRefusal(named, {
          if (given is Map<String, dynamic>)
            for (final entry in given.entries.take(16))
              if (entry.key.length <= 64)
                if (entry.key == 'directory')
                // A directory is kept whole or not at all, as in a refusal before the stream.
                ...{
                  if (entry.value case final String directory when planningDirectory(directory)) 'directory': directory,
                } else if (entry.value case final String text)
                  entry.key: HttpPlanningSource._bounded(text)
                else if (entry.value is num || entry.value is bool)
                  entry.key: entry.value,
          'failure': failure,
        }, failure.isEmpty ? 'the planner could not read the board' : 'the planner could not read the board: $failure');
        // A read after the first board that failed leaves the board it had, and the watch on: the next board ends it.
        if (boards > 0) {
          _setLoad(null);
          readFailed.value = refusal;
          return;
        }
        throw refusal;
      }
      // A read that changed nothing ends without a board.
      if (json is Map<String, dynamic> && json['state'] == 'done') {
        _setLoad(null);
        return;
      }
      final load = PlanningLoad.from(json);
      if (load == null) return;
      if (boards == 0) armFirst();
      _setLoad(load);
    }

    // A change that does not follow ends the connection; the next one reads a whole board.
    void gap() {
      gapped = true;
      lose(const PlanningRefusal('PlannerUnreachable', {}, 'the planner streamed a change that does not follow'));
    }

    // The checks of a whole board, which a merged board passes as well.
    PlanningSnapshot checked(Object? json) {
      if (json is! Map<String, dynamic> ||
          json['revision'] is! String ||
          !_revision.hasMatch(json['revision'] as String)) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed a board without a revision');
      }
      final PlanningSnapshot snapshot;
      try {
        snapshot = PlanningSnapshot.from(json);
      } on Object catch (error) {
        throw PlanningRefusal('BadAnswer', const {}, 'the planner streamed a board that cannot be read: $error');
      }
      if (!snapshot.complete || !snapshot.noStoryReported) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed an incomplete board');
      }
      if (snapshot.tracker == null) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed a board without a tracker it can name');
      }
      // An issue outside the project is named once, and by no id the board holds otherwise.
      final held = {
        for (final story in snapshot.stories) ...[story.id, for (final issue in story.issues) issue.id],
        for (final issue in snapshot.noStory) issue.id,
      };
      final named = <String>{};
      if (snapshot.unlisted.any(
        (issue) =>
            !HttpPlanningSource._issueId.hasMatch(issue.id) ||
            !HttpPlanningSource._name.hasMatch(issue.repository) ||
            !issue.id.startsWith('${issue.repository}#') ||
            held.contains(issue.id) ||
            !named.add(issue.id) ||
            issue.author.isNotEmpty && !HttpPlanningSource._login.hasMatch(issue.author) ||
            issue.authorAssociation.isNotEmpty && !HttpPlanningSource._associations.contains(issue.authorAssociation),
      )) {
        throw const PlanningRefusal(
          'BadAnswer',
          {},
          'the planner streamed an issue outside the project it cannot name',
        );
      }
      HttpPlanningSource._workersNamed([...snapshot.stories.expand((story) => story.issues), ...snapshot.noStory]);
      if (!snapshot.repositoriesReported ||
          snapshot.repositories.any((name) => !HttpPlanningSource._name.hasMatch(name))) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed a board without its repositories');
      }
      return snapshot;
    }

    void dispatch() {
      eventBytes = 0;
      final kind = event ?? 'message';
      event = null;
      if (data.isEmpty) return;
      final text = data.join('\n');
      data.clear();
      if (kind == 'load') return told(text);
      if (kind != 'board' && kind != 'change') return;
      Object? decoded;
      try {
        decoded = jsonDecode(text);
      } on FormatException {
        if (kind == 'board') {
          throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed a board that is not JSON');
        }
        decoded = null;
      }
      var nextFrame = 0;
      if (kind == 'change') {
        // A change applies only to the board and frame it names; any other starts the stream again with a whole board.
        final merged = heldBoard == null || decoded is! Map<String, dynamic>
            ? null
            : _merged(heldBoard!, frame, decoded);
        if (merged == null) return gap();
        nextFrame = (decoded as Map<String, dynamic>)['frame'] as int;
        decoded = merged;
      }
      final PlanningSnapshot snapshot;
      try {
        snapshot = checked(decoded);
      } on PlanningRefusal {
        // A merged board that fails the checks is a change that did not follow: the stream reads a whole board again.
        if (kind != 'change') rethrow;
        return gap();
      }
      final json = decoded as Map<String, dynamic>;
      boards++;
      heldBoard = json;
      frame = nextFrame;
      first?.cancel();
      _setLoad(null);
      readFailed.value = null;
      final revision = json['revision'] as String;
      final boardText = jsonEncode(json);
      final restored = _reconnecting;
      _reconnect(false);
      if (revision == _last && boardText == _lastBoard && !restored) return;
      _last = revision;
      _lastBoard = boardText;
      renewed = true;
      source._readSources[project] = _watched!;
      replies.add(snapshot);
    }

    void take(List<int> bytes) {
      heard();
      var text = utf8.decode(bytes);
      if (text.endsWith('\r')) text = text.substring(0, text.length - 1);
      if (text.isEmpty) return dispatch();
      if (text.startsWith(':')) return;
      eventBytes += bytes.length + 1;
      if (eventBytes > source.maxBody) throw source._tooLarge();
      final colon = text.indexOf(':');
      final field = colon < 0 ? text : text.substring(0, colon);
      var value = colon < 0 ? '' : text.substring(colon + 1);
      if (value.startsWith(' ')) value = value.substring(1);
      switch (field) {
        case 'event':
          event = value;
        case 'data':
          data.add(value);
        case 'id':
          if (value.length > _idMost) {
            throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed an id longer than 200 characters');
          }
      }
    }

    void chunk(List<int> bytes) {
      try {
        var start = 0;
        for (var at = 0; at < bytes.length; at++) {
          if (bytes[at] != _newline) continue;
          line.add(bytes.sublist(start, at));
          start = at + 1;
          take(line.takeBytes());
          if (done.isCompleted) return;
        }
        line.add(bytes.sublist(start));
        if (line.length + eventBytes > source.maxBody) throw source._tooLarge();
      } on PlanningRefusal catch (refusal) {
        fail(refusal);
      } on FormatException {
        fail(const PlanningRefusal('BadAnswer', {}, 'the planner streamed text that is not UTF-8'));
      }
    }

    armFirst();
    heard();
    _stop = () => lose(_cancelled);
    _reading = response.listen(
      chunk,
      onError: (Object error) => error is SocketException || error is HttpException
          ? lose(const PlanningRefusal('PlannerUnreachable', {}, 'the connection to the planner broke'))
          : fail(error),
      onDone: () => boards == 0
          ? fail(const PlanningRefusal('BadAnswer', {}, 'the planner ended the stream before its board'))
          : lose(const PlanningRefusal('PlannerUnreachable', {}, 'the planner ended the stream')),
      cancelOnError: true,
    );
    return done.future;
  }
}

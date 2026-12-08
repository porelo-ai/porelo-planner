import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:porelo_block/porelo_block.dart';

/// A stand-in planner that records every call it took and answers what its test says; it is reached through a
/// [PlannerPlace], as the window's connection reaches the planner's socket.
class OwnPlanner {
  OwnPlanner._(this.server, this.answer) {
    server.listen((request) async {
      final body = [for (final chunk in await request.toList()) ...chunk];
      hosts.add(request.headers.value(HttpHeaders.hostHeader));
      final text = utf8.decode(body);
      calls.add((request.method, request.uri.path, text));
      final (status, answered) = await answer(request.method, request.uri.path, text);
      final bytes = utf8.encode(answered);
      final response = request.response
        ..statusCode = status
        // A refusal comes as a problem, as the planner sends it.
        ..headers.contentType = status >= 400
            ? ContentType('application', 'problem+json')
            : streamed.contains(request.uri.path)
            ? ContentType('text', 'event-stream')
            : ContentType.json;
      response.add(bytes);
      // A stream stays open, as the planner's does, until the server closes; a read it caused is answered meanwhile.
      if (streamed.contains(request.uri.path) && status < 400) return response.flush();
      await response.close();
    });
  }

  /// Serves what [answer] says of a request's method, path and body.
  static Future<OwnPlanner> start(
    FutureOr<(int, String)> Function(String method, String path, String body) answer,
  ) async => OwnPlanner._(await HttpServer.bind(InternetAddress.loopbackIPv4, 0), answer);

  final HttpServer server;

  /// What it answers a request.
  FutureOr<(int, String)> Function(String method, String path, String body) answer;

  /// The paths whose answers it sends as an event stream, kept open after the answer.
  final streamed = <String>{};

  /// Each call it took: its method, its path and its body.
  final calls = <(String, String, String)>[];

  /// The `Host` of each call it took.
  final hosts = <String?>[];

  /// Opens one socket to it.
  Future<Socket> open() => Socket.connect(server.address, server.port);
}

/// This computer's planner socket as the window reaches it: no planner serves until [serve], and [drop] lets every
/// way the window holds to it go, as the window does when the planner's service leaves.
class PlannerPlace {
  OwnPlanner? _serving;

  /// The ways handed out, in order.
  final ways = <PlannerWay>[];

  /// How many connects were asked.
  int connects = 0;

  /// A failure each connect throws in place of its answer, where set.
  Object? refusing;

  /// Whether the window lets each way go as soon as it gave it, as a service that keeps leaving does.
  bool flapping = false;

  /// Lets [planner] serve on the socket; null for none.
  void serve(OwnPlanner? planner) => _serving = planner;

  /// Connects as [BlockHost.connect] does: refused as `absent` while no planner serves.
  Future<BlockConnection> connect() async {
    connects++;
    if (refusing case final refusal?) throw refusal;
    final planner = _serving;
    if (planner == null) {
      throw const BlockConnectRefused(BlockConnectFailure.absent, 'absent', 'No planner listens on this computer.');
    }
    final way = PlannerWay(planner);
    ways.add(way);
    // On a turn of its own, as the window ends a way, so a loop of looking again still lets the timers run.
    if (flapping) Timer.run(way.close);
    return way;
  }

  /// Lets every way go and serves no planner, as when the planner ended.
  void drop() {
    _serving = null;
    for (final way in ways) {
      way.close();
    }
  }
}

/// One way the window holds to a planner.
class PlannerWay implements BlockConnection {
  PlannerWay(this._planner);

  final OwnPlanner _planner;
  final _done = Completer<void>();

  @override
  String get machine => 'here';

  @override
  BlockService get service => const BlockService(socket: 'porelo-planner/planner.sock');

  @override
  Future<Socket> open() async {
    if (_done.isCompleted) {
      throw const BlockConnectRefused(BlockConnectFailure.unreachable, 'unreachable', 'The way was let go.');
    }
    return _planner.open();
  }

  @override
  Future<void> get done => _done.future;

  /// Whether the way was let go.
  bool get closed => _done.isCompleted;

  @override
  void close() {
    if (!_done.isCompleted) _done.complete();
  }

  /// Ends the way as the window does where it fails: [done] completes with [error].
  void loseWith(Object error) {
    if (!_done.isCompleted) _done.completeError(error);
  }
}

/// A user service `systemctl` shows as [shown]; [answer] answers each other command, refused as not offered where it
/// is null, and every command asked is kept. None is ever run.
class UserService {
  UserService(this.shown, {this.answer});

  /// A service that is installed and does not run.
  static const stopped = 'LoadState=loaded\nActiveState=inactive\nUnitFileState=disabled\nMainPID=0\n';

  /// A service that is not installed.
  static const missing = 'LoadState=not-found\nActiveState=inactive\nUnitFileState=\nMainPID=0\n';

  /// A service that runs as [mainPid].
  static String running(int mainPid) =>
      'LoadState=loaded\nActiveState=active\nUnitFileState=enabled\nMainPID=$mainPid\n';

  String shown;
  final BlockRun Function(String program, List<String> arguments)? answer;
  final ran = <String>[];

  /// Run after a command that is not a read, as a planner the service starts listening on its socket.
  void Function(List<String> arguments)? afterwards;

  Future<BlockRun> run(List<String> argv) async {
    ran.add(argv.join(' '));
    final [program, ...arguments] = argv;
    if (program == 'systemctl' && arguments.contains('show')) return BlockRun(0, shown, '');
    final answered =
        answer?.call(program, arguments) ??
        (throw BlockRefusal('NotOffered', 'the test runs no $program', notOffered: true));
    if (answered.exit == 0) afterwards?.call(arguments);
    return answered;
  }

  /// The commands run that change something: none but reads where the person asked for nothing.
  List<String> get changes => ran
      .where(
        (line) =>
            !line.contains(' show') &&
            !line.startsWith('dpkg') &&
            !line.startsWith('rpm') &&
            !line.startsWith('id ') &&
            !line.startsWith('cat '),
      )
      .toList();
}

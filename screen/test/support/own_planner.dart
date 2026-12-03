import 'dart:convert';
import 'dart:io';

import 'package:porelo_block/porelo_block.dart';

import 'signed_planner.dart';

/// A stand-in planner on the loopback address that proves and checks the token its address file names, as the planner
/// does, records every call it took and answers what its test says.
class OwnPlanner {
  OwnPlanner._(this.server, this.answer) {
    server.listen((request) async {
      final body = [for (final chunk in await request.toList()) ...chunk];
      if (await signing.proof(request, body)) return;
      requests.add((request.method, request.uri.path, request.headers.value(HttpHeaders.authorizationHeader)));
      final response = request.response;
      final nonce = signing.verified(request, body);
      if (nonce == null) {
        response.statusCode = HttpStatus.unauthorized;
        await response.close();
        return;
      }
      final text = utf8.decode(body);
      calls.add((request.method, request.uri.path, text));
      final (status, answered) = answer(request.method, request.uri.path, text);
      final bytes = utf8.encode(answered);
      response
        ..statusCode = status
        // A refusal comes as a problem, as the planner sends it.
        ..headers.contentType = status >= 400 ? ContentType('application', 'problem+json') : ContentType.json;
      signing.prove(response, nonce, bytes);
      response.add(bytes);
      await response.close();
    });
  }

  /// Serves what [answer] says of a request's method, path and body.
  static Future<OwnPlanner> start((int, String) Function(String method, String path, String body) answer) async =>
      OwnPlanner._(await HttpServer.bind(InternetAddress.loopbackIPv4, 0), answer);

  final HttpServer server;

  /// What it answers a signed request.
  (int, String) Function(String method, String path, String body) answer;

  /// How it proves the token and checks each request's signature.
  final signing = SignedPlanner('token-of-the-test');

  /// Every request but a proof that reached it, signed or not: its method, its path and its `Authorization` header.
  final requests = <(String, String, String?)>[];

  /// Each call it took, signed under its token: its method, its path and its body.
  final calls = <(String, String, String)>[];

  /// Writes the address file as the planner does: owner-only, in an owner-only directory, in one step.
  Future<void> announce(
    String runtime, {
    String token = 'token-of-the-test',
    int mode = 384,
    Object? log,
    Object? pid,
  }) async {
    signing.token = token;
    final directory = await Directory('$runtime/porelo-planner').create(recursive: true);
    await Process.run('chmod', ['700', directory.path]);
    // Written beside it and renamed over, so a block looking meanwhile never sees it before its mode is set.
    final written = File('${directory.path}/planner.json.new');
    await written.writeAsString(jsonEncode({'port': server.port, 'token': token, 'log': ?log, 'pid': ?pid}));
    await Process.run('chmod', [mode.toRadixString(8), written.path]);
    await written.rename('${directory.path}/planner.json');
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

  /// Run after a command that is not a read, as a planner the service starts writing its address.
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
  List<String> get changes =>
      ran.where((line) => !line.contains(' show') && !line.startsWith('dpkg') && !line.startsWith('rpm')).toList();
}

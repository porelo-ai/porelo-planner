import 'dart:async';
import 'dart:io';

import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import 'planner_trace.dart';

/// Opens one new socket to the planner, such as [BlockConnection.open].
typedef PlannerOpen = Future<Socket> Function();

/// The planner's socket, relative to the account's runtime directory on its machine.
const plannerSocket = 'porelo-planner/planner.sock';

/// The service the block asks the window to connect it to: the person's socket of the planner.
const plannerService = BlockService(socket: plannerSocket);

/// The refusal that says why the planner of [machine] was not reached, named by the window's [refused]: out of
/// reach, without a planner, refused, or not proven to be the one named.
PlanningRefusal plannerRefusalOf(BlockConnectRefused refused, {required String machine}) {
  final (name, words) = switch (refused.failure) {
    BlockConnectFailure.unreachable => ('PlannerUnreachable', '$machine cannot be reached'),
    BlockConnectFailure.absent => ('NoPlanner', 'no planner runs on $machine'),
    BlockConnectFailure.refused || BlockConnectFailure.wrongUse => ('PlannerRefused', '$machine refused the planner'),
    BlockConnectFailure.notProven => ('PlannerNotProven', 'the planner on $machine was not proven to be its own'),
  };
  return PlanningRefusal(name, const {}, '$words: ${refused.words}');
}

/// The refusal for [refusal], thrown by the window where it did not connect: [plannerRefusalOf] for a refused
/// connect, and `PlannerUnreachable`, not offered where the window cannot connect at all, for any other.
PlanningRefusal plannerRefusalOfBlock(BlockRefusal refusal, {required String machine}) => switch (refusal) {
  final BlockConnectRefused refused => plannerRefusalOf(refused, machine: machine),
  _ => PlanningRefusal(
    'PlannerUnreachable',
    const {},
    'the planner on $machine cannot be reached: ${refusal.words}',
    refusal.notOffered,
  ),
};

/// The screen's link to a planner: each request on a socket of its own, which the window's connection opens to the
/// planner's socket. It holds no address, token or proof; the socket the connection opens is the planner's, as the
/// window proved.
class PlannerLink {
  /// Opens each request's socket with [open], such as [BlockConnection.open]; [machine] names it in a refusal.
  PlannerLink(this._open, {this.machine = 'this computer', this.timeout = const Duration(seconds: 30)}) {
    client
      ..connectionTimeout = timeout
      // Inflating a compressed answer would pass the bound on the bytes received.
      ..autoUncompress = false
      // The window's socket is the way; no proxy is ever asked.
      ..findProxy = ((_) => 'DIRECT')
      ..connectionFactory = _connect;
  }

  final PlannerOpen _open;

  /// The machine the planner runs on, as a refusal names it.
  final String machine;

  /// How long one request may take.
  final Duration timeout;

  /// The client every request goes through, each on a new socket.
  final HttpClient client = HttpClient();

  /// The base every request's path is resolved against; the planner takes the host `localhost` alone.
  static final base = Uri(scheme: 'http', host: 'localhost');

  /// Closes the sockets it holds.
  void close() => client.close(force: true);

  /// Every connection the client makes is a new socket of the window's, whatever host the request names.
  Future<ConnectionTask<Socket>> _connect(Uri uri, String? proxyHost, int? proxyPort) async {
    // A refused socket fails before the client listens to it; the client still gets the failure, but it is not
    // reported as uncaught.
    final socket = _open()..ignore();
    var cancelled = false;
    // A socket that opens after the client gave the connection up is nobody's: it is destroyed, never used.
    final guarded = socket.then((opened) {
      if (cancelled) {
        opened.destroy();
        throw const SocketException('the connection was given up before its socket opened');
      }
      return opened;
    })..ignore();
    return ConnectionTask.fromSocket(guarded, () => cancelled = true);
  }

  /// Opens [method] on [uri]'s path and query with [body] of [type] and [headers]; a socket the window cannot open
  /// throws the [PlanningRefusal] [plannerRefusalOfBlock] names.
  Future<HttpClientRequest> open(
    String method,
    Uri uri, {
    List<int>? body,
    String? type,
    Map<String, String> headers = const {},
  }) async {
    final HttpClientRequest request;
    try {
      request = await client.openUrl(
        method,
        base.replace(pathSegments: uri.pathSegments, query: uri.hasQuery ? uri.query : null),
      );
    } on BlockRefusal catch (refusal) {
      throw plannerRefusalOfBlock(refusal, machine: machine);
    }
    request
      ..persistentConnection = false
      ..followRedirects = false;
    for (final MapEntry(:key, :value) in headers.entries) {
      request.headers.set(key, value);
    }
    PlannerSpan.name(request);
    if (type != null) request.headers.set(HttpHeaders.contentTypeHeader, type);
    if (body != null) {
      request.contentLength = body.length;
      request.add(body);
    } else {
      request.contentLength = 0;
    }
    return request;
  }
}

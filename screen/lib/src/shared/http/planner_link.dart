import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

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
      return _AnswerFirst(opened);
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

/// A socket for one request that stops sending once the answer begins. The planner may refuse a file by its head alone,
/// answer and close; the client would then report only that its sending broke, and never the planner's reason.
class _AnswerFirst extends Stream<Uint8List> implements Socket {
  _AnswerFirst(this._socket) {
    // Reading tells the same failure, so it is not reported as uncaught as well.
    _socket.done.ignore();
  }

  /// How much is sent before the answer is looked for again.
  static const _piece = 64 * 1024;

  final Socket _socket;
  final _answered = Completer<void>();

  /// Whether there is still someone to send to.
  var _sending = true;

  @override
  Future<void> addStream(Stream<List<int>> stream) async {
    await for (final bytes in stream) {
      for (var at = 0; _sending && at < bytes.length; at += _piece) {
        _socket.add(at == 0 && bytes.length <= _piece ? bytes : bytes.sublist(at, min(at + _piece, bytes.length)));
        await flush();
      }
    }
  }

  /// Waits until everything is sent, the answer began or the sending broke. Whether the planner is gone or only reads
  /// no more is what reading the answer tells.
  @override
  Future<void> flush() async {
    if (_sending) {
      final sent = _socket.flush().then((_) => true, onError: (Object _) => false);
      _sending = await Future.any([sent, _answered.future.then((_) => false)]);
    }
  }

  @override
  StreamSubscription<Uint8List> listen(
    void Function(Uint8List bytes)? onData, {
    Function? onError,
    void Function()? onDone,
    bool? cancelOnError,
  }) => _socket
      .map((bytes) {
        if (!_answered.isCompleted) _answered.complete();
        return bytes;
      })
      .listen(onData, onError: onError, onDone: onDone, cancelOnError: cancelOnError);

  @override
  Encoding get encoding => _socket.encoding;
  @override
  set encoding(Encoding value) => _socket.encoding = value;
  @override
  void add(List<int> data) => _socket.add(data);
  @override
  void addError(Object error, [StackTrace? stackTrace]) => _socket.addError(error, stackTrace);
  @override
  void write(Object? object) => _socket.write(object);
  @override
  void writeAll(Iterable<dynamic> objects, [String separator = '']) => _socket.writeAll(objects, separator);
  @override
  void writeCharCode(int charCode) => _socket.writeCharCode(charCode);
  @override
  void writeln([Object? object = '']) => _socket.writeln(object);
  @override
  Future<dynamic> close() => _socket.close();
  @override
  Future<dynamic> get done => _socket.done;
  @override
  void destroy() => _socket.destroy();
  @override
  InternetAddress get address => _socket.address;
  @override
  int get port => _socket.port;
  @override
  InternetAddress get remoteAddress => _socket.remoteAddress;
  @override
  int get remotePort => _socket.remotePort;
  @override
  bool setOption(SocketOption option, bool enabled) => _socket.setOption(option, enabled);
  @override
  Uint8List getRawOption(RawSocketOption option) => _socket.getRawOption(option);
  @override
  void setRawOption(RawSocketOption option) => _socket.setRawOption(option);
}

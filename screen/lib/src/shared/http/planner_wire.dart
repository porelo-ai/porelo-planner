import 'dart:async';
import 'dart:io';
import 'dart:typed_data';

import 'package:porelo_contracts_planner/planner.dart' show PlannerClient;
import 'package:porelo_contracts_wire/wire.dart';

import '../client.dart';
import '../seconds.dart';
import 'planner_connection.dart';
import 'planner_trace.dart';
import 'planning_json.dart';

/// The way of the generated Planner client to the planner of one [PlannerConnection], and the only file of the screen
/// that knows the generated package's transport and errors: what the client, the socket or the window throws leaves
/// [call] as the [PlanningRefusal] the screen knows.
class PlannerWire {
  /// Takes the connection, whose limits every call follows.
  PlannerWire(this._connection);

  final PlannerConnection _connection;

  /// The most bytes a fetched file may have, as the contract bounds one; no other answer may have as many.
  static const mostFile = 25000000;

  /// Makes the one call [make] sends over the transport it gets, such as a call of the `PlannerClient` made from it.
  ///
  /// A GET may take the connection's `timeout` and any other method its `writeTimeout`, from connecting to the last
  /// byte, unless [wait] is given; [most] bounds the answer below the connection's `maxBody`. [revision] gives the
  /// answer's revision where the call must answer one, and [array] says the call answers an array. [file] says that it
  /// answers a file's bytes and no JSON, bounded by [mostFile] alone.
  Future<A> call<A>(
    Future<A> Function(Transport transport) make, {
    String Function(A answer)? revision,
    bool array = false,
    bool file = false,
    int? most,
    Duration? wait,
  }) async {
    final exchange = _Exchange(
      _connection,
      wait: wait,
      limit: file
          ? mostFile
          : most == null || most > _connection.maxBody
          ? _connection.maxBody
          : most,
      file: file,
      shape: array ? 'JSON array' : 'JSON object${revision == null ? '' : ' with a revision'}',
      array: array,
    );
    final A answer;
    try {
      answer = await make(exchange);
    } on Object catch (error, stack) {
      final refusal = exchange.refusalOf(error);
      exchange.ended(refusal);
      Error.throwWithStackTrace(refusal, stack);
    }
    if (!file && !exchange.typed || revision != null && revision(answer).trim().isEmpty) {
      final misshapen = exchange.misshapen;
      exchange.ended(misshapen);
      throw misshapen;
    }
    exchange.ended();
    return answer;
  }

  /// Makes the one call [make] sends about [project], as [call] does; a name no project can have is refused as
  /// `InvalidName` before anything is sent.
  Future<A> ofProject<A>(
    String project,
    Future<A> Function(PlannerClient client) make, {
    String Function(A answer)? revision,
    int? most,
    Duration? wait,
  }) async {
    PlanningJson.checked('project', project, PlanningJson.projectName);
    return call((transport) => make(PlannerClient(transport)), revision: revision, most: most, wait: wait);
  }

  /// Makes the one call [make] sends about [project] that answers a file: its bytes, whole by the length the answer
  /// names, and its address as `Content-Location` names it. It may take as long as a write.
  Future<({Uint8List bytes, String? location})> fileOfProject(
    String project,
    Future<WireResponse> Function(PlannerClient client) make,
  ) async {
    PlanningJson.checked('project', project, PlanningJson.projectName);
    return call(
      (transport) async {
        final answer = await make(PlannerClient(transport));
        final bytes = BytesBuilder(copy: false);
        await answer.body.forEach(bytes.add);
        return (bytes: bytes.takeBytes(), location: answer.headers['content-location']);
      },
      file: true,
      wait: _connection.writeTimeout,
    );
  }
}

/// One request over a new socket of the planner's link, its answer, and what a refusal of it is told from.
class _Exchange implements Transport {
  _Exchange(
    this._connection, {
    required this._wait,
    required this._limit,
    required this._shape,
    required this._array,
    required this._file,
  });

  final PlannerConnection _connection;
  final Duration? _wait;

  /// The most bytes the answer may have.
  final int _limit;

  /// What the answer must be, in a refusal's words.
  final String _shape;
  final bool _array;

  /// Whether a success answers a file's bytes.
  final bool _file;

  String? _method;
  Duration _waited = Duration.zero;
  HttpClientRequest? _request;
  StreamSubscription<List<int>>? _reading;
  PlannerSpan? _span;
  final _answer = Completer<WireResponse>();

  // The answer as it came. The package's errors carry neither its type and its text nor the status of a success.
  int _status = 0;
  String? _type;
  Uint8List _bytes = Uint8List(0);

  /// Whether the answer is JSON by its content type, or has no body to type.
  bool get typed => _status == HttpStatus.noContent || _status == HttpStatus.notModified || _type == 'application/json';

  /// Reads the whole answer before it gives it, so that one time limit and one bound cover it.
  @override
  Future<WireResponse> send(WireRequest request) async {
    if (_method != null) throw StateError('one call sends one request');
    if (request.streaming) throw UnsupportedError('the screen reads the planner\'s event streams itself');
    _method = request.method;
    _waited = _wait ?? (request.method == 'GET' ? _connection.timeout : _connection.writeTimeout);
    final timer = Timer(_waited, () => _giveUp(TimeoutException(null)));
    unawaited(request.left.then((_) => _giveUp(const HttpException('the caller left'))));
    final span = _span = PlannerSpan.of(request.call, method: request.method);
    unawaited(span.run(() => _ask(request)));
    try {
      return await _answer.future;
    } finally {
      timer.cancel();
    }
  }

  Future<void> _ask(WireRequest request) async {
    try {
      final opened = await _connection.http.link.open(
        request.method,
        Uri.parse(request.target),
        headers: request.headers,
      );
      // A request opened after the call gave up writes nothing, and its socket is destroyed.
      if (_answer.isCompleted) return opened.abort();
      _request = opened;
      // Added here and not by the link, since adding it already writes to the socket.
      if (request.body case final body?) {
        opened
          ..contentLength = body.length
          ..add(body);
      }
      final response = await opened.close();
      final bytes = BytesBuilder(copy: false);
      final reading = _reading = response.listen(
        (chunk) {
          bytes.add(chunk);
          if (bytes.length > _limit) _giveUp(const BrokenAnswer(NoAnswer.tooLarge));
        },
        onError: _giveUp,
        onDone: () => _take(response, bytes.takeBytes()),
      );
      if (_answer.isCompleted) return await reading.cancel();
      if (response.contentLength > _limit) _giveUp(const BrokenAnswer(NoAnswer.tooLarge));
    } on Object catch (error, stack) {
      _giveUp(error, stack);
    }
  }

  void _take(HttpClientResponse response, Uint8List bytes) {
    if (_answer.isCompleted) return;
    _status = response.statusCode;
    _span?.answered(_status);
    _bytes = bytes;
    final headers = <String, String>{};
    response.headers.forEach((name, values) => headers[name] = values.join(', '));
    try {
      _type = response.headers.contentType?.mimeType;
    } on HttpException {
      return _giveUp(_bad('the planner\'s answer has a malformed content type (HTTP $_status)'));
    }
    if (_file && _status >= 200 && _status < 300) {
      // A file cut short must never look whole, so its length is named, and it is no part of one.
      if (_status != HttpStatus.ok || response.contentLength != bytes.length) {
        return _giveUp(_bad('the planner\'s answer is not the whole file (HTTP $_status)'));
      }
    }
    _answer.complete(WireResponse(_status, headers, Stream.value(bytes)));
  }

  /// Ends the span of the request, with [refusal] as a failure; a call that sent none has no span.
  void ended([Object? refusal]) => _span?.end(refusal);

  /// Ends the call with [why] and closes its socket.
  void _giveUp(Object why, [StackTrace? stack]) {
    if (_answer.isCompleted) return;
    _answer.completeError(why, stack);
    _request?.abort();
    // Once the planner answered, only cancelling the answer closes its connection.
    unawaited(_reading?.cancel());
  }

  /// The refusal the screen knows for [error]; what is none of the package's or the socket's stays as it is, such as
  /// the refusal the link names where the window did not connect. Where the planner was not reached
  /// and so nothing was sent, the refusal is marked.
  Object refusalOf(Object error) {
    final refusal = _refusalOf(error);
    if (_request != null || refusal is! PlanningRefusal || refusal.name != 'PlannerUnreachable') return refusal;
    return PlanningRefusal(
      refusal.name,
      Map.unmodifiable({...refusal.parameters, PlanningJson.unsentKey: true}),
      refusal.description,
      refusal.notOffered,
    );
  }

  Object _refusalOf(Object error) => switch (error) {
    // Without a connection nothing was sent, so nothing can still be under way at the planner.
    TimeoutException() when _request == null => _unreachable('no connection within ${secondsOf(_waited)} s'),
    TimeoutException() => PlanningRefusal(
      'TimedOut',
      const {},
      'the planner did not answer within ${secondsOf(_waited)} s',
    ),
    SocketException(:final osError, :final message) => _unreachable(osError?.message ?? message),
    HttpException(:final message) => _unreachable(message),
    PlannerRefusal() => _named(error),
    BrokenAnswer() => _broken(error),
    _ => error,
  };

  /// The refusal for an answer that is not what the call answers.
  PlanningRefusal get misshapen => _bad('the planner\'s answer is not a $_shape (HTTP $_status)');

  PlanningRefusal _named(PlannerRefusal error) {
    final refusal = PlanningJson.problem({
      'type': 'urn:porelo-planner:${error.name}',
      'detail': error.detail,
      'parameters': error.parameters,
    });
    if (refusal == null) return _failed;
    final retry = error.retryAfter;
    // A board that loads is asked for again after the wait the planner names, which rides with the refusal.
    if (refusal.name != 'BoardLoading' || retry == null || retry < 1 || retry > 3600) return refusal;
    return PlanningRefusal(
      refusal.name,
      Map.unmodifiable({...refusal.parameters, PlanningJson.retryAfterKey: retry}),
      refusal.description,
      refusal.notOffered,
    );
  }

  PlanningRefusal _broken(BrokenAnswer broken) {
    if (broken.why == NoAnswer.tooLarge) {
      return PlanningRefusal('AnswerTooLarge', const {}, 'the planner answered more than $_limit bytes');
    }
    if (broken.status != null) return _failed;
    // A call answered with nothing names no place at all, every reading of a document at least an empty one.
    if (broken.why == NoAnswer.notTheContract && broken.place == null) {
      final to = switch (_method) {
        'PUT' => ' to naming a project',
        'DELETE' => ' to a drop',
        _ => '',
      };
      return _bad('the planner answered HTTP $_status$to, not 204');
    }
    if (_array && _type == 'application/json' && broken.why == NoAnswer.notJson) {
      return _bad('the planner\'s answer is not JSON (HTTP $_status)');
    }
    final place = broken.place ?? '';
    if (!typed || place.isEmpty || place == 'revision') return misshapen;
    return _bad(PlanningJson.bounded('the planner\'s answer cannot be read at $place (HTTP $_status)'));
  }

  /// The refusal for a failure the planner did not name.
  PlanningRefusal get _failed => PlanningRefusal(
    'Http$_status',
    const {},
    PlanningJson.bounded('the planner answered HTTP $_status ${PlanningJson.text(_bytes)}'.trim()),
  );

  static PlanningRefusal _bad(String words) => PlanningRefusal('BadAnswer', const {}, words);

  static PlanningRefusal _unreachable(String why) =>
      PlanningRefusal('PlannerUnreachable', const {}, 'the planner cannot be reached: $why');
}

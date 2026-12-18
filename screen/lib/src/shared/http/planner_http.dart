import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../planning_limits.dart';
import '../seconds.dart';
import 'planner_link.dart';
import 'planning_json.dart';

/// One answer of the planner to [callPlanner].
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
  Map<String, dynamic>? get json => PlanningJson.object(body);
}

/// Calls the planner once over a socket [open] gives, such as [BlockConnection.open]: builds and sends [method] on
/// the path [segments] with [json] as its body.
///
/// Throws the [PlanningRefusal] [plannerRefusalOf] names when the window cannot open the socket, `PlannerUnreachable`
/// when the connection fails, `TimedOut` past [timeout], and `AnswerTooLarge` past [maxBody]; any other status is
/// answered as it is.
///
/// [timeout], 30 s, is times [limits]' `services` unless given.
Future<PlannerAnswer> callPlanner(
  String method,
  List<String> segments, {
  required Future<Socket> Function() open,
  Map<String, Object?>? json,
  String machine = 'this computer',
  Duration? timeout,
  int maxBody = 1024 * 1024,
  PlanningLimits limits = PlanningLimits.ones,
}) async {
  final limit = timeout ?? limits.servicesOf(PlannerHttp.defaultTimeout);
  final link = PlannerLink(open, machine: machine, timeout: limit);
  final body = json == null ? null : utf8.encode(jsonEncode(json));
  HttpClientRequest? request;
  var timedOut = false;
  try {
    final (response, bytes) = await () async {
      final opened = await link.open(
        method,
        Uri(pathSegments: segments),
        body: body,
        type: body == null ? null : 'application/json',
        headers: const {HttpHeaders.acceptHeader: 'application/json, application/problem+json'},
      );
      // A request opened after the call gave up writes nothing, and its socket is destroyed.
      if (timedOut) {
        opened.abort();
        throw TimeoutException(null);
      }
      request = opened;
      final response = await opened.close();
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
    String? type;
    try {
      type = response.headers.contentType?.mimeType;
    } on HttpException {
      type = null;
    }
    return PlannerAnswer(response.statusCode, type, bytes);
  } on TimeoutException {
    timedOut = true;
    request?.abort();
    throw PlanningRefusal(
      request == null ? 'PlannerUnreachable' : 'TimedOut',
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
  } finally {
    link.close();
  }
}

/// Calls over the window's connection: one request with its limits, answered as a JSON object or as the refusal the
/// planner named.
class PlannerHttp {
  /// Takes the link, how long one request may take and the most bytes one answer may have.
  PlannerHttp(this.link, {required this.timeout, required this.maxBody});

  /// One request's limit before the factor `services`.
  static const defaultTimeout = Duration(seconds: 30);

  /// One write's limit before the factor `services`.
  static const defaultWriteTimeout = Duration(minutes: 2);

  /// The first wait before the stream is opened again, before the factor `retries`.
  static const defaultBackoff = Duration(seconds: 1);

  /// The longest such wait before the factor `retries`.
  static const defaultBackoffMost = Duration(seconds: 30);

  /// The link to the planner, which opens each request's socket.
  final PlannerLink link;

  /// How long one HTTP request may take, from connecting to the last byte of its answer.
  final Duration timeout;

  /// The most bytes one answer may have, and one event of the stream.
  final int maxBody;

  /// Sends [method] to [uri] with [body] as JSON and answers the JSON object the planner returned; [revision] asks
  /// that it carry a revision, [most] bounds the answer below [maxBody], [answers] says a PUT or DELETE answers an
  /// object, and [wait] replaces [timeout].
  Future<Map<String, dynamic>> call(
    String method,
    Uri uri,
    Map<String, dynamic>? body, {
    bool revision = true,
    int? most,
    bool answers = false,
    Duration? wait,
  }) async {
    final (response, bytes) = await _send(method, uri, body, most: most, wait: wait);
    return readAnswer(method, response, bytes, revision: revision, answers: answers);
  }

  /// Sends a GET to [uri] and answers the JSON array the planner returned, or the refusal it named.
  Future<List<dynamic>> array(Uri uri) async {
    final (response, bytes) = await _send('GET', uri, null);
    final status = response.statusCode;
    final String? type;
    try {
      type = response.headers.contentType?.mimeType;
    } on HttpException {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner\'s answer has a malformed content type (HTTP $status)');
    }
    if (status >= 200 && status < 300) {
      final Object? json;
      try {
        json = type == 'application/json' ? jsonDecode(utf8.decode(bytes)) : null;
      } on FormatException {
        throw PlanningRefusal('BadAnswer', const {}, 'the planner\'s answer is not JSON (HTTP $status)');
      }
      if (json is! List<dynamic>) {
        throw PlanningRefusal('BadAnswer', const {}, 'the planner\'s answer is not a JSON array (HTTP $status)');
      }
      return json;
    }
    // A refusal reads as every other.
    readAnswer('GET', response, bytes);
    throw PlanningRefusal('Http$status', const {}, 'the planner answered HTTP $status');
  }

  Future<(HttpClientResponse, List<int>)> _send(
    String method,
    Uri uri,
    Map<String, dynamic>? body, {
    int? most,
    Duration? wait,
  }) async {
    final waited = wait ?? timeout;
    final bytes = body == null ? null : utf8.encode(jsonEncode(body));
    HttpClientRequest? request;
    var timedOut = false;
    try {
      return await () async {
        final opened = await link.open(
          method,
          uri,
          body: bytes,
          type: bytes == null ? null : 'application/json',
          headers: const {HttpHeaders.acceptHeader: 'application/json, application/problem+json'},
        );
        // A request opened after the call gave up writes nothing, and its socket is destroyed.
        if (timedOut) {
          opened.abort();
          throw TimeoutException(null);
        }
        request = opened;
        final response = await opened.close();
        return (response, await readBytes(response, most: most));
      }().timeout(waited);
    } on TimeoutException {
      timedOut = true;
      final opened = request;
      // Without a connection nothing was sent, so nothing can still be under way at the planner.
      if (opened == null) {
        throw PlanningRefusal(
          'PlannerUnreachable',
          const {},
          'the planner cannot be reached: no connection within ${secondsOf(waited)} s',
        );
      }
      opened.abort();
      throw PlanningRefusal('TimedOut', const {}, 'the planner did not answer within ${secondsOf(waited)} s');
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

  Future<List<int>> readBytes(HttpClientResponse response, {int? most}) async {
    final limit = most == null || most > maxBody ? maxBody : most;
    if (response.contentLength > limit) {
      // Cancelling the unread answer closes its connection; aborting the request no longer does once it answered.
      await response.listen(null).cancel();
      throw tooLarge(limit);
    }
    final bytes = BytesBuilder(copy: false);
    // Leaving the loop cancels the answer, which closes its connection.
    await for (final chunk in response) {
      bytes.add(chunk);
      if (bytes.length > limit) throw tooLarge(limit);
    }
    return bytes.takeBytes();
  }

  PlanningRefusal tooLarge([int? limit]) =>
      PlanningRefusal('AnswerTooLarge', const {}, 'the planner answered more than ${limit ?? maxBody} bytes');

  /// Reads an answer; a PUT answers 204 unless [answers] says it answers a JSON object as a POST does.
  Map<String, dynamic> readAnswer(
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
      final json = type == 'application/json' ? PlanningJson.object(bytes) : null;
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
      if (PlanningJson.problem(PlanningJson.object(bytes)) case final refusal?) {
        final retry = int.tryParse(response.headers.value(HttpHeaders.retryAfterHeader)?.trim() ?? '');
        // A board that loads is asked for again after the wait the planner names, which rides with the refusal.
        if (refusal.name != 'BoardLoading' || retry == null || retry < 1 || retry > 3600) throw refusal;
        throw PlanningRefusal(
          refusal.name,
          Map.unmodifiable({...refusal.parameters, PlanningJson.retryAfterKey: retry}),
          refusal.description,
          refusal.notOffered,
        );
      }
    }
    throw PlanningRefusal(
      'Http$status',
      const {},
      PlanningJson.bounded('the planner answered HTTP $status ${PlanningJson.text(bytes)}'.trim()),
    );
  }
}

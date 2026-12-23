import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../planning_limits.dart';
import '../seconds.dart';
import 'planner_link.dart';
import 'planner_trace.dart';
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
  // Before the span begins, since a body that cannot be written would leave it open.
  final body = json == null ? null : utf8.encode(jsonEncode(json));
  final span = PlannerSpan.at(method, segments);
  HttpClientRequest? request;
  var timedOut = false;
  return span.around(() async {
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
        span.answered(response.statusCode);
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
  }, refused: _refusalIn);
}

/// The refusal [answer] is, or null where the planner did as asked; the caller gets the answer either way.
PlanningRefusal? _refusalIn(PlannerAnswer answer) {
  if (answer.status < 400) return null;
  try {
    if (answer.type == 'application/problem+json') {
      if (PlanningJson.problem(PlanningJson.object(answer.body)) case final refusal?) return refusal;
    }
  } on PlanningRefusal {
    // A refusal that cannot be read is told by its status.
  }
  return PlanningRefusal('Http${answer.status}', const {});
}

/// What the reading of the planner's event streams shares: the link that opens them, their limits and the refusal a
/// planner answers in place of a stream.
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

  /// How long a stream may take to be answered, and as long again the refusal in its place.
  final Duration timeout;

  /// The most bytes a refusal may have, and one event of a stream.
  final int maxBody;

  /// Reads the whole body of [response], at most [maxBody] bytes.
  Future<List<int>> readBytes(HttpClientResponse response) async {
    if (response.contentLength > maxBody) {
      // Cancelling the unread answer closes its connection; aborting the request no longer does once it answered.
      await response.listen(null).cancel();
      throw tooLarge();
    }
    final bytes = BytesBuilder(copy: false);
    // Leaving the loop cancels the answer, which closes its connection.
    await for (final chunk in response) {
      bytes.add(chunk);
      if (bytes.length > maxBody) throw tooLarge();
    }
    return bytes.takeBytes();
  }

  /// The refusal of an answer, or an event, past [maxBody].
  PlanningRefusal tooLarge() =>
      PlanningRefusal('AnswerTooLarge', const {}, 'the planner answered more than $maxBody bytes');

  /// The refusal the answer [response] with the body [bytes] gives in place of a stream: the one the planner named, or
  /// one told by its status.
  PlanningRefusal refusalOf(HttpClientResponse response, List<int> bytes) {
    final status = response.statusCode;
    final String? type;
    try {
      type = response.headers.contentType?.mimeType;
    } on HttpException {
      return PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner\'s answer has a malformed content type (HTTP $status)',
      );
    }
    if (type == 'application/problem+json') {
      if (PlanningJson.problem(PlanningJson.object(bytes)) case final refusal?) {
        final retry = int.tryParse(response.headers.value(HttpHeaders.retryAfterHeader)?.trim() ?? '');
        // A board that loads is asked for again after the wait the planner names, which rides with the refusal.
        if (refusal.name != 'BoardLoading' || retry == null || retry < 1 || retry > 3600) return refusal;
        return PlanningRefusal(
          refusal.name,
          Map.unmodifiable({...refusal.parameters, PlanningJson.retryAfterKey: retry}),
          refusal.description,
          refusal.notOffered,
        );
      }
    }
    return PlanningRefusal(
      'Http$status',
      const {},
      PlanningJson.bounded('the planner answered HTTP $status ${PlanningJson.text(bytes)}'.trim()),
    );
  }
}

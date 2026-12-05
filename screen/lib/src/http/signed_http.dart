import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import '../client.dart';
import '../planning_limits.dart';
import '../seconds.dart';
import 'planner_address_file.dart';
import 'planner_link.dart';
import 'planning_json.dart';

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
  Map<String, dynamic>? get json => PlanningJson.object(body);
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
/// failed proof follows its `retries`.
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
  final limit = timeout ?? limits.servicesOf(SignedHttp.defaultTimeout);
  final link = PlannerLink(
    address ?? () => PlannerAddress.read(runtimeDirectory: runtimeDirectory),
    timeout: limit,
    proofTimeout: proofTimeout ?? limits.servicesOf(SignedHttp.defaultProofTimeout),
    backoff: limits.retryPauseOf(SignedHttp.defaultBackoff),
    backoffMost: limits.retryPauseOf(SignedHttp.defaultBackoffMost),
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

/// Calls over the proven, signed connection: one request with its limits, answered as a JSON object or as the refusal
/// the planner named.
class SignedHttp {
  /// Takes the connection, how long one request may take and the most bytes one answer may have.
  SignedHttp(this.link, {required this.timeout, required this.maxBody});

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

  /// The connection to the planner, which proves it and signs each request.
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
    final waited = wait ?? timeout;
    final bytes = body == null ? null : utf8.encode(jsonEncode(body));
    for (var sent = 0; ; sent++) {
      final proven = await link.proven();
      PlannerSigned? signed;
      try {
        final (response, answer) = await () async {
          signed = await link.open(
            proven,
            method,
            uri,
            body: bytes,
            type: bytes == null ? null : 'application/json',
            headers: const {HttpHeaders.acceptHeader: 'application/json, application/problem+json'},
          );
          final response = await signed!.request.close();
          return (response, await readBytes(response, most: most));
        }().timeout(waited);
        if (response.statusCode == HttpStatus.unauthorized) {
          // Refused before anything ran, so it is sent again once to a planner that started anew.
          if (sent == 0 && await link.refused(proven)) continue;
          throw PlannerNotProven(PlannerProofFailure.signatureRefused, proven.address.port);
        }
        if (!PlannerLink.proves(signed!, response, answer)) throw link.unproven(proven);
        return readAnswer(method, response, answer, revision: revision, answers: answers);
      } on TimeoutException {
        link.forget(proven);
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
        link.forget(proven);
        throw PlanningRefusal(
          'PlannerUnreachable',
          const {},
          'the planner cannot be reached: ${error.osError?.message ?? error.message}',
        );
      } on HttpException catch (error) {
        link.forget(proven);
        throw PlanningRefusal('PlannerUnreachable', const {}, 'the planner cannot be reached: ${error.message}');
      }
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

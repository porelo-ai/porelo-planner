/// The stream of the plans' changes of one machine, `GET /plans/events`, followed while the Plans page is shown.
library;

import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import '../shared/client.dart';
import '../shared/http/planner_connection.dart';
import '../shared/http/planner_trace.dart';
import '../shared/seconds.dart';
import 'planner_source.dart';

/// Follows the planner's stream of the plans' changes: [changed] is called for each event, the first of each
/// connection included, since a change may come between the reader's last read and the connection. A connection that breaks, falls silent or is
/// answered with a server's fault is opened again after a wait that doubles; a refusal that opening again cannot mend
/// - one the planner answers as the caller's (HTTP 4xx), such as PlansNeedHomeserver or NotForAgents, an operation
/// not offered, or a window that offers no way to the planner - is told to [refused] and ends the watch.
class PlansWatch implements PlansFollowing {
  PlansWatch(this.connection, this.changed, this.refused) {
    unawaited(_run());
  }

  final PlannerConnection connection;
  final void Function() changed;
  final void Function(Object refusal) refused;

  bool _ended = false;
  HttpClientRequest? _request;
  StreamSubscription<List<int>>? _reading;
  Timer? _timer;
  Completer<void>? _waiting;
  Completer<bool>? _connection;

  @override
  void close() {
    if (_ended) return;
    _ended = true;
    _timer?.cancel();
    if (_waiting case final waiting? when !waiting.isCompleted) waiting.complete();
    _request?.abort();
    unawaited(_reading?.cancel());
    if (_connection case final open? when !open.isCompleted) open.complete(false);
  }

  Future<void> _run() async {
    var wait = connection.backoff;
    var again = false;
    while (!_ended) {
      try {
        final brought = PlannerSpan.stream(
          'getPlansEvents',
          watch: 'plans/watch',
          again: again,
          open: _open,
          follow: _follow,
          failure: (error) => error is _Final ? error.refusal : error,
        );
        again = true;
        if (await brought) wait = connection.backoff;
      } on _Final catch (last) {
        if (_ended) return;
        close();
        refused(last.refusal);
        return;
      } on PlanningRefusal catch (refusal) {
        if (_ended) return;
        // A window that offers no way to the planner never will; anything else may mend.
        if (refusal.notOffered) {
          close();
          refused(refusal);
          return;
        }
      } on PlanningUnsupported catch (unsupported) {
        if (_ended) return;
        close();
        refused(unsupported);
        return;
      } on Object {
        // A connection that broke in a way not named is opened again, as a lost one.
        if (_ended) return;
      }
      if (_ended) return;
      await _sleep(wait);
      final doubled = wait * 2;
      wait = doubled > connection.backoffMost ? connection.backoffMost : doubled;
    }
  }

  Future<void> _sleep(Duration wait) {
    final waiting = _waiting = Completer<void>();
    _timer = Timer(wait, () {
      if (!waiting.isCompleted) waiting.complete();
    });
    return waiting.future;
  }

  /// Opens the stream; a refusal is thrown as the reads throw it.
  Future<HttpClientResponse> _open(PlannerSpan span) async {
    final HttpClientResponse response;
    try {
      response = await () async {
        final request = await connection.http.link.open(
          'GET',
          connection.base.replace(pathSegments: const ['plans', 'events']),
          headers: {HttpHeaders.acceptHeader: 'text/event-stream, application/problem+json'},
        );
        if (_ended) {
          request.abort();
          throw const PlanningRefusal('PlannerUnreachable', {}, 'the watch ended');
        }
        _request = request;
        return request.close();
      }().timeout(connection.http.timeout);
    } on TimeoutException {
      _request?.abort();
      throw PlanningRefusal(
        'TimedOut',
        const {},
        'the planner did not answer within ${secondsOf(connection.http.timeout)} s',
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
    final status = response.statusCode;
    span.answered(status);
    String? type;
    try {
      type = response.headers.contentType?.mimeType;
    } on HttpException {
      type = null;
    }
    if (status == HttpStatus.ok && type == 'text/event-stream') return response;
    final bytes = await connection.http.readBytes(response).timeout(connection.http.timeout);
    if (status >= 200 && status < 300) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner\'s stream is not text/event-stream (HTTP $status)');
    }
    final refusal = connection.http.refusalOf(response, bytes);
    if (status >= 400 && status < 500) throw _Final(refusal);
    throw refusal;
  }

  /// Reads the stream's events until it ends, falls silent or breaks a bound; answers whether it brought an event.
  Future<bool> _follow(HttpClientResponse response) {
    final done = _connection = Completer<bool>();
    final line = BytesBuilder(copy: false);
    final data = <String>[];
    var bytes = 0;
    String? event;
    var events = 0;
    Timer? quiet;

    void end(Object? failure) {
      quiet?.cancel();
      unawaited(_reading?.cancel());
      if (done.isCompleted) return;
      if (failure == null || events > 0) {
        done.complete(events > 0);
      } else {
        done.completeError(failure);
      }
    }

    void heard() {
      quiet?.cancel();
      quiet = Timer(
        connection.silence,
        () => end(
          PlanningRefusal('PlannerSilent', const {}, 'the planner sent no line for ${secondsOf(connection.silence)} s'),
        ),
      );
    }

    void dispatch() {
      final kind = event ?? 'message';
      event = null;
      bytes = 0;
      if (data.isEmpty) return;
      final text = data.join('\n');
      data.clear();
      if (kind != 'plans') return;
      final Object? json;
      try {
        json = jsonDecode(text);
      } on FormatException {
        return end(const PlanningRefusal('BadAnswer', {}, 'the planner sent a plans event that is not JSON'));
      }
      if (json is! Map<String, dynamic> || json['number'] is! int) {
        return end(const PlanningRefusal('BadAnswer', {}, 'the planner sent an invalid plans event'));
      }
      events++;
      if (!_ended) changed();
    }

    void take(String text) {
      if (text.isEmpty) return dispatch();
      if (text.startsWith(':')) return;
      final colon = text.indexOf(':');
      final field = colon < 0 ? text : text.substring(0, colon);
      var value = colon < 0 ? '' : text.substring(colon + 1);
      if (value.startsWith(' ')) value = value.substring(1);
      if (field == 'event') event = value;
      if (field == 'data') data.add(value);
    }

    heard();
    _reading = response.listen(
      (chunk) {
        heard();
        for (final byte in chunk) {
          if (byte == 0x0A) {
            var text = utf8.decode(line.takeBytes(), allowMalformed: true);
            if (text.endsWith('\r')) text = text.substring(0, text.length - 1);
            take(text);
          } else {
            line.addByte(byte);
            if (++bytes > connection.maxBody) {
              return end(PlanningRefusal('AnswerTooLarge', const {}, 'the planner sent an event over the bound'));
            }
          }
        }
      },
      onError: (Object _) =>
          end(const PlanningRefusal('PlannerUnreachable', {}, 'the connection to the planner broke')),
      onDone: () => end(const PlanningRefusal('PlannerUnreachable', {}, 'the planner ended the stream')),
      cancelOnError: true,
    );
    return done.future;
  }
}

/// A refusal of the stream that opening it again cannot mend.
class _Final {
  const _Final(this.refusal);

  final Object refusal;
}

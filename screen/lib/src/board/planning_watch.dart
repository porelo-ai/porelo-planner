import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter/foundation.dart';

import '../shared/directory_path.dart';
import '../shared/client.dart';
import 'board_models.dart';
import '../shared/seconds.dart';
import '../shared/http/planning_json.dart';
import 'board_json.dart';
import '../shared/http/project_calls.dart';
import '../shared/http/planner_http.dart';
import 'tracker_source.dart';
import '../shared/planning_load.dart';

/// The open watches of one planner's projects: it opens each over the planner's event stream and knows which are
/// recovering from a lost connection.
class PlannerWatches {
  /// Takes the calls the watches make, the limits they follow and what to do when a project starts or stops
  /// reconnecting.
  PlannerWatches({
    required this.calls,
    required this.http,
    required this.loadStale,
    required this.silence,
    required this.backoff,
    required this.backoffMost,
    required this.changed,
    required this.boardMoved,
    required this.passOn,
    required this.filesTold,
  });

  /// The planner's project calls.
  final ProjectCalls calls;

  /// The calls over the window's connection.
  final PlannerHttp http;

  /// How long a read the planner told may go untold before it counts as ended.
  final Duration loadStale;

  /// How long the stream may stay without a line before its connection counts as lost.
  final Duration silence;

  /// The first wait before the stream is opened again.
  final Duration backoff;

  /// The longest wait before the stream is opened again.
  final Duration backoffMost;

  /// Called when a project starts or stops reconnecting.
  final void Function() changed;

  /// Called when the planner's stream brought a board that differs from the last one.
  final void Function() boardMoved;

  /// Gives an event that is none of the board's to who takes it, with the connection it came on, its project, name and
  /// data; false when it does not follow the one before.
  final bool Function(Object origin, String project, String name, String data) passOn;

  /// Called when the stream told a project's workflow, with a whole board or with a change that names it again.
  final void Function(String project) filesTold;

  final Map<String, Set<PlannerWatch>> _byProject = {};
  final Set<PlannerWatch> _reconnecting = {};

  /// Whether a watch of [project] is recovering from a lost connection.
  bool isReconnecting(String project) => _reconnecting.any((watch) => watch.project == project);

  /// Whether a watch of [project] stands.
  bool watched(String project) => _byProject[project]?.isNotEmpty ?? false;

  /// Opens a watch of [project]: the board at once and again on each new revision, until it is cancelled.
  Stream<BoardSnapshot> open(String project) {
    final watch = PlannerWatch(this, project);
    _byProject.putIfAbsent(project, () => {}).add(watch);
    return PlanningWatch(
      watch.replies.stream,
      watch.reconnecting,
      loading: watch.loading,
      tellsReads: true,
      readFailed: watch.readFailed,
      savesChanged: watch.savesChanged,
    );
  }

  /// Tells [load] to every watch of [project] the planner's stream has told no read yet, so the board shows the read
  /// going on rather than a failure; the stream's own `load` events and its board take over from it.
  void toldLoading(String project, PlanningLoad load) {
    for (final watch in [...?_byProject[project]]) {
      if (watch.loading.value == null) watch._setLoad(load);
    }
  }

  /// Ends every watch at once with [failure], as a connection that is gone for good does.
  void close(PlanningRefusal failure) {
    for (final watch in [for (final each in _byProject.values) ...each]) {
      watch
        .._end(failure)
        .._close();
    }
  }

  /// Notes that [watch] is recovering or has recovered.
  void setReconnecting(PlannerWatch watch, bool value) {
    final before = isReconnecting(watch.project);
    value ? _reconnecting.add(watch) : _reconnecting.remove(watch);
    if (before != isReconnecting(watch.project)) changed();
  }
}

/// A connection lost in a way that opening it again may mend: the failure, kept for when it is not mended.
class _Lost implements Exception {
  const _Lost(this.refusal);

  final PlanningRefusal refusal;
}

/// How one connection to the stream ended: whether it brought a board, whether it should start the waits over, and
/// what ended it.
typedef _Connection = ({bool restored, bool renewed, PlanningRefusal lost});

/// One watch of a project's board over the planner's event stream, opened again after a lost connection.
class PlannerWatch {
  PlannerWatch(this.watches, this.project) {
    replies = StreamController<BoardSnapshot>(onListen: () => unawaited(_run()), onCancel: _cancel);
  }

  final PlannerWatches watches;
  final String project;
  late final StreamController<BoardSnapshot> replies;

  static const _idMost = 200;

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

  /// Each saves event changes the serial, so equal counts and reconnects still trigger reads.
  final ValueNotifier<int> savesChanged = ValueNotifier(0);
  Timer? _loadEnds;

  /// Tells the read as the planner last told it; one not told again within the source's `loadStale` counts as ended,
  /// so a read that ended without a word holds no bar.
  void _setLoad(PlanningLoad? load) {
    _loadEnds?.cancel();
    _loadEnds = load == null ? null : Timer(watches.loadStale, () => loading.value = null);
    loading.value = load;
  }

  void _reconnect(bool value) {
    reconnecting.value = value;
    watches.setReconnecting(this, value);
  }

  /// The revision answered last, null before the first board.
  String? _last;

  /// The text of the whole board answered last; null after a change, whose merged board is [_lastMerged].
  String? _lastBoard;

  /// The board a change answered last, written out only when a whole board of its revision follows.
  Map<String, dynamic>? _lastMerged;
  HttpClientRequest? _request;
  StreamSubscription<List<int>>? _reading;

  /// Ends the connection being read now, if any.
  void Function()? _stop;
  Timer? _timer;
  Completer<void>? _waiting;

  void _cancel() {
    _ended = true;
    watches._byProject[project]?.remove(this);
    _reconnect(false);
    _setLoad(null);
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
    var wait = watches.backoff;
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
      if (connection.renewed) wait = watches.backoff;
      final now = DateTime.now();
      // A connection that brought a board was restored; the time allowed to restore the next starts at its end.
      if (connection.restored || lost == null) lost = now;
      final left = watches.silence - now.difference(lost);
      if (left <= Duration.zero) return _end(connection.lost);
      _reconnect(true);
      // Never past half the silence, so a wait a large retries factor stretches still opens the stream again before
      // the silence it waits within runs out.
      final most = watches.silence ~/ 2;
      final capped = wait < most ? wait : most;
      await _sleep(capped < left ? capped : left);
      final doubled = wait * 2;
      wait = doubled > watches.backoffMost ? watches.backoffMost : doubled;
    }
  }

  void _end(PlanningRefusal failure, [StackTrace? stack]) {
    if (_ended) return;
    _ended = true;
    watches._byProject[project]?.remove(this);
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
    final response = await _open();
    return _follow(response);
  }

  /// Whether opening the stream again may mend [refusal]: a window that does not offer the connection at all never
  /// will.
  static bool _transient(PlanningRefusal refusal) =>
      !refusal.notOffered &&
      const {'PlannerUnreachable', 'TimedOut', 'Http503', 'Http504', 'Unreachable'}.contains(refusal.name);

  /// Opens the stream; a refusal is thrown as the reads throw it, a lost connection as [_Lost].
  Future<HttpClientResponse> _open() async {
    if (_ended) throw const _Lost(_cancelled);
    // An earlier attempt's request is let go of and never aborted by this one's timeout.
    _request = null;
    var timedOut = false;
    final HttpClientResponse response;
    try {
      response = await () async {
        final HttpClientRequest request;
        try {
          request = await watches.http.link.open(
            'GET',
            watches.calls.uri(project, const ['events']),
            headers: {HttpHeaders.acceptHeader: 'text/event-stream, application/problem+json', 'last-event-id': ?_last},
          );
        } on PlanningRefusal catch (refusal) {
          throw _transient(refusal) ? _Lost(refusal) : refusal;
        }
        // A request opened after the attempt gave up, or the watch ended, writes nothing and its socket is destroyed.
        if (timedOut || _ended) {
          request.abort();
          throw const _Lost(_cancelled);
        }
        _request = request;
        return request.close();
      }().timeout(watches.http.timeout);
    } on TimeoutException {
      timedOut = true;
      _request?.abort();
      throw _Lost(
        PlanningRefusal('TimedOut', const {}, 'the planner did not answer within ${secondsOf(watches.http.timeout)} s'),
      );
    } on SocketException catch (error) {
      throw _Lost(
        PlanningRefusal(
          'PlannerUnreachable',
          const {},
          'the planner cannot be reached: ${error.osError?.message ?? error.message}',
        ),
      );
    } on HttpException catch (error) {
      throw _Lost(PlanningRefusal('PlannerUnreachable', const {}, 'the planner cannot be reached: ${error.message}'));
    }
    final status = response.statusCode;
    String? type;
    try {
      type = response.headers.contentType?.mimeType;
    } on HttpException {
      type = null;
    }
    if (status == HttpStatus.ok && type == 'text/event-stream') return response;
    final bytes = await _body(response);
    if (status >= 200 && status < 300) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner\'s stream is not text/event-stream (HTTP $status)');
    }
    try {
      watches.http.readAnswer('GET', response, bytes);
    } on PlanningRefusal catch (refusal) {
      // A planner stopping or a store not answering may mend; one too large to read was thrown before.
      if (status == HttpStatus.serviceUnavailable || status == HttpStatus.gatewayTimeout) throw _Lost(refusal);
      rethrow;
    }
    throw PlanningRefusal('Http$status', const {}, 'the planner refused the stream');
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
      watches.http.timeout,
      () => fail(
        _Lost(
          PlanningRefusal(
            'TimedOut',
            const {},
            'the planner did not answer within ${secondsOf(watches.http.timeout)} s',
          ),
        ),
      ),
    );
    reading = _reading = response.listen(
      (chunk) {
        bytes.add(chunk);
        if (bytes.length > watches.http.maxBody) fail(watches.http.tooLarge());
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
    if (response.contentLength > watches.http.maxBody) fail(watches.http.tooLarge());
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
      final stayed = boards > 0 && DateTime.now().difference(opened) >= watches.backoffMost;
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
        watches.silence,
        () => lose(
          PlanningRefusal('PlannerSilent', const {}, 'the planner sent no line for ${secondsOf(watches.silence)} s'),
        ),
      );
    }

    // Waits for the first board: each word that the read goes on starts the wait again, a keep-alive does not, so a
    // read that keeps telling is waited for to its end and a planner that only keeps the line open is not.
    void armFirst() {
      first?.cancel();
      first = Timer(
        watches.http.timeout,
        () => lose(
          PlanningRefusal(
            'TimedOut',
            const {},
            'the planner sent no board within ${secondsOf(watches.http.timeout)} s',
          ),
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
        final failure = json['failure'] is String ? PlanningJson.bounded((json['failure'] as String).trim()) : '';
        // Named as the planner names it where that is a plain name, so a refusal the board answers, such as
        // NoForgeAccess with its forge's address, is answered there as when it came before the stream began.
        final problem = json['problem'];
        final named = problem is String && PlanningJson.problemName.hasMatch(problem) ? problem : 'LoadFailed';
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
                  entry.key: PlanningJson.bounded(text)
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

    void dispatch() {
      eventBytes = 0;
      final kind = event ?? 'message';
      event = null;
      if (data.isEmpty) return;
      final text = data.join('\n');
      data.clear();
      if (kind == 'load') return told(text);
      if (kind == 'saves') {
        final Object? json;
        try {
          json = jsonDecode(text);
        } on FormatException {
          throw const PlanningRefusal('BadAnswer', {}, 'The planner sent a saves event that is not JSON');
        }
        if (boards == 0 || json is! Map<String, dynamic> || json['count'] is! int || (json['count'] as int) < 0) {
          throw const PlanningRefusal('BadAnswer', {}, 'The planner sent an invalid saves event');
        }
        savesChanged.value++;
        return;
      }
      if (kind != 'board' && kind != 'change') {
        if (!watches.passOn(data, project, kind, text)) gap();
        return;
      }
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
      var filesTold = kind == 'board';
      if (kind == 'change') {
        // A change applies only to the board and frame it names; any other starts the stream again with a whole board.
        final merged = heldBoard == null || decoded is! Map<String, dynamic>
            ? null
            : BoardJson.merged(heldBoard!, frame, decoded);
        if (merged == null) return gap();
        nextFrame = (decoded as Map<String, dynamic>)['frame'] as int;
        filesTold = decoded.containsKey('states');
        decoded = merged;
      }
      final BoardSnapshot snapshot;
      try {
        snapshot = BoardJson.board(decoded);
      } on PlanningRefusal {
        // A merged board that fails the checks is a change that did not follow: the stream reads a whole board again.
        if (kind != 'change') rethrow;
        return gap();
      }
      final json = decoded as Map<String, dynamic>;
      boards++;
      if (filesTold) watches.filesTold(project);
      heldBoard = json;
      frame = nextFrame;
      first?.cancel();
      _setLoad(null);
      readFailed.value = null;
      final revision = json['revision'] as String;
      // A change frame always changes the board; only a whole board is compared, by its text, to the one held, and a
      // board a change left is written out for that alone.
      final boardText = kind == 'change' ? null : jsonEncode(json);
      final restored = _reconnecting;
      _reconnect(false);
      if (boardText != null && revision == _last && !restored) {
        final held =
            _lastBoard ??
            switch (_lastMerged) {
              final merged? => jsonEncode(merged),
              null => null,
            };
        if (boardText == held) {
          _lastBoard = boardText;
          _lastMerged = null;
          return;
        }
      }
      _last = revision;
      _lastBoard = boardText;
      _lastMerged = boardText == null ? json : null;
      renewed = true;
      replies.add(snapshot);
      watches.boardMoved();
    }

    void take(List<int> bytes) {
      heard();
      var text = utf8.decode(bytes);
      if (text.endsWith('\r')) text = text.substring(0, text.length - 1);
      if (text.isEmpty) return dispatch();
      if (text.startsWith(':')) return;
      eventBytes += bytes.length + 1;
      if (eventBytes > watches.http.maxBody) throw watches.http.tooLarge();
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
        if (line.length + eventBytes > watches.http.maxBody) throw watches.http.tooLarge();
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

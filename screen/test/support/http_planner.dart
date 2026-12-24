import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_planning/src/board.dart';

import 'attached.dart';
import 'http_sources.dart';
import 'served_story_work.dart';
import 'whole_answers.dart';

const sentDigest = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef';

/// A save the planner queued, by the id it answers.
const sentSave = '11111111-1111-4111-8111-111111111111';

/// The versions a write saw, as the window sends them back.
const sentSeen = {'ST1': servedVersion};

Map<String, dynamic> workflowAnswer(String revision) => wholeWorkflow({
  'revision': revision,
  'tracker': {'kind': 'adapter', 'adapter': 'github', 'displayName': 'GitHub'},
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'Plan',
      'states': ['Backlog'],
    },
    {
      'name': 'Build',
      'states': ['Building', 'Finished'],
    },
  ],
  'faults': ['a fault'],
});

/// The planner's answer of the project's work rules: one for Building with [order].
Map<String, dynamic> workRulesAnswer({String order = 'Build it.', List<String> faults = const []}) => {
  'rules': [
    {
      'state': 'Building',
      'from': ['Backlog'],
      'done': 'Finished',
      'then': null,
      'blocked': null,
      'per': 'story',
      'modes': ['AGENT'],
      'order': order,
      'models': <String, dynamic>{},
    },
  ],
  'faults': faults,
};

Map<String, dynamic> issueAnswer(String id, String state) => wholeIssue({
  'id': id,
  'repository': 'repo',
  'title': 'Issue $id',
  'state': state,
  'size': null,
  'blockedBy': <String>[],
  'parent': null,
  'link': null,
  'worker': 'AGENT',
  'atWork': false,
  'needsYou': false,
  'readingStopped': false,
});

Map<String, dynamic> storyAnswer(String id, String state) => wholeStory({
  'id': id,
  'title': 'Story $id',
  'state': state,
  'priority': 'High',
  'link': null,
  'issues': [issueAnswer('PR1', state)],
  'work': null,
});

Map<String, dynamic> storiesAnswer(String revision) => {
  'revision': revision,
  'stories': [storyAnswer('ST1', 'Backlog'), storyAnswer('ST2', 'Building')],
};

Map<String, dynamic> problemAnswer(String name, Map<String, dynamic> parameters, String detail, int status) => {
  'type': 'urn:porelo-planner:$name',
  'title': name,
  'status': status,
  'detail': detail,
  'parameters': parameters,
};

/// One answer of the fake planner.
class HttpReply {
  HttpReply(this.status, [this.body, this.type = 'application/json']) : raw = null, headers = const {}, more = null;
  HttpReply.problem(String name, Map<String, dynamic> parameters, String detail, this.status)
    : body = problemAnswer(name, parameters, detail, status),
      type = 'application/problem+json',
      raw = null,
      headers = const {},
      more = null;

  /// Sends [raw] as it is under [headers], then whatever [more] gives.
  HttpReply.raw(this.status, List<int> this.raw, {this.headers = const {}, this.more}) : body = null, type = '';

  final int status;
  final Object? body;
  final String type;
  final List<int>? raw;
  final Map<String, Object> headers;
  final Stream<List<int>>? more;
}

/// One call the fake planner received.
typedef _Call = ({String method, String target, String? host, String body, String? lastEventId});

/// A planner that answers the board as the REST description gives it and records every call; the source reaches it
/// through [open], as through the window's connection to its socket.
class HttpPlanner {
  late final HttpServer _server;

  /// How many sockets the source opened.
  int opened = 0;

  /// Opens one socket to it, as [BlockConnection.open] does.
  Future<Socket> open() {
    opened++;
    return Socket.connect(_server.address, _server.port);
  }

  final calls = <_Call>[];
  final Map<String, FutureOr<HttpReply> Function()> routes = {};
  String workflowRevision = 'r1';
  String storiesRevision = 'r1';

  /// Listens on loopback, or on [at], such as a Unix socket's address.
  Future<void> start({InternetAddress? at}) async {
    _server = at == null
        ? await HttpServer.bind(InternetAddress.loopbackIPv4, 0)
        : HttpServer.listenOn(await ServerSocket.bind(at, 0));
    _server.listen((request) async {
      final bytes = [for (final chunk in await request.toList()) ...chunk];
      final body = utf8.decode(bytes, allowMalformed: true);
      final target = request.uri.toString();
      calls.add((
        method: request.method,
        target: target,
        host: request.headers.value(HttpHeaders.hostHeader),
        body: body,
        lastEventId: request.headers.value('last-event-id'),
      ));
      final route = '${request.method} ${request.uri.path}';
      final reply = await (routes[route] ?? () => answer(route))();
      request.response.statusCode = reply.status;
      if (reply.raw case final raw?) {
        // Each chunk sent at once, as the planner flushes each event.
        request.response.bufferOutput = false;
        reply.headers.forEach(request.response.headers.set);
        try {
          request.response.add(raw);
          if (reply.more case final more?) await request.response.addStream(more);
          await request.response.close();
        } on Object {
          // The client closed the answer early, as it should for one past its bound.
        }
        return;
      }
      final sent = reply.body == null
          ? const <int>[]
          : utf8.encode(reply.body is String ? reply.body as String : jsonEncode(reply.body));
      if (reply.body != null) {
        request.response.headers.contentType = ContentType.parse(reply.type);
        request.response.add(sent);
      }
      await request.response.close();
    });
  }

  /// The planner's own answer to [route], a method and a path.
  HttpReply answer(String route) => switch (route) {
    'GET /projects/demo/workflow' => HttpReply(200, workflowAnswer(workflowRevision)),
    'GET /projects/demo/work/rules' => HttpReply(200, workRulesAnswer()),
    'GET /projects/demo/stories' => HttpReply(200, storiesAnswer(storiesRevision)),
    'GET /projects/demo/stories/ST1' => HttpReply(200, {
      'revision': 'r1',
      'story': wholeStoryDetail({...storyAnswer('ST1', 'Backlog'), 'description': 'The story text.'}),
    }),
    'GET /projects/demo/stories/ST1/issues' => HttpReply(
      200,
      wholeIssueList({
        'revision': 'r1',
        'issues': [issueAnswer('PR1', 'Backlog'), issueAnswer('PR2', 'Finished')],
      }),
    ),
    'GET /projects/demo/issues/PR1' => HttpReply(200, {
      'revision': 'r1',
      'issue': wholeIssueDetail({
        ...issueAnswer('PR1', 'Backlog'),
        'size': 'S',
        'text': 'The issue text.',
        'subIssues': <String>[],
        'whatMustBeTrue': 'It works.',
      }),
    }),
    _ => HttpReply(404, 'nothing here', 'text/plain'),
  };

  /// The connections the planner holds open now.
  int get connections => _server.connectionsInfo().total;

  List<String> get targets => [for (final call in calls) '${call.method} ${call.target}'];

  Future<void> stop() => _server.close(force: true);
}

Future<(HttpPlanner, HttpSources)> startedSources({
  Duration timeout = const Duration(seconds: 30),
  Duration? writeTimeout,
  Duration loadStale = const Duration(seconds: 20),
  int? maxBody,
  Duration silence = const Duration(seconds: 45),
  Duration backoff = const Duration(seconds: 1),
  Duration backoffMost = const Duration(seconds: 30),
}) async {
  final planner = HttpPlanner();
  await planner.start();
  addTearDown(planner.stop);
  final source = HttpSources(
    planner.open,
    timeout: timeout,
    writeTimeout: writeTimeout ?? timeout,
    loadStale: loadStale,
    maxBody: maxBody ?? 16 * 1024 * 1024,
    silence: silence,
    backoff: backoff,
    backoffMost: backoffMost,
  );
  addTearDown(source.close);
  return (planner, source);
}

/// One `board` event as the planner sends it: the workflow's and the stories' fields and the repositories in one
/// object.
List<int> boardEvent(
  String revision, {
  Object? repositories = const ['porelo-project', 'porelo-other'],
  Map<String, Object?> more = const {},
}) => utf8.encode(
  'event:board\nid:$revision\ndata:${jsonEncode({...workflowAnswer(revision), 'priorities': planningPriorities, 'attachments': null, 'stories': storiesAnswer(revision)['stories'], 'noStory': const <Object?>[], 'repositoryWarnings': const <Object?>[], 'pendingSaves': const <Object?>[], 'repositories': ?repositories, ...more})}\n\n',
);

/// The planner's event streams, one per connection the source opened, each fed by the test.
/// One `load` event as the planner sends it while it reads a board.
List<int> loadEvent(Map<String, Object?> data) => utf8.encode('event: load\ndata: ${jsonEncode(data)}\n\n');

/// One `board` event for exactly [board].
List<int> wholeEvent(Map<String, Object?> board) =>
    utf8.encode('event:board\nid:${board['revision']}\ndata:${jsonEncode(board)}\n\n');

/// One whole `work` event naming no run, read by the work rules of digest [rules]; none where they cannot be read.
List<int> workEvent(String revision, {String? rules, int frame = 0}) => utf8.encode(
  'event:work\nid:$revision\ndata:${jsonEncode({'frame': frame, 'revision': revision, 'rules': ?rules})}\n\n',
);

/// One `change` event as the planner sends it: [delta] with its empty lists the contract requires, at [frame].
List<int> changeEvent(
  int frame,
  String before,
  String revision, [
  Map<String, Object?> delta = const {},
]) => utf8.encode(
  'event:change\nid:$revision\ndata:${jsonEncode({'frame': frame, 'after': frame - 1, 'before': before, 'revision': revision, 'stories': <Object?>[], 'removedStories': <Object?>[], 'noStory': <Object?>[], 'removedIssues': <Object?>[], ...delta})}\n\n',
);

/// A whole board at [revision] holding [stories] and [noStory].
Map<String, Object?> boardDocument(
  String revision,
  List<Map<String, dynamic>> stories,
  List<Map<String, dynamic>> noStory,
) => {
  ...workflowAnswer(revision),
  'stories': stories,
  'priorities': planningPriorities,
  'attachments': attachedLimits,
  'noStory': noStory,
  'repositories': const ['porelo-project', 'porelo-other'],
  'repositoryWarnings': const <Object?>[],
  'pendingSaves': const <Object?>[],
};

/// What a snapshot shows of the board, as one comparable value.
Map<String, Object?> shownOf(BoardSnapshot snapshot) => {
  'revision': snapshot.revision,
  'faults': snapshot.faults,
  'states': [for (final state in snapshot.states) state.name],
  'priorities': snapshot.priorities,
  'attachments': snapshot.attachments?.toJson(),
  'repositories': snapshot.repositories,
  'stories': [
    for (final story in snapshot.stories)
      {
        'id': story.id,
        'title': story.title,
        'state': story.state,
        'priority': story.priority,
        'issues': [for (final issue in story.issues) '${issue.id}:${issue.state}'],
      },
  ],
};

class HttpStreams {
  HttpStreams(this.planner, {this.first = true}) {
    planner.routes['GET /projects/demo/events'] = () {
      final stream = StreamController<List<int>>();
      opened.add(stream);
      at.add(DateTime.now());
      return HttpReply.raw(
        200,
        first ? boardEvent(planner.storiesRevision) : const [],
        headers: {'content-type': 'text/event-stream'},
        more: stream.stream,
      );
    };
  }

  final HttpPlanner planner;
  final bool first;
  final opened = <StreamController<List<int>>>[];
  final at = <DateTime>[];

  /// Sends [revision] on the newest connection; the planner's board is at it from then on.
  void send(String revision) {
    planner.storiesRevision = revision;
    opened.last.add(boardEvent(revision));
  }

  /// Ends the newest connection as a planner that stops would.
  Future<void> end() => opened.last.close();

  List<String?> get lastEventIds => [
    for (final call in planner.calls)
      if (call.target == '/projects/demo/events') call.lastEventId,
  ];
}

Future<void> untilHolds(bool Function() done, [String what = 'the condition']) async {
  for (var wait = 0; wait < 200; wait++) {
    if (done()) return;
    await Future<void>.delayed(const Duration(milliseconds: 25));
  }
  fail('$what did not come within 5 s');
}

Future<PlanningRefusal> refusalOf(Future<Object?> call) async {
  try {
    await call;
  } on PlanningRefusal catch (refusal) {
    return refusal;
  }
  fail('the call was not refused');
}

/// The window's way to a planner that listens on a Unix socket, as the window's connect gives it.
class UnixWay implements BlockConnection {
  UnixWay(this._planner);

  final HttpPlanner _planner;
  final _done = Completer<void>();

  @override
  String get machine => 'here';

  @override
  BlockService get service => plannerService;

  @override
  Future<Socket> open() => _planner.open();

  @override
  Future<void> get done => _done.future;

  @override
  void close() {
    if (!_done.isCompleted) _done.complete();
  }
}

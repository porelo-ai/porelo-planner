import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_planning/src/plan/plan_draft.dart';
import 'package:porelo_planning/src/plan/plan_read.dart';
import 'package:porelo_planning/src/planning.dart';

import 'support/served_story_work.dart';

const _digest = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef';

/// A save the planner queued, by the id it answers.
const _save = '11111111-1111-4111-8111-111111111111';

/// The versions a write saw, as the window sends them back.
const _seen = {'ST1': servedVersion};

Map<String, dynamic> _workflow(String revision) => {
  'revision': revision,
  'tracker': {'kind': 'github'},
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
  'work': [
    {
      'state': 'Building',
      'from': ['Backlog'],
      'done': 'Finished',
      'then': null,
      'blocked': null,
      'per': 'story',
      'modes': ['AGENT'],
      'order': 'Build it.',
      'models': <String, dynamic>{},
    },
  ],
  'faults': ['a fault'],
};

Map<String, dynamic> _issue(String id, String state) => {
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
};

Map<String, dynamic> _story(String id, String state) => {
  'id': id,
  'title': 'Story $id',
  'state': state,
  'priority': 'High',
  'link': null,
  'issues': [_issue('PR1', state)],
  'work': null,
};

Map<String, dynamic> _stories(String revision) => {
  'revision': revision,
  'stories': [_story('ST1', 'Backlog'), _story('ST2', 'Building')],
};

Map<String, dynamic> _problem(String name, Map<String, dynamic> parameters, String detail, int status) => {
  'type': 'urn:porelo-planner:$name',
  'title': name,
  'status': status,
  'detail': detail,
  'parameters': parameters,
};

/// One answer of the fake planner.
class _Reply {
  _Reply(this.status, [this.body, this.type = 'application/json']) : raw = null, headers = const {}, more = null;
  _Reply.problem(String name, Map<String, dynamic> parameters, String detail, this.status)
    : body = _problem(name, parameters, detail, status),
      type = 'application/problem+json',
      raw = null,
      headers = const {},
      more = null;

  /// Sends [raw] as it is under [headers], then whatever [more] gives.
  _Reply.raw(this.status, List<int> this.raw, {this.headers = const {}, this.more}) : body = null, type = '';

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
class _Planner {
  late final HttpServer _server;

  /// How many sockets the source opened.
  int opened = 0;

  /// Opens one socket to it, as [BlockConnection.open] does.
  Future<Socket> open() {
    opened++;
    return Socket.connect(_server.address, _server.port);
  }

  final calls = <_Call>[];
  final Map<String, FutureOr<_Reply> Function()> routes = {};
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
  _Reply answer(String route) => switch (route) {
    'GET /projects/demo/workflow' => _Reply(200, _workflow(workflowRevision)),
    'GET /projects/demo/stories' => _Reply(200, _stories(storiesRevision)),
    'GET /projects/demo/stories/ST1' => _Reply(200, {
      'revision': 'r1',
      'story': {..._story('ST1', 'Backlog'), 'description': 'The story text.'},
    }),
    'GET /projects/demo/stories/ST1/issues' => _Reply(200, {
      'revision': 'r1',
      'issues': [_issue('PR1', 'Backlog'), _issue('PR2', 'Finished')],
    }),
    'GET /projects/demo/issues/PR1' => _Reply(200, {
      'revision': 'r1',
      'issue': {
        ..._issue('PR1', 'Backlog'),
        'size': 'S',
        'text': 'The issue text.',
        'subIssues': <String>[],
        'whatMustBeTrue': 'It works.',
      },
    }),
    _ => _Reply(404, 'nothing here', 'text/plain'),
  };

  /// The connections the planner holds open now.
  int get connections => _server.connectionsInfo().total;

  List<String> get targets => [for (final call in calls) '${call.method} ${call.target}'];

  Future<void> stop() => _server.close(force: true);
}

Future<(_Planner, HttpPlanningSource)> _started({
  Duration timeout = const Duration(seconds: 30),
  Duration? writeTimeout,
  Duration loadStale = const Duration(seconds: 20),
  int? maxBody,
  Duration silence = const Duration(seconds: 45),
  Duration backoff = const Duration(seconds: 1),
  Duration backoffMost = const Duration(seconds: 30),
}) async {
  final planner = _Planner();
  await planner.start();
  addTearDown(planner.stop);
  final source = HttpPlanningSource(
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
List<int> _event(
  String revision, {
  Object? repositories = const ['porelo-project', 'porelo-other'],
  Map<String, Object?> more = const {},
}) => utf8.encode(
  'event:board\nid:$revision\ndata:${jsonEncode({..._workflow(revision), 'stories': _stories(revision)['stories'], 'noStory': const <Object?>[], 'repositories': ?repositories, ...more})}\n\n',
);

/// The planner's event streams, one per connection the source opened, each fed by the test.
/// One `load` event as the planner sends it while it reads a board.
List<int> _load(Map<String, Object?> data) => utf8.encode('event: load\ndata: ${jsonEncode(data)}\n\n');

/// One `board` event for exactly [board].
List<int> _whole(Map<String, Object?> board) =>
    utf8.encode('event:board\nid:${board['revision']}\ndata:${jsonEncode(board)}\n\n');

/// One `change` event as the planner sends it: [delta] with its empty lists the contract requires, at [frame].
List<int> _change(int frame, String before, String revision, [Map<String, Object?> delta = const {}]) => utf8.encode(
  'event:change\nid:$revision\ndata:${jsonEncode({'frame': frame, 'after': frame - 1, 'before': before, 'revision': revision, 'stories': <Object?>[], 'removedStories': <Object?>[], 'noStory': <Object?>[], 'removedIssues': <Object?>[], ...delta})}\n\n',
);

/// A whole board at [revision] holding [stories] and [noStory].
Map<String, Object?> _boardOf(
  String revision,
  List<Map<String, dynamic>> stories,
  List<Map<String, dynamic>> noStory,
) => {
  ..._workflow(revision),
  'stories': stories,
  'noStory': noStory,
  'repositories': const ['porelo-project', 'porelo-other'],
};

/// What a snapshot shows of the board, as one comparable value.
Map<String, Object?> _shown(PlanningSnapshot snapshot) => {
  'revision': snapshot.revision,
  'faults': snapshot.faults,
  'work': [for (final rule in snapshot.work) '${rule.state}:${rule.order}'],
  'states': [for (final state in snapshot.states) state.name],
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

class _Streams {
  _Streams(this.planner, {this.first = true}) {
    planner.routes['GET /projects/demo/events'] = () {
      final stream = StreamController<List<int>>();
      opened.add(stream);
      at.add(DateTime.now());
      return _Reply.raw(
        200,
        first ? _event(planner.storiesRevision) : const [],
        headers: {'content-type': 'text/event-stream'},
        more: stream.stream,
      );
    };
  }

  final _Planner planner;
  final bool first;
  final opened = <StreamController<List<int>>>[];
  final at = <DateTime>[];

  /// Sends [revision] on the newest connection; the planner's board is at it from then on.
  void send(String revision) {
    planner.storiesRevision = revision;
    opened.last.add(_event(revision));
  }

  /// Ends the newest connection as a planner that stops would.
  Future<void> end() => opened.last.close();

  List<String?> get lastEventIds => [
    for (final call in planner.calls)
      if (call.target == '/projects/demo/events') call.lastEventId,
  ];
}

Future<void> _until(bool Function() done, [String what = 'the condition']) async {
  for (var wait = 0; wait < 200; wait++) {
    if (done()) return;
    await Future<void>.delayed(const Duration(milliseconds: 25));
  }
  fail('$what did not come within 5 s');
}

Future<PlanningRefusal> _refusal(Future<Object?> call) async {
  try {
    await call;
  } on PlanningRefusal catch (refusal) {
    return refusal;
  }
  fail('the call was not refused');
}

void main() {
  // Harm: the screen gives the planner a project it already lists, so a project the planner does not list is created.
  test('a read and a write go straight to the project with no PUT before them', () async {
    final (planner, source) = await _started();
    planner.routes['PUT /projects/demo/stories/ST1/priority'] = () => _Reply(200, {'revision': 'r2'});
    await source.planningWorkflow('demo');
    await source.setPriority('demo', 'ST1', 'High', _seen);
    expect(planner.targets, [
      'GET /projects/demo/workflow',
      'PUT /projects/demo/stories/ST1/priority',
    ], reason: 'the first call of the project is its own, nothing gives the project first');
  });

  test(
    'the plan\'s events are read page by page from a revision, and a revision no longer kept is its refusal',
    () async {
      // Harm: the events section asks the wrong path, loses the page's next revision, or shows nothing on RevisionGone.
      final (planner, source) = await _started();
      planner.routes['GET /projects/demo/plans/p1/events'] = () => _Reply(200, {
        'events': [
          {
            'revision': 4,
            'at': '2026-01-01T14:04:00Z',
            'kind': 'INPUT_CHANGED',
            'maker': {'kind': 'PERSON'},
            'reason': {'code': 'STORY_ORDER', 'text': 'The person changed the story order.'},
            'subject': 'plan',
            'change': {'storyOrder': 'ST2 ST1'},
          },
        ],
        'next': 5,
      });
      await source.readPlanEvents('demo', 'p1', since: 1);
      expect(
        planner.targets.last,
        'GET /projects/demo/plans/p1/events?since=1',
        reason: 'the planner requires a revision',
      );
      final page = await source.readPlanEvents('demo', 'p1', since: 4);
      expect(planner.targets.last, 'GET /projects/demo/plans/p1/events?since=4');
      expect(page.events.single.kind, 'INPUT_CHANGED');
      expect(page.next, 5);
      planner.routes['GET /projects/demo/plans/p1/events'] = () =>
          _Reply.problem('RevisionGone', {'oldest': 9}, 'The planner keeps the plan from revision 9.', 410);
      await expectLater(
        source.readPlanEvents('demo', 'p1', since: 1),
        throwsA(isA<PlanningRefusal>().having((r) => r.parameters['oldest'], 'oldest', 9)),
      );
    },
  );

  test('the durations are asked of the planner\'s model page by page and read by repository and size', () async {
    // Harm: the p80 marks ask a question the planner refuses, or read only a first page.
    final (planner, source) = await _started();
    var page = 0;
    planner.routes['POST /projects/demo/query'] = () => _Reply(200, {
      'columns': [
        {'name': 'repository', 'type': 'STRING', 'nullable': true},
        {'name': 'size', 'type': 'STRING', 'nullable': false},
        {'name': 'p80', 'type': 'NUMBER', 'nullable': true},
      ],
      'rows': page++ == 0
          ? [
              ['porelo', 'M', 90],
            ]
          : [
              [null, 'L', 300],
            ],
      'next': page == 1 ? 'c1' : null,
      'revision': 'r1',
      'generation': 1,
      'total': 2,
    });
    final read = await source.readDurations('demo');
    expect(read.p80('porelo', 'M'), const Duration(minutes: 90));
    expect(read.p80('porelo', 'L'), const Duration(minutes: 300));
    expect(planner.calls.where((c) => c.target.contains('/query')), hasLength(2));
    expect(planner.calls.last.body, contains('"after":"c1"'));
  });

  test('every plan of the machine is read from the planner\'s root, and an unreadable one is its BadAnswer', () async {
    // Harm: the Plans page lists what the planner did not answer, or none where the answer misses a member.
    final (planner, source) = await _started();
    planner.routes['GET /plans'] = () => _Reply(200, {
      'plans': [
        {
          'id': 'p1',
          'name': 'Round one',
          'state': 'RUNNING',
          'project': 'demo',
          'revision': 4,
          'stories': [
            {'story': 'demo#1', 'title': 'First'},
          ],
          'issues': 3,
          'built': 1,
          'started': '2026-12-17T06:00:00Z',
          'bounds': {'end': '2026-12-17T18:00:00Z', 'tokens': 1000},
          'timeUsed': 0.5,
          'tokensUsed': 250,
          'needsYou': 2,
          'lanes': [
            {'lane': 'Agent Core', 'subAgentsMost': 2},
          ],
        },
        {
          'id': 'p2',
          'state': 'DRAFT',
          'project': 'demo',
          'revision': 1,
          'stories': [
            {'issue': 'demo#7'},
          ],
          'issues': 1,
          'bounds': {'end': '2026-12-17T20:00:00Z', 'tokens': 1000},
          'needsYou': 0,
          'lanes': <Object>[],
          'checks': [
            {'code': 'NO_ESTIMATE', 'text': 'demo#7 has no estimate.'},
          ],
        },
      ],
    });
    final read = await source.readPlans();
    expect(planner.targets, ['GET /plans']);
    expect(
      [for (final plan in read.plans) (plan.id, plan.state, plan.title)],
      [('p1', 'RUNNING', 'Round one'), ('p2', 'DRAFT', 'Plan p2')],
    );
    final running = read.plans.first;
    expect(running.end, DateTime.utc(2026, 12, 17, 18));
    expect(running.tokensShare, 0.25);
    expect(running.lanes.single.subAgentsMost, 2);
    final draft = read.plans.last;
    expect([for (final check in draft.checks!) (check.code, check.text)], [('NO_ESTIMATE', 'demo#7 has no estimate.')]);
    expect(draft.built, isNull, reason: 'absent while the planner holds no board, never 0');
    final alone = draft.stories.single;
    expect((alone.story, alone.issue, alone.title), (null, 'demo#7', null));

    planner.routes['GET /plans'] = () => _Reply(200, {
      'plans': [
        {'id': 'p3', 'state': 'RUNNING', 'project': 'demo', 'revision': 1, 'built': 0},
      ],
    });
    final refusal = await _refusal(source.readPlans());
    expect(refusal.name, 'BadAnswer', reason: 'a plan without its issues is no plan to list');
  });

  // Harm: a draft change reaches another route than the planner's draft routes, or loses the revision seen.
  test('a draft is made, read, changed, released and deleted by its id over the draft routes', () async {
    final (planner, source) = await _started();
    final draft = {
      'id': 'd1',
      'revision': 1,
      'issues': [
        {'issue': 'B1', 'story': 'ST1'},
        {'issue': 'B9'},
      ],
      'checks': [
        {
          'kind': 'DEPENDENCY_OUTSIDE',
          'issue': 'B1',
          'names': 'B2',
          'settles': ['TAKE_IN', 'LEAVE_OUT'],
        },
      ],
      'plan': {'id': 'd1', 'state': 'DRAFT', 'revision': 1, 'stories': <Object>[], 'placements': <Object>[]},
    };
    planner.routes['POST /projects/demo/plans'] = () => _Reply(200, draft);
    planner.routes['GET /projects/demo/plans/d1/draft'] = () => _Reply(200, draft);
    planner.routes['PUT /projects/demo/plans/d1/draft'] = () =>
        _Reply(200, {...draft, 'revision': 2, 'checks': <Object>[]});
    planner.routes['DELETE /projects/demo/plans/d1/draft'] = () => _Reply(204);
    planner.routes['POST /projects/demo/plans/d1/release'] = () => _Reply(200, {
      'plan': {'id': 'd1', 'state': 'RUNNING', 'revision': 3, 'stories': <Object>[]},
      'orders': [
        {
          'run': 'ST1',
          'story': 'ST1',
          'issues': ['B1'],
          'offers': ['00000000-0000-4000-8000-000000000001'],
        },
        {
          'run': 'B9',
          'issues': ['B9'],
          'offers': <Object>[],
          'refused': 'IssueOfNoStory',
          'detail': 'Held.',
        },
      ],
    });

    final made = await source.createDraft('demo', const [
      PlanDraftIssue(issue: 'B1', story: 'ST1'),
      PlanDraftIssue(issue: 'B9'),
    ]);
    expect(planner.targets.last, 'POST /projects/demo/plans');
    expect(jsonDecode(planner.calls.last.body), {
      'issues': [
        {'issue': 'B1', 'story': 'ST1'},
        {'issue': 'B9'},
      ],
    });
    expect((made.id, made.checks.single.names, made.checks.single.settles.length), ('d1', 'B2', 2));
    expect((await source.readDraft('demo', 'd1')).issues.last.story, isNull, reason: 'an issue of no story');
    expect(planner.targets.last, 'GET /projects/demo/plans/d1/draft');
    final changed = await source.putDraft('demo', 'd1', const [
      PlanDraftIssue(issue: 'B1', story: 'ST1'),
      PlanDraftIssue(issue: 'B2', story: 'ST1'),
    ], 1);
    expect(planner.targets.last, 'PUT /projects/demo/plans/d1/draft');
    expect(jsonDecode(planner.calls.last.body), {
      'issues': [
        {'issue': 'B1', 'story': 'ST1'},
        {'issue': 'B2', 'story': 'ST1'},
      ],
      'seen': {'revision': 1},
    });
    expect(changed.releasable, isTrue);
    final released = await source.releasePlan('demo', 'd1', 2);
    expect(planner.targets.last, 'POST /projects/demo/plans/d1/release');
    expect(jsonDecode(planner.calls.last.body), {
      'seen': {'revision': 2},
    });
    expect([for (final order in released.refused) order.run], ['B9']);
    await source.deleteDraft('demo', 'd1', 2);
    expect(planner.targets.last, 'DELETE /projects/demo/plans/d1/draft?seen=2');
  });

  // Harm: a release refused for open checks names none of them, so the person cannot tell what to settle.
  test('a release refused as not ready names each open check', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/plans/d1/release'] = () => _Reply.problem(
      'DraftNotReady',
      {
        'project': 'demo',
        'checks': [
          {
            'kind': 'NO_ESTIMATE',
            'issue': 'B1',
            'settles': ['LEAVE_OUT'],
          },
        ],
      },
      'The draft has 1 open check; settle it before the release.',
      409,
    );
    final refusal = await _refusal(source.releasePlan('demo', 'd1', 2));
    expect(refusal.name, 'DraftNotReady');
    expect([for (final check in PlanDraftCheck.ofRefusal(refusal)) (check.issue, check.kind)], [('B1', 'NO_ESTIMATE')]);
  });

  // Harm: a check settled outside the planner, or one naming a way this screen does not know, refuses the whole
  // draft as a bad answer, so the person sees no draft at all.
  test('a check with no way, or only unknown ways, is read with no way', () {
    final draft = PlanDraft.from({
      'id': 'd1',
      'revision': 2,
      'issues': [
        {'issue': 'B1', 'story': 'ST1'},
      ],
      'checks': [
        {'kind': 'NO_PLAN_FIELD', 'issue': 'B1', 'names': 'Plan', 'settles': <Object?>[]},
        {
          'kind': 'NO_ESTIMATE',
          'issue': 'B1',
          'settles': ['SOME_LATER_WAY', 'LEAVE_OUT'],
        },
      ],
      'plan': {'id': 'd1', 'state': 'DRAFT', 'revision': 2, 'stories': <Object>[], 'placements': <Object>[]},
    });
    expect([for (final check in draft.checks) check.kind], ['NO_PLAN_FIELD', 'NO_ESTIMATE']);
    expect(draft.checks.first.settles, isEmpty, reason: 'settled outside the planner');
    expect(draft.checks.last.settles, [PlanDraftSettle.leaveOut], reason: 'the unknown way is passed over');
    expect(draft.checks.first.words, contains('no text field Plan'));
    expect(draft.releasable, isFalse);
  });

  test('a project the planner does not list is its refusal, passed on once without a retry', () async {
    final (planner, source) = await _started();
    planner.routes['GET /projects/demo/workflow'] = () =>
        _Reply.problem('NoSuchProject', {'project': 'demo'}, 'The planner does not list project demo', 404);
    final refusal = await _refusal(source.planningWorkflow('demo'));
    expect(refusal.name, 'NoSuchProject', reason: 'the planner\'s answer reaches the screen as it is');
    expect(planner.targets, ['GET /projects/demo/workflow'], reason: 'nothing tells the planner the project');
  });

  // Harm: a move of one issue proposes and starts the work of the whole story, so agents start on issues nobody moved.
  test('a proposal and an order for chosen issues name them, and a proposal for the story is kept apart', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => _Reply(200, servedProposal());
    planner.routes['POST /projects/demo/stories/ST1/work'] = () => _Reply(200, servedOrder());
    await source.proposeStoryWork('demo', 'ST1', 'Building', issues: ['PR1']);
    expect(jsonDecode(planner.calls.last.body), {
      'to': 'Building',
      'issues': ['PR1'],
    }, reason: 'the proposal names the chosen issue');
    await source.startStoryWork(
      StoryWorkRequest(
        project: 'demo',
        story: 'ST1',
        to: 'Building',
        mode: 'AGENT',
        seen: const {'ST1': servedVersion},
        subAgents: const [],
        issues: const ['PR1'],
      ),
    );
    expect((jsonDecode(planner.calls.last.body) as Map)['issues'], ['PR1'], reason: 'the order names the chosen issue');
    final before = planner.calls.length;
    await source.startStoryWork(
      StoryWorkRequest(
        project: 'demo',
        story: 'ST1',
        to: 'Building',
        mode: 'AGENT',
        seen: const {'ST1': servedVersion},
        subAgents: const [],
      ),
    );
    expect(
      planner.calls.sublist(before).map((call) => call.target),
      contains('/projects/demo/stories/ST1/proposal'),
      reason: "the story's own order is checked against its own proposal, never the chosen issue's",
    );
    expect((jsonDecode(planner.calls.last.body) as Map).containsKey('issues'), isFalse);
  });

  // Harm: a proposal is requested for another target or malformed participants silently disappear.
  test('a proposal posts only its target and refuses malformed proposals whole', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => _Reply(200, servedProposal());
    final proposal = await source.proposeStoryWork('demo', 'ST1', 'Building');
    expect(planner.targets, ['POST /projects/demo/stories/ST1/proposal']);
    expect(jsonDecode(planner.calls.last.body), {'to': 'Building'});
    expect(proposal.repositories.single.subAgents.single.isHelper, isTrue);
    for (final bad in [
      servedProposal()..remove('readingRounds'),
      servedProposal()..['repositories'] = [false],
      servedProposal()..['readingRounds'] = 11,
      servedProposal()..['modes'] = ['UNKNOWN'],
      servedProposal()
        ..['issueReadingRounds'] = [
          {'issue': 'PR9', 'rounds': 2},
        ],
    ]) {
      planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => _Reply(200, bad);
      expect((await _refusal(source.proposeStoryWork('demo', 'ST1', 'Building'))).name, 'BadAnswer');
    }
  });

  // Harm: an order accepts an altered task or starts with a rewritten prompt or scope.
  test('an order posts the exact choices and accepts only the complete matching answer', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => _Reply(200, servedProposal());
    planner.routes['POST /projects/demo/stories/ST1/work'] = () => _Reply(200, servedOrder());
    await source.proposeStoryWork('demo', 'ST1', 'Building');
    final request = servedRequest();
    final order = await source.startStoryWork(request);
    expect(jsonDecode(planner.calls.last.body), request.toMap());
    expect(planner.targets.last, 'POST /projects/demo/stories/ST1/work');
    expect(order.revision, 'r1');
    expect(order.tasks.map((task) => task.role?.name), ['author', 'author']);
    expect(order.tasks.first.prompt, (servedOrder()['tasks'] as List).first['prompt']);
    final bad = servedOrder();
    ((bad['tasks'] as List).last as Map)['model'] = 'another-model';
    planner.routes['POST /projects/demo/stories/ST1/work'] = () => _Reply(200, bad);
    expect((await _refusal(source.startStoryWork(request))).name, 'BadAnswer');
  });

  // Harm: a refresh that the planner never got, or refused, is taken for a fetch, and an old board for the current one.
  test('a refresh posts to the project and answers only a reported revision', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/refresh'] = () => _Reply(200, {'revision': 'r2'});
    expect(await source.refreshProject('demo'), 'r2', reason: 'the revision after the fetch');
    expect(planner.targets.last, 'POST /projects/demo/refresh', reason: 'the contract names this call');
    planner.routes['POST /projects/demo/refresh'] = () => _Reply(200, <String, dynamic>{'revision': null});
    expect(
      await source.refreshProject('demo'),
      isNull,
      reason: 'a read begun before the first board, answered at once',
    );
    planner.routes['POST /projects/demo/refresh'] = () => _Reply(200, <String, dynamic>{});
    expect((await _refusal(source.refreshProject('demo'))).name, 'BadAnswer', reason: 'no revision, no fetch');
    planner.routes['POST /projects/demo/refresh'] = () =>
        _Reply.problem('Unreachable', {}, 'The remote cannot be reached.', 504);
    expect((await _refusal(source.refreshProject('demo'))).name, 'Unreachable', reason: 'a refusal keeps its name');
    expect((await _refusal(source.refreshProject('../demo'))).name, 'InvalidName', reason: 'checked before it is sent');
  });

  // Harm: a move in the plan never reaches the planner, reaches it as a story where the planner orders issues, or
  // reaches it with more than the order, which would set the plan's other inputs anew.
  test('a plan\'s order patches its inputs with the issues of its groups and the revision seen alone', () async {
    final (planner, source) = await _started();
    planner.routes['PATCH /projects/demo/plans/p1/inputs'] = () =>
        _Reply(200, {'revision': 8, 'placements': <Object>[]});
    await source.orderPlan('demo', 'p1', ['ST2:BB1', 'ST1:AA1', 'porelo#9', 'ST1:AA2'], 7);
    expect(planner.targets.last, 'PATCH /projects/demo/plans/p1/inputs', reason: 'the contract names this call');
    expect(jsonDecode(planner.calls.last.body), {
      'issueOrder': ['BB1', 'AA1', 'porelo#9', 'AA2'],
      'seen': {'revision': 7},
    }, reason: 'each group\'s issue, an issue of no story as it is');
    planner.routes['PATCH /projects/demo/plans/p1/inputs'] = () =>
        _Reply.problem('PlanChanged', {}, 'The plan changed since the revision seen.', 409);
    expect(
      (await _refusal(source.orderPlan('demo', 'p1', ['ST1:AA1'], 7))).name,
      'PlanChanged',
      reason: 'keeps its name',
    );
  });

  // Harm: the screen shows an ended plan while another runs, or a plan of another project path, or takes a project
  // without a plan for one whose plan cannot be read.
  test('the plan shown is the newest running one the planner lists, read under its own path', () async {
    final (planner, source) = await _started();
    Map<String, dynamic> listed(String id, String state) => {
      'id': id,
      'state': state,
      'started': '2026-01-01T09:00:00Z',
    };
    Map<String, dynamic> plan(String id, String state) => {
      'id': id,
      'state': state,
      'revision': 3,
      'stories': <Object>[],
      'placements': <Object>[],
    };
    planner.routes['GET /projects/demo/plans'] = () => _Reply(200, {
      'plans': [listed('p1', 'RUNNING'), listed('p2', 'RUNNING'), listed('p3', 'ENDED')],
    });
    planner.routes['GET /projects/demo/plans/p2'] = () => _Reply(200, plan('p2', 'RUNNING'));
    expect((await source.readPlan('demo')).id, 'p2', reason: 'the newest of the running plans');
    expect(planner.targets.last, 'GET /projects/demo/plans/p2?placements=true', reason: 'its own path, placed');

    planner.routes['GET /projects/demo/plans'] = () => _Reply(200, {
      'plans': [listed('p1', 'ENDED'), listed('p3', 'ENDED')],
    });
    planner.routes['GET /projects/demo/plans/p3'] = () => _Reply(200, plan('p3', 'ENDED'));
    expect((await source.readPlan('demo')).id, 'p3', reason: 'while none runs, the newest');

    planner.routes['GET /projects/demo/plans'] = () => _Reply(200, {'plans': <Object>[]});
    expect((await _refusal(source.readPlan('demo'))).name, 'NoPlan', reason: 'a project without a plan');
    planner.routes['GET /projects/demo/plans'] = () => _Reply(200, {'plans': 'none'});
    expect((await _refusal(source.readPlan('demo'))).name, 'BadAnswer', reason: 'a list that cannot be read');
  });

  // Harm: Open on an older plan draws the project's newest instead of the plan the person opened.
  test('a plan named by its id is read under its own path, without the list', () async {
    final (planner, source) = await _started();
    planner.routes['GET /projects/demo/plans/p1'] = () =>
        _Reply(200, {'id': 'p1', 'state': 'ENDED', 'revision': 4, 'stories': <Object>[], 'placements': <Object>[]});
    expect((await source.readPlan('demo', plan: 'p1')).id, 'p1');
    expect(planner.targets, ['GET /projects/demo/plans/p1?placements=true'], reason: 'the list is not read');
  });

  // Harm: a running plan the person ends is never ended, or ended on a revision the person did not see.
  test('a plan is ended with the revision seen, under its own path', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/plans/p1/end'] = () =>
        _Reply(200, {'id': 'p1', 'state': 'ENDED', 'revision': 5, 'stories': <Object>[]});
    final ended = await source.endPlan('demo', 'p1', 4);
    expect(planner.targets.last, 'POST /projects/demo/plans/p1/end');
    expect(jsonDecode(planner.calls.last.body), {
      'seen': {'revision': 4},
    });
    expect((ended.id, ended.state, ended.revision), ('p1', 'ENDED', 5));
    planner.routes['POST /projects/demo/plans/p1/end'] = () =>
        _Reply.problem('NoPlan', {'project': 'demo'}, 'The plan no longer runs.', 404);
    expect((await _refusal(source.endPlan('demo', 'p1', 5))).name, 'NoPlan');
  });

  // Harm: a lane's sub-agents or the plan's bounds never reach the planner, or reach it with inputs left alone.
  test('a plan\'s inputs patch only what the person set, with the revision seen', () async {
    final (planner, source) = await _started();
    planner.routes['PATCH /projects/demo/plans/p1/inputs'] = () =>
        _Reply(200, {'revision': 8, 'placements': <Object>[]});
    await source.setPlanInputs('demo', 'p1', const PlanInputsSet(subAgents: {'Core': 2}), 7);
    expect(planner.targets.last, 'PATCH /projects/demo/plans/p1/inputs', reason: 'the plan\'s own path');
    expect(jsonDecode(planner.calls.last.body), {
      'subAgents': {'Core': 2},
      'seen': {'revision': 7},
    });
    await source.setPlanInputs('demo', 'p1', PlanInputsSet(wip: 3, end: DateTime.utc(2026, 1, 2, 6), tokens: 5), 7);
    expect(jsonDecode(planner.calls.last.body), {
      'wip': 3,
      'end': '2026-01-02T06:00:00.000Z',
      'usage': {'tokens': 5},
      'seen': {'revision': 7},
    });
  });

  // Harm: a Read anew the planner never got is taken as read, or one sent to another path reads nothing anew.
  test('a read anew posts to the item and answers the revision after it', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/items/ST1/refresh'] = () => _Reply(200, {'revision': 'r2'});
    expect(await source.refreshItem('demo', 'ST1'), 'r2', reason: 'the revision after the read');
    expect(planner.targets.last, 'POST /projects/demo/items/ST1/refresh', reason: 'the contract names this call');
    planner.routes['POST /projects/demo/items/I1/refresh'] = () =>
        _Reply.problem('NotOffered', {}, 'This store is read whole.', 501);
    expect((await _refusal(source.refreshItem('demo', 'I1'))).name, 'NotOffered', reason: 'a refusal keeps its name');
    final calls = planner.calls.length;
    expect((await _refusal(source.refreshItem('demo', '../I1'))).name, 'InvalidName', reason: 'checked before sent');
    expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
  });

  // Harm: a story's task answered for an idea reaches Start, or a refused idea is taken for an offer.
  test('a discussion posts the idea and accepts only a discussion answered without a revision', () async {
    final (planner, source) = await _started();
    final served = {
      'offer': servedOffer(9),
      'kind': 'discussion',
      'opensTerminal': true,
      'issues': <String>[],
      'agent': 'codex',
      'model': 'idea-model',
      'mode': 'AGENT',
      'prompt': 'Discuss the idea.\n',
      'readOnly': true,
      'allRepositories': true,
      'rights': ['report'],
      'readLanded': <String>[],
      'projectServices': true,
      'screenGiven': true,
    };
    Map<String, dynamic> started(Map<String, dynamic> task) => {
      'task': task,
      'start': {'offer': task['offer'], 'key': task['offer'], 'state': 'started', 'container': 'c', 'machine': 'here'},
    };
    planner.routes['POST /projects/demo/ideas/discussion'] = () => _Reply(200, started(served));
    final discussion = await source.discussIdea('demo', 'A board that\nremembers.');
    final task = discussion.task;
    expect(discussion.start.container, 'c', reason: 'the planner names the container it started');
    expect(planner.targets.last, 'POST /projects/demo/ideas/discussion', reason: 'the contract names this call');
    expect(jsonDecode(planner.calls.last.body), {'idea': 'A board that\nremembers.'}, reason: 'the idea goes as typed');
    expect([task.kind, task.role, task.repository, task.result], ['discussion', null, null, null], reason: 'as served');
    planner.routes['POST /projects/demo/ideas/discussion'] = () =>
        _Reply(200, started(servedFollowUp(1, role: 'author')));
    expect(
      (await _refusal(source.discussIdea('demo', 'An idea'))).name,
      'BadAnswer',
      reason: 'a story task is no discussion',
    );
    planner.routes['POST /projects/demo/ideas/discussion'] = () =>
        _Reply.problem('NoDiscussion', {}, 'The project has no sound work rule.', 400);
    final refusal = await _refusal(source.discussIdea('demo', 'An idea'));
    expect([refusal.name, refusal.description], ['NoDiscussion', 'The project has no sound work rule.']);
  });

  // Harm: the agent the person chose for a discussion is not sent, or a blank one is, so the planner refuses the
  // request or discusses with an agent nobody chose.
  test('a discussion sends the agent and model the person chose, trimmed, and leaves a blank one out', () async {
    final (planner, source) = await _started();
    final offer = servedOffer(9);
    planner.routes['POST /projects/demo/ideas/discussion'] = () => _Reply(200, {
      'task': {
        'offer': offer,
        'kind': 'discussion',
        'opensTerminal': true,
        'issues': <String>[],
        'agent': 'codex',
        'model': 'idea-model',
        'mode': 'AGENT',
        'prompt': 'Discuss the idea.\n',
        'readOnly': true,
        'allRepositories': true,
        'rights': ['report'],
        'readLanded': <String>[],
        'projectServices': true,
        'screenGiven': true,
      },
      'start': {'offer': offer, 'key': offer, 'state': 'starting'},
    });
    for (final (agent, model, sent) in <(String?, String?, Map<String, Object>)>[
      (null, null, {'idea': 'An idea'}),
      ('claude', null, {'idea': 'An idea', 'agent': 'claude'}),
      ('claude', 'a-model', {'idea': 'An idea', 'agent': 'claude', 'model': 'a-model'}),
      (' claude ', ' a-model ', {'idea': 'An idea', 'agent': 'claude', 'model': 'a-model'}),
      ('claude', '', {'idea': 'An idea', 'agent': 'claude'}),
      ('claude', '  ', {'idea': 'An idea', 'agent': 'claude'}),
      ('  ', null, {'idea': 'An idea'}),
    ]) {
      await source.discussIdea('demo', 'An idea', agent: agent, model: model);
      expect(jsonDecode(planner.calls.last.body), sent, reason: 'agent $agent, model $model');
    }
  });

  // Harm: default choices accept tasks that differ from the proposal the person reviewed.
  test('an order with omitted repositories still checks the proposed defaults', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => _Reply(200, servedProposal());
    planner.routes['POST /projects/demo/stories/ST1/work'] = () => _Reply(200, servedOrder());
    expect((await source.startStoryWork(servedRequest(defaults: true))).tasks, hasLength(2));
    expect(jsonDecode(planner.calls.last.body), servedRequest(defaults: true).toMap());
  });

  // Harm: a rejected proposal or order is retried or treated as tasks ready to start.
  test('proposal and order refusals retain their name and never replay the call', () async {
    final (planner, source) = await _started();
    for (final action in ['proposal', 'work']) {
      planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => _Reply(200, servedProposal());
      await source.proposeStoryWork('demo', 'ST1', 'Building');
      planner.routes['POST /projects/demo/stories/ST1/$action'] = () => _Reply.problem(
        'WorkRunning',
        {
          'tasks': ['active'],
        },
        'Work is running.',
        409,
      );
      final count = planner.calls.length;
      final refusal = await _refusal(
        action == 'proposal'
            ? source.proposeStoryWork('demo', 'ST1', 'Building')
            : source.startStoryWork(servedRequest()),
      );
      expect(refusal.name, 'WorkRunning');
      expect(refusal.parameters['tasks'], ['active']);
      expect(planner.calls, hasLength(count + 1));
    }
  });

  // Harm: losing a write's answer sends the same move to the store twice.
  test('a lost connection after a move save never replays the write', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/moves'] = () =>
        _Reply.raw(200, [123], headers: {'content-type': 'application/json', 'content-length': 100});
    expect((await _refusal(source.saveMoves('demo', const [], _seen, digest: _digest))).name, 'PlannerUnreachable');
    expect(planner.targets, ['POST /projects/demo/moves']);
  });
  // Harm: a reviewed mixed batch is saved with different destinations or a different revision.
  test('a move save sends the exact ordered batch and reads the queued answer', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/moves'] = () => _Reply(202, {
      'save': _save,
      'items': [
        {'id': 'ST1', 'state': 'QUEUED'},
        {'id': 'PR1', 'state': 'QUEUED'},
        {'id': 'PR2', 'state': 'QUEUED'},
      ],
      'stopped': [
        {
          'story': 'ST1',
          'run': 'run-1',
          'tasks': [
            {'task': 'build', 'containerId': 'box'},
          ],
        },
      ],
    });
    final saved = await source.saveMoves(
      'demo',
      const [PlanningStoryMove('ST1', 'Finished'), PlanningIssueMove('PR2', 'Backlog')],
      _seen,
      digest: _digest,
      confirm: true,
    );
    expect(planner.targets, ['POST /projects/demo/moves']);
    expect(jsonDecode(planner.calls.last.body), {
      'seen': _seen,
      'moves': [
        {'story': 'ST1', 'to': 'Finished'},
        {'issue': 'PR2', 'to': 'Backlog'},
      ],
      'digest': _digest,
      'confirm': true,
    });
    expect(planner.calls.last.host, 'localhost');
    expect(saved.save, _save);
    expect([for (final item in saved.items) item.id], ['ST1', 'PR1', 'PR2']);
    expect(
      [
        for (final run in saved.stopped)
          '${run.story} ${run.run} ${[for (final task in run.tasks) '${task.task}@${task.container}']}',
      ],
      ['ST1 run-1 [build@box]'],
      reason: 'the runs the save stopped, with the tasks the window ends',
    );
  });

  // Harm: a move confirmed over warnings other than those the planner previewed, or saved under another digest.
  test('a preview posts the batch and reads its digest, issues and warnings as the planner answers them', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/moves/preview'] = () => _Reply(200, {
      'revision': 'r1',
      'digest': _digest,
      'targets': [
        {'id': 'ST1', 'version': servedVersion},
      ],
      'issues': [
        {'id': 'F1', 'repository': 'porelo-frontend', 'from': 'Implementing', 'to': 'Review'},
      ],
      'stories': [
        {'id': 'ST1', 'from': 'Implementing', 'to': 'Review'},
      ],
      'warnings': [
        {
          'kind': 'RUNNING_WORK',
          'item': 'ST1',
          'from': 'Implementing',
          'to': 'Review',
          'run': 'run-1',
          'tasks': ['build'],
          'offers': ['o-2'],
          'issues': <Object>[],
          'skipped': <String>[],
        },
        {
          'kind': 'ISSUES_ALONG',
          'item': 'ST1',
          'from': 'Implementing',
          'to': 'Review',
          'run': null,
          'tasks': <String>[],
          'offers': <String>[],
          'issues': [
            {'id': 'F1', 'repository': 'porelo-frontend', 'from': 'Implementing', 'to': 'Review'},
          ],
          'skipped': <String>[],
        },
      ],
    });

    final preview = await source.previewMoves('demo', const [PlanningStoryMove('ST1', 'Review')]);

    expect(planner.targets, ['POST /projects/demo/moves/preview']);
    expect(jsonDecode(planner.calls.last.body), {
      'moves': [
        {'story': 'ST1', 'to': 'Review'},
      ],
    });
    expect(preview.digest, _digest);
    expect(
      [for (final issue in preview.issues) '${issue.id} ${issue.repository} ${issue.from} ${issue.to}'],
      ['F1 porelo-frontend Implementing Review'],
    );
    expect(
      [
        for (final warning in preview.warnings)
          '${warning.kind} ${warning.item} ${warning.run} ${warning.tasks} ${warning.offers} '
              '${warning.issues.map((issue) => issue.id).toList()}',
      ],
      ['RUNNING_WORK ST1 run-1 [build] [o-2] []', 'ISSUES_ALONG ST1 null [] [] [F1]'],
    );
  });

  // Harm: a preview the window cannot read lets a move go out unasked, or saves under something that is no digest.
  test('a preview without a digest, its targets with their versions or its lists is refused as a bad answer', () async {
    final (planner, source) = await _started();
    final good = {
      'revision': 'r1',
      'digest': _digest,
      'targets': [
        {'id': 'ST1', 'version': servedVersion},
      ],
      'issues': <Object>[],
      'stories': <Object>[],
      'warnings': <Object>[],
    };
    for (final answer in [
      {...good, 'digest': 'abc'},
      {...good, 'digest': _digest.toUpperCase()},
      {...good}..remove('targets'),
      {
        ...good,
        'targets': [
          {'id': 'ST1', 'version': 'r1'},
        ],
      },
      {
        ...good,
        'targets': [
          {'id': 'ST1', 'version': servedVersion},
          {'id': 'ST1', 'version': servedVersion},
        ],
      },
      {...good}..remove('issues'),
      {...good}..remove('warnings'),
      {
        ...good,
        'warnings': ['RUNNING_WORK'],
      },
    ]) {
      planner.routes['POST /projects/demo/moves/preview'] = () => _Reply(200, answer);
      expect(
        (await _refusal(source.previewMoves('demo', const [PlanningStoryMove('ST1', 'Review')]))).name,
        'BadAnswer',
        reason: '$answer',
      );
    }
    expect(planner.targets.where((target) => target == 'POST /projects/demo/moves'), isEmpty);
  });

  // Harm: an item the planner no longer knows is moved anyway, or the refusal is lost and the move shown as made.
  test('a preview answered 404 is a named refusal and sends no save', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/moves/preview'] = () =>
        _Reply.problem('NoSuchItem', {'item': 'ST9'}, 'No story ST9.', 404);

    final refusal = await _refusal(source.previewMoves('demo', const [PlanningStoryMove('ST9', 'Review')]));

    expect(refusal.name, 'NoSuchItem');
    expect(planner.targets, ['POST /projects/demo/moves/preview']);
  });

  // Harm: a new issue sent with another body than the planner reads, or a confirmation without an id, is taken as
  // written.
  test('a new issue posts exactly its members and refuses an answer without its id', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/issues'] = () => _Reply(201, {'id': 'PR3', 'revision': 'r2'});
    final added = await source.createIssue('demo', 'porelo-other', 'An idea', 'It holds.', null, _seen);
    expect(planner.targets, ['POST /projects/demo/issues']);
    expect(jsonDecode(planner.calls.last.body), {
      'repository': 'porelo-other',
      'title': 'An idea',
      'mustBeTrue': 'It holds.',
      'worker': 'AGENT',
      'seen': _seen,
    }, reason: 'no size member when none is known, and an agent works it unless a person was chosen');
    expect((added.id, added.revision), ('PR3', 'r2'));
    await source.createIssue('demo', 'porelo-other', 'An idea', 'It holds.', 'S', _seen, worker: IssueWorker.manual);
    expect(jsonDecode(planner.calls.last.body)['size'], 'S', reason: 'a known size is sent');
    expect(jsonDecode(planner.calls.last.body)['worker'], 'MANUAL', reason: 'a person chosen is sent');
    // Harm: the proposing task's name lost on the way, or an empty member the planner refuses.
    await source.createIssue('demo', 'porelo-other', 'An idea', 'It holds.', null, _seen, task: 't-7.2');
    expect(jsonDecode(planner.calls.last.body)['task'], 't-7.2', reason: 'the task that proposed it is named');
    // Harm: a warned line written unconfirmed, or a confirmation sent the person never gave.
    expect(jsonDecode(planner.calls.last.body), isNot(contains('confirm')), reason: 'unconfirmed sends no confirm');
    await source.createIssue('demo', 'porelo-other', 'An idea', 'It holds.', null, _seen, confirm: true);
    expect(jsonDecode(planner.calls.last.body)['confirm'], isTrue, reason: 'a confirmed issue says so');
    for (final answer in [
      {'revision': 'r2'},
      {'id': 'wrong', 'revision': 'r2'},
      {'id': 'PR3', 'revision': ''},
    ]) {
      planner.routes['POST /projects/demo/issues'] = () => _Reply(201, answer);
      expect((await _refusal(source.createIssue('demo', 'porelo-other', 'T', 'W', null, _seen))).name, 'BadAnswer');
    }
  });

  // Harm: a correction sent with another path or body than the planner reads is never saved, one saved without the
  // versions and the digest its preview showed writes over what the person did not see, and a preview the window
  // cannot read lets a correction go out unasked.
  test('a correction posts exactly its members, its save the versions and digest of its preview', () async {
    final (planner, source) = await _started();
    const correction = PlanningCorrection(story: 'ST1', warning: 'NoPriority', choice: 'High');
    final preview = {
      'revision': 'r1',
      'digest': _digest,
      'targets': [
        {'id': 'ST1', 'version': servedVersion},
      ],
      'story': 'ST1',
      'issue': null,
      'repository': null,
      'warning': 'NoPriority',
      'from': '',
      'to': 'High',
      'calls': <Object>[],
    };
    planner.routes['POST /projects/demo/corrections/preview'] = () => _Reply(200, preview);
    final previewed = await source.previewCorrection('demo', correction);
    expect(planner.targets, ['POST /projects/demo/corrections/preview']);
    expect(jsonDecode(planner.calls.last.body), {'story': 'ST1', 'warning': 'NoPriority', 'choice': 'High'});
    expect(previewed.targets, _seen, reason: 'the targets the save sends back');
    expect(previewed.to, 'High');

    planner.routes['POST /projects/demo/corrections'] = () => _Reply(200, {'revision': 'r2'});
    final saved = await source.saveCorrection('demo', correction, previewed.targets, digest: previewed.digest);
    expect(planner.targets.last, 'POST /projects/demo/corrections');
    expect(jsonDecode(planner.calls.last.body), {
      'story': 'ST1',
      'warning': 'NoPriority',
      'choice': 'High',
      'seen': _seen,
      'digest': _digest,
    });
    expect(saved.revision, 'r2');

    planner.routes['POST /projects/demo/corrections/preview'] = () => _Reply(200, {...preview, 'digest': 'short'});
    expect(
      (await _refusal(source.previewCorrection('demo', correction))).name,
      'BadAnswer',
      reason: 'a preview without a readable digest',
    );
    for (final (other, what) in [
      ({...preview, 'to': 'Low'}, 'another choice'),
      ({...preview, 'story': 'ST2'}, 'another story'),
      ({...preview, 'story': null, 'issue': 'ST1'}, 'an issue for a story'),
      ({...preview, 'warning': 'UnknownPriority'}, 'another warning'),
    ]) {
      planner.routes['POST /projects/demo/corrections/preview'] = () => _Reply(200, other);
      expect(
        (await _refusal(source.previewCorrection('demo', correction))).name,
        'BadAnswer',
        reason: 'a preview of $what than asked',
      );
    }
    final calls = planner.calls.length;
    expect(
      (await _refusal(
        source.previewCorrection('demo', const PlanningCorrection(story: 'ST1', warning: 'NoPriority', choice: 'Hi\n')),
      )).name,
      'InvalidName',
      reason: 'a choice that is no name is never sent',
    );
    expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
  });

  // Harm: a repository's labels written on its forge by calls the person was not shown, a repository correction
  // sent with a body the planner reads as another, or one bound to versions a repository does not have.
  test(
    'a repository correction posts no choice, saves with no versions and is previewed only with its calls',
    () async {
      final (planner, source) = await _started();
      const correction = PlanningCorrection(repository: 'porelo-host', warning: 'TopicLabels');
      final preview = {
        'revision': 'r1',
        'digest': _digest,
        'targets': <Object>[],
        'story': null,
        'issue': null,
        'repository': 'porelo-host',
        'warning': 'TopicLabels',
        'from': '',
        'to': '',
        'calls': [
          {'action': 'Delete', 'label': 'bug', 'color': null, 'description': null},
          {'action': 'Create', 'label': 'documentation', 'color': '0075ca', 'description': 'Guides'},
          {'action': 'Update', 'label': 'tests', 'color': 'fbca04', 'description': 'Tests'},
        ],
      };
      planner.routes['POST /projects/demo/corrections/preview'] = () => _Reply(200, preview);
      final previewed = await source.previewCorrection('demo', correction);
      expect(jsonDecode(planner.calls.last.body), {'repository': 'porelo-host', 'warning': 'TopicLabels'});
      expect(
        [for (final call in previewed.calls) '${call.action} ${call.label} ${call.color}'],
        ['Delete bug null', 'Create documentation 0075ca', 'Update tests fbca04'],
        reason: 'every call it would make, in its order',
      );
      expect(previewed.targets, isEmpty);

      planner.routes['POST /projects/demo/corrections'] = () => _Reply(200, {'revision': 'r2'});
      await source.saveCorrection('demo', correction, previewed.targets, digest: previewed.digest);
      expect(jsonDecode(planner.calls.last.body), {
        'repository': 'porelo-host',
        'warning': 'TopicLabels',
        'seen': <String, Object>{},
        'digest': _digest,
      }, reason: 'a repository has no item version, so it sends none');

      for (final (unreadable, why) in [
        ({...preview, 'calls': null}, 'no calls'),
        (
          {
            ...preview,
            'calls': [
              {'action': 'Rename', 'label': 'bug', 'color': null, 'description': null},
            ],
          },
          'a call of an unknown action',
        ),
        (
          {
            ...preview,
            'calls': [
              {'action': 'Create', 'label': 'docs\u202e', 'color': '0075ca', 'description': 'Guides'},
            ],
          },
          'a label that is no name',
        ),
        (
          {
            ...preview,
            'calls': [
              {'action': 'Delete', 'label': 'bug', 'color': '0075ca', 'description': null},
            ],
          },
          'a delete that writes a color',
        ),
        (
          {
            ...preview,
            'calls': [
              for (var at = 0; at <= PlanLabelCall.mostCalls; at++)
                {'action': 'Delete', 'label': 'l$at', 'color': null, 'description': null},
            ],
          },
          'more calls than any correction makes',
        ),
        ({...preview, 'repository': 'porelo-other'}, 'a preview of another repository'),
      ]) {
        planner.routes['POST /projects/demo/corrections/preview'] = () => _Reply(200, unreadable);
        expect((await _refusal(source.previewCorrection('demo', correction))).name, 'BadAnswer', reason: why);
      }

      final calls = planner.calls.length;
      expect(
        (await _refusal(
          source.previewCorrection('demo', const PlanningCorrection(repository: '/home/x:pw', warning: 'TopicLabels')),
        )).name,
        'InvalidName',
        reason: 'a repository that is no name is never sent',
      );
      expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
    },
  );

  // Harm: an issue's priority sent with another method, path or body than the planner reads is never saved.
  test('an issue priority puts exactly its members on the issue\'s fields and reads the revision', () async {
    final (planner, source) = await _started();
    planner.routes['PUT /projects/demo/issues/I1/fields'] = () => _Reply(200, {'revision': 'r2'});
    expect(await source.setIssuePriority('demo', 'I1', 'Highest', _seen), 'r2', reason: 'the revision after the save');
    expect(planner.targets.last, 'PUT /projects/demo/issues/I1/fields');
    expect(jsonDecode(planner.calls.last.body), {'priority': 'Highest', 'seen': _seen}, reason: 'only its members');
    final calls = planner.calls.length;
    expect(
      (await _refusal(source.setIssuePriority('demo', 'I1', 'Urgent', _seen))).name,
      'PriorityNotAllowed',
      reason: 'a sixth priority is never sent',
    );
    expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
  });

  // Harm: a priority sent with another method, path or body than the planner reads is never saved, and one answered
  // without a revision is taken as saved.
  test('a priority puts exactly its members on the story and reads the revision it answers', () async {
    final (planner, source) = await _started();
    planner.routes['PUT /projects/demo/stories/ST1/priority'] = () => _Reply(200, {'revision': 'r2'});
    expect(await source.setPriority('demo', 'ST1', 'Lowest', _seen), 'r2', reason: 'the revision after the save');
    expect(planner.targets, ['PUT /projects/demo/stories/ST1/priority']);
    expect(jsonDecode(planner.calls.last.body), {'priority': 'Lowest', 'seen': _seen}, reason: 'only its members');
    planner.routes['PUT /projects/demo/stories/ST1/priority'] = () => _Reply(200, {'revision': ''});
    expect(
      (await _refusal(source.setPriority('demo', 'ST1', 'Lowest', _seen))).name,
      'BadAnswer',
      reason: 'an answer without a revision is no save',
    );
    final calls = planner.calls.length;
    expect(
      (await _refusal(source.setPriority('demo', 'ST1', 'Urgent', _seen))).name,
      'PriorityNotAllowed',
      reason: 'a sixth priority is never sent',
    );
    expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
  });

  // Harm: labels written to another item than the one chosen, a story's to an issue of the same reference, or a label
  // the planner sets for no one sent at all.
  test('labels put exactly their members on the item\'s text edit, a story\'s on the story\'s', () async {
    final (planner, source) = await _started();
    planner.routes['PUT /projects/demo/issues/repo%237/text'] = () => _Reply(200, {'revision': 'r2'});
    planner.routes['PUT /projects/demo/stories/repo%237/text'] = () => _Reply(200, {'revision': 'r3'});
    expect(await source.setLabels('demo', 'repo#7', ['tests'], _seen, story: false), 'r2', reason: 'its revision');
    expect(planner.targets.last, 'PUT /projects/demo/issues/repo%237/text', reason: 'the issue\'s text edit');
    expect(jsonDecode(planner.calls.last.body), {
      'labels': ['tests'],
      'seen': _seen,
    }, reason: 'only its members');
    expect(await source.setLabels('demo', 'repo#7', const [], _seen, story: true), 'r3', reason: 'its revision');
    expect(planner.targets.last, 'PUT /projects/demo/stories/repo%237/text', reason: 'the story\'s text edit');
    expect(jsonDecode(planner.calls.last.body), {'labels': <String>[], 'seen': _seen}, reason: 'none takes all off');
    final calls = planner.calls.length;
    final refused = await _refusal(source.setLabels('demo', 'repo#7', ['tests', 'bug'], _seen, story: false));
    expect((refused.name, refused.parameters['label']), ('LabelNotAllowed', 'bug'), reason: 'refused by name');
    expect(
      (await _refusal(source.setLabels('demo', 'repo#7', ['tests', 'tests'], _seen, story: false))).name,
      'LabelNotAllowed',
      reason: 'a label twice is refused too',
    );
    expect(
      (await _refusal(source.setLabels('demo', '../x', ['tests'], _seen, story: false))).name,
      'InvalidName',
      reason: 'checked before it is sent',
    );
    expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
  });

  // Harm: a worker sent elsewhere than the planner reads it, or a refusal taken as saved, leaves an issue to the wrong
  // worker while the person believes otherwise.
  test('a worker change puts exactly its members on the issue and keeps a refusal\'s words', () async {
    final (planner, source) = await _started();
    planner.routes['PUT /projects/demo/issues/PR1/worker'] = () => _Reply(200, {'revision': 'r2'});
    final saved = await source.setWorker('demo', 'PR1', IssueWorker.manual, _seen);
    expect(planner.targets, ['PUT /projects/demo/issues/PR1/worker']);
    expect(jsonDecode(planner.calls.last.body), {'worker': 'MANUAL', 'seen': _seen}, reason: 'only its members');
    expect(saved.revision, 'r2', reason: 'the revision after the save is read');
    planner.routes['PUT /projects/demo/issues/PR1/worker'] = () => _Reply(200, {'revision': ''});
    expect(
      (await _refusal(source.setWorker('demo', 'PR1', IssueWorker.agent, _seen))).name,
      'BadAnswer',
      reason: 'an answer without a revision is no save',
    );
    planner.routes['PUT /projects/demo/issues/PR1/worker'] = () =>
        _Reply.problem('MoveNotAllowed', {'item': 'PR1'}, 'PR1 stands in Building, which only its work enters.', 422);
    final refused = await _refusal(source.setWorker('demo', 'PR1', IssueWorker.agent, _seen));
    expect(
      (refused.name, refused.description),
      ('MoveNotAllowed', 'PR1 stands in Building, which only its work enters.'),
      reason: 'the refusal keeps its name and words',
    );
    expect(
      (await _refusal(source.setWorker('demo', '../PR1', IssueWorker.agent, _seen))).name,
      'InvalidName',
      reason: 'checked before it is sent',
    );
  });

  // Harm: an uncertain or refused write is replayed and saves the same move twice.
  test('a move save is never replayed after a timeout or a refusal', () async {
    final (planner, source) = await _started(timeout: const Duration(milliseconds: 300));
    final held = Completer<_Reply>();
    addTearDown(() => held.complete(_Reply(204)));
    for (final name in ['Busy', 'PartlySaved', 'TimedOut']) {
      planner.routes['POST /projects/demo/moves'] = () => name == 'TimedOut'
          ? held.future
          : _Reply.problem(name, {'pushed': 'repo', 'failed': 'other'}, 'Save refused.', 409);
      final before = planner.calls.where((call) => call.method == 'POST').length;
      expect(
        (await _refusal(source.saveMoves('demo', const [PlanningStoryMove('ST1', 'Finished')], _seen, digest: _digest)))
            .name,
        name,
      );
      expect(planner.calls.where((call) => call.method == 'POST'), hasLength(before + 1));
    }
  });

  // Harm: a save that takes the planner longer than a read may is given up on, so the planner's own answer, a partly
  // saved move among them, never reaches the card, which then waits on the board for a save that will not show.
  test('a save is waited for past the wait of a read, and the planner\'s refusal reaches the screen', () async {
    final (planner, source) = await _started(
      timeout: const Duration(milliseconds: 200),
      writeTimeout: const Duration(seconds: 5),
    );
    planner.routes['POST /projects/demo/moves'] = () async {
      await Future<void>.delayed(const Duration(milliseconds: 600));
      return _Reply.problem('PartlySaved', {'pushed': 'repo', 'failed': 'other'}, 'Part of the save was written.', 502);
    };

    final refusal = await _refusal(
      source.saveMoves('demo', const [PlanningStoryMove('ST1', 'Finished')], _seen, digest: _digest),
    );

    expect(refusal.name, 'PartlySaved', reason: 'the planner\'s answer, not a wait that ran out');
  });

  // Harm: a large project's first read is shown as "the planner sent no board" while it is still being read.
  test('a first read that keeps telling is waited for past the time a board is waited for', () async {
    final (planner, source) = await _started(timeout: const Duration(milliseconds: 300));
    final streams = _Streams(planner, first: false);
    final watch = source.watchStories('demo') as PlanningWatch;
    final revisions = <String>[];
    Object? failed;
    final watching = watch.listen((reply) => revisions.add(reply.revision), onError: (Object e) => failed = e);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.isNotEmpty, 'the stream opened');

    for (var told = 0; told < 6; told++) {
      streams.opened.last.add(_load({'state': 'reading', 'since': '2026-11-21T15:00:00Z', 'read': told, 'total': 6}));
      await Future<void>.delayed(const Duration(milliseconds: 150));
    }
    streams.send(planner.storiesRevision);

    await _until(() => revisions.isNotEmpty, 'the first board after a read longer than the wait');
    expect(failed, isNull, reason: 'no failure while the read kept telling');
  });

  // Harm: a planner whose read stopped telling but keeps its line open holds the screen waiting for a board forever.
  test('before its first board a planner that told a read and then only keeps the line open is timed out', () async {
    final (planner, source) = await _started(timeout: const Duration(milliseconds: 300));
    final streams = _Streams(planner, first: false);
    final watch = source.watchStories('demo') as PlanningWatch;
    Object? failed;
    final watching = watch.listen((_) {}, onError: (Object e) => failed = e);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.isNotEmpty, 'the stream opened');
    streams.opened.last.add(_load({'state': 'reading', 'since': '2026-11-21T15:00:00Z', 'read': 1, 'total': 6}));

    for (var beat = 0; beat < 8 && failed == null; beat++) {
      streams.opened.last.add(utf8.encode(': keep-alive\n\n'));
      await Future<void>.delayed(const Duration(milliseconds: 100));
    }

    await _until(() => failed != null, 'the watch timed out');
    expect((failed! as PlanningRefusal).name, 'TimedOut', reason: 'a keep-alive is no board and no read');
  });

  // Harm: a read that ended without a word holds its bar, and Reload planning stays off until the window restarts.
  test('a read the planner tells no more ends after a while', () async {
    final (planner, source) = await _started(backoff: Duration.zero, loadStale: const Duration(milliseconds: 300));
    final streams = _Streams(planner);
    final watch = source.watchStories('demo') as PlanningWatch;
    final revisions = <String>[];
    final watching = watch.listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);
    await _until(() => revisions.isNotEmpty, 'the first board');

    streams.opened.last.add(_load({'state': 'reading', 'since': '2026-11-21T15:00:00Z', 'read': 100, 'total': 1384}));
    await _until(() => watch.loading.value != null, 'the read told');
    await _until(() => watch.loading.value == null, 'the untold read ended');
  });

  // Harm: an incomplete or disguised refusal is accepted as a successful save.
  test('a move save that changes nothing, or only part, is read as the planner answers it', () async {
    // Harm: a batch the planner answers with no save, every item unchanged, or a save beside unchanged items, shows
    // as not moved, though the planner took it.
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/moves'] = () => _Reply(202, {
      'items': [
        {'id': 'PR1', 'state': 'UNCHANGED'},
      ],
      'stopped': <Object>[],
    });
    final unchanged = await source.saveMoves(
      'demo',
      const [PlanningIssueMove('PR1', 'Backlog')],
      _seen,
      digest: _digest,
    );
    expect(unchanged.save, isNull);
    expect(unchanged.items.single.state, 'UNCHANGED');
    planner.routes['POST /projects/demo/moves'] = () => _Reply(202, {
      'save': _save,
      'items': [
        {'id': 'PR1', 'state': 'UNCHANGED'},
        {'id': 'PR2', 'state': 'QUEUED'},
      ],
      'stopped': <Object>[],
    });
    final mixed = await source.saveMoves(
      'demo',
      const [PlanningIssueMove('PR1', 'Backlog'), PlanningIssueMove('PR2', 'Backlog')],
      _seen,
      digest: _digest,
    );
    expect(mixed.save, _save);
    expect(mixed.items.map((item) => item.state), ['UNCHANGED', 'QUEUED']);
  });

  test('a move save refuses every malformed queued answer', () async {
    final (planner, source) = await _started();
    for (final answer in [
      {'save': _save},
      {'save': 'not-a-save', 'items': <Object>[], 'stopped': <Object>[]},
      {
        'save': _save,
        'items': [
          {'id': 'PR1', 'state': 'QUEUED'},
          3,
        ],
        'stopped': <Object>[],
      },
      {
        'save': _save,
        'items': [
          {'id': 'wrong', 'state': 'QUEUED'},
        ],
        'stopped': <Object>[],
      },
      {
        'save': _save,
        'items': [
          {'id': 'PR1', 'state': 'SAVED'},
        ],
        'stopped': <Object>[],
      },
      {..._problem('Busy', {}, 'No.', 409), 'save': _save, 'items': <Object>[], 'stopped': <Object>[]},
      // An item queued must name its save; one with no save is an answer the queue never gives.
      {
        'items': [
          {'id': 'PR1', 'state': 'QUEUED'},
        ],
        'stopped': <Object>[],
      },
      // A save that may have stopped work must say which, or the window cannot end its tasks.
      {'save': _save, 'items': <Object>[]},
      {
        'save': _save,
        'items': <Object>[],
        'stopped': [
          {
            'story': 'ST1',
            'run': 'run-1',
            'tasks': [
              {'task': 'build'},
            ],
          },
        ],
      },
    ]) {
      planner.routes['POST /projects/demo/moves'] = () => _Reply(200, answer);
      expect((await _refusal(source.saveMoves('demo', const [], _seen, digest: _digest))).name, 'BadAnswer');
    }
  });

  // Harm: a refusal loses the task identities or counts needed to explain why work was refused.
  test('a refusal retains bounded typed parameters and recognizes only bounded names', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/moves'] = () => _Reply.problem(
      'PartlySaved',
      {
        'tasks': ['one', 'two'],
        'round': 0,
        'rounds': 2147483647,
        'negative': -1,
        'large': 2147483648,
        'fraction': 1.5,
        'nested': {'x': 'y'},
        'pushed': 'repo',
        'failed': 'other',
        'longList': List.filled(500, 'task'),
      },
      'Some saves failed.',
      502,
    );
    final refusal = await _refusal(source.saveMoves('demo', const [], _seen, digest: _digest));
    expect(refusal.parameters['tasks'], ['one', 'two']);
    expect(refusal.parameters['round'], 0);
    expect(refusal.parameters['rounds'], 2147483647);
    expect(
      refusal.parameters.keys,
      isNot(anyOf(contains('negative'), contains('large'), contains('fraction'), contains('nested'))),
    );
    expect((refusal.parameters['longList'] as List).length, lessThanOrEqualTo(200));
    expect(refusal.description, 'Some saves failed.');
    for (final name in ['A', 'A' * 65, 'Bad9']) {
      planner.routes['POST /projects/demo/moves'] = () => _Reply.problem(name, {}, 'No.', 409);
      expect((await _refusal(source.saveMoves('demo', const [], _seen, digest: _digest))).name, 'Http409');
    }
  });

  // Harm: an unavailable move action disables planning reads or unrelated story work.
  test('a served NotOffered answer remains a named action refusal', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/moves'] = () => _Reply.problem('NotOffered', {}, 'Moves are unavailable.', 400);
    final refusal = await _refusal(source.saveMoves('demo', const [], _seen, digest: _digest));
    expect(refusal.name, 'NotOffered');
    expect(refusal.notOffered, isTrue);
    expect((await source.planningWorkflow('demo')).revision, 'r1');
  });

  // Harm: the screen shows a board whose workflow is not the planner's, with states, kinds or rules lost on the way,
  // or reads the stories beside the stream.
  test('the workflow read carries the planner\'s states, columns and rules and reads no stories', () async {
    final (planner, source) = await _started();

    final workflow = await source.planningWorkflow('demo');

    for (final snapshot in [workflow]) {
      expect(snapshot.revision, 'r1');
      expect(
        [for (final state in snapshot.states) '${state.name}:${state.kind}'],
        ['Backlog:WAITING', 'Building:WORKING', 'Finished:CLOSED'],
        reason: 'the states and their kinds in workflow order',
      );
      expect([for (final phase in snapshot.phases) phase.name], ['Plan', 'Build']);
      expect(snapshot.work.single.state, 'Building', reason: 'the work rules arrive');
      expect(snapshot.faults, ['a fault'], reason: 'the workflow faults arrive');
    }
    expect(planner.targets, ['GET /projects/demo/workflow'], reason: 'no stories are paged beside the stream');
  });

  // Harm: the window's count of items that ask the person stands while the planner's stream brings new boards.
  test('the stream tells each new board, so the list of projects is read again', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner);
    var moved = 0;
    source.boardsMoved.addListener(() => moved++);
    final revisions = <String>[];
    final watching = source.watchStories('demo').listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);
    await _until(() => revisions.isNotEmpty, 'the first board');
    final first = moved;

    streams.send('r2');
    await _until(() => revisions.length == 2, 'the second board');

    expect(first, 1, reason: 'the first board moved it');
    expect(moved, 2, reason: 'the next board moved it again');
  });

  // Harm: a push made elsewhere never reaches the window's board, or one board is drawn twice.
  test('the watch answers the board at once and each new revision once', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner);
    final revisions = <String>[];
    final watching = source.watchStories('demo').listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);

    await _until(() => revisions.isNotEmpty, 'the first board');
    streams
      ..send('r2')
      ..send('r2')
      ..send('r3');
    await _until(() => revisions.length >= 3, 'the later boards');
    await Future<void>.delayed(const Duration(milliseconds: 100));

    expect(revisions, ['r1', 'r2', 'r3'], reason: 'the first board, then each new revision once');
  });

  // Harm: the window's Needs you count unknown, or wrong, though the planner answered it.
  test(
    'the stream\'s board carries the board\'s open work as the planner answers it, with no read beside it',
    () async {
      final (planner, source) = await _started();
      final streams = _Streams(planner, first: false);
      final boards = <PlanningSnapshot>[];
      final watching = source.watchStories('demo').listen(boards.add);
      addTearDown(watching.cancel);
      await _until(() => streams.opened.isNotEmpty, 'the stream');

      streams.opened.last.add(
        _event(
          'r1',
          more: {
            'open': {
              'states': [
                {'name': 'Backlog', 'issues': 1},
              ],
              'blocked': 0,
              'sizes': <Object>[],
              'unsized': 1,
              'left': 1,
              'minutes': null,
              'unestimated': 1,
              'review': 4,
            },
          },
        ),
      );
      await _until(() => boards.isNotEmpty, 'the first board');

      expect(boards.single.open?.review, 4, reason: 'the board\'s review count');
      expect(boards.single.open?.left, 1, reason: 'the issues left to build');
      expect(
        planner.targets.where(
          (target) => target.startsWith('GET /projects/demo/stories') || target.startsWith('GET /projects/demo/issues'),
        ),
        isEmpty,
        reason: 'the figures come from the stream\'s frame alone',
      );
    },
  );

  // Harm: a board told locked after the vault opened, or told open while it is still locked.
  test('a change sets the vault locked or open, and one without the key keeps it', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final snapshots = <PlanningSnapshot>[];
    final watching = source.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.isNotEmpty, 'the connection');

    streams.opened.last
      ..add(
        _whole({
          ..._boardOf('r1', [_story('ST1', 'Backlog')], []),
          'vaultLocked': true,
        }),
      )
      ..add(
        _change(1, 'r1', 'r2', {
          'stories': [
            {..._story('ST1', 'Backlog'), 'title': 'Kept'},
          ],
        }),
      )
      ..add(_change(2, 'r2', 'r3', {'vaultLocked': false}));
    await _until(() => snapshots.length >= 3, 'the three boards');

    expect(snapshots.map((each) => each.vaultLocked), [true, true, false]);
  });

  // Harm: the board stays at its first state while the planner sends only the changes, or merges them wrongly.
  test('changes merged into the board give the board a whole event at the final state gives', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final snapshots = <PlanningSnapshot>[];
    final watching = source.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.isNotEmpty, 'the connection');

    final moved = {..._story('ST1', 'Building'), 'title': 'Moved'};
    final added = _story('ST3', 'Backlog');
    final reworked = {..._workflow('r7')['work'][0] as Map<String, dynamic>, 'order': 'Build again.'};
    streams.opened.last
      ..add(_whole(_boardOf('r1', [_story('ST1', 'Backlog'), _story('ST2', 'Building')], [])))
      ..add(
        _change(1, 'r1', 'r2', {
          'stories': [added],
          'storyOrder': ['ST1', 'ST2', 'ST3'],
        }),
      )
      ..add(
        _change(2, 'r2', 'r3', {
          'stories': [moved],
        }),
      )
      ..add(
        _change(3, 'r3', 'r4', {
          'removedStories': ['ST2'],
          'storyOrder': ['ST1', 'ST3'],
        }),
      )
      ..add(
        _change(4, 'r4', 'r5', {
          'noStory': [_issue('N1', 'Backlog')],
          'noStoryOrder': ['N1'],
        }),
      )
      ..add(
        _change(5, 'r5', 'r6', {
          'removedIssues': ['N1'],
          'noStoryOrder': <String>[],
        }),
      )
      ..add(
        _change(6, 'r6', 'r7', {
          'storyOrder': ['ST3', 'ST1'],
        }),
      )
      ..add(
        _change(7, 'r7', 'r7', {
          'work': [reworked],
        }),
      )
      ..add(_change(8, 'r7', 'r8', {'faults': <String>[]}));
    await _until(() => snapshots.length == 9, 'the board and its eight changes');
    expect(planner.calls.where((call) => call.target == '/projects/demo/events'), hasLength(1));

    // The same final board as one whole event, on a connection of its own.
    final (whole, wholeSource) = await _started();
    final wholeStreams = _Streams(whole, first: false);
    final wholeSnapshots = <PlanningSnapshot>[];
    final wholeWatching = wholeSource.watchStories('demo').listen(wholeSnapshots.add);
    addTearDown(wholeWatching.cancel);
    await _until(() => wholeStreams.opened.isNotEmpty, 'the second connection');
    final finalBoard = _boardOf('r8', [_story('ST3', 'Backlog'), moved], [])
      ..['work'] = [reworked]
      ..['faults'] = <String>[];
    wholeStreams.opened.last.add(_whole(finalBoard));
    await _until(() => wholeSnapshots.isNotEmpty, 'the whole board');

    expect(_shown(snapshots.last), _shown(wholeSnapshots.single));
    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r2', 'r3', 'r4', 'r5', 'r6', 'r7', 'r7', 'r8']);
    expect(snapshots[7].work.single.order, 'Build again.', reason: 'a work-only change at one revision is handed on');
    expect(snapshots.last.faults, isEmpty);
  });

  // Harm: a change that skipped a frame is applied to a board it was not taken against, and the board is wrong.
  test('a change that skips a frame is dropped and the stream reads a whole board again', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner, first: false);
    final snapshots = <PlanningSnapshot>[];
    final watching = source.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.length == 1, 'the connection');
    streams.opened.last
      ..add(_whole(_boardOf('r1', [_story('ST1', 'Backlog')], [])))
      ..add(
        _change(3, 'r1', 'r2', {
          'stories': [_story('ST9', 'Backlog')],
        }),
      );
    await _until(() => streams.opened.length == 2, 'the connection read again');
    streams.opened.last.add(_whole(_boardOf('r2', [_story('ST1', 'Building')], [])));
    await _until(() => snapshots.length == 2, 'the whole board');

    expect(snapshots.first.stories.map((story) => story.id), ['ST1']);
    expect(snapshots.last.stories.map((story) => story.id), ['ST1']);
    expect(snapshots.last.stories.single.state, 'Building');
    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r2'], reason: 'the skipping change was never shown');
  });

  // Harm: rows of one id are merged into one, kept stale or left behind, so the board shows what the planner does not.
  test('changes to an id held twice replace both rows in occurrence order and then remove both', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final snapshots = <PlanningSnapshot>[];
    final watching = source.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.isNotEmpty, 'the connection');
    Map<String, dynamic> twin(String title, String state) => {..._story('ST2', state), 'title': title};
    streams.opened.last
      ..add(_whole(_boardOf('r1', [_story('ST1', 'Backlog'), twin('First', 'Backlog'), twin('Second', 'Backlog')], [])))
      ..add(
        _change(1, 'r1', 'r2', {
          'stories': [twin('Newer first', 'Building'), twin('Newer second', 'Building')],
          'storyOrder': ['ST2', 'ST1', 'ST2'],
        }),
      )
      ..add(
        _change(2, 'r2', 'r3', {
          'removedStories': ['ST2'],
          'storyOrder': ['ST1'],
        }),
      );
    await _until(() => snapshots.length == 3, 'the board and its two changes');

    expect(snapshots[1].stories.map((story) => '${story.id}:${story.title}'), [
      'ST2:Newer first',
      'ST1:Story ST1',
      'ST2:Newer second',
    ]);
    expect(snapshots[2].stories.map((story) => story.id), ['ST1']);
  });

  // Harm: a change taken against another revision than the one held is applied because its frame fits.
  test('a change whose before is not the held revision is dropped and the stream reads a whole board again', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner, first: false);
    final snapshots = <PlanningSnapshot>[];
    final watching = source.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.length == 1, 'the connection');
    streams.opened.last
      ..add(_whole(_boardOf('r1', [_story('ST1', 'Backlog')], [])))
      ..add(
        _change(1, 'r9', 'r2', {
          'stories': [_story('ST9', 'Backlog')],
        }),
      );
    await _until(() => streams.opened.length == 2, 'the connection read again');
    streams.opened.last.add(_whole(_boardOf('r3', [_story('ST1', 'Building')], [])));
    await _until(() => snapshots.length == 2, 'the whole board');

    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r3'], reason: 'the change was never shown');
    expect(snapshots.last.stories.map((story) => story.id), ['ST1']);
  });

  // Harm: a change that comes before any board is merged into nothing, or shown as a board.
  test('a change before any board on a connection is dropped and the stream reads a whole board again', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner, first: false);
    final snapshots = <PlanningSnapshot>[];
    final watching = source.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.length == 1, 'the connection');
    streams.opened.last.add(_whole(_boardOf('r1', [_story('ST1', 'Backlog')], [])));
    await _until(() => snapshots.length == 1, 'the first board');
    await streams.end();
    await _until(() => streams.opened.length == 2, 'the second connection');
    streams.opened.last.add(
      _change(1, 'r1', 'r2', {
        'stories': [_story('ST9', 'Backlog')],
      }),
    );
    await _until(() => streams.opened.length == 3, 'the connection read again');
    streams.opened.last.add(_whole(_boardOf('r3', [_story('ST1', 'Building')], [])));
    await _until(() => snapshots.length == 2, 'the whole board');

    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r3']);
    expect(snapshots.last.stories.map((story) => story.id), ['ST1']);
  });

  // Harm: a list the planner emptied, or reasons it stopped keeping, stays on the board as it was before the change.
  test('a change that empties the states, phases and repositories and ends the reasons replaces each', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final snapshots = <PlanningSnapshot>[];
    final watching = source.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.isNotEmpty, 'the connection');

    streams.opened.last
      ..add(
        _whole({
          ..._boardOf('r1', [_story('ST1', 'Backlog')], []),
          'reasons': true,
        }),
      )
      ..add(
        _change(1, 'r1', 'r2', {
          'states': <Object?>[],
          'phases': <Object?>[],
          'repositories': <String>[],
          'reasons': false,
        }),
      );
    await _until(() => snapshots.length == 2, 'the board and its change');

    expect(snapshots.first.states, isNotEmpty, reason: 'the board held states before the change');
    expect(snapshots.first.phases, isNotEmpty, reason: 'the board held phases before the change');
    expect(snapshots.first.repositories, isNotEmpty, reason: 'the board held repositories before the change');
    expect(snapshots.first.reasons, isTrue, reason: 'the board kept reasons before the change');
    expect(snapshots.last.revision, 'r2');
    expect(snapshots.last.states, isEmpty);
    expect(snapshots.last.phases, isEmpty);
    expect(snapshots.last.repositories, isEmpty);
    expect(snapshots.last.reasons, isFalse);
    expect(planner.calls.where((call) => call.target == '/projects/demo/events'), hasLength(1));
  });

  // Harm: a merged board that keeps the change's own frame members never equals the planner's whole board, so every
  // whole board at the same revision is handed on as another board and the screen builds it again.
  test('a merged board holds no member of the change, so the same whole board is not handed on again', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final snapshots = <PlanningSnapshot>[];
    final watching = source.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.isNotEmpty, 'the connection');

    final moved = {..._story('ST1', 'Building'), 'title': 'Moved'};
    streams.opened.last
      ..add(_whole(_boardOf('r1', [_story('ST1', 'Backlog')], [])))
      ..add(
        _change(1, 'r1', 'r2', {
          'stories': [moved],
          'storyOrder': ['ST1'],
        }),
      )
      // The board the change left, as the planner sends it whole: its frames count from this board again.
      ..add(_whole(_boardOf('r2', [moved], [])))
      ..add(
        _change(1, 'r2', 'r3', {
          'stories': [_story('ST1', 'Finished')],
        }),
      );
    await _until(() => snapshots.any((snapshot) => snapshot.revision == 'r3'), 'the last change');

    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r2', 'r3'], reason: 'the whole board came once');
  });

  // Harm: a change the source cannot read is skipped or half applied, and the board shown is not the planner's.
  for (final (what, change) in [
    ('is not JSON', utf8.encode('event:change\nid:r2\ndata:{"frame": 1, "after": 0,\n\n')),
    ('gives stories that are no list', _change(1, 'r1', 'r2', {'stories': 'ST9'})),
    (
      'gives a row without an id',
      _change(1, 'r1', 'r2', {
        'stories': [
          {'title': 'No id', 'state': 'Backlog'},
        ],
      }),
    ),
    (
      'orders an id that has no row',
      _change(1, 'r1', 'r2', {
        'storyOrder': ['ST1', 'ST9'],
      }),
    ),
  ]) {
    test('a change that $what is dropped and the stream reads a whole board again', () async {
      final (planner, source) = await _started(backoff: Duration.zero);
      final streams = _Streams(planner, first: false);
      final snapshots = <PlanningSnapshot>[];
      final errors = <Object>[];
      final watching = source.watchStories('demo').listen(snapshots.add, onError: errors.add);
      addTearDown(watching.cancel);
      await _until(() => streams.opened.length == 1, 'the connection');
      streams.opened.last
        ..add(_whole(_boardOf('r1', [_story('ST1', 'Backlog')], [])))
        ..add(change);
      await _until(() => streams.opened.length == 2, 'the connection read again');
      streams.opened.last.add(_whole(_boardOf('r3', [_story('ST1', 'Building')], [])));
      await _until(() => snapshots.length == 2, 'the whole board');

      expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r3'], reason: 'the change was never shown');
      expect(errors, isEmpty, reason: 'the watch goes on');
    });
  }

  // Harm: a planner that answers every connection with a board and a change that does not follow it holds a board
  // that looks live for ever, each connection counted as a restored one.
  test('a stream that only brings changes that do not follow ends the watch within the silence bound', () async {
    final (planner, source) = await _started(
      silence: const Duration(milliseconds: 300),
      backoff: const Duration(milliseconds: 20),
      backoffMost: const Duration(milliseconds: 20),
    );
    final held = <StreamController<List<int>>>[];
    addTearDown(() {
      for (final stream in held) {
        unawaited(stream.close());
      }
    });
    planner.routes['GET /projects/demo/events'] = () {
      // Each connection brings a whole board and then a change that skips a frame, and stays open.
      final stream = StreamController<List<int>>();
      held.add(stream);
      return _Reply.raw(
        200,
        [
          ..._whole(_boardOf('r1', [_story('ST1', 'Backlog')], [])),
          ..._change(3, 'r1', 'r2'),
        ],
        headers: {'content-type': 'text/event-stream'},
        more: stream.stream,
      );
    };
    final errors = <Object>[];
    final ended = Completer<void>();
    final started = DateTime.now();
    source.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);

    await _until(() => ended.isCompleted, 'the end of the watch');

    expect(held.length, greaterThan(1), reason: 'the stream was opened again while the silence ran');
    expect((errors.single as PlanningRefusal).name, 'PlannerUnreachable');
    expect(
      DateTime.now().difference(started),
      greaterThanOrEqualTo(const Duration(milliseconds: 300)),
      reason: 'the watch lasts the silence bound before it ends',
    );
  });

  // Harm: a change that leaves a board no whole board may be ends the watch for good, or is shown as it is.
  test('a change whose merged board fails a board check is dropped and the stream reads a whole board again', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner, first: false);
    final snapshots = <PlanningSnapshot>[];
    final errors = <Object>[];
    final watching = source.watchStories('demo').listen(snapshots.add, onError: errors.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.length == 1, 'the connection');
    streams.opened.last
      ..add(_whole(_boardOf('r1', [_story('ST1', 'Backlog')], [])))
      ..add(
        _change(1, 'r1', 'r2', {
          'repositories': ['Not A Repository'],
        }),
      );
    await _until(() => streams.opened.length == 2, 'the connection read again');
    streams.opened.last.add(_whole(_boardOf('r3', [_story('ST1', 'Building')], [])));
    await _until(() => snapshots.length == 2, 'the whole board');

    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r3'], reason: 'the change was never shown');
    expect(snapshots.last.repositories, ['porelo-project', 'porelo-other']);
    expect(errors, isEmpty, reason: 'the watch goes on');
  });

  // Harm: the issues in no story are merged by another rule than the stories, so a replaced or removed one stays on
  // the held board and a later change is judged against rows the planner no longer has.
  test('the issues in no story are replaced, removed and ordered by a change as the stories are', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner, first: false);
    final snapshots = <PlanningSnapshot>[];
    final watching = source.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.length == 1, 'the connection');

    final stories = [_story('ST1', 'Backlog')];
    streams.opened.last
      ..add(_whole(_boardOf('r1', stories, [_issue('N1', 'Backlog'), _issue('N2', 'Backlog')])))
      ..add(
        _change(1, 'r1', 'r2', {
          'noStory': [_issue('N1', 'Building')],
          'removedIssues': ['N2'],
        }),
      )
      // The board the change left, whole: handed on again only when the merged rows differ from it.
      ..add(_whole(_boardOf('r2', stories, [_issue('N1', 'Building')])))
      ..add(
        _change(1, 'r2', 'r3', {
          'noStoryOrder': ['N1'],
        }),
      )
      // The removed issue has no row any more, so an order naming it does not follow.
      ..add(
        _change(2, 'r3', 'r4', {
          'noStoryOrder': ['N1', 'N2'],
        }),
      );
    await _until(() => streams.opened.length == 2, 'the connection read again');

    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r2', 'r3'], reason: 'no board came twice');
  });

  // Harm: an internally reconnecting stream leaves the board authorizing work on stale planning.
  test('reconnect notifications last until a board arrives even at the same revision', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner);
    final states = <bool>[];
    void changed() => states.add(source.isReconnecting('demo'));
    source.addListener(changed);
    addTearDown(() => source.removeListener(changed));
    final revisions = <String>[];
    final watch = source.watchStories('demo');
    expect(watch, isA<PlanningWatch>(), reason: 'the watch tells its own reconnect');
    final own = (watch as PlanningWatch).reconnecting;
    final ownStates = <bool>[];
    own.addListener(() => ownStates.add(own.value));
    final watching = watch.listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);
    await _until(() => revisions.isNotEmpty, 'the first board');
    expect(source.isReconnecting('demo'), isFalse);

    // Hold the replacement connection open without a board, including a heartbeat.
    planner.routes['GET /projects/demo/events'] = () {
      final stream = StreamController<List<int>>();
      streams.opened.add(stream);
      return _Reply.raw(
        200,
        utf8.encode(': keep-alive\n\n'),
        headers: {'content-type': 'text/event-stream'},
        more: stream.stream,
      );
    };
    await streams.end();
    await _until(() => streams.opened.length == 2, 'the replacement connection');
    expect(states, [true]);
    expect(source.isReconnecting('demo'), isTrue);
    expect(source.isReconnecting('other'), isFalse);
    streams.send('r1');
    await _until(() => revisions.length == 2, 'the restored board at the same revision');
    expect(states, [true, false]);
    expect(source.isReconnecting('demo'), isFalse);
    expect(revisions, ['r1', 'r1']);

    await streams.end();
    await _until(() => source.isReconnecting('demo'), 'a second reconnect');
    await watching.cancel();
    expect(source.isReconnecting('demo'), isFalse);
    expect(states, [true, false, true, false]);
    expect(ownStates, [true, false, true, false], reason: 'the watch tells each of its own reconnects');
  });

  // Harm: a connection that died without a word leaves the board frozen while it looks live.
  test('a stream that falls silent is opened again with the last revision', () async {
    final (planner, source) = await _started(silence: const Duration(milliseconds: 300), backoff: Duration.zero);
    final streams = _Streams(planner);
    final revisions = <String>[];
    final watching = source.watchStories('demo').listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);

    await _until(() => revisions.isNotEmpty, 'the first board');
    streams.send('r2');
    await _until(() => revisions.length == 3, 'the board restoring the second connection');
    streams.send('r3');
    await _until(() => revisions.length == 4, 'the board after the reconnect');

    expect(streams.lastEventIds, [null, 'r2'], reason: 'the reconnect names the last revision it saw');
    expect(revisions, ['r1', 'r2', 'r2', 'r3']);
  });

  // Harm: a planner that restarts or fails for a while is called in a tight loop, or the window waits for minutes.
  test(
    'a lost stream is opened again after a wait that doubles up to its bound and starts over after a board',
    () async {
      final (planner, source) = await _started(
        backoff: const Duration(milliseconds: 100),
        backoffMost: const Duration(milliseconds: 200),
      );
      final streams = _Streams(planner);
      var failures = 4;
      final events = planner.routes['GET /projects/demo/events']!;
      planner.routes['GET /projects/demo/events'] = () {
        if (streams.opened.isNotEmpty && failures > 0) {
          failures--;
          streams.at.add(DateTime.now());
          return _Reply(503, 'restarting', 'text/plain');
        }
        return events();
      };
      final revisions = <String>[];
      final watching = source.watchStories('demo').listen((reply) => revisions.add(reply.revision));
      addTearDown(watching.cancel);

      await _until(() => revisions.isNotEmpty, 'the first board');
      planner.storiesRevision = 'r2';
      await streams.end();
      await _until(() => streams.opened.length == 2, 'the stream after four failures');
      await streams.end();
      await _until(() => streams.opened.length == 3, 'the stream after the next loss');

      final gaps = [
        for (var i = 1; i < streams.at.length; i++) streams.at[i].difference(streams.at[i - 1]).inMilliseconds,
      ];
      expect(gaps, hasLength(6));
      expect(gaps[0], greaterThanOrEqualTo(90), reason: 'the first wait');
      expect(gaps[1], greaterThanOrEqualTo(190), reason: 'twice as long');
      expect(gaps.sublist(2, 5).every((gap) => gap >= 190), isTrue, reason: 'the bound holds the later waits: $gaps');
      expect(
        gaps.sublist(0, 5).fold<int>(0, (all, gap) => all + gap),
        lessThan(1500),
        reason: 'never past the bound: $gaps',
      );
      expect(gaps[5], inInclusiveRange(90, 189), reason: 'a board starts the waits over at the first wait: $gaps');
    },
  );

  // Harm: a refusal the window must show is retried for ever behind a board that looks live.
  test('a refusal or a planner gone before the first board ends the watch with its words', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/events'] = () =>
        _Reply.problem('CredentialRefused', {'repository': 'porelo-store'}, 'refused', 403);

    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect((errors.single as PlanningRefusal).name, 'CredentialRefused');

    await planner.stop();
    final refusal = await _refusal(source.watchStories('demo').first);
    expect(refusal.name, 'PlannerUnreachable', reason: 'a planner gone before any board is said at once');
  });

  // Harm: a planner gone for good leaves a board that looks live and current for ever.
  test('a lost stream not restored within the silence bound ends the watch', () async {
    final (planner, source) = await _started(
      silence: const Duration(milliseconds: 300),
      backoff: const Duration(milliseconds: 50),
      backoffMost: const Duration(milliseconds: 100),
    );
    final streams = _Streams(planner);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/events'] = () => _Reply(503, 'stopping', 'text/plain');

    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect((errors.single as PlanningRefusal).name, 'Http503', reason: 'the last failure, for the board to show');
  });

  // Harm: a redirect takes the call to a planner other than the one the window connected to.
  test('a stream answered with a redirect is not followed', () async {
    final (planner, source) = await _started();
    planner.routes['GET /projects/demo/events'] = () =>
        _Reply.raw(302, const [], headers: {'location': 'http://192.0.2.1/projects/demo/events'});

    final refusal = await _refusal(source.watchStories('demo').first);

    expect(refusal.name, 'Http302');
    expect(planner.targets.where((target) => target.contains('events')), hasLength(1));
  });

  // Harm: a window that ran for a while loses its live board on the first short drop.
  test('a connection lost long after the last loss is opened again', () async {
    final (planner, source) = await _started(silence: const Duration(milliseconds: 300), backoff: Duration.zero);
    final streams = _Streams(planner);
    final errors = <Object>[];
    source.watchStories('demo').listen((_) {}, onError: errors.add);
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    await streams.end();
    await _until(() => streams.opened.length == 2, 'the second connection');
    for (var beat = 0; beat < 5; beat++) {
      await Future<void>.delayed(const Duration(milliseconds: 100));
      streams.opened.last.add(utf8.encode(': keep-alive\n\n'));
    }
    await streams.end();

    await _until(() => streams.opened.length == 3, 'a third connection');
    expect(errors, isEmpty, reason: 'the watch goes on');
  });

  // Harm: a connection that trickles bytes without ever ending a line holds a board that looks live.
  test('a stream that sends no whole line within the silence bound is opened again', () async {
    final (planner, source) = await _started(silence: const Duration(milliseconds: 300), backoff: Duration.zero);
    final streams = _Streams(planner);
    final watching = source.watchStories('demo').listen((_) {});
    addTearDown(watching.cancel);
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    final trickle = Timer.periodic(const Duration(milliseconds: 50), (_) {
      if (streams.opened.length == 1) streams.opened.first.add(utf8.encode('x'));
    });
    addTearDown(trickle.cancel);

    await _until(() => streams.opened.length == 2, 'a second connection');
  });

  // Harm: a first read of a large board takes longer than a call may, and the window says the planner did not answer
  // while it reads, with nothing to tell how far it is.
  test('a planner that tells its read is waited for past the wait for a first board, and says how far it is', () async {
    final (planner, source) = await _started(
      timeout: const Duration(milliseconds: 200),
      silence: const Duration(seconds: 2),
      backoff: Duration.zero,
    );
    final streams = _Streams(planner, first: false);
    final watch = source.watchStories('demo') as PlanningWatch;
    final revisions = <String>[];
    final errors = <Object>[];
    final watching = watch.listen((reply) => revisions.add(reply.revision), onError: errors.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.isNotEmpty, 'the stream');

    for (var page = 1; page <= 6; page++) {
      streams.opened.last.add(
        _load({
          'state': 'reading',
          'since': '2026-11-21T15:00:00Z',
          'read': page * 100,
          'total': 1384,
          'from': 'GitHub',
          'lastRead': 'porelo-project#200',
        }),
      );
      await Future<void>.delayed(const Duration(milliseconds: 100));
    }
    final told = watch.loading.value;
    streams.send('r1');
    await _until(() => revisions.isNotEmpty, 'the board after the read');

    expect(errors, isEmpty, reason: 'a planner telling its read is not one that did not answer');
    expect(told?.read, 600);
    expect(told?.total, 1384);
    expect(told?.words, 'Loading the planning from GitHub: 600 of 1,384 entries');
    expect(told?.done, closeTo(600 / 1384, 1e-9));
    expect(watch.loading.value, isNull, reason: 'the board ends the read');
  });

  // Harm: a board read while the planner reads the board whole shows "the planner could not read the board" though
  // the read goes on and its board comes.
  test('a board read answered BoardLoading shows the read going on and answers the board once it is read', () async {
    final (planner, source) = await _started(timeout: const Duration(seconds: 5));
    final streams = _Streams(planner, first: false);
    final watch = source.watchStories('demo') as PlanningWatch;
    final errors = <Object>[];
    final watching = watch.listen((_) {}, onError: errors.add);
    addTearDown(watching.cancel);
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    var loading = true;
    planner.routes['GET /projects/demo/workflow'] = () => loading
        ? _Reply.raw(
            503,
            utf8.encode(
              jsonEncode(
                _problem(
                  'BoardLoading',
                  {'project': 'demo', 'read': 400, 'total': 2322, 'since': '2026-11-30T08:54:00Z', 'from': 'GitHub'},
                  'Loading the planning from GitHub: 400 of 2,322 entries',
                  503,
                ),
              ),
            ),
            headers: {'content-type': 'application/problem+json', 'retry-after': '1'},
          )
        : _Reply(200, _workflow(planner.workflowRevision));

    final read = source.planningWorkflow('demo');
    await _until(() => watch.loading.value != null, 'the read told from the answer');
    final told = watch.loading.value;
    loading = false;
    final board = await read;

    expect(told?.words, 'Loading the planning from GitHub: 400 of 2,322 entries');
    expect(told?.since, DateTime.utc(2026, 11, 30, 8, 54));
    expect(board.revision, 'r1', reason: 'the board once the planner holds it');
    expect(errors, isEmpty, reason: 'a board that loads is no failure');
    expect(
      planner.targets.where((target) => target == 'GET /projects/demo/workflow'),
      hasLength(greaterThan(1)),
      reason: 'asked again after the planner\'s wait',
    );
  });

  // Harm: a board read whose board was closed keeps asking the planner every second for as long as it reads.
  test('a board read answered BoardLoading stops asking once no watch of the project is open', () async {
    final (planner, source) = await _started(
      timeout: const Duration(seconds: 5),
      loadStale: const Duration(minutes: 1),
    );
    final streams = _Streams(planner, first: false);
    final watching = source.watchStories('demo').listen((_) {}, onError: (_) {});
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/workflow'] = () => _Reply.raw(
      503,
      utf8.encode(
        jsonEncode(
          _problem(
            'BoardLoading',
            {'project': 'demo', 'read': 400, 'total': 2322, 'since': '2026-11-30T08:54:00Z', 'from': 'GitHub'},
            'Loading the planning from GitHub: 400 of 2,322 entries',
            503,
          ),
        ),
      ),
      headers: {'content-type': 'application/problem+json', 'retry-after': '1'},
    );
    Object? failed;
    final read = source.planningWorkflow('demo').then<Object?>((_) => null, onError: (Object error) => failed = error);
    await _until(() => planner.targets.contains('GET /projects/demo/workflow'), 'the first ask');

    await watching.cancel();
    await read.timeout(const Duration(seconds: 3), onTimeout: () => fail('the read still asks'));
    final asks = planner.targets.where((target) => target == 'GET /projects/demo/workflow').length;
    await Future<void>.delayed(const Duration(milliseconds: 1500));

    expect(failed, isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'BoardLoading'));
    expect(
      planner.targets.where((target) => target == 'GET /projects/demo/workflow'),
      hasLength(asks),
      reason: 'no ask after the read ended',
    );
  });

  // Harm: a background read that changed nothing leaves its bar running, since no board ends it.
  test('a read the planner says is done ends its progress without a board', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner);
    final watch = source.watchStories('demo') as PlanningWatch;
    final revisions = <String>[];
    final watching = watch.listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);
    await _until(() => revisions.isNotEmpty, 'the first board');

    streams.opened.last.add(_load({'state': 'reading', 'since': '2026-11-21T15:00:00Z', 'read': 100, 'total': 1384}));
    await _until(() => watch.loading.value != null, 'the read told');
    streams.opened.last.add(_load({'state': 'done'}));
    await _until(() => watch.loading.value == null, 'the read ended');

    expect(revisions, hasLength(1), reason: 'no board came with it');
  });

  // Harm: a background read that failed drops the live board and ends the watch, or is not said at all.
  test('a read that failed after the first board is said, and the watch and its board stay', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner);
    final watch = source.watchStories('demo') as PlanningWatch;
    final revisions = <String>[];
    final errors = <Object>[];
    var done = false;
    final watching = watch.listen(
      (reply) => revisions.add(reply.revision),
      onError: errors.add,
      onDone: () => done = true,
    );
    addTearDown(watching.cancel);
    await _until(() => revisions.isNotEmpty, 'the first board');

    streams.opened.last.add(
      _load({
        'state': 'failed',
        'problem': 'Unreachable',
        'failure': 'Repository porelo-frontend could not be reached: GitHub answered 502.',
        'parameters': {'repository': 'porelo-frontend'},
      }),
    );
    await _until(() => watch.readFailed.value != null, 'the failed read told');

    expect(watch.readFailed.value!.name, 'Unreachable');
    expect(watch.readFailed.value!.parameters['repository'], 'porelo-frontend');
    expect(errors, isEmpty, reason: 'the watch is not ended');
    expect(done, isFalse);
    streams.send('r2');
    await _until(() => revisions.length == 2, 'the next board');
    expect(watch.readFailed.value, isNull, reason: 'the next board ends it');
  });

  // Harm: a read that failed at the forge leaves the window waiting, or says only that the planner did not answer.
  test('a read the planner says failed ends the watch with its words', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner, first: false);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await _until(() => streams.opened.isNotEmpty, 'the stream');

    streams.opened.last.add(_load({'state': 'failed', 'failure': 'GitHub refused the token'}));
    await ended.future.timeout(const Duration(seconds: 5));

    final refusal = errors.single as PlanningRefusal;
    expect(refusal.name, 'LoadFailed');
    expect(refusal.description, contains('GitHub refused the token'));
  });

  // Harm: a missing token found during a long first read is said only in words, and the board offers no token.
  test('a failed read the planner names is the refusal of that name, with its parameters', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner, first: false);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await _until(() => streams.opened.isNotEmpty, 'the stream');

    streams.opened.last.add(
      _load({
        'state': 'failed',
        'problem': 'NoForgeAccess',
        'parameters': {'address': 'https://github.com', 'right': 'read', 'nested': <String, Object>{}},
        'failure': 'no token for github.com',
      }),
    );
    await ended.future.timeout(const Duration(seconds: 5));

    final refusal = errors.single as PlanningRefusal;
    expect(refusal.name, 'NoForgeAccess');
    expect(refusal.parameters, {
      'address': 'https://github.com',
      'right': 'read',
      'failure': 'no token for github.com',
    });
    expect(ForgeAccessOffer.addressOf(refusal), 'https://github.com', reason: 'the board offers the token as before');
  });

  // Harm: a planner that answers the stream and ends it at once is called again for ever, the board looking live.
  test('a stream that ends before its board ends the watch, after the first board too', () async {
    final (planner, source) = await _started(backoff: Duration.zero);
    final streams = _Streams(planner);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/events'] = () =>
        _Reply.raw(200, utf8.encode(': keep-alive\n\n'), headers: {'content-type': 'text/event-stream'});

    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect((errors.single as PlanningRefusal).name, 'BadAnswer');
  });

  // Harm: a board without the project's repositories would offer a new issue only where an issue already stands.
  test('a streamed board without its repositories, or with one that is no name, ends the watch', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final watched = source.watchStories('demo').first;
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(_event('r1', repositories: null));
    expect((await _refusal(watched)).name, 'BadAnswer', reason: 'no repositories');

    final named = source.watchStories('demo').first;
    await _until(() => streams.opened.length > 1, 'the second stream');
    streams.opened.last.add(_event('r1', repositories: ['../x']));
    expect((await _refusal(named)).name, 'BadAnswer', reason: 'a repository that is no name');

    final read = source.watchStories('demo').first;
    await _until(() => streams.opened.length > 2, 'the third stream');
    streams.opened.last.add(_event('r1'));
    expect((await read).repositories, ['porelo-project', 'porelo-other'], reason: 'read in the planner\'s order');
  });

  // Harm: a board that names no issues in no story is shown as one that has none, so they vanish from the screen; one
  // naming such an issue's worker unreadably has a run take or leave it wrongly.
  test('a streamed board without its issues in no story, or with an unreadable one, ends the watch', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final watched = source.watchStories('demo').first;
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(_whole(_boardOf('r1', [_story('ST1', 'Backlog')], [])..remove('noStory')));
    expect((await _refusal(watched)).name, 'BadAnswer', reason: 'no issues in no story');

    final worked = source.watchStories('demo').first;
    await _until(() => streams.opened.length > 1, 'the second stream');
    streams.opened.last.add(
      _whole(
        _boardOf(
          'r1',
          [_story('ST1', 'Backlog')],
          [
            {..._issue('PR9', 'Backlog'), 'worker': 'ROBOT'},
          ],
        ),
      ),
    );
    expect((await _refusal(worked)).name, 'BadAnswer', reason: 'a worker the description does not name');

    final read = source.watchStories('demo').first;
    await _until(() => streams.opened.length > 2, 'the third stream');
    streams.opened.last.add(_whole(_boardOf('r1', [_story('ST1', 'Backlog')], [_issue('PR9', 'Backlog')])));
    expect((await read).noStory.map((issue) => issue.id), ['PR9'], reason: 'read with the board');
  });

  // Harm: an issue in a state outside the workflow is dropped from its story, or read in a state it does not hold.
  test('a streamed board\'s issue in a state outside the workflow is read under its story in that state', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final read = source.watchStories('demo').first;
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(
      _event(
        'r1',
        more: {
          'stories': [
            {
              ..._story('porelo-project#1', 'Backlog'),
              'issues': [_issue('porelo-project#7', 'Accepted')],
            },
          ],
        },
      ),
    );
    final issue = (await read).stories.single.issues.single;
    expect(issue.id, 'porelo-project#7');
    expect(issue.state, 'Accepted');
  });

  // Harm: a board from a planner that sends no list of the issues outside the project is not read, a story made by
  // hand is shown as an issue, or one named into another repository is shown by that name.
  test('a streamed board\'s issues outside the project are read by kind, a board without them reads none, and one '
      'named into another repository ends the watch', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    Map<String, Object?> unlisted(String id, String kind) => {
      'unlisted': [
        {
          'id': id,
          'repository': 'porelo-project',
          'title': 'Made by hand',
          'kind': kind,
          'link': 'https://github.com/porelo-ai/porelo-project/issues/9',
        },
      ],
    };
    final without = source.watchStories('demo').first;
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(_event('r1'));
    expect((await without).unlisted, isEmpty, reason: 'a board without the list reads none');

    final story = source.watchStories('demo').first;
    await _until(() => streams.opened.length > 1, 'the second stream');
    streams.opened.last.add(_event('r1', more: unlisted('porelo-project#9', 'story')));
    final read = (await story).unlisted.single;
    expect(read.id, 'porelo-project#9');
    expect(read.repository, 'porelo-project');
    expect(read.title, 'Made by hand');
    expect(read.story, isTrue, reason: 'its kind is story');
    expect(read.link, 'https://github.com/porelo-ai/porelo-project/issues/9');

    final unknown = source.watchStories('demo').first;
    await _until(() => streams.opened.length > 2, 'the third stream');
    streams.opened.last.add(_event('r1', more: unlisted('porelo-project#9', 'epic')));
    expect((await unknown).unlisted.single.story, isFalse, reason: 'a kind it does not know reads as an issue');

    final bad = source.watchStories('demo').first;
    await _until(() => streams.opened.length > 3, 'the fourth stream');
    streams.opened.last.add(_event('r1', more: unlisted('porelo-other#9', 'issue')));
    expect((await _refusal(bad)).name, 'BadAnswer');
  });

  // Harm: an issue outside the project shown twice, or shown beside the story, issue or issue outside the workflow
  // the board already holds by its id, so the person cannot tell which one they act on.
  test('a streamed board\'s issue outside the project named twice or already on the board ends the watch', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    Map<String, Object?> unlisted(String id) => {
      'id': id,
      'repository': 'porelo-project',
      'title': 'Made by hand',
      'kind': 'issue',
      'link': 'https://github.com/porelo-ai/porelo-project/issues/9',
    };
    final stories = [
      {
        ..._story('porelo-project#1', 'Backlog'),
        'issues': [_issue('porelo-project#2', 'Backlog')],
      },
    ];
    final boards = <String, Map<String, Object?>>{
      'named twice': {
        'unlisted': [unlisted('porelo-project#9'), unlisted('porelo-project#9')],
      },
      'a story': {
        'stories': stories,
        'unlisted': [unlisted('porelo-project#1')],
      },
      'an issue of a story': {
        'stories': stories,
        'unlisted': [unlisted('porelo-project#2')],
      },
    };
    final read = source.watchStories('demo').first;
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(
      _event(
        'r1',
        more: {
          'stories': stories,
          'unlisted': [unlisted('porelo-project#9')],
        },
      ),
    );
    expect((await read).unlisted.single.id, 'porelo-project#9', reason: 'an issue the board holds nowhere else');
    for (final MapEntry(key: name, value: more) in boards.entries) {
      final opened = streams.opened.length;
      final bad = source.watchStories('demo').first;
      await _until(() => streams.opened.length > opened, 'the stream for $name');
      streams.opened.last.add(_event('r1', more: more));
      expect((await _refusal(bad)).name, 'BadAnswer', reason: name);
    }
  });

  // Harm: who opened an issue offered to add never reaches the screen, or a text that is no login is shown as one.
  test('an offered issue\'s author and association are read, and one of no login\'s form ends the watch', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    Map<String, Object?> authored(String login, String association) => {
      'unlisted': [
        {
          'id': 'porelo-project#9',
          'repository': 'porelo-project',
          'title': 'Made by hand',
          'kind': 'issue',
          'link': 'https://github.com/porelo-ai/porelo-project/issues/9',
          'author': login,
          'authorAssociation': association,
        },
      ],
    };
    final read = source.watchStories('demo').first;
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(_event('r1', more: authored('a-person', 'FIRST_TIMER')));
    final issue = (await read).unlisted.single;
    expect(issue.author, 'a-person');
    expect(issue.authorAssociation, 'FIRST_TIMER');

    final bad = source.watchStories('demo').first;
    await _until(() => streams.opened.length > 1, 'the second stream');
    streams.opened.last.add(_event('r1', more: authored('a person\nOWNER', 'NONE')));
    expect((await _refusal(bad)).name, 'BadAnswer');
  });

  // Harm: an id past its bound would go back to the planner as an endless header.
  test('an event id longer than 200 characters ends the watch', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final watched = source.watchStories('demo').first;
    await _until(() => streams.opened.isNotEmpty, 'the stream');

    streams.opened.last.add(utf8.encode('id:${'r' * 201}\n'));

    expect((await _refusal(watched)).name, 'BadAnswer');
  });

  // Harm: a revision at the bound the description allows would end the live board.
  test('a revision of exactly 200 characters is followed as the board\'s id', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final watched = source.watchStories('demo').first;
    await _until(() => streams.opened.isNotEmpty, 'the stream');

    streams.send('f' * 200);

    expect((await watched).revision, 'f' * 200, reason: 'the bound is 200 characters, inclusive');
  });

  // Harm: a refusal too large to read is retried for ever instead of being said.
  test('a 503 answer past the bound ends the watch', () async {
    final (planner, source) = await _started(maxBody: 4096, backoff: Duration.zero);
    final streams = _Streams(planner);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/events'] = () => _Reply(503, 'x' * 5000, 'text/plain');

    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect((errors.single as PlanningRefusal).name, 'AnswerTooLarge');
  });

  // Harm: the window learns its planner is gone long after the bound it was promised.
  test('the wait before the last attempt never runs past the silence bound', () async {
    final (planner, source) = await _started(
      silence: const Duration(milliseconds: 300),
      backoff: const Duration(milliseconds: 250),
      backoffMost: const Duration(seconds: 2),
    );
    final streams = _Streams(planner);
    final ended = Completer<void>();
    source.watchStories('demo').listen((_) {}, onError: (_) {}, onDone: ended.complete);
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/events'] = () => _Reply(503, 'stopping', 'text/plain');

    final lost = DateTime.now();
    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect(DateTime.now().difference(lost).inMilliseconds, lessThan(600), reason: 'the 300 ms bound and one attempt');
  });

  // Harm: a large retries factor stretching the reconnect wait past the silence it waits within, so a stream lost for
  // a moment is never opened again before the board is told as gone.
  test('a stream lost under a large retries factor is opened again within the silence', () async {
    final planner = _Planner();
    await planner.start();
    addTearDown(planner.stop);
    final source = HttpPlanningSource(
      planner.open,
      silence: const Duration(milliseconds: 600),
      limits: PlanningLimits(retries: 100),
    );
    addTearDown(source.close);
    final streams = _Streams(planner);
    final ended = Completer<void>();
    source.watchStories('demo').listen((_) {}, onError: (_) {}, onDone: ended.complete);
    await _until(() => streams.opened.isNotEmpty, 'the stream');
    final again = <DateTime>[];
    planner.routes['GET /projects/demo/events'] = () {
      again.add(DateTime.now());
      return _Reply(503, 'stopping', 'text/plain');
    };

    final lost = DateTime.now();
    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect(source.backoff, const Duration(seconds: 100), reason: 'the first wait times the retries factor');
    expect(again, isNotEmpty, reason: 'the stream opened again');
    expect(
      again.first.difference(lost).inMilliseconds,
      lessThan(500),
      reason: 'the first try again well within the 600 ms silence',
    );
  });

  // Harm: the window's factors never reaching the limits of the planner's calls.
  test('the limits of the source follow their groups\' factors', () async {
    final limits = PlanningLimits(services: 2, retries: 0.5);
    final source = HttpPlanningSource(() => Completer<Socket>().future, limits: limits);
    addTearDown(source.close);

    expect(source.limits, limits, reason: 'the factors each board made from it follows');
    expect(source.timeout, const Duration(seconds: 60), reason: 'a request, times services');
    expect(source.writeTimeout, const Duration(minutes: 4), reason: 'a write, times services');
    expect(source.backoff, const Duration(milliseconds: 500), reason: 'the first wait, times retries');
    expect(source.backoffMost, const Duration(seconds: 15), reason: 'the longest wait, times retries');
    expect(source.silence, const Duration(seconds: 45), reason: 'built on the planner\'s keep-alive, fixed');
    expect(source.loadStale, const Duration(seconds: 20), reason: 'built on the planner\'s progress, fixed');
  });

  // Harm: the window's own call to the planner, an idea or a stage result, held at the default limits on a computer
  // whose factors ask for shorter ones, or longer, so the person waits past what they set or is cut off before it.
  test('the window\'s call waits for its answer as long as the services factor says', () async {
    final limits = PlanningLimits(services: 0.1);
    final planner = _Planner();
    await planner.start();
    addTearDown(planner.stop);
    final held = Completer<_Reply>();
    addTearDown(() => held.complete(_Reply(204)));
    planner.routes['POST /projects/demo/moves'] = () => held.future;

    final unanswered = await _refusal(
      callPlanner(
        'POST',
        const ['projects', 'demo', 'moves'],
        json: const {'move': 'm'},
        open: planner.open,
        timeout: limits.servicesOf(const Duration(milliseconds: 2200)),
        limits: limits,
      ),
    );
    expect(unanswered.name, 'TimedOut', reason: 'the planner took the call, then held its answer');
    expect(
      unanswered.description,
      contains('within 0.22 s'),
      reason: 'the fractional limit the request kept, so the timeout can be diagnosed',
    );
  });

  // Harm: one endless event fills the window's memory.
  test('an event past the bound ends the watch', () async {
    final (planner, source) = await _started(maxBody: 4096);
    final streams = _Streams(planner, first: false);
    final watched = source.watchStories('demo').first;
    await _until(() => streams.opened.isNotEmpty, 'the stream');

    streams.opened.last.add(utf8.encode('event:board\ndata:'));
    for (var chunk = 0; chunk < 8; chunk++) {
      streams.opened.last.add(List.filled(1024, 120));
    }

    expect((await _refusal(watched)).name, 'AnswerTooLarge');
  });

  // Harm: a board the window closed keeps a connection and calls the planner for ever.
  test('a watch cancelled closes its connection and calls no more', () async {
    // A short silence bound, so a watch left running would open the stream again within the wait below.
    final (planner, source) = await _started(silence: const Duration(milliseconds: 100), backoff: Duration.zero);
    final streams = _Streams(planner);
    final revisions = <String>[];
    final watching = source.watchStories('demo').listen((reply) => revisions.add(reply.revision));
    await _until(() => revisions.isNotEmpty, 'the first board');

    await watching.cancel();
    // The server notices a closed connection when it writes, as the planner's keep-alive does.
    streams.opened.last.add(utf8.encode(': keep-alive\n\n'));
    await _until(() => planner.connections == 0, 'the connection closed');
    final calls = planner.calls.length;
    await Future<void>.delayed(const Duration(milliseconds: 300));

    expect(planner.calls.length, calls, reason: 'no reconnect after the cancel');
    expect(streams.opened, hasLength(1));
  });

  // Harm: a write the caller was told was not sent is sent after all, once the socket the window was slow to open
  // arrives, and that socket stays open for good.
  test('a socket that opens after its call timed out gets nothing written and is destroyed', () async {
    final server = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(server.close);
    final received = <int>[];
    final ended = Completer<void>();
    server.listen((socket) {
      socket.listen(received.addAll, onDone: ended.complete, onError: (Object _) {});
    });
    final opening = Completer<Socket>();
    final source = HttpPlanningSource(() => opening.future, timeout: const Duration(milliseconds: 300));
    addTearDown(source.close);

    final refusal = await _refusal(
      source.saveMoves('demo', const [PlanningStoryMove('ST1', 'Finished')], _seen, digest: _digest),
    );
    opening.complete(await Socket.connect(server.address, server.port));
    await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the late socket stayed open'));

    expect(refusal.name, 'PlannerUnreachable', reason: 'nothing was sent as far as the caller was told');
    expect(received, isEmpty, reason: 'the late socket carried no request');
  });

  // Harm: the one call of the planning package sends a request after it said none was sent.
  test('a call of the planning package whose socket opens late gets nothing written and is destroyed', () async {
    final server = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(server.close);
    final received = <int>[];
    final ended = Completer<void>();
    server.listen((socket) {
      socket.listen(received.addAll, onDone: ended.complete, onError: (Object _) {});
    });
    final opening = Completer<Socket>();

    final refusal = await _refusal(
      callPlanner(
        'POST',
        const ['projects'],
        json: const {'name': 'x'},
        open: () => opening.future,
        timeout: const Duration(milliseconds: 300),
      ),
    );
    opening.complete(await Socket.connect(server.address, server.port));
    await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the late socket stayed open'));

    expect(refusal.name, 'PlannerUnreachable');
    expect(received, isEmpty, reason: 'the late socket carried no request');
  });

  // Harm: a watch that timed out opening its stream opens it anyway later, and holds an unread stream for good.
  test('a watch whose socket opens late after its timeout gets nothing written and the socket is destroyed', () async {
    final server = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(server.close);
    final received = <int>[];
    final ended = Completer<void>();
    server.listen((socket) {
      socket.listen(received.addAll, onDone: ended.complete, onError: (Object _) {});
    });
    final opening = Completer<Socket>();
    final source = HttpPlanningSource(() => opening.future, timeout: const Duration(milliseconds: 300));
    addTearDown(source.close);

    final refusal = await _refusal(source.watchStories('demo').first);
    opening.complete(await Socket.connect(server.address, server.port));
    await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the late socket stayed open'));

    expect(refusal.name, anyOf('PlannerUnreachable', 'TimedOut'));
    expect(received, isEmpty, reason: 'the late socket carried no request');
  });

  // Harm: a window that cannot connect at all leaves the board looking live for the whole silence bound.
  test('a watch whose stream the window cannot open at all ends at once, after a board too', () async {
    final (planner, _) = await _started();
    final streams = _Streams(planner);
    var offered = true;
    final refusing = HttpPlanningSource(() async {
      if (offered) return planner.open();
      throw const BlockRefusal('NotOffered', 'this window cannot connect', notOffered: true);
    }, backoff: Duration.zero);
    addTearDown(refusing.close);
    final revisions = <String>[];
    final errors = <Object>[];
    final ended = Completer<void>();
    refusing
        .watchStories('demo')
        .listen((reply) => revisions.add(reply.revision), onError: errors.add, onDone: ended.complete);
    await _until(() => revisions.isNotEmpty, 'the first board');
    offered = false;

    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the watch kept retrying'));

    expect((errors.single as PlanningRefusal).notOffered, isTrue, reason: 'the refusal that ended it is the window\'s');
  });

  // Harm: a source whose connection the window let go keeps its watches retrying on a closed client for the whole
  // silence bound.
  test('closing the source ends its open watches at once with the planner unreachable', () async {
    final (planner, source) = await _started();
    _Streams(planner);
    final revisions = <String>[];
    final errors = <Object>[];
    final ended = Completer<void>();
    source
        .watchStories('demo')
        .listen((reply) => revisions.add(reply.revision), onError: errors.add, onDone: ended.complete);
    await _until(() => revisions.isNotEmpty, 'the first board');

    source.close();
    await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the watch kept retrying'));

    expect((errors.single as PlanningRefusal).name, 'PlannerUnreachable');
  });

  // Harm: the one path from the screen to the planner, a Unix socket the window opens, is never driven as it is, so a
  // difference to loopback TCP breaks the person's board unseen.
  test('a board, a save and a change stream run over a real Unix socket through a connection of the window', () async {
    final folder = await Directory.systemTemp.createTemp('planner-socket-');
    addTearDown(() => folder.delete(recursive: true));
    final planner = _Planner();
    await planner.start(at: InternetAddress('${folder.path}/planner.sock', type: InternetAddressType.unix));
    addTearDown(planner.stop);
    final way = _UnixWay(planner);
    final source = HttpPlanningSource(way.open);
    addTearDown(source.close);
    final streams = _Streams(planner);
    planner.routes['POST /projects/demo/moves'] = () => _Reply(202, {
      'save': _save,
      'items': [
        {'id': 'PR1', 'state': 'QUEUED'},
      ],
      'stopped': <Object>[],
    });
    final revisions = <String>[];
    final watching = source.watchStories('demo').listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);

    await _until(() => revisions.isNotEmpty, 'the board');
    final saved = await source.saveMoves('demo', const [PlanningStoryMove('ST1', 'Finished')], _seen, digest: _digest);
    streams.send('r3');
    await _until(() => revisions.length >= 2, 'the change');

    expect(revisions, ['r1', 'r3'], reason: 'the board, then the change over the stream');
    expect(saved.save, _save, reason: 'the save was answered over the socket');
    expect(planner.calls.map((call) => call.host), everyElement('localhost'));
    expect(planner.opened, greaterThanOrEqualTo(2), reason: 'each call on a socket of its own');
  });

  // Harm: an item a tracker keeps cannot be opened, or its '#' cuts the path into a fragment the planner never sees.
  test('a story and an issue named by a tracker reference are asked by their encoded path', () async {
    final (planner, source) = await _started();
    final carried = _issue('repo#8', 'Backlog');
    planner.routes['GET /projects/demo/stories/repo%237'] = () => _Reply(200, {
      'revision': 'r1',
      'story': {
        ..._story('repo#7', 'Backlog'),
        'issues': [carried],
        'description': '',
      },
    });
    planner.routes['GET /projects/demo/issues/repo%238'] = () => _Reply(200, {
      'revision': 'r1',
      'issue': {...carried, 'text': '', 'subIssues': <String>[]},
    });

    final story = await source.getStory('demo', 'repo#7');
    final issue = await source.getIssue('demo', 'repo#8');

    expect(planner.targets, containsAll(['GET /projects/demo/stories/repo%237', 'GET /projects/demo/issues/repo%238']));
    expect(story.story?.issues.single.id, 'repo#8', reason: 'the story\'s issue under its reference');
    expect(issue.issue?.id, 'repo#8', reason: 'the issue under its reference');
    expect(
      () => source.getIssue('demo', 'repo#08'),
      throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'InvalidName')),
      reason: 'a reference with a leading zero is no id and is never sent',
    );
  });

  // Harm: an append writes a different story or drops the revision that protects its other issues.
  test('setting a story issue list sends the whole list and board revision to the encoded story path', () async {
    final (planner, source) = await _started();
    planner.routes['PUT /projects/demo/stories/repo%237/issues'] = () => _Reply(200, {'revision': 'r2'});
    expect(await source.setStoryIssues('demo', 'repo#7', ['PR1', 'B900'], _seen), 'r2');
    final call = planner.calls.last;
    expect(call.method, 'PUT');
    expect(call.target, '/projects/demo/stories/repo%237/issues');
    expect(jsonDecode(call.body), {
      'seen': _seen,
      'issues': ['PR1', 'B900'],
    });
  });

  // Harm: an add writes another issue, drops the revision that keeps a person's change since, or sends a fixed alias
  // the planner cannot add.
  test('an add of an issue made outside the project sends its reference and the revision, and no alias', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/items'] = () => _Reply(200, {'revision': 'r2'});
    expect(await source.addUnlistedIssue('demo', 'porelo-lib#7', _seen), 'r2');
    final call = planner.calls.last;
    expect(call.method, 'POST');
    expect(call.target, '/projects/demo/items');
    expect(jsonDecode(call.body), {'issue': 'porelo-lib#7', 'seen': _seen});

    final calls = planner.calls.length;
    await expectLater(source.addUnlistedIssue('demo', 'PL4', _seen), throwsA(isA<PlanningRefusal>()));
    expect(planner.calls, hasLength(calls), reason: 'an alias is refused before it is sent');
  });

  // Harm: a story, its issues or an issue reach the screen without their text, state or criteria.
  test('a story, its issues and an issue arrive as the screen\'s records', () async {
    final (_, source) = await _started();

    final story = await source.getStory('demo', 'ST1');
    final issues = await source.listStoryIssues('demo', 'ST1');
    final issue = await source.getIssue('demo', 'PR1');

    expect(story.story?.description, 'The story text.');
    expect(story.revision, 'r1');
    expect(issues.reported, isTrue, reason: 'the issue list is complete');
    expect([for (final each in issues.issues) '${each.id}:${each.state}'], ['PR1:Backlog', 'PR2:Finished']);
    expect(issue.issue?.size, 'S');
    expect(issue.whatMustBeTrue, ['It works.'], reason: 'the criteria reach the issue view');
  });

  // Harm: an answer the contract does not allow is shown as if sound.
  // Harm: a planner older than the screen leaves the person without a board.
  test('an issue answered with a worker the description does not name is refused, one without any is read', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner, first: false);
    final changes = <String, void Function(Map<String, dynamic>)>{
      'no worker': (issue) => issue.remove('worker'),
      'a null worker': (issue) => issue['worker'] = null,
      'a worker in lower case': (issue) => issue['worker'] = 'agent',
      'an unknown worker': (issue) => issue['worker'] = 'NOBODY',
      'a worker that is no text': (issue) => issue['worker'] = 1,
    };
    for (final MapEntry(key: what, value: change) in changes.entries) {
      Map<String, dynamic> changed(Map<String, dynamic> issue) {
        change(issue);
        return issue;
      }

      Map<String, dynamic> issue(String id, String state) => changed(_issue(id, state));
      final story = {
        ..._story('ST1', 'Backlog'),
        'issues': [issue('PR1', 'Backlog')],
      };
      planner.routes['GET /projects/demo/stories'] = () => _Reply(200, {
        'revision': 'r1',
        'stories': [story],
      });
      planner.routes['GET /projects/demo/stories/ST1'] = () => _Reply(200, {
        'revision': 'r1',
        'story': {...story, 'description': 'The story text.'},
      });
      planner.routes['GET /projects/demo/stories/ST1/issues'] = () => _Reply(200, {
        'revision': 'r1',
        'issues': [_issue('PR2', 'Finished'), issue('PR1', 'Backlog')],
      });
      planner.routes['GET /projects/demo/issues/PR1'] = () => _Reply(200, {
        'revision': 'r1',
        'issue': {...issue('PR1', 'Backlog'), 'text': 'The issue text.', 'subIssues': <String>[]},
      });
      planner.routes['POST /projects/demo/issues/PR1/reading'] = () => _Reply(200, {
        'revision': 'r2',
        'issue': changed(servedReadingIssue(stopped: false)),
        'work': servedContinuationWork(),
        'tasks': <Map<String, dynamic>>[],
      });
      final absent = what == 'no worker';
      final calls = <String, Future<IssueWorker?> Function()>{
        'a story': () async => (await source.getStory('demo', 'ST1')).story!.issues.single.worker,
        'a story\'s issues': () async => (await source.listStoryIssues('demo', 'ST1')).issues.last.worker,
        'an issue': () async => (await source.getIssue('demo', 'PR1')).issue!.worker,
        'an issue read for its work': () async => (await source.getPlanningIssue('demo', 'PR1')).issue.worker,
        'a reading choice': () async =>
            (await source.resolveIssueReading('demo', 'ST1', 'PR1', 2, 'REVIEW_ANYWAY', _seen)).issue!.worker,
      };
      for (final MapEntry(key: call, value: answer) in calls.entries) {
        if (absent) {
          expect(await answer(), isNull, reason: '$call answered with $what is read, its worker unknown');
        } else {
          expect((await _refusal(answer())).name, 'BadAnswer', reason: '$call answered with $what is refused');
        }
      }
      final watched = source.watchStories('demo').first;
      await _until(() => streams.opened.length == changes.keys.toList().indexOf(what) + 1, 'the stream');
      streams.opened.last.add(
        utf8.encode(
          'event:board\nid:r1\ndata:${jsonEncode({
            ..._workflow('r1'),
            'stories': [story],
            'noStory': <Object?>[],
            'repositories': ['porelo-project'],
          })}\n\n',
        ),
      );
      if (absent) {
        expect(
          (await watched).stories.single.issues.single.worker,
          isNull,
          reason: 'a streamed board with $what is read, its worker unknown',
        );
      } else {
        expect((await _refusal(watched)).name, 'BadAnswer', reason: 'a streamed board with $what ends the watch');
      }
    }
  });

  // Harm: a refusal reaches the screen without its name, so the screen cannot say what the planner said.
  test('a problem answer arrives as a refusal with its name, parameters and detail', () async {
    final (planner, source) = await _started();
    planner.routes['GET /projects/demo/stories/ST9'] = () =>
        _Reply.problem('NoSuchStory', {'story': 'ST9'}, 'The project has no such story.', 404);

    final refusal = await _refusal(source.getStory('demo', 'ST9'));

    expect(refusal.name, 'NoSuchStory');
    expect(refusal.parameters, {'story': 'ST9'});
    expect(refusal.description, 'The project has no such story.');
  });

  // Harm: an answer that is no refusal of the planner's, such as a proxy's page, is shown in full or taken as one.
  test('another failed answer is refused by its status, with a bounded excerpt of its body', () async {
    final (planner, source) = await _started();
    planner.routes['GET /projects/demo/stories/ST1'] = () => _Reply(502, 'x' * 100000, 'text/html');

    final refusal = await _refusal(source.getStory('demo', 'ST1'));

    expect(refusal.name, 'Http502');
    expect(refusal.description.length, lessThan(300), reason: 'the body is not echoed beyond a bound');
  });

  // Harm: a planner that is gone leaves the screen waiting, or fails with an error the screen cannot name.
  test('a planner that does not run is refused as unreachable', () async {
    final (planner, source) = await _started();
    await planner.stop();

    final refusal = await _refusal(source.getStory('demo', 'ST1'));

    expect(refusal.name, 'PlannerUnreachable', reason: 'apart from the planner\'s own Unreachable for a Git remote');
  });

  // Harm: a planner that never answers hangs the screen.
  test('a planner that does not answer in time is refused', () async {
    final (planner, source) = await _started(timeout: const Duration(milliseconds: 300));
    final held = Completer<_Reply>();
    addTearDown(() => held.complete(_Reply(204)));
    planner.routes['GET /projects/demo/stories/ST1'] = () => held.future;

    final refusal = await _refusal(source.getStory('demo', 'ST1'));

    expect(refusal.name, 'TimedOut');
  });

  // Harm: a save that never left the window is told as still saving, and the person leaves a lost change behind.
  test('a planner whose socket does not open in time is refused as unreachable, not as unanswered', () async {
    final source = HttpPlanningSource(() => Completer<Socket>().future, timeout: const Duration(milliseconds: 300));
    addTearDown(source.close);

    final refusal = await _refusal(
      source.saveMoves('demo', const [PlanningStoryMove('ST1', 'Finished')], _seen, digest: _digest),
    );

    expect(refusal.name, 'PlannerUnreachable', reason: 'nothing was sent, so nothing can still be saving');
  });

  // Harm: a planner the window cannot connect to is shown as a fault of the board, or without the window's words.
  test('a connect the window refuses is refused in the planner\'s names with the window\'s words', () async {
    for (final (failure, name) in const [
      (BlockConnectFailure.unreachable, 'PlannerUnreachable'),
      (BlockConnectFailure.absent, 'NoPlanner'),
      (BlockConnectFailure.refused, 'PlannerRefused'),
      (BlockConnectFailure.notProven, 'PlannerNotProven'),
    ]) {
      final source = HttpPlanningSource(
        () async => throw BlockConnectRefused(failure, failure.name, 'the window\'s own words'),
        machine: 'Build box',
      );
      addTearDown(source.close);

      final refusal = await _refusal(source.getStory('demo', 'ST1'));

      expect(refusal.name, name, reason: '$failure');
      expect(refusal.description, contains('Build box'), reason: 'the machine it was asked of');
      expect(refusal.description, contains('the window\'s own words'));
    }
    final notOffered = await _refusal(
      callPlanner('GET', const [
        'health',
      ], open: () async => throw const BlockRefusal('NotOffered', 'this window cannot connect', notOffered: true)),
    );
    expect(notOffered.name, 'PlannerUnreachable');
    expect(notOffered.notOffered, isTrue, reason: 'a window without connect, said as such');
  });

  // Harm: an endless answer fills the window's memory.
  test('an answer larger than the bound is refused', () async {
    final (_, source) = await _started(maxBody: 64);

    final refusal = await _refusal(source.planningWorkflow('demo'));

    expect(refusal.name, 'AnswerTooLarge');
  });

  // Harm: a call reaches the planner on a shared connection, through a proxy or under another host than the one the
  // planner takes, so it is refused or answered by whatever listens there.
  test('every call goes on a socket of its own from the window, to the host localhost and its path alone', () async {
    final (planner, source) = await _started();
    planner.routes['GET /projects/demo/stories/ST9'] = () =>
        _Reply.problem('NoSuchStory', {'story': 'ST9'}, 'The project has no such story.', 404);

    await source.planningWorkflow('demo');
    await _refusal(source.getStory('demo', 'ST9'));

    expect(planner.calls, isNotEmpty);
    for (final call in planner.calls) {
      expect(call.host, 'localhost', reason: 'the planner takes the host localhost alone');
      expect(call.target, startsWith('/projects/'), reason: 'a path, never an absolute address');
    }
    expect(planner.opened, planner.calls.length, reason: 'each call on a socket the window opened for it');
  });

  // Harm: no run is confused with a damaged record, or Stop clears activity before a runtime report.
  test('run reads and stop use work envelopes and empty request bodies', () async {
    final (planner, source) = await _started();
    final work = servedWork()..['tasks'] = [servedRunTask()];
    planner.routes['GET /projects/demo/stories/ST1/work'] = () => _Reply(200, {'work': null});
    expect((await source.getStoryWork('demo', 'ST1')).work, isNull);
    planner.routes['GET /projects/demo/stories/ST1/work'] = () => _Reply(200, {'work': work});
    planner.routes['POST /projects/demo/stories/ST1/work/stop'] = () => _Reply(200, {'work': work});
    final running = (await source.getStoryWork('demo', 'ST1')).work!;
    expect(running.tasks.single.atWork, isTrue);
    expect(running.tasks.single.machine, 'Machine 🚀');
    final stopped = await source.stopStoryWork('demo', 'ST1');
    expect(stopped.work!.tasks.single.atWork, isTrue);
    expect(planner.targets, [
      'GET /projects/demo/stories/ST1/work',
      'GET /projects/demo/stories/ST1/work',
      'POST /projects/demo/stories/ST1/work/stop',
    ]);
    expect(planner.calls.map((call) => call.body), everyElement(isEmpty));
  });

  // Harm: the window and the planner read a row's Start or Stop differently, so work starts over another run.
  test('a row\'s Start sends its pass-over and the run it replaces, and Stop names its run', () async {
    final (planner, source) = await _started();
    const run = '00000000-0000-4000-9000-000000000001';
    planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => _Reply(200, servedProposal());
    planner.routes['POST /projects/demo/stories/ST1/work'] = () => _Reply(200, servedOrder());
    planner.routes['POST /projects/demo/stories/ST1/work/stop'] = () => _Reply(200, {'work': servedWork()});
    await source.startStoryWork(
      StoryWorkRequest(
        project: 'demo',
        story: 'ST1',
        to: 'Building',
        mode: 'AGENT',
        seen: const {'ST1': servedVersion},
        subAgents: const [],
        replaces: run,
        passOver: const PlanningPassOver(issue: 'PR1', reason: 'STOPPED', run: run),
      ),
    );
    final order = jsonDecode(planner.calls.last.body) as Map;
    expect(order['replaces'], run, reason: 'the order names the run it replaces');
    expect(order['passOver'], {
      'issue': 'PR1',
      'reason': 'STOPPED',
      'run': run,
    }, reason: 'the order names the reason it passes over as the row showed it');
    await source.stopStoryWork('demo', 'ST1', run: run);
    expect(jsonDecode(planner.calls.last.body), {'run': run}, reason: 'the stop names the run it ends');
  });

  // Harm: a malformed work envelope is accepted as no run or as a successful cancellation.
  test('work reads and stops refuse malformed success answers', () async {
    final (planner, source) = await _started();
    for (final body in <Object?>[
      <String, dynamic>{},
      {'work': false},
      for (final field in [
        'tasks',
        'atWork',
        'repositories',
        'issues',
        'issueReadingRounds',
        'coordinator',
        'since',
        'comment',
        'readingRounds',
      ])
        {'work': servedWork()..remove(field)},
      for (final field in ['task', 'containerId', 'machine', 'atWork', 'ended'])
        {
          'work': servedWork()..['tasks'] = [servedRunTask()..remove(field)],
        },
      {
        'work': servedWork()..['tasks'] = [servedRunTask()..['task'] = '../foreign'],
      },
      {'work': <String, dynamic>{}},
      {
        'work': {
          'atWork': false,
          'tasks': [false],
        },
      },
      {'work': servedWork(), 'type': null},
      {'work': servedWork(), 'error': null},
    ]) {
      planner.routes['GET /projects/demo/stories/ST1/work'] = () => _Reply(200, body);
      planner.routes['POST /projects/demo/stories/ST1/work/stop'] = () => _Reply(200, body);
      expect((await _refusal(source.getStoryWork('demo', 'ST1'))).name, 'BadAnswer');
      expect((await _refusal(source.stopStoryWork('demo', 'ST1'))).name, 'BadAnswer');
    }
    planner.routes['GET /projects/demo/stories/ST1/work'] = () => _Reply(200, {'work': null}, 'text/plain');
    expect((await _refusal(source.getStoryWork('demo', 'ST1'))).name, 'BadAnswer');
  });

  // Harm: stopping a story with no recorded run is reported as a failed cancellation.
  test('stop accepts the planner null work answer for an unrecorded run', () async {
    final (planner, source) = await _started();
    planner.routes['POST /projects/demo/stories/ST1/work/stop'] = () => _Reply(200, {'work': null});
    expect((await source.stopStoryWork('demo', 'ST1')).work, isNull);
    expect(planner.calls.last.method, 'POST');
    expect(planner.calls.last.target, '/projects/demo/stories/ST1/work/stop');
  });

  // Harm: findings from another issue or an omitted report authorize the wrong reading decision.
  test('reading findings retain the issue round and revision and leave bad findings unknown', () async {
    final (planner, source) = await _started();
    final issue = servedReadingIssue();
    planner.routes['GET /projects/demo/issues/PR1'] = () => _Reply(200, {'revision': 'r1', 'issue': issue});
    final detail = await source.getPlanningIssue('demo', 'PR1');
    expect(
      [detail.revision, detail.issue.id, detail.issue.rounds, detail.issue.readingStopped],
      ['r1', 'PR1', 2, true],
    );
    expect(detail.findingsReported, isTrue);
    expect(detail.findings.single.severity, 'BLOCKING');
    expect(planner.calls.last.body, isEmpty);
    for (final findings in <Object?>[
      null,
      false,
      [false],
      [
        {'severity': 'BLOCKING'},
      ],
    ]) {
      planner.routes['GET /projects/demo/issues/PR1'] = () => _Reply(200, {
        'revision': 'r1',
        'issue': {...issue, 'findings': findings},
      });
      expect((await source.getPlanningIssue('demo', 'PR1')).findingsReported, isFalse);
    }
    for (final body in <Map<String, dynamic>>[
      {'revision': 'r1'},
      {
        'revision': 'r1',
        'issue': {...issue, 'id': 'PR2'},
      },
      {'issue': issue},
      {'revision': ' ', 'issue': issue},
    ]) {
      planner.routes['GET /projects/demo/issues/PR1'] = () => _Reply(200, body);
      expect((await _refusal(source.getPlanningIssue('demo', 'PR1'))).name, 'BadAnswer');
    }
  });

  // Harm: the decision sent does not name the reviewed story, issue, round, revision or rework instructions.
  test('all reading choices send the served request and return checked follow-ups', () async {
    final (planner, source) = await _started();
    for (final choice in ['REVIEW_ANYWAY', 'ONE_MORE_ROUND', 'REWORK']) {
      final tasks = [if (choice != 'REVIEW_ANYWAY') servedFollowUp(10, role: choice == 'REWORK' ? 'author' : 'reader')];
      planner.routes['POST /projects/demo/issues/PR1/reading'] = () => _Reply(200, {
        'revision': 'r2',
        'issue': servedReadingIssue(stopped: false),
        'work': servedContinuationWork(),
        'tasks': tasks,
      });
      final answer = await source.resolveIssueReading(
        'demo',
        'ST1',
        'PR1',
        2,
        choice,
        _seen,
        comment: choice == 'REWORK' ? '  Keep the key inside.\n' : null,
      );
      expect(jsonDecode(planner.calls.last.body), {
        'story': 'ST1',
        'round': 2,
        'choice': choice,
        'comment': choice == 'REWORK' ? '  Keep the key inside.\n' : '',
        'seen': _seen,
      });
      expect(planner.calls.last.target, '/projects/demo/issues/PR1/reading');
      expect(answer.tasks.length, choice == 'REVIEW_ANYWAY' ? 0 : 1);
      expect(answer.revision, 'r2');
    }
  });

  // Harm: one invalid follow-up starts alongside a valid one or a refused decision appears accepted.
  test('reading replies are refused whole before any follow-up is accepted', () async {
    final (planner, source) = await _started();
    final changes = <void Function(Map<String, dynamic>)>[
      for (final field in ['revision', 'work', 'issue', 'tasks']) (answer) => answer.remove(field),
      (answer) => answer['revision'] = ' ',
      (answer) => answer['issue'] = servedReadingIssue(stopped: false)..['id'] = 'PR2',
      (answer) => answer['issue'] = servedReadingIssue(),
      (answer) => answer['tasks'] = [false],
      (answer) => (answer['tasks'] as List).add((answer['tasks'] as List).first),
      for (final field in ['offer', 'repository', 'issues', 'role', 'prompt'])
        (answer) => ((answer['tasks'] as List).last as Map).remove(field),
      (answer) => ((answer['tasks'] as List).last as Map)['repository'] = 'foreign',
      (answer) => ((answer['tasks'] as List).last as Map)['issues'] = ['PR9'],
      (answer) => ((answer['tasks'] as List).last as Map)['role'] = 'FOREIGN',
    ];
    for (final (index, change) in changes.indexed) {
      final answer = {
        'revision': 'r2',
        'work': servedContinuationWork(),
        'issue': servedReadingIssue(stopped: false),
        'tasks': [servedFollowUp(10)],
      };
      change(answer);
      planner.routes['POST /projects/demo/issues/PR1/reading'] = () => _Reply(200, answer);
      expect(
        (await _refusal(source.resolveIssueReading('demo', 'ST1', 'PR1', 2, 'ONE_MORE_ROUND', _seen))).name,
        'BadAnswer',
        reason: 'mutation $index',
      );
    }
    planner.routes['POST /projects/demo/issues/PR1/reading'] = () => _Reply(200, {
      'revision': 'r2',
      'work': servedContinuationWork(),
      'issue': servedReadingIssue(stopped: false),
      'tasks': [servedFollowUp(10)],
    });
    expect(
      (await _refusal(source.resolveIssueReading('demo', 'ST1', 'PR1', 2, 'REVIEW_ANYWAY', _seen))).name,
      'BadAnswer',
    );
  });

  // Harm: a reading response authorizes a different worker or issue than the recorded decision.
  test('HTTP reading decisions refuse mismatched roles and decided issues', () async {
    final (planner, source) = await _started();
    for (final (choice, task) in [
      ('ONE_MORE_ROUND', servedFollowUp(10, role: 'author')),
      ('ONE_MORE_ROUND', servedFollowUp(10)..['issues'] = ['PR1.1']),
      ('REWORK', servedFollowUp(10)),
      ('REWORK', servedFollowUp(10, role: 'author')..['issues'] = ['PR1.1']),
      ('REVIEW_ANYWAY', servedFollowUp(10)),
    ]) {
      planner.routes['POST /projects/demo/issues/PR1/reading'] = () => _Reply(200, {
        'revision': 'r2',
        'work': servedContinuationWork(anotherAtWork: true),
        'issue': servedReadingIssue(stopped: false),
        'tasks': [task],
      });
      expect(
        (await _refusal(
          source.resolveIssueReading('demo', 'ST1', 'PR1', 2, choice, _seen, comment: 'Fix the finding.'),
        )).name,
        'BadAnswer',
        reason: '$choice $task',
      );
    }
  });

  // Harm: a refusal at the planner's own bounds is refused here and never reported, or one past them is sent and every
  // report of the offer answers 400.
  test('a start refusal is taken up to the planner\'s own bounds and refused one past them', () {
    const astral = '\u{1F600}';
    final taken = <String, PlanningStartRefusal>{
      'a 64-character name': PlanningStartRefusal(name: 'N' * 64),
      'a 64-character key': PlanningStartRefusal(name: 'Refused', parameters: {'k' * 64: 'v'}),
      'a 64-code-point key': PlanningStartRefusal(name: 'Refused', parameters: {astral * 64: 'v'}),
      'a 1000-code-point detail': PlanningStartRefusal(name: 'Refused', detail: astral * 1000),
      '16 parameters': PlanningStartRefusal(name: 'Refused', parameters: {for (var i = 0; i < 16; i++) 'k$i': 'v'}),
    };
    final refused = <String, PlanningStartRefusal>{
      'a 65-character name': PlanningStartRefusal(name: 'N' * 65),
      'a 65-character key': PlanningStartRefusal(name: 'Refused', parameters: {'k' * 65: 'v'}),
      'a 1001-code-point detail': PlanningStartRefusal(name: 'Refused', detail: astral * 1001),
      'a delete': const PlanningStartRefusal(name: 'Refused', detail: 'a\u007fb'),
      'a C1 control': const PlanningStartRefusal(name: 'Refused', parameters: {'k': 'a\u009fb'}),
      'a line separator': const PlanningStartRefusal(name: 'Refused', detail: 'a b'),
      'a non-ASCII letter in the name': const PlanningStartRefusal(name: 'Refusé'),
    };
    for (final MapEntry(:key, :value) in taken.entries) {
      expect(value.fitsPlanner, isTrue, reason: key);
    }
    for (final MapEntry(:key, :value) in refused.entries) {
      expect(value.fitsPlanner, isFalse, reason: key);
    }
  });

  // Harm: the refusal the planner answers an issue with is read away, so the screen cannot say why nothing ran.
  test('an issue the planner answers refused reads Porelo\'s name, parameters and words', () {
    final issue = PlanWorkIssue.from({
      'issue': 'PR1',
      'reason': 'START_REFUSED',
      'rounds': 0,
      'roundsMost': 1,
      'atWork': false,
      'needsYou': true,
      'readingStopped': false,
      'findings': <dynamic>[],
      'startRefusal': {
        'name': 'UnknownForge',
        'parameters': {'forge': 'example.org'},
        'detail': 'No forge there.',
      },
    });

    expect(issue.reason, 'START_REFUSED');
    expect(issue.startRefusal!.name, 'UnknownForge');
    expect(issue.startRefusal!.parameters, {'forge': 'example.org'});
    expect(issue.startRefusal!.detail, 'No forge there.');
    expect(PlanWorkIssue.from({'issue': 'PR1', 'reason': 'NONE'}).startRefusal, isNull);
  });

  // Harm: a committed task report is refused because its valid run and follow-up exceed 64 KiB together.
  test('reading decisions accept work answers over 64 KiB', () async {
    final (planner, source) = await _started();
    final work = servedContinuationWork();
    final rawAnswer = '${'é' * 32762}\nFindings:\n';
    (((work['tasks'] as List).single as Map)['ended'] as Map)['answer'] = rawAnswer;
    final followUp = servedFollowUp(10)..['prompt'] = 'x' * 65536;
    final answer = {
      'revision': 'r2',
      'work': work,
      'tasks': [followUp],
      'issue': servedReadingIssue(stopped: false),
    };
    expect(utf8.encode(jsonEncode(answer)).length, greaterThan(65536));
    planner.routes['GET /projects/demo/stories/ST1/work'] = () => _Reply(200, {'work': work});
    planner.routes['POST /projects/demo/issues/PR1/reading'] = () => _Reply(200, answer);
    final read = await source.getStoryWork('demo', 'ST1');
    final decision = await source.resolveIssueReading('demo', 'ST1', 'PR1', 2, 'ONE_MORE_ROUND', _seen);
    expect(decision.work!.tasks.single.ended!.answer, read.work!.tasks.single.ended!.answer);
    expect(decision.tasks.single.prompt, followUp['prompt']);
  });

  // Harm: a planner refusal on a read, stop or decision is taken as successful work.
  test('every run call preserves served refusal names and details', () async {
    final (planner, source) = await _started();
    final cases = <(String, Future<Object?> Function())>[
      ('GET /projects/demo/stories/ST1/work', () => source.getStoryWork('demo', 'ST1')),
      ('POST /projects/demo/stories/ST1/work/stop', () => source.stopStoryWork('demo', 'ST1')),
      ('GET /projects/demo/issues/PR1', () => source.getPlanningIssue('demo', 'PR1')),
      (
        'POST /projects/demo/issues/PR1/reading',
        () => source.resolveIssueReading('demo', 'ST1', 'PR1', 2, 'ONE_MORE_ROUND', _seen),
      ),
    ];
    for (final (route, call) in cases) {
      for (final (status, name) in [
        (400, 'InvalidSettings'),
        (404, 'NoSuchStory'),
        (409, 'ReadingRoundChanged'),
        (422, 'WorkNotAllowed'),
        (501, 'NotOffered'),
        (502, 'SaveRefused'),
        (503, 'RecordUnavailable'),
        (504, 'Unreachable'),
      ]) {
        planner.routes[route] = () => _Reply.problem(name, {'rounds': 2}, 'Refused detail.', status);
        final refusal = await _refusal(call());
        expect(refusal.name, name);
        expect(refusal.parameters, {'rounds': 2});
        expect(refusal.description, 'Refused detail.');
        expect(planningUnsupported(refusal), name == 'NotOffered');
      }
    }
  });

  // Harm: task-only changes at an unchanged Git revision leave the board showing obsolete activity.
  test('watch delivers changed runs at the same revision and suppresses identical repeats', () async {
    final (planner, source) = await _started();
    final streams = _Streams(planner);
    final replies = <PlanningSnapshot>[];
    final watching = source.watchStories('demo').listen(replies.add);
    addTearDown(watching.cancel);
    await _until(() => replies.length == 1, 'first board');
    final board = {
      ..._workflow('r1'),
      'stories': [
        {
          ..._story('ST1', 'Building'),
          'work': servedWork()..['tasks'] = [servedRunTask()],
        },
      ],
      'noStory': <Object?>[],
      'repositories': ['porelo-project'],
    };
    final event = utf8.encode('event:board\nid:r1\ndata:${jsonEncode(board)}\n\n');
    streams.opened.last.add(event);
    await _until(() => replies.length == 2, 'changed run at the same revision');
    expect(replies.last.stories.single.work!.tasks.single.atWork, isTrue);
    streams.opened.last.add(event);
    streams.send('r2');
    await _until(() => replies.last.revision == 'r2', 'next revision');
    expect(replies, hasLength(3));
  });

  // Harm: a compressed answer is inflated in memory far past the bound on what is received.
  test('a compressed answer is not inflated', () async {
    final (planner, source) = await _started(maxBody: 64 * 1024);
    final inflated = utf8.encode(jsonEncode({..._stories('r1'), 'padding': ' ' * (1024 * 1024)}));
    planner.routes['GET /projects/demo/stories/ST1'] = () => _Reply.raw(
      200,
      gzip.encode(inflated),
      headers: {'content-type': 'application/json', 'content-encoding': 'gzip'},
    );

    final refusal = await _refusal(source.getStory('demo', 'ST1'));

    expect(refusal.name, 'BadAnswer', reason: 'the compressed bytes are read as they are, never inflated');
  });

  // Harm: an answer refused for its size keeps its connection open, and enough of them exhaust the window's sockets.
  test('an answer refused for its announced size closes its connection', () async {
    final (planner, source) = await _started(maxBody: 64);
    planner.routes['GET /projects/demo/stories/ST1'] = () => _Reply.raw(
      200,
      const [32],
      headers: {'content-type': 'application/json', 'content-length': 1 << 26},
      more: Stream.periodic(const Duration(milliseconds: 10), (_) => List.filled(4096, 32)).take(3000),
    );

    final refusal = await _refusal(source.getStory('demo', 'ST1'));
    for (var wait = 0; wait < 40 && planner.connections > 0; wait++) {
      await Future<void>.delayed(const Duration(milliseconds: 50));
    }

    expect(refusal.name, 'AnswerTooLarge');
    expect(planner.connections, 0, reason: 'the client closed the connection of the unread answer');
  });

  // Harm: a refusal with endless parameters fills the screen and the window's memory.
  test('a refusal keeps at most 16 parameters with short names', () async {
    final (planner, source) = await _started();
    planner.routes['GET /projects/demo/stories/ST1'] = () => _Reply.problem(
      'NoSuchStory',
      {'k' * 65: 'long name', for (var each = 0; each < 40; each++) 'p$each': 'v$each'},
      'No such story.',
      404,
    );

    final refusal = await _refusal(source.getStory('demo', 'ST1'));

    expect(refusal.parameters.length, 16, reason: 'at most 16 parameters are kept');
    expect(refusal.parameters.keys.where((key) => key.length > 64), isEmpty, reason: 'no long parameter name is kept');
  });

  // Harm: an answer that is not the planner's board, or an empty one, is shown as an empty board.
  test('a read answered without a JSON object and its revision is a bad answer', () async {
    final (planner, source) = await _started();
    planner.routes['GET /projects/demo/stories/ST1'] = () => _Reply(200, {'story': _story('ST1', 'Backlog')});
    planner.routes['GET /projects/demo/stories/ST1/issues'] = () => _Reply(204);
    planner.routes['GET /projects/demo/issues/PR1'] = () => _Reply(200, '[]');

    for (final read in [
      () => source.getStory('demo', 'ST1'),
      () => source.listStoryIssues('demo', 'ST1'),
      () => source.getIssue('demo', 'PR1'),
    ]) {
      expect((await _refusal(read())).name, 'BadAnswer');
    }
  });

  // Harm: a damaged answer is reported as an unreachable planner, and the person looks for the fault in the wrong place.
  test('an answer with a malformed content type is a bad answer', () async {
    final (planner, source) = await _started();
    planner.routes['GET /projects/demo/stories/ST1'] = () =>
        _Reply.raw(200, utf8.encode('{"revision": "r1"}'), headers: {'content-type': 'application/json; charset="x'});

    final refusal = await _refusal(source.getStory('demo', 'ST1'));

    expect(refusal.name, 'BadAnswer');
  });

  // Harm: a name such as `..` becomes a path segment and reaches another resource of the planner.
  test('a project, story or issue name outside the description\'s patterns is refused before any call', () async {
    final (planner, source) = await _started();

    final refusals = [
      await _refusal(source.planningWorkflow('..')),
      await _refusal(source.getStory('demo', '..')),
      await _refusal(source.listStoryIssues('demo', '.')),
      await _refusal(source.getIssue('demo', '../x')),
      await _refusal(source.getStory('Demo', 'ST1')),
    ];

    expect([for (final refusal in refusals) refusal.name], everyElement('InvalidName'));
    expect(refusals[1].parameters, {'story': '..'}, reason: 'the refusal names what it refused');
    expect(planner.calls, isEmpty, reason: 'nothing reaches the planner');
  });

  group('a local project\'s directory', () {
    const chosen = '/home/person/planning';
    const standard = '/home/person/.local/share/porelo-planner/items/demo';

    // Harm: the person's choice of directory not kept, or kept for a write the planner checks against items seen.
    test('a directory chosen is sent with an empty seen, and the default as null, the tracker read back', () async {
      final (planner, source) = await _started();
      planner.routes['PUT /projects/demo/tracker/items'] = () =>
          _Reply(200, {'kind': 'local', 'items': chosen, 'default': standard});

      final kept = await source.setItemsDirectory('demo', chosen, const {});
      await source.setItemsDirectory('demo', null, const {});

      expect(kept, const PlanningTracker.local(chosen, standard), reason: 'the tracker the planner answered');
      final sent = [
        for (final call in planner.calls)
          if (call.target == '/projects/demo/tracker/items') '${call.method} ${call.body}',
      ];
      expect(sent, [
        'PUT ${jsonEncode({'directory': chosen, 'seen': <String, String>{}})}',
        'PUT ${jsonEncode({'directory': null, 'seen': <String, String>{}})}',
      ]);
    });

    // Harm: a path outside the planner's rule reaches it, is taken in another form, or hides what it names.
    test(
      'a directory outside the planner\'s rule is refused before anything is sent, in the planner\'s words',
      () async {
        final (planner, source) = await _started();
        final refusals = <String, String>{
          '/${'d' * 4095}': planningDirectoryTooLong,
          '/${'ä' * 2048}': planningDirectoryTooLong,
          for (final directory in [
            '',
            'planning',
            '/home/person\nplanning',
            '/a/../b',
            '/a/./b',
            '/a//b',
            '//a',
            '/a/',
            ' /a',
            '/a ',
            '/a\u00a0',
            '/a\u0085b',
            '/a\u009bb',
            '/a\u2028b',
            '/a\u202eb',
            '/a\u2067b',
            'C:/a',
            'C:\\',
            'C:\\Users\\person',
            'C:\\a\\',
            'C:\\a/b',
            '\\\\server\\share',
            '\\\\.\\pipe',
            '\\\\?\\C:\\a',
          ])
            directory: planningDirectoryNotNormal,
        };
        for (final MapEntry(key: directory, value: words) in refusals.entries) {
          final refusal = await _refusal(source.setItemsDirectory('demo', directory, const {}));
          expect(refusal.name, 'ItemsDirectoryRefused', reason: 'refused: $directory');
          expect(refusal.description, words, reason: 'the planner\'s words for $directory');
          expect(refusal.parameters, isNot(contains('directory')), reason: 'a path it cannot take is not named');
        }
        for (final directory in ['/', '/${'d' * 4094}', '/home/person/Planung ä']) {
          expect(planningDirectoryFault(directory), isNull, reason: 'taken: $directory');
        }
        expect(planner.targets.where((target) => target.contains('tracker')), isEmpty);
      },
    );

    // Harm: a long refused directory named shortened, so the person and the folder dialog are sent to another one.
    test('a refused directory is named whole, however long, and one that is no path is not named', () async {
      final (planner, source) = await _started();
      final long = '/home/person/${'d' * 2000}';
      var named = long;
      planner.routes['PUT /projects/demo/tracker/items'] = () => _Reply.problem(
        'ItemsDirectoryRefused',
        {'project': 'demo', 'directory': named},
        'The directory does not exist.',
        400,
      );

      final whole = await _refusal(source.setItemsDirectory('demo', long, const {}));
      named = 'elsewhere';
      final other = await _refusal(source.setItemsDirectory('demo', long, const {}));

      expect(whole.name, 'ItemsDirectoryRefused');
      expect(whole.parameters['directory'], long, reason: 'kept whole');
      expect(whole.description, 'The directory does not exist.', reason: 'the planner\'s words');
      expect(other.parameters, isNot(contains('directory')), reason: 'a parameter that is no path is dropped');
    });

    // Harm: a board read without knowing where it is kept, so a local project's directory cannot be shown or chosen.
    test('a workflow or a streamed board without a tracker it can name is refused as no answer', () async {
      final (planner, source) = await _started();
      for (final tracker in <Object?>[
        null,
        {'kind': 'local'},
        {'kind': 'local', 'items': 'planning', 'default': standard},
        {'kind': 'local', 'items': chosen},
        {'kind': 'local', 'items': chosen, 'default': '$standard/'},
        {'kind': 'forge'},
        {'kind': 'git'},
      ]) {
        planner.routes['GET /projects/demo/workflow'] = () =>
            _Reply(200, {..._workflow(planner.workflowRevision), 'tracker': tracker});
        expect((await _refusal(source.planningWorkflow('demo'))).name, 'BadAnswer', reason: 'workflow with $tracker');
      }
      planner.routes['GET /projects/demo/workflow'] = () => _Reply(200, {
        ..._workflow(planner.workflowRevision),
        'tracker': {'kind': 'local', 'items': chosen, 'default': standard},
      });
      expect((await source.planningWorkflow('demo')).tracker, const PlanningTracker.local(chosen, standard));
      planner.routes['GET /projects/demo/workflow'] = () => _Reply(200, {
        ..._workflow(planner.workflowRevision),
        'tracker': {'kind': 'github'},
      });
      expect((await source.planningWorkflow('demo')).tracker, const PlanningTracker.github());

      final streams = _Streams(planner, first: false);
      final watched = source.watchStories('demo').first;
      await _until(() => streams.opened.isNotEmpty, 'the stream');
      streams.opened.last.add(_event('r1', more: {'tracker': null}));
      expect((await _refusal(watched)).name, 'BadAnswer', reason: 'a streamed board without a tracker');
    });

    // Harm: a kept directory gone, told as a failed read the person cannot answer, or answered from the default.
    test('a stream whose read refuses the kept directory ends the watch with the refusal naming it', () async {
      final (planner, source) = await _started();
      final streams = _Streams(planner, first: false);
      final watched = source.watchStories('demo').first;
      await _until(() => streams.opened.isNotEmpty, 'the stream');
      streams.opened.last.add(
        _load({
          'state': 'failed',
          'problem': 'ItemsDirectoryRefused',
          'failure': 'The directory does not exist.',
          'parameters': {'project': 'demo', 'directory': chosen},
        }),
      );
      final refusal = await _refusal(watched);
      expect(refusal.name, 'ItemsDirectoryRefused');
      expect(ItemsDirectoryHeader.refusedOf(refusal), (
        directory: chosen,
        words: 'The directory does not exist.',
      ), reason: 'the planner\'s phrase, not the description built around it');
    });

    // Harm: a kept directory moved away after the first board is not told with its directory, or a parameter the
    // planner streamed outside the rule or past its bound reaches the screen.
    test('a read refused after the first board is told with its directory in the rule and bounded words', () async {
      final (planner, source) = await _started(backoff: Duration.zero);
      final streams = _Streams(planner);
      final watch = source.watchStories('demo') as PlanningWatch;
      final revisions = <String>[];
      final watching = watch.listen((reply) => revisions.add(reply.revision));
      addTearDown(watching.cancel);
      await _until(() => revisions.isNotEmpty, 'the first board');

      streams.opened.last.add(
        _load({
          'state': 'failed',
          'problem': 'ItemsDirectoryRefused',
          'failure': 'The directory does not exist.',
          'parameters': {'directory': chosen, 'note': 'x' * 5000},
        }),
      );
      await _until(() => watch.readFailed.value != null, 'the failed read told');
      final told = watch.readFailed.value!;
      expect(ItemsDirectoryHeader.refusedOf(told), (directory: chosen, words: 'The directory does not exist.'));
      expect((told.parameters['note'] as String).length, lessThanOrEqualTo(1003), reason: 'bounded');

      streams.send('r2');
      await _until(() => revisions.length == 2, 'the next board');
      streams.opened.last.add(
        _load({
          'state': 'failed',
          'problem': 'ItemsDirectoryRefused',
          'failure': 'x' * 5000,
          'parameters': {'directory': '/a/\u202e/b'},
        }),
      );
      await _until(() => watch.readFailed.value != null, 'the second failed read told');
      expect(watch.readFailed.value!.parameters, isNot(contains('directory')), reason: 'outside the rule');
      expect((watch.readFailed.value!.parameters['failure'] as String).length, lessThanOrEqualTo(1003));
    });
  });

  group('a board over the planner\'s stream', () {
    Map<String, dynamic> issue(String id, String state) => {..._issue(id, state), 'version': servedVersion};
    // The story follows its first issue, as the planner derives a story's state; the screen cannot.
    Map<String, Object?> boardAt(String revision, {String first = 'Backlog', bool hung = false}) => _boardOf(
      revision,
      [
        {
          ..._story('ST1', first),
          'version': servedVersion,
          'issues': [issue('PR1', first), if (hung) issue('PR9', 'Backlog')],
        },
      ],
      [if (!hung) issue('PR9', 'Backlog')],
    );
    late Map<String, Object?> held;
    // Whether the planner shows a save on its stream, as it does.
    late bool shows;
    late _Streams streams;

    /// A board on a planner that holds one story and one issue in no story, answers every read from what it holds and
    /// takes a move of PR1 into Finished and a hang of PR9 into ST1.
    Future<(_Planner, PlanningBoard)> opened(Duration readWait) async {
      final (planner, source) = await _started();
      streams = _Streams(planner, first: false);
      held = boardAt('r1');
      shows = true;
      _Reply saved(Map<String, Object?> next, Map<String, Object?> answer, {int status = 200}) {
        held = next;
        if (shows) streams.opened.last.add(_whole(held));
        return _Reply(status, {if (status == 200) 'revision': held['revision'], ...answer});
      }

      planner.routes['GET /projects/demo/workflow'] = () => _Reply(200, _workflow(held['revision'] as String));
      planner.routes['GET /projects/demo/stories'] = () =>
          _Reply(200, {'revision': held['revision'], 'stories': held['stories'], 'next': null});
      planner.routes['GET /projects/demo/issues'] = () =>
          _Reply(200, {'revision': held['revision'], 'issues': held['noStory'], 'next': null});
      planner.routes['POST /projects/demo/moves/preview'] = () => _Reply(200, {
        'revision': held['revision'],
        'digest': _digest,
        'targets': [
          {'id': 'PR1', 'version': servedVersion},
        ],
        'issues': <Object?>[],
        'stories': <Object?>[],
        'warnings': <Object?>[],
      });
      planner.routes['POST /projects/demo/moves'] = () => saved(boardAt('r2', first: 'Finished'), {
        'save': _save,
        'items': [
          {'id': 'PR1', 'state': 'QUEUED'},
        ],
        'stopped': <Object?>[],
      }, status: 202);
      planner.routes['PUT /projects/demo/stories/ST1/issues'] = () =>
          saved(boardAt('r3', first: 'Finished', hung: true), const {});
      final board = PlanningBoard(source, 'demo', readWait: readWait);
      addTearDown(board.dispose);
      await _until(() => streams.opened.isNotEmpty, 'the stream');
      streams.opened.last.add(_whole(held));
      await _until(() => board.live && board.snapshot != null, 'the first board');
      return (planner, board);
    }

    Iterable<String> reads(_Planner planner) => planner.targets.where((target) => target.startsWith('GET '));

    // Harm: every save costs a read of the whole story list and of the issues in no story beside the stream that
    // brings both, which on a large board holds the planner and the person's next move for seconds.
    test('a move and a hang are shown from the stream, with no read beside it', () async {
      // A deadline long past any socket's scheduling, so no read beside the stream starts while the test runs; that the
      // end of a wait cancels its deadline is shown under fake time.
      final (planner, board) = await opened(const Duration(seconds: 5));
      expect(board.noStory.map((issue) => issue.id), ['PR9'], reason: 'named by the board itself');

      await board.moveIssue('PR1', 'Finished');
      await _until(() => board.stories.single.state == 'Finished', 'the moved board');
      await board.hangIssue('PR9', 'ST1');
      await _until(() => board.snapshot?.revision == 'r3', 'the board with the issue hung in');

      expect(board.moveProblem, isNull);
      expect(board.noStory, isEmpty);
      expect(board.stories.single.issues.map((issue) => '${issue.id}:${issue.state}'), [
        'PR1:Finished',
        'PR9:Backlog',
      ], reason: 'the board the planner holds');
      expect(reads(planner), ['GET /projects/demo/events'], reason: 'the stream alone');
    });

    // Harm: a save whose board the stream never brings shows as saving for good, or the window pages the board beside
    // its stream for it.
    test('a save whose board does not come opens the stream anew once after the deadline, and pages nothing', () async {
      final (planner, board) = await opened(const Duration(seconds: 1));
      shows = false;

      await board.moveIssue('PR1', 'Finished');
      expect(board.moveProblem, isNull);
      expect(board.pending.keys, ['issue PR1'], reason: 'its save is out until a board shows it written');
      expect(board.stories.single.state, 'Backlog', reason: 'the story\'s state comes only with the planner\'s board');
      expect(reads(planner), ['GET /projects/demo/events'], reason: 'nothing is read before the deadline');

      await _until(() => streams.opened.length == 2, 'the stream opened anew after the deadline');
      // The new stream's first board is whole, as the planner sends it.
      streams.opened.last.add(_whole(held));
      await _until(() => board.stories.single.state == 'Finished', 'the board of the stream opened anew');
      await _until(() => board.pending.isEmpty, 'the save shown written');
      // A second deadline's time: the stream is opened once more only, and no board is read beside it.
      await Future<void>.delayed(const Duration(milliseconds: 1500));
      expect(board.noStory.map((issue) => issue.id), ['PR9'], reason: 'the whole board names them too');
      expect(board.moveProblem, isNull);
      expect(reads(planner).where((target) => target.contains('/events')), hasLength(2));
      expect(reads(planner).where((target) => target.contains('/stories')), isEmpty);
      expect(reads(planner).where((target) => target.contains('/issues')), isEmpty);
    });
  });
}

/// The window's way to a planner that listens on a Unix socket, as the window's connect gives it.
class _UnixWay implements BlockConnection {
  _UnixWay(this._planner);

  final _Planner _planner;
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

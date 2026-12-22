import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show IssueWorker, Move;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/http_sources.dart';
import 'support/whole_answers.dart';

import 'package:porelo_planning/src/plans.dart';

/// The planner's mock mode as recorded by the planner's own test, which fails when the mock answers otherwise.
final _served = Directory('test/served/mock');

String _file(String name) => File('${_served.path}/$name').readAsStringSync();

/// The recorded pages of the stories by the `after` that asks for each; the first page is asked for by none.
final Map<String?, String> _storyPages = () {
  final pages = <String?, String>{};
  String? after;
  var name = 'stories.json';
  while (true) {
    final file = _file(name);
    pages[after] = name;
    after = (jsonDecode(file) as Map<String, dynamic>)['next'] as String?;
    if (after == null) return pages;
    name = 'stories-${pages.length + 1}.json';
  }
}();

/// The bodies the planner's own test sent for the answers recorded, as the planner reads them.
final _sent = <String, Object>{
  'PUT /projects/demo': {'repository': 'https://example.org/porelo/porelo.git', 'branch': 'main'},
  'POST /projects/demo/moves/preview': {
    'moves': [
      {'issue': 'B542', 'to': 'Review'},
    ],
  },
  'POST /projects/demo/moves': {
    'seen': {
      for (final target in (jsonDecode(_file('preview-B542.json')) as Map<String, dynamic>)['targets'] as List<dynamic>)
        (target as Map<String, dynamic>)['id']: target['version'],
    },
    'moves': [
      {'issue': 'B542', 'to': 'Review'},
    ],
    'digest': (jsonDecode(_file('preview-B542.json')) as Map<String, dynamic>)['digest'],
    'confirm': false,
  },
};

/// Serves the recorded answers at the paths the screen calls, signed under the token, refusing anything else.
class _RecordedMock {
  late final HttpServer _server;
  final unexpected = <String>[];

  /// Opens one socket to it, as the window's connection does.
  Future<Socket> open() => Socket.connect(_server.address, _server.port);

  Future<void> start() async {
    _server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    _server.listen(_answer);
  }

  Future<void> stop() => _server.close(force: true);

  Future<void> _answer(HttpRequest request) async {
    final call = '${request.method} ${request.uri.path}';
    final bytes = [for (final chunk in await request.toList()) ...chunk];
    final body = utf8.decode(bytes);
    final response = request.response;
    final file = switch (call) {
      'PUT /projects/demo' => null,
      'GET /projects/demo/workflow' => 'workflow.json',
      'GET /projects/demo/stories' => _storyPages[request.uri.queryParameters['after']] ?? '',
      'GET /projects/demo/issues/B541' => 'issue-B541.json',
      'POST /projects/demo/moves/preview' => 'preview-B542.json',
      'POST /projects/demo/moves' => 'move-B542.json',
      'GET /projects/demo/events' => 'board-event.json',
      'GET /projects/demo/saves' => 'saves.json',
      _ => '',
    };
    if (file == '') {
      unexpected.add(call);
      response.statusCode = HttpStatus.notFound;
      await response.close();
      return;
    }
    // The recorded answer holds only for the request the planner's own test sent to get it.
    if (_sent.containsKey(call) && jsonEncode(jsonDecode(body)) != jsonEncode(_sent[call])) {
      unexpected.add('$call $body');
      response.statusCode = HttpStatus.badRequest;
      await response.close();
      return;
    }
    if (file == null) {
      response.statusCode = HttpStatus.noContent;
      await response.close();
      return;
    }
    if (file == 'board-event.json') {
      final data = jsonEncode(jsonDecode(_file(file)));
      final revision = (jsonDecode(data) as Map<String, dynamic>)['revision'];
      response.headers.contentType = ContentType('text', 'event-stream');
      response.bufferOutput = false;
      final saves = (jsonDecode(_file('saves.json')) as Map<String, dynamic>)['saves'] as List;
      response.add(
        utf8.encode('event:board\nid:$revision\ndata:$data\n\nevent:saves\ndata:{"count":${saves.length}}\n\n'),
      );
      await response.flush();
      // The stream stays open, as the planner's does, until the test ends.
      return;
    }
    final answer = utf8.encode(_file(file));
    response.headers.contentType = ContentType.json;
    response.add(answer);
    await response.close();
  }
}

/// What the board shows of a snapshot, in the order served.
List<String> _shown(BoardSnapshot snapshot) => [
  for (final state in snapshot.states) 'state ${state.name} ${state.kind}',
  for (final phase in snapshot.phases) 'phase ${phase.name} ${phase.states}',
  for (final story in snapshot.stories) ...[
    'story ${story.id} ${story.state} ${story.title}',
    for (final issue in story.issues)
      'issue ${issue.id} ${issue.repository} ${issue.state} ${issue.worker} ${issue.blockedBy} ${issue.parent}',
  ],
];

Future<(_RecordedMock, HttpSources)> _started() async {
  final mock = _RecordedMock();
  await mock.start();
  addTearDown(mock.stop);
  final source = HttpSources(mock.open);
  addTearDown(source.close);
  return (mock, source);
}

void main() {
  // Harm: the screen tested only against answers written by hand reads a field of the real planner under another
  // name, and the window's board shows it empty or refuses the planner's answer.
  test('the screen reads the mock\'s board as the board the window\'s mock tests assert', () async {
    final (mock, source) = await _started();
    final reference = boardRead(mockPlanningBoard());

    final read = await source.tracker.watchStories('demo').first.timeout(const Duration(seconds: 10));

    expect(read.revision, 'mock@1', reason: 'the revision the mock serves first');
    expect(read.states, isNotEmpty, reason: 'the workflow\'s states were read');
    expect(read.stories, isNotEmpty, reason: 'the stories were read');
    expect(_shown(read), _shown(reference), reason: 'every state, phase, story and issue as the reference has it');
    final issue = read.stories.expand((story) => story.issues).firstWhere((issue) => issue.id == 'B541');
    expect(
      '${(issue.repository, issue.worker, issue.blockedBy)}',
      '${('porelo', IssueWorker.agent, ['B540'])}',
      reason: 'an issue\'s repository, worker and what it waits on, as the mock serves them',
    );
    expect(mock.unexpected, isEmpty, reason: 'the screen called only what the mock recorded');
  });

  test('the screen reads the mock\'s board event as the board it read', () async {
    final (mock, source) = await _started();

    final watched = await source.tracker.watchStories('demo').first.timeout(const Duration(seconds: 10));

    expect(
      _shown(watched),
      _shown(boardRead(mockPlanningBoard())),
      reason: 'the event carries the board the window\'s mock tests assert',
    );
    expect(
      [for (final issue in watched.noStory) '${issue.id} ${issue.repository} ${issue.state}'],
      [
        for (final issue in mockPlanningNoStoryIssues(mockPlanningBoard()))
          '${issue['id']} ${issue['repository']} ${issue['state']}',
      ],
      reason: 'the event names the issues in no story as the window\'s mock board holds them',
    );
    expect(watched.noStory, isNotEmpty, reason: 'the mock board holds an issue in no story');
    expect(watched.repositories, isNotEmpty, reason: 'the event names the project\'s repositories');
    expect(mock.unexpected, isEmpty, reason: 'the screen called only what the mock recorded');
  });

  test('the screen reads one issue and one move as the mock answers them', () async {
    final (mock, source) = await _started();

    final detail = await source.tracker.getIssue('demo', 'B541');
    const moves = [Move(issue: 'B542', to: 'Review')];
    final preview = await source.tracker.previewMoves('demo', moves);
    final moved = await source.tracker.saveMoves('demo', moves, preview.targets.versions, digest: preview.digest);

    expect(
      '${(detail.issue.id, detail.issue.state, detail.issue.whatMustBeTrue)}',
      '${('B541', 'Implementing', 'The work meets the story description.')}',
      reason: 'the issue\'s fields as the mock serves them',
    );
    expect(
      '${[for (final item in moved.items) (item.id, item.state)]}',
      '${[('B542', 'QUEUED')]}',
      reason: 'the move\'s queued answer as the mock gives it',
    );
    expect(moved.save, isNotEmpty, reason: 'the save the board tells the end of');
    expect(mock.unexpected, isEmpty, reason: 'the screen called only what the mock recorded');
  });
}

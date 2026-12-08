import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_planning/src/block/planner_stage_results.dart';
import 'package:porelo_planning/src/planning.dart' show PlannerProject;

/// A stand-in planner reached as through the window's connection: what `POST /projects/{project}/tasks/{task}/result`
/// was sent, and what it answers.
class _Planner {
  _Planner._(this.server) {
    server.listen((request) async {
      final method = request.method;
      final path = request.uri.path;
      final body = utf8.decode([for (final chunk in await request.toList()) ...chunk]);
      calls.add((method, path, body));
      if (method == 'PUT') given.add(path);
      final (status, text) = method == 'PUT'
          ? (204, '')
          : given.isEmpty && unknownUntilGiven
          ? (404, jsonEncode({'title': 'NoSuchProject', 'detail': 'The planner was not given project demo'}))
          : answer;
      request.response.statusCode = status;
      if (text.isNotEmpty) request.response.headers.contentType = ContentType.json;
      request.response.write(text);
      await request.response.close();
    });
  }

  static Future<_Planner> start() async => _Planner._(await HttpServer.bind(InternetAddress.loopbackIPv4, 0));

  final HttpServer server;

  /// Each call it took: its method, its path and its body.
  final calls = <(String, String, String)>[];

  /// The projects it was given, by path.
  final given = <String>[];

  /// Whether it knows no project until it is given one, as after its start.
  bool unknownUntilGiven = false;

  /// The status and body it answers.
  (int, String) answer = (200, '');

  /// Opens one socket to it, as the window's connection does.
  Future<Socket> open() => Socket.connect(server.address, server.port);
}

void main() {
  const offer = '00000000-0000-4000-8000-00000000a7a1';
  const result = <String, Object?>{
    'format': 'porelo-stage-result-1',
    'kind': 'ANALYSIS',
    'issues': [
      {
        'id': 'PI68', // not-a-citation
        'plan': 'Read the docs against the code.',
        'size': 'S',
        'sizeWhy': 'One module.',
      },
    ],
  };
  late _Planner planner;

  setUp(() async {
    planner = await _Planner.start();
  });

  tearDown(() async {
    await planner.server.close(force: true);
  });

  // Harm: a stage's result reaches no planner, reaches it changed or without its offer, or under another task.
  test('a result goes as POST /projects/{project}/tasks/{task}/result with its offer, unchanged', () async {
    await handStageResult('demo', 'pi', offer, result: result, open: planner.open);

    final (method, path, body) = planner.calls.single;
    expect((method, path), ('POST', '/projects/demo/tasks/pi/result'));
    expect(jsonDecode(body), {'offer': offer, 'result': result});
  });

  // Harm: a stage that left no result is never said to the planner, so its issue waits for ever, or is moved on.
  test('a stage with no result says why, with its offer and nothing else', () async {
    await handStageResult('demo', 'pi', offer, missing: 'it wrote no analysis.json', open: planner.open);

    expect(jsonDecode(planner.calls.single.$3), {'offer': offer, 'missing': 'it wrote no analysis.json'});
  });

  // Harm: a result handed in after the planner restarted is refused for a project it was not given, and is lost.
  test('a planner not given the project is given it with its repository, and asked once more', () async {
    planner.unknownUntilGiven = true;

    await handStageResult(
      'demo',
      'pi',
      offer,
      result: result,
      open: planner.open,
      projects: (project) => PlannerProject('https://example.org/$project.git'),
    );

    expect(planner.calls.map((call) => (call.$1, call.$2)), [
      ('POST', '/projects/demo/tasks/pi/result'),
      ('PUT', '/projects/demo'),
      ('POST', '/projects/demo/tasks/pi/result'),
    ]);
  });

  // Harm: a refused result reads as saved, so the board says nothing, or its faults are lost.
  test('a refused result names the planner\'s faults and is no failure to try again', () async {
    planner.answer = (
      422,
      jsonEncode({
        'title': 'ResultRefused',
        'detail': 'The analysis is not saved.',
        'parameters': {
          'faults': ['issues[0].size: not one of XS, S, M, L, XL'],
        },
      }),
    );

    await expectLater(
      handStageResult('demo', 'pi', offer, result: result, open: planner.open),
      throwsA(
        isA<StageResultNotSaved>()
            .having((refusal) => refusal.words, 'words', 'The analysis is not saved.')
            .having((refusal) => refusal.faults, 'faults', ['issues[0].size: not one of XS, S, M, L, XL'])
            .having((refusal) => refusal.transient, 'transient', isFalse),
      ),
    );
  });

  // Harm: a result the planner could not save now is dropped instead of handed in again; an older planner's 404 is
  // taken for a refusal of the result itself.
  test('a planner that cannot save now is tried again; an older planner is said to need a newer one', () async {
    planner.answer = (503, jsonEncode({'title': 'StoreBusy', 'detail': 'The store is busy.'}));
    await expectLater(
      handStageResult('demo', 'pi', offer, result: result, open: planner.open),
      throwsA(isA<StageResultNotSaved>().having((refusal) => refusal.transient, 'transient', isTrue)),
    );

    planner.answer = (404, jsonEncode({'title': 'NotFound'}));
    await expectLater(
      handStageResult('demo', 'pi', offer, result: result, open: planner.open),
      throwsA(
        isA<StageResultNotSaved>()
            .having((refusal) => refusal.words, 'words', contains('newer planner'))
            .having((refusal) => refusal.transient, 'transient', isFalse),
      ),
    );
  });

  // Harm: a planner the window cannot connect to, as one starting again, is taken for one that refused the result: the
  // end goes on and a good result is lost.
  test('a planner the window cannot reach has not refused: the result is handed in again later', () async {
    await expectLater(
      handStageResult(
        'demo',
        'pi',
        offer,
        result: result,
        open: () async => throw const BlockConnectRefused(BlockConnectFailure.absent, 'absent', 'No planner.'),
      ),
      throwsA(isA<StageResultNotSaved>().having((refusal) => refusal.transient, 'transient', isTrue)),
    );
    expect(planner.calls, isEmpty);
  });

  // Harm: a project the planner was given but does not know yet, while it settles, ends the hand-in for good.
  test('a project still unknown after it was given is tried again later', () async {
    planner.answer = (404, jsonEncode({'title': 'NoSuchProject'}));

    await expectLater(
      handStageResult('demo', 'pi', offer, result: result, open: planner.open),
      throwsA(isA<StageResultNotSaved>().having((refusal) => refusal.transient, 'transient', isTrue)),
    );
  });

  // Harm: a result of a size the planner takes, past the old 256 KiB, is refused before it is sent.
  test('a result of 600 KiB is sent', () async {
    await handStageResult('demo', 'pi', offer, result: {...result, 'pad': 'x' * (600 * 1024)}, open: planner.open);

    expect(planner.calls, hasLength(1));
  });

  // Harm: a body past the planner's bound is refused by the planner, and handed in again for ever; or a long line of
  // why there is none is refused.
  test('a body past the planner\'s bound is never sent, and a long why is cut to 300 characters', () async {
    await expectLater(
      handStageResult('demo', 'pi', offer, result: {...result, 'pad': 'x' * mostStageResultBody}, open: planner.open),
      throwsArgumentError,
    );
    expect(planner.calls, isEmpty);

    await handStageResult('demo', 'pi', offer, missing: 'w' * 500, open: planner.open);
    final why = (jsonDecode(planner.calls.single.$3) as Map<String, dynamic>)['missing'] as String;
    expect(why.length, mostMissingCharacters);
  });

  // Harm: a task the planner does not know reads as a planner too old, or is handed in again for ever.
  test('a task the planner does not know is its refusal, in its words', () async {
    planner.answer = (404, jsonEncode({'title': 'TaskNotAnswered', 'detail': 'No task pi is answered for demo.'}));

    await expectLater(
      handStageResult('demo', 'pi', offer, result: result, open: planner.open),
      throwsA(
        isA<StageResultNotSaved>()
            .having((refusal) => refusal.words, 'words', 'No task pi is answered for demo.')
            .having((refusal) => refusal.transient, 'transient', isFalse),
      ),
    );
  });

  // Harm: a planner not running loses the result instead of having it handed in once it runs.
  test('no planner running is a failure to try again later', () async {
    await planner.server.close(force: true);

    await expectLater(
      handStageResult('demo', 'pi', offer, result: result, open: planner.open),
      throwsA(isA<StageResultNotSaved>().having((refusal) => refusal.transient, 'transient', isTrue)),
    );
  });
}

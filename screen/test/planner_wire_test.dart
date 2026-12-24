import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_wire/wire.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/shared/http/planner_wire.dart';
import 'package:porelo_planning/src/shared/http/planning_json.dart';

import 'support/http_planner.dart';
import 'support/http_sources.dart';

const _path = '/projects/demo/thing';

/// Reads an object with its revision, as a generated model does.
Map<String, Object?> _object(Object? document, String place) {
  Members.of(document, place).required('revision', Members.text);
  return Members.object(document, place);
}

PlannerCaller _caller(Transport transport) => PlannerCaller(transport, 'Planner');

String _revision(Map<String, Object?> answer) => answer['revision']! as String;

/// One call answering an object with a revision, as the generated client makes it.
Future<Map<String, Object?>> _call(
  HttpSources source, {
  String method = 'GET',
  Map<String, Object?>? request,
  int? most,
  Duration? wait,
}) => PlannerWire(source.connection).call(
  (transport) => _caller(transport).json('GetThing', method, _path, _object, body: request),
  revision: _revision,
  most: most,
  wait: wait,
);

/// Expects [refusal] to be the one of [name] in the words the screen shows, with [parameters] and no more.
void _tells(PlanningRefusal refusal, String name, String words, [Map<String, Object?> parameters = const {}]) {
  expect((refusal.name, refusal.description), (name, words));
  expect(refusal.parameters, parameters, reason: 'the parameters of $name');
}

/// The refusal of one GET answered [reply].
Future<PlanningRefusal> _refusedFor(HttpReply Function() reply, {int? maxBody, int? most}) async {
  final (planner, source) = await startedSources(maxBody: maxBody);
  planner.routes['GET $_path'] = reply;
  return refusalOf(_call(source, most: most));
}

/// An answer that keeps sending until its reader closes the connection.
HttpReply _endless({Map<String, Object> headers = const {}, int chunk = 1}) => HttpReply.raw(
  200,
  const [32],
  headers: {'content-type': 'application/json', ...headers},
  more: Stream.periodic(const Duration(milliseconds: 10), (_) => List.filled(chunk, 32)).take(3000),
);

void main() {
  // Harm: a write goes to another item or without its body, or on a connection the window did not open for it.
  test('a call sends its method, encoded path, query, headers and body on a socket of its own', () async {
    final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(() => server.close(force: true));
    final got = <Object?>[];
    server.listen((request) async {
      final body = await utf8.decodeStream(request);
      got.add([
        request.method,
        request.uri.toString(),
        request.headers.value('host'),
        request.headers.value('accept'),
        request.headers.value('content-type'),
        request.headers.value('connection'),
        body,
      ]);
      request.response.headers.contentType = ContentType.json;
      request.response.write('{"revision": "r2"}');
      await request.response.close();
    });
    var opened = 0;
    final source = HttpSources(() {
      opened++;
      return Socket.connect(server.address, server.port);
    });
    addTearDown(source.close);
    final wire = PlannerWire(source.connection);

    const target = '/projects/demo/issues/repo%2312?after=a%26b';
    final read = await wire.call((transport) => _caller(transport).json('GetIssue', 'GET', target, _object));
    await wire.call(
      (transport) => _caller(transport).json('PutIssue', 'PUT', target, _object, body: const {'title': 'Größe'}),
    );

    expect(read, {'revision': 'r2'});
    const accept = 'application/json, application/problem+json';
    expect(got, [
      ['GET', target, 'localhost', accept, null, 'close', ''],
      ['PUT', target, 'localhost', accept, 'application/json', 'close', '{"title":"Größe"}'],
    ]);
    expect(opened, 2, reason: 'each call on a socket the window opened for it');
  });

  // Harm: a write follows a redirect to a path the person never asked for.
  test('a redirect is not followed', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET $_path'] = () => HttpReply.raw(302, const [], headers: {'location': '/projects/demo/other'});

    expect((await refusalOf(_call(source))).name, 'Http302');
    expect(planner.targets, ['GET $_path']);
  });

  // Harm: a compressed answer is inflated in memory far past the bound on what is received.
  test('a compressed answer is not inflated', () async {
    final refusal = await _refusedFor(
      () => HttpReply.raw(
        200,
        gzip.encode(utf8.encode('{"revision": "r1"}')),
        headers: {'content-type': 'application/json', 'content-encoding': 'gzip'},
      ),
    );

    _tells(refusal, 'BadAnswer', 'the planner\'s answer is not a JSON object with a revision (HTTP 200)');
  });

  // Harm: a save that writes many issues is given up while the planner still writes, and the person sends it again.
  test('a write is waited for past the limit of a read, unless the call gives its own', () async {
    final (planner, source) = await startedSources(
      timeout: const Duration(milliseconds: 300),
      writeTimeout: const Duration(seconds: 20),
    );
    Future<HttpReply> slow() =>
        Future.delayed(const Duration(milliseconds: 900), () => HttpReply(200, {'revision': 'r2'}));
    planner.routes['GET $_path'] = slow;
    planner.routes['POST $_path'] = slow;

    _tells(await refusalOf(_call(source)), 'TimedOut', 'the planner did not answer within 0.3 s');
    expect(await _call(source, method: 'POST'), {'revision': 'r2'});
    const own = Duration(milliseconds: 200);
    final write = await refusalOf(_call(source, method: 'POST', wait: own));
    _tells(write, 'TimedOut', 'the planner did not answer within 0.2 s');
  });

  // Harm: an answer that trickles holds the screen and a socket for good.
  test('an answer that does not end in time is given up and its connection closed', () async {
    final (planner, source) = await startedSources(timeout: const Duration(milliseconds: 300));
    planner.routes['GET $_path'] = _endless;

    expect((await refusalOf(_call(source))).name, 'TimedOut');
    await untilHolds(() => planner.connections == 0, 'the connection closed');
  });

  // Harm: a write the caller was told was not sent is sent after all once its socket opens, and the socket stays open.
  test('a socket that opens too late gets nothing written and is destroyed', () async {
    final server = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(server.close);
    final received = <int>[];
    final ended = Completer<void>();
    server.listen((socket) {
      socket.listen(received.addAll, onDone: ended.complete, onError: (Object _) {});
    });
    const limit = Duration(milliseconds: 300);
    final opening = Completer<Socket>();
    // The link's own limit is longer, so that this call's alone gives the socket up.
    final source = HttpSources(() => opening.future);
    addTearDown(source.close);

    final refusal = await refusalOf(_call(source, method: 'POST', request: const {'save': true}, wait: limit));
    opening.complete(await Socket.connect(server.address, server.port));
    await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the late socket stayed open'));

    // Nothing was sent, so nothing can still be saving.
    _tells(refusal, 'PlannerUnreachable', 'the planner cannot be reached: no connection within 0.3 s', const {
      PlanningJson.unsentKey: true,
    });
    expect(received, isEmpty, reason: 'the late socket carried no request');
  });

  // Harm: a machine without a planner reads as a planner that is away for a moment.
  test('a connect the window refuses keeps the name and words of the link', () async {
    final source = HttpSources(
      () async => throw const BlockConnectRefused(BlockConnectFailure.absent, 'absent', 'the window\'s own words'),
      machine: 'Build box',
    );
    addTearDown(source.close);

    final refusal = await refusalOf(_call(source));

    _tells(refusal, 'NoPlanner', 'no planner runs on Build box: the window\'s own words');
  });

  // Harm: a planner that is gone fails with an error the screen cannot name.
  test('a planner that does not run is unreachable', () async {
    final gone = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    final port = gone.port;
    await gone.close();
    final source = HttpSources(() => Socket.connect(InternetAddress.loopbackIPv4, port));
    addTearDown(source.close);

    final refusal = await refusalOf(_call(source));

    _tells(refusal, 'PlannerUnreachable', 'the planner cannot be reached: Connection refused', const {
      PlanningJson.unsentKey: true,
    });
  });

  // Harm: half an answer is taken as a whole one, or a planner that broke off as one that answered badly.
  test('an answer that breaks off is an unreachable planner', () async {
    final server = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(server.close);
    server.listen((socket) {
      socket.listen((_) async {
        socket.write(
          'HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: 99\r\n\r\n{"revision": "r1"}',
        );
        await socket.flush();
        socket.destroy();
      }, onError: (Object _) {});
    });
    final source = HttpSources(() => Socket.connect(server.address, server.port));
    addTearDown(source.close);

    final refusal = await refusalOf(_call(source));

    _tells(refusal, 'PlannerUnreachable', 'the planner cannot be reached: Connection closed while receiving data');
  });

  // Harm: an endless answer fills the window's memory, or its connection is kept and the sockets run out.
  test('an answer past the bound is refused and its connection closed, announced or not', () async {
    for (final (headers, chunk) in [
      (<String, Object>{'content-length': 1 << 26}, 1),
      (const <String, Object>{}, 4096),
    ]) {
      // What trickles in within the limit stays below the bound, so the announced size alone can pass it.
      final (planner, source) = await startedSources(maxBody: 4000, timeout: const Duration(seconds: 2));
      planner.routes['GET $_path'] = () => _endless(headers: headers, chunk: chunk);

      final refusal = await refusalOf(_call(source));

      _tells(refusal, 'AnswerTooLarge', 'the planner answered more than 4000 bytes');
      await untilHolds(() => planner.connections == 0, 'the connection closed for $headers');
    }
  });

  // Harm: a call's own bound is passed over, or lifts the one that guards the window's memory.
  test('a call\'s own bound holds below the connection\'s and never above it', () async {
    HttpReply reply() => HttpReply(200, {'revision': 'r' * 100});

    _tells(await _refusedFor(reply, most: 64), 'AnswerTooLarge', 'the planner answered more than 64 bytes');
    _tells(
      await _refusedFor(reply, maxBody: 64, most: 4096),
      'AnswerTooLarge',
      'the planner answered more than 64 bytes',
    );
  });

  // Harm: the screen leaves a call and its connection stays with the planner until the time limit.
  test('a caller that leaves closes the connection, before and within the answer', () async {
    const begun = 'HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: 99\r\n\r\n{"revision":';
    for (final sent in ['', begun]) {
      final server = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
      addTearDown(server.close);
      final asked = Completer<void>(), ended = Completer<void>();
      server.listen((socket) {
        socket.listen(
          (_) {
            socket.write(sent);
            asked.complete();
          },
          onDone: ended.complete,
          onError: (Object _) {},
        );
      });
      final source = HttpSources(() => Socket.connect(server.address, server.port));
      addTearDown(source.close);
      final left = Completer<void>();
      final call = refusalOf(
        PlannerWire(source.connection).call(
          (transport) => transport.send(
            WireRequest(
              contract: 'Planner',
              call: 'GetThing',
              method: 'GET',
              target: _path,
              headers: const {},
              body: null,
              streaming: false,
              left: left.future,
            ),
          ),
        ),
      );
      await asked.future;
      await Future<void>.delayed(const Duration(milliseconds: 200));
      expect(ended.isCompleted, isFalse, reason: 'the call still waits for its answer');

      left.complete();

      expect((await call).name, 'PlannerUnreachable');
      await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the socket stayed open'));
    }
  });

  // Harm: a refusal loses its name or its parameters, and the screen offers the wrong next step.
  test('a refusal the planner names keeps its name, words and bounded parameters', () async {
    final refusal = await _refusedFor(
      () => HttpReply.problem(
        'NoSuchStory',
        {
          'story': 'ST9',
          'round': 2,
          'negative': -1,
          'nested': {'x': 'y'},
          'k' * 65: 'long name',
        },
        'The project has no such story.',
        404,
      ),
    );

    _tells(refusal, 'NoSuchStory', 'The project has no such story.', {'story': 'ST9', 'round': 2});
  });

  // Harm: words or another program's answer are taken as the name of a refusal the planner gave.
  test('a problem without a plain name or the problem type is told by its status', () async {
    for (final name in ['A', 'A' * 65, 'Bad9']) {
      final refusal = await _refusedFor(() => HttpReply.problem(name, {}, 'No.', 409));
      expect(refusal.name, 'Http409');
      expect(refusal.description, startsWith('the planner answered HTTP 409 {"type":"urn:porelo-planner:$name"'));
    }
    expect(
      (await _refusedFor(() => HttpReply(409, problemAnswer('ItemChanged', {}, 'No.', 409)))).name,
      'Http409',
      reason: 'sent as application/json',
    );
  });

  // Harm: a call the planner does not have reads as a failure to try again instead of a feature to leave out.
  test('a call not offered says so, and a bare 501 is told by its status', () async {
    final named = await _refusedFor(() => HttpReply.problem('NotOffered', {}, 'No plans here.', 501));
    _tells(named, 'NotOffered', 'No plans here.');
    expect(planningUnsupported(named), isTrue);

    final bare = await _refusedFor(() => HttpReply(501, 'Not Implemented', 'text/plain'));
    _tells(bare, 'Http501', 'the planner answered HTTP 501 Not Implemented');
    expect(planningUnsupported(bare), isFalse);
  });

  // Harm: a loading board is asked for without a pause, or never again.
  test('a loading board carries the wait the planner names, and only a sound one', () async {
    for (final (sent, kept) in const [('7', 7), ('0', null), ('3601', null), ('soon', null)]) {
      final refusal = await _refusedFor(
        () => HttpReply.raw(
          503,
          utf8.encode(jsonEncode(problemAnswer('BoardLoading', {'read': 3}, 'The board is read.', 503))),
          headers: {'content-type': 'application/problem+json', 'retry-after': sent},
        ),
      );

      _tells(refusal, 'BoardLoading', 'The board is read.', {'read': 3, PlanningJson.retryAfterKey: ?kept});
    }
  });

  // Harm: another program's error page is shown in full, or hides that the planner failed.
  test('a failure without a name is told by its status and a bounded excerpt', () async {
    final page = await _refusedFor(() => HttpReply(502, 'x\n' * 50000, 'text/html'));
    expect(page.name, 'Http502');
    expect(page.description, startsWith('the planner answered HTTP 502 x x x'));
    expect(page.description.length, lessThan(300));

    final short = await _refusedFor(() => HttpReply(500, {'error': 'x'}));
    _tells(short, 'Http500', 'the planner answered HTTP 500 {"error":"x"}');
  });

  // Harm: a damaged answer is told as an unreachable planner, and the person looks for the fault in the wrong place.
  test('a malformed content type is a bad answer', () async {
    for (final status in [200, 500]) {
      final refusal = await _refusedFor(
        () => HttpReply.raw(
          status,
          utf8.encode('{"revision": "r1"}'),
          headers: {'content-type': 'application/json; charset="x'},
        ),
      );

      _tells(refusal, 'BadAnswer', 'the planner\'s answer has a malformed content type (HTTP $status)');
    }
  });

  // Harm: an answer that is no object of the planner's is shown as an empty board, or saved over with no revision.
  test('an answer that is no JSON object with its revision is a bad answer', () async {
    for (final (status, reply) in [
      (200, () => HttpReply(200, 'no json')),
      (200, () => HttpReply(200, '[]')),
      (200, () => HttpReply(200, {'revision': 'r1'}, 'text/plain')),
      (204, () => HttpReply(204)),
      (200, () => HttpReply(200, const <String, Object?>{})),
      (200, () => HttpReply(200, {'revision': '  '})),
    ]) {
      final words = 'the planner\'s answer is not a JSON object with a revision (HTTP $status)';
      _tells(await _refusedFor(reply), 'BadAnswer', words);
    }

    final (planner, source) = await startedSources();
    planner.routes['GET $_path'] = () => HttpReply(200, '[]');
    final plain = await refusalOf(
      PlannerWire(source.connection)
          .call((transport) => _caller(transport).json('GetThing', 'GET', _path, Members.object)),
    );
    _tells(plain, 'BadAnswer', 'the planner\'s answer is not a JSON object (HTTP 200)');
  });

  // Harm: a list the planner did not answer is shown as an empty list of projects.
  test('an answer that is no JSON array is a bad answer', () async {
    for (final (words, reply) in [
      ('not JSON (HTTP 200)', () => HttpReply(200, 'no json')),
      ('not a JSON array (HTTP 200)', () => HttpReply(200, {'revision': 'r1'})),
      ('not a JSON array (HTTP 200)', () => HttpReply(200, <Object?>[], 'text/plain')),
      ('not a JSON array (HTTP 204)', () => HttpReply(204)),
    ]) {
      final (planner, source) = await startedSources();
      planner.routes['GET $_path'] = reply;

      final refusal = await refusalOf(
        PlannerWire(source.connection).call(
          (transport) => _caller(transport).json('ListThings', 'GET', _path, Members.listOf(Members.any)),
          array: true,
        ),
      );

      _tells(refusal, 'BadAnswer', 'the planner\'s answer is $words');
    }
  });

  // Harm: a member the screen cannot read fails as an unknown error, or shows what was sent.
  test('a member that is not the contract\'s is a bad answer naming the member', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET $_path'] = () => HttpReply(200, {'revision': 'r1'});

    final refusal = await refusalOf(
      PlannerWire(source.connection).call(
        (transport) => _caller(transport).json<Object>(
          'GetThing',
          'GET',
          _path,
          (_, _) => throw const BrokenAnswer(NoAnswer.notTheContract, place: 'stories[2].title'),
        ),
      ),
    );

    expect(refusal.name, 'BadAnswer');
    expect(refusal.description, contains('stories[2].title'));
  });

  // Harm: a drop the planner did not confirm is shown as done.
  test('a call answered with nothing takes 204 alone', () async {
    final (planner, source) = await startedSources();
    for (final (method, to) in [('DELETE', 'a drop'), ('PUT', 'naming a project')]) {
      Future<void> drop() =>
          PlannerWire(source.connection).call((transport) => _caller(transport).nothing('DeleteThing', method, _path));
      planner.routes['$method $_path'] = () => HttpReply(204);
      await drop();

      planner.routes['$method $_path'] = () => HttpReply(200, {'revision': 'r1'});
      _tells(await refusalOf(drop()), 'BadAnswer', 'the planner answered HTTP 200 to $to, not 204');
    }
  });

  // Harm: a list that did not change is told as a bad answer, and the screen loses its projects.
  test('an answer still the one the caller holds is no bad answer', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET $_path'] = () => HttpReply.raw(304, const [], headers: {'etag': '"t1"'});

    final held = await PlannerWire(source.connection)
        .call((transport) => _caller(transport).tagged('GetThing', 'GET', _path, _object, seen: '"t1"'));

    expect((held.tag, held.value), ('"t1"', null));
    expect((await refusalOf(_call(source))).name, 'Http304', reason: 'a call that named no tag');
  });

  // Harm: a name such as `..` becomes a step in the path and reaches another resource of the planner.
  test('a project name no project can have is refused before anything is sent', () async {
    final (planner, source) = await startedSources();

    for (final name in ['..', '', 'a/b', 'Demo']) {
      final refusal = await refusalOf(source.connection.wire.ofProject(name, (client) => client.getWorkRules(name)));
      expect(refusal.name, 'InvalidName', reason: name);
      expect(
        () => source.connection.eventsOf(name),
        throwsA(isA<PlanningRefusal>().having((refused) => refused.name, 'name', 'InvalidName')),
        reason: 'the stream of "$name"',
      );
    }

    expect(planner.opened, 0);
  });

  // Harm: a stream is held back until its time limit and told as a planner that does not answer, or two requests of
  // one call share an answer.
  test('a stream and a second request on one call are refused before anything is sent', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET $_path'] = () => HttpReply(200, {'revision': 'r1'});
    WireRequest request({required bool streaming}) => WireRequest(
      contract: 'Planner',
      call: 'WatchThing',
      method: 'GET',
      target: _path,
      headers: const {},
      body: null,
      streaming: streaming,
      left: Completer<void>().future,
    );
    final wire = PlannerWire(source.connection);

    await expectLater(wire.call((transport) => transport.send(request(streaming: true))), throwsUnsupportedError);
    expect(planner.calls, isEmpty);
    await expectLater(
      wire.call((transport) async {
        await transport.send(request(streaming: false));
        return transport.send(request(streaming: false));
      }),
      throwsStateError,
    );
    expect(planner.calls, hasLength(1));
  });
}

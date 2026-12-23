import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_block/trace.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlannerContract;
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans/plans_watch.dart';
import 'package:porelo_planning/src/shared/http/planner_trace.dart';

import 'support/http_planner.dart';

/// A planner that keeps the trace headers of each request and answers each as [reply] says.
class _Traced {
  static Future<_Traced> start({int status = 200, String type = 'application/json', String body = '{}'}) async {
    final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(() => server.close(force: true));
    final traced = _Traced._(server);
    server.listen((request) async {
      await request.drain<void>();
      traced.got.add((request.uri.path, request.headers.value('traceparent'), request.headers.value('tracestate')));
      request.response
        ..statusCode = status
        ..headers.contentType = ContentType.parse(type)
        ..write(body);
      await request.response.close();
    });
    return traced;
  }

  _Traced._(this._server);

  final HttpServer _server;
  final got = <(String, String?, String?)>[];

  Future<Socket> open() => Socket.connect(_server.address, _server.port);
}

KeptSpans _kept() {
  final kept = KeptSpans.start();
  addTearDown(kept.stop);
  return kept;
}

void main() {
  // Harm: a project's or an item's name leaves the window with the telemetry, or no route is told apart.
  test('every call of the contract is named by its route and never by what stands in it', () {
    final kept = _kept();
    for (final call in PlannerContract.calls) {
      final segments = [
        for (final part in call.target.substring(1).split('/')) part.startsWith('{') ? 'secret-name' : part,
      ];
      PlannerSpan.at(call.method, segments).end();
      final span = kept.spans.removeLast();
      expect(span.name, call.target);
      expect(span.attributes[TraceKey.httpMethod], call.method);
      expect(span.attributes[TraceKey.urlTemplate], call.target);
      PlannerSpan.of(call.name, method: call.method).end();
      expect(kept.spans.removeLast().name, span.name);
    }
    PlannerSpan.at('GET', const ['projects', 'secret-name', 'nothing', 'here', 'at', 'all']).end();
    expect(kept.spans.removeLast().name, '/unknown');
  });

  // Harm: the planner's own work stands in no trace, or in another person's action.
  test('a request names its own span to the planner, under the press that asked for it', () async {
    final kept = _kept();
    final planner = await _Traced.start();

    await Trace.action('board/open', () => callPlanner('GET', const ['projects', 'demo', 'plans'], open: planner.open));

    final call = kept.named('/projects/{project}/plans');
    expect(planner.got.single, ('/projects/demo/plans', call.context.traceparent, null));
    expect(call.kind, TraceKind.client);
    expect(call.parent, isNotNull);
    expect(call.attributes, {
      TraceKey.target: 'planner',
      TraceKey.httpMethod: 'GET',
      TraceKey.urlTemplate: '/projects/{project}/plans',
      TraceKey.httpStatus: 200,
      TraceKey.callOutcome: 'ok',
    });
  });

  // Harm: a refusal's words, which name items and people, leave with the telemetry.
  test('a refused read ends its span with the refusal\'s name alone', () async {
    final kept = _kept();
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/plans/p1'] = () => HttpReply(404, const {
      'type': 'urn:porelo-planner:NotFound',
      'detail': 'no plan of Anna',
      'parameters': <String, Object?>{},
    }, 'application/problem+json');

    await expectLater(
      source.connection.wire.ofProject('demo', (client) => client.getPlan('demo', 'p1')),
      throwsA(isA<PlanningRefusal>()),
    );

    final call = kept.named('/projects/{project}/plans/{plan}');
    expect(call.attributes[TraceKey.httpStatus], 404);
    expect(call.attributes[TraceKey.errorType], 'NotFound');
    expect(call.attributes[TraceKey.callOutcome], 'NotFound');
    expect(call.attributes.values.join(' '), isNot(contains('Anna')));
  });

  // Harm: the page of the window's calls counts a refused call as one that went well.
  test('a call the planner refused ends its span as a failure, though the caller gets the answer', () async {
    final kept = _kept();
    Future<Map<Object, Object>> ended(_Traced planner) async {
      await callPlanner('GET', const ['projects', 'demo', 'plans'], open: planner.open);
      return kept.spans.removeLast().attributes;
    }

    final named = await ended(
      await _Traced.start(
        status: 404,
        type: 'application/problem+json',
        body: '{"type":"urn:porelo-planner:NotFound","detail":"no plan of Anna","parameters":{}}',
      ),
    );
    expect(named[TraceKey.httpStatus], 404);
    expect(named[TraceKey.errorType], 'NotFound');
    expect(named[TraceKey.callOutcome], 'NotFound');
    expect(named.values.join(' '), isNot(contains('Anna')));

    final unnamed = await ended(await _Traced.start(status: 500, body: 'broken'));
    expect(unnamed[TraceKey.errorType], 'Http500');
    expect(unnamed[TraceKey.callOutcome], 'Http500');

    final unreadable = await ended(await _Traced.start(status: 502, type: 'application/problem+json', body: 'broken'));
    expect(unreadable[TraceKey.callOutcome], 'Http502');
  });

  // Harm: a window that sends no telemetry marks its requests, so the planner takes them for traced ones.
  test('without a listener no request carries a trace', () async {
    final planner = await _Traced.start();
    await callPlanner('GET', const ['projects', 'demo', 'plans'], open: planner.open);
    expect(planner.got.single, ('/projects/demo/plans', null, null));
  });

  // Harm: a span that stays open for as long as the page is shown, or every later reconnection told as the press's.
  test('a stream\'s span ends when it is open, and a stream opened again stands apart from the press', () async {
    final kept = _kept();
    final (planner, source) = await startedSources(backoff: const Duration(milliseconds: 5));
    final streams = <StreamController<List<int>>>[];
    planner.routes['GET /plans/events'] = () {
      final stream = StreamController<List<int>>();
      streams.add(stream);
      return HttpReply.raw(
        200,
        utf8.encode(': open\n\n'),
        headers: {'content-type': 'text/event-stream'},
        more: stream.stream,
      );
    };

    final watch = Trace.action('plans/open', () => PlansWatch(source.connection, () {}, (_) {}));
    addTearDown(watch.close);
    await untilHolds(() => kept.spans.length == 1, 'the span of the open stream ended');
    unawaited(streams.single.close());
    await untilHolds(() => kept.spans.length == 2, 'the stream opened again');

    final [first, second] = kept.spans;
    expect([first.name, second.name], everyElement('/plans/events'));
    expect(first.failed, isFalse);
    expect(second.context.traceId, isNot(first.context.traceId));
  });
}

import 'dart:async';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/http_sources.dart';

import 'package:porelo_planning/src/plans.dart';

import 'support/http_planner.dart';

void main() {
  // Harm: the window's factors never reaching the limits of the planner's calls.
  test('the limits of the source follow their groups\' factors', () async {
    final limits = PlanningLimits(services: 2, retries: 0.5);
    final source = HttpSources(() => Completer<Socket>().future, limits: limits);
    addTearDown(source.close);

    expect(source.connection.limits, limits, reason: 'the factors each board made from it follows');
    expect(source.connection.timeout, const Duration(seconds: 60), reason: 'a request, times services');
    expect(source.connection.writeTimeout, const Duration(minutes: 4), reason: 'a write, times services');
    expect(source.connection.backoff, const Duration(milliseconds: 500), reason: 'the first wait, times retries');
    expect(source.connection.backoffMost, const Duration(seconds: 15), reason: 'the longest wait, times retries');
    expect(source.connection.silence, const Duration(seconds: 45), reason: 'built on the planner\'s keep-alive, fixed');
    expect(source.connection.loadStale, const Duration(seconds: 20), reason: 'built on the planner\'s progress, fixed');
  });

  // Harm: the window's own call to the planner, an idea or a stage result, held at the default limits on a computer
  // whose factors ask for shorter ones, or longer, so the person waits past what they set or is cut off before it.
  test('the window\'s call waits for its answer as long as the services factor says', () async {
    final limits = PlanningLimits(services: 0.1);
    final planner = HttpPlanner();
    await planner.start();
    addTearDown(planner.stop);
    final held = Completer<HttpReply>();
    addTearDown(() => held.complete(HttpReply(204)));
    planner.routes['POST /projects/demo/moves'] = () => held.future;

    final unanswered = await refusalOf(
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

    final refusal = await refusalOf(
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
}

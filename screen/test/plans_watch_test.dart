import 'dart:async';
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plans/plans_read.dart';
import 'package:porelo_planning/src/plans/plans_watch.dart';
import 'package:porelo_planning/src/shared/client.dart';

import 'support/http_planner.dart';

/// One `plans` event as the planner sends it.
List<int> _plansEvent(int number) => utf8.encode('event:plans\nid:$number\ndata:{"number":$number}\n\n');

/// The planner's plans and its stream of their changes, one controller per connection the source opened.
class _Planner {
  _Planner(this.planner) {
    planner.routes['GET /plans'] = () {
      reads++;
      return HttpReply(200, {'plans': <Object>[]});
    };
    planner.routes['GET /plans/events'] = () {
      if (refusals.isNotEmpty) return refusals.removeAt(0);
      final stream = StreamController<List<int>>();
      opened.add(stream);
      return HttpReply.raw(200, const [], headers: {'content-type': 'text/event-stream'}, more: stream.stream);
    };
  }

  final HttpPlanner planner;
  final opened = <StreamController<List<int>>>[];

  /// The answers the next asks for the stream get before one is opened.
  final refusals = <HttpReply>[];
  int reads = 0;

  int get asked => planner.targets.where((target) => target == 'GET /plans/events').length;
}

Future<(_Planner, PlanningPlans, void Function())> _following({bool disposed = true}) async {
  final (planner, source) = await startedSources(backoff: const Duration(milliseconds: 50));
  final served = _Planner(planner);
  final plans = PlanningPlans(() => source.planner);
  if (disposed) addTearDown(plans.dispose);
  return (served, plans, source.close);
}

/// Whether the window let go of [stream]: the planner sees a closed socket only when it writes, as it does with each
/// keep-alive, so one is written on each look.
bool _letGo(StreamController<List<int>> stream) {
  if (stream.hasListener) stream.add(utf8.encode(': keep-alive\n\n'));
  return !stream.hasListener;
}

/// Waits long enough for a read or a connection the code under test should not make.
Future<void> _quiet() => Future<void>.delayed(const Duration(milliseconds: 300));

void main() {
  // Harm: a change made between the list's read and the stream's start is missed, a change or those made while the
  // stream was broken are missed, or a keep-alive reads the list.
  test('each event reads the list once, the first of each connection included', () async {
    final (served, plans, _) = await _following();
    await plans.read();
    expect(served.reads, 1);
    await untilHolds(() => served.opened.length == 1, 'the stream after the first read');
    served.opened.single.add(_plansEvent(1));
    await untilHolds(() => served.reads == 2, 'the read for the first event');
    served.opened.single.add(utf8.encode(': keep-alive\n\n'));
    await _quiet();
    expect(served.reads, 2, reason: 'a keep-alive reads nothing');

    served.opened.single.add(_plansEvent(2));
    await untilHolds(() => served.reads == 3, 'the read after a change');

    await served.opened.single.close();
    await untilHolds(() => served.opened.length == 2, 'the stream opened again');
    served.opened.last.add(_plansEvent(2));
    await untilHolds(() => served.reads == 4, 'the read after the stream was opened again');
    await _quiet();
    expect(served.reads, 4, reason: 'read once after the stream was opened again');
  });

  // Harm: a planner that is stopping or whose record does not answer ends the following for good.
  test('a stream the planner answers with a server fault is opened again', () async {
    final (served, plans, _) = await _following();
    served.refusals.add(
      HttpReply.problem('InstallationUnreadable', const {}, 'The installation cannot be read now.', 503),
    );
    await plans.read();
    await untilHolds(() => served.opened.length == 1, 'the stream after the refusal');
    expect(served.asked, 2, reason: 'asked again after the fault');
  });

  // Harm: the window asks again and again for a stream the planner refuses until the person acts.
  test('a refusal waiting cannot mend stops the stream until a read of the list succeeds', () async {
    final (served, plans, _) = await _following();
    served.refusals.add(HttpReply.problem('PlansNeedHomeserver', const {}, 'Plans need the homeserver.', 403));
    await plans.read();
    await untilHolds(() => served.asked == 1, 'the ask for the stream');
    await _quiet();
    expect(served.asked, 1, reason: 'not asked again after a refusal waiting cannot mend');

    await plans.read();
    await untilHolds(() => served.opened.length == 1, 'the stream after a read that succeeded');
    expect(served.asked, 2, reason: 'asked once more');
  });

  // Harm: the reason the planner names for the stream is lost, so nothing can tell the person what to do about it.
  test('a refusal of the stream is passed on with the name, parameters and words the planner gave', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /plans/events'] = () =>
        HttpReply.problem('PlansNeedHomeserver', const {'project': 'demo'}, 'Plans need the homeserver.', 403);
    final passed = <Object>[];
    final watch = PlansWatch(source.connection, () {}, passed.add);
    addTearDown(watch.close);

    await untilHolds(() => passed.isNotEmpty, 'the refusal passed on');

    final refusal = passed.single as PlanningRefusal;
    expect((refusal.name, refusal.description), ('PlansNeedHomeserver', 'Plans need the homeserver.'));
    expect(refusal.parameters, {'project': 'demo'});
  });

  // Harm: a stream stays open after the plans or the connection closed, holding a socket of the window's.
  test('the stream is closed with the plans, and with its connection', () async {
    final (served, plans, _) = await _following(disposed: false);
    await plans.read();
    await untilHolds(() => served.opened.length == 1, 'the stream');
    plans.dispose();
    await untilHolds(() => _letGo(served.opened.first), 'the stream closed with the plans');

    final (other, again, close) = await _following();
    await again.read();
    await untilHolds(() => other.opened.length == 1, 'the stream of the other plans');
    close();
    await untilHolds(() => _letGo(other.opened.single), 'the stream closed with its connection');
    await _quiet();
    expect(other.asked, 1, reason: 'not opened again after its connection closed');
  });

  // Harm: each read of the plans opens a stream of its own, so the planner holds one for each.
  test('reads of the plans follow one stream', () async {
    final (served, plans, _) = await _following();
    await plans.read();
    await plans.read();
    await untilHolds(() => served.opened.length == 1, 'the stream');
    await plans.read();
    await _quiet();
    expect(served.asked, 1, reason: 'one stream for every read');
  });
}

import 'dart:io';

import 'package:porelo_block/trace.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlannerContract;

import '../client.dart';

/// The span of one request to the planner. It is named by the route as the contract has it, so neither a project's nor
/// an item's name is in it, and it says of a failure the refusal's name alone.
class PlannerSpan {
  PlannerSpan._(String method, String route)
    : _span = Trace.start(
        route,
        kind: TraceKind.client,
        attributes: {TraceKey.target: 'planner', TraceKey.httpMethod: method, TraceKey.urlTemplate: route},
      );

  /// The request of the contract's call [name].
  factory PlannerSpan.of(String name, {required String method}) =>
      PlannerSpan._(method, PlannerContract.calls.where((call) => call.name == name).firstOrNull?.target ?? _unknown);

  /// The request [method] on the path of [segments], which stands for the contract's call with the most fixed segments
  /// it fits.
  factory PlannerSpan.at(String method, List<String> segments) {
    var route = _unknown;
    var most = -1;
    for (final call in PlannerContract.calls) {
      if (call.method != method) continue;
      final parts = call.target.substring(1).split('/');
      if (parts.length != segments.length) continue;
      final fixed = [
        for (final (index, part) in parts.indexed)
          if (!part.startsWith('{')) part == segments[index],
      ];
      if (fixed.contains(false) || fixed.length <= most) continue;
      most = fixed.length;
      route = call.target;
    }
    return PlannerSpan._(method, route);
  }

  /// The route of a request the contract does not name.
  static const _unknown = '/unknown';

  final TraceSpan _span;

  /// Runs [body], which sends the request, so that it goes on in this span.
  T run<T>(T Function() body) => _span.run(body);

  /// Says which status the planner answered.
  void answered(int status) => _span.set(TraceKey.httpStatus, status);

  /// Ends it, once: with [error] as a failure.
  void end([Object? error]) {
    final name = switch (error) {
      null => null,
      PlanningRefusal(:final name) => name,
      _ => '${error.runtimeType}',
    };
    _span.set(TraceKey.callOutcome, name ?? 'ok');
    if (name != null) _span.set(TraceKey.errorType, name);
    _span.end(error: error);
  }

  /// Runs [ask] in this span and ends it with the future it answers; [failure] gives the refusal an error stands for,
  /// and [refused] the one an answer stands for.
  Future<T> around<T>(
    Future<T> Function() ask, {
    Object Function(Object error)? failure,
    Object? Function(T answer)? refused,
  }) async {
    try {
      final answer = await run(ask);
      end(refused?.call(answer));
      return answer;
    } on Object catch (error) {
      end(failure?.call(error) ?? error);
      rethrow;
    }
  }

  /// Opens one of the planner's event streams with [open] and gives it to [follow]. The span ends once the stream is
  /// open. A stream opened again, and what any stream brings, is work nobody asked for now and stands apart, as [watch].
  static Future<T> stream<S, T>(
    String name, {
    required String watch,
    required bool again,
    required Future<S> Function(PlannerSpan span) open,
    required Future<T> Function(S response) follow,
    required Object Function(Object error) failure,
  }) async {
    Future<S> opened() {
      final span = PlannerSpan.of(name, method: 'GET');
      return span.around(() => open(span), failure: failure);
    }

    final response = await (again ? Trace.apart(watch, opened) : opened());
    return Trace.apart(watch, () => follow(response));
  }

  /// Names the running span to the planner in [request], so that the planner's own work stands under it.
  static void name(HttpClientRequest request) {
    final at = Trace.current;
    if (at == null) return;
    request.headers.set('traceparent', at.traceparent);
    if (at.tracestate case final state?) request.headers.set('tracestate', state);
  }
}

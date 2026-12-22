/// The mark on a running issue's bar whose time passed its size's 80th percentile.
library;

import 'package:porelo_contracts_planner/planner.dart' show PlanEvent;

import 'plan_durations.dart';
import 'plan_events.dart';
import 'plan_read.dart';

/// A running issue past its size's 80th percentile: that percentile and how long it has run.
class PlanLate {
  /// Takes the percentile and the time run.
  const PlanLate(this.p80, this.running);

  /// The 80th percentile of the issue's size in its repository, else in the project.
  final Duration p80;

  /// How long the issue has run.
  final Duration running;
}

/// The late mark of [placed] at [now], or null. An issue at work, or at its gate with its Build running, counts as
/// running. It started at the earlier of its placement's start and the start of the stretch the plan's [events] show
/// it running in: from the first placement at work after one of neither kind, its start, else its time. Where the
/// planner no longer keeps the first events, [keptFrom] is the time of the first kept one: a group the kept events
/// never place outside work has run at least since then. A task started anew without a placement of another kind
/// between counts as one stretch. An issue to come or done, of a size the [durations] do not measure, or with no
/// start known has none.
PlanLate? planLate(
  PlanPlaced placed,
  List<PlanEvent> events,
  PlanDurations durations,
  DateTime now, {
  DateTime? keptFrom,
}) {
  const running = {'AT_WORK', 'WAITS_AT_GATE'};
  if (!running.contains(placed.answer.reason.code)) return null;
  final repository = placed.answer.repository;
  final size = placed.answer.size;
  if (repository == null || size == null) return null;
  final p80 = durations.p80(repository, size);
  if (p80 == null) return null;
  DateTime? stretch = keptFrom;
  for (final event in events) {
    if (event.kind != 'PLACED' || event.subject != placed.answer.group) continue;
    if (!running.contains(event.reason.code)) {
      stretch = null;
    } else if (stretch == null && event.reason.code == 'AT_WORK') {
      stretch = DateTime.tryParse(event.change['start'] ?? '')?.toUtc() ?? event.time;
    }
  }
  final placedStart = placed.start;
  final started = switch ((placedStart, stretch)) {
    (final a?, final b?) => a.isBefore(b) ? a : b,
    (final a?, null) => a,
    (null, final b?) => b,
    (null, null) => null,
  };
  if (started == null) return null;
  final ran = now.difference(started);
  return ran > p80 ? PlanLate(p80, ran) : null;
}

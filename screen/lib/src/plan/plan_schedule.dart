/// The draft's own scheduling: lays a plan's groups again onto its lanes when the person changes the sub-agents or
/// the stories' order, as the planner would, so the picture shows what the change does. It is a list scheduler: in
/// the stories' order, each group whose needs are laid goes into the earliest gap of its lane's rows that is long
/// enough and starts once every group it needs has ended (an early delivery is a sub-issue of its own); a sub-agent
/// takes a tenth longer than the agent itself. The planner computes the real plan; nothing here is saved.
library;

import 'plan_read.dart';

/// How much longer a sub-agent takes than the agent itself.
const planSubAgentFactor = 1.1;

/// [plan] laid again with [subLanes] as each lane's sub-agents and the stories in [rank]'s order; each group keeps
/// its lane, its needs and its length on the agent itself.
PlanRead planSchedule(PlanRead plan, {required Map<String, List<String>> subLanes, required List<String> rank}) {
  final placed = [
    for (final p in plan.placements)
      if (p.start != null && p.end != null) p,
  ];
  if (placed.isEmpty) return plan;
  final begin = placed.map((p) => p.start!).reduce((a, b) => a.isBefore(b) ? a : b);
  Duration own(PlanPlaced p) {
    final length = p.end!.difference(p.start!);
    return p.subLane == null ? length : length * (1 / planSubAgentFactor);
  }

  int priority(PlanPlaced p) {
    final index = rank.indexOf(p.story);
    return index < 0 ? rank.length : index;
  }

  final byGroup = {for (final p in placed) p.group: p};
  // Each row's taken spans, in time order.
  final rows = <(String, String?), List<(DateTime, DateTime, String)>>{};
  for (final lane in {for (final p in placed) p.lane}) {
    rows[(lane, null)] = [];
    for (final sub in subLanes[lane] ?? const <String>[]) {
      rows[(lane, sub)] = [];
    }
  }
  final laid = <String, PlanPlaced>{};
  final cause = <String, String?>{};
  final waiting = [...placed]
    ..sort((a, b) {
      final byRank = priority(a).compareTo(priority(b));
      return byRank != 0 ? byRank : a.start!.compareTo(b.start!);
    });
  var order = 0;
  while (waiting.isNotEmpty) {
    // The first group in the order whose needs and own sub-issues' steps are all laid; a need outside the plan
    // counts as met.
    final next = waiting.firstWhere(
      (p) =>
          p.needs.every((n) => laid.containsKey(n) || !byGroup.containsKey(n)) &&
          !waiting.any((w) => w.parent == p.group),
      orElse: () => waiting.first,
    );
    waiting.remove(next);
    var ready = begin;
    String? readyBy;
    for (final need in next.needs) {
      final source = laid[need];
      if (source == null) continue;
      if (source.end!.isAfter(ready)) {
        ready = source.end!;
        readyBy = need;
      }
    }
    // An issue's remaining work stays on the row of its sub-issues' steps, after them.
    final steps = [
      for (final l in laid.values)
        if (l.parent == next.group) l,
    ];
    // A step another agent works pins nothing: the issue goes to its own lane's best row.
    final onLane = steps.where((step) => step.lane == next.lane).firstOrNull;
    final pinned = onLane == null ? null : (onLane.lane, onLane.subLane);
    for (final step in steps) {
      if (step.end!.isAfter(ready)) {
        ready = step.end!;
        readyBy = step.group;
      }
    }
    // The row of its lane where it starts first; the agent's own row before a sub-agent's on a tie.
    (String, String?)? bestRow;
    DateTime? bestStart;
    String? bestBefore;
    for (final MapEntry(key: row, value: spans) in rows.entries) {
      if (row.$1 != next.lane || (pinned != null && row != pinned)) continue;
      final length = row.$2 == null ? own(next) : own(next) * planSubAgentFactor;
      var at = ready;
      String? before;
      for (final (from, until, group) in spans) {
        if (!at.add(length).isAfter(from)) break;
        if (until.isAfter(at)) {
          at = until;
          before = group;
        }
      }
      if (bestStart == null || at.isBefore(bestStart)) {
        bestRow = row;
        bestStart = at;
        bestBefore = before;
      }
    }
    final row = bestRow!;
    final start = bestStart!;
    final length = row.$2 == null ? own(next) : own(next) * planSubAgentFactor;
    final end = start.add(length);
    rows[row]!
      ..add((start, end, next.group))
      ..sort((a, b) => a.$1.compareTo(b.$1));
    final blocked = readyBy != null && start == ready;
    cause[next.group] = blocked ? readyBy : bestBefore;
    final issue = _issue(next);
    order++;
    laid[next.group] = next.moved(
      lane: next.lane,
      subLane: row.$2,
      start: start,
      end: end,
      order: order,
      reasonCode: blocked ? 'BLOCKED_BY' : (bestBefore != null ? 'LANE_BUSY' : 'LANE_FREE'),
      reasonText: blocked
          ? 'Waits for ${byGroup[readyBy]!.title}. $issue.'
          : (bestBefore != null
                ? 'Waits for the group before it on its row. $issue.'
                : 'No other group could start. $issue.'),
      critical: false,
    );
  }
  // The critical path: from the latest end back through what each group waited for.
  final critical = <String>{};
  String? at = laid.values.reduce((a, b) => a.end!.isAfter(b.end!) ? a : b).group;
  while (at != null && critical.add(at)) {
    at = cause[at];
  }
  final placements = [
    for (final p in plan.placements)
      if (laid[p.group] case final l?)
        l.moved(lane: l.lane, subLane: l.subLane, start: l.start!, end: l.end!, critical: critical.contains(l.group))
      else
        p,
  ];
  final ends = <String, DateTime>{};
  for (final p in placements) {
    if (p.end case final end?) {
      final known = ends[p.story];
      if (known == null || end.isAfter(known)) ends[p.story] = end;
    }
  }
  return PlanRead(
    id: plan.id,
    name: plan.name,
    revision: plan.revision,
    subAgentsMost: plan.subAgentsMost,
    state: plan.state,
    stories: [
      for (final story in plan.stories)
        if (ends[story.story] case final end?) planBuiltAt(story, end) else story,
    ],
    placements: placements,
  );
}

/// [story] built at [end].
PlanStoryEnd planBuiltAt(PlanStoryEnd story, DateTime end) => story.built(end);

/// The issue a group's reason names last, as the plan wrote it.
String _issue(PlanPlaced placed) =>
    RegExp(r'[a-z0-9-]+#[0-9]+').allMatches(placed.reasonText).map((m) => m.group(0)!).lastOrNull ?? placed.group;

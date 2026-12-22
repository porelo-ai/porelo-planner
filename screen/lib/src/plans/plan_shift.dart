/// How far each story's built end moved from the end the plan promised it when it joined, and the plan's event that
/// moved it last.
library;

import 'package:porelo_contracts_planner/planner.dart' show PlanEvent;

import 'plan_events.dart';
import 'plan_read.dart';

/// A story's shift: its baseline end, its end now, the difference and the event that moved it last.
class PlanStoryShift {
  /// Takes the story's two ends and the event.
  const PlanStoryShift({
    required this.story,
    required this.baseline,
    required this.end,
    required this.event,
    required this.wide,
  });

  /// The story.
  final String story;

  /// The end the plan promised it when it joined.
  final DateTime baseline;

  /// When it is built now.
  final DateTime end;

  /// The plan's last event that named the story, one of its issues or steps, or the whole plan; null when none did.
  final PlanEvent? event;

  /// Whether [event] moved every story, such as a new story order, so the events section names it once.
  final bool wide;

  /// The end now less the baseline end: positive when the story is late, negative when early.
  Duration get difference => end.difference(baseline);

  /// [difference] in whole minutes, rounded, as the shift is shown.
  int get minutes => (difference.inSeconds / 60).round();

  /// Whether the story is built at least a minute after its baseline end.
  bool get late => minutes > 0;
}

/// The shift of [story] among the plan's [stories], from the plan's [events] oldest first, where an event whose
/// subject is the plan [planId] moves every story; null while the story has no baseline.
PlanStoryShift? planStoryShift(PlanStoryEnd story, List<PlanEvent> events, Set<String> stories, String planId) {
  final baseline = story.baseline;
  final end = story.end;
  if (baseline == null || end == null) return null;
  PlanEvent? last;
  for (final event in events) {
    if (event.subject == planId || event.storyIn(stories) == story.story) last = event;
  }
  return PlanStoryShift(
    story: story.story,
    baseline: baseline,
    end: end,
    event: last,
    wide: last != null && last.subject == planId,
  );
}

/// The events about the plan [planId] as a whole, which move every story, each once, oldest first.
List<PlanEvent> planWideEvents(List<PlanEvent> events, String planId) => [
  for (final event in events)
    if (event.subject == planId) event,
];

/// The plan's events as the planner's getPlanEvents answers them, page by page: what the screen reads of an event
/// beyond its members, and the read of every page.
library;

import 'package:porelo_contracts_planner/planner.dart' show PlanEvent, PlanEvents;

import '../shared/client.dart';

/// What the screen reads of an event beyond its members.
extension PlanEventView on PlanEvent {
  /// When it was made; a [FormatException] where the planner's text is no time.
  DateTime get time => DateTime.tryParse(at)?.toUtc() ?? (throw const FormatException('at is not a time'));

  /// The story among the plan's [stories] the event is about: the `story` its change names, else the story its
  /// subject's group or story id names; null for an event about the plan as a whole or something of no story.
  String? storyIn(Set<String> stories) {
    final named = change['story'];
    if (named != null) return named;
    final first = planEventStory(subject);
    return stories.contains(first) ? first : null;
  }

  /// What the event is about in words: the whole plan [planId], else its subject, after its story among the plan's
  /// [stories] where the subject does not name it.
  String about(Set<String> stories, String planId) {
    if (subject == planId) return 'Whole plan';
    final story = storyIn(stories);
    return story == null || subject.startsWith('$story:') || subject == story ? subject : '$story · $subject';
  }
}

/// What the screen reads of a page of events beyond its members.
extension PlanEventsPageView on PlanEvents {
  /// Throws a [FormatException] where an event has no time to be shown at.
  void check() {
    for (final event in events) {
      event.time;
    }
  }
}

/// The plan's events read whole, and the revision they start at when the planner no longer keeps the first ones.
class PlanEventList {
  /// Takes the events and where they start.
  const PlanEventList(this.events, this.startsAt);

  /// Every event the planner keeps, oldest first.
  final List<PlanEvent> events;

  /// The oldest kept revision when the planner no longer keeps the first events; null when the list is whole.
  final int? startsAt;
}

/// The story a group or a story id names: the first part of `<story>:<issue>`, `<story>:<issue>:<sub-issue>` or an
/// old `<story>:<repository>` group; null for an empty subject.
String? planEventStory(String subject) {
  final story = subject.split(':').first;
  return story.isEmpty ? null : story;
}

/// Reads every page of the plan's events through [page], which answers the page from a revision, the first from 1.
/// An answer RevisionGone starts the list again at the oldest kept revision and says so; a page whose next revision
/// does not move on is refused as `BadAnswer`.
Future<PlanEventList> planEventsAll(Future<PlanEvents> Function(int since) page) async {
  final events = <PlanEvent>[];
  int? startsAt;
  var since = 1;
  while (true) {
    final PlanEvents read;
    try {
      read = await page(since);
    } on PlanningRefusal catch (refusal) {
      final oldest = refusal.parameters['oldest'];
      if (refusal.name != 'RevisionGone' || oldest is! int || startsAt != null) rethrow;
      startsAt = oldest;
      since = oldest;
      events.clear();
      continue;
    }
    events.addAll(read.events);
    final next = read.next;
    if (next == null) return PlanEventList(events, startsAt);
    if (next <= since || (read.events.isNotEmpty && next <= read.events.last.revision)) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a page of plan events that does not move on');
    }
    since = next;
  }
}

/// The plan's events as the planner's getPlanEvents answers them, page by page, read strictly: a member the screen
/// needs that is missing or of another type refuses the whole page with a [FormatException] naming it.
library;

import '../shared/client.dart';

/// One change of the plan.
class PlanEventRead {
  /// Reads one event as the planner sends it.
  PlanEventRead.from(Map<String, dynamic> json)
    : revision = _int(json, 'revision'),
      at = _time(json, 'at'),
      kind = _string(json, 'kind'),
      maker = _string(_object(json['maker'], 'maker'), 'kind'),
      reason = _string(_object(json['reason'], 'reason'), 'text'),
      reasonCode = _string(_object(json['reason'], 'reason'), 'code'),
      rule = json['rule'] is String ? json['rule'] as String : null,
      subject = _string(json, 'subject'),
      change = {
        for (final MapEntry(:key, :value) in _object(json['change'], 'change').entries)
          if (value is String) key: value,
      };

  /// The plan's revision the change made.
  final int revision;

  /// When it was made.
  final DateTime at;

  /// Its kind, such as `PLACED` or `INPUT_CHANGED`.
  final String kind;

  /// Who made it, by kind: the person, the deputy, the assistant, a task, the planner or outside.
  final String maker;

  /// Why, in words.
  final String reason;

  /// Why, by its code, such as `AT_WORK` for a group placed while its task works.
  final String reasonCode;

  /// The work rule or right it was made under, where one applies.
  final String? rule;

  /// What it is about, by its id: a group, a story or the plan.
  final String subject;

  /// What changed, as members of strings.
  final Map<String, String> change;

  /// The story among the plan's [stories] the event is about: the `story` its change names, else the story its
  /// subject's group or story id names; null for an event about the plan as a whole or something of no story.
  String? storyIn(Set<String> stories) {
    final named = change['story'];
    if (named != null) return named;
    final first = planEventStory(subject);
    return stories.contains(first) ? first : null;
  }
}

/// One page of the plan's events, with the revision to ask from for the next; absent on the last page.
class PlanEventsPage {
  /// Reads one page as the planner sends it.
  PlanEventsPage.from(Map<String, dynamic> json)
    : events = [
        for (final event in switch (json['events']) {
          final List<dynamic> list => list,
          _ => throw const FormatException('events is not a list'),
        })
          PlanEventRead.from(_object(event, 'event')),
      ],
      next = switch (json['next']) {
        null => null,
        final int next => next,
        _ => throw const FormatException('next is not a number'),
      };

  /// The page's events, oldest first.
  final List<PlanEventRead> events;

  /// The revision the next page starts at.
  final int? next;
}

/// The plan's events read whole, and the revision they start at when the planner no longer keeps the first ones.
class PlanEventList {
  /// Takes the events and where they start.
  const PlanEventList(this.events, this.startsAt);

  /// Every event the planner keeps, oldest first.
  final List<PlanEventRead> events;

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
Future<PlanEventList> planEventsAll(Future<PlanEventsPage> Function(int since) page) async {
  final events = <PlanEventRead>[];
  int? startsAt;
  var since = 1;
  while (true) {
    final PlanEventsPage read;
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

Map<String, dynamic> _object(Object? value, String name) =>
    value is Map<String, dynamic> ? value : throw FormatException('$name is not an object');

String _string(Map<String, dynamic> json, String name) => switch (json[name]) {
  final String value => value,
  _ => throw FormatException('$name is not a string'),
};

int _int(Map<String, dynamic> json, String name) =>
    json[name] is int ? json[name] as int : throw FormatException('$name is not a number');

DateTime _time(Map<String, dynamic> json, String name) =>
    DateTime.tryParse(_string(json, name))?.toUtc() ?? (throw FormatException('$name is not a time'));

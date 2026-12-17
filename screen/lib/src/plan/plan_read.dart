/// A project's plan as the planner's getPlan answers it with its placements, read strictly: a member the screen needs
/// that is missing or of another type refuses the whole answer with a [FormatException] naming it.
library;

import 'plan_durations.dart';
import 'plan_events.dart';

/// A source that reads a project's plan offers this beside `PlanningSource`.
abstract interface class PlanningPlan {
  /// The plan of [project] as last computed, with its placements.
  Future<PlanRead> readPlan(String project);

  /// One page of the plan's events of [project] from the revision [since], 1 and on; a revision the planner no longer
  /// keeps is refused as `RevisionGone` with the oldest kept revision in its `oldest` parameter.
  Future<PlanEventsPage> readPlanEvents(String project, {required int since});

  /// The 80th percentile of the minutes finished issues of each size took, per repository and for the project, as
  /// the planner's view `durations` answers them; empty where the planner measured none.
  Future<PlanDurations> readDurations(String project);

  /// Gives the running plan of [project] the person's [name], on the plan's revision [seen] the person saw; answers
  /// the plan without its placements. A stale [seen] is refused as `PlanChanged`, a name outside its rules as
  /// `InvalidInput`.
  Future<PlanRead> renamePlan(String project, String name, int seen);

  /// Sets the order of the running plan's stories of [project] to [stories], on the plan's revision [seen]; the
  /// planner places the plan anew, which a read then answers. A stale [seen] is refused as `PlanChanged`.
  Future<void> orderPlan(String project, List<String> stories, int seen);
}

/// The plan read: its id, state, stories and placements.
class PlanRead {
  const PlanRead({
    required this.id,
    this.name,
    this.revision = 0,
    required this.state,
    required this.stories,
    required this.placements,
    this.subAgentsMost = const {},
  });

  /// Reads getPlan's answer.
  factory PlanRead.from(Map<String, dynamic> json) {
    final placements = _list(json, 'placements', optional: true);
    return PlanRead(
      id: _string(json, 'id'),
      name: _optional(json, 'name'),
      revision: _int(json, 'revision'),
      state: _string(json, 'state'),
      stories: [for (final story in _list(json, 'stories')) PlanStoryEnd.from(_object(story, 'stories[]'))],
      placements: [for (final placement in placements) PlanPlaced.from(_object(placement, 'placements[]'))],
      subAgentsMost: {
        for (final lane in _list(json, 'lanes', optional: true))
          _string(_object(lane, 'lanes[]'), 'lane'):
              (_object(lane, 'lanes[]')['subAgentsMost'] as num?)?.toInt() ??
              (throw const FormatException('lanes[].subAgentsMost is missing')),
      },
    );
  }

  final String id;

  /// The plan's name as the person gave it, or null while it has none.
  final String? name;

  /// The revision of the plan's last event, which a rename sends back as seen.
  final int revision;

  /// Each lane's most sub-agents from the plan's last analysis; empty before a first one.
  final Map<String, int> subAgentsMost;

  /// This plan with [name] or [revision] in place of its own, as a rename answers them.
  PlanRead copy({String? name, int? revision}) => PlanRead(
    id: id,
    name: name ?? this.name,
    revision: revision ?? this.revision,
    state: state,
    stories: stories,
    placements: placements,
    subAgentsMost: subAgentsMost,
  );

  /// DRAFT, RUNNING or ENDED.
  final String state;

  final List<PlanStoryEnd> stories;

  /// In the plan's order.
  final List<PlanPlaced> placements;
}

/// A story of the plan: when it is built, the end its estimates give.
class PlanStoryEnd {
  const PlanStoryEnd({
    required this.story,
    required this.end,
    this.title,
    this.link,
    this.baseline,
    this.alone = false,
  });

  /// A story's ends, or an issue of no story's, which the plan names by `issue` instead of `story`.
  factory PlanStoryEnd.from(Map<String, dynamic> json) {
    // The plan names exactly one of the two; an entry naming both breaks the contract.
    if (json['story'] != null && json['issue'] != null) {
      throw const FormatException('a plan story names both story and issue');
    }
    final alone = json['story'] == null && json['issue'] != null;
    return PlanStoryEnd(
      story: _string(json, alone ? 'issue' : 'story'),
      end: _time(json, 'endByEstimates'),
      title: _optional(json, 'title'),
      link: _link(json),
      baseline: json['baseline'] == null ? null : _time(_object(json['baseline'], 'baseline'), 'end'),
      alone: alone,
    );
  }

  /// The story, or for an issue of no story that issue, which owns its group `<issue>` as a story owns `<story>:<issue>`.
  final String story;

  /// Whether [story] is an issue of no story.
  final bool alone;

  /// Its short name: a story's number, or an issue of no story's reference without the repositories' common `porelo-`.
  String get short =>
      alone ? (story.startsWith('porelo-') ? story.substring('porelo-'.length) : story) : story.split('#').last;

  /// Its title, where the plan names it.
  final String? title;

  /// The story on the tracker, where the plan names it.
  final Uri? link;

  /// When it is built.
  final DateTime end;

  /// The end the plan promised it when it joined, frozen then; absent before it joined.
  final DateTime? baseline;

  /// This story built at [end].
  PlanStoryEnd built(DateTime end) =>
      PlanStoryEnd(story: story, end: end, title: title, link: link, baseline: baseline, alone: alone);
}

/// One group's place: its lane (the agent), its sub-lane (the agent's sub-agent), why it stands there and its times.
class PlanPlaced {
  const PlanPlaced({
    required this.group,
    required this.lane,
    required this.subLane,
    required this.repository,
    required this.kind,
    required this.order,
    required this.reasonCode,
    required this.reasonText,
    required this.start,
    required this.end,
    this.needs = const [],
    this.parent,
    this.step,
    this.critical = false,
    this.issueTitle,
    this.size,
    this.priority,
    this.link,
  });

  factory PlanPlaced.from(Map<String, dynamic> json) {
    final reason = _object(json['reason'], 'reason');
    return PlanPlaced(
      group: _string(json, 'group'),
      lane: _string(json, 'lane'),
      subLane: _optional(json, 'subLane'),
      repository: _optional(json, 'repository'),
      kind: _string(json, 'kind'),
      order: _int(json, 'order'),
      reasonCode: _string(reason, 'code'),
      reasonText: _string(reason, 'text'),
      start: json['start'] == null ? null : _time(json, 'start'),
      end: json['end'] == null ? null : _time(json, 'end'),
      needs: [
        for (final need in _list(json, 'needs', optional: true))
          need is String ? need : throw const FormatException('needs[] is not a group'),
      ],
      parent: _optional(json, 'parent'),
      step: _optional(json, 'step'),
      issueTitle: _optional(json, 'title'),
      size: _optional(json, 'size'),
      priority: _optional(json, 'priority'),
      link: _link(json),
      critical: switch (json['critical']) {
        null => false,
        final bool critical => critical,
        _ => throw const FormatException('critical is not true or false'),
      },
    );
  }

  /// `<story>:<issue>` for an issue of a story, `<issue>` for an issue of no story, and `<story>:<issue>:<sub-issue>` or
  /// `<issue>:<sub-issue>` for a sub-issue placed as a step of its issue; a group `<story>:<repository>` of an older
  /// plan, with `:2` and on for a later one, still reads.
  final String group;
  final String lane;
  final String? subLane;
  final String? repository;
  final String kind;
  final int order;
  final String reasonCode;
  final String reasonText;
  final DateTime? start;
  final DateTime? end;

  /// The groups it waits for.
  final List<String> needs;

  /// Where it is a sub-issue placed as a step of its own: its parent issue's group, and the step in short.
  final String? parent;
  final String? step;

  /// Whether it is on the critical path.
  final bool critical;

  /// The title of its issue, where the plan names it.
  final String? issueTitle;

  /// Its issue's size, XS to XL, and priority, where the plan names them.
  final String? size;
  final String? priority;

  /// Its issue on the tracker, where the plan names it.
  final Uri? link;

  /// This group on [lane] and [subLane] from [start] to [end], as the draft's drag places it.
  PlanPlaced moved({
    required String lane,
    required String? subLane,
    required DateTime start,
    required DateTime end,
    int? order,
    String? reasonCode,
    String? reasonText,
    bool? critical,
  }) => PlanPlaced(
    group: group,
    lane: lane,
    subLane: subLane,
    repository: repository,
    kind: kind,
    order: order ?? this.order,
    reasonCode: reasonCode ?? this.reasonCode,
    reasonText: reasonText ?? this.reasonText,
    start: start,
    end: end,
    needs: needs,
    critical: critical ?? this.critical,
    issueTitle: issueTitle,
    parent: parent,
    step: step,
    size: size,
    priority: priority,
    link: link,
  );

  /// The owner of the group: its story, or for a group of an issue of no story that issue itself.
  String get story => group.split(':').first;

  /// The issue the reason names last, without the repositories' common `porelo-`, else the group.
  String get title {
    final match = RegExp(r'[a-z0-9-]+#[0-9]+').allMatches(reasonText).map((m) => m.group(0)!).toList();
    // A group without a tracker reference names its issue last; a step names its issue's group as its parent.
    final issue = match.isNotEmpty ? match.last : (parent ?? group).split(':').last;
    final short = issue.startsWith('porelo-') ? issue.substring('porelo-'.length) : issue;
    return step == null ? short : '$short · $step';
  }

  /// Whether it waits for something other than its lane.
  bool get waits => !const {'AT_WORK', 'LANE_FREE', 'LANE_BUSY'}.contains(reasonCode);
}

/// The link [json] names, an absolute http or https address, or null where it names none.
Uri? _link(Map<String, dynamic> json) {
  final text = _optional(json, 'link');
  if (text == null) return null;
  final link = Uri.tryParse(text);
  if (link == null || !link.isAbsolute || !const {'http', 'https'}.contains(link.scheme)) {
    throw const FormatException('link is not an http or https address');
  }
  return link;
}

Map<String, dynamic> _object(Object? value, String name) =>
    value is Map<String, dynamic> ? value : throw FormatException('$name is not an object');

List<Object?> _list(Map<String, dynamic> json, String name, {bool optional = false}) => switch (json[name]) {
  final List<Object?> list => list,
  null when optional => const [],
  _ => throw FormatException('$name is not a list'),
};

String _string(Map<String, dynamic> json, String name) => switch (json[name]) {
  final String text when text.isNotEmpty => text,
  _ => throw FormatException('$name is not a text'),
};

String? _optional(Map<String, dynamic> json, String name) => json[name] == null ? null : _string(json, name);

int _int(Map<String, dynamic> json, String name) =>
    json[name] is int ? json[name] as int : throw FormatException('$name is not a whole number');

DateTime _time(Map<String, dynamic> json, String name) =>
    DateTime.tryParse(_string(json, name))?.toUtc() ?? (throw FormatException('$name is not a time'));

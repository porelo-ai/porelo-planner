/// A project's plan as the planner's getPlan answers it with its placements, read strictly: a member the screen needs
/// that is missing or of another type refuses the whole answer with a [FormatException] naming it.
library;

import 'plan_draft.dart';
import 'plan_durations.dart';
import 'plan_events.dart';

/// A source that reads a project's plans offers this beside `PlanningSource`; every plan but the one [readPlan] picks
/// is named by its id.
abstract interface class PlanningPlan {
  /// The plan of [project] the screen shows, as last computed, with its placements: the plan [plan] where one is named,
  /// else of the plans the planner lists the newest running one, else the newest. A project without a plan, and a plan
  /// named that the project does not hold, are refused as `NoPlan`.
  Future<PlanRead> readPlan(String project, {String? plan});

  /// One page of the events of the plan [plan] of [project] from the revision [since], 1 and on; a revision the
  /// planner no longer keeps is refused as `RevisionGone` with the oldest kept revision in its `oldest` parameter.
  Future<PlanEventsPage> readPlanEvents(String project, String plan, {required int since});

  /// The 80th percentile of the minutes finished issues of each size took, per repository and for the project, as
  /// the planner's view `durations` answers them; empty where the planner measured none.
  Future<PlanDurations> readDurations(String project);

  /// Gives the running plan [plan] of [project] the person's [name], on the plan's revision [seen] the person saw;
  /// answers the plan without its placements. A stale [seen] is refused as `PlanChanged`, a name outside its rules as
  /// `InvalidInput`, a plan that no longer runs as `NoPlan`.
  Future<PlanRead> renamePlan(String project, String plan, String name, int seen);

  /// Ends the running plan [plan] of [project], seen at its revision [seen], as the person decides, and answers the
  /// plan as it then stands. A stale [seen] is refused as `PlanChanged`, a plan that no longer runs as `NoPlan`.
  Future<PlanRead> endPlan(String project, String plan, int seen);

  /// Sets the order of the running plan [plan] of [project] to [issues], each named by its group (`<story>:<issue>`,
  /// or `<issue>` for an issue of no story; a sub-issue's step goes with its issue and is not named), on the plan's
  /// revision [seen]; the plan is placed anew, which a read then answers. A stale [seen] is refused as `PlanChanged`.
  /// An issue the plan holds and [issues] leaves out is taken out of the plan by the mock; the planner keeps it and
  /// places it after the issues [issues] names.
  Future<void> orderPlan(String project, String plan, List<String> issues, int seen);

  /// Sets the inputs of the running plan [plan] of [project] that [inputs] names, each other one staying as it is, on
  /// the plan's revision [seen]; the planner places the plan anew, which a read then answers. A stale [seen] is
  /// refused as `PlanChanged`, sub-agents above [planMostSubAgents] or a lane the plan does not know as `InvalidInput`.
  Future<void> setPlanInputs(String project, String plan, PlanInputsSet inputs, int seen);

  /// Makes a new draft of [project] of [issues], in the person's order, under an id the planner makes, and answers it
  /// with its open checks; [issues] may be empty. An issue named twice is refused as `InvalidSettings`.
  Future<PlanDraft> createDraft(String project, List<PlanDraftIssue> issues);

  /// The draft [plan] of [project] with its open checks. A plan the project does not hold, one that is no draft and a
  /// deleted draft are refused as `NoPlan`.
  Future<PlanDraft> readDraft(String project, String plan);

  /// Makes [issues] the issues of the draft [plan] of [project], in the person's order, on the draft's revision [seen],
  /// and answers the draft with its open checks. A stale [seen] is refused as `PlanChanged`, an issue named twice as
  /// `InvalidSettings`, a draft that is gone as `NoPlan`.
  Future<PlanDraft> putDraft(String project, String plan, List<PlanDraftIssue> issues, int seen);

  /// Deletes the draft [plan] of [project] seen at its revision [seen]; nothing on the board changes. A stale [seen] is
  /// refused as `PlanChanged`, a draft that is gone as `NoPlan`.
  Future<void> deleteDraft(String project, String plan, int seen);

  /// Every plan the planner of this machine keeps, of every project it plans here: running, drafted and ended, each
  /// once with its figures. Without the Matrix homeserver it is refused as `PlansNeedHomeserver`.
  Future<PlansList> readPlans();

  /// Releases the draft [plan] of [project], seen at its revision [seen], into a running plan of its own, and answers
  /// it with what became of the order of each of its stories and issues of no story. A plan that is no draft and a
  /// draft that is gone are refused as `NoPlan`, a stale [seen] as `PlanChanged`, a draft of no issue as `DraftEmpty`,
  /// a draft with a check open as `DraftNotReady` naming its checks.
  Future<PlanReleased> releasePlan(String project, String plan, int seen);
}

/// The most sub-agents a lane has, as the planner takes them in the plan's inputs.
const planMostSubAgents = 4;

/// The inputs a change of the running plan sets, as setPlanInputs takes them; one left null stays as it is.
class PlanInputsSet {
  const PlanInputsSet({this.subAgents, this.wip, this.end, this.tokens});

  /// The sub-agents per lane, by the lane as the placements name it.
  final Map<String, int>? subAgents;

  /// The most tasks at work at once.
  final int? wip;

  /// When the plan ends at the latest.
  final DateTime? end;

  /// The usage bound in tokens in total, cache reads included.
  final int? tokens;

  /// Whether it sets nothing.
  bool get isEmpty => subAgents == null && wip == null && end == null && tokens == null;

  /// Its members as setPlanInputs's request names them, without `seen`.
  Map<String, Object> toJson() => {
    'subAgents': ?subAgents,
    'wip': ?wip,
    if (end case final end?) 'end': end.toUtc().toIso8601String(),
    if (tokens case final tokens?) 'usage': {'tokens': tokens},
  };
}

/// Every plan of the machine as the planner's `GET /plans` answers it.
class PlansList {
  const PlansList(this.plans);

  /// Reads the answer of `GET /plans`: `{"plans": [PlanSummary, ...]}`.
  factory PlansList.from(Map<String, dynamic> json) =>
      PlansList([for (final plan in _list(json, 'plans')) PlanSummary.from(_object(plan, 'plans[]'))]);

  final List<PlanSummary> plans;

  /// The projects the plans belong to, each once.
  Set<String> get projects => {for (final plan in plans) plan.project};
}

/// One plan of the machine with its figures, as listPlans's `PlanSummary` names them.
///
/// Its form: `id`, `name` (absent while it has none), `state` (`RUNNING`, `DRAFT` or `ENDED`), `project`, `revision`,
/// `stories` (each `{story | issue, title?}`: a story, or an issue of no story, its title absent while the planner
/// holds no board), `issues`, `built` (how many of them are built; absent while the planner holds no board),
/// `bounds` (`{end, tokens}`; a draft's are those the work rules give now), `started` (absent for a draft), `ended`
/// and `endedReason` (`{code, text}`, for an ended plan alone), `timeUsed` (the share of its time used, 0 to 1;
/// absent for a draft), `tokensUsed` (absent for a draft and wherever it is not known whole, never 0 for that),
/// `needsYou`, `lanes` (each `{lane, subAgentsMost}`) and `checks` (a draft's open checks, each `{code, text}`; absent
/// for a plan that is no draft and while the planner holds no board).
class PlanSummary {
  const PlanSummary({
    required this.id,
    this.name,
    required this.state,
    required this.project,
    required this.revision,
    this.stories = const [],
    this.issues = 0,
    this.built,
    this.started,
    this.ended,
    this.end,
    this.tokens,
    this.timeUsed,
    this.tokensUsed,
    this.needsYou = 0,
    this.lanes = const [],
    this.endedReason,
    this.checks,
  });

  factory PlanSummary.from(Map<String, dynamic> json) {
    final bounds = _object(json['bounds'], 'bounds');
    final reason = json['endedReason'] == null ? null : _object(json['endedReason'], 'endedReason');
    double? share(String name) => switch (json[name]) {
      null => null,
      final num value when value >= 0 && value <= 1 => value.toDouble(),
      _ => throw FormatException('$name is not a share from 0 to 1'),
    };
    return PlanSummary(
      id: _string(json, 'id'),
      name: _optional(json, 'name'),
      state: switch (_string(json, 'state')) {
        final state when const {'RUNNING', 'DRAFT', 'ENDED'}.contains(state) => state,
        final state => throw FormatException('state $state is not RUNNING, DRAFT or ENDED'),
      },
      project: _string(json, 'project'),
      revision: _int(json, 'revision'),
      stories: [for (final story in _list(json, 'stories')) PlanSummaryStory.from(_object(story, 'stories[]'))],
      issues: _int(json, 'issues'),
      built: json['built'] == null ? null : _int(json, 'built'),
      started: json['started'] == null ? null : _time(json, 'started'),
      ended: json['ended'] == null ? null : _time(json, 'ended'),
      end: _time(bounds, 'end'),
      tokens: _int(bounds, 'tokens'),
      timeUsed: share('timeUsed'),
      tokensUsed: json['tokensUsed'] == null ? null : _int(json, 'tokensUsed'),
      needsYou: _int(json, 'needsYou'),
      lanes: [
        for (final lane in _list(json, 'lanes'))
          PlanSummaryLane(
            lane: _string(_object(lane, 'lanes[]'), 'lane'),
            subAgentsMost: _int(_object(lane, 'lanes[]'), 'subAgentsMost'),
          ),
      ],
      endedReason: reason == null ? null : PlanSummaryReason.from(reason),
      checks: json['checks'] == null
          ? null
          : [for (final check in _list(json, 'checks')) PlanSummaryReason.from(_object(check, 'checks[]'))],
    );
  }

  final String id;

  /// The name the person gave it, or null while it has none.
  final String? name;

  /// RUNNING, DRAFT or ENDED.
  final String state;

  final String project;

  /// The revision of its last event, which a release sends back as seen.
  final int revision;

  /// Its stories, then its issues of no story.
  final List<PlanSummaryStory> stories;

  /// How many issues it holds.
  final int issues;

  /// How many of them are built; null while the planner holds no board, which is never shown as 0.
  final int? built;

  /// When it started, none for a draft; when it ended, for an ended plan alone.
  final DateTime? started;
  final DateTime? ended;

  /// Its bounds: when it ends at the latest and its usage bound in tokens.
  final DateTime? end;
  final int? tokens;

  /// The share of its time used, 0 to 1; null for a draft.
  final double? timeUsed;

  /// The tokens its tasks used; null where not known whole, which is never shown as 0.
  final int? tokensUsed;

  /// How many of its project's items that need the person its scope holds.
  final int needsYou;

  /// Each lane's answer from its last analysis; empty before one.
  final List<PlanSummaryLane> lanes;

  /// Why it ended, by its code and in the planner's words; null for a plan that did not end.
  final PlanSummaryReason? endedReason;

  /// A draft's open checks, each by its code and in the planner's words: empty once they are settled, null for a plan
  /// that is no draft and while the planner holds no board.
  final List<PlanSummaryReason>? checks;

  /// Its name, or `Plan <id>` while it has none.
  String get title => name ?? 'Plan $id';

  bool get isRunning => state == 'RUNNING';
  bool get isDraft => state == 'DRAFT';
  bool get isEnded => state == 'ENDED';

  /// The share of its usage bound its tasks used, 0 to 1 and over; null where either is unknown.
  double? get tokensShare {
    final used = tokensUsed;
    final bound = tokens;
    return used == null || bound == null || bound == 0 ? null : used / bound;
  }
}

/// The codes of a draft's checks, as the planner's draft check names them; a reader shows the words of any other.
const planCheckCodes = {
  'NO_PLAN_FIELD',
  'NOT_ON_BOARD',
  'NOT_IN_STORY',
  'NOT_IN_BACKLOG',
  'NO_ESTIMATE',
  'DEPENDENCY_OUTSIDE',
  'HELD_BY_PLAN',
};

/// A reason of a plan of the machine, a draft's check or why it ended: a fixed code and the planner's words.
class PlanSummaryReason {
  const PlanSummaryReason({required this.code, required this.text});

  /// Reads `{code, text}`.
  factory PlanSummaryReason.from(Map<String, dynamic> json) =>
      PlanSummaryReason(code: _string(json, 'code'), text: _string(json, 'text'));

  final String code;
  final String text;
}

/// A story of a plan of the machine, or an issue of no story it holds: exactly one of [story] and [issue].
class PlanSummaryStory {
  const PlanSummaryStory({this.story, this.issue, this.title})
    : assert((story == null) != (issue == null), 'a story or an issue of no story');

  /// Reads `{story, title}` or `{issue, title}`; one naming both or neither refuses the answer.
  factory PlanSummaryStory.from(Map<String, dynamic> json) {
    final story = _optional(json, 'story');
    final issue = _optional(json, 'issue');
    if ((story == null) == (issue == null)) {
      throw const FormatException('stories[] names neither or both of story and issue');
    }
    return PlanSummaryStory(story: story, issue: issue, title: _optional(json, 'title'));
  }

  /// The story, or null for an issue of no story.
  final String? story;

  /// The issue of no story, or null for a story.
  final String? issue;

  /// Its title on the board; null while the planner holds no board or no such item.
  final String? title;

  /// The story's id, else the issue's.
  String get id => story ?? issue!;

  /// Its number, as its id ends in it.
  String get short => id.split('#').last;
}

/// A lane of a plan of the machine, its agent's, with the most sub-agents its last analysis named.
class PlanSummaryLane {
  const PlanSummaryLane({required this.lane, required this.subAgentsMost});

  final String lane;
  final int subAgentsMost;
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
    this.endBound,
    this.tokens,
  });

  /// Reads getPlan's answer.
  factory PlanRead.from(Map<String, dynamic> json) {
    final state = _string(json, 'state');
    final placements = [
      for (final placement in _list(json, 'placements', optional: true))
        PlanPlaced.from(_object(placement, 'placements[]')),
    ];
    return PlanRead(
      id: _string(json, 'id'),
      name: _optional(json, 'name'),
      revision: _int(json, 'revision'),
      state: state,
      stories: [
        for (final story in _list(json, 'stories'))
          PlanStoryEnd.from(_object(story, 'stories[]'))._shownIn(placements, draft: state == 'DRAFT'),
      ],
      placements: placements,
      subAgentsMost: {
        for (final lane in _list(json, 'lanes', optional: true))
          _string(_object(lane, 'lanes[]'), 'lane'):
              (_object(lane, 'lanes[]')['subAgentsMost'] as num?)?.toInt() ??
              (throw const FormatException('lanes[].subAgentsMost is missing')),
      },
      endBound: switch (json['bounds']) {
        null => null,
        final Object bounds when _object(bounds, 'bounds')['end'] == null => null,
        final Object bounds => _time(_object(bounds, 'bounds'), 'end'),
      },
      tokens: switch (json['bounds']) {
        null => null,
        final Object bounds when _object(bounds, 'bounds')['tokens'] == null => null,
        final Object bounds => _int(_object(bounds, 'bounds'), 'tokens'),
      },
    );
  }

  final String id;

  /// When the last issue with a time ends; null while none has one.
  DateTime? get built => [
    for (final placed in placements)
      if (!placed.untimed) placed.end!,
  ].fold(null, (a, b) => a == null || b.isAfter(a) ? b : a);

  /// What [built] leaves out, in words that follow it: the issues without a time; null where each has its time.
  String? get leftOut {
    final untimed = placements.where((placed) => placed.untimed).length;
    return untimed == 0 ? null : 'not counting $untimed ${untimed == 1 ? 'issue' : 'issues'} without a time';
  }

  /// The stories, and issues of no story, with an issue that has no estimate: their ends count only what is estimated.
  Set<String> get partlyEstimated => {
    for (final placed in placements)
      if (placed.unestimated) placed.story,
  };

  /// The plan's name as the person gave it, or null while it has none.
  final String? name;

  /// The revision of the plan's last event, which a rename sends back as seen.
  final int revision;

  /// Each lane's most sub-agents from the plan's last analysis; empty before a first one.
  final Map<String, int> subAgentsMost;

  /// When the plan ends at the latest and its usage bound in tokens, as its bounds name them; null where the answer
  /// names no bounds.
  final DateTime? endBound;
  final int? tokens;

  /// This plan with [name] or [revision] in place of its own, as a rename answers them.
  PlanRead copy({String? name, int? revision}) => PlanRead(
    id: id,
    name: name ?? this.name,
    revision: revision ?? this.revision,
    state: state,
    stories: stories,
    placements: placements,
    subAgentsMost: subAgentsMost,
    endBound: endBound,
    tokens: tokens,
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

  /// When it is built; null while no end is forecast.
  final DateTime? end;

  /// The end the plan promised it when it joined, frozen then; absent before it joined.
  final DateTime? baseline;

  /// This story as a plan of [placements] shows it: without an end where the planner answers the plan's own in place of
  /// a forecast, and in a [draft], which promised nothing yet, without a baseline.
  PlanStoryEnd _shownIn(List<PlanPlaced> placements, {required bool draft}) {
    final own = placements.where((placed) => placed.story == story);
    final estimated = own.where((placed) => !placed.unestimated);
    final forecast = draft
        ? estimated.isNotEmpty && estimated.every((placed) => placed.end != null)
        : own.isEmpty || estimated.isNotEmpty;
    return PlanStoryEnd(
      story: story,
      end: forecast ? end : null,
      title: title,
      link: link,
      baseline: draft ? null : baseline,
      alone: alone,
    );
  }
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
    this.unestimated = false,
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
      critical: _flag(json, 'critical'),
      unestimated: _flag(json, 'unestimated'),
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

  /// Whether its issue has no estimate: it counts zero minutes, so its times say only when its turn comes.
  final bool unestimated;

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
    unestimated: unestimated,
    issueTitle: issueTitle,
    parent: parent,
    step: step,
    size: size,
    priority: priority,
    link: link,
  );

  /// The owner of the group: its story, or for a group of an issue of no story that issue itself.
  String get story => group.split(':').first;

  /// The group of its issue: its own, or for a sub-issue's step its parent issue's, which the plan's order names.
  String get issueGroup => parent ?? group;

  /// The issue the reason names last, without the repositories' common `porelo-`, else the group.
  String get title {
    final match = RegExp(r'[a-z0-9-]+#[0-9]+').allMatches(reasonText).map((m) => m.group(0)!).toList();
    // A group without a tracker reference names its issue last; a step names its issue's group as its parent.
    final issue = match.isNotEmpty ? match.last : (parent ?? group).split(':').last;
    final short = issue.startsWith('porelo-') ? issue.substring('porelo-'.length) : issue;
    return step == null ? short : '$short · $step';
  }

  /// Whether it has no time to show: none was forecast, or its issue has no estimate and its bar would have no width.
  bool get untimed => switch ((start, end)) {
    (final start?, final end?) => unestimated && !end.isAfter(start),
    _ => true,
  };

  /// Why it has no time, in short: no estimate, what holds it, or both.
  String get untimedWords => [
    if (unestimated) 'no estimate',
    if (start == null || end == null)
      switch (reasonCode) {
        'BLOCKED_BY' => 'waits, no time',
        'WAITS_AT_GATE' => 'at its gate',
        _ => unestimated ? null : 'no time yet',
      },
  ].nonNulls.join(', ');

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

bool _flag(Map<String, dynamic> json, String name) => switch (json[name]) {
  null => false,
  final bool flag => flag,
  _ => throw FormatException('$name is not true or false'),
};

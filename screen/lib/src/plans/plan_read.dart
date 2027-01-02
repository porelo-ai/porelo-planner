/// What the screen reads of a plan and of the machine's plans beyond their members, and the plan as its picture draws
/// it. A time, a link or a state the screen cannot show refuses the whole answer with a [FormatException] naming it.
library;

import 'package:porelo_block/porelo_block.dart' show weakerProtectionWords;
import 'package:porelo_contracts_planner/planner.dart'
    show
        Plan,
        PlanDone,
        PlanInputs,
        PlanInputsRequest,
        PlanLane,
        PlanPlacement,
        PlanPlacementTask,
        PlanPreview,
        PlanSeen,
        PlanState,
        PlanStory,
        PlanSummary,
        PlanSummaryState,
        PlanSummaryStory,
        PlanVariant,
        PlansList;

import '../shared/reading.dart';
import '../shared/shown_names.dart';
import 'plan_deputy.dart';

/// The most sub-agents a lane has, as the planner takes them in the plan's inputs.
const planMostSubAgents = 4;

/// What the screen reads of the inputs a change of the running plan sets beyond their members.
extension PlanInputsRequestView on PlanInputsRequest {
  /// Whether it sets nothing.
  bool get isEmpty =>
      issueOrder == null && subAgents == null && wip == null && end == null && usage == null && storyBounds == null;

  /// These inputs sent on the plan's revision [revision] in place of the one they were chosen at.
  PlanInputsRequest seenAt(int revision) => PlanInputsRequest(
    issueOrder: issueOrder,
    subAgents: subAgents,
    wip: wip,
    end: end,
    usage: usage,
    storyBounds: storyBounds,
    seen: PlanSeen(revision: revision),
  );
}

/// [at] as a request names a time.
String planTimeText(DateTime at) => at.toUtc().toIso8601String();

const _months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/// The name of a draft without one, made at [made]: `Draft of Dec 22, 11:21` in the time of the person's computer, with
/// the year where it is not that of [now], and with its [seconds] where the minute does not tell it apart.
String draftMadeTitle(DateTime made, {DateTime? now, bool seconds = false}) {
  final at = made.toLocal();
  String two(int value) => value.toString().padLeft(2, '0');
  final year = at.year == (now ?? DateTime.now()).toLocal().year ? '' : ', ${at.year}';
  final second = seconds ? ':${two(at.second)}' : '';
  return 'Draft of ${_months[at.month - 1]} ${at.day}$year, ${two(at.hour)}:${two(at.minute)}$second';
}

/// What the screen reads of the machine's plans beyond their members.
extension PlansListView on PlansList {
  /// The name of [plan] of this list, a draft without one told apart from the others by [draftTitle].
  String titleOf(PlanSummary plan, {DateTime? now}) => switch (plan.madeAt) {
    final made? when plan.isDraft && plan.name == null => draftTitle(plan.project, plan.id, made, now: now),
    _ => plan.title,
  };

  /// The name of the draft [id] of [project], which has none and was made at [made]: with its seconds where another
  /// such draft of the project would have the same name.
  String draftTitle(String project, String id, DateTime made, {DateTime? now}) {
    final title = draftMadeTitle(made, now: now);
    final same = plans.any(
      (other) =>
          other.isDraft &&
          other.name == null &&
          other.project == project &&
          other.id != id &&
          other.madeAt != null &&
          draftMadeTitle(other.madeAt!, now: now) == title,
    );
    return same ? draftMadeTitle(made, now: now, seconds: true) : title;
  }

  /// The projects the plans belong to, each once.
  Set<String> get projects => {for (final plan in plans) plan.project};

  /// Throws a [FormatException] where a plan has what its row cannot show.
  void check() {
    for (final plan in plans) {
      plan.check();
    }
  }
}

/// What the screen reads of a plan of the machine beyond its members.
extension PlanSummaryView on PlanSummary {
  /// Its name; while it has none, a draft's by when it was made and `Plan <id>` for every other.
  String get title =>
      name ??
      switch (madeAt) {
        _ when !isDraft => 'Plan $id',
        final made? => draftMadeTitle(made),
        null => 'Draft',
      };

  bool get isRunning => state == PlanSummaryState.running;
  bool get isDraft => state == PlanSummaryState.draft;
  bool get isEnded => state == PlanSummaryState.ended;

  /// When it was made, for a draft alone.
  DateTime? get madeAt => _timeOf(made, 'made');

  /// When it started, none for a draft; when it ended, for an ended plan alone.
  DateTime? get startedAt => _timeOf(started, 'started');
  DateTime? get endedAt => _timeOf(ended, 'ended');

  /// When it ends at the latest.
  DateTime get endsAt => _time(bounds.end, 'end');

  /// The share of its usage bound its tasks used, 0 to 1 and over; null where either is unknown.
  double? get tokensShare {
    final used = tokensUsed;
    return used == null || bounds.tokens == 0 ? null : used / bounds.tokens;
  }

  /// Throws a [FormatException] where its state is none the page knows, a time is no time, the share of its time used
  /// lies outside 0 to 1, or one of its stories names neither or both of story and issue.
  void check() {
    if (!isRunning && !isDraft && !isEnded) throw FormatException('state $state is not RUNNING, DRAFT or ENDED');
    madeAt;
    startedAt;
    endedAt;
    endsAt;
    if (timeUsed case final share? when !(share >= 0 && share <= 1)) {
      throw const FormatException('timeUsed is not a share from 0 to 1');
    }
    if (stories.any((each) => (each.story == null) == (each.issue == null))) {
      throw const FormatException('stories[] names neither or both of story and issue');
    }
  }
}

/// What the screen reads of a story of a plan of the machine, or of an issue of no story it holds, beyond its members.
extension PlanSummaryStoryView on PlanSummaryStory {
  /// The story's id, else the issue's.
  String get id => story ?? issue!;
}

/// What the screen reads of a plan beyond its members.
extension PlanFacts on Plan {
  /// When it ends at the latest.
  DateTime get endsAt => _time(bounds.end, 'end');

  /// Each lane's most sub-agents from its last analysis; empty before a first one.
  Map<String, int> get subAgentsMost => {for (final lane in lanes ?? const <PlanLane>[]) lane.lane: lane.subAgentsMost};
}

/// What the screen reads of a preview beyond its members.
extension PlanPreviewView on PlanPreview {
  /// Throws a [FormatException] where an end names neither or both of story and issue, or a time is no time.
  void check() {
    for (final end in ends) {
      if ((end.story == null) == (end.issue == null)) {
        throw const FormatException('ends[] names neither or both of story and issue');
      }
      _time(end.endByEstimates, 'endByEstimates');
      _timeOf(end.endWithEveryIssueAtP80, 'endWithEveryIssueAtP80');
    }
  }
}

/// What the screen reads of a variant beyond its members.
extension PlanVariantView on PlanVariant {
  /// When it was kept.
  DateTime get keptAt => _time(at, 'at');

  /// Throws a [FormatException] where an end names neither or both of story and issue, or a time is no time.
  void check() {
    keptAt;
    _timeOf(inputs.end, 'end');
    for (final end in ends) {
      if ((end.story == null) == (end.issue == null)) {
        throw const FormatException('ends[] names neither or both of story and issue');
      }
      _time(end.endByEstimates, 'endByEstimates');
      _timeOf(end.endWithEveryIssueAtP80, 'endWithEveryIssueAtP80');
    }
  }
}

/// A plan as its picture draws it: the planner's [answer] with one bar for each of its issues and the ends of its
/// stories as they are shown.
class PlanRead {
  /// Draws [answer]; a time or a link in it that is none is a [FormatException].
  factory PlanRead(Plan answer) {
    answer.endsAt;
    // The picture draws one bar per issue: the steps beside its build stretch its issue's bar and are no bar of their
    // own, and a kind not known is left out.
    final placed = answer.placements ?? const <PlanPlacement>[];
    // A story and an issue stand in one picture, so none is named by a short name another one has too.
    final names = shownNames([
      for (final story in answer.stories) (story.story ?? story.issue ?? '', story.shortName),
      for (final placement in placed)
        if (placement.kind == 'GROUP') (_ownIssue(placement), placement.shortName),
      // An issue built and then reworked has one each, and one in rework is placed too: it is named once.
      for (final MapEntry(key: issue, value: name) in {
        for (final done in answer.done ?? const <PlanDone>[]) done.group.split(':').last: done.shortName,
      }.entries)
        if (!placed.any((placement) => placement.kind == 'GROUP' && _ownIssue(placement) == issue)) (issue, name),
    ]);
    final read = [
      for (final placement in placed)
        PlanPlaced(placement, name: names[_ownIssue(placement)], of: names[placement.issue]),
    ];
    final steps = [
      for (final placed in read)
        if (_stepKinds.contains(placed.answer.kind) && placed.answer.parent != null) placed,
    ];
    final issueOf = {for (final step in steps) step.answer.group: step.answer.parent!};
    final groups = [
      for (final placed in read)
        if (placed.answer.kind == 'GROUP') placed,
    ];
    final placements = [
      for (final placed in groups) placed._stretchedOver(_stepsOf(placed, groups, steps))._needing(issueOf),
    ];
    return PlanRead._(
      answer,
      [
        for (final story in answer.stories)
          PlanStoryEnd._shownIn(story, placements, names, draft: answer.state == PlanState.draft),
      ],
      placements,
      [for (final done in answer.done ?? const <PlanDone>[]) PlanBuilt(done, name: names[done.group.split(':').last])],
      answer.deputy == null ? null : PlanDeputyRead(answer.deputy!),
    );
  }

  const PlanRead._(this.answer, this.stories, this.placements, this.done, this.deputy);

  /// The plan as the planner answered it.
  final Plan answer;

  final List<PlanStoryEnd> stories;

  /// One bar for each issue, in the plan's order.
  final List<PlanPlaced> placements;

  /// The work that is done, each over the time it was built: the chart alone draws it, and nothing of it is counted,
  /// moved or taken out.
  final List<PlanBuilt> done;

  /// The plan's deputy; null where the project has none.
  final PlanDeputyRead? deputy;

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

  /// [inputs] as this plan can take them: without the issues, the stories and the lanes it no longer has, which the
  /// planner refuses in a preview.
  PlanInputs fitting(PlanInputs inputs) {
    // A sub-issue placed as a step is an issue of the plan too, named after its issue in its group.
    final issues = {
      for (final placement in answer.placements ?? const <PlanPlacement>[]) placement.group.split(':').last,
    };
    final owners = {for (final story in answer.stories) ?story.story};
    final lanes = {
      for (final placement in answer.placements ?? const <PlanPlacement>[]) placement.lane,
      for (final lane in answer.lanes ?? const <PlanLane>[]) lane.lane,
    };
    return PlanInputs(
      issueOrder: inputs.issueOrder?.where(issues.contains).toList(),
      subAgents: inputs.subAgents == null
          ? null
          : {
              for (final MapEntry(key: lane, value: most) in inputs.subAgents!.entries)
                if (lanes.contains(lane)) lane: most,
            },
      wip: inputs.wip,
      end: inputs.end,
      usage: inputs.usage,
      storyBounds: inputs.storyBounds == null
          ? null
          : {
              for (final MapEntry(key: story, value: bound) in inputs.storyBounds!.entries)
                if (owners.contains(story)) story: bound,
            },
    );
  }

  /// This plan with the name and the revision [renamed] has, as a rename answers it without its placements.
  PlanRead named(Plan renamed) => PlanRead._(
    Plan.fromJson({...answer.toJson(), 'name': ?(renamed.name ?? answer.name), 'revision': renamed.revision}),
    stories,
    placements,
    done,
    deputy,
  );
}

/// A story of the plan as the picture shows it: the planner's [answer] with the ends that are shown.
class PlanStoryEnd {
  /// Shows [answer] built at [end], where one is forecast, against the [baseline] it was promised, where it was.
  /// One that names neither or both of story and issue, or a link that is none, is a [FormatException].
  PlanStoryEnd(this.answer, {required this.end, required this.baseline, String? name})
    : short = name ?? answer.shortName ?? answer.story ?? answer.issue ?? '' {
    if ((answer.story == null) == (answer.issue == null)) {
      throw const FormatException('a plan story names neither or both of story and issue');
    }
    link;
  }

  /// [answer] as a plan of [placements] shows it: without an end where the planner answers the plan's own in place of
  /// a forecast or an end older than the work still placed, and in a [draft], which promised nothing yet, without a
  /// baseline.
  factory PlanStoryEnd._shownIn(
    PlanStory answer,
    List<PlanPlaced> placements,
    Map<String, String> names, {
    required bool draft,
  }) {
    final end = _time(answer.endByEstimates, 'endByEstimates');
    final baseline = _time(answer.baseline.end, 'end');
    final own = placements.where((placed) => placed.story == (answer.story ?? answer.issue));
    final estimated = own.where((placed) => !placed.unestimated);
    final forecast = draft
        ? estimated.isNotEmpty && estimated.every((placed) => placed.end != null)
        : own.isEmpty || estimated.isNotEmpty;
    // The planner keeps the last end it knew while work of the story has no time; what starts after it proves it old.
    final old = estimated.any((placed) => placed.start?.isAfter(end) ?? false);
    return PlanStoryEnd(
      answer,
      end: forecast && !old ? end : null,
      baseline: draft ? null : baseline,
      name: names[answer.story ?? answer.issue],
    );
  }

  /// The story as the planner answered it.
  final PlanStory answer;

  /// When it is built; null while no end is forecast.
  final DateTime? end;

  /// The end the plan promised it when it joined, frozen then; null in a draft.
  final DateTime? baseline;

  /// The story, or for an issue of no story that issue, which owns its group `<issue>` as a story owns `<story>:<issue>`.
  String get story => answer.story ?? answer.issue!;

  /// Whether [story] is an issue of no story.
  bool get alone => answer.story == null;

  /// How the picture names it: by its short name, or by the whole id where it has none or shares it with another one
  /// shown.
  final String short;

  /// The story on the tracker, where the plan names it.
  Uri? get link => _link(answer.link);
}

/// The kinds of the steps beside an issue's build, as the planner names them; another kind is not known and left out.
const _stepKinds = {'PLAN_READING', 'CODE_READING', 'VM_RUN', 'PUSH', 'FORGE_BUILD', 'PIN_RAISE'};

/// The steps whose time a group's bar takes: an issue's own, but where sub-issues are worked first its plan's reading,
/// which its first sub-issue's bar takes instead, so no bar covers another on the issue's row.
List<PlanPlaced> _stepsOf(PlanPlaced placed, List<PlanPlaced> groups, List<PlanPlaced> steps) {
  bool reading(PlanPlaced step) => step.answer.kind == 'PLAN_READING';
  final parent = placed.answer.parent;
  if (parent == null) {
    final subs = groups.any((other) => other.answer.parent == placed.answer.group);
    return [
      for (final step in steps)
        if (step.answer.parent == placed.answer.group && !(subs && reading(step))) step,
    ];
  }
  final siblings = [
    for (final other in groups)
      if (other.answer.parent == parent && other.start != null) other,
  ]..sort((a, b) => a.start!.compareTo(b.start!));
  if (siblings.isEmpty || siblings.first.answer.group != placed.answer.group) {
    return const [];
  }
  return [
    for (final step in steps)
      if (step.answer.parent == parent && reading(step)) step,
  ];
}

/// The issue [placement] itself places: for a sub-issue placed as a step that sub-issue, which its group names last.
String _ownIssue(PlanPlacement placement) =>
    placement.parent != null && placement.kind == 'GROUP' ? placement.group.split(':').last : placement.issue;

/// One issue's done work as the chart draws it: the planner's [answer] over the time its task worked.
class PlanBuilt {
  /// Draws [answer]; a time in it that is none is a [FormatException].
  PlanBuilt(this.answer, {String? name})
    : name = name ?? answer.shortName ?? answer.group.split(':').last,
      start = _time(answer.start, 'start'),
      end = _time(answer.end, 'end');

  /// The work as the planner answered it.
  final PlanDone answer;

  /// How the picture names its issue.
  final String name;

  final DateTime start;
  final DateTime end;

  /// The owner of its group: its story, or that issue itself for one of no story.
  String get story => answer.group.split(':').first;
}

/// One issue's bar: the planner's [answer] for its group, with its times, needs and critical path as they are drawn.
class PlanPlaced {
  /// Draws [answer]; what is not given stands as the answer has it. A time or a link in it that is none is a
  /// [FormatException].
  PlanPlaced(
    this.answer, {
    String? name,
    String? of,
    List<String>? needs,
    DateTime? start,
    DateTime? end,
    bool? critical,
  }) : name = name ?? answer.shortName ?? _ownIssue(answer),
       of = of ?? answer.issue,
       needs = needs ?? answer.needs ?? const [],
       start = start ?? _timeOf(answer.start, 'start'),
       end = end ?? _timeOf(answer.end, 'end'),
       critical = critical ?? answer.critical ?? false {
    link;
  }

  /// The group as the planner placed it. Its `group` is `<story>:<issue>` for an issue of a story, `<issue>` for an
  /// issue of no story, and `<story>:<issue>:<sub-issue>` or `<issue>:<sub-issue>` for a sub-issue placed as a step of
  /// its issue; a group `<story>:<repository>` of an older plan, with `:2` and on for a later one, still reads.
  final PlanPlacement answer;

  /// How the picture names its issue: by its short name, or by the whole id where it has none or shares it with another
  /// one shown.
  final String name;

  /// How the picture names the issue it belongs to: for a sub-issue placed as a step its parent, else its own.
  final String of;

  /// From the first of its steps' starts to the last of their ends; null while it has none.
  final DateTime? start;
  final DateTime? end;

  /// The groups it waits for, a step beside an issue's build read as that issue.
  final List<String> needs;

  /// Whether it, or a step beside its build, is on the critical path.
  final bool critical;

  /// What is to say of each of its tasks that runs or ran with a weaker protection, with the task's name before it where
  /// there are several; empty where none does or none started.
  late final List<String> weaker = _weaker();

  List<String> _weaker() {
    final said = [
      for (final task in answer.tasks ?? const <PlanPlacementTask>[])
        if (weakerProtectionWords(weaker: task.weaker, runtime: task.runtime, lacks: task.lacks) case final words?)
          (planningShown(task.task, multiline: false), words),
    ];
    return [for (final (task, words) in said) said.length > 1 ? '$task: $words' : words];
  }

  /// Whether its issue has no estimate: it counts zero minutes, so its times say only when its turn comes.
  bool get unestimated => answer.unestimated ?? false;

  /// Its issue on the tracker, where the plan names it.
  Uri? get link => _link(answer.link);

  /// This bar with each need of a step beside an issue's build read as a need of that issue, itself left out.
  PlanPlaced _needing(Map<String, String> issueOf) {
    final read = <String>{
      for (final need in needs)
        if ((issueOf[need] ?? need) != answer.group && (issueOf[need] ?? need) != answer.parent) issueOf[need] ?? need,
    }.toList();
    if (read.length == needs.length && read.every(needs.contains)) {
      return this;
    }
    return PlanPlaced(answer, name: name, of: of, needs: read, start: start, end: end, critical: critical);
  }

  /// This issue's bar stretched over the steps beside its build, from the first one's start to the last one's end, and
  /// on the critical path where one of them is; as it stands where it or a step has no time.
  PlanPlaced _stretchedOver(Iterable<PlanPlaced> steps) {
    final from = start;
    final to = end;
    if (from == null || to == null || steps.isEmpty || steps.any((step) => step.start == null || step.end == null)) {
      return this;
    }
    var first = from;
    var last = to;
    for (final step in steps) {
      first = step.start!.isBefore(first) ? step.start! : first;
      last = step.end!.isAfter(last) ? step.end! : last;
    }
    return PlanPlaced(
      answer,
      name: name,
      of: of,
      needs: needs,
      start: first,
      end: last,
      critical: critical || steps.any((step) => step.critical),
    );
  }

  /// The owner of the group: its story, or for a group of an issue of no story that issue itself.
  String get story => answer.group.split(':').first;

  /// The group of its issue: its own, or for a sub-issue's step its parent issue's, which the plan's order names.
  String get issueGroup => answer.parent ?? answer.group;

  /// Its issue as the picture names it, with its step where it is one.
  String get title => answer.step == null ? name : '$of · $name';

  /// Whether it has no time to show: none was forecast, or its issue has no estimate and its bar would have no width.
  bool get untimed => switch ((start, end)) {
    (final start?, final end?) => unestimated && !end.isAfter(start),
    _ => true,
  };

  /// Why it has no time, in short: no estimate, what holds it, or both.
  String get untimedWords => [
    if (unestimated) 'no estimate',
    if (start == null || end == null)
      switch (answer.reason.code) {
        'BLOCKED_BY' => 'waits, no time',
        'WAITS_AT_GATE' => 'at its gate',
        _ => unestimated ? null : 'no time yet',
      },
  ].nonNulls.join(', ');

  /// Whether it waits for something other than its lane.
  bool get waits => !const {'AT_WORK', 'LANE_FREE', 'LANE_BUSY'}.contains(answer.reason.code);
}

/// The link [text] names, an absolute http or https address, or null where there is none.
Uri? _link(String? text) {
  if (text == null) return null;
  final link = Uri.tryParse(text);
  if (link == null || !link.isAbsolute || !const {'http', 'https'}.contains(link.scheme)) {
    throw const FormatException('link is not an http or https address');
  }
  return link;
}

DateTime _time(String text, String name) =>
    DateTime.tryParse(text)?.toUtc() ?? (throw FormatException('$name is not a time'));

DateTime? _timeOf(String? text, String name) => text == null ? null : _time(text, name);

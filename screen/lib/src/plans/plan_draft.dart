/// A plan's draft as the planner's draft routes answer it, read strictly: a member the screen needs that is missing or
/// of another type refuses the whole answer with a [FormatException] naming it. A draft is a plan of its own in state
/// DRAFT, named by its id; nothing of it runs until the person releases it.
library;

import 'package:flutter/foundation.dart';

import '../shared/client.dart';
import 'plan_read.dart';

/// One issue of a draft, with the story it is chosen with or none.
class PlanDraftIssue {
  const PlanDraftIssue({required this.issue, this.story});

  factory PlanDraftIssue.from(Map<String, dynamic> json) =>
      PlanDraftIssue(issue: _string(json, 'issue'), story: _optional(json, 'story'));

  final String issue;

  /// The story it is chosen with; null for an issue of no story.
  final String? story;

  /// Its members as putDraft and createDraft take them.
  Map<String, Object> toJson() => {'issue': issue, 'story': ?story};
}

/// How the person settles a draft's check.
enum PlanDraftSettle {
  /// Takes the issue the check names into the draft.
  takeIn('TAKE_IN'),

  /// Leaves the checked issue out of the draft.
  leaveOut('LEAVE_OUT');

  const PlanDraftSettle(this.wire);

  /// Its name as the planner writes it.
  final String wire;
}

/// One open check of a draft: what stands against one of its issues, and how the person settles it.
class PlanDraftCheck {
  const PlanDraftCheck({required this.kind, required this.issue, this.names, required this.settles});

  /// Reads one check; a way to settle it the screen does not know is passed over. A check left with none is shown by
  /// its words alone: it is settled outside the planner, as NO_PLAN_FIELD is by adding the field to the board.
  factory PlanDraftCheck.from(Map<String, dynamic> json) {
    final settles = [
      for (final settle in _list(json, 'settles'))
        ?PlanDraftSettle.values.where((each) => each.wire == settle).firstOrNull,
    ];
    return PlanDraftCheck(
      kind: _string(json, 'kind'),
      issue: _string(json, 'issue'),
      names: _optional(json, 'names'),
      settles: settles,
    );
  }

  /// The checks a `DraftNotReady` refusal names in its `checks` parameter, and the one check ANALYSIS_NOT_ACCEPTED a
  /// `DraftAnalysisNotAccepted` refusal names there; none for every other refusal or a parameter that cannot be read.
  static List<PlanDraftCheck> ofRefusal(PlanningRefusal refusal) {
    if (refusal.name != 'DraftNotReady' && refusal.name != 'DraftAnalysisNotAccepted') return const [];
    try {
      return [
        for (final check in refusal.parameters['checks'] as List) PlanDraftCheck.from(_object(check, 'checks[]')),
      ];
    } on Object {
      return const [];
    }
  }

  /// What stands against the issue: NO_PLAN_FIELD, NOT_ON_BOARD, NOT_IN_STORY, NOT_IN_BACKLOG, NO_ESTIMATE,
  /// DEPENDENCY_OUTSIDE, HELD_BY_PLAN, STORY_HELD or ANALYSIS_NOT_ACCEPTED, which stands on the draft's first issue and
  /// names its analysis; a kind the screen does not know is shown by its name.
  final String kind;

  /// The draft's issue the check stands on.
  final String issue;

  /// What it names besides: the field, the state, the story, the blocker, the plan's id or the Plan field's text, or
  /// the draft's analysis; null for the others.
  final String? names;

  /// How the person may settle it in the draft, in the planner's order; empty for a check settled outside the planner.
  final List<PlanDraftSettle> settles;

  /// The check in words.
  String get words => switch (kind) {
    'NO_PLAN_FIELD' => _noPlanField(names),
    'NOT_ON_BOARD' => '$issue is not on the board.',
    'NOT_IN_STORY' => '$issue is not in the story${names == null ? '' : ' $names'}.',
    'NOT_IN_BACKLOG' => '$issue is not in the backlog${names == null ? '' : ': it is in $names'}.',
    'NO_ESTIMATE' => '$issue has no estimate.',
    'DEPENDENCY_OUTSIDE' => '$issue waits for ${names ?? 'an issue'}, which is not done and no plan holds.',
    'HELD_BY_PLAN' => '$issue is held by the running plan${names == null ? '' : ' $names'}.',
    'STORY_HELD' => "$issue's story is held by the running plan${names == null ? '' : ' $names'}.",
    'ANALYSIS_NOT_ACCEPTED' => "The plan's analysis is not accepted yet.",
    _ => '$issue: $kind${names == null ? '' : ' ($names)'}.',
  };
}

/// The words of a check NO_PLAN_FIELD, naming the [field] it lacks.
String _noPlanField(String? field) => [
  "The project's board has no text field ${field ?? 'Plan'}, which a released plan marks its issues in;",
  'add it to the board to release a plan. A project kept in a local directory keeps no plans.',
].join(' ');

/// A plan's draft with its open checks and its plan placed.
class PlanDraft {
  const PlanDraft({
    required this.id,
    this.name,
    required this.revision,
    this.draftAnalysis,
    required this.issues,
    required this.checks,
    this.modes = const [],
    required this.plan,
    required this.release,
  });

  /// Reads getDraft's, putDraft's or createDraft's answer.
  factory PlanDraft.from(Map<String, dynamic> json) => PlanDraft(
    id: _string(json, 'id'),
    name: _optional(json, 'name'),
    revision: _int(json, 'revision'),
    draftAnalysis: _optional(json, 'draftAnalysis'),
    issues: [for (final issue in _list(json, 'issues')) PlanDraftIssue.from(_object(issue, 'issues[]'))],
    checks: [for (final check in _list(json, 'checks')) PlanDraftCheck.from(_object(check, 'checks[]'))],
    modes: [for (final modes in _list(json, 'modes')) PlanDraftModes.from(_object(modes, 'modes[]'))],
    plan: _placedPlan(_object(json['plan'], 'plan')),
    release: PlanDraftRelease.from(_object(json['release'], 'release')),
  );

  final String id;

  /// The name the person gave it; null while it has none.
  final String? name;

  /// The revision of its last event, which putDraft, deleteDraft and releasePlan send back as seen.
  final int revision;

  /// The id of its analysis, which the analysis page opens; null where the work rules ask for none, it holds no story,
  /// or none is made yet.
  final String? draftAnalysis;

  /// Its issues in the person's order.
  final List<PlanDraftIssue> issues;

  /// Its open checks; empty when it may be released.
  final List<PlanDraftCheck> checks;

  /// The work modes of each story and issue of no story whose order a release would make, in the draft's order.
  final List<PlanDraftModes> modes;

  /// The plan a release now would start, as the planner placed it on the same board as the checks.
  final PlanRead plan;

  /// What its release has to name, as the planner counts it on that board.
  final PlanDraftRelease release;

  /// Its name, or `Draft <id>` while it has none.
  String get title => name ?? 'Draft $id';

  /// Whether it may be released: it holds an issue and no check is open.
  bool get releasable => issues.isNotEmpty && checks.isEmpty;

  /// This draft as the plans list shows it before it is read anew.
  PlanSummary summary(String project) => PlanSummary(
    id: id,
    name: name,
    state: 'DRAFT',
    project: project,
    revision: revision,
    stories: [
      for (final story in {for (final issue in issues) ?issue.story}) PlanSummaryStory(story: story),
      for (final issue in issues)
        if (issue.story == null) PlanSummaryStory(issue: issue.issue),
    ],
    issues: issues.length,
    built: 0,
    checks: [for (final check in checks) PlanSummaryReason(code: check.kind, text: check.words)],
  );
}

/// The work modes of one story, or one issue of no story, of a draft.
@immutable
class PlanDraftModes {
  const PlanDraftModes({required this.run, required this.offered, required this.chosen, required this.picked});

  /// Reads one entry of a draft's `modes`.
  factory PlanDraftModes.from(Map<String, dynamic> json) => PlanDraftModes(
    run: _string(json, 'run'),
    offered: [for (final mode in _list(json, 'offered')) _text(mode, 'offered[]')],
    chosen: _string(json, 'chosen'),
    picked: switch (json['picked']) {
      final bool picked => picked,
      _ => throw const FormatException('picked is not true or false'),
    },
  );

  /// The story's id, or the issue's id for an issue of no story.
  final String run;

  /// The modes its work rule names, in the rule's order.
  final List<String> offered;

  /// The mode its release orders it in: the person's choice, else the plan's default.
  final String chosen;

  /// Whether [chosen] is the person's choice; else it is the plan's default, which follows the work rules and is never
  /// sent back.
  final bool picked;
}

/// What the release of a draft has to name, as the planner counts it by the rules its orders follow.
@immutable
class PlanDraftRelease {
  const PlanDraftRelease({
    required this.firstTasks,
    required this.heldBack,
    required this.laterTasks,
    this.repositories,
    this.wholeProject = false,
    this.byPerson = const [],
  });

  /// Reads the draft's `release`.
  factory PlanDraftRelease.from(Map<String, dynamic> json) => PlanDraftRelease(
    firstTasks: _int(json, 'firstTasks'),
    heldBack: _int(json, 'heldBack'),
    laterTasks: _int(json, 'laterTasks'),
    repositories: switch (json['releaseRepositories']) {
      null => null,
      final List<Object?> listed => List.unmodifiable([
        for (final each in listed) _string(_object(each, 'releaseRepositories[]'), 'repository'),
      ]),
      _ => throw const FormatException('releaseRepositories is not a list'),
    },
    wholeProject: json['wholeProject'] == true,
    byPerson: List.unmodifiable([for (final issue in _list(json, 'byPerson')) _text(issue, 'byPerson[]')]),
  );

  /// The first tasks the planner starts with no press.
  final int firstTasks;

  /// The first tasks of issues a blocker or a wait holds back.
  final int heldBack;

  /// The readings and reworks the reading rounds allow.
  final int laterTasks;

  /// The repositories its tasks may start in, or null where the planner cannot tell them.
  final List<String>? repositories;

  /// Whether a task of it reads every repository of the project.
  final bool wholeProject;

  /// Its issues a person works, which nothing counts and no task starts.
  final List<String> byPerson;
}

/// A draft's plan, which always names its placements here; one without them would be drawn as an empty plan.
PlanRead _placedPlan(Map<String, dynamic> json) {
  _list(json, 'placements');
  return PlanRead.from(json);
}

/// What became of the order of one story, or one issue of no story, of a released plan.
class PlanOrder {
  const PlanOrder({
    required this.run,
    this.story,
    required this.issues,
    required this.offers,
    this.refused,
    this.detail,
  });

  factory PlanOrder.from(Map<String, dynamic> json) => PlanOrder(
    run: _string(json, 'run'),
    story: _optional(json, 'story'),
    issues: [for (final issue in _list(json, 'issues')) _text(issue, 'issues[]')],
    offers: [for (final offer in _list(json, 'offers')) _text(offer, 'offers[]')],
    refused: _optional(json, 'refused'),
    detail: _optional(json, 'detail'),
  );

  /// The story, or the issue of no story.
  final String run;

  /// The story; null for an issue of no story.
  final String? story;

  /// The plan's issues the order named.
  final List<String> issues;

  /// The offers the order made; empty where it was refused.
  final List<String> offers;

  /// The refusal that left it without a run, and the planner's words for it; null where it was ordered.
  final String? refused;
  final String? detail;

  /// What became of it, in words.
  String get words {
    final what = story == null ? 'The issue $run' : 'The story $run';
    if (refused case final refused?) {
      return detail == null || detail!.isEmpty
          ? '$what was not ordered ($refused).'
          : '$what was not ordered ($refused): $detail';
    }
    final offered = offers.length == 1 ? '1 offer' : '${offers.length} offers';
    return '$what was ordered with ${issues.join(', ')}: $offered.';
  }
}

/// A released plan as it started, with what became of the order of each of its stories and issues of no story.
class PlanReleased {
  const PlanReleased({required this.plan, required this.orders});

  /// Reads releasePlan's answer.
  factory PlanReleased.from(Map<String, dynamic> json) => PlanReleased(
    plan: PlanRead.from(_object(json['plan'], 'plan')),
    orders: [for (final order in _list(json, 'orders')) PlanOrder.from(_object(order, 'orders[]'))],
  );

  final PlanRead plan;
  final List<PlanOrder> orders;

  /// The orders the planner refused.
  List<PlanOrder> get refused => [
    for (final order in orders)
      if (order.refused != null) order,
  ];
}

Map<String, dynamic> _object(Object? value, String name) => switch (value) {
  final Map<String, dynamic> json => json,
  _ => throw FormatException('$name is not an object'),
};

List<Object?> _list(Map<String, dynamic> json, String name) => switch (json[name]) {
  final List<Object?> list => list,
  _ => throw FormatException('$name is not a list'),
};

String _text(Object? value, String name) => switch (value) {
  final String text => text,
  _ => throw FormatException('$name is not a string'),
};

String _string(Map<String, dynamic> json, String name) => switch (json[name]) {
  final String text when text.isNotEmpty => text,
  _ => throw FormatException('$name is missing or not a string'),
};

String? _optional(Map<String, dynamic> json, String name) => json[name] == null ? null : _string(json, name);

int _int(Map<String, dynamic> json, String name) => switch (json[name]) {
  final num number when number == number.roundToDouble() => number.toInt(),
  _ => throw FormatException('$name is missing or not a whole number'),
};

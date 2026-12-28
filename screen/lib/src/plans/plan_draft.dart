/// What the screen reads of a plan's draft beyond its members. A draft is a plan of its own in state DRAFT, named by
/// when it was made while it has no name; nothing of it runs until the person releases it.
library;

import 'package:porelo_contracts_planner/planner.dart'
    show
        PlanDraft,
        PlanDraftCheck,
        PlanDraftCheckKind,
        PlanDraftRelease,
        PlanDraftSettle,
        PlanOrder,
        PlanReason,
        PlanReleased,
        PlanSummary,
        PlanSummaryBounds,
        PlanSummaryState,
        PlanSummaryStory;
import 'package:porelo_contracts_wire/wire.dart' show BrokenAnswer;

import '../shared/client.dart';
import 'plan_read.dart';

/// The checks a `DraftNotReady` refusal names in its `checks` parameter, and the one check of its analysis a
/// `DraftAnalysisNotAccepted` refusal names there; none for every other refusal or a parameter that cannot be read.
List<PlanDraftCheck> planChecksOf(PlanningRefusal refusal) {
  if (refusal.name != 'DraftNotReady' && refusal.name != 'DraftAnalysisNotAccepted') return const [];
  try {
    return [for (final check in refusal.parameters['checks'] as List) PlanDraftCheck.fromJson(check)];
  } on BrokenAnswer {
    return const [];
  } on TypeError {
    return const [];
  }
}

/// What the screen reads of a draft's check beyond its members.
extension PlanDraftCheckView on PlanDraftCheck {
  /// The ways to settle it in the draft the screen knows, in the planner's order. A check left with none is shown by
  /// its words alone: it is settled outside the planner, as NO_PLAN_FIELD is by adding the field to the board.
  List<String> get ways => [
    for (final settle in settles)
      if (settle == PlanDraftSettle.takeIn || settle == PlanDraftSettle.leaveOut) settle,
  ];

  /// The check in words; a kind the screen does not know is shown by its name.
  String get words => switch (kind) {
    PlanDraftCheckKind.noPlanField => _noPlanField(names),
    PlanDraftCheckKind.notOnBoard => '$issue is not on the board.',
    PlanDraftCheckKind.notInStory => '$issue is not in the story${names == null ? '' : ' $names'}.',
    PlanDraftCheckKind.notInBacklog => '$issue is not in the backlog${names == null ? '' : ': it is in $names'}.',
    PlanDraftCheckKind.noEstimate => '$issue has no estimate.',
    PlanDraftCheckKind.dependencyOutside =>
      '$issue waits for ${names ?? 'an issue'}, which is not done and no plan holds.',
    PlanDraftCheckKind.heldByPlan => '$issue is held by the running plan${names == null ? '' : ' $names'}.',
    PlanDraftCheckKind.storyHeld => "$issue's story is held by the running plan${names == null ? '' : ' $names'}.",
    PlanDraftCheckKind.analysisNotAccepted => "The plan's analysis is not accepted yet.",
    PlanDraftCheckKind.analysisNotMade => '${_analysisNotMade(names)} It is tried again when this page is read.',
    _ => '$issue: $kind${names == null ? '' : ' ($names)'}.',
  };

  /// The [words] in the list of plans, whose read tries no analysis again.
  String get listed => kind == PlanDraftCheckKind.analysisNotMade ? _analysisNotMade(names) : words;
}

/// The words of a check NO_PLAN_FIELD, naming the [field] it lacks.
String _noPlanField(String? field) => [
  "The project's board has no text field ${field ?? 'Plan'}, which a released plan marks its issues in;",
  'add it to the board to release a plan. A project kept in a local directory keeps no plans.',
].join(' ');

/// The words of a check ANALYSIS_NOT_MADE with the [reason], which the planner keeps none of after its restart.
String _analysisNotMade(String? reason) {
  final why = reason == null || reason.isEmpty ? '' : ': $reason';
  return "The plan's analysis could not be made$why${why.endsWith('.') ? '' : '.'}";
}

/// The picture of each draft's plan, made once, so what is drawn of an unchanged draft stays the same object.
final _pictures = Expando<PlanRead>('draft pictures');

/// What the screen reads of a draft beyond its members.
extension PlanDraftFacts on PlanDraft {
  /// Its name, or when it was made while it has none.
  String get title => name ?? draftMadeTitle(madeAt);

  /// When it was made.
  DateTime get madeAt => DateTime.tryParse(made)?.toUtc() ?? (throw const FormatException('made is not a time'));

  /// Whether it may be released: it holds an issue and no check is open.
  bool get releasable => issues.isNotEmpty && checks.isEmpty;

  /// The plan a release now would start, as its picture draws it.
  PlanRead get picture => _pictures[plan] ??= PlanRead(plan);

  /// Throws a [FormatException] where it names no time it was made at, or its plan names no placements, which would be
  /// drawn as an empty plan, or cannot be drawn.
  void check() {
    madeAt;
    if (plan.placements == null) throw const FormatException('placements is not a list');
    picture;
  }

  /// This draft as the plans list shows it before it is read anew.
  PlanSummary summary(String project) => PlanSummary(
    id: id,
    name: name,
    state: PlanSummaryState.draft,
    project: project,
    revision: revision,
    made: made,
    stories: [
      for (final story in {for (final issue in issues) ?issue.story}) PlanSummaryStory(story: story),
      for (final issue in issues)
        if (issue.story == null) PlanSummaryStory(issue: issue.issue),
    ],
    issues: issues.length,
    built: 0,
    bounds: PlanSummaryBounds(end: plan.bounds.end, tokens: plan.bounds.tokens),
    needsYou: 0,
    lanes: const [],
    checks: [for (final check in checks) PlanReason(code: check.kind, text: check.listed)],
  );
}

/// What the screen reads of what a draft's release has to name beyond its members.
extension PlanDraftReleaseView on PlanDraftRelease {
  /// The repositories its tasks may start in, or null where the planner cannot tell them.
  List<String>? get repositories => releaseRepositories?.map((each) => each.repository).toList();
}

/// What the screen reads of the order of a released plan's story, or issue of no story, beyond its members.
extension PlanOrderView on PlanOrder {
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

/// What the screen reads of a released plan beyond its members.
extension PlanReleasedView on PlanReleased {
  /// The orders the planner refused.
  List<PlanOrder> get refused => [
    for (final order in orders)
      if (order.refused != null) order,
  ];
}

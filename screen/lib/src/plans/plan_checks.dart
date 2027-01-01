/// A draft's open checks as its page gathers them: one group for each kind, whose issues are counted and listed once
/// each. Nothing is judged here: the kinds, their order and the ways to settle them are the planner's.
library;

import 'package:porelo_contracts_planner/planner.dart' show PlanDraftCheck, PlanDraftCheckKind, PlanDraftSettle;

import 'plan_draft.dart';

/// The open checks of one kind.
class PlanCheckGroup {
  PlanCheckGroup._(this.kind, List<PlanDraftCheck> checks) : _checks = checks;

  /// One of [PlanDraftCheckKind], or a word the screen does not know.
  final String kind;

  final List<PlanDraftCheck> _checks;

  /// The kind's checks by the issue they stand on, in the planner's order; an issue that waits for two others has two.
  late final Map<String, List<PlanDraftCheck>> issues = () {
    final found = <String, List<PlanDraftCheck>>{};
    for (final check in _checks) {
      (found[check.issue] ??= []).add(check);
    }
    return found;
  }();

  /// The kind's first check.
  PlanDraftCheck get first => _checks.first;

  /// Whether leaving its issues out settles it, as the planner names for each of its checks.
  bool get leavesOut => _checks.every((check) => check.ways.contains(PlanDraftSettle.leaveOut));

  /// Whether the person can settle it from the draft: by a way the planner names, or by accepting its analysis.
  bool get settledHere =>
      kind == PlanDraftCheckKind.analysisNotAccepted || _checks.any((check) => check.ways.isNotEmpty);

  /// Whether it is about its issues; a check of the board or of the whole draft names an issue only to stand on.
  bool get ofIssues => switch (kind) {
    PlanDraftCheckKind.noPlanField ||
    PlanDraftCheckKind.analysisNotAccepted ||
    PlanDraftCheckKind.analysisNotMade => false,
    _ => true,
  };

  /// The group in one line, with the number of its issues.
  String get words {
    final count = issues.length;
    final one = count == 1;
    final many = one ? '1 issue' : '$count issues';
    return switch (kind) {
      PlanDraftCheckKind.noPlanField ||
      PlanDraftCheckKind.analysisNotAccepted ||
      PlanDraftCheckKind.analysisNotMade => first.words,
      PlanDraftCheckKind.notOnBoard => '$many ${one ? 'is' : 'are'} not on the board',
      PlanDraftCheckKind.notInStory => '$many ${one ? 'is not in its' : 'are not in their'} story',
      PlanDraftCheckKind.notInBacklog => '$many ${one ? 'is' : 'are'} no longer in Backlog',
      PlanDraftCheckKind.noEstimate => '$many ${one ? 'has' : 'have'} no estimate',
      PlanDraftCheckKind.dependencyOutside => '$many ${one ? 'waits' : 'wait'} for issues outside the draft',
      PlanDraftCheckKind.heldByPlan => '$many ${one ? 'is' : 'are'} held by a running plan',
      PlanDraftCheckKind.storyHeld => '$many ${one ? 'is' : 'are'} of a story a running plan holds',
      _ => '$many: $kind',
    };
  }

  /// What the group says of [issue] beside its title: its id and what its checks name.
  String about(String issue) {
    final named = [for (final check in issues[issue] ?? const <PlanDraftCheck>[]) ?check.names].join(', ');
    return [
      issue,
      if (named.isNotEmpty)
        switch (kind) {
          PlanDraftCheckKind.notInStory => 'not in the story $named',
          PlanDraftCheckKind.notInBacklog => 'now in $named',
          PlanDraftCheckKind.dependencyOutside => 'waits for $named',
          PlanDraftCheckKind.heldByPlan => 'held by the plan $named',
          PlanDraftCheckKind.storyHeld => 'its story is held by the plan $named',
          _ => named,
        },
    ].join(' · ');
  }
}

/// [checks] by their kinds, in the order the first check of each comes; one named twice stands once.
List<PlanCheckGroup> planCheckGroups(Iterable<PlanDraftCheck> checks) {
  final kinds = <String, List<PlanDraftCheck>>{};
  final seen = <(String, String, String?)>{};
  for (final check in checks) {
    if (seen.add((check.kind, check.issue, check.names))) (kinds[check.kind] ??= []).add(check);
  }
  return [for (final MapEntry(key: kind, value: of) in kinds.entries) PlanCheckGroup._(kind, of)];
}

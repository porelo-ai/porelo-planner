/// Why the planner lets an issue into a plan or keeps it out, in the picker's words. The planner alone judges: nothing
/// here decides whether an issue can be planned.
library;

import 'package:porelo_contracts_planner/planner.dart' show PlanCandidate, PlanCandidateReason, PlanDraftCheckKind;

/// What the picker says of one issue.
class PlanPickSay {
  const PlanPickSay(this.words, {this.fine = false, this.take = const []});

  final String words;

  /// Whether nothing is left to do before the issue is planned.
  final bool fine;

  /// The blockers the issue waits for that are not picked and can be, each offered to be picked too.
  final List<String> take;
}

/// What the picker says of the issue [id], as [candidates] judge it by their ids. A blocker for which [settled] holds
/// is picked, in the draft or part of an issue that is, and is not named. A blocker that is itself out of reach comes
/// along with the issue it is a part of, its [parentOf], where that one can be planned, and that one is offered.
PlanPickSay planPickSay(
  String id,
  Map<String, PlanCandidate> candidates,
  bool Function(String blocker) settled, {
  required String? Function(String issue) parentOf,
}) {
  final candidate = candidates[id];
  if (candidate == null) return const PlanPickSay('Cannot be planned yet: the planner has not judged it.');
  if (_own(candidate) case final own?) return PlanPickSay(_cannot(own));
  final blockers = {for (final reason in candidate.reasons) ?reason.names};
  String? by(String blocker) => _by(blocker, candidates, parentOf);
  final open = [
    for (final blocker in blockers)
      if (by(blocker) case final taken? when !settled(blocker)) (blocker, taken),
  ];
  final waits = [for (final (blocker, taken) in open) blocker == taken ? blocker : '$blocker, a part of $taken'];
  final take = {for (final (_, taken) in open) taken}.toList();
  final notPicked = '${_and(waits)}, which ${waits.length == 1 ? 'is' : 'are'} not picked.';
  if (candidate.ready) {
    return waits.isEmpty
        ? const PlanPickSay('Ready for a plan.', fine: true)
        : PlanPickSay('Ready, but it waits for $notPicked', take: take);
  }
  final stuck = [
    for (final blocker in blockers)
      if (by(blocker) == null) '$blocker, ${_which(blocker, candidates, parentOf, {id}) ?? 'which cannot be planned'}',
  ];
  if (stuck.isEmpty) return PlanPickSay('Cannot be planned: the planner names no reason.', take: take);
  final also = waits.isEmpty ? '' : ' It also waits for $notPicked';
  return PlanPickSay('Cannot be planned: it waits for ${stuck.join(', and for ')}.$also', take: take);
}

/// What brings [blocker] into a draft: itself, or the issue it is a part of; null where neither can be planned.
String? _by(String blocker, Map<String, PlanCandidate> candidates, String? Function(String issue) parentOf) {
  bool ready(String? id) => candidates[id]?.ready ?? false;
  if (ready(blocker)) return blocker;
  final parent = parentOf(blocker);
  return ready(parent) ? parent : null;
}

/// The first thing that stands against the issue itself, rather than against what it waits for.
PlanCandidateReason? _own(PlanCandidate candidate) =>
    candidate.reasons.where((reason) => reason.kind != PlanDraftCheckKind.dependencyOutside).firstOrNull;

String _cannot(PlanCandidateReason reason) => switch (reason.kind) {
  PlanDraftCheckKind.notInBacklog =>
    'Cannot be planned: a plan takes only issues in Backlog, and this one is '
        '${reason.names == null ? 'not' : 'in ${reason.names}'}.',
  PlanDraftCheckKind.noEstimate => 'Cannot be planned yet: it has no estimate.',
  PlanDraftCheckKind.heldByPlan || PlanDraftCheckKind.storyHeld => 'Cannot be planned: ${_plan(reason)} holds it.',
  PlanDraftCheckKind.notOnBoard => 'Cannot be planned: two issues have this number.',
  _ => 'Cannot be planned: ${_unknown(reason)}.',
};

/// Why the [blocker] cannot be planned, as words that follow its id, looked for through its own blockers; null where
/// only issues in [seen] stand against it, which wait on each other.
String? _which(
  String blocker,
  Map<String, PlanCandidate> candidates,
  String? Function(String issue) parentOf,
  Set<String> seen,
) {
  if (!seen.add(blocker)) return null;
  final candidate = candidates[blocker];
  if (candidate == null) return 'which is not on the board';
  if (_own(candidate) case final own?) {
    return switch (own.kind) {
      PlanDraftCheckKind.notInBacklog =>
        own.names == null ? 'which is not in Backlog' : 'which is in ${own.names}, not in Backlog',
      PlanDraftCheckKind.noEstimate => 'which has no estimate',
      PlanDraftCheckKind.heldByPlan || PlanDraftCheckKind.storyHeld => 'which ${_plan(own)} holds',
      PlanDraftCheckKind.notOnBoard => 'whose number two issues have',
      _ => 'which cannot be planned: ${_unknown(own)}',
    };
  }
  for (final reason in candidate.reasons) {
    final next = reason.names;
    if (next == null || _by(next, candidates, parentOf) != null) continue;
    if (_which(next, candidates, parentOf, seen) case final why?) return 'which waits for $next, $why';
  }
  return null;
}

String _plan(PlanCandidateReason reason) => reason.names == null ? 'another plan' : 'the plan ${reason.names}';

String _unknown(PlanCandidateReason reason) => [reason.kind, if (reason.names case final names?) '($names)'].join(' ');

String _and(List<String> ids) =>
    ids.length < 2 ? ids.join() : '${ids.sublist(0, ids.length - 1).join(', ')} and ${ids.last}';

/// That [ids], picked before, can no longer be planned and are therefore no longer picked.
String planPickDropped(List<String> ids) =>
    '${_and(ids)} can no longer be planned and ${ids.length == 1 ? 'is' : 'are'} no longer picked.';

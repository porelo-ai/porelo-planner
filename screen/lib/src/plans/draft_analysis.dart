import 'package:porelo_contracts_planner/planner.dart' show PlanDraft, PlanDraftCheck;

/// What a draft's answer says of its analysis: the analysis's id, and which of its open checks waits for the person to
/// accept that analysis.
abstract interface class DraftAnalysis {
  /// The id of [draft]'s analysis, or null where the answer names none.
  String? analysisOf(PlanDraft draft);

  /// Whether [check] is the open check that waits for the draft's analysis to be accepted.
  bool waitsForAnalysis(PlanDraftCheck check);
}

/// A draft's answer that names no analysis: no check waits for one.
class NoDraftAnalysis implements DraftAnalysis {
  /// Always the same.
  const NoDraftAnalysis();

  @override
  String? analysisOf(PlanDraft draft) => null;

  @override
  bool waitsForAnalysis(PlanDraftCheck check) => false;
}

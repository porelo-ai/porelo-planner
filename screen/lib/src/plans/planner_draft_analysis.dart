import 'draft_analysis.dart';

import 'package:porelo_contracts_planner/planner.dart' show PlanDraft, PlanDraftCheck, PlanDraftCheckKind;

/// What the planner's draft answer says of its analysis: `draftAnalysis` names it, and the check ANALYSIS_NOT_ACCEPTED
/// waits for the person to accept it. The mock mode answers no analysis.
class PlannerDraftAnalysis implements DraftAnalysis {
  /// Always the same.
  const PlannerDraftAnalysis();

  @override
  String? analysisOf(PlanDraft draft) => draft.draftAnalysis;

  @override
  bool waitsForAnalysis(PlanDraftCheck check) => check.kind == PlanDraftCheckKind.analysisNotAccepted;
}

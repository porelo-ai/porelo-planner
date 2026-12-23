/// How the pages name a draft without a name of its own: by the day and time it was made, told apart from the
/// project's other drafts of that minute by its seconds.
library;

import 'package:flutter/widgets.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDraft, PlansList;

import 'plan_draft.dart';
import 'plan_read.dart';
import 'plans_read.dart';

/// Gives the pages below it the machine's plans, which tell a draft apart from the others by name.
class PlanDraftNames extends InheritedNotifier<PlanningPlans> {
  /// Names the drafts below by [plans].
  const PlanDraftNames({super.key, required PlanningPlans plans, required super.child}) : super(notifier: plans);

  /// The machine's plans as last read; null while none were, and where no page above gives them.
  static PlansList? listOf(BuildContext context) =>
      context.dependOnInheritedWidgetOfExactType<PlanDraftNames>()?.notifier?.list;

  /// The name of [draft] of [project]: its own while no plans were read to tell it apart from.
  static String titleOf(BuildContext context, String project, PlanDraft draft) => switch (listOf(context)) {
    final list? when draft.name == null => list.draftTitle(project, draft.id, draft.madeAt),
    _ => draft.title,
  };
}

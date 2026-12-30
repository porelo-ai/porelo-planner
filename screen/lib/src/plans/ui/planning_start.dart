import '../board_runs.dart';

import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../../board/planning_board.dart';
import '../story_work.dart';
import 'story_work_wizard.dart';
import '../start_hooks.dart';

/// Opens the start dialog for [story]'s work toward [target], or for [issues] of it alone; nothing is staged, so
/// closing the dialog before a task starts leaves everything where it stood.
Future<void> openPlanningStart(
  BuildContext context,
  ProjectBoard board,
  Story story,
  planner.State target, {
  required PlanningPress? press,
  required PlanningAgents agents,
  required PlanningWizards? wizards,
  required Map<ProjectBoard, String> machines,
  required List<String> unavailableMachines,
  List<String>? issues,
}) async {
  if (board.runs.startUnavailable(story) != null) return;
  final work = StoryWork(
    board,
    story,
    target.name,
    press: press,
    keys: board.runs.keys,
    agentChoices: agents,
    machines: machines,
    unavailableMachines: unavailableMachines,
    issues: issues,
  );
  try {
    await showStoryWork(context, work, wizards: wizards);
  } finally {
    work.dispose();
  }
}

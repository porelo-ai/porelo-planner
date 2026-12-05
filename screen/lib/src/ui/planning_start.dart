import 'dart:async';

import 'package:flutter/material.dart';

import '../client.dart';
import '../hooks.dart';
import '../models.dart';
import '../planning_board.dart';
import '../story_work.dart';
import '../story_work_order.dart';
import 'story_work_wizard.dart';

/// Opens the start dialog for [story]'s work toward [target], or for [issues] of it alone; nothing is staged, so
/// closing the dialog before a task starts leaves everything where it stood.
Future<void> openPlanningStart(
  BuildContext context,
  PlanningBoard board,
  PlanStory story,
  PlanState target, {
  required PlanningStartTask startTask,
  required PlanningAgents agents,
  required PlanningWizards? wizards,
  required Map<PlanningBoard, String> machines,
  required List<String> unavailableMachines,
  required Future<void> Function(PlanningSource, String, String, List<(PlanningTaskOrder, PlanningTaskStarted)>)
  onStarted,
  List<String>? issues,
}) async {
  if (board.startUnavailable(story) != null) return;
  final work = StoryWork(
    board,
    story,
    target.name,
    startTask: startTask,
    agentChoices: agents,
    machines: machines,
    unavailableMachines: unavailableMachines,
    onStarted: onStarted,
    issues: issues,
  );
  try {
    await showStoryWork(context, work, wizards: wizards);
  } finally {
    work.dispose();
  }
}

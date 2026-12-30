import 'package:flutter/widgets.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanningStartTask, StartedTask;

import '../board/planning_board.dart';
import '../shared/client.dart' show PlanningRefusal;
import 'planner_source.dart';

/// What the window does for a start the person pressed, once the planner's answer names its offer: it certifies the
/// key the planner draws for that start. The planner, not the window, starts the task.
typedef PlanningPress = Future<void> Function(
  PlannerSource source,
  String project,
  String story,
  PlanningStartTask task,
);

/// How a person reads an agent of the window outside a list of choices.
extension BlockAgentWords on BlockAgent {
  /// The label the window gives it, else its name.
  String get words => label ?? name;
}

/// A task the planner started, named by its container; never inferred from a prepared order.
class PlanningTaskStarted {
  const PlanningTaskStarted({required this.task, required this.container});

  final String task;
  final String container;
}

/// What the screen shows of a run, and what the window does with it.
abstract interface class PlanningTaskChanges {
  /// Why the window cannot open the task in [container] of [board]'s project now, or null when it can.
  String? unavailable(ProjectBoard board, String container);

  /// Opens the task in [container] of [board]'s project in the window.
  void open(ProjectBoard board, String container);

  /// Opens the terminal of [order]'s task in [project] of [source], where [board] ordered it, once, as soon as its
  /// container runs, where the planner marked it to open one; [start] is what the planner answered of its start.
  ///
  /// [recorded] answers the container the planner recorded the start in, or null while it recorded none; a task that
  /// goes on in its standing container is known by that alone. Nothing opens once [stopped] answers true.
  void follow(
    ProjectBoard board,
    PlannerSource source,
    String project,
    PlanningStartTask order,
    StartedTask start, {
    String? Function()? recorded,
    bool Function()? stopped,
  });
}

/// How the window shows a wizard of the screen's steps with its own wizard frame.
abstract interface class PlanningWizards {
  /// Shows [steps] and a review with a Change per step, redrawn on each of [changes], and ends with the button
  /// [startLabel] names, read on each redraw, which runs [start] and closes when it answers true; answers whether it
  /// was started. Cancel is offered while [canCancel] answers true. [head] is the line under the title of every page
  /// and [lead] what stands above the rows of the last page.
  Future<bool> show(
    BuildContext context, {
    required String title,
    required List<BlockWizardStep> steps,
    required Listenable changes,
    required String Function() startLabel,
    required Future<bool> Function() start,
    required bool Function() canCancel,
    String Function()? head,
    WidgetBuilder? lead,
  });
}

/// The agents and models a start may choose. A model is typed as it is named; agents come from the window.
abstract interface class PlanningAgents {
  /// The agents [source]'s provider offers a start.
  Future<BlockAgents> on(PlannerSource source);

  /// The machine an assistant for [project] of [source] runs on. Throws a [PlanningRefusal] where the window knows none.
  AssistantMachine assistantOn(PlannerSource source, String project);
}

/// The machine an assistant runs on, as the window knows it.
abstract interface class AssistantMachine {
  /// The name the person knows it by.
  String get name;

  /// The agents it offers a start.
  Future<BlockAgents> agents();

  /// Why it cannot start an assistant, in words, or null where it can.
  Future<String?> whyNot();
}

/// What a start from a Needs you row asks of the window, held by the row's board before the screen was ever shown.
class PlanningStartHooks {
  /// Takes what the window does for a pressed start, the agents it may choose, the machines it may run on and, when the
  /// window has one, the wizard that shows its steps.
  const PlanningStartHooks({
    this.press,
    required this.agents,
    required this.machines,
    required this.unavailableMachines,
    this.wizards,
  });

  /// What the window does for a start the person pressed; null where it does nothing.
  final PlanningPress? press;

  /// The agents a start may choose.
  final PlanningAgents agents;

  /// The machines a start from a board may choose, each with the name the person knows it by, the board among them.
  final Map<ProjectBoard, String> Function(ProjectBoard board) machines;

  /// The machines that have not supplied a board's project, by name.
  final List<String> Function(ProjectBoard board) unavailableMachines;

  /// The window's wizard that shows a start's steps; null where it has none: Start work then stands in the screen's own
  /// frame, and no assistant is started.
  final PlanningWizards? wizards;
}

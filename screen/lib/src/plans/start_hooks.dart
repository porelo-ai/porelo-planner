import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanningStartTask, TaskRefusal;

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

  /// Opens the terminal the task in [container] of [board]'s project has; asked only where [unavailable] says null.
  void openTerminal(ProjectBoard board, String container);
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

  /// The window's sign-in for an agent chosen for a start on [source]'s machine, disposed by who asked for it; null
  /// where no window offers one.
  BlockSignIn? signIn(PlannerSource source);

  /// The machine an assistant for [project] of [source] runs on. Throws a [PlanningRefusal] where the window knows none.
  AssistantMachine assistantOn(PlannerSource source, String project);
}

/// How the window words a start Porelo refused: what is wrong and what the person can do.
abstract interface class PlanningRefusedStarts {
  /// What [refusal] of a start in [project] of [source] says, with the refused agent's [agentLabel] where it is known;
  /// null where the window knows no machine for it.
  String? words(PlannerSource source, String project, TaskRefusal refusal, {String? agentLabel});
}

/// What to call the agent [refusal] names, or [chosen] where it names none: its label among [agents], else its plain
/// name; null where no agent is known.
String? refusedAgentLabel(TaskRefusal refusal, Iterable<BlockAgent> agents, {String? chosen}) {
  final name = refusal.parameters['agent'] ?? chosen;
  final label = agents.where((each) => each.name == name).firstOrNull?.label;
  return label == null || label.trim().isEmpty ? name : label;
}

/// The machine an assistant runs on, as the window knows it.
abstract interface class AssistantMachine {
  /// The name the person knows it by.
  String get name;

  /// The agents it offers a start.
  Future<BlockAgents> agents();

  /// Why it cannot start an assistant, in words, or null where it can.
  Future<String?> whyNot();

  /// The window's sign-in there for the agent chosen, disposed by who asked for it; null where no window offers one.
  BlockSignIn? signIn();
}

/// The starts and tasks of one machine, and what the window does with them; two of the same machine are equal.
abstract interface class MachineStarts {
  /// The machine's starts, null while they are not known. One leaves the list once its task is in [tasks].
  ValueListenable<List<BlockStart>?> get starts;

  /// The machine's tasks, null while they are not known.
  ValueListenable<List<BlockTaskRow>?> get tasks;

  /// Stops the start named [id]. Throws where it is refused.
  Future<void> stop(String id);

  /// What the refusal [name] with its [parameters] says to the person; [detail] are the machine's words and
  /// [agentLabel] the agent's name in words.
  String refusedWords(String name, {Map<String, Object?> parameters, String? detail, String? agentLabel});

  /// Opens the sign-in of [agent], called [label] for the person; answers whether it is signed in then.
  Future<bool> signIn(String agent, {String? label});

  /// Opens the unlock of the machine's vault; answers whether it stands open now.
  Future<bool> unlockVault();

  /// Why the terminal of [task] cannot be opened now, or null when it can.
  String? whyNotOpen(BlockTask task);

  /// Opens the terminal of [task], which has just been started.
  void openTerminal(BlockTask task);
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
    this.starts,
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

  /// The starts of the machine whose planner provides a source, for the project; null where the window tells none.
  final MachineStarts? Function(PlannerSource source, String project)? starts;
}

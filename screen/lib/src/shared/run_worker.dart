import 'reading.dart';
import 'task_role.dart';

/// A sub-agent reported for an issue.
class RunWorker {
  /// Preserves each field independently.
  RunWorker.from(Map<String, dynamic> map)
    : name = readText(map, 'name'),
      role = PlanningTaskRole.read(map['role']),
      agent = readText(map, 'agent'),
      model = readText(map, 'model'),
      brief = readText(map, 'brief'),
      effort = map['effort'] is String ? map['effort'] as String : null,
      chosenBy = map['chosenBy'] is String ? map['chosenBy'] as String : null,
      offered = List.unmodifiable(
        readRecords(map['offered'], RunOffer.from).where((offer) => offer.agent.isNotEmpty && offer.model.isNotEmpty),
      );

  /// The effort proposed, null for none.
  final String? effort;

  /// Where the rule's choice of agent, model and effort came from, as the planner says it; null when unsaid.
  final String? chosenBy;

  /// Every agent the rule offers with its model, in the rule's order, the proposed first; empty from an older planner.
  final List<RunOffer> offered;

  /// Its name.
  final String name;

  /// The role the work rule offers the task, as the project's work rules define it; null where it cannot be read.
  final PlanningTaskRole? role;

  /// Its agent.
  final String agent;

  /// Its model.
  final String model;

  /// Its brief.
  final String brief;
}

/// An agent the rule offers a task, with the model it offers it.
class RunOffer {
  /// Reads the agent and model, empty when unsaid.
  RunOffer.from(Map<String, dynamic> map) : agent = readText(map, 'agent'), model = readText(map, 'model');

  /// The agent, as a start names it.
  final String agent;

  /// The model the rule offers the agent.
  final String model;
}

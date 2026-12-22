import 'package:porelo_contracts_planner/planner.dart' show PlanWork, PlanningStartTask;

import 'run_models.dart';
import 'story_work_order.dart';
import '../shared/task_role.dart';

Never _bad(String field) => throw FormatException('The work answer has an invalid $field.');

/// The checks of a run before it is treated as authority to act.
extension PlanWorkCheck on PlanWork {
  /// Refuses a run whose tasks have no usable role or identity, or whose issues name impossible rounds.
  void check() {
    for (final task in tasks) {
      task.role.check();
      if (task.atWork && (!validTaskLabel(task.task) || !validTaskLabel(task.containerId))) {
        _bad('runtime task identity');
      }
    }
    for (final issue in issues) {
      if (issue.roundsDone == null || issue.roundsAllowed == null) _bad('issue');
    }
  }
}

/// Checks every offer of an answer of [revision] with [work] before any one is handed to Start.
void checkFollowUps(String revision, List<PlanningStartTask> tasks, PlanWork work) {
  work.check();
  if (revision.trim().isEmpty) _bad('follow-ups');
  final offers = <String>{};
  for (final task in tasks) {
    task.check();
    if (!offers.add(task.offer)) _bad('repeated offer');
    // A follow-up reads the work again or pushes it again; a discussion or a stage's result is none.
    if (!(task.role?.readsWork == true || task.role?.pushesWork == true) ||
        task.issues.length != 1 ||
        !{'AGENT', 'UNATTENDED'}.contains(task.mode) ||
        work.tasks.isEmpty ||
        work.tasks.any((recorded) => recorded.mode != task.mode)) {
      _bad('follow-up role, issues or mode');
    }
    final repo = work.repositories.where((repo) => repo.repository == task.repository).firstOrNull;
    if (repo == null || !task.issues.every(repo.issues.contains)) _bad('follow-up scope');
  }
  // At most one task of an answer opens the window's terminal, as in a start order.
  if (tasks.where((task) => task.opensTerminal == true).length > 1) {
    _bad('follow-ups opening more than one terminal');
  }
}

/// Runtime reading allowances can grow beyond the initial limit of ten.
bool validRound(Object? value, {int minimum = 0}) => value is int && value >= minimum && value <= 2147483647;

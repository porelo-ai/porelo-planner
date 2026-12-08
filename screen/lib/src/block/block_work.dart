import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../hooks.dart';
import '../planning_board.dart';
import 'block_window.dart';

/// Opens the tasks the planner started through the window: on the machine whose planner carries the board's project.
///
/// The planner starts, follows and stops the tasks itself; the block starts none and reports none.
class BlockWork implements PlanningTaskChanges {
  /// Opens tasks for the providers of [client] through [window].
  BlockWork(this.window, this.client);

  /// The window.
  final BlockHost window;

  /// The providers of planning.
  final PlanningClient client;

  BlockMachine? _machineOf(PlanningBoard board) =>
      planningMachineOf(window.machines.value, client, board.backend, project: board.project);

  /// The row the planner names [task] in [board]'s project, on the machine whose planner carries the project.
  BlockTaskRow? _row(PlanningBoard board, String task) {
    final machine = _machineOf(board);
    if (machine == null || board.disposed) return null;
    return window
        .tasks(machine.id)
        .value
        ?.where((row) => row.task.project == board.project && (row.name == task || row.task.name == task))
        .firstOrNull;
  }

  @override
  String? unavailable(PlanningBoard board, String task) {
    final machine = _machineOf(board);
    if (machine == null || board.disposed) return 'This window no longer knows the machine for $task.';
    final row = _row(board, task);
    return row == null ? 'This window does not know task $task on ${machine.name}.' : window.whyNotOpen(row.task);
  }

  @override
  void open(PlanningBoard board, String task) {
    if (_row(board, task) case final row?) window.openTask(row.task);
  }

  /// Follows nothing any more.
  @mustCallSuper
  void dispose() {}
}

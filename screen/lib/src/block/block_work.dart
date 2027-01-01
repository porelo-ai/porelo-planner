import 'package:porelo_block/porelo_block.dart';

import '../board/planning_board.dart';
import '../plans/board_runs.dart';
import '../plans/planner_source.dart';
import '../plans/start_hooks.dart';
import 'block_window.dart' show planningRefusalOf;

/// Opens the tasks the planner started through the window, each when the person asks for it: on the machine whose
/// planner carries the board's project.
///
/// The planner starts, follows and stops the tasks itself; the block starts none and reports none.
class BlockWork implements PlanningTaskChanges {
  /// Opens tasks through [window], on the machine [machineOf] names for a board's source and project.
  BlockWork(this.window, this.machineOf);

  /// The window.
  final BlockHost window;

  /// The machine whose planner provides a source, for the project.
  final BlockMachine? Function(PlannerSource source, String? project) machineOf;

  BlockMachine? _machineOf(ProjectBoard board) => machineOf(board.runs.planner, board.project);

  /// The row of the task in container [container] in [board]'s project, on the machine whose planner carries the project;
  /// a task's own name is shared by a later task of the same name, so only the container tells the run asked for.
  BlockTaskRow? _row(ProjectBoard board, String container) {
    final machine = _machineOf(board);
    if (machine == null || board.disposed) return null;
    return window
        .tasks(machine.id)
        .value
        ?.where((row) => row.task.project == board.project && row.task.name == container)
        .firstOrNull;
  }

  @override
  String? unavailable(ProjectBoard board, String container) {
    final machine = _machineOf(board);
    if (machine == null || board.disposed) return 'This window no longer knows the machine for $container.';
    final row = _row(board, container);
    return row == null ? 'This window does not know task $container on ${machine.name}.' : window.whyNotOpen(row.task);
  }

  @override
  void open(ProjectBoard board, String container) {
    if (_row(board, container) case final row?) window.openTask(row.task);
  }

  @override
  void openTerminal(ProjectBoard board, String container) {
    final row = _row(board, container);
    if (row == null) return;
    try {
      // Not as just started: that opens a second terminal beside the one the task has.
      window.openTerminal(row.task);
    } on BlockRefusal catch (refused) {
      throw planningRefusalOf(refused);
    }
  }
}

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanningStartTask, StartedTask, StartedTaskState;

import '../board/planning_board.dart';
import '../plans/board_runs.dart';
import '../plans/planner_source.dart';
import '../plans/start_hooks.dart';
import 'block_window.dart';

/// Opens the tasks the planner started, and their terminals, through the window: on the machine whose planner carries
/// the board's project.
///
/// The planner starts, follows and stops the tasks itself; the block starts none and reports none.
class BlockWork implements PlanningTaskChanges {
  /// Opens tasks through [window], on the machine [machineOf] names for a board's source and project.
  BlockWork(this.window, this.machineOf);

  /// The window.
  final BlockHost window;

  /// The machine whose planner provides a source, for the project.
  final BlockMachine? Function(PlannerSource source, String? project) machineOf;

  /// Lets go of each start still followed for a terminal to open, with its project and issues.
  final _followed = <VoidCallback, (String, List<String>)>{};
  bool _disposed = false;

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
  void follow(
    ProjectBoard board,
    PlannerSource source,
    String project,
    PlanningStartTask order,
    StartedTask start, {
    String? Function()? recorded,
    bool Function()? stopped,
  }) {
    if (_disposed || order.opensTerminal != true || start.state == StartedTaskState.refused) return;
    final ValueListenable<List<BlockTaskRow>?> tasks;
    try {
      final machine = machineOf(source, project);
      if (machine == null) {
        throw const BlockRefusal('NoMachine', 'This window no longer knows the machine the task runs on.');
      }
      tasks = window.tasks(machine.id);
    } on BlockRefusal catch (refused) {
      return _notOpened(board, project, refused);
    }
    // A later order of the same issues takes the place of one whose start never came.
    for (final earlier in _followed.entries.toList()) {
      final (of, issues) = earlier.value;
      if (of == project && issues.any(order.issues.contains)) earlier.key();
    }
    // A task that goes on keeps the key of its first start in the list, and its standing container may still show the
    // run before this start, so only the container the planner names tells it.
    bool asked(BlockTaskRow row) {
      if (!row.running || row.task.project != project) return false;
      return row.callerKey == order.offer || row.task.name == (start.container ?? recorded?.call());
    }

    late final VoidCallback look, unfollow;
    void letGo() {
      tasks.removeListener(look);
      unfollow();
      _followed.remove(letGo);
    }

    look = () {
      if (stopped?.call() ?? false) return letGo();
      final row = tasks.value?.where(asked).firstOrNull;
      if (row == null) return;
      letGo();
      try {
        window.openTerminal(row.task, startedNow: true);
      } on BlockRefusal catch (refused) {
        _notOpened(board, project, refused);
      }
    };
    _followed[letGo] = (project, order.issues);
    tasks.addListener(look);
    unfollow = board.follow(look);
    look();
  }

  /// Says that a terminal was not opened: on the board, or in the window where the board shows another project now.
  void _notOpened(ProjectBoard board, String project, BlockRefusal refused) {
    final said = 'The terminal of the task was not opened: ${planningFailureWords(planningRefusalOf(refused))}';
    if (board.isDisposed || board.project != project) return window.say(said);
    board.reportActionProblem(planningRefusalOf(refused), said: said);
  }

  /// Follows nothing any more.
  @mustCallSuper
  void dispose() {
    _disposed = true;
    for (final letGo in [..._followed.keys]) {
      letGo();
    }
  }
}

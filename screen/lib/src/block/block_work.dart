import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../hooks.dart';
import '../planning_board.dart';
import '../story_work_order.dart';
import 'block_window.dart';
import 'kept_starts.dart';
import 'task_reports.dart';
import 'task_starts.dart';

/// The planned work of the block: its tasks started, followed, opened and stopped through the window, and reported to
/// the planner.
///
/// The reports look at the kept offers whenever a machine, its tasks or a provider changes, so an end that came while
/// the window was closed is reported once both answer.
class BlockWork implements PlanningTaskChanges {
  /// Works for the providers of [client] through [window].
  BlockWork(this.window, this.client) {
    starts = PlannedTaskStarts(
      window: window,
      kept: KeptStarts(window.store, onProblem: (words) => window.log(BlockLogLevel.error, words)),
      providerOf: (source) => client.providers.where((each) => identical(each.source, source)).firstOrNull?.name,
    );
    reports = PlannedTaskReports(
      starts: starts,
      sourceNamed: (name) => client.providers.where((each) => each.name == name && each.connected).firstOrNull?.source,
    )..onFollowUps = started;
    window.machines.addListener(_follow);
    client.addListener(reports.sweep);
    _follow();
  }

  /// The window.
  final BlockHost window;

  /// The providers of planning.
  final PlanningClient client;

  /// How its tasks are started.
  late final PlannedTaskStarts starts;

  /// How its tasks are reported.
  late final PlannedTaskReports reports;

  final _followed = <String, ValueListenable<List<BlockTaskRow>?>>{};
  bool _disposed = false;

  void _follow() {
    if (_disposed) return;
    final listed = {for (final machine in window.machines.value) machine.id};
    for (final gone in _followed.keys.where((id) => !listed.contains(id)).toList()) {
      _followed.remove(gone)!.removeListener(reports.sweep);
    }
    for (final id in listed) {
      _followed.putIfAbsent(id, () => window.tasks(id)..addListener(reports.sweep));
    }
    reports.sweep();
  }

  /// The row the planner names [task] in [board]'s project: on the machine this window started it on, as its kept offer
  /// names, the latest first; else on the machine the board's planning stands for.
  BlockTaskRow? _row(PlanningBoard board, String task) {
    final machine = _machineOf(board, task);
    if (machine == null || board.disposed) return null;
    return window
        .tasks(machine.id)
        .value
        ?.where((row) => row.task.project == board.project && (row.name == task || row.task.name == task))
        .firstOrNull;
  }

  BlockMachine? _machineOf(PlanningBoard board, String task) {
    for (final kept in starts.kept.plannedOffers.reversed) {
      if (kept.project != board.project || kept.task != task) continue;
      if (starts.machineNamed(kept.machine) case final machine?) return machine;
    }
    // A task gone from its machine is still said missing on that machine, not looked for on the planning one.
    if (starts.kept.goneFrom(board.project, task) case final name? when starts.machineNamed(name) != null) {
      return starts.machineNamed(name);
    }
    return planningMachineOf(window.machines.value, client, board.backend, project: board.project);
  }

  @override
  String? unavailable(PlanningBoard board, String task) {
    final machine = _machineOf(board, task);
    if (machine == null || board.disposed) return 'This window no longer knows the machine for $task.';
    final row = _row(board, task);
    return row == null ? 'This window does not know task $task on ${machine.name}.' : window.whyNotOpen(row.task);
  }

  @override
  void open(PlanningBoard board, String task) {
    if (_row(board, task) case final row?) window.openTask(row.task);
  }

  /// Opens the terminal of the task started *With you* that its order marks to open one; an order that marks none
  /// opens none.
  @override
  Future<void> started(
    PlanningSource source,
    String project,
    String story,
    List<(PlanningTaskOrder, PlanningTaskStarted)> tasks,
  ) async {
    // Only a task a person works with has a terminal to open, whatever an order marks.
    final task = tasks.where((each) => each.$1.mode == 'AGENT' && each.$1.opensTerminal).firstOrNull?.$2;
    if (task == null || _disposed) return;
    if (starts.startedOn(project, task.container) case final machine?) {
      window.openTerminal(BlockTask(machine: machine.id, project: project, name: task.container), startedNow: true);
    }
  }

  @override
  Future<void> stop(PlanningSource source, String project, String story, List<PlanningTaskStarted> tasks) =>
      reports.stop(source, project, story, tasks);

  /// Follows nothing any more.
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    window.machines.removeListener(_follow);
    client.removeListener(reports.sweep);
    for (final tasks in _followed.values) {
      tasks.removeListener(reports.sweep);
    }
    _followed.clear();
    reports
      ..onProblem = null
      ..onFollowUps = null;
    starts.chooseDiscussion = null;
  }
}

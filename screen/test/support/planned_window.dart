/// The window as the block's starts and reports see it, with rows and refusals written as a machine answers them.
library;

import 'dart:async';

import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';

/// A machine the window watches.
BlockMachine machineOf(
  String name, {
  String kind = 'local',
  bool current = true,
  List<String> projects = const ['demo'],
}) => BlockMachine(
  id: '/run/$name.sock',
  name: name,
  kind: kind,
  isThisComputer: name == 'laptop',
  current: current,
  watched: true,
  reached: true,
  reach: '',
  projects: [for (final project in projects) BlockProject(project)],
);

/// A task as the machine [on] lists it, from [task]'s members.
BlockTaskRow rowOf(Map<String, Object?> task, {String on = '/run/laptop.sock'}) {
  final ended = task['agentEnded'] as Map<String, Object?>?;
  final outcome = task['ended'] as Map<String, Object?>?;
  final landed = task['landed'] as List<Object?>?;
  return BlockTaskRow(
    task: BlockTask(machine: on, project: task['project']! as String, name: task['name']! as String),
    name: task['task'] as String? ?? '',
    running: task['running'] == true,
    run: task['run'] as String?,
    callerKey: task['callerKey'] as String? ?? '',
    agentEnd: ended == null
        ? null
        : BlockAgentEnd(
            at: ended['at'] as String? ?? '',
            finished: ended['finished'] == true,
            error: ended['error'] as String? ?? '',
            lastAnswer: ended['answer'] as String? ?? '',
            unpushed: ended['unpushed'] as int? ?? 0,
          ),
    outcome: outcome == null
        ? null
        : BlockOutcome(
            outcome['outcome'] as String? ?? '',
            why: outcome['why'] as String? ?? '',
            at: outcome['at'] as String? ?? '',
          ),
    landed: landed == null
        ? null
        : [
            for (final each in landed.cast<Map<String, Object?>>())
              BlockLanding(
                branch: each['branch']! as String,
                ref: each['ref']! as String,
                remote: each['remote']! as String,
                commit: each['commit']! as String,
              ),
          ],
  );
}

/// [row] with what a change of its task leaves: not running, and what [agentEnded], [ended] and [landed] say.
BlockTaskRow endedRow(BlockTaskRow row, {BlockAgentEnd? end, BlockOutcome? outcome, List<BlockLanding>? landed}) =>
    BlockTaskRow(
      task: row.task,
      name: row.name,
      running: false,
      run: row.run,
      callerKey: row.callerKey,
      agentEnd: end,
      outcome: outcome,
      landed: landed,
    );

/// The machine's refusal by [name], said by the window in [words].
BlockRefusal refusalOf(String name, {Map<String, Object?> parameters = const {}, String? words}) =>
    BlockRefusal(name, words ?? 'laptop refused: $name.', parameters: parameters, byMachine: true);

/// A window whose machine's Start answers what a test sets, and lists each container it made.
class PlannedWindow extends FakeBlockHost {
  /// Watches one machine, `laptop`, which carries the project `demo`.
  PlannedWindow() {
    machines.value = [machineOf('laptop')];
    starting = (machine, order, _) => _start(machine, order);
  }

  /// The machine's id.
  static const laptop = '/run/laptop.sock';

  /// The tasks it lists.
  List<BlockTaskRow> get listed => tasks(laptop).value ?? const [];

  set listed(List<BlockTaskRow>? rows) => tasks(laptop).value = rows;

  /// Lists a task that stood before, from its members.
  void list(Map<String, Object?> task) => listed = [...listed, rowOf(task)];

  /// Takes a task off the list.
  void unlist(BlockTaskRow row) => listed = [...listed.where((each) => !identical(each, row))];

  /// What reading the tasks throws, where set.
  Object? tasksFault;

  /// What every Start throws, and what the next one alone throws.
  Object? refusal, throwNext;

  /// Held until completed: Start waits for it before it answers.
  Completer<void>? holdStart;

  /// Start answers, or never reaches the machine, and the window ends before it hears it: the call never returns.
  bool hangAfterStart = false, hangBeforeStart = false;

  /// Whether a started task shows in the list only after [showLagged], as a watch that has not pushed yet.
  bool lagList = false;
  final lagged = <BlockTaskRow>[];

  /// Lists the tasks whose listing lagged.
  void showLagged() {
    listed = [...listed, ...lagged];
    lagged.clear();
  }

  /// The end its next task shows as it starts.
  Map<String, Object?>? endBeforeStart;

  /// Why a discussion cannot be started, or null where it can.
  String? noDiscussion;

  /// Runs before each listing of the tasks is answered, numbered from 1: what the window does meanwhile.
  Future<void> Function(int listing)? whileListing;
  int _listings = 0;

  /// Why a stop fails, once.
  Object? stopFails;

  /// What a start was asked, as its members, without those that were not given.
  List<Map<String, Object?>> get asked => [
    for (final (_, order) in started)
      {
        'project': order.project,
        'repository': ?order.repository,
        'agent': order.agent,
        'model': order.model,
        'mode': order.mode,
        'prompt': order.prompt,
        'result': ?order.result,
        if (order.given.isNotEmpty) 'given': order.given,
        if (order.parameters.isNotEmpty) 'parameters': order.parameters,
        'screenGiven': order.screenGiven,
        'task': ?order.task,
        ...order.parts,
      },
  ];

  Future<BlockStarted> _start(String machine, BlockStartOrder order) async {
    // Only what Start was made to do counts as started.
    if (refusal ?? throwNext case final error?) {
      throwNext = null;
      started.removeLast();
      throw error;
    }
    if (hangBeforeStart) started.removeLast();
    if (hangBeforeStart) await Completer<void>().future;
    final name = order.task ?? order.repository ?? 'discussion';
    final container = 'porelo-${order.project}-$name';
    final row = rowOf({
      'name': container,
      'task': name,
      'project': order.project,
      'running': true,
      'run': 'run-${started.length}',
      'callerKey': order.callerKey,
      'agentEnded': endBeforeStart,
    }, on: machine);
    await holdStart?.future;
    if (lagList) {
      // Start answered with its row, but the machine's list shows it only once [showLagged] says so.
      lagged.add(row);
    } else {
      tasks(machine).value = [...?tasks(machine).value?.where((each) => each.task.name != container), row];
    }
    if (hangAfterStart) await Completer<void>().future;
    return BlockStarted(row.task, row: row);
  }

  @override
  Future<String?> whyNotStart(String machine, {bool discussion = false}) async => discussion ? noDiscussion : null;

  @override
  Future<List<BlockTaskRow>> readTasks(String machine) async {
    await whileListing?.call(++_listings);
    if (tasksFault case final fault?) throw fault;
    return [...?tasks(machine).value];
  }

  @override
  Future<void> stopTask(BlockTask task) async {
    if (stopFails case final error?) {
      stopFails = null;
      throw error;
    }
    await super.stopTask(task);
  }

  /// The result files, by container.
  final namedResults = <String, BlockResult>{};

  @override
  Future<BlockResult> taskResult(BlockTask task) async =>
      namedResults[task.name] ?? (throw BlockRefusal('NoResult', 'no result for ${task.name}'));

  void _change(String container, BlockTaskRow Function(BlockTaskRow row) to) =>
      listed = [for (final row in listed) row.task.name == container ? to(row) : row];

  /// The agent of [container] ended as [ended] says, the task declared [declared], its work landed where [landed] says.
  void end(
    String container,
    Map<String, Object?> ended, {
    List<Map<String, Object?>>? landed,
    Map<String, Object?>? declared,
  }) => _change(container, (row) {
    final as = rowOf({'name': '', 'project': '', 'agentEnded': ended, 'ended': declared, 'landed': landed});
    return endedRow(row, end: as.agentEnd, outcome: as.outcome, landed: as.landed);
  });

  /// The attended session of [container] was left: no agent end is recorded for one.
  void leave(String container) => _change(container, endedRow);

  /// The ended task in [container]'s work has left the gate for [landed].
  void land(String container, List<Map<String, Object?>> landed) => _change(
    container,
    (row) => endedRow(
      row,
      end: row.agentEnd,
      outcome: row.outcome,
      landed: rowOf({'name': '', 'project': '', 'landed': landed}).landed,
    ),
  );
}

/// The window as the block sees it, with rows and refusals written as a machine answers them.
library;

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

/// The machine's refusal by [name], said by the window in [words].
BlockRefusal refusalOf(String name, {Map<String, Object?> parameters = const {}, String? words}) =>
    BlockRefusal(name, words ?? 'laptop refused: $name.', parameters: parameters, byMachine: true);

/// A window that lists the tasks a test names and refuses a Start where a test says; the block asks it for none.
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

  /// What every Start throws, where set.
  Object? refusal;

  Future<BlockStarted> _start(String machine, BlockStartOrder order) async {
    // Only what Start was made to do counts as started.
    if (refusal case final error?) {
      started.removeLast();
      throw error;
    }
    final name = order.task ?? order.repository ?? 'discussion';
    final container = 'porelo-${order.project}-$name';
    final row = rowOf({'name': container, 'task': name, 'project': order.project, 'running': true}, on: machine);
    tasks(machine).value = [...?tasks(machine).value?.where((each) => each.task.name != container), row];
    return BlockStarted(row.task, row: row);
  }
}

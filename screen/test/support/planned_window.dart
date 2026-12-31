/// The window as the block sees it, with rows and refusals written as a machine answers them.
library;

import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';

/// A machine the window watches.
BlockMachine machineOf(
  String name, {
  String kind = 'local',
  bool current = true,
  bool? here,
  List<String> projects = const ['demo'],
}) => BlockMachine(
  id: '/run/$name.sock',
  name: name,
  kind: kind,
  isThisComputer: here ?? name == 'laptop',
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

/// A window that lists the tasks a test names.
class PlannedWindow extends FakeBlockHost {
  /// Watches one machine, `laptop`, which carries the project `demo`.
  PlannedWindow() {
    machines.value = [machineOf('laptop')];
    // A window that knows its certificate days, so an end within them can be released.
    latestEnd = DateTime.now().add(const Duration(days: 30));
  }

  /// The machine's id.
  static const laptop = '/run/laptop.sock';

  /// The tasks it lists.
  List<BlockTaskRow> get listed => tasks(laptop).value ?? const [];

  set listed(List<BlockTaskRow>? rows) => tasks(laptop).value = rows;

  /// Lists a task that stood before, from its members.
  void list(Map<String, Object?> task) => listed = [...listed, rowOf(task)];
}

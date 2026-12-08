import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

import '../http/planner_source.dart';
import '../planning_limits.dart';
import '../planning_machines.dart';
import 'planner_project_list.dart';

/// How many items ask the person on each watched machine, from that machine's planner's list of projects: the sum
/// of its rows' counts, null where the planner does not answer. This computer's planner is the one the block holds, so
/// its list is given; every other machine's planner is asked over the window's connection to it, with this computer's
/// limits, since the window's factors are the person's own and not a machine's.
class MachineNeeds extends ChangeNotifier {
  /// Takes the window, the list of this computer's planner (null where the block holds none) and the limits as they
  /// stand; [period] is the shortest time between two reads of one other machine's planner, before the polling factor.
  MachineNeeds(this._host, {required this._here, required this._limits, this.period = const Duration(seconds: 20)});

  final BlockHost _host;
  final PlannerProjectList? _here;
  final PlanningLimits Function() _limits;

  /// The shortest time between two reads of one machine's planner.
  final Duration period;

  final Map<String, PlannerProjectList> _lists = {};
  final Map<String, HttpPlanningSource> _sources = {};
  final Map<String, BlockConnection> _connections = {};
  bool _disposed = false;

  /// Follows the machines [machines]: it reads the planner of each watched machine but this computer, and lets go of
  /// those no longer watched.
  void follow(List<BlockMachine> machines) {
    if (_disposed) return;
    final wanted = {
      for (final machine in machines)
        if (machine.watched && !machine.isThisComputer) machine.id: machine,
    };
    for (final id in _lists.keys.toList()) {
      if (wanted.containsKey(id)) continue;
      _lists.remove(id)!.dispose();
      _letGo(id);
    }
    for (final machine in wanted.values) {
      if (_lists.containsKey(machine.id)) continue;
      final list = PlannerProjectList(period: () => _limits().pollingOf(period), polls: true)
        ..addListener(notifyListeners);
      _lists[machine.id] = list;
      list.use(() => _read(machine, list));
    }
  }

  /// How many items need the person on [machine], or null where its planner does not answer.
  int? countOf(BlockMachine machine) {
    final rows = (machine.isThisComputer ? _here : _lists[machine.id])?.value;
    if (rows == null) return null;
    return rows.fold<int>(0, (sum, row) => sum + (row.needsYou ?? 0));
  }

  /// Lets go of the source and of the window's way to [id]'s planner, which only a source's close does not.
  void _letGo(String id) {
    _sources.remove(id)?.close();
    _connections.remove(id)?.close();
  }

  Future<List<PlanningProjectEntry>> _read(BlockMachine machine, PlannerProjectList list) async {
    // The list itself is compared, since a machine that left and came back has a new list under the same id.
    bool followed() => !_disposed && identical(_lists[machine.id], list);
    var source = _sources[machine.id];
    if (source == null) {
      final connection = await _host.connect(machine.id, plannerService);
      if (!followed()) {
        connection.close();
        throw StateError('the machine is no longer followed');
      }
      _connections[machine.id] = connection;
      source = _sources[machine.id] = HttpPlanningSource(connection.open, machine: machine.name, limits: _limits());
    }
    try {
      return await source.listProjects();
    } on Object {
      // A way that failed may be lost: the next read connects anew.
      if (followed()) _letGo(machine.id);
      rethrow;
    }
  }

  @override
  void dispose() {
    _disposed = true;
    for (final list in _lists.values) {
      list.dispose();
    }
    for (final id in [..._sources.keys, ..._connections.keys]) {
      _letGo(id);
    }
    _lists.clear();
    super.dispose();
  }
}

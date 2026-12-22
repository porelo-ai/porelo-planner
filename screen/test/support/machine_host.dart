import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectRow;
import 'package:porelo_planning/src/shared/planning_machines.dart';

import 'story_work_support.dart';

/// A window that knows machines and answers the projects of one machine's planner, as the screen asks it.
class MachineHost extends TestHost implements PlanningMachineProjects {
  /// Takes the machine shown, the machines known and what its planner lists, or null while it does not answer.
  MachineHost({required this.machine, required this.machines, this.projects});

  @override
  final BlockMachine? machine;

  @override
  final List<BlockMachine> machines;

  @override
  List<ProjectRow>? projects;

  @override
  Listenable get changes => this;

  @override
  bool listsProjects = true;

  @override
  PlanningProjectsGap gap = PlanningProjectsGap.noAnswer;

  /// The machines and projects the screen asked to be led to, in order.
  final List<(BlockMachine, String)> led = [];

  @override
  void goTo(BlockMachine machine, String project) => led.add((machine, project));

  /// Changes what the planner lists, as its change stream does.
  void list(List<ProjectRow>? now) {
    projects = now;
    notifyListeners();
  }
}

/// A machine of the window, [host] being its organization host name where it is one.
BlockMachine machineOf(String id, String name, {String? host}) => BlockMachine(
  id: id,
  name: name,
  kind: host == null ? '' : 'host',
  isThisComputer: false,
  current: false,
  watched: true,
  reached: true,
  reach: '',
  host: host,
);

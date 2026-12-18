import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

import '../shared/http/planner_connection.dart' show plannerService;
import 'block_window.dart';
import 'local_planner.dart';
import 'planner_service.dart';

/// The machine [host] lists for [machine], or for this computer where [machine] is null; null where it lists none.
BlockMachine? listedMachine(BlockHost host, String? machine) =>
    host.machines.value.where((each) => machine == null ? each.isThisComputer : each.id == machine).firstOrNull;

/// The planner of [machine], this computer where it is null, reached through [host] alone: its connection, its
/// service's commands and its refusals' words are the machine's own, so nothing asked for one machine reaches another.
LocalPlanner plannerOfMachine(BlockHost host, {String? machine}) {
  var seen = false;
  BlockMachine? listed() {
    final found = listedMachine(host, machine);
    seen |= found != null;
    return found;
  }

  // A machine the window listed once and no longer is gone for good; one it has not listed yet may still come.
  String id() =>
      listed()?.id ??
      (seen
          ? throw const PlannerMachineGone()
          : throw const BlockConnectRefused(
              BlockConnectFailure.unreachable,
              'unreachable',
              'The window lists no machine for this planner yet.',
            ));
  return LocalPlanner(
    changes: Listenable.merge([host.machines, host.chosenProject]),
    reached: () => listed()?.reached ?? false,
    chosen: () => host.chosenProject.value,
    service: PlannerService(run: (argv) async => host.run(id(), argv)),
    connect: () async => host.connect(id(), plannerService),
    machineName: () => listed()?.name ?? 'this computer',
    limits: () => limitsOf(host, listed()),
    limitsAsked: () => host.limitsAsked,
    // The window knows which project is the one for work of no project, which no planner plans.
    unplanned: () => [
      for (final project in listed()?.projects ?? const <BlockProject>[])
        if (project.isDefault) project.name,
    ],
    logLevel: host.logLevel,
    log: host.log,
  );
}

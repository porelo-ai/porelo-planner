import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../http/planner_source.dart';
import '../planning_limits.dart';

/// Opens one socket to this computer's planner through [host]: the window's connection to the planner's socket of
/// the machine it lists as this computer, let go once the socket is open. Throws the [PlanningRefusal]
/// [plannerRefusalOfBlock] names where the window does not connect.
PlannerOpen plannerOpenOf(BlockHost host) => () async {
  final here = host.machines.value.where((machine) => machine.isThisComputer).firstOrNull;
  if (here == null) {
    throw const PlanningRefusal('PlannerUnreachable', {}, 'the window lists no machine for this computer');
  }
  final BlockConnection connection;
  try {
    connection = await host.connect(here.id, plannerService);
  } on BlockRefusal catch (refusal) {
    throw plannerRefusalOfBlock(refusal);
  }
  try {
    return await connection.open();
  } on BlockRefusal catch (refusal) {
    throw plannerRefusalOfBlock(refusal);
  } finally {
    // The socket open stays open; only the way to open more is let go.
    connection.close();
  }
};

/// Calls this account's planner once over a socket [open] gives, through the planning package's [callPlanner],
/// waiting [within] times [limits]' `services`; a refusal of the package is thrown as it is.
Future<PlannerAnswer> callOwnPlanner(
  String method,
  List<String> segments, {
  Map<String, Object?>? json,
  required PlannerOpen open,
  required Duration within,
  PlanningLimits limits = PlanningLimits.ones,
  required int maxBody,
}) => callPlanner(
  method,
  segments,
  open: open,
  json: json,
  timeout: limits.servicesOf(within),
  limits: limits,
  maxBody: maxBody,
);

import '../shared/http/planner_connection.dart';
import '../shared/planning_limits.dart';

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

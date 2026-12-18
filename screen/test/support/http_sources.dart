import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

/// The two sources a test reads and writes one planner with, over one connection.
class HttpSources {
  HttpSources(
    PlannerOpen open, {
    String label = 'planner',
    String machine = 'this computer',
    PlanningLimits limits = PlanningLimits.ones,
    Duration? timeout,
    Duration? writeTimeout,
    Duration loadStale = const Duration(seconds: 20),
    int maxBody = 16 * 1024 * 1024,
    Duration silence = const Duration(seconds: 45),
    Duration? backoff,
    Duration? backoffMost,
  }) : connection = PlannerConnection(
         open,
         label: label,
         machine: machine,
         limits: limits,
         timeout: timeout,
         writeTimeout: writeTimeout,
         loadStale: loadStale,
         maxBody: maxBody,
         silence: silence,
         backoff: backoff,
         backoffMost: backoffMost,
       );

  /// The way to the planner both go over.
  final PlannerConnection connection;

  late final tracker = HttpTrackerSource(connection);
  late final planner = HttpPlannerSource(connection);

  void close() => connection.close();
}

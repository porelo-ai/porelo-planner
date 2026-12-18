import '../board/board_client.dart';
import 'planner_source.dart';

/// A place that serves a board's planning and keeps its runs and plans.
class PlanningProvider extends BoardProvider {
  /// Takes what a [BoardProvider] takes and where its runs and plans are.
  const PlanningProvider({
    required super.name,
    required super.connected,
    required super.projects,
    required super.tracker,
    this.planner,
    super.projectEntries,
  });

  /// Where its runs and plans are; null where it keeps none, and then its board offers no start.
  final PlannerSource? planner;
}

/// Where the planning screen reads and writes: the providers of planning and what the window tells them.
abstract interface class PlanningClient implements BoardClient {
  @override
  List<PlanningProvider> get providers;
}

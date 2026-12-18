import 'package:flutter/foundation.dart';

import '../plans/planner_source.dart';
import '../shared/planning_machines.dart';
import 'tracker_source.dart';

/// One place that serves planning, with the projects it lists.
///
/// The window today knows several machines, each of which may plan the same project; a planning service of its own
/// is one provider.
class PlanningProvider {
  /// Takes the provider's stable name, whether it answers now, its projects, where its board is read and where
  /// its runs and plans are.
  const PlanningProvider({
    required this.name,
    required this.connected,
    required this.projects,
    required this.tracker,
    this.planner,
    this.projectEntries = const [],
  });

  /// The provider's stable name, shown beside its answers.
  final String name;

  /// Whether it answers now.
  final bool connected;

  /// The projects it lists.
  final List<String> projects;

  /// The planner's project counts, absent until its list supplies them.
  final List<PlanningProjectEntry> projectEntries;

  /// Where its board is read and written.
  final TrackerSource tracker;

  /// Where its runs and plans are; null where it keeps none, and then its board offers no start.
  final PlannerSource? planner;
}

/// Where the planning screen reads and writes: the providers of planning and what the window tells them.
///
/// It notifies its listeners when a provider, its projects or its connection change.
abstract interface class PlanningClient implements Listenable {
  /// Every provider known now, connected or not.
  List<PlanningProvider> get providers;

  /// The provider the window has chosen, preferred whenever it offers planning.
  String? get currentProvider;

  /// The project the window has chosen elsewhere, preferred when no project was chosen here.
  String? get chosenProject;
}

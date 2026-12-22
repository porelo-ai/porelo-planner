import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectRow;

import 'tracker_source.dart';

/// One place that serves planning, with the projects it lists.
///
/// The window today knows several machines, each of which may plan the same project; a planning service of its own
/// is one provider.
class BoardProvider {
  /// Takes the provider's stable name, whether it answers now, its projects and where its board is read.
  const BoardProvider({
    required this.name,
    required this.connected,
    required this.projects,
    required this.tracker,
    this.projectEntries = const [],
  });

  /// The provider's stable name, shown beside its answers.
  final String name;

  /// Whether it answers now.
  final bool connected;

  /// The projects it lists.
  final List<String> projects;

  /// The planner's project counts, absent until its list supplies them.
  final List<ProjectRow> projectEntries;

  /// Where its board is read and written.
  final TrackerSource tracker;
}

/// Where the boards are read and written: their providers and what the window tells them.
///
/// It notifies its listeners when a provider, its projects or its connection change.
abstract interface class BoardClient implements Listenable {
  /// Every provider known now, connected or not.
  List<BoardProvider> get providers;

  /// The provider the window has chosen, preferred whenever it offers planning.
  String? get currentProvider;

  /// The project the window has chosen elsewhere, preferred when no project was chosen here.
  String? get chosenProject;
}

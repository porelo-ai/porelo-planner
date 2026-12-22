import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectRow, ProjectRowState;

/// One project of the list a planner answers: what the planner says of it, the counts of its work record where it
/// knows them, and the host of a project planned elsewhere.
extension ProjectRowView on ProjectRow {
  /// Whether this machine's planner plans the project, so that its count and its board are this planner's.
  bool get plannedHere => switch (state) {
    ProjectRowState.open ||
    ProjectRowState.opening ||
    ProjectRowState.unreadable ||
    ProjectRowState.vaultLocked => true,
    _ => false,
  };

  /// Refuses a row this screen cannot take in: a state it does not know, a count below none or of a project planned
  /// elsewhere, and a host where none is due or none where one is.
  void check() {
    if (!plannedHere &&
        state != ProjectRowState.elsewhere &&
        state != ProjectRowState.unknown &&
        state != ProjectRowState.noRepository) {
      throw const FormatException('The planner listed a project of a state this screen does not know');
    }
    if ((needsYou ?? 0) < 0 || (atWork ?? 0) < 0) {
      throw const FormatException('The planner listed a project with a count below none');
    }
    if (!plannedHere && (needsYou != null || atWork != null)) {
      throw const FormatException('A project planned elsewhere has no count of this planner');
    }
    if ((state == ProjectRowState.elsewhere) != (host != null)) {
      throw const FormatException('Only a project planned elsewhere names its host, and it must');
    }
  }

  /// Whether [other] says the same.
  bool same(ProjectRow other) => jsonEncode(other) == jsonEncode(this);
}

/// Why the projects of a planner are not known.
enum PlanningProjectsGap {
  /// The list is being read.
  notRead,

  /// The planner answered a list this screen cannot read.
  unreadable,

  /// The planner does not answer.
  noAnswer,
}

/// What a window may also give the screen: the machine the screen shows, the machines it knows and the projects of
/// that machine's planner alone.
///
/// Optional: the screen finds it by `host is PlanningMachineProjects` and shows no machine header to a host without it,
/// or whose planner lists no projects.
abstract interface class PlanningMachineProjects {
  /// Notifies when the machines or the planner's list change, so the header alone is drawn again.
  Listenable get changes;

  /// Whether this machine's planner lists projects at all; where it does not, no header is shown.
  bool get listsProjects;

  /// Why [projects] is null.
  PlanningProjectsGap get gap;

  /// The machine whose planner the screen shows, or null while the window lists none that is this computer.
  BlockMachine? get machine;

  /// Every machine of the window, this one among them.
  List<BlockMachine> get machines;

  /// What this machine's planner lists, or null while it does not answer, which is never the same as an empty list.
  List<ProjectRow>? get projects;

  /// Opens [project]'s board on [machine]'s planner.
  void goTo(BlockMachine machine, String project);
}

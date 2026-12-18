import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';

import '../../shared/hooks.dart';
import '../items_directory.dart';
import '../planning_board.dart';
import '../../plans/project_work.dart';

/// What the planning screen hands the board page: the board, where the place stands and what the window gives for
/// starting work, none of it kept by the page itself.
class BoardSettings {
  /// Takes everything the board page reads from outside.
  const BoardSettings({
    required this.pageButton,
    required this.pageNote,
    required this.board,
    required this.host,
    required this.filter,
    required this.projects,
    required this.select,
    required this.providerProblems,
    required this.onNeedsYou,
    required this.onStory,
    required this.onIssue,
    required this.press,
    this.chooseDiscussion,
    required this.agents,
    required this.wizards,
    required this.machines,
    required this.unavailableMachines,
    required this.chooseDirectory,
    required this.work,
  });

  /// The running work of the board's project as the boards read it, or null where none is read.
  final ValueListenable<ProjectWorkState>? work;

  /// The window's folder dialog, or null for the screen's typed path.
  final PlanningChooseDirectory? chooseDirectory;

  /// The window's own button for the page, or null.
  final Widget? pageButton;

  /// The window's own words for the page, or null.
  final Widget? pageNote;

  /// The board shown.
  final PlanningBoard board;

  /// Where the screen stands, and what the window opens for it.
  final PlanningHost host;

  /// The filter the place asks for, or null for every story.
  final PlanningFilter? filter;

  /// The projects to choose from where no machine header offers the choice.
  final List<String> projects;

  /// Shows another project's board.
  final ValueChanged<String> select;

  /// The problems of the board's provider.
  final List<String> providerProblems;

  /// Opens Needs you.
  final VoidCallback onNeedsYou;

  /// Opens a story's page.
  final ValueChanged<String> onStory;

  /// Opens an issue's page: its story, then the issue.
  final void Function(String, String) onIssue;

  /// What the window does for a start the person pressed; null for nothing.
  final PlanningPress? press;

  /// Asks the person which agent and model discuss an idea; null where the board's own hooks or the work rule choose.
  final PlanningChooseDiscussion? chooseDiscussion;

  /// The agents a start may choose.
  final PlanningAgents agents;

  /// The window's wizard that shows Start work's steps, or null.
  final PlanningWizards? wizards;

  /// The machine each board's work runs on.
  final Map<PlanningBoard, String> machines;

  /// The machines that cannot be used now.
  final List<String> unavailableMachines;
}

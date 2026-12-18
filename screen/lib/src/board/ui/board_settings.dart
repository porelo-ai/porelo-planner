import 'package:flutter/widgets.dart';

import '../../shared/hooks.dart';
import '../items_directory.dart';
import '../planning_board.dart';
import '../board_place.dart';
import 'board_places.dart';

/// What the planning screen hands the board page: the board, where the place stands and what fills its places, none of it kept by the page itself.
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
    required this.machine,
    this.places = const NoPlaces(),
    required this.chooseDirectory,
  });

  /// The window's folder dialog, or null for the screen's typed path.
  final BoardChooseDirectory? chooseDirectory;

  /// The window's own button for the page, or null.
  final Widget? pageButton;

  /// The window's own words for the page, or null.
  final Widget? pageNote;

  /// The board shown.
  final ProjectBoard board;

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

  /// The provider supplying the board.
  final String machine;

  /// What fills the places of the board's page; each is empty without it.
  final BoardPlaces places;
}

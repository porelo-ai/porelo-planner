import 'package:flutter/material.dart';

import '../../shared/hooks.dart';
import '../board_place.dart';
import '../items_directory.dart';
import '../planning_board.dart';
import 'actions.dart';
import 'board_places.dart';
import 'board_settings.dart';
import 'machine_frame.dart';
import 'planning_detail_view.dart';
import 'planning_view.dart';

/// The board of one machine's projects, and the story or issue opened from it.
class BoardPages extends StatelessWidget {
  /// Takes the boards the window keeps and where the page stands.
  const BoardPages({
    required this.boards,
    required this.host,
    required this.place,
    this.placesOf,
    this.needsCount,
    this.pageButton,
    this.pageNote,
    this.chooseDirectory,
    super.key,
  });

  /// The projects and their providers, kept by the window while the page is not shown.
  final MachineBoards boards;

  /// Where the page stands, and what the window opens for it.
  final PlanningHost host;

  /// Where the page stands now.
  final BoardPlace place;

  /// What fills the places of a board's pages; each is empty without it.
  final BoardPlaces Function(ProjectBoard board)? placesOf;

  /// How many items of a board need the person; without it the header counts none beyond the planner's list.
  final int? Function(ProjectBoard board)? needsCount;

  /// The window's own button for the page, such as its help.
  final Widget? pageButton;

  /// The window's own words for the page.
  final Widget? pageNote;

  /// The window's folder dialog, through which a local project's planning directory is chosen; without one the
  /// page takes a typed path.
  final BoardChooseDirectory? chooseDirectory;

  // Another project keeps the filter, as the window's history keeps it.
  void _select(String project) {
    boards.select(project);
    final selected = boards.selected;
    host.go(
      BoardPlace(
        project: project,
        source: selected == null ? null : boards.sourceOf(selected),
        filter: switch (host.place) {
          BoardPlace(:final filter) => filter,
          _ => null,
        },
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final opened = place.story != null;
    final board = opened ? boards.at(place.source, place.project) : boards.selected;
    return MachineFrame(
      boards: boards,
      host: host,
      board: board,
      needsCount: needsCount ?? (board) => boards.entryOf(board)?.needsYou,
      select: _select,
      child: board == null
          ? NoBoardPage(
              opened: opened,
              onBack: () => host.go(BoardPlace(filter: place.filter)),
              pageButton: pageButton,
              pageNote: pageNote,
            )
          : Stack(
              fit: StackFit.expand,
              children: [
                Offstage(
                  offstage: opened,
                  child: BoardPage(
                    key: ObjectKey(board),
                    settings: BoardSettings(
                      // Kept mounted under a detail page, the board leaves the window's widgets to that page, built
                      // once.
                      pageButton: opened ? null : pageButton,
                      pageNote: opened ? null : pageNote,
                      board: board,
                      host: host,
                      filter: place.filter,
                      projects: boards.projects,
                      select: _select,
                      providerProblems: boards.problemsFor(board),
                      onNeedsYou: host.openNeedsYou,
                      machine: boards.machinesOf(board)[board] ?? '',
                      places: placesOf?.call(board) ?? const NoPlaces(),
                      chooseDirectory: chooseDirectory,
                      onStory: (story) => openPlanningAction(boards, host, board, story).run(),
                      onIssue: (story, issue) => openPlanningAction(boards, host, board, story, issue: issue).run(),
                    ),
                  ),
                ),
                if (opened)
                  OpenedItem(
                    boards: boards,
                    host: host,
                    board: board,
                    place: place,
                    places: placesOf?.call(board) ?? const NoPlaces(),
                    pageButton: pageButton,
                    pageNote: pageNote,
                  ),
              ],
            ),
    );
  }
}

/// The story or issue [place] names, over the page it was opened from, to which its first crumb returns.
class OpenedItem extends StatelessWidget {
  /// Takes the board that holds the item and the place that names it.
  const OpenedItem({
    required this.boards,
    required this.host,
    required this.board,
    required this.place,
    required this.places,
    this.pageButton,
    this.pageNote,
    super.key,
  });

  /// The machine's boards.
  final MachineBoards boards;

  /// The window.
  final PlanningHost host;

  /// The board that holds the item.
  final ProjectBoard board;

  /// The place that names the item.
  final PlanningPlace place;

  /// What fills the places of the item's pages.
  final BoardPlaces places;

  /// The window's own button for the page.
  final Widget? pageButton;

  /// The window's own words for the page.
  final Widget? pageNote;

  @override
  Widget build(BuildContext context) {
    final story = place.story!;
    void open(String story, [String? issue]) => openPlanningAction(boards, host, board, story, issue: issue).run();
    return BoardDetailView(
      key: ValueKey((board, story, place.issue)),
      pageButton: pageButton,
      pageNote: pageNote,
      board: board,
      places: places,
      story: story,
      issue: place.issue,
      onBoard: () => host.go(place.to(project: board.project, source: boards.sourceOf(board))),
      onParent: () => open(story),
      onStory: open,
      onIssue: (issue) => open(story, issue),
      onIssueOf: open,
      openLink: host.openLink,
    );
  }
}

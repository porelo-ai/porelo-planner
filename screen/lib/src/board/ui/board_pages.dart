import 'package:material_ui/material_ui.dart';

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
import '../../shared/reading.dart';
import '../../shared/ui/kept_under.dart';
import '../../shared/ui/style.dart';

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
    final analysis = place.analysis;
    final item = place.story != null;
    final opened = item || analysis != null;
    final board = opened ? boards.at(place.source, place.project) : boards.selected;
    final places = board == null ? null : placesOf?.call(board);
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
                KeptUnder(
                  hidden: opened,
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
                      places: places ?? const NoPlaces(),
                      chooseDirectory: chooseDirectory,
                      onStory: (story) => openPlanningAction(boards, host, board, story).run(),
                      onIssue: (story, issue) => openPlanningAction(boards, host, board, story, issue: issue).run(),
                    ),
                  ),
                ),
                if (item)
                  KeptUnder(
                    hidden: analysis != null,
                    child: OpenedItem(
                      boards: boards,
                      host: host,
                      board: board,
                      place: place.beneath,
                      places: places ?? const NoPlaces(),
                      pageButton: pageButton,
                      pageNote: pageNote,
                    ),
                  ),
                if (analysis != null)
                  AnalysisPage(
                    analyses: places?.analyses,
                    analysis: analysis,
                    story: place.story,
                    onBoard: () => host.go(
                      BoardPlace(project: board.project, source: boards.sourceOf(board), filter: place.filter),
                    ),
                    onBack: () => host.go(place.beneath),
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
      files: switch (host) {
        final PlanningFiles files => files,
        _ => null,
      },
      openLink: host.openLink,
    );
  }
}

/// An analysis's page over the board or the story it was opened from, to which its crumbs return.
class AnalysisPage extends StatelessWidget {
  /// Takes the board's analyses, the analysis and the story it was opened from, null for the board.
  const AnalysisPage({
    required this.analyses,
    required this.analysis,
    required this.story,
    required this.onBoard,
    required this.onBack,
    super.key,
  });

  /// The board's analyses; null where nothing here analyzes its stories.
  final BoardAnalyses? analyses;

  /// The analysis's id.
  final String analysis;

  /// The story it was opened from, or null for the board.
  final String? story;

  /// Returns to the board.
  final VoidCallback onBoard;

  /// Returns to where it was opened from.
  final VoidCallback onBack;

  @override
  Widget build(BuildContext context) => ColoredBox(
    color: Theme.of(context).colorScheme.surface,
    child: SingleChildScrollView(
      key: const Key('planning-analysis'),
      padding: const EdgeInsets.all(Space.normal),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Wrap(
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              TextButton(key: const Key('planning-crumb 0'), onPressed: onBoard, child: const Text('Board')),
              if (story case final story?) ...[
                const Text('›'),
                TextButton(key: const Key('planning-crumb 1'), onPressed: onBack, child: Text(planningShown(story))),
              ],
              const Text('›'),
              const Padding(
                padding: EdgeInsets.symmetric(horizontal: Space.small),
                child: Text('Analysis'),
              ),
            ],
          ),
          const SizedBox(height: Space.small),
          switch (analyses) {
            final analyses? => analyses.page(context, analysis),
            null => const Text('This planner analyzes no stories.', key: Key('planning-analysis-none')),
          },
        ],
      ),
    ),
  );
}

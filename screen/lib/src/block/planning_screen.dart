import 'package:material_ui/material_ui.dart';

import '../board/board_place.dart';
import '../board/items_directory.dart';
import '../board/planning_board.dart';
import '../board/ui/board_places.dart';
import '../board/ui/board_pages.dart';
import '../plans/board_runs.dart';
import '../plans/machine_plans.dart';
import '../plans/planner_draft_analysis.dart';
import '../plans/plans_place.dart';
import '../plans/plans_pages.dart';
import '../plans/start_hooks.dart';
import '../shared/hooks.dart';

/// The planning board, its stories and issues, and their unsaved moves, supplied by the client's providers.
class PlanningScreen extends StatelessWidget {
  /// Takes the boards the window keeps and the hooks through which the window takes part.
  const PlanningScreen({
    required this.plans,
    required this.host,
    required this.press,
    this.chooseDiscussion,
    required this.taskChanges,
    required this.agents,
    this.wizards,
    this.pageButton,
    this.pageNote,
    this.chooseDirectory,
    this.plansSortKept,
    this.keepPlansSort,
    super.key,
  });

  /// The Plans page's sort kept for the machine shown, by its name; null for the first.
  final String? plansSortKept;

  /// Keeps the Plans page's sort for the machine shown.
  final void Function(String sort)? keepPlansSort;

  /// The window's folder dialog, through which a local project's planning directory is chosen; without one the
  /// screen takes a typed path.
  final BoardChooseDirectory? chooseDirectory;

  /// The window's own words for the page, such as a first visit's explanation, shown under the board's head row and
  /// under a story's or an issue's breadcrumb; none when null.
  final Widget? pageNote;

  /// The window's own button for the page, such as its help, shown beside the screen's title: after the board's head
  /// and at the end of a story's or an issue's breadcrumb; none when null.
  final Widget? pageButton;

  /// The machine's boards, runs and plans, kept by the window while the screen is not shown.
  final MachinePlans plans;

  /// Where the screen stands, and what the window opens for it.
  final PlanningHost host;

  /// What the window does for a start the person pressed; null for nothing.
  final PlanningPress? press;

  /// Asks the person which agent and model discuss an idea; null where the planner's work rule chooses.
  final PlanningChooseDiscussion? chooseDiscussion;

  /// What the screen shows of a run, and what the window does with it.
  final PlanningTaskChanges taskChanges;

  /// The agents a start may choose.
  final PlanningAgents agents;

  /// The window's wizard that shows Start work's steps, or null for the screen's own frame.
  final PlanningWizards? wizards;

  PlanningStartHooks get _hooks => PlanningStartHooks(
    press: press,
    chooseDiscussion: chooseDiscussion,
    agents: agents,
    wizards: wizards,
    machines: plans.boards.machinesOf,
    unavailableMachines: plans.boards.unavailableMachinesOf,
  );

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: Listenable.merge([plans, host]),
    builder: (context, _) {
      for (final board in plans.boards.sources) {
        board.runs.taskChanges = taskChanges;
        // A window that handed the boards no start hooks still starts from a row once the screen was shown.
        board.runs.startHooks ??= _hooks;
      }
      BoardPlaces placesOf(ProjectBoard board) => plans.placesOf(board, hooks: _hooks, host: host);
      return switch (host.place) {
        final PlansPlace place => PlansPages(
          plans: plans,
          host: host,
          place: place,
          placesOf: placesOf,
          sortKept: plansSortKept,
          keepSort: keepPlansSort,
          pageButton: pageButton,
          pageNote: pageNote,
          // A draft's check that waits for its analysis opens that analysis, as the planner's answer names it.
          draftAnalysis: const PlannerDraftAnalysis(),
        ),
        final place => BoardPages(
          boards: plans.boards,
          host: host,
          place: place is BoardPlace ? place : const BoardPlace(),
          placesOf: placesOf,
          needsCount: plans.needsCount,
          chooseDirectory: chooseDirectory,
          pageButton: pageButton,
          pageNote: pageNote,
        ),
      };
    },
  );
}

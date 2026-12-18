import 'dart:async';

import 'package:flutter/material.dart';

import '../hooks.dart';
import '../items_directory.dart';
import '../plan/plan_view.dart';
import '../plan/plans_page.dart';
import '../planning_board.dart';
import '../planning_limits.dart';
import '../planning_machines.dart';
import 'actions.dart';
import 'board_settings.dart';
import 'planning_detail_view.dart';
import 'planner_header.dart';
import 'planning_open_work.dart';
import 'planning_view.dart';
import 'style.dart';

final _planningLeaveDialogs = Expando<bool>();

/// Asks before leaving while a save waits for the planner's answer: a save other than a move, or a move being sent.
/// A move the planner took into its queue asks nothing: the planner writes it whether the window stays or not, and the
/// board shows how it ended when it is opened again.
Future<bool> confirmPlanningLeave(BuildContext context, Iterable<PlanningBoard> boards, {bool quitting = false}) async {
  final watched = boards.toList();
  final navigator = Navigator.of(context);
  if (_planningLeaveDialogs[navigator] == true) return false;
  bool waits(PlanningBoard board) => board.saving || board.sendsMoves;
  if (!watched.any(waits)) return true;
  _planningLeaveDialogs[navigator] = true;
  try {
    return await showDialog<bool>(
          context: context,
          builder: (context) => ListenableBuilder(
            listenable: Listenable.merge(watched),
            builder: (context, _) {
              final saving = watched.any(waits);
              return AlertDialog(
                title: Text(saving ? 'Planning is saving' : 'Planning saved'),
                content: Text(
                  saving
                      ? 'Wait for the planner’s answer before leaving.'
                      : 'The planning changes are saved. You can continue.',
                ),
                actions: [
                  TextButton(
                    key: const Key('planning-stay'),
                    onPressed: () => Navigator.pop(context, false),
                    child: const Text('Keep editing'),
                  ),
                  if (!saving)
                    TextButton(
                      key: const Key('planning-leave'),
                      onPressed: () => Navigator.pop(context, true),
                      child: Text(quitting ? 'Close' : 'Leave'),
                    ),
                ],
              );
            },
          ),
        ) ??
        false;
  } finally {
    _planningLeaveDialogs[navigator] = false;
  }
}

/// The planning board, its stories and issues, and their unsaved moves, supplied by the client's providers.
class PlanningScreen extends StatelessWidget {
  /// Takes the boards the window keeps and the hooks through which the window takes part.
  const PlanningScreen({
    required this.boards,
    required this.host,
    required this.press,
    this.chooseDiscussion,
    required this.taskChanges,
    required this.agents,
    this.wizards,
    this.pageButton,
    this.pageNote,
    this.limits,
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
  final PlanningChooseDirectory? chooseDirectory;

  /// The factors the screen's own limits follow, the shown board's when null.
  final PlanningLimits? limits;

  /// The window's own words for the page, such as a first visit's explanation, shown under the board's head row and
  /// under a story's or an issue's breadcrumb; none when null.
  final Widget? pageNote;

  /// The window's own button for the page, such as its help, shown beside the screen's title: after the board's head
  /// and at the end of a story's or an issue's breadcrumb; none when null.
  final Widget? pageButton;

  /// The projects and their planning providers, kept by the window while the screen is not shown.
  final PlanningBoards boards;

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

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: Listenable.merge([boards, host]),
    builder: (context, _) {
      for (final board in boards.sources) {
        board.taskChanges = taskChanges;
        // A window that handed the boards no start hooks still starts from a row once the screen was shown.
        board.startHooks ??= PlanningStartHooks(
          press: press,
          chooseDiscussion: chooseDiscussion,
          agents: agents,
          wizards: wizards,
          machines: boards.machinesOf,
          unavailableMachines: boards.unavailableMachinesOf,
        );
      }
      final place = host.place;
      final detailBoard = boards.at(place.source, place.project);
      final pinned = place.story != null;
      final board = pinned ? detailBoard : boards.selected;
      // Another project keeps the view and filter, as the window's history keeps them.
      void select(String project) {
        boards.select(project);
        final selected = boards.selected;
        host.go(
          PlanningPlace(
            project: project,
            source: selected == null ? null : boards.sourceOf(selected),
            view: host.place.view,
            filter: host.place.filter,
          ),
        );
      }

      // The machine's header stands over every page, a board or none, so a planner out of reach is said above the
      // words that no project was read.
      Widget framed(Widget page) {
        if (host is! PlanningMachineProjects) return page;
        final machines = host as PlanningMachineProjects;
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            ListenableBuilder(
              listenable: machines.changes,
              builder: (context, _) {
                final machine = machines.machine;
                if (machine == null || !machines.listsProjects) return const SizedBox.shrink();
                return Padding(
                  padding: const EdgeInsets.fromLTRB(Space.wide, Space.small, Space.wide, 0),
                  child: PlannerHeader(
                    view: machines,
                    machine: machine,
                    project: board?.project,
                    showable: boards.projects.contains,
                    shownCount: board == null || !board.live ? null : () => boards.needsCount(board),
                    choose: (name) => unawaited(_choose(context, boards, name, select)),
                    leave: () => confirmPlanningLeave(context, boards.sources),
                  ),
                );
              },
            ),
            Expanded(child: page),
          ],
        );
      }

      // The machine's plans stand for every project, so they are shown with or without a board chosen.
      if (place.view == PlanningView.plans && place.story == null) {
        final machine = host is PlanningMachineProjects ? (host as PlanningMachineProjects).machine : null;
        return framed(
          PlansPage(
            plans: boards.plans,
            host: host,
            provider: boards.plansProvider,
            machine: machine == null || machine.isThisComputer ? null : machine.name,
            projects: boards.projects,
            sortKept: plansSortKept,
            keepSort: keepPlansSort,
            pageButton: pageButton,
            pageNote: pageNote,
            onOpen: (plan) {
              final owner = boards.sources.where((each) => each.project == plan.project).firstOrNull;
              host.go(
                PlanningPlace(
                  project: plan.project,
                  source: owner == null ? null : boards.sourceOf(owner),
                  view: PlanningView.plan,
                  plan: plan.id,
                ),
              );
            },
          ),
        );
      }
      if (board == null) {
        return framed(
          Column(
            children: [
              Row(
                children: [
                  TextButton(
                    key: const Key('planning-crumb 0'),
                    onPressed: () => host.go(PlanningPlace(view: place.view, filter: place.filter)),
                    child: const Text('Board'),
                  ),
                  ?pageButton,
                ],
              ),
              ?pageNote,
              Text(
                pinned
                    ? 'The planner supplying this planning item is no longer available.'
                    : 'No project planning has been read from the planner.',
              ),
            ],
          ),
        );
      }
      void open(PlanningBoard owner, String story, [String? issue]) =>
          openPlanningAction(boards, host, owner, story, issue: issue).run();
      return framed(
        Stack(
          fit: StackFit.expand,
          children: [
            Offstage(
              offstage: place.story != null,
              child: switch (place.view) {
                PlanningView.board => BoardView(
                  key: ObjectKey(board),
                  settings: BoardSettings(
                    // Kept mounted under a detail page, the board leaves the window's widgets to that page, built once.
                    pageButton: place.story == null ? pageButton : null,
                    pageNote: place.story == null ? pageNote : null,
                    board: board,
                    host: host,
                    filter: place.filter,
                    projects: boards.projects,
                    select: select,
                    providerProblems: boards.problemsFor(board),
                    onNeedsYou: host.openNeedsYou,
                    press: press,
                    chooseDiscussion: chooseDiscussion,
                    agents: agents,
                    wizards: wizards,
                    unavailableMachines: boards.unavailableMachinesOf(board),
                    machines: boards.machinesOf(board),
                    chooseDirectory: chooseDirectory,
                    work: boards.workOf(board),
                    onStory: (story) => open(board, story),
                    onIssue: (story, issue) => open(board, story, issue),
                  ),
                ),
                PlanningView.openWork => PlanningOpenWorkView(
                  key: ObjectKey(board),
                  limits: limits ?? board.limits,
                  pageButton: place.story == null ? pageButton : null,
                  pageNote: place.story == null ? pageNote : null,
                  board: board,
                  host: host,
                  providerProblems: boards.problemsFor(board),
                  onNeedsYou: host.openNeedsYou,
                  press: press,
                  agents: agents,
                  wizards: wizards,
                  unavailableMachines: boards.unavailableMachinesOf(board),
                  machines: boards.machinesOf(board),
                  chooseDirectory: chooseDirectory,
                  onStory: (story) => open(board, story),
                  onIssue: (story, issue) => open(board, story, issue),
                ),
                PlanningView.plan => PlanningPlanView(
                  key: ObjectKey(board),
                  board: board,
                  openLink: host.openLink,
                  host: host,
                  provider: boards.machinesOf(board)[board] ?? '',
                  plan: place.plan,
                  onPlansChanged: () => unawaited(boards.plans.read()),
                ),
                PlanningView.plans => const SizedBox.shrink(),
              },
            ),
            if (place.story != null && detailBoard != null)
              PlanningDetailView(
                key: ValueKey((detailBoard, place.story, place.issue)),
                pageButton: pageButton,
                pageNote: pageNote,
                press: press,
                agents: agents,
                wizards: wizards,
                machines: boards.machinesOf(detailBoard),
                unavailableMachines: boards.unavailableMachinesOf(detailBoard),
                board: detailBoard,
                story: place.story!,
                issue: place.issue,
                onBoard: () => host.go(
                  PlanningPlace(
                    project: detailBoard.project,
                    source: boards.sourceOf(detailBoard),
                    view: place.view,
                    filter: place.filter,
                  ),
                ),
                onParent: () => open(detailBoard, place.story!),
                onStory: (story) => open(detailBoard, story),
                onIssue: (issue) => open(detailBoard, place.story!, issue),
                onIssueOf: (story, issue) => open(detailBoard, story, issue),
                onTask: (task) => taskChanges.open(detailBoard, task),
                taskUnavailable: (task) => taskChanges.unavailable(detailBoard, task),
                openLink: host.openLink,
              ),
          ],
        ),
      );
    },
  );
}

/// Shows [name]'s board once nothing is left unsaved on the one shown, or after the person chose to leave it.
Future<void> _choose(BuildContext context, PlanningBoards boards, String name, void Function(String) select) async {
  if (await confirmPlanningLeave(context, [?boards.selected]) && context.mounted) select(name);
}

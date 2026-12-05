import 'dart:async';

import 'package:flutter/material.dart';

import '../hooks.dart';
import '../items_directory.dart';
import '../planning_board.dart';
import '../planning_limits.dart';
import 'actions.dart';
import 'board_settings.dart';
import 'planning_detail_view.dart';
import 'planning_open_work.dart';
import 'planning_view.dart';

final _planningLeaveDialogs = Expando<bool>();

/// Asks before leaving while a move's save is still out; it must be answered or seen on the board first.
Future<bool> confirmPlanningLeave(BuildContext context, Iterable<PlanningBoard> boards, {bool quitting = false}) async {
  final watched = boards.toList();
  final navigator = Navigator.of(context);
  if (_planningLeaveDialogs[navigator] == true) return false;
  if (!watched.any((board) => board.pending.isNotEmpty || board.saving)) return true;
  _planningLeaveDialogs[navigator] = true;
  try {
    return await showDialog<bool>(
          context: context,
          builder: (context) => ListenableBuilder(
            listenable: Listenable.merge(watched),
            builder: (context, _) {
              final saving = watched.any((board) => board.saving);
              final pending = watched.any((board) => board.pending.isNotEmpty);
              return AlertDialog(
                title: Text(
                  saving
                      ? 'Planning is saving'
                      : pending
                      ? 'A move is still being saved'
                      : 'Planning saved',
                ),
                content: Text(
                  saving
                      ? 'Wait for the planner’s answer before leaving.'
                      : !pending
                      ? 'The planning changes are saved. You can continue.'
                      : quitting
                      ? 'The planner has not shown the move on the board yet. Close anyway?'
                      : 'The planner has not shown the move on the board yet. Leave anyway?',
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
                      child: Text(quitting ? 'Close anyway' : 'Leave anyway'),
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
    required this.startTask,
    required this.taskChanges,
    required this.agents,
    this.wizards,
    this.pageButton,
    this.pageNote,
    this.limits,
    this.chooseDirectory,
    super.key,
  });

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

  /// How a start of story work reaches the window.
  final PlanningStartTask startTask;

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
        board.startTask = startTask;
        board.taskChanges = taskChanges;
        // A window that handed the boards no start hooks still starts from a row once the screen was shown.
        board.startHooks ??= PlanningStartHooks(
          startTask: startTask,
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
      if (board == null) {
        return Column(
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
        );
      }
      void open(PlanningBoard owner, String story, [String? issue]) =>
          openPlanningAction(boards, host, owner, story, issue: issue).run();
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

      return Stack(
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
                  onStarted: taskChanges.started,
                  startTask: startTask,
                  agents: agents,
                  wizards: wizards,
                  unavailableMachines: boards.unavailableMachinesOf(board),
                  machines: boards.machinesOf(board),
                  chooseDirectory: chooseDirectory,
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
                projects: boards.projects,
                select: select,
                providerProblems: boards.problemsFor(board),
                onNeedsYou: host.openNeedsYou,
                onStarted: taskChanges.started,
                startTask: startTask,
                agents: agents,
                wizards: wizards,
                unavailableMachines: boards.unavailableMachinesOf(board),
                machines: boards.machinesOf(board),
                chooseDirectory: chooseDirectory,
                onStory: (story) => open(board, story),
                onIssue: (story, issue) => open(board, story, issue),
              ),
            },
          ),
          if (place.story != null && detailBoard != null)
            PlanningDetailView(
              key: ValueKey((detailBoard, place.story, place.issue)),
              pageButton: pageButton,
              pageNote: pageNote,
              startTask: startTask,
              agents: agents,
              wizards: wizards,
              machines: boards.machinesOf(detailBoard),
              unavailableMachines: boards.unavailableMachinesOf(detailBoard),
              onStarted: taskChanges.started,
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
      );
    },
  );
}

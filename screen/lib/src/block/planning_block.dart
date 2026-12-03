import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../hooks.dart';
import '../planning_board.dart';
import '../story_work.dart';
import '../ui/actions.dart';
import '../ui/open_work_figures.dart';
import '../ui/planning_view.dart';
import 'block_place.dart';
import 'block_window.dart';

/// The planning screen as one building block of the window: its pages, its entry at the rail's top with its counts,
/// the count of reviews beside Needs you, its place and its commands. It asks the window through [BlockHost] alone.
class PlanningBlock implements Block {
  /// Draws the boards of [client] and asks [host]; [planner] is the provider's name of this computer's planner, the
  /// only one the window unlocks a vault or hands a token on for. A start of story work goes through [startTask], an
  /// offered one through [startOffered], and what a run does through [taskChanges].
  PlanningBlock(
    this.host, {
    required this.client,
    required this.startTask,
    required this.taskChanges,
    this.startOffered,
    this.seen,
    String? planner,
  }) : _planning = BlockPlanningHost(host, planner: planner) {
    boards.addListener(_changed);
    boards.review.addListener(_changed);
    boards.open.addListener(_changed);
    host.addListener(_changed);
    _changed();
  }

  /// The window.
  final BlockHost host;

  /// The providers of planning.
  final PlanningClient client;

  /// How a start of story work is made.
  final PlanningStartTask startTask;

  /// How a start the planner offers without a press is made, or null where none is.
  final PlanningStartTask? startOffered;

  /// What a run's tasks are opened, followed and stopped through.
  final PlanningTaskChanges taskChanges;

  /// What the person marked seen, or null where nothing keeps marks.
  final PlanningSeen? seen;

  final BlockPlanningHost _planning;

  late final _agents = BlockPlanningAgents(host, client, project: () => _planning.place.project);
  late final _wizards = BlockPlanningWizards(host);

  /// The boards, kept while the page is not shown.
  late final boards = PlanningBoards(
    client,
    startTask: startTask,
    startOffered: startOffered,
    agents: _agents,
    wizards: _wizards,
    seen: seen,
    taskChanges: taskChanges,
  );

  final _entries = ValueNotifier<List<BlockEntry>>(const []);
  final _none = ValueNotifier<List<BlockEntry>>(const []);
  final _badges = ValueNotifier<List<BlockBadge>>(const []);
  final _panels = ValueNotifier<List<BlockPanel>>(const []);
  final _about = ValueNotifier<List<String>>(const []);
  final _tasks = ValueNotifier<int>(0);
  bool _disposed = false;

  @override
  String get id => 'planning';

  @override
  String get name => 'Planning';

  @override
  ValueListenable<List<BlockEntry>> entries(String? machine) => machine == null ? _entries : _none;

  @override
  ValueListenable<List<BlockBadge>> get badges => _badges;

  void _changed() {
    if (_disposed) return;
    final place = planningPlaceOf((host.place ?? _planning.drawn)?.place);
    final project = place.project;
    final entries = [
      BlockEntry(
        id: 'planning',
        place: planningPlaceWritten(const PlanningPlace()),
        label: name,
        icon: Icons.view_kanban_outlined,
      ),
      for (final view in PlanningView.values) ...[
        BlockEntry(
          id: view.name,
          parent: 'planning',
          place: planningPlaceWritten(PlanningPlace(project: project, source: place.source, view: view)),
          label: _viewName(view),
          icon: switch (view) {
            PlanningView.board => Icons.view_column_outlined,
            PlanningView.openWork => Icons.checklist_outlined,
          },
          count: view == PlanningView.openWork ? boards.open.value : null,
        ),
        if (host.place != null && place.story != null && place.view == view)
          BlockEntry(
            id: 'story',
            parent: view.name,
            place: planningPlaceWritten(place.copyWith(issue: () => null)),
            label: '› ${place.story}',
            icon: Icons.article_outlined,
          ),
      ],
    ];
    // The boards notify on every step of a read; the window draws its rail anew only where a row changed.
    if (!listEquals(_entries.value.map(_row).toList(), entries.map(_row).toList())) _entries.value = entries;
    final review = boards.review.value;
    final badges = [
      if (review != null)
        BlockBadge(
          count: review,
          words: review == 1 ? '1 story waits for your review' : '$review stories wait for your review',
          place: BlockPlace(place: planningPlaceWritten(_reviewPlace())),
        ),
    ];
    if (!listEquals(_badges.value.map(_mark).toList(), badges.map(_mark).toList())) _badges.value = badges;
  }

  static Object _row(BlockEntry entry) => (entry.id, entry.parent, entry.place, entry.label, entry.count);

  static Object _mark(BlockBadge badge) => (badge.count, badge.words, badge.place);

  /// The board filtered to the stories waiting for review: on the project shown when it has some, else on the first
  /// project that has some, since the count covers every project and a board shows one.
  PlanningPlace _reviewPlace() {
    // Only a live board is one the count was taken from; a stale one may still say reviews that are gone.
    bool reviewing(PlanningBoard board) {
      if (!board.live || board.unsupported) return false;
      final waiting = planningStoryReviewState(board.snapshot);
      return waiting != null && board.stories.any((story) => story.state == waiting);
    }

    final shown = boards.selected;
    final board = shown != null && reviewing(shown) ? shown : boards.sources.where(reviewing).firstOrNull;
    return PlanningPlace(
      project: board?.project,
      source: board == null ? null : boards.sourceOf(board),
      filter: PlanningFilter.review,
    );
  }

  static String _viewName(PlanningView view) => switch (view) {
    PlanningView.board => 'Board',
    PlanningView.openWork => 'Open work',
  };

  @override
  Widget page(BlockPlace place, BlockPageFrame frame) {
    _planning.drawn = place;
    return PlanningScreen(
      boards: boards,
      host: _planning,
      startTask: startTask,
      taskChanges: taskChanges,
      agents: _agents,
      wizards: _wizards,
      pageButton: frame.help,
      pageNote: frame.note,
      chooseDirectory: _chooseDirectory,
    );
  }

  Future<String?> _chooseDirectory(String? initial) async {
    try {
      return await host.chooseDirectory(initial: initial);
    } on BlockRefusal catch (refused) {
      throw planningRefusalOf(refused);
    }
  }

  @override
  String title(BlockPlace place) => _viewName(planningPlaceOf(place.place).view);

  @override
  BlockPlace? above(BlockPlace place) {
    final at = planningPlaceOf(place.place);
    if (at.story == null) return null;
    final up = at.issue == null ? at.copyWith(story: () => null) : at.copyWith(issue: () => null);
    return BlockPlace(machine: place.machine, place: planningPlaceWritten(up));
  }

  @override
  ValueListenable<List<BlockPanel>> get panels => _panels;

  @override
  Listenable get tasks => _tasks;

  @override
  Map<BlockSlot, WidgetBuilder> decorate(BlockTask task) => const {};

  @override
  BlockTaskFacts? taskFacts(BlockTask task) => null;

  @override
  Set<BlockReported> reports(BlockTask task) => const {};

  @override
  List<BlockCommand> commands(String? machine) => machine != null
      ? const []
      : [
          for (final action in planningActions(boards, _planning)) ...[
            BlockCommand(
              id: action.id,
              label: action.label,
              unavailable: action.unavailable,
              run: () async => action.run(),
            ),
            // A suffix of its own, so a shortcut never takes it for the action.
            if (action.wayOn case final wayOn? when !action.available)
              BlockCommand(id: '${action.id} way-on', label: wayOn.label, run: () async => wayOn.run()),
          ],
        ];

  @override
  ValueListenable<List<String>> get about => _about;

  @override
  List<String> get logFiles => const [];

  @override
  Future<BlockLevelAnswer> level(BlockLogLevel level) async =>
      const BlockLevelAnswer(null, whyNot: 'The planner that answers takes no log level from this window.');

  @override
  Future<bool> mayLeave(BuildContext context) async =>
      !boards.hasPendingMoves || await confirmPlanningLeave(context, boards.pendingBoards);

  @override
  bool get asksToLeave => boards.hasPendingMoves;

  @override
  Future<String?> forgetProject(String machine, String project) async => null;

  @override
  Future<void> refresh() async {
    await Future.wait([for (final board in boards.sources) board.reloadPlanning()]);
  }

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    host.removeListener(_changed);
    boards.removeListener(_changed);
    boards.dispose();
    for (final each in [_entries, _none, _badges, _panels, _about, _tasks]) {
      each.dispose();
    }
  }
}

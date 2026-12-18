import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:porelo_block/porelo_block.dart';

import '../board/board_place.dart';
import '../board/planning_board.dart';
import '../board/ui/actions.dart';
import '../board/ui/board_pages.dart';
import '../board/ui/planning_state_kind.dart';
import '../plans/planning_client.dart';
import 'block_rows.dart';
import 'block_window.dart';
import 'local_planner.dart';
import 'machine_planner.dart';
import 'needs_you_saves.dart';
import 'planner_service_page.dart';
import 'planning_core.dart';

/// The board as one building block of the window: a project's stories in the steps of its workflow, their moves and
/// the saves held for the person, with a row under each watched machine. It knows no run: what works a story stands on
/// its pages only where the plans' block is there too.
class BoardBlock implements Block {
  /// The board alone, through [host], over [client] or this account's own planner, as [PlanningCore] takes them.
  BoardBlock(
    BlockHost host, {
    PlanningClient? client,
    String? planner,
    PlanningClient Function(String machine)? othersOf,
  }) : this.over(PlanningCore(board: host, client: client, planner: planner, othersOf: othersOf), host);

  /// The board over [core], which a plans' block may share.
  BoardBlock.over(this.core, this.host) {
    side = core.hold(
      host,
      read: BoardPlace.of,
      open: (project) => BoardPlace(project: project),
    );
    _panels = NeedsYouSaves(host, core.here.client, core.here.boards);
    core.addListener(_changed);
    // A place the window holds already is taken now, not with its next change; the core tells this block too.
    core.changed();
  }

  /// The block's id, by which a window names its host, its store and its places.
  static const blockId = 'board';

  /// What the board's and the plans' block share.
  final PlanningCore core;

  /// The window.
  final BlockHost host;

  /// This block's part in the core.
  late final PlanningSide side;

  late final NeedsYouSaves _panels;
  final _rows = BlockRows();
  final _about = ValueNotifier<List<String>>(const []);
  final _tasks = ValueNotifier<int>(0);
  bool _disposed = false;

  MachineBoards get _boards => core.here.boards;

  @override
  String get id => blockId;

  @override
  String get name => 'Board';

  @override
  ValueListenable<List<BlockEntry>> entries(String? machine) => _rows.of(machine);

  void _changed() {
    if (core.here.client case final LocalPlanner planner when _about.value.firstOrNull != planner.about) {
      _about.value = [planner.about];
    }
    _rows.take(host.machines.value, _entriesOf);
  }

  /// The row under [machine] with the count of items that ask the person on that machine. No count stands where its
  /// planner does not answer and where none waits: the rail cannot tell the two apart, the header does, and an unknown
  /// count is never 0.
  List<BlockEntry> _entriesOf(BlockMachine machine) {
    final waiting = core.waitingOn(machine);
    final count = waiting != null && waiting > 0 ? waiting : null;
    // The place shown is this computer's board; another machine's row opens its own, with no project chosen yet.
    final here = machine.isThisComputer;
    return [
      BlockEntry(
        id: 'board',
        place: (here ? _herePlace() : const BoardPlace()).written,
        label: name,
        count: count,
        countWords: switch (count) {
          null => null,
          1 => '1 item needs you',
          _ => '$count items need you',
        },
        icon: Icons.view_column_outlined,
        startsOpen: true,
      ),
      if (here) ?side.openedUnder('board'),
    ];
  }

  /// What this computer's row opens: the reviews while stories wait for one, else the board of the project shown. While
  /// the board itself is shown it names that board, so the window finds the row of its place.
  BoardPlace _herePlace() {
    final shown = host.place != null;
    final waits =
        core.reached &&
        ((_boards.review.value ?? 0) > 0 ||
            _boards.sources.any((board) => !_boards.isShown(board) && (core.here.needsCount(board) ?? 0) > 0));
    if (waits && !shown) return _reviewPlace();
    final place = core.place;
    return BoardPlace(project: place?.project, source: place?.source);
  }

  /// The board filtered to the stories waiting for review: on the project shown when it has some, else on the first
  /// project that has some, since the count covers every project and a board shows one.
  BoardPlace _reviewPlace() {
    // Only a board the count was taken from, live or reopening after a save; a stale one may still say reviews that
    // are gone.
    bool reviewing(ProjectBoard board) {
      if (!(board.live || board.reopening) || board.unsupported) return false;
      final waiting = planningStoryReviewState(board.snapshot);
      return waiting != null && board.stories.any((story) => story.state == waiting);
    }

    final shown = _boards.selected;
    final board = shown != null && reviewing(shown)
        ? shown
        : _boards.sources.where((board) => (core.here.needsCount(board) ?? 0) > 0).firstOrNull;
    return BoardPlace(
      project: board?.project,
      source: board == null ? null : _boards.sourceOf(board),
      filter: PlanningFilter.review,
    );
  }

  @override
  List<BlockHelp> get help => const [
    BlockHelp(
      'What is the Board?',
      "A project's stories in the steps of its workflow, read from its tracker. Open a story to see its issues, and "
          'move a story or an issue to its next step.',
    ),
  ];

  @override
  Widget page(BlockPlace place, BlockPageFrame frame) {
    final machine = side.drawn(place);
    final window = side.windowOf(machine);
    Widget screen() => ListenableBuilder(
      listenable: Listenable.merge([core, machine.told, window]),
      builder: (context, _) => BoardPages(
        boards: machine.boards,
        host: window,
        place: window.place as BoardPlace,
        placesOf: core.servesPlans
            ? (board) => machine.plans!.placesOf(board, hooks: machine.plans!.startHooks!, host: window)
            : null,
        needsCount: machine.needsCount,
        chooseDirectory: _chooseDirectory,
        pageButton: frame.help,
        pageNote: frame.note,
      ),
    );
    return Builder(
      builder: (context) {
        side.page = context;
        return switch (machine.client) {
          final OffersThePlannerService service => PlannerServicePage(
            service: service,
            host: host,
            machine: () => listedMachine(host, machine.id)?.id,
            title: name,
            frame: frame,
            screen: screen,
          ),
          _ => screen(),
        };
      },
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
  String title(BlockPlace place) => name;

  @override
  BlockPlace? above(BlockPlace place) {
    final at = BoardPlace.of(place.place);
    return side.placeOf(
      place,
      // A filtered list stands under its view, whose row the window selects for it.
      at.story != null ? side.aboveItem(at) : (at.filter == null ? null : at.filtered(null)),
    );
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
          // Two entries of one id are the same action, a link two stories name.
          for (final action in {
            for (final each in planningActions(_boards, side.windowOf(core.here))) each.id: each,
          }.values) ...[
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
  List<String> get logFiles => core.logFiles;

  @override
  Future<BlockLevelAnswer> level(BlockLogLevel level) => core.level(level);

  @override
  Future<bool> mayLeave(BuildContext context, {bool closing = false}) => core.mayLeave(context, closing: closing);

  @override
  bool get asksToLeave => _boards.hasPendingMoves;

  /// The planner lists the projects itself; there is nothing to take from it.
  @override
  Future<String?> forgetProject(String machine, String project) async => null;

  @override
  Future<void> refresh() => core.refresh();

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    core.removeListener(_changed);
    _panels.dispose();
    side.release();
    _rows.dispose();
    _about.dispose();
    _tasks.dispose();
  }
}

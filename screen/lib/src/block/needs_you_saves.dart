import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show HeldSave;

import '../board/held_models.dart';
import '../board/planning_board.dart';
import '../board/ui/held_saves.dart';
import '../plans/planning_client.dart';
import '../shared/reading.dart';
import '../shared/ui/style.dart';
import 'needs_you.dart';

/// The saves one project's planner holds for the person.
class NeedsYouHeldSaves extends NeedsYouPanel {
  /// Shows [saves], held when the row was last read, through the board [live] names while it is read whole.
  NeedsYouHeldSaves({
    required super.id,
    required super.machine,
    required super.provider,
    required super.since,
    required this.project,
    required this.saves,
    required this.tracker,
    this.notes = const [],
    required this.boards,
    required this.openLink,
  });

  @override
  final String project;

  /// The saves held when the row was read.
  final List<HeldSave> saves;

  /// The name to show of the tracker the saves go to, as the board told it when the row was read.
  final String tracker;

  /// The notes on held saves the planner settled or resent on its own, not closed yet when the row was read.
  final List<HeldNote> notes;

  /// The boards, whose current one resends and drops them.
  final MachineBoards boards;

  /// Opens an issue's page.
  final Future<void> Function(Uri) openLink;

  /// The board the saves can be resent and dropped through now: live, read whole and holding saves; null while there is
  /// none, so nothing acts on a board that may be disposed.
  ProjectBoard? get live => boards.sources
      .where(
        (board) =>
            board.project == project &&
            boards.machineOf(board) == provider &&
            !board.isDisposed &&
            board.live &&
            board.snapshot?.complete == true &&
            (board.heldSavesReported || board.heldSavesReadProblem != null) &&
            (board.heldSaves.isNotEmpty || board.heldNotes.isNotEmpty || board.heldSavesReadProblem != null),
      )
      .firstOrNull;

  @override
  String get words => 'held saves $project $provider';

  @override
  BlockUrgency get urgency => BlockUrgency.waiting;

  @override
  String get title => planningShown(
    saves.isEmpty ? 'Held saves · $project on $provider' : 'Held saves (${saves.length}) · $project on $provider',
    multiline: false,
  );

  @override
  Object get shown => (
    id,
    machine,
    since,
    title,
    tracker,
    Object.hashAll(saves.map(identityHashCode)),
    Object.hashAll(notes.map(identityHashCode)),
  );

  @override
  Widget build(BuildContext context) => SingleChildScrollView(
    child: ListenableBuilder(
      listenable: boards,
      builder: (context, _) {
        if (live case final board?) return BoardHeldSavesView(board: board, machine: provider, openLink: openLink);
        // The screen's own read-only form, so a kept row says what the live one says, without Resend and Drop.
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          mainAxisSize: MainAxisSize.min,
          children: [
            BoardKeptHeldSavesView(saves: saves, project: project, tracker: tracker, machine: provider),
            Padding(
              padding: const EdgeInsets.all(Space.normal),
              child: Text(
                planningShown(
                  'The planning board of $project on $provider is not read; Resend and Drop return when it is.',
                  multiline: false,
                ),
                key: ValueKey('held-saves-kept-why $project'),
              ),
            ),
          ],
        );
      },
    ),
  );

  @override
  Widget? resolved(BuildContext context) => SingleChildScrollView(
    child: Padding(
      padding: const EdgeInsets.all(Space.normal),
      child: Text(
        planningShown(
          'Held saves · $project on $provider: none held any more '
          '(${saves.length} ${saves.length == 1 ? 'was' : 'were'} held)',
          multiline: false,
        ),
        key: ValueKey('held-saves-resolved $project'),
      ),
    ),
  );
}

/// The saves the planner holds for the person, one row for each project that has any.
class NeedsYouSaves extends NeedsYou<NeedsYouHeldSaves> {
  /// Follows the boards of [boards].
  NeedsYouSaves(BlockHost host, PlanningClient client, MachineBoards boards) : super(host, client, boards, boards) {
    changed();
  }

  @override
  Iterable<NeedsYouHeldSaves> said() sync* {
    for (final board in boards.sources) {
      if (board.heldSaves.isEmpty && board.heldNotes.isEmpty && board.heldSavesReadProblem == null) continue;
      final provider = boards.machineOf(board);
      final id = 'held saves $provider/${board.project}';
      yield NeedsYouHeldSaves(
        id: id,
        machine: machineOf(id, board),
        provider: provider,
        since: sinceOf(id),
        project: board.project,
        saves: List.unmodifiable(board.heldSaves),
        tracker: board.trackerName,
        notes: board.heldNotes,
        boards: boards,
        openLink: host.openLink,
      );
    }
  }

  @override
  bool unread(NeedsYouHeldSaves old, ProjectBoard board) => !board.heldSavesReported;
}

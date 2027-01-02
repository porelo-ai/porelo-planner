import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';

import '../forge_access_offer.dart';
import '../items_directory.dart';
import '../planning_board.dart';
import '../vault_unlock_offer.dart';
import 'board_columns.dart';
import 'board_filter_menu.dart';
import 'board_freshness.dart';
import 'board_places.dart';
import 'board_problems.dart';
import 'board_settings.dart';
import 'board_summary.dart';
import 'board_toolbar.dart';
import 'board_view_model.dart';
import 'planning_correction.dart';
import 'planning_move_warning.dart';
import '../../shared/ui/style.dart';

/// The planning board of one project as a page: its toolbar, its figures, what went wrong, and its phases of
/// stories as columns.
class BoardPage extends StatefulWidget {
  /// Takes what the planning screen gives the board page.
  const BoardPage({required this.settings, super.key});

  /// What the planning screen gives the page.
  final BoardSettings settings;

  @override
  State<BoardPage> createState() => _BoardPageState();
}

class _BoardPageState extends State<BoardPage> {
  late final BoardViewModel model = BoardViewModel(
    settings: widget.settings,
    context: () => context,
    mounted: () => mounted,
    rebuild: setState,
  );

  /// The board shown.
  ProjectBoard get board => model.board;

  @override
  void dispose() {
    model.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    model.settings = widget.settings;
    return LayoutBuilder(builder: (context, room) => _board(context, room.maxHeight));
  }

  /// The most height above the board: the view's, less the board's least and the move's buttons.
  double _topRoom(double height) => math.max(
    0,
    height -
        2 * Space.wide -
        Space.normal -
        PlanningStyle.boardMinimum -
        (board.question == null && board.correctionQuestion == null ? 0 : PlanningStyle.moveButtons),
  );

  Widget _board(BuildContext context, double height) => ListenableBuilder(
    listenable: board,
    builder: (context, _) {
      if (board.unsupported) {
        return Center(
          child: Text('${board.tracker.label} does not offer planning.', key: const Key('planning-no-planning')),
        );
      }
      model.showAsked();
      model.filter.read(asked: model.settings.filter, host: model.settings.host, mounted: model.mounted);
      return Padding(
        key: const Key('planning-board'),
        padding: const EdgeInsets.all(Space.wide),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            // Everything above the board scrolls within what the board and the move's buttons leave, so neither
            // problem lines nor warnings push Confirm and Cancel out of the view.
            ConstrainedBox(
              constraints: BoxConstraints(minWidth: double.infinity, maxHeight: _topRoom(height)),
              child: Scrollbar(
                controller: model.scrolls.top,
                thumbVisibility: true,
                child: SingleChildScrollView(
                  key: const Key('planning-board-top'),
                  controller: model.scrolls.top,
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      ?model.settings.pageNote,
                      ItemsDirectoryHeader(board: board, choose: model.settings.chooseDirectory),
                      BoardRepositoryWarnings(board: board),
                      BoardToolbar(model: model),
                      if (model.added case final added?) Text(added, key: const Key('planning-new-issue-added')),
                      ...model.places.head(context, BoardHead.asked),
                      if (model.filter.offered) ...[BoardSummary(model: model), ...filterNotes(model)],
                      if (!model.filter.offered && board.rules.isNotEmpty) NotesMarker(model: model),
                      if (!model.filter.offered && board.unlisted.isNotEmpty) UnlistedMarker(model: model),
                      if (model.rulesOpen && board.rules.isNotEmpty) BoardNotes(model: model),
                      for (final problem in model.settings.providerProblems) FailureLine(problem),
                      if (board.catchingUp)
                        const Text('Catching up with the planner’s changes…', key: Key('planning-catching-up')),
                      if (!board.live && (board.snapshot != null || board.problem != null))
                        const Text(
                          'Planning is not live. Reload planning shows the current state.',
                          key: Key('planning-not-live'),
                        ),
                      if (board.saveUntold case final words?)
                        FailureLine(words, textKey: const Key('planning-save-untold'), failed: false),
                      if (board.actionProblem case final problem?)
                        FailureLine(problem, textKey: const Key('planning-action-error')),
                      ...model.places.head(context, BoardHead.problems),
                      if (board.problem case final problem?)
                        Padding(
                          padding: const EdgeInsets.symmetric(vertical: Space.small),
                          child: ProblemLine(model: model, problem: problem),
                        ),
                      if (board.readProblem case final problem?)
                        FailureLine(problem, textKey: const Key('planning-read-error')),
                      if (board.snapshot case final snapshot?) BoardFreshnessLine(freshness: snapshot.freshness),
                      if (board.snapshot != null && !board.snapshot!.complete)
                        const Text('The planner did not report the complete planning workflow and story list.'),
                      if (board.moveProblem case final problem?)
                        FailureLine(problem, textKey: const Key('planning-move-error')),
                      if (board.looksUpSave())
                        const Text(
                          'The answer to a save did not come. Asking the planner what became of it…',
                          key: Key('planning-save-looked-up'),
                        ),
                      if (board.moveNotice case final notice?) Text(notice, key: const Key('planning-move-notice')),
                      ForgeAccessOffer(board: board, host: model.settings.host, provider: model.settings.machine),
                      VaultUnlockOffer(board: board, host: model.settings.host, provider: model.settings.machine),
                      ...model.places.head(context, BoardHead.last),
                      // Without the figures' line, a Reload's read stands on a line of its own.
                      if (!model.filter.offered && (board.snapshot != null || board.problem != null))
                        ReloadProgress(model: model),
                      BoardMoveWarningPanel(key: model.panel, board: board, buttons: false),
                      if (board.snapshot == null && board.problem == null)
                        switch (board.loading) {
                          final load? => LoadProgress(load: load),
                          null => const Row(
                            spacing: Space.small,
                            children: [
                              // A still mark: an endless animation would keep a waiting page from ever settling.
                              Icon(Icons.hourglass_empty, key: Key('planning-loading'), size: PlanningStyle.mark),
                              Flexible(child: Text('Waiting for the planner’s answer.', key: Key('planning-waiting'))),
                            ],
                          ),
                        },
                    ],
                  ),
                ),
              ),
            ),
            BoardMoveButtons(board: board),
            const SizedBox(height: Space.normal),
            Expanded(
              child: board.snapshot == null
                  ? const SizedBox.shrink()
                  // The sideways bar sits at the view's foot, not under the tallest column, so it can be seen.
                  : LayoutBuilder(
                      builder: (context, room) => Scrollbar(
                        key: const Key('planning-board-sideways'),
                        controller: model.scrolls.horizontal,
                        thumbVisibility: true,
                        notificationPredicate: (notification) =>
                            notification.depth == 0 && notification.metrics.axis == Axis.horizontal,
                        child: SingleChildScrollView(
                          key: const Key('planning-board-scroll'),
                          controller: model.scrolls.horizontal,
                          scrollDirection: Axis.horizontal,
                          // Each phase scrolls on its own and builds only the cards in its view.
                          child: SizedBox(
                            height: room.maxHeight,
                            child: Row(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                for (final (at, phase) in board.phases.indexed)
                                  if (board.statesIn(phase).isNotEmpty) PhaseColumn(model: model, at: at),
                                for (final column in model.filter.unplacedColumns())
                                  UnplacedColumn(model: model, state: column.state, stories: column.stories),
                                if (board.unlisted.isNotEmpty) UnlistedColumn(model: model),
                              ],
                            ),
                          ),
                        ),
                      ),
                    ),
            ),
          ],
        ),
      );
    },
  );
}

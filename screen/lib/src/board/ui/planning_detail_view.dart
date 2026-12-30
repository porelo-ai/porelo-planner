import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../shared/hooks.dart';
import '../../shared/reading.dart';
import '../planning_board.dart';
import '../planning_detail.dart';
import 'board_places.dart';
import 'planning_issue_view.dart';
import 'planning_story_view.dart';
import '../../shared/ui/style.dart';

/// One story's or issue's page on the planning screen, read anew while it is shown.
class BoardDetailView extends StatefulWidget {
  const BoardDetailView({
    required this.pageButton,
    required this.pageNote,
    required this.board,
    required this.story,
    required this.issue,
    required this.onBoard,
    required this.onParent,
    required this.onStory,
    required this.onIssue,
    required this.onIssueOf,
    required this.openLink,
    this.places = const NoPlaces(),
    this.files,
    super.key,
  });
  final ProjectBoard board;

  /// What fills the places of the pages; each is empty without it.
  final BoardPlaces places;

  /// The window's file dialogs; no attachment is added or saved without them.
  final PlanningFiles? files;
  final Future<void> Function(Uri) openLink;
  final String story;
  final String? issue;
  final Widget? pageButton;
  final Widget? pageNote;
  final VoidCallback onBoard, onParent;
  final ValueChanged<String> onStory, onIssue;
  final void Function(String story, String issue) onIssueOf;

  @override
  State<BoardDetailView> createState() => _BoardDetailViewState();
}

class _BoardDetailViewState extends State<BoardDetailView> {
  late final detail = ItemDetail(widget.board, widget.story, widget.issue);

  /// A move of one issue into a working state is its start: the dialog opens for that issue alone.
  void _startIssue(String issue, String to) {
    final story = widget.board.stories.where((story) => story.id == widget.story).firstOrNull;
    final target = widget.board.state(to);
    if (story == null || target == null) return;
    unawaited(widget.places.start(context, story, target: target, issues: [issue]));
  }

  @override
  void dispose() {
    detail.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: detail,
    builder: (context, _) => SingleChildScrollView(
      key: const Key('planning-detail'),
      padding: const EdgeInsets.all(Space.normal),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Wrap(
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              TextButton(key: const Key('planning-crumb 0'), onPressed: widget.onBoard, child: const Text('Board')),
              if (widget.story.isNotEmpty) ...[
                const Text('›'),
                TextButton(
                  key: const Key('planning-crumb 1'),
                  onPressed: widget.issue == null ? null : widget.onParent,
                  child: Text(planningShown(widget.story, multiline: false)),
                ),
              ],
              if (widget.issue != null) ...[
                const Text('›'),
                // A text button pads its label; the last crumb, plain text, takes the same room.
                Padding(
                  padding: const EdgeInsets.symmetric(horizontal: Space.small),
                  child: Text(planningShown(widget.issue!, multiline: false), key: const Key('planning-crumb 2')),
                ),
              ],
              ?widget.pageButton,
            ],
          ),
          ?widget.pageNote,
          // The issue page names the project in its own header.
          if (widget.issue == null) Text('Project ${widget.board.project} · From ${widget.board.tracker.label}'),
          if (detail.loading) ...[
            Text(
              widget.issue == null ? 'Reading the latest details…' : 'Waiting for the planner’s answer.',
              key: const Key('planning-waiting'),
            ),
            if (widget.board.saving || widget.board.pending.isNotEmpty)
              const Text('A change from this window is still being saved.'),
          ],
          if (widget.board.problem case final problem?) Text(problem, key: const Key('planning-watch-error')),
          if (!widget.board.live) const Text('Planning is no longer live. The last answer may be out of date.'),
          if (widget.board.problem != null || !widget.board.live)
            TextButton.icon(
              key: const Key('planning-reload'),
              onPressed: widget.board.reloadHeld ? null : () => unawaited(widget.board.reloadPlanning()),
              icon: const Icon(Icons.refresh),
              label: const Text('Reload planning'),
            ),
          if (widget.board.moveProblem case final problem?)
            Text(
              problem,
              key: const Key('planning-reload-error'),
              style: TextStyle(color: Theme.of(context).colorScheme.error),
            ),
          if (detail.problem case final problem?) ...[
            if (detail.story != null || detail.issues != null || detail.issue != null)
              const Text('Showing the last read details; the latest read failed.'),
            Text(
              problem,
              key: const Key('planning-detail-error'),
              style: TextStyle(color: Theme.of(context).colorScheme.error),
            ),
            TextButton(
              onPressed: detail.saving ? null : () => unawaited(detail.reload()),
              child: const Text('Retry details'),
            ),
          ],
          if (widget.issue == null)
            BoardStoryView(
              detail: detail,
              onStartIssue: widget.places.starts ? _startIssue : null,
              places: widget.places,
              onIssue: widget.onIssue,
              files: widget.files,
              openLink: widget.openLink,
            )
          else
            BoardIssueView(
              detail: detail,
              onStory: widget.onStory,
              onIssue: widget.onIssue,
              onIssueOf: widget.onIssueOf,
              places: widget.places,
              files: widget.files,
              openLink: widget.openLink,
            ),
        ],
      ),
    ),
  );
}

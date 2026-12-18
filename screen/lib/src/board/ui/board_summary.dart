import 'package:flutter/material.dart';

import '../../shared/models.dart';
import '../planning_board.dart';
import 'board_toolbar.dart';
import 'board_view_model.dart';
import '../../shared/ui/slow_progress.dart';
import '../../shared/ui/style.dart';

/// How many stories the board shows, in one plain line with the notes' marker and a Reload's read at its end.
class BoardSummary extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const BoardSummary({required this.model, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  /// The board shown.
  PlanningBoard get board => model.board;

  @override
  Widget build(BuildContext context) {
    final shown = [
      for (final story in model.filter.listed())
        if (model.filter.byWorkflow.keeps(story, model.filter.applied)) story,
    ].length;
    final stories = Text.rich(
      key: const Key('planning-summary stories'),
      TextSpan(
        children: [
          TextSpan(
            text: '$shown',
            style: const TextStyle(fontWeight: FontWeight.w600),
          ),
          TextSpan(text: shown == 1 ? ' story shown' : ' stories shown'),
        ],
      ),
    );
    return Wrap(
      key: const Key('planning-summary'),
      spacing: Space.wide,
      runSpacing: Space.tight,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        if (model.settings.pageButton == null) stories else BoardInfo(model: model, child: stories),
        if (board.rules.isNotEmpty) NotesMarker(model: model),
        ReloadProgress(model: model),
      ],
    );
  }
}

/// A Reload's read of the whole board at the end of the figures' line, one line high so the line keeps its height, and
/// only once it takes longer than a moment; a look for changes on a live board is words alone, no bar, so it never
/// reads as a load.
class ReloadProgress extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const ReloadProgress({required this.model, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  /// The board shown.
  PlanningBoard get board => model.board;

  /// A Reload's read of the whole board at the end of the figures' line, one line high so the line keeps its height,
  /// and only once it takes longer than a moment; a look for changes on a live board is words alone, no bar, so it
  /// never reads as a load.
  @override
  Widget build(BuildContext context) => board.lookingLive && !board.fetching
      // As wide as its words, up to the whole line: the figures' line wraps before it cuts them.
      ? Text(board.loading!.words, key: const Key('planning-look'), maxLines: 1, overflow: TextOverflow.ellipsis)
      : SlowProgress(
          active: board.fetching || board.loading != null,
          child: SizedBox(
            width: PlanningStyle.filter,
            child: Row(
              spacing: Space.small,
              children: [
                SizedBox(
                  width: PlanningStyle.progress,
                  child: LinearProgressIndicator(key: const Key('planning-load-bar'), value: board.loading?.done),
                ),
                Expanded(
                  child: Text(
                    board.loading?.words ?? 'Loading the planning…',
                    key: const Key('planning-waiting'),
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ],
            ),
          ),
        );
}

/// The board's planning notes, its breaches of the stories' rules, behind a small marker that counts them.
class NotesMarker extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const NotesMarker({required this.model, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  /// The board shown.
  PlanningBoard get board => model.board;

  /// The breaches of the stories' rules above the board: one is said whole, several take one line until the person
  /// opens them. They are no failure, so they are not in the error color.
  /// The board's planning notes, its breaches of the stories' rules, behind a small marker that counts them.
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final count = board.rules.length;
    final color = theme.colorScheme.tertiary;
    return Tooltip(
      message: model.rulesOpen ? 'Hide the planning notes' : 'Show the planning notes',
      child: InkWell(
        key: const Key('planning-rules'),
        borderRadius: BorderRadius.circular(Space.normal),
        onTap: () => model.rebuild(() => model.rulesOpen = !model.rulesOpen),
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: Space.small, vertical: 2),
          decoration: BoxDecoration(
            color: color.withValues(alpha: 0.08),
            border: Border.all(color: color.withValues(alpha: 0.5)),
            borderRadius: BorderRadius.circular(Space.normal),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            spacing: Space.tight,
            children: [
              Icon(Icons.rule, size: PlanningStyle.mark, color: color),
              Text(
                '$count ${count == 1 ? 'note' : 'notes'}',
                style: theme.textTheme.labelMedium?.copyWith(color: color),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

/// The planning notes the marker opened, each in the planner's words.
class PlanningNotes extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const PlanningNotes({required this.model, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  /// The board shown.
  PlanningBoard get board => model.board;

  /// The planning notes the marker opened, each in the planner's words.
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final words = [for (final breach in board.rules) planningShown(breach.words, multiline: false)];
    final color = theme.colorScheme.tertiary;
    return Padding(
      padding: const EdgeInsets.only(top: Space.tight),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxHeight: PlanningStyle.column),
        child: SingleChildScrollView(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              for (final (at, text) in words.indexed)
                Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  spacing: Space.small,
                  children: [
                    Icon(Icons.rule, size: PlanningStyle.mark, color: color),
                    Flexible(child: Text(text, key: Key('planning-rule-line $at'))),
                  ],
                ),
            ],
          ),
        ),
      ),
    );
  }
}

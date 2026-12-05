import 'package:flutter/material.dart';

import '../models.dart';
import '../planning_board.dart';
import 'board_marks.dart';
import 'board_view_model.dart';
import 'open_work_figures.dart';
import 'style.dart';

/// A card's open work from the story's own figures: its state bar, a badge per open state and what is left.
class CardOpenWork extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const CardOpenWork({required this.model, required this.story, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final PlanStory story;

  /// The board shown.
  PlanningBoard get board => model.board;

  /// A card's open work from the story's own figures: its state bar, a badge per open state and what is left.
  @override
  Widget build(BuildContext context) {
    final open = model.filter.known ? story.open : null;
    final theme = Theme.of(context);
    if (open == null) {
      return Text(
        'Open work not known now',
        key: Key('planning-card-open ${story.id}'),
        style: theme.textTheme.bodySmall,
      );
    }
    final colors = theme.colorScheme;
    final review = model.filter.byWorkflow.review;
    // Each kind with its issues and the states they stand in, in the design's order.
    final parts = <PlanningStateKind, (int, List<String>)>{};
    void add(PlanningStateKind kind, int issues, String state) {
      if (issues <= 0) return;
      final (count, states) = parts[kind] ?? (0, <String>[]);
      parts[kind] = (count + issues, [...states, state]);
    }

    for (final MapEntry(key: name, value: issues) in open.states.entries) {
      final state = board.state(name);
      add(state == null ? PlanningStateKind.other : planningStateKind(state, review), issues, name);
    }
    add(PlanningStateKind.blocked, open.blocked, 'Blocked');
    const order = [
      PlanningStateKind.implementing,
      PlanningStateKind.blocked,
      PlanningStateKind.review,
      PlanningStateKind.backlog,
      PlanningStateKind.estimated,
      PlanningStateKind.analysis,
      PlanningStateKind.idea,
      PlanningStateKind.other,
      PlanningStateKind.done,
      PlanningStateKind.rejected,
    ];
    final shown = [
      for (final kind in order)
        if (parts[kind] case final part?) (kind, part.$1, part.$2),
    ];
    String said((PlanningStateKind, int, List<String>) part) => '${part.$2} ${part.$3.map(planningLine).join(', ')}';
    final sizes = planningSizes(open);
    final rest = open.left == 0
        ? ''
        : open.minutes == null
        ? 'time unknown'
        : '≈ ${planningMinutes(open.minutes)}${open.unestimated > 0 ? '+' : ''}';
    return Column(
      key: Key('planning-card-open ${story.id}'),
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: Space.small,
      children: [
        if (shown.isNotEmpty)
          Semantics(
            label: shown.map(said).join(', '),
            child: ClipRRect(
              borderRadius: BorderRadius.circular(Space.tight),
              child: SizedBox(
                height: Space.small,
                child: Row(
                  children: [
                    for (final part in shown)
                      Expanded(
                        flex: part.$2,
                        child: ColoredBox(color: planningStateColor(part.$1, colors)),
                      ),
                  ],
                ),
              ),
            ),
          ),
        Wrap(
          spacing: Space.tight,
          runSpacing: Space.tight,
          children: [
            for (final part in shown)
              if (part.$1 != PlanningStateKind.done && part.$1 != PlanningStateKind.rejected)
                Tooltip(
                  message: said(part),
                  child: Container(
                    key: Key('planning-card-badge ${story.id} ${part.$1.name}'),
                    padding: const EdgeInsets.symmetric(horizontal: Space.small - 2, vertical: 2),
                    decoration: BoxDecoration(
                      border: Border.all(color: planningStateColor(part.$1, colors).withValues(alpha: 0.4)),
                      borderRadius: BorderRadius.circular(Space.normal),
                    ),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      spacing: Space.tight,
                      children: [
                        PlanningStateIcon(part.$1),
                        Text(
                          '${part.$2}',
                          style: theme.textTheme.labelSmall?.copyWith(
                            color: planningStateColor(part.$1, colors),
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
          ],
        ),
        Row(
          children: [
            Expanded(
              child: Text(
                open.left == 0 ? 'Nothing left to build' : '${open.left} open${sizes.isEmpty ? '' : ' · $sizes'}',
                key: Key('planning-card-left ${story.id}'),
                style: theme.textTheme.bodySmall,
              ),
            ),
            Text(rest, key: Key('planning-card-time ${story.id}'), style: theme.textTheme.labelMedium),
          ],
        ),
      ],
    );
  }
}

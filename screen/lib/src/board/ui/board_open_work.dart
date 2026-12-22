import 'package:flutter/material.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;

import '../planning_board.dart';
import '../story_issue_counts.dart';
import 'board_marks.dart';
import 'board_view_model.dart';
import 'planning_state_kind.dart';
import '../../shared/ui/style.dart';

/// A card's open work counted from the issues it holds: its state bar, a badge per open state and what is left.
class CardOpenWork extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const CardOpenWork({required this.model, required this.story, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  /// The story the card shows.
  final Story story;

  /// The board shown.
  ProjectBoard get board => model.board;

  /// A card's open work counted from the issues it holds: its state bar, a badge per open state and what is left.
  @override
  Widget build(BuildContext context) {
    final open = model.filter.known ? model.filter.byWorkflow.countsOf(story) : null;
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
    final parts = <StateGroup, (int, List<String>)>{};
    void add(StateGroup kind, int issues, String state) {
      if (issues <= 0) return;
      final (count, states) = parts[kind] ?? (0, <String>[]);
      parts[kind] = (count + issues, [...states, state]);
    }

    for (final MapEntry(key: name, value: issues) in open.states.entries) {
      final state = board.state(name);
      add(state == null ? StateGroup.other : planningStateKind(state, review), issues, name);
    }
    add(StateGroup.blocked, open.blocked, 'Blocked');
    const order = [
      StateGroup.implementing,
      StateGroup.blocked,
      StateGroup.review,
      StateGroup.backlog,
      StateGroup.estimated,
      StateGroup.analysis,
      StateGroup.idea,
      StateGroup.other,
      StateGroup.done,
      StateGroup.rejected,
    ];
    final shown = [
      for (final kind in order)
        if (parts[kind] case final part?) (kind, part.$1, part.$2),
    ];
    String said((StateGroup, int, List<String>) part) => '${part.$2} ${part.$3.map(planningLine).join(', ')}';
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
              if (part.$1 != StateGroup.done && part.$1 != StateGroup.rejected)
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
                        StateGroupIcon(part.$1),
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

/// The sizes of what is left to build, smallest first, such as "2 S · 1 M · 3 unsized";
/// empty when nothing is left.
String planningSizes(StoryIssueCounts open) => [
  for (final entry in open.sizes.entries)
    if (entry.value > 0) '${entry.value} ${entry.key}',
  if (open.unsized > 0) '${open.unsized} unsized',
].join(' · ');

/// Minutes as hours and minutes, such as "3 h 05" or "40 min"; null reads as unknown, never as no time.
String planningMinutes(double? minutes) {
  if (minutes == null) return 'unknown';
  final whole = minutes.ceil();
  if (whole < 60) return '$whole min';
  return '${whole ~/ 60} h ${(whole % 60).toString().padLeft(2, '0')}';
}

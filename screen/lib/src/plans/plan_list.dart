/// The plan as a list, for a window too narrow for its chart.
library;

import 'package:material_ui/material_ui.dart';

import 'plan_gantt.dart';
import 'plan_read.dart';
import 'ui/weaker_protection.dart';

/// [row]'s placements as the list shows them: those in time by their start, lines of one start in the row's own order,
/// then those without a time.
List<PlanPlaced> planListOrder(PlanRow row) {
  final timed = [
    for (final (index, placed) in row.placements.indexed)
      if (!placed.untimed) (index, placed),
  ];
  // Sorted by the start, then by the row's own order, so lines of one start keep their order over every build.
  timed.sort((a, b) {
    final byStart = a.$2.start!.compareTo(b.$2.start!);
    return byStart != 0 ? byStart : a.$1.compareTo(b.$1);
  });
  return [for (final (_, placed) in timed) placed, ...row.placements.where((placed) => placed.untimed)];
}

/// Each lane of [plan] with its placements in time, each a line that opens it, and after them those without a time with
/// why they have none; it is as tall as its lines, and what holds it scrolls it.
class PlanList extends StatelessWidget {
  const PlanList({
    super.key,
    required this.plan,
    this.rows,
    this.onOpen,
    this.chat,
    this.refused,
    this.laneHead,
    this.edit,
  });

  final PlanRead plan;

  /// The rows to list, the plan's own where none are given.
  final List<PlanRow>? rows;

  /// Told the group a line opens; without it the lines only tell.
  final ValueChanged<PlanPlaced>? onOpen;

  /// The way to the plan's chat, shown below its name; none where there is no way or no chat.
  final Widget? chat;

  /// Why the planner refused the last change sent, shown above the lanes.
  final String? refused;

  /// A lane's head; its name alone where none is given.
  final Widget Function(PlanRow row)? laneHead;

  /// What changes a line of [row], shown at its end; nothing where none is given.
  final Widget Function(PlanRow row, PlanPlaced placed)? edit;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final muted = theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final built = plan.built;
    return Padding(
      padding: const EdgeInsets.all(8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          // A draft's page names it above.
          if (plan.answer.state != 'DRAFT') ...[
            Text(plan.answer.name ?? 'Plan ${plan.answer.id}', style: theme.textTheme.titleMedium),
            if (chat case final chat?) Align(alignment: AlignmentDirectional.centerStart, child: chat),
          ],
          if (built != null) Text(['all built ${planClock(built)}', ?plan.leftOut].join(', '), style: muted),
          if (refused case final refused?)
            Padding(
              padding: const EdgeInsets.only(top: 4),
              child: Text(
                refused,
                key: const Key('plan-order-refused'),
                style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.error),
              ),
            ),
          if (plan.placements.isEmpty)
            Text('Nothing is placed in this plan yet.', key: const Key('plan-empty'), style: muted),
          for (final row in rows ?? planRows(plan)) ...[
            const SizedBox(height: 12),
            if (row.subLane == null && laneHead != null)
              laneHead!(row)
            else
              Text(row.subLane == null ? row.lane : '${row.lane}, ${row.subLane}', style: theme.textTheme.titleSmall),
            for (final placed in planListOrder(row))
              Row(
                children: [
                  Expanded(
                    child: InkWell(
                      key: Key('plan-list ${placed.answer.group}'),
                      onTap: onOpen == null ? null : () => onOpen!(placed),
                      child: Padding(
                        padding: EdgeInsets.fromLTRB(placed.answer.parent == null ? 12 : 28, 4, 0, 4),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              [placed.title, ?placed.answer.title].join('  '),
                              style: placed.critical ? const TextStyle(fontWeight: FontWeight.bold) : null,
                            ),
                            Text(
                              [
                                if (placed.untimed)
                                  placed.untimedWords
                                else
                                  [planClock(placed.start!), planClock(placed.end!)].join(' – '),
                                ?placed.answer.size,
                                ?placed.answer.priority,
                                if (placed.waits && !placed.untimed) 'waits',
                                if (placed.critical) 'critical path',
                              ].join(' · '),
                              style: muted,
                            ),
                            for (final words in placed.weaker) WeakerProtectionLine(words),
                          ],
                        ),
                      ),
                    ),
                  ),
                  if (edit case final edit?) edit(row, placed),
                ],
              ),
          ],
        ],
      ),
    );
  }
}

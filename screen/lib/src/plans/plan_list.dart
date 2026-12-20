/// The plan as a list, for a window too narrow for its chart.
library;

import 'package:flutter/material.dart';

import 'plan_gantt.dart';
import 'plan_read.dart';

/// Each lane of [plan] with its placements in time, each a line that opens it, and after them those without a time with
/// why they have none; it is as tall as its lines, and what holds it scrolls it.
class PlanList extends StatelessWidget {
  const PlanList({super.key, required this.plan, this.onOpen, this.chat});

  final PlanRead plan;

  /// Told the group a line opens; without it the lines only tell.
  final ValueChanged<PlanPlaced>? onOpen;

  /// The way to the plan's chat, shown below its name; none where there is no way or no chat.
  final Widget? chat;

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
          if (plan.state != 'DRAFT') ...[
            Text(plan.name ?? 'Plan ${plan.id}', style: theme.textTheme.titleMedium),
            if (chat case final chat?) Align(alignment: AlignmentDirectional.centerStart, child: chat),
          ],
          if (built != null) Text(['all built ${planClock(built)}', ?plan.leftOut].join(', '), style: muted),
          if (plan.placements.isEmpty)
            Text('Nothing is placed in this plan yet.', key: const Key('plan-empty'), style: muted),
          for (final row in planRows(plan)) ...[
            const SizedBox(height: 12),
            Text(row.subLane == null ? row.lane : '${row.lane}, ${row.subLane}', style: theme.textTheme.titleSmall),
            for (final placed in [
              ...[
                for (final placed in row.placements)
                  if (!placed.untimed) placed,
              ]..sort((a, b) => a.start!.compareTo(b.start!)),
              ...row.placements.where((placed) => placed.untimed),
            ])
              InkWell(
                key: Key('plan-list ${placed.group}'),
                onTap: onOpen == null ? null : () => onOpen!(placed),
                child: Padding(
                  padding: EdgeInsets.fromLTRB(placed.parent == null ? 12 : 28, 4, 0, 4),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        [placed.title, ?placed.issueTitle].join('  '),
                        style: placed.critical ? const TextStyle(fontWeight: FontWeight.bold) : null,
                      ),
                      Text(
                        [
                          if (placed.untimed)
                            placed.untimedWords
                          else
                            [planClock(placed.start!), planClock(placed.end!)].join(' – '),
                          ?placed.size,
                          ?placed.priority,
                          if (placed.waits && !placed.untimed) 'waits',
                          if (placed.critical) 'critical path',
                        ].join(' · '),
                        style: muted,
                      ),
                    ],
                  ),
                ),
              ),
          ],
        ],
      ),
    );
  }
}

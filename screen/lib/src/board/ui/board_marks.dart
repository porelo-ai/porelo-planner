import 'package:material_ui/material_ui.dart';

import '../../shared/reading.dart';
import '../../shared/ui/style.dart';

/// [text] on one line, as the screen shows what an agent or a repository wrote.
String planningLine(String text) => planningShown(text, multiline: false);

/// A size badge as the contract gives sizes, `XS` to `XL`; anything else a server sends is shown as not understood,
/// never as its own text, and no size shows no badge.
Widget? sizeBadge(BuildContext context, String size, {required String key}) {
  if (size.isEmpty || size == '-') return null;
  final known = const {'XS', 'S', 'M', 'L', 'XL'}.contains(size);
  final colors = Theme.of(context).colorScheme;
  return Semantics(
    label: known ? 'Size $size' : 'Size not understood',
    child: Container(
      key: Key(key),
      padding: const EdgeInsets.symmetric(horizontal: Space.tight),
      decoration: BoxDecoration(
        color: colors.surfaceContainerHighest,
        borderRadius: BorderRadius.circular(PlanningStyle.radiusSmall),
      ),
      child: Text(
        known ? size : '?',
        style: Theme.of(context).textTheme.labelSmall?.copyWith(color: colors.onSurfaceVariant),
      ),
    ),
  );
}

Widget priorityBadge(BuildContext context, String priority, {bool mark = false}) {
  final colors = PlanningStyle.priority(priority, Theme.of(context).colorScheme);
  final label = mark
      ? switch (priority) {
          'Highest' => '▲▲',
          'High' => '▲',
          'Medium' => '▬',
          'Low' => '▼',
          _ => priority.isEmpty ? '?' : planningLine(priority),
        }
      : priority.isEmpty
      ? 'Priority not reported'
      : planningLine(priority);
  return Semantics(
    label: priority.isEmpty ? 'Priority not reported' : planningLine(priority),
    child: Container(
      padding: const EdgeInsets.symmetric(horizontal: Space.tight),
      decoration: BoxDecoration(
        color: colors.background,
        borderRadius: BorderRadius.circular(PlanningStyle.radiusSmall),
      ),
      child: Text(label, style: Theme.of(context).textTheme.labelSmall?.copyWith(color: colors.foreground)),
    ),
  );
}

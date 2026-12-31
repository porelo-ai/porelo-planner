import 'package:material_ui/material_ui.dart';

import '../../shared/ui/style.dart';

/// The button that opens [askSetAll], at the right above the entries it sets.
class SetAllButton extends StatelessWidget {
  /// Calls [onPressed], which is null while nothing can be changed; [buttonKey] is the button's own.
  const SetAllButton({required this.buttonKey, required this.onPressed, super.key});

  /// The key of the button itself, which stands in a row as wide as the entries.
  final Key buttonKey;

  /// Opens the dialog.
  final VoidCallback? onPressed;

  @override
  Widget build(BuildContext context) => Align(
    alignment: Alignment.centerRight,
    child: OutlinedButton(key: buttonKey, onPressed: onPressed, child: const Text('Set all to…')),
  );
}

/// Asks once for the agent, model and effort of several entries under [title], with [note] below it, and answers
/// whether they are to be applied. [fields] draws the choices and [problem] says why they cannot be applied, or null;
/// both are asked anew whenever [changes] tells of one.
Future<bool> askSetAll(
  BuildContext context, {
  required String title,
  required String note,
  required Listenable changes,
  required List<Widget> Function() fields,
  required String? Function() problem,
}) async =>
    await showDialog<bool>(
      context: context,
      builder: (context) => Dialog(
        key: const Key('set-all-dialog'),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: PlanningStyle.setAllDialog),
          child: SingleChildScrollView(
            padding: const EdgeInsets.all(Space.wide + Space.small),
            child: ListenableBuilder(
              listenable: changes,
              builder: (context, _) => _content(context, title, note, fields(), problem()),
            ),
          ),
        ),
      ),
    ) ??
    false;

Widget _content(BuildContext context, String title, String note, List<Widget> fields, String? problem) {
  final theme = Theme.of(context);
  return Column(
    mainAxisSize: MainAxisSize.min,
    crossAxisAlignment: CrossAxisAlignment.stretch,
    spacing: Space.wide,
    children: [
      Text(title, style: theme.textTheme.headlineSmall),
      Text(note),
      if (MediaQuery.sizeOf(context).width < PlanningStyle.compactWidth)
        ...fields
      else
        Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          spacing: Space.normal,
          children: [for (final field in fields) Expanded(child: field)],
        ),
      if (problem != null)
        Text(
          problem,
          key: const Key('set-all-problem'),
          style: TextStyle(color: theme.colorScheme.error),
        ),
      Row(
        mainAxisAlignment: MainAxisAlignment.end,
        spacing: Space.normal,
        children: [
          TextButton(
            key: const Key('set-all-cancel'),
            onPressed: () => Navigator.pop(context, false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            key: const Key('set-all-apply'),
            onPressed: problem == null ? () => Navigator.pop(context, true) : null,
            child: const Text('Apply'),
          ),
        ],
      ),
    ],
  );
}

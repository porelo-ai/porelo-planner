import 'package:material_ui/material_ui.dart';

import '../shared/reading.dart';
import '../shared/ui/style.dart';

/// A planned task's role among the fields of its page.
class TaskRoleField extends StatelessWidget {
  /// Shows [role], the project's own word.
  const TaskRoleField(this.role, {super.key});

  /// The role.
  final String role;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.symmetric(vertical: Space.tight),
    child: Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        SizedBox(width: 140, child: Text('Role', style: Theme.of(context).textTheme.labelLarge)),
        Expanded(child: SelectableText(planningShown(role, multiline: false), key: const Key('task-role'))),
      ],
    ),
  );
}

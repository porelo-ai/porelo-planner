import 'package:material_ui/material_ui.dart';

import '../planning_board.dart';

final _planningLeaveDialogs = Expando<bool>();

/// Asks before leaving while a save waits for the planner's answer: a save other than a move, or a move being sent.
/// A move the planner took into its queue asks nothing: the planner writes it whether the window stays or not, and the
/// board shows how it ended when it is opened again.
Future<bool> confirmPlanningLeave(BuildContext context, Iterable<ProjectBoard> boards, {bool quitting = false}) async {
  final watched = boards.toList();
  final navigator = Navigator.of(context);
  if (_planningLeaveDialogs[navigator] == true) return false;
  bool waits(ProjectBoard board) => board.saving || board.sendsMoves;
  if (!watched.any(waits)) return true;
  _planningLeaveDialogs[navigator] = true;
  try {
    return await showDialog<bool>(
          context: context,
          builder: (context) => ListenableBuilder(
            listenable: Listenable.merge(watched),
            builder: (context, _) {
              final saving = watched.any(waits);
              return AlertDialog(
                title: Text(saving ? 'Planning is saving' : 'Planning saved'),
                content: Text(
                  saving
                      ? 'Wait for the planner’s answer before leaving.'
                      : 'The planning changes are saved. You can continue.',
                ),
                actions: [
                  TextButton(
                    key: const Key('planning-stay'),
                    onPressed: () => Navigator.pop(context, false),
                    child: const Text('Keep editing'),
                  ),
                  if (!saving)
                    TextButton(
                      key: const Key('planning-leave'),
                      onPressed: () => Navigator.pop(context, true),
                      child: Text(quitting ? 'Close' : 'Leave'),
                    ),
                ],
              );
            },
          ),
        ) ??
        false;
  } finally {
    _planningLeaveDialogs[navigator] = false;
  }
}

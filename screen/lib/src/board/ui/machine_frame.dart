import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../shared/hooks.dart';
import '../../shared/planning_machines.dart';
import '../../shared/ui/planner_header.dart';
import '../../shared/ui/style.dart';
import '../planning_board.dart';
import 'planning_leave.dart';

/// A page under its machine's header, which stands over every page, a board or none, so a planner out of reach is said
/// above the words that no project was read.
class MachineFrame extends StatelessWidget {
  /// Takes the machine's boards, the board shown and the page.
  const MachineFrame({
    required this.boards,
    required this.host,
    required this.board,
    required this.needsCount,
    required this.select,
    required this.child,
    super.key,
  });

  /// The machine's boards.
  final MachineBoards boards;

  /// The window, whose machine's header is shown where it gives one.
  final PlanningHost host;

  /// The board shown, or null where none is.
  final ProjectBoard? board;

  /// How many items of a board need the person; null where that is not known.
  final int? Function(ProjectBoard board) needsCount;

  /// Shows another project.
  final void Function(String project) select;

  /// The page.
  final Widget child;

  @override
  Widget build(BuildContext context) {
    if (host is! PlanningMachineProjects) return child;
    final machines = host as PlanningMachineProjects;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListenableBuilder(
          listenable: machines.changes,
          builder: (context, _) {
            final machine = machines.machine;
            final shown = board;
            if (machine == null || !machines.listsProjects) return const SizedBox.shrink();
            return Padding(
              padding: const EdgeInsets.fromLTRB(Space.wide, Space.small, Space.wide, 0),
              child: PlannerHeader(
                view: machines,
                machine: machine,
                project: shown?.project,
                showable: boards.projects.contains,
                shownCount: shown == null || !shown.live ? null : () => needsCount(shown),
                choose: (name) => unawaited(_choose(context, name)),
                leave: () => confirmPlanningLeave(context, boards.sources),
              ),
            );
          },
        ),
        Expanded(child: child),
      ],
    );
  }

  /// Shows [name]'s board once nothing is left unsaved on the one shown, or after the person chose to leave it.
  Future<void> _choose(BuildContext context, String name) async {
    if (await confirmPlanningLeave(context, [?boards.selected]) && context.mounted) select(name);
  }
}

/// What a page says where no board stands for its place, with the way back to [onBack].
class NoBoardPage extends StatelessWidget {
  /// Says that the planner of an opened item is gone where [opened], else that no project was read.
  const NoBoardPage({required this.opened, required this.onBack, this.pageButton, this.pageNote, super.key});

  /// Whether a story or an issue is opened.
  final bool opened;

  /// Goes back to the page the item was opened from.
  final VoidCallback onBack;

  /// The window's own button for the page.
  final Widget? pageButton;

  /// The window's own words for the page.
  final Widget? pageNote;

  @override
  Widget build(BuildContext context) => Column(
    children: [
      Row(
        children: [
          TextButton(key: const Key('planning-crumb 0'), onPressed: onBack, child: const Text('Board')),
          ?pageButton,
        ],
      ),
      ?pageNote,
      Text(
        opened
            ? 'The planner supplying this planning item is no longer available.'
            : 'No project planning has been read from the planner.',
      ),
    ],
  );
}

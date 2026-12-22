import 'package:flutter/material.dart';
import 'package:porelo_contracts_planner/planner.dart' show Phase;
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../board_models.dart';
import '../planning_board.dart';
import 'actions.dart';
import 'board_drag.dart';
import 'board_marks.dart';
import 'board_view_model.dart';
import '../../shared/ui/style.dart';

/// What stands pinned at the top of a phase's column while it scrolls: the Start discussion button in the phase of the
/// workflow's first state, the box of each of the phase's states that names one, and Reopen in the phase of the closed
/// states. The boxes are the only places a story is dropped on to enter a waiting or closed state.
class PhaseBoxes extends StatelessWidget {
  /// Takes the page's shared model, the phase and whether its column is folded.
  const PhaseBoxes({required this.model, required this.phase, required this.folded, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  /// The phase whose boxes stand here.
  final Phase phase;

  /// Whether the column is folded, which shows the same boxes in its narrower width.
  final bool folded;

  /// The board shown.
  ProjectBoard get board => model.board;

  @override
  Widget build(BuildContext context) {
    final first = board.reopenTo;
    final closed = board.states.where((state) => state.kind == 'CLOSED').firstOrNull;
    final children = <Widget>[
      if (first != null && phase.states.contains(first.name))
        if (model.places.discussion(context) case final discussion?) _discussion(context, discussion),
      for (final state in board.states)
        if (phase.states.contains(state.name) && state.boxLabel != null && state.kind != 'WORKING')
          _box(context, target: state, label: state.boxLabel!, id: state.name),
      if (first != null && closed != null && phase.states.contains(closed.name))
        _box(context, target: first, label: 'Reopen', id: 'reopen'),
    ];
    if (children.isEmpty) return const SizedBox.shrink();
    return ColoredBox(
      key: Key('planning-boxes ${phase.name}'),
      color: PlanningStyle.phase(Theme.of(context).colorScheme),
      child: Padding(
        padding: const EdgeInsets.only(bottom: Space.small),
        child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: children),
      ),
    );
  }

  Widget _discussion(BuildContext context, BoardAction discussion) {
    final unavailable = discussion.unavailable;
    final style = FilledButton.styleFrom(
      backgroundColor: PlanningStyle.discussion(Theme.of(context).colorScheme),
      foregroundColor: Theme.of(context).colorScheme.onSurface,
      alignment: Alignment.centerLeft,
      padding: folded ? const EdgeInsets.symmetric(horizontal: Space.small) : null,
    );
    final onPressed = unavailable == null ? discussion.run : null;
    // A folded column is too narrow for the icon beside the label, so it shows the label alone, wrapped if need be.
    final label = Text(discussion.label, maxLines: 2, overflow: TextOverflow.ellipsis);
    final button = folded
        ? FilledButton(key: Key(discussion.id), style: style, onPressed: onPressed, child: label)
        : FilledButton.icon(
            key: Key(discussion.id),
            style: style,
            onPressed: onPressed,
            icon: const Icon(Icons.forum_outlined, size: PlanningStyle.rowIcon),
            label: label,
          );
    return Padding(
      padding: const EdgeInsets.only(bottom: Space.tight),
      child: Tooltip(message: unavailable ?? 'Discuss an idea with an agent', child: button),
    );
  }

  Widget _box(BuildContext context, {required planner.State target, required String label, required String id}) {
    final hover = 'box $id';
    final scheme = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.only(bottom: Space.tight),
      child: dropOn(
        model,
        target,
        key: Key('planning-box $id'),
        hover: hover,
        reopen: id == 'reopen',
        Tooltip(
          message: id == 'reopen'
              ? 'Drop a closed story here to reopen it in ${planningLine(target.name)}'
              : 'Drop a story here for ${planningLine(target.name)}',
          child: ValueListenableBuilder<String?>(
            valueListenable: model.hovered,
            builder: (context, hovered, _) => Container(
              padding: const EdgeInsets.symmetric(horizontal: Space.small, vertical: Space.small),
              decoration: BoxDecoration(
                color: PlanningStyle.working(scheme),
                borderRadius: BorderRadius.circular(PlanningStyle.radiusSmall),
                border: Border.all(
                  color: hovered == hover ? scheme.primary : scheme.outlineVariant,
                  width: hovered == hover ? 2 : 1,
                ),
              ),
              child: Text(
                planningLine(label),
                style: Theme.of(context).textTheme.labelMedium,
                // A label of up to 40 characters wraps to a second line in a folded column's width.
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),
            ),
          ),
        ),
      ),
    );
  }
}

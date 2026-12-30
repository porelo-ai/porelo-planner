import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Phase;
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../board_models.dart';
import '../planning_board.dart';
import 'board_drag.dart';
import 'board_marks.dart';
import 'board_places.dart';
import 'board_view_model.dart';
import '../../shared/ui/starting_mark.dart';
import '../../shared/ui/style.dart';

/// What stands pinned under the head of a phase's column while it scrolls: the box of each of the phase's working
/// states and of each other state that names one, and in the phase of the workflow's first state the Start assistant
/// button above them and Reopen below, since a reopened story lands there. The boxes are the only places a story is
/// dropped on.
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
    final children = <Widget>[
      if (first != null && phase.states.contains(first.name))
        if (model.places.assistant(context) case final assistant?) _assistant(context, assistant),
      for (final state in board.states)
        if (phase.states.contains(state.name))
          if (state.kind == 'WORKING' ? state.name : state.boxLabel case final label?)
            _box(context, target: state, label: label, id: state.name),
      if (first != null && phase.states.contains(first.name))
        _box(context, target: first, label: 'Reopen', id: 'reopen'),
    ];
    if (children.isEmpty) return const SizedBox.shrink();
    return Padding(
      key: Key('planning-boxes ${phase.name}'),
      padding: const EdgeInsets.only(bottom: Space.small),
      child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: children),
    );
  }

  Widget _assistant(BuildContext context, BoardAssistant assistant) {
    final scheme = Theme.of(context).colorScheme;
    final unavailable = assistant.unavailable;
    final look = assistant.look;
    final colors = look == null ? null : PlanningStyle.start(look, scheme);
    final style = FilledButton.styleFrom(
      backgroundColor: colors?.button ?? PlanningStyle.assistant(scheme),
      foregroundColor: colors?.onButton ?? scheme.onSurface,
      alignment: Alignment.centerLeft,
      padding: folded
          ? EdgeInsets.symmetric(horizontal: Space.small, vertical: look == null ? 0 : Space.small)
          : look == null
          ? null
          : const EdgeInsets.symmetric(horizontal: Space.wide, vertical: 6),
      minimumSize: look == null ? null : const Size(0, PlanningStyle.startButton),
      shape: look == null
          ? null
          : RoundedRectangleBorder(borderRadius: BorderRadius.circular(PlanningStyle.startButtonRadius)),
    );
    final onPressed = unavailable == null ? assistant.run : null;
    final label = _assistantLabel(assistant);
    // A folded column is too narrow for the icon beside the label, so it shows the label alone, wrapped if need be.
    final button = folded
        ? FilledButton(key: Key(assistant.id), style: style, onPressed: onPressed, child: label)
        : FilledButton.icon(
            key: Key(assistant.id),
            style: style,
            onPressed: onPressed,
            icon: switch (look) {
              StartLook.starting => StartingMark(size: PlanningStyle.rowIcon, color: colors!.onButton),
              StartLook.failed => const Icon(Icons.close, size: PlanningStyle.rowIcon),
              StartLook.ready || null => const Icon(Icons.forum_outlined, size: PlanningStyle.rowIcon),
            },
            label: label,
          );
    return Padding(
      padding: const EdgeInsets.only(bottom: Space.tight),
      child: Tooltip(
        message:
            unavailable ??
            (look == null ? 'Work with an assistant on the board' : [assistant.label, ?assistant.detail].join('\n')),
        // The button says the same words itself.
        excludeFromSemantics: look != null,
        child: button,
      ),
    );
  }

  Widget _assistantLabel(BoardAssistant assistant) {
    final label = Text(
      assistant.label,
      maxLines: 2,
      overflow: TextOverflow.ellipsis,
      style: assistant.look == null ? null : const TextStyle(fontWeight: FontWeight.w600),
    );
    if (assistant.look == null) return label;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      spacing: 2,
      children: [
        label,
        if (assistant.detail case final detail?)
          Text(
            detail,
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
            style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w400),
          ),
      ],
    );
  }

  Widget _box(BuildContext context, {required planner.State target, required String label, required String id}) {
    final hover = 'box $id';
    final working = id != 'reopen' && target.kind == 'WORKING';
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
            // The border is painted within the padding, so its thicker form moves nothing under the pointer.
            builder: (context, hovered, _) => DecoratedBox(
              decoration: BoxDecoration(
                color: PlanningStyle.working(scheme),
                borderRadius: BorderRadius.circular(PlanningStyle.radiusSmall),
                border: Border.all(
                  color: hovered == hover ? scheme.primary : scheme.outlineVariant,
                  width: hovered == hover ? 2 : 1,
                ),
              ),
              child: Padding(
                padding: const EdgeInsets.all(Space.small),
                child: Text(
                  working && hovered == hover ? 'Drop here for ${planningLine(label)}' : planningLine(label),
                  style: Theme.of(context).textTheme.labelMedium,
                  // A label of up to 40 characters wraps to a second line in a folded column's width; a working state's
                  // keeps to one, since its longer drop words would wrap where the name does not.
                  maxLines: working ? 1 : 2,
                  softWrap: !working,
                  overflow: working ? TextOverflow.fade : TextOverflow.ellipsis,
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

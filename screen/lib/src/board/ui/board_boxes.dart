import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Phase;
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../board_models.dart';
import '../planning_board.dart';
import 'board_drag.dart';
import 'board_marks.dart';
import 'board_view_model.dart';
import '../../shared/ui/style.dart';

/// What a drop on a working state's box starts, by the state's name; a state of another name shows its name.
const _starts = {
  'In analysis': 'Start analysis',
  'Under estimation': 'Start estimation',
  'Backlog check': 'Check for backlog',
  'Implementing': 'Start implementing',
  'Reading': 'Start reading',
  'Reworking': 'Start rework',
};

/// What stands pinned under the head of a phase's column while it scrolls: the box of each of the phase's working
/// states but the pre-analysis, and of each other state that names one, and in the phase of the workflow's first state
/// Reopen below them, since a reopened story lands there. The boxes are the only places a story is dropped on.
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
      for (final state in board.states)
        if (phase.states.contains(state.name) && !state.isPreAnalysis)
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

  Widget _box(BuildContext context, {required planner.State target, required String label, required String id}) {
    final hover = 'box $id';
    final working = id != 'reopen' && target.kind == 'WORKING';
    final starts = working ? _starts[label] : null;
    final does = starts == null ? 'for ${planningLine(label)}' : 'to ${starts[0].toLowerCase()}${starts.substring(1)}';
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
              : 'Drop a story here ${working ? does : 'for ${planningLine(target.name)}'}',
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
                child: _fitted(
                  folded && starts != null && hovered != hover,
                  Text(
                    working && hovered == hover ? 'Drop here $does' : starts ?? planningLine(label),
                    style: Theme.of(context).textTheme.labelMedium,
                    // A label of up to 40 characters wraps to a second line in a folded column's width; a working
                    // state's keeps to one, since its longer drop words would wrap where the label does not.
                    maxLines: working ? 1 : 2,
                    softWrap: !working,
                    overflow: working ? TextOverflow.fade : TextOverflow.ellipsis,
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }

  /// A folded column's narrow width shrinks a label slightly too wide for it, in the height of the others.
  static Widget _fitted(bool shrink, Widget label) => shrink
      ? SizedBox(
          height: 16,
          child: FittedBox(fit: BoxFit.scaleDown, alignment: Alignment.centerLeft, child: label),
        )
      : label;
}

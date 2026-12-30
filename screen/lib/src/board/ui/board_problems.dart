import 'package:material_ui/material_ui.dart';

import '../../shared/reading.dart';
import '../planning_board.dart';
import 'board_view_model.dart';
import '../../shared/ui/style.dart';
import '../../shared/planning_load.dart';

/// The planner's read of the board: a bar with the share done, moving without one until it knows how many entries
/// there are, and one sentence how far it is.
class LoadProgress extends StatelessWidget {
  /// Takes how far the read is, and whether its sentence is one line.
  const LoadProgress({required this.load, this.line = false, super.key});

  /// How far the read is, or null before it says.
  final PlanningLoad? load;

  /// Whether the sentence stays on one line.
  final bool line;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    mainAxisSize: MainAxisSize.min,
    spacing: Space.small,
    children: [
      LinearProgressIndicator(key: const Key('planning-load-bar'), value: load?.done),
      Text(
        load?.words ?? 'Loading the planning…',
        key: const Key('planning-waiting'),
        maxLines: line ? 1 : null,
        overflow: line ? TextOverflow.ellipsis : null,
      ),
    ],
  );
}

/// A failure above the board reads as one, in the theme's error color behind an error icon.
class FailureLine extends StatelessWidget {
  /// Takes the words and the key their text carries.
  const FailureLine(this.words, {this.textKey, this.failed = true, super.key});

  /// Whether it failed; a line on what nobody can tell is drawn as a question.
  final bool failed;

  /// What failed.
  final String words;

  /// The key the words' text carries.
  final Key? textKey;

  @override
  Widget build(BuildContext context) {
    final color = failed ? Theme.of(context).colorScheme.error : null;
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Icon(failed ? Icons.error_outline : Icons.help_outline, size: PlanningStyle.mark, color: color),
        const SizedBox(width: Space.small),
        Flexible(
          child: Text(
            words,
            key: textKey,
            style: TextStyle(color: color),
          ),
        ),
      ],
    );
  }
}

/// Several faults of the stories and issues take one line until the person opens them, so they never push the board out
/// of sight; any other problem is shown whole.
class ProblemLine extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const ProblemLine({required this.model, required this.problem, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final String problem;

  /// The board shown.
  ProjectBoard get board => model.board;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final faults = board.snapshot?.faults ?? const <String>[];
    final style = TextStyle(color: theme.colorScheme.error);
    final full = FailureLine(problem, textKey: const Key('planning-error'));
    if (faults.length < 2 || problem != planningShown(faults.join('\n'))) return full;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        InkWell(
          key: const Key('planning-faults'),
          onTap: () => model.rebuild(() => model.faultsOpen = !model.faultsOpen),
          child: Text(
            '${faults.length} problems in the stories and issues — ${model.faultsOpen ? 'hide' : 'show'}',
            style: style,
          ),
        ),
        if (model.faultsOpen)
          ConstrainedBox(
            constraints: const BoxConstraints(maxHeight: PlanningStyle.column),
            child: SingleChildScrollView(child: full),
          ),
      ],
    );
  }
}

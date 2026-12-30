import 'package:material_ui/material_ui.dart';

import '../../shared/ui/style.dart';
import '../plan_release.dart';

/// The box `You release`: the one sentence of what is released, its values standing out, and the names of the
/// repositories below it where the sentence gives their number alone.
class ReleaseBox extends StatelessWidget {
  /// Shows [release]; [more] says it of tasks beyond those started, and [endShown] and [tasksShown] stand in the
  /// place of the end and of the number where none is set yet.
  const ReleaseBox(
    this.release, {
    this.more = false,
    this.title = 'You release',
    this.endShown,
    this.tasksShown,
    super.key,
  });

  /// What is released.
  final PlanRelease release;

  /// Whether the sentence speaks of more tasks.
  final bool more;

  /// The words above the sentence.
  final String title;

  /// What stands in the end's place, in the style of a value, where no end is set yet; null for the release's end.
  final String? endShown;

  /// What stands in the number's place, in the style of a value, where no number is set yet; null for the release's.
  final String? tasksShown;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final muted = theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final names = release.namesBelow;
    return DecoratedBox(
      key: const Key('release-box'),
      decoration: BoxDecoration(
        color: theme.colorScheme.primaryContainer,
        borderRadius: BorderRadius.circular(Space.normal),
      ),
      child: Padding(
        padding: const EdgeInsets.all(Space.normal),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(title, style: muted),
            Text.rich(
              key: const Key('release-sentence'),
              style: theme.textTheme.titleMedium?.copyWith(fontWeight: FontWeight.normal),
              TextSpan(
                children: [
                  for (final (text, value) in release.parts(
                    more: more,
                    endShown: endShown,
                    tasksShown: tasksShown,
                    drawn: true,
                  ))
                    TextSpan(
                      text: text,
                      style: value ? const TextStyle(fontWeight: FontWeight.bold) : null,
                    ),
                ],
              ),
            ),
            if (names.isNotEmpty)
              Text(names.map(releaseUnbroken).join(', '), key: const Key('release-names'), style: muted),
          ],
        ),
      ),
    );
  }
}

/// One question of a release's limits, in a box of its own, as the step Limits of Start work and the release of a plan
/// ask them.
class ReleaseLimitBox extends StatelessWidget {
  /// Asks [question] above [field].
  const ReleaseLimitBox({required this.question, required this.field, super.key});

  /// The question.
  final String question;

  /// The field that answers it.
  final Widget field;

  @override
  Widget build(BuildContext context) => DecoratedBox(
    decoration: BoxDecoration(
      color: Theme.of(context).colorScheme.surfaceContainerLow,
      borderRadius: BorderRadius.circular(Space.normal),
    ),
    child: Padding(
      padding: const EdgeInsets.all(Space.normal),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: Space.small,
        children: [Text(question), field],
      ),
    ),
  );
}

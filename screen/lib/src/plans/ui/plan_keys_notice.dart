import '../board_runs.dart';

import 'package:flutter/material.dart';

import '../plan_keys.dart';
import '../../board/planning_board.dart';
import '../../shared/reading.dart';

/// What the screen says of the keys of one run: that it waits for more than are certified, with Certify more, and the
/// window's words where it refused to certify.
///
/// It draws nothing where the window certifies no keys, where the planner named no keys of the run, or where the
/// keys stand as wanted.
class PlanKeysNotice extends StatelessWidget {
  /// Shows the keys of [run] in [board]'s project; [minutes] are the story's minutes left, from which an end is
  /// proposed.
  const PlanKeysNotice({required this.board, required this.run, required this.minutes, super.key});

  /// The board whose project the run belongs to.
  final ProjectBoard board;

  /// The planner's id of the run.
  final String run;

  /// The story's minutes left, or null where unknown.
  final double? minutes;

  @override
  Widget build(BuildContext context) {
    final keys = board.runs.keys;
    if (keys == null) return const SizedBox.shrink();
    return ListenableBuilder(
      listenable: keys,
      builder: (context, _) {
        final (source, project) = (board.runs.planner, board.project);
        final read = keys.keysOf(source, project, run);
        final plan = keys.planOf(source, project, run);
        final waiting = keys.waiting(source, project, run);
        final certified = plan?.certified;
        if (!waiting && plan?.refusal == null && plan?.certifying != true && certified == null) {
          return const SizedBox.shrink();
        }
        return Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (plan?.certifying == true)
              Text(switch (plan?.progress) {
                (final done, final count) => 'Made $done of $count keys',
                null => 'Certifying keys…',
              }, key: const Key('plan-keys-certifying'))
            else if (plan?.refusal case final refusal?)
              Text(
                'Keys not certified: $refusal',
                key: const Key('plan-keys-refusal'),
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              )
            else if (certified != null)
              Text(
                'Made ${certified.made} key${certified.made == 1 ? '' : 's'}; the stock held ${certified.count} then',
                key: const Key('plan-keys-certified'),
              ),
            if (waiting)
              Text(
                'The plan waits: more keys wanted than certified (${read!.keysLeft} left of ${read.keysWanted} wanted).',
                key: const Key('plan-keys-waiting'),
              ),
            // A refused or unanswered certify is tried again from here, as a plan that waits is.
            if (waiting || plan?.refusal != null && read != null) ...[
              Align(
                alignment: Alignment.centerLeft,
                child: TextButton(
                  key: const Key('plan-keys-more'),
                  onPressed: plan?.certifying == true ? null : () => planCertifyMore(context, board, run, minutes),
                  child: const Text('Certify more'),
                ),
              ),
            ],
          ],
        );
      },
    );
  }
}

/// Certifies more keys for [run] as the person asks: until the end the plan was released with while it lies ahead,
/// else until an end the person writes.
Future<void> planCertifyMore(BuildContext context, ProjectBoard board, String run, double? minutes) async {
  final keys = board.runs.keys;
  if (keys == null) return;
  final (source, project) = (board.runs.planner, board.project);
  // The end the plan was released with stands while it lies ahead; after a restart or past it, the person sets it.
  var end = keys.endOf(source, project, run);
  end ??= await _askEnd(context, keys, minutes);
  if (end == null) return;
  await keys.certifyMore(source: source, project: project, run: run, until: end);
}

/// The Certify more of a plan whose offer found no certified key left, where a person looks at the issue: it draws
/// nothing where the window certifies no keys.
class PlanCertifyMore extends StatelessWidget {
  /// Offers Certify more for [run] in [board]'s project; [minutes] are the story's minutes left.
  const PlanCertifyMore({required this.board, required this.run, required this.minutes, super.key});

  /// The board whose project the run belongs to.
  final ProjectBoard board;

  /// The planner's id of the run.
  final String run;

  /// The story's minutes left, or null where unknown.
  final double? minutes;

  @override
  Widget build(BuildContext context) {
    final keys = board.runs.keys;
    if (keys == null) return const SizedBox.shrink();
    return ListenableBuilder(
      listenable: keys,
      builder: (context, _) => Align(
        alignment: Alignment.centerLeft,
        child: TextButton(
          key: const Key('plan-certify-more'),
          onPressed: keys.planOf(board.runs.planner, board.project, run)?.certifying == true
              ? null
              : () => planCertifyMore(context, board, run, minutes),
          child: const Text('Certify more'),
        ),
      ),
    );
  }
}

Future<DateTime?> _askEnd(BuildContext context, PlanKeys keys, double? minutes) {
  final proposed = keys.proposedEnd(minutes);
  return showDialog<DateTime>(
    context: context,
    builder: (_) => _EndDialog(keys, proposed == null ? '' : planEndWords(proposed)),
  );
}

/// Asks for the latest end of the keys certified more; it holds the field's text and lets it go when it closes.
class _EndDialog extends StatefulWidget {
  const _EndDialog(this.keys, this.proposed);

  final PlanKeys keys;
  final String proposed;

  @override
  State<_EndDialog> createState() => _EndDialogState();
}

class _EndDialogState extends State<_EndDialog> {
  late final TextEditingController _typed = TextEditingController(text: widget.proposed);

  @override
  void dispose() {
    _typed.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final keys = widget.keys;
    final end = planEndFrom(_typed.text);
    final problem = _typed.text.trim().isEmpty
        ? null
        : end == null
        ? 'Write the latest end as year-month-day hour:minute.'
        : keys.endProblem(end);
    return AlertDialog(
      title: const Text('Certify more'),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          TextField(
            key: const Key('plan-keys-end'),
            controller: _typed,
            autofocus: true,
            decoration: InputDecoration(
              labelText: 'Latest end',
              helperText: 'Year-month-day hour:minute, local time.',
              errorText: problem,
            ),
            onChanged: (_) => setState(() {}),
          ),
        ],
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('Cancel')),
        TextButton(
          key: const Key('plan-keys-certify'),
          onPressed: keys.endProblem(end) == null ? () => Navigator.of(context).pop(end) : null,
          child: const Text('Certify'),
        ),
      ],
    );
  }
}

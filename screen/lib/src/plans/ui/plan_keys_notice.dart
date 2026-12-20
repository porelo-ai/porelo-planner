import 'package:flutter/material.dart';

import '../board_runs.dart';
import '../plan_keys.dart';
import '../planner_source.dart';
import '../../board/planning_board.dart';
import '../../shared/reading.dart';

/// What the screen says of the keys of one run with a stock of its own, as [PlanStockNotice] says it; nothing for a run
/// that draws from its plan's stock, whose keys are said once, for the plan.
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
    final (source, project) = (board.runs.planner, board.project);
    return ListenableBuilder(
      listenable: keys,
      builder: (context, _) => keys.stockOf(source, project, run) != run
          ? const SizedBox.shrink()
          : PlanStockNotice(
              keys: keys,
              source: source,
              project: project,
              stock: run,
              proposed: () async => keys.proposedEnd(minutes),
            ),
    );
  }
}

/// What the screen says of the keys of one stock: that its plan waits for more than are certified, with Certify more,
/// and the window's words where it refused to certify.
///
/// It draws nothing where the window certifies no keys, where the planner named no keys of the stock, or where the
/// keys stand as wanted.
class PlanStockNotice extends StatelessWidget {
  /// Shows the keys of [stock] in [project] of [source]; [proposed] answers the end Certify more proposes.
  const PlanStockNotice({
    required this.keys,
    required this.source,
    required this.project,
    required this.stock,
    required this.proposed,
    this.padding = EdgeInsets.zero,
    super.key,
  });

  /// Where the keys are certified; null where the window certifies none.
  final PlanKeys? keys;

  /// The planner the stock is read from, or null where none is reached.
  final PlannerSource? source;

  /// The project the stock belongs to.
  final String project;

  /// The id the stock is named by: a running plan's, or that of a run with its own.
  final String stock;

  /// The end proposed where none is kept.
  final Future<DateTime?> Function() proposed;

  /// The room around what is shown; none is taken where nothing is.
  final EdgeInsets padding;

  @override
  Widget build(BuildContext context) {
    final (keys, source) = (this.keys, this.source);
    if (keys == null || source == null) return const SizedBox.shrink();
    return ListenableBuilder(
      listenable: keys,
      builder: (context, _) {
        final read = keys.keysOf(source, project, stock);
        final plan = keys.planOf(source, project, stock);
        final waiting = keys.waiting(source, project, stock);
        final certified = plan?.certified;
        if (!waiting && plan?.refusal == null && plan?.certifying != true && certified == null) {
          return const SizedBox.shrink();
        }
        return Padding(
          padding: padding,
          child: Column(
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
                    onPressed: plan?.certifying == true
                        ? null
                        : () => planCertifyMore(context, keys, source, project, stock, proposed: proposed),
                    child: const Text('Certify more'),
                  ),
                ),
              ],
            ],
          ),
        );
      },
    );
  }
}

/// Certifies more keys for [stock] as the person asks: until the end the plan was released with while it lies ahead,
/// else until an end the person writes, where the one [proposed] answers stands first.
Future<void> planCertifyMore(
  BuildContext context,
  PlanKeys keys,
  PlannerSource source,
  String project,
  String stock, {
  required Future<DateTime?> Function() proposed,
}) async {
  // The end the plan was released with stands while it lies ahead; after a restart or past it, the person sets it.
  var end = keys.endOf(source, project, stock);
  if (end == null) {
    final words = switch (await proposed()) {
      final end? => planEndWords(end.toLocal()),
      null => '',
    };
    if (!context.mounted) return;
    end = await showDialog<DateTime>(context: context, builder: (_) => _EndDialog(keys, words));
  }
  if (end == null) return;
  await keys.certifyMore(source: source, project: project, run: stock, until: end);
}

/// The end of the running [plan] of [project] as the planner lists it now, or null where it does not say.
Future<DateTime?> _planEnd(PlannerSource source, String project, String plan) async {
  try {
    final list = await source.readPlans();
    return list.plans.where((each) => each.project == project && each.id == plan).firstOrNull?.end;
  } on Object {
    // Without an end to propose, the person writes one.
    return null;
  }
}

/// The Certify more of an issue whose offer found no certified key left, where a person looks at the issue: it fills
/// the stock of the running plan the issue's run draws from, else the run's own, and draws nothing where the window
/// certifies no keys.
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
    final (source, project) = (board.runs.planner, board.project);
    return ListenableBuilder(
      listenable: keys,
      builder: (context, _) {
        final stock = keys.stockOf(source, project, run);
        return Align(
          alignment: Alignment.centerLeft,
          child: TextButton(
            key: const Key('plan-certify-more'),
            onPressed: keys.planOf(source, project, stock)?.certifying == true
                ? null
                : () => planCertifyMore(
                    context,
                    keys,
                    source,
                    project,
                    stock,
                    proposed: () async =>
                        stock == run ? keys.proposedEnd(minutes) : await _planEnd(source, project, stock),
                  ),
            child: const Text('Certify more'),
          ),
        );
      },
    );
  }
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

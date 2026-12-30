import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';

import '../plans/start_hooks.dart';

/// Stands in for the window's wizard: a plain dialog with one step at a time and a review, so that a person or a test
/// goes through the steps as in the window. Its buttons are keyed `mock-wizard-next`, `mock-wizard-back`,
/// `mock-wizard-start` and `mock-wizard-cancel`.
class MockWizards implements PlanningWizards {
  /// The titles of the wizards shown, in order.
  final List<String> titles = [];

  /// The steps of the wizard shown last.
  List<BlockWizardStep> steps = const [];

  /// The line under the title of the wizard shown last, null for none.
  String? head;

  @override
  Future<bool> show(
    BuildContext context, {
    required String title,
    required List<BlockWizardStep> steps,
    required Listenable changes,
    required String Function() startLabel,
    required Future<bool> Function() start,
    required bool Function() canCancel,
    String Function()? head,
    WidgetBuilder? lead,
  }) async {
    titles.add(title);
    this.steps = steps;
    this.head = head?.call();
    final started = await showDialog<bool>(
      context: context,
      barrierDismissible: false,
      builder: (_) => _MockWizard(
        title: title,
        steps: steps,
        changes: changes,
        startLabel: startLabel,
        start: start,
        canCancel: canCancel,
        lead: lead,
      ),
    );
    return started ?? false;
  }
}

class _MockWizard extends StatefulWidget {
  const _MockWizard({
    required this.title,
    required this.steps,
    required this.changes,
    required this.startLabel,
    required this.start,
    required this.canCancel,
    required this.lead,
  });

  final String title;
  final List<BlockWizardStep> steps;
  final Listenable changes;
  final String Function() startLabel;
  final Future<bool> Function() start;
  final bool Function() canCancel;
  final WidgetBuilder? lead;

  @override
  State<_MockWizard> createState() => _MockWizardState();
}

class _MockWizardState extends State<_MockWizard> {
  /// The step shown, or the steps' count for the review.
  int _index = 0;

  int _shownFrom(int from, int by) {
    var index = from;
    while (index >= 0 && index < widget.steps.length && !widget.steps[index].shown()) {
      index += by;
    }
    return index;
  }

  Future<void> _start() async {
    if (await widget.start() && mounted) Navigator.pop(context, true);
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: widget.changes,
    builder: (context, _) {
      final index = _shownFrom(_index, 1);
      final step = index < widget.steps.length ? widget.steps[index] : null;
      final problem = step == null ? widget.steps.map((each) => each.check()).nonNulls.firstOrNull : step.check();
      final back = _shownFrom(index - 1, -1);
      return AlertDialog(
        title: Text('${widget.title}: ${step?.title ?? 'Check and start'}'),
        content: SizedBox(
          width: 700,
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                if (step == null) ..._review(context) else ...[Text(step.words), step.panel(context)],
                if (problem != null) Text(problem, key: const Key('mock-wizard-problem')),
              ],
            ),
          ),
        ),
        actions: [
          TextButton(
            key: const Key('mock-wizard-cancel'),
            onPressed: widget.canCancel() ? () => Navigator.pop(context, false) : null,
            child: const Text('Cancel'),
          ),
          TextButton(
            key: const Key('mock-wizard-back'),
            onPressed: back < 0 ? null : () => setState(() => _index = back),
            child: const Text('Back'),
          ),
          if (step == null)
            FilledButton(
              key: const Key('mock-wizard-start'),
              onPressed: problem == null ? _start : null,
              child: Text(widget.startLabel()),
            )
          else
            FilledButton(
              key: const Key('mock-wizard-next'),
              onPressed: problem == null ? () => setState(() => _index = index + 1) : null,
              child: const Text('Next'),
            ),
        ],
      );
    },
  );

  List<Widget> _review(BuildContext context) => [
    ?widget.lead?.call(context),
    for (final step in widget.steps) ...[Text(step.title), for (final line in step.summary()) Text(line)],
  ];
}

import 'package:flutter/material.dart';

import '../../shared/reading.dart';
import '../../shared/ui/style.dart';
import '../plan_keys.dart';

/// What Start work calls its step for a plan's latest end and reserve of keys, and what it and a release say of them.
const planKeysTitle = 'Latest end';
const planKeysWords = 'When the work is to end; the keys certified for it hold until then.';

/// The two fields that say how long a plan's keys hold and how many are kept beyond its offers, as Start work and the
/// release of a plan ask them.
class PlanKeysFields extends StatelessWidget {
  /// Shows [until] and [reserve] as first typed and tells each change; the fields' keys begin with [name].
  const PlanKeysFields({
    required this.name,
    required this.until,
    required this.untilHelp,
    required this.reserve,
    required this.onUntil,
    required this.onReserve,
    this.enabled = true,
    super.key,
  });

  /// What the fields' keys begin with.
  final String name;

  /// The latest end as first shown.
  final String until;

  /// The words under the latest end.
  final String untilHelp;

  /// The reserve as first shown.
  final String reserve;

  /// Whether the fields take input.
  final bool enabled;

  /// Told the latest end and the reserve as typed.
  final ValueChanged<String> onUntil;
  final ValueChanged<String> onReserve;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      TextFormField(
        key: Key('$name-until'),
        initialValue: until,
        enabled: enabled,
        decoration: InputDecoration(labelText: 'Latest end', helperText: untilHelp, helperMaxLines: 3),
        onChanged: onUntil,
      ),
      TextFormField(
        key: Key('$name-reserve'),
        initialValue: reserve,
        keyboardType: TextInputType.number,
        enabled: enabled,
        decoration: const InputDecoration(
          labelText: 'Reserve of keys',
          helperText: 'Unused keys kept beyond the offers, valid until the same end.',
          helperMaxLines: 3,
        ),
        onChanged: onReserve,
      ),
    ],
  );
}

/// The latest end and the reserve of keys a plan is released with.
typedef PlanRelease = ({DateTime until, int reserve});

/// Asks the person for the keys of the plan to be released, which the page calls [title], proposing its [end] and the
/// reserve its [issues] may take, checked by [keys]; null where the person cancels.
Future<PlanRelease?> askPlanRelease(
  BuildContext context,
  PlanKeys keys, {
  required String title,
  required DateTime? end,
  required int issues,
}) => showDialog<PlanRelease>(context: context, builder: (_) => _ReleaseDialog(keys, title, end, issues));

class _ReleaseDialog extends StatefulWidget {
  const _ReleaseDialog(this.keys, this.title, this.end, this.issues);

  final PlanKeys keys;
  final String title;
  final DateTime? end;
  final int issues;

  @override
  State<_ReleaseDialog> createState() => _ReleaseDialogState();
}

class _ReleaseDialogState extends State<_ReleaseDialog> {
  late String _until = switch (widget.end) {
    final end? => planEndWords(end.toLocal()),
    null => '',
  };
  late String _reserve = '${planReserveProposed(widget.issues)}';

  String? get _problem => widget.keys.typedProblem(_until, _reserve);

  void _release() {
    // The end may have passed since the dialog was drawn.
    if (_problem != null) return setState(() {});
    Navigator.pop(context, (until: planEndFrom(_until)!, reserve: planReserveFrom(_reserve)!));
  }

  @override
  Widget build(BuildContext context) {
    final problem = _problem;
    return AlertDialog(
      key: const Key('plan-release-dialog'),
      // The title scrolls with the fields, so a long name leaves them room in a low window.
      scrollable: true,
      // Held to the fields' width, which a long name would otherwise widen.
      title: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: PlanningStyle.dialog),
        child: Text('Release “${planningShown(widget.title, multiline: false)}”'),
      ),
      content: SizedBox(
        width: PlanningStyle.dialog,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            const Text(planKeysWords),
            PlanKeysFields(
              name: 'plan-release',
              until: _until,
              untilHelp: 'Year-month-day hour:minute, local time.',
              reserve: _reserve,
              onUntil: (value) => setState(() => _until = value),
              onReserve: (value) => setState(() => _reserve = value),
            ),
            if (problem != null) ...[
              const SizedBox(height: Space.normal),
              Text(problem, key: const Key('plan-release-problem')),
            ],
          ],
        ),
      ),
      actions: [
        TextButton(
          key: const Key('plan-release-cancel'),
          onPressed: () => Navigator.pop(context),
          child: const Text('Cancel'),
        ),
        FilledButton(
          key: const Key('plan-release-sure'),
          onPressed: problem == null ? _release : null,
          child: const Text('Release'),
        ),
      ],
    );
  }
}

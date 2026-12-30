/// A story's bound on what the plan's assistant may add to it, in the story's panel beside the plan.
library;

import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanStoryBound, PlanStoryUsed;

import '../../board/ui/planning_detail_widgets.dart';
import '../../shared/client.dart';
import '../../shared/ui/style.dart';

/// The card "What the assistant may add": the person sets how many issues and minutes, and sees what is used.
class StoryBoundCard extends StatefulWidget {
  /// Shows [bound], or that none is set, and what is [used] of it; [onSet] takes the bound the person sets, or null
  /// where they take it away, and is itself null where the plan takes no change.
  const StoryBoundCard({required this.bound, required this.used, required this.onSet, super.key});

  /// The bound in force, or null where none is set.
  final PlanStoryBound? bound;

  /// What the assistant added so far, or null where it added nothing.
  final PlanStoryUsed? used;

  /// Sets the bound; null for a plan that has ended.
  final Future<void> Function(PlanStoryBound? bound)? onSet;

  @override
  State<StoryBoundCard> createState() => _StoryBoundCardState();
}

class _StoryBoundCardState extends State<StoryBoundCard> {
  late final _issues = TextEditingController(text: widget.bound?.issues.toString());
  late final _minutes = TextEditingController(text: widget.bound?.minutes.toString());
  bool _setting = false;
  String? _wrong;

  @override
  void didUpdateWidget(StoryBoundCard old) {
    super.didUpdateWidget(old);
    final bound = widget.bound;
    // The plan is read anew at each of its events, which must not take away what the person is typing.
    if (bound?.issues == old.bound?.issues && bound?.minutes == old.bound?.minutes) return;
    _issues.text = bound?.issues.toString() ?? '';
    _minutes.text = bound?.minutes.toString() ?? '';
  }

  @override
  void dispose() {
    _issues.dispose();
    _minutes.dispose();
    super.dispose();
  }

  Future<void> _set(Future<void> Function(PlanStoryBound? bound) send) async {
    final typed = [_issues.text.trim(), _minutes.text.trim()];
    final numbers = [for (final text in typed) RegExp(r'^\d{1,9}$').hasMatch(text) ? int.parse(text) : null];
    final taken = typed.every((text) => text.isEmpty);
    if (!taken && numbers.contains(null)) {
      setState(() => _wrong = 'Issues and minutes are whole numbers from 0. Leave both empty for no bound.');
      return;
    }
    setState(() {
      _setting = true;
      _wrong = null;
    });
    String? wrong;
    try {
      await send(taken ? null : PlanStoryBound(issues: numbers.first!, minutes: numbers.last!));
    } on PlanningRefusal catch (refusal) {
      wrong = 'The bound was not set: ${refusal.description.isEmpty ? refusal.name : refusal.description}';
    } on Object catch (error) {
      wrong = 'The bound was not set: $error';
    }
    if (mounted) {
      setState(() {
        _setting = false;
        _wrong = wrong;
      });
    }
  }

  Widget _field(TextEditingController text, String label, String key) => SizedBox(
    width: 120,
    child: TextField(
      key: Key(key),
      controller: text,
      keyboardType: TextInputType.number,
      decoration: InputDecoration(labelText: label, border: const OutlineInputBorder(), isDense: true),
    ),
  );

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final bound = widget.bound;
    final issues = widget.used?.issues ?? 0;
    final minutes = widget.used?.minutes ?? 0;
    final send = widget.onSet;
    return planningSection(context, 'What the assistant may add', [
      Text(
        'New issues the plan\'s assistant may split off this story, and their minutes together.',
        style: theme.textTheme.bodySmall,
      ),
      const SizedBox(height: Space.normal),
      if (send != null) ...[
        Wrap(
          spacing: Space.normal,
          runSpacing: Space.normal,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            _field(_issues, 'Issues', 'story-bound-issues'),
            _field(_minutes, 'Minutes', 'story-bound-minutes'),
            OutlinedButton(
              key: const Key('story-bound-set'),
              onPressed: _setting ? null : () => unawaited(_set(send)),
              child: const Text('Set'),
            ),
          ],
        ),
        const SizedBox(height: Space.normal),
      ],
      if (_wrong case final wrong?)
        Text(
          wrong,
          key: const Key('story-bound-wrong'),
          style: TextStyle(color: theme.colorScheme.error),
        ),
      if (bound == null)
        const Text('No bound is set: the assistant adds no issue to this story.')
      else ...[
        Text('Used: $issues of ${bound.issues} issues, $minutes of ${bound.minutes} minutes'),
        if (send != null && (issues >= bound.issues || minutes >= bound.minutes))
          const Text(
            'The bound is reached: the assistant adds no further issue to this story.',
            style: TextStyle(fontWeight: FontWeight.bold),
          ),
      ],
    ]);
  }
}

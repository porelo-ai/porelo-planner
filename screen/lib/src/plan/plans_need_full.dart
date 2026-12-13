/// What the Plan view shows in place of the plan on a computer with the minimal installation: that plans need the full
/// installation, and the step to it with its console command, both in Porelo's own words as the planner passes them.
library;

import 'package:flutter/material.dart';

import '../models.dart';

/// Says that plans need the full installation and names the step to it, for [installation], a minimal one.
class PlansNeedFullInstallation extends StatelessWidget {
  const PlansNeedFullInstallation({super.key, required this.installation, this.openStep, this.readAgain});

  /// The minimal installation, whose step and command are shown as Porelo words them.
  final PlanInstallation installation;

  /// The window's own way to the step, shown between the step and its command; the view passes none while the
  /// window's contract offers no way to open its installation.
  final Widget? openStep;

  /// The view's way to read the plan again, shown last where only the planner's refusal names the installation.
  final Widget? readAgain;

  /// The sentence that says why no plan is drawn.
  static const sentence =
      "Plans need the full installation; this computer has the minimal one, which runs a story's tasks one after "
      'the other.';

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final step = planningShown(installation.step);
    final command = planningShown(installation.command, multiline: false);
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(16),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 560),
          child: Column(
            key: const Key('plan-needs-full'),
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(sentence, key: const Key('plan-needs-full sentence'), style: theme.textTheme.titleMedium),
              if (step.isNotEmpty) ...[const SizedBox(height: 12), Text(step, key: const Key('plan-needs-full step'))],
              if (openStep case final open?) ...[const SizedBox(height: 12), open],
              if (command.isNotEmpty) ...[
                const SizedBox(height: 12),
                Container(
                  width: double.infinity,
                  padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                  decoration: BoxDecoration(
                    color: theme.colorScheme.surfaceContainerHighest,
                    borderRadius: BorderRadius.circular(4),
                  ),
                  child: SelectableText(
                    command,
                    key: const Key('plan-needs-full command'),
                    style: theme.textTheme.bodyMedium?.copyWith(fontFamily: 'monospace'),
                  ),
                ),
              ],
              if (readAgain case final again?) ...[const SizedBox(height: 8), again],
            ],
          ),
        ),
      ),
    );
  }
}

/// The picker's details of one issue: its state, whether it can be planned and what it waits for, what must be true and
/// where it belongs.
library;

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show StateKind;

import '../board/board_models.dart';
import '../board/planning_board.dart';
import '../board/ui/actions.dart';
import '../board/ui/planning_state_kind.dart';
import '../board/ui/planning_text.dart';
import 'plan_pick_model.dart';

/// [count] of [one], in [many] or `<one>s` where it is not 1.
String planPickCount(int count, String one, [String? many]) => count == 1 ? '1 $one' : '$count ${many ?? '${one}s'}';

/// The picker's text, as its design draws it, in the theme's font.
const planPickText = TextStyle(fontSize: 15, height: 1.4, letterSpacing: 0);

/// The ground of what keeps an issue out of a plan or waits, in the design's color on a light theme.
Color planPickWaits(ColorScheme scheme) => scheme.brightness == Brightness.light
    ? const Color(0xFFFDEBC8)
    : Color.alphaBlend(const Color(0x33FFB020), scheme.surface);

/// The ground of what nothing stands against, in the design's color on a light theme.
Color planPickFine(ColorScheme scheme) => scheme.brightness == Brightness.light
    ? const Color(0xFFDCEFE0)
    : Color.alphaBlend(const Color(0x332E7D32), scheme.surface);

/// The ground of a search's hit, in the design's color on a light theme.
Color planPickHit(ColorScheme scheme) =>
    scheme.brightness == Brightness.light ? const Color(0xFFFFD97A) : const Color(0x66FFB020);

/// The details of the issue [pick] has selected.
class PlanPickDetails extends StatelessWidget {
  const PlanPickDetails({super.key, required this.pick, required this.openLink, this.onBack});

  final PlanPick pick;

  /// Opens the issue's page in the browser; without it no way there is offered.
  final Future<void> Function(Uri link)? openLink;

  /// Goes back to the list the details stand in place of; null where they stand beside it.
  final VoidCallback? onBack;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Material(
      key: const Key('plan-pick-details'),
      color: theme.colorScheme.surfaceContainerLowest,
      borderRadius: BorderRadius.circular(10),
      clipBehavior: Clip.antiAlias,
      textStyle: theme.textTheme.bodyMedium?.merge(planPickText),
      child: switch (pick.selected) {
        null => Padding(
          padding: const EdgeInsets.all(20),
          child: Text(
            'Click an issue to see its details.',
            style: TextStyle(color: theme.colorScheme.onSurfaceVariant),
          ),
        ),
        (final shown, final story) => SingleChildScrollView(
          // Another issue's details begin at their top.
          key: ValueKey(shown.id),
          padding: const EdgeInsets.all(20),
          child: _details(theme, shown, story == null ? 'No story' : '${story.id} ${story.title}'),
        ),
      },
    );
  }

  Widget _details(ThemeData theme, PlanPickIssue shown, String story) {
    final issue = shown.issue;
    final muted = TextStyle(color: theme.colorScheme.onSurfaceVariant);
    final say = pick.say(issue.id);
    final address = Uri.tryParse(issue.address);
    final open = openLink;
    String told(String? value) => value == null || value.isEmpty ? 'none' : value;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      spacing: 14,
      children: [
        if (onBack case final back?)
          TextButton.icon(
            key: const Key('plan-pick-back'),
            onPressed: back,
            icon: const Icon(Icons.arrow_back, size: 18),
            label: const Text('Back to the list'),
          ),
        Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          spacing: 2,
          children: [
            Text(issue.id, style: muted.copyWith(fontSize: 13)),
            Text(issue.title, style: const TextStyle(fontSize: 19, height: 1.3, fontWeight: FontWeight.w500)),
          ],
        ),
        PlanPickState(
          board: pick.board,
          name: issue.state,
          size: 18,
          gap: 6,
          style: const TextStyle(fontWeight: FontWeight.w500),
        ),
        Container(
          key: const Key('plan-pick-say'),
          width: double.infinity,
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
          decoration: BoxDecoration(
            color: say.fine ? planPickFine(theme.colorScheme) : planPickWaits(theme.colorScheme),
            borderRadius: BorderRadius.circular(8),
          ),
          child: Text(say.words),
        ),
        for (final blocker in say.take)
          OutlinedButton(
            key: Key('plan-pick-take $blocker'),
            style: ButtonStyle(
              minimumSize: const WidgetStatePropertyAll(Size(0, 44)),
              padding: const WidgetStatePropertyAll(EdgeInsets.symmetric(horizontal: 16)),
              side: WidgetStatePropertyAll(BorderSide(color: theme.colorScheme.primary)),
            ),
            onPressed: () => pick.take(blocker),
            child: Text('Pick $blocker too'),
          ),
        Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          spacing: 4,
          children: [
            const Text('What must be true', style: TextStyle(fontWeight: FontWeight.w700)),
            _mustBeTrue(),
          ],
        ),
        Column(
          spacing: 6,
          children: [
            for (final (label, value) in [
              ('Story', story),
              ('Repository', told(issue.repository)),
              ('Priority', told(issue.priority)),
              ('Size', told(issue.size)),
              (
                'Estimate',
                switch (shown.minutes) {
                  null => 'none',
                  '1' => '1 minute',
                  final minutes => '$minutes minutes',
                },
              ),
              ('Waits for', shown.waits.isEmpty ? 'nothing' : shown.waits.join(', ')),
            ])
              Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                spacing: 12,
                children: [
                  SizedBox(width: 96, child: Text(label, style: muted)),
                  Expanded(child: Text(value)),
                ],
              ),
          ],
        ),
        if (open != null && address != null && address.isScheme('https') && address.host.isNotEmpty)
          TextButton(
            key: const Key('plan-pick-whole'),
            style: const ButtonStyle(
              minimumSize: WidgetStatePropertyAll(Size(0, 44)),
              padding: WidgetStatePropertyAll(EdgeInsets.zero),
            ),
            onPressed: planningWebAction('Open the whole issue', issue.address, open, onError: pick.openFailed).run,
            child: const Text('Open the whole issue'),
          ),
        if (pick.openProblem case final problem?) Text(problem, style: TextStyle(color: theme.colorScheme.error)),
      ],
    );
  }

  /// The issue's What must be true, once it is read, in the words the issue's own page has for its absence.
  Widget _mustBeTrue() {
    final detail = pick.detail;
    if (detail == null) {
      return pick.detailProblem == null
          ? const SizedBox.square(dimension: 18, child: CircularProgressIndicator(strokeWidth: 2))
          : Text('It could not be read: ${pick.detailProblem}', key: const Key('plan-pick-detail-problem'));
    }
    if (detail.text.isEmpty && pick.board.state(detail.state)?.kind == StateKind.closed) {
      return const Text('Settled; its text was removed when it was finished.');
    }
    return switch (detail.whatMustBeTrue) {
      null => const Text('Acceptance criteria not reported'),
      final text when text.trim().isEmpty => const Text('No acceptance criteria.'),
      final text => BoardText(text: text, format: detail.textFormat, openLink: openLink ?? (_) async {}),
    };
  }
}

/// A state of [board]'s workflow by its icon and [name], in the state's color.
class PlanPickState extends StatelessWidget {
  const PlanPickState({
    super.key,
    required this.board,
    required this.name,
    required this.size,
    required this.gap,
    required this.style,
  });

  final ProjectBoard board;
  final String name;
  final double size;
  final double gap;
  final TextStyle style;

  @override
  Widget build(BuildContext context) {
    final state = board.state(name);
    final kind = state == null ? StateGroup.other : planningStateKind(state, planningReviewStates(board.snapshot));
    return Row(
      spacing: gap,
      children: [
        // The state's name beside it says what the icon would.
        ExcludeSemantics(child: StateGroupIcon(kind, size: size)),
        Flexible(
          child: Text(name, style: style.copyWith(color: planningStateColor(kind, Theme.of(context).colorScheme))),
        ),
      ],
    );
  }
}

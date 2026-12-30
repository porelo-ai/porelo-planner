/// The yellow box of one kind of a draft's open checks.
library;

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDraftCheck, PlanDraftSettle;

import '../../shared/reading.dart';
import '../../shared/ui/style.dart';
import '../plan_checks.dart';
import '../plan_draft.dart';

/// The name of [check] in the keys of what the page shows of it.
String planCheckKey(PlanDraftCheck check) => [check.issue, check.kind, ?check.names].join(' ');

/// The look of a button of a draft's page, [quiet] for one without a frame.
ButtonStyle planDraftButton(ThemeData theme, {bool quiet = false}) => ButtonStyle(
  minimumSize: const WidgetStatePropertyAll(Size(0, 44)),
  padding: WidgetStatePropertyAll(EdgeInsets.symmetric(horizontal: quiet ? 12 : 20)),
  tapTargetSize: MaterialTapTargetSize.shrinkWrap,
  textStyle: WidgetStatePropertyAll(theme.textTheme.labelLarge?.copyWith(fontSize: 15)),
);

/// [planDraftButton] with the frame of an outlined button in the theme's own color.
ButtonStyle planDraftOutlined(ThemeData theme) => planDraftButton(theme).copyWith(
  side: WidgetStateProperty.resolveWith(
    (states) => BorderSide(
      color: states.contains(WidgetState.disabled) ? theme.colorScheme.outlineVariant : theme.colorScheme.primary,
    ),
  ),
);

/// The checks of [group] in one line with their number, and unfolded each issue with its own ways to settle it.
class PlanChecksBox extends StatelessWidget {
  /// The box of [group], folded or [open].
  const PlanChecksBox({
    super.key,
    required this.group,
    required this.open,
    required this.onFold,
    required this.titleOf,
    required this.onLeaveOut,
    required this.onTakeIn,
    this.onOpenAnalysis,
    this.narrow = false,
  });

  /// The checks of one kind.
  final PlanCheckGroup group;

  /// Whether its issues are shown.
  final bool open;

  /// Folds or unfolds it.
  final VoidCallback onFold;

  /// An issue's title, or null where the board names none.
  final String? Function(String issue) titleOf;

  /// Leaves the issues out of the draft; null while the draft takes no change.
  final void Function(Set<String> issues)? onLeaveOut;

  /// Takes the issue the check names in; null while the draft takes no change.
  final void Function(PlanDraftCheck check)? onTakeIn;

  /// Opens the analysis the check waits for; null for a check that waits for none.
  final VoidCallback? onOpenAnalysis;

  /// Whether the buttons stand below the words instead of beside them.
  final bool narrow;

  /// The box's yellow, which the window's light theme has no color for; the dark one follows the window.
  static Color _yellow(ColorScheme scheme) =>
      scheme.brightness == Brightness.light ? const Color(0xFFFDEBC8) : scheme.tertiaryContainer;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final text = theme.textTheme.bodyMedium?.copyWith(fontSize: 15, height: 1.4, color: theme.colorScheme.onSurface);
    final button = _button(theme);
    final head = group.ofIssues ? _fold(text) : _words(text);
    final rows = [
      if (group.ofIssues && open)
        for (final MapEntry(key: issue, value: checks) in group.issues.entries) _issue(theme, text, issue, checks),
    ];
    return Material(
      key: Key('plan-draft-checks ${group.kind}'),
      color: _yellow(theme.colorScheme),
      borderRadius: BorderRadius.circular(10),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
        child: narrow
            ? Column(crossAxisAlignment: CrossAxisAlignment.start, children: [head, ?button, ...rows])
            : Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                spacing: Space.normal,
                children: [
                  Expanded(
                    child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [head, ...rows]),
                  ),
                  ?button,
                ],
              ),
      ),
    );
  }

  /// The one button of the whole kind, where it has one.
  Widget? _button(ThemeData theme) {
    if (onOpenAnalysis case final open?) {
      return OutlinedButton(
        key: const Key('plan-draft-open-analysis'),
        style: planDraftOutlined(theme),
        onPressed: open,
        child: const Text('Open analysis'),
      );
    }
    if (!group.ofIssues || !group.leavesOut) return null;
    final count = group.issues.length;
    return OutlinedButton(
      key: Key('plan-draft-leave-all ${group.kind}'),
      style: planDraftOutlined(theme),
      onPressed: switch (onLeaveOut) {
        final leave? => () => leave(group.issues.keys.toSet()),
        null => null,
      },
      child: Text(count == 1 ? 'Leave out' : 'Leave out all $count'),
    );
  }

  /// A check of the board or of the whole draft: its words alone.
  Widget _words(TextStyle? text) => ConstrainedBox(
    key: Key('plan-draft-check ${planCheckKey(group.first)}'),
    constraints: const BoxConstraints(minHeight: 44),
    child: Align(
      alignment: Alignment.centerLeft,
      heightFactor: 1,
      child: Text(group.words, style: text?.copyWith(fontWeight: FontWeight.w500)),
    ),
  );

  Widget _fold(TextStyle? text) => Semantics(
    button: true,
    expanded: open,
    child: InkWell(
      key: Key('plan-draft-checks-fold ${group.kind}'),
      onTap: onFold,
      borderRadius: BorderRadius.circular(PlanningStyle.radiusSmall),
      child: ConstrainedBox(
        constraints: const BoxConstraints(minHeight: 44),
        child: Row(
          children: [
            SizedBox(
              width: 16,
              height: 10,
              child: CustomPaint(
                painter: _Triangle(open: open, color: text?.color ?? Colors.black),
              ),
            ),
            Expanded(
              child: Text(group.words, style: text?.copyWith(fontWeight: FontWeight.w500)),
            ),
          ],
        ),
      ),
    ),
  );

  Widget _issue(ThemeData theme, TextStyle? text, String issue, List<PlanDraftCheck> checks) {
    final title = titleOf(issue);
    final about = group.about(issue);
    final words = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        if (title != null) Text(planningShown(title, multiline: false), style: text),
        Text(
          planningShown(about, multiline: false),
          style: text?.copyWith(fontSize: 13, color: theme.colorScheme.onSurfaceVariant),
        ),
      ],
    );
    final leaves = checks.where((check) => check.ways.contains(PlanDraftSettle.leaveOut)).firstOrNull;
    final buttons = [
      for (final check in checks)
        if (check.ways.contains(PlanDraftSettle.takeIn))
          TextButton(
            key: Key('plan-draft-settle ${planCheckKey(check)} ${PlanDraftSettle.takeIn}'),
            style: planDraftButton(theme, quiet: true),
            onPressed: switch (onTakeIn) {
              final take? => () => take(check),
              null => null,
            },
            child: Text('Take in ${check.names ?? 'the issue it names'}'),
          ),
      if (leaves != null)
        TextButton(
          key: Key('plan-draft-settle ${planCheckKey(leaves)} ${PlanDraftSettle.leaveOut}'),
          style: planDraftButton(theme, quiet: true),
          onPressed: switch (onLeaveOut) {
            final leave? => () => leave({issue}),
            null => null,
          },
          child: const Text('Leave out'),
        ),
    ];
    return ConstrainedBox(
      key: Key('plan-draft-check ${planCheckKey(checks.first)}'),
      constraints: const BoxConstraints(minHeight: 44),
      child: narrow
          ? Padding(
              padding: const EdgeInsets.only(top: Space.small),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  words,
                  Wrap(children: buttons),
                ],
              ),
            )
          : LayoutBuilder(
              builder: (context, box) => Row(
                spacing: Space.normal,
                children: [
                  Expanded(child: words),
                  // Many blockers wrap instead of pushing the title away.
                  ConstrainedBox(
                    constraints: BoxConstraints(maxWidth: box.maxWidth / 2),
                    child: Wrap(alignment: WrapAlignment.end, children: buttons),
                  ),
                ],
              ),
            ),
    );
  }
}

/// The mark of a line that folds: down while [open], else to the right.
class _Triangle extends CustomPainter {
  const _Triangle({required this.open, required this.color});

  final bool open;
  final Color color;

  @override
  void paint(Canvas canvas, Size size) => canvas.drawPath(
    open
        ? (Path()
            ..moveTo(0, 1)
            ..lineTo(10, 1)
            ..lineTo(5, 9)
            ..close())
        : (Path()
            ..moveTo(1, 0)
            ..lineTo(9, 5)
            ..lineTo(1, 10)
            ..close()),
    Paint()..color = color,
  );

  @override
  bool shouldRepaint(_Triangle old) => old.open != open || old.color != color;
}

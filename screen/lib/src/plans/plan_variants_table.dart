/// The ends of a plan's stories side by side: as the plan runs, and as each of its variants was kept.
library;

import 'dart:math' show max;

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanPreview, PlanVariant, PlanVariantEnd;

import '../shared/reading.dart';
import '../shared/ui/style.dart';
import 'plan_read.dart';

/// One story's end in one column.
class _End {
  const _End(this.byEstimates, this.atP80);

  /// The end of [estimates] and [late] as an answer names them.
  _End.of(String estimates, String? late) : this(DateTime.parse(estimates), late == null ? null : DateTime.parse(late));

  /// Null where the story has no estimate to forecast from.
  final DateTime? byEstimates;

  /// Null where it is not measured.
  final DateTime? atP80;
}

/// One story's row: its name and, in the plan as it runs, its end.
typedef _Story = ({String id, String name, _End? end});

/// The table of a plan and its variants, one row for each story and one column for each variant; [narrow], the plan
/// and each variant stand one below the other with their stories. The variant opened shows each kept end beside the one
/// its inputs give now.
class PlanVariantsTable extends StatefulWidget {
  /// Takes the plan read, its variants and the one opened with what it gives [now], or that it [nowFailed].
  const PlanVariantsTable({
    required this.plan,
    required this.variants,
    required this.opened,
    required this.now,
    required this.nowFailed,
    required this.narrow,
    required this.onOpen,
    required this.onTake,
    required this.onRemove,
    super.key,
  });

  /// The plan as it runs.
  final PlanRead plan;

  /// Its variants, in the order shown.
  final List<PlanVariant> variants;

  /// The name of the variant opened; null for none.
  final String? opened;

  /// What the opened variant's inputs give now; null while it is asked and where it is not known.
  final PlanPreview? now;

  /// Whether [now] was asked for and is not known.
  final bool nowFailed;

  /// Whether the variants stand one below the other.
  final bool narrow;

  /// Opens a variant by its name, or closes the one open.
  final void Function(String name) onOpen;

  /// Takes a variant over, and removes one; null while a change is on its way.
  final void Function(PlanVariant variant)? onTake, onRemove;

  @override
  State<PlanVariantsTable> createState() => _PlanVariantsTableState();
}

class _PlanVariantsTableState extends State<PlanVariantsTable> {
  static const double _storyWidth = 260;
  static const double _columnWidth = 190;

  final _across = ScrollController();

  @override
  void dispose() {
    _across.dispose();
    super.dispose();
  }

  /// The plan's stories in its order, then those only a variant still has.
  List<_Story> get _stories {
    final plan = widget.plan;
    final rows = <_Story>[
      for (final story in plan.stories)
        (
          id: story.story,
          name: planningShown([story.short, ?story.answer.title].join(' '), multiline: false),
          end: _End(
            story.end,
            story.answer.endWithEveryIssueAtP80 == null ? null : DateTime.parse(story.answer.endWithEveryIssueAtP80!),
          ),
        ),
    ];
    final known = {for (final row in rows) row.id};
    for (final variant in widget.variants) {
      for (final end in variant.ends) {
        final id = end.story ?? end.issue!;
        if (known.add(id)) rows.add((id: id, name: planningShown(id, multiline: false), end: null));
      }
    }
    return rows;
  }

  _End? _kept(PlanVariant variant, String story) {
    final end = variant.ends.where((each) => (each.story ?? each.issue) == story).firstOrNull;
    return end == null
        ? null
        : _forecast(
            _End.of(end.endByEstimates, end.endWithEveryIssueAtP80),
            estimated: _estimated(variant, story, end),
          );
  }

  /// Whether [story] had an estimate when [variant] was kept with its [end]. The planner answers the variant's own end
  /// for one that had none, and an issue without an estimate without minutes; the plan as it is now says only which
  /// issues are the story's, so for a story that left it the end alone tells.
  bool _estimated(PlanVariant variant, String story, PlanVariantEnd end) {
    final bound = variant.inputs.end;
    if (bound == null || !DateTime.parse(end.endByEstimates).isAtSameMomentAs(DateTime.parse(bound))) return true;
    final issues = {
      for (final placed in widget.plan.placements)
        if (placed.story == story) placed.answer.group.split(':').last,
    };
    return variant.estimates.any(
      (each) => issues.contains(each.issue) && (each.estimate != null || each.remaining != null),
    );
  }

  _End? _computed(String story) {
    final end = widget.now?.ends.where((each) => (each.story ?? each.issue) == story).firstOrNull;
    if (end == null) return null;
    // It is computed with the estimates the plan has, so a story the plan forecasts no end for has none here either.
    final estimated = widget.plan.stories.any((each) => each.story == story && each.end != null);
    return _forecast(_End.of(end.endByEstimates, end.endWithEveryIssueAtP80), estimated: estimated);
  }

  /// [end], without a forecast where the story has no estimate.
  static _End _forecast(_End end, {required bool estimated}) => estimated ? end : _End(null, end.atP80);

  @override
  Widget build(BuildContext context) => widget.narrow ? _below(context) : _beside(context);

  Widget _beside(BuildContext context) {
    final theme = Theme.of(context);
    final stories = _stories;
    // The columns stand side by side, so each row's height is known before they are laid out: as high as its story's
    // whole name or an end's two lines, and the heads as high as the tallest one.
    const across = Space.small * 2;
    const within = Space.tight * 2 + 1;
    final muted = _height(context, 'P', _muted(theme));
    final ends = _height(context, 'P', theme.textTheme.bodyMedium) + muted;
    double rowHeight(_Story story) =>
        within + max(ends, _height(context, story.name, theme.textTheme.bodyMedium, _storyWidth - across));
    double headOf(PlanVariant variant) {
      final opened = variant.name == widget.opened;
      final width = (opened ? _columnWidth * 2 : _columnWidth) - across - PlanningStyle.rowIcon;
      final name = _height(context, planningShown(variant.name, multiline: false), theme.textTheme.titleSmall, width);
      return max(name, PlanningStyle.rowIcon) + muted + _buttons(context) + (opened ? muted : 0);
    }

    final headHeight =
        within +
        [
          _height(context, _legendWords, _muted(theme), _storyWidth - across),
          for (final variant in widget.variants) headOf(variant),
        ].reduce(max);
    final line = BorderSide(color: theme.colorScheme.outlineVariant);
    Widget cell(Widget child, {required double height, bool head = false, Color? color}) => Container(
      height: height,
      padding: const EdgeInsets.symmetric(horizontal: Space.small, vertical: Space.tight),
      alignment: head ? AlignmentDirectional.topStart : AlignmentDirectional.centerStart,
      decoration: BoxDecoration(
        color: color,
        border: Border(bottom: line),
      ),
      child: child,
    );
    Widget column(double width, Widget head, Widget Function(_Story story) ends, {Color? color}) => SizedBox(
      width: width,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          cell(head, height: headHeight, head: true, color: color),
          for (final story in stories) cell(ends(story), height: rowHeight(story), color: color),
        ],
      ),
    );
    return Row(
      key: const Key('plan-variants-table'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        // The stories stay in view while the variants are scrolled across.
        column(_storyWidth, _legend(theme), (story) => _name(theme, story)),
        Expanded(
          child: Scrollbar(
            controller: _across,
            thumbVisibility: true,
            child: SingleChildScrollView(
              controller: _across,
              scrollDirection: Axis.horizontal,
              padding: const EdgeInsets.only(bottom: Space.normal),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  column(_columnWidth, _planHead(theme), (story) => _end(theme, story.end, none: 'no longer in it')),
                  for (final variant in widget.variants)
                    column(
                      variant.name == widget.opened ? _columnWidth * 2 : _columnWidth,
                      _head(theme, variant),
                      (story) => _ends(theme, variant, story),
                      color: variant.name == widget.opened ? theme.colorScheme.surfaceContainerHigh : null,
                    ),
                ],
              ),
            ),
          ),
        ),
      ],
    );
  }

  Widget _below(BuildContext context) {
    final theme = Theme.of(context);
    final stories = _stories;
    Widget block(Widget head, Widget Function(_Story story) ends, {Color? color}) => Card.outlined(
      color: color,
      margin: const EdgeInsets.only(bottom: Space.normal),
      child: Padding(
        padding: const EdgeInsets.all(Space.normal),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            head,
            for (final story in stories) ...[const Divider(), _name(theme, story), ends(story)],
          ],
        ),
      ),
    );
    return Column(
      key: const Key('plan-variants-list'),
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Padding(
          padding: const EdgeInsets.only(bottom: Space.small),
          child: _legend(theme),
        ),
        block(_planHead(theme), (story) => _end(theme, story.end, none: 'no longer in it')),
        for (final variant in widget.variants)
          block(
            _head(theme, variant),
            (story) => _ends(theme, variant, story),
            color: variant.name == widget.opened ? theme.colorScheme.surfaceContainerHigh : null,
          ),
      ],
    );
  }

  TextStyle? _muted(ThemeData theme) => theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);

  /// The height [words] take in [style], broken into lines of [width], as a [Text] here draws them.
  static double _height(BuildContext context, String words, TextStyle? style, [double width = double.infinity]) {
    var drawn = DefaultTextStyle.of(context).style.merge(style);
    if (MediaQuery.boldTextOf(context)) drawn = drawn.merge(const TextStyle(fontWeight: FontWeight.bold));
    final painter = TextPainter(
      text: TextSpan(text: words, style: drawn),
      textDirection: Directionality.of(context),
      textScaler: MediaQuery.textScalerOf(context),
    )..layout(maxWidth: width);
    final height = painter.height.ceilToDouble();
    painter.dispose();
    return height;
  }

  /// The height of a variant's buttons: one line of their words.
  static double _buttons(BuildContext context) => _height(context, 'P', Theme.of(context).textTheme.labelLarge);

  static const _legendWords =
      "Each story's end by the estimates, and below it the end with every issue at P80"; // not-a-citation

  Widget _legend(ThemeData theme) => Text(_legendWords, style: _muted(theme));

  Widget _name(ThemeData theme, _Story story) =>
      Text(story.name, key: Key('plan-variants-story ${story.id}'), style: theme.textTheme.bodyMedium);

  Widget _planHead(ThemeData theme) => Text('The plan as it runs', style: theme.textTheme.titleSmall);

  /// The variant's name, which opens it, when it was kept, what an open one's two ends are, and its two buttons.
  Widget _head(ThemeData theme, PlanVariant variant) {
    final opened = variant.name == widget.opened;
    final name = planningShown(variant.name, multiline: false);
    final style = TextButton.styleFrom(
      visualDensity: VisualDensity.compact,
      padding: const EdgeInsetsDirectional.only(end: Space.normal),
      tapTargetSize: MaterialTapTargetSize.shrinkWrap,
      minimumSize: Size.zero,
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        InkWell(
          key: Key('plan-variants-open ${variant.name}'),
          onTap: () => widget.onOpen(variant.name),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(child: Text(name, style: theme.textTheme.titleSmall)),
              Icon(opened ? Icons.unfold_less : Icons.unfold_more, size: PlanningStyle.rowIcon),
            ],
          ),
        ),
        Text(
          'kept ${planEndWords(variant.keptAt.toLocal())}',
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: _muted(theme),
        ),
        // The buttons keep to one line of the column, whatever the letters' size.
        SizedBox(
          height: _buttons(context),
          child: FittedBox(
            fit: BoxFit.scaleDown,
            alignment: AlignmentDirectional.centerStart,
            child: Row(
              children: [
                TextButton(
                  key: Key('plan-variants-take ${variant.name}'),
                  style: style,
                  onPressed: widget.onTake == null ? null : () => widget.onTake!(variant),
                  child: const Text('Take over'),
                ),
                TextButton(
                  key: Key('plan-variants-remove ${variant.name}'),
                  style: style,
                  onPressed: widget.onRemove == null ? null : () => widget.onRemove!(variant),
                  child: const Text('Remove'),
                ),
              ],
            ),
          ),
        ),
        if (opened)
          Row(
            children: [
              Expanded(
                child: Text('As kept', maxLines: 1, overflow: TextOverflow.ellipsis, style: _muted(theme)),
              ),
              Expanded(
                child: Text(
                  widget.nowFailed ? 'Not computed' : 'Computed now',
                  key: const Key('plan-variants-now'),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: widget.nowFailed ? _muted(theme)?.copyWith(color: theme.colorScheme.error) : _muted(theme),
                ),
              ),
            ],
          ),
      ],
    );
  }

  /// The story's kept end; in the variant opened, beside it the one computed now.
  Widget _ends(ThemeData theme, PlanVariant variant, _Story story) {
    final kept = KeyedSubtree(
      key: Key('plan-variants-kept ${variant.name} ${story.id}'),
      child: _end(theme, _kept(variant, story.id), none: 'not in it'),
    );
    if (variant.name != widget.opened) return kept;
    return Row(
      children: [
        Expanded(child: kept),
        Expanded(
          key: Key('plan-variants-computed ${variant.name} ${story.id}'),
          child: widget.now == null
              ? Text(widget.nowFailed ? '–' : '…', style: _muted(theme))
              : _end(theme, _computed(story.id), none: 'no longer in it'),
        ),
      ],
    );
  }

  Widget _end(ThemeData theme, _End? end, {required String none}) => end == null
      ? Text(none, maxLines: 1, overflow: TextOverflow.ellipsis, style: _muted(theme))
      : Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(
              switch (end.byEstimates) {
                final at? => planEndWords(at.toLocal()),
                null => 'no estimate',
              },
              maxLines: 1,
              style: theme.textTheme.bodyMedium,
            ),
            Text(
              switch (end.atP80) {
                final at? => 'P80 ${planEndWords(at.toLocal())}', // not-a-citation
                null => 'P80 not measured', // not-a-citation
              },
              maxLines: 1,
              style: _muted(theme),
            ),
          ],
        );
}

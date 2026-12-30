import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;

import '../planning_board.dart';
import '../story_issue_counts.dart';
import 'board_marks.dart';
import 'board_view_model.dart';
import 'label_symbols.dart';
import 'planning_state_kind.dart';
import '../../shared/ui/style.dart';

/// A card's open work counted from the issues it holds: its state bar, a badge per open state and what is left.
class CardOpenWork extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const CardOpenWork({required this.model, required this.story, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  /// The story the card shows.
  final Story story;

  /// The board shown.
  ProjectBoard get board => model.board;

  /// A card's open work counted from the issues it holds: its state bar, a badge per open state and what is left.
  @override
  Widget build(BuildContext context) {
    final open = model.filter.known ? model.filter.byWorkflow.countsOf(story) : null;
    final theme = Theme.of(context);
    if (open == null) {
      return _besideWords(
        context,
        Text('Open work not known now', key: Key('planning-card-open ${story.id}'), style: theme.textTheme.bodySmall),
      );
    }
    final colors = theme.colorScheme;
    final review = model.filter.byWorkflow.review;
    // Each kind with its issues and the states they stand in, in the design's order.
    final parts = <StateGroup, (int, List<String>)>{};
    void add(StateGroup kind, int issues, String state) {
      if (issues <= 0) return;
      final (count, states) = parts[kind] ?? (0, <String>[]);
      parts[kind] = (count + issues, [...states, state]);
    }

    for (final MapEntry(key: name, value: issues) in open.states.entries) {
      final state = board.state(name);
      add(state == null ? StateGroup.other : planningStateKind(state, review), issues, name);
    }
    add(StateGroup.blocked, open.blocked, 'Blocked');
    const order = [
      StateGroup.implementing,
      StateGroup.blocked,
      StateGroup.review,
      StateGroup.backlog,
      StateGroup.estimated,
      StateGroup.analysis,
      StateGroup.idea,
      StateGroup.other,
      StateGroup.done,
      StateGroup.rejected,
    ];
    final shown = [
      for (final kind in order)
        if (parts[kind] case final part?) (kind, part.$1, part.$2),
    ];
    String said((StateGroup, int, List<String>) part) => '${part.$2} ${part.$3.map(planningLine).join(', ')}';
    final sizes = planningSizes(open);
    final rest = open.left == 0
        ? ''
        : open.minutes == null
        ? 'time unknown'
        : '≈ ${planningMinutes(open.minutes)}${open.unestimated > 0 ? '+' : ''}';
    final counted = shown.any((part) => part.$1 != StateGroup.done && part.$1 != StateGroup.rejected);
    final left = Text(
      open.left == 0 ? 'Nothing left to build' : '${open.left} open${sizes.isEmpty ? '' : ' · $sizes'}',
      key: Key('planning-card-left ${story.id}'),
      style: theme.textTheme.bodySmall,
    );
    return Column(
      key: Key('planning-card-open ${story.id}'),
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: Space.small,
      children: [
        if (shown.isNotEmpty)
          Semantics(
            label: shown.map(said).join(', '),
            child: ClipRRect(
              borderRadius: BorderRadius.circular(Space.tight),
              child: SizedBox(
                height: Space.small,
                child: Row(
                  children: [
                    for (final part in shown)
                      Expanded(
                        flex: part.$2,
                        child: ColoredBox(color: planningStateColor(part.$1, colors)),
                      ),
                  ],
                ),
              ),
            ),
          ),
        _CardCounters(
          item: story.id,
          labels: story.labels,
          counters: [
            for (final part in shown)
              if (part.$1 != StateGroup.done && part.$1 != StateGroup.rejected)
                (kind: part.$1, count: part.$2, said: said(part)),
          ],
        ),
        Row(
          children: [
            Expanded(child: counted ? left : _besideWords(context, left)),
            Text(rest, key: Key('planning-card-time ${story.id}'), style: theme.textTheme.labelMedium),
          ],
        ),
      ],
    );
  }

  /// [words] of a card without a counter, with its labels at the right end, or below where the line has no room.
  Widget _besideWords(BuildContext context, Text words) => story.labels.isEmpty
      ? words
      : LayoutBuilder(
          builder: (context, constraints) {
            final symbols = LabelSymbols(context, story.id, story.labels);
            final painter = TextPainter(
              text: TextSpan(text: words.data, style: DefaultTextStyle.of(context).style.merge(words.style)),
              textDirection: Directionality.of(context),
              textScaler: MediaQuery.textScalerOf(context),
            )..layout();
            final (width, height) = (painter.width.ceilToDouble(), painter.height);
            painter.dispose();
            // The line stays as high as its words, so a card with labels is no higher than one without.
            final beside = constraints.maxWidth - width - Space.small;
            if (beside < symbols.least) {
              return Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                spacing: Space.tight,
                children: [
                  words,
                  Align(alignment: Alignment.centerRight, child: symbols.within(constraints.maxWidth)),
                ],
              );
            }
            return SizedBox(
              height: height,
              child: Stack(
                clipBehavior: Clip.none,
                children: [
                  Positioned.fill(right: null, child: words),
                  Positioned(
                    right: 0,
                    top: (height - LabelSymbols.side) / 2,
                    height: LabelSymbols.side,
                    child: symbols.within(beside),
                  ),
                ],
              ),
            );
          },
        );
}

/// A card's counters in lines as they fit, and its labels as symbols at the right end of the last one.
///
/// Where one symbol and the count of the rest do not fit there, the counters move closer together, no more than
/// needed; where that is not enough either, the symbols take one more line.
class _CardCounters extends StatelessWidget {
  const _CardCounters({required this.item, required this.labels, required this.counters});

  /// The id of the card's story.
  final String item;

  /// The story's labels.
  final List<String> labels;

  /// Each counter: the kind of its states, how many issues stand in them and its words.
  final List<({StateGroup kind, int count, String said})> counters;

  static const double _icon = 16;
  static const double _padding = Space.small - 2;

  /// The most that gives way of a counter's padding at each side, and of the space between two counters.
  static const double _paddingGives = 4;
  static const double _spaceGives = 2;

  @override
  Widget build(BuildContext context) => counters.isEmpty
      ? const SizedBox.shrink()
      : LayoutBuilder(
          builder: (context, constraints) {
            final room = constraints.maxWidth;
            final style = Theme.of(context).textTheme.labelSmall?.copyWith(fontWeight: FontWeight.w600);
            final painter = TextPainter(
              textDirection: Directionality.of(context),
              textScaler: MediaQuery.textScalerOf(context),
              maxLines: 1,
            );
            final words = [
              for (final counter in counters)
                (painter
                          ..text = TextSpan(text: '${counter.count}', style: style)
                          ..layout())
                        .width +
                    _icon +
                    Space.tight +
                    2,
            ];
            painter.dispose();
            // The counters' lines as they wrap when the share [closer] of their space gives way, and the last one's
            // width.
            (List<List<int>>, double) wrapped(double closer) {
              final space = Space.tight - _spaceGives * closer;
              final lines = <List<int>>[[]];
              var width = 0.0;
              for (final (index, inner) in words.indexed) {
                final badge = inner + 2 * (_padding - _paddingGives * closer);
                final after = lines.last.isEmpty ? badge : width + space + badge;
                if (lines.last.isNotEmpty && after > room) {
                  lines.add([index]);
                  width = badge;
                } else {
                  lines.last.add(index);
                  width = after;
                }
              }
              return (lines, width);
            }

            final symbols = labels.isEmpty ? null : LabelSymbols(context, item, labels);
            var closer = 0.0;
            var (lines, last) = wrapped(0);
            final most = lines.length;
            double beside() => room - last - (Space.tight - _spaceGives * closer);
            if (symbols != null) {
              // Half a pixel stays free, so no rounding pushes a counter over the edge.
              final lacks = symbols.least + 0.5 - beside();
              if (lacks > 0.5) {
                closer = math.min(1, lacks / (lines.last.length * (2 * _paddingGives + _spaceGives)));
                (lines, last) = wrapped(closer);
              }
            }
            final fits = symbols != null && beside() >= symbols.least && lines.length <= most;
            if (!fits) {
              closer = 0;
              (lines, last) = wrapped(0);
            }
            return Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              spacing: Space.tight,
              children: [
                for (final (index, line) in lines.indexed)
                  Row(
                    children: [
                      for (final (place, counter) in line.indexed)
                        Padding(
                          padding: EdgeInsetsDirectional.only(
                            start: place == 0 ? 0 : Space.tight - _spaceGives * closer,
                          ),
                          child: _badge(context, counters[counter], style, closer),
                        ),
                      if (fits && index == lines.length - 1) ...[const Spacer(), symbols.within(beside())],
                    ],
                  ),
                if (symbols != null && !fits) Align(alignment: Alignment.centerRight, child: symbols.within(room)),
              ],
            );
          },
        );

  Widget _badge(
    BuildContext context,
    ({StateGroup kind, int count, String said}) counter,
    TextStyle? style,
    double closer,
  ) {
    final color = planningStateColor(counter.kind, Theme.of(context).colorScheme);
    return Tooltip(
      message: counter.said,
      child: Container(
        key: Key('planning-card-badge $item ${counter.kind.name}'),
        padding: EdgeInsets.symmetric(horizontal: _padding - _paddingGives * closer, vertical: 2),
        decoration: BoxDecoration(
          border: Border.all(color: color.withValues(alpha: 0.4)),
          borderRadius: BorderRadius.circular(Space.normal),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          spacing: Space.tight,
          children: [
            StateGroupIcon(counter.kind, size: _icon),
            Text('${counter.count}', style: style?.copyWith(color: color)),
          ],
        ),
      ),
    );
  }
}

/// The sizes of what is left to build, smallest first, such as "2 S · 1 M · 3 unsized";
/// empty when nothing is left.
String planningSizes(StoryIssueCounts open) => [
  for (final entry in open.sizes.entries)
    if (entry.value > 0) '${entry.value} ${entry.key}',
  if (open.unsized > 0) '${open.unsized} unsized',
].join(' · ');

/// Minutes as hours and minutes, such as "3 h 05" or "40 min"; null reads as unknown, never as no time.
String planningMinutes(double? minutes) {
  if (minutes == null) return 'unknown';
  final whole = minutes.ceil();
  if (whole < 60) return '$whole min';
  return '${whole ~/ 60} h ${(whole % 60).toString().padLeft(2, '0')}';
}

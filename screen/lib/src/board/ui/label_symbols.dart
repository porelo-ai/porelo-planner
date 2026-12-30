import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../shared/ui/style.dart';
import 'board_marks.dart';

/// How one of the planner's labels shows on a card: its symbol and the tone of the square behind it, a hue and how
/// strong it is, in the label's own color.
typedef LabelSymbol = ({IconData icon, double hue, double strength});

/// The symbol of each label the planner sets, in the order a card shows them: the platforms first, then `security`,
/// then the others in the planner's order.
const Map<String, LabelSymbol> planningLabelSymbols = {
  'windows': (icon: Icons.window, hue: 184, strength: 0.3),
  'macos': (icon: Icons.apple, hue: 184, strength: 0.3),
  'security': (icon: Icons.shield_outlined, hue: 359, strength: 1),
  'documentation': (icon: Icons.menu_book_outlined, hue: 205, strength: 1),
  'tests': (icon: Icons.science_outlined, hue: 48, strength: 1),
  'build': (icon: Icons.inventory_2_outlined, hue: 257, strength: 1),
  'dependencies': (icon: Icons.account_tree_outlined, hue: 212, strength: 1),
  'performance': (icon: Icons.speed, hue: 257, strength: 1),
  'usability': (icon: Icons.touch_app_outlined, hue: 128, strength: 0.33),
};

/// [labels] as a card shows them, each once: the planner's in the order of [planningLabelSymbols], then a person's own
/// in the order given.
List<String> planningLabelOrder(List<String> labels) {
  final given = labels.toSet();
  return [
    for (final name in planningLabelSymbols.keys)
      if (given.contains(name)) name,
    for (final label in given)
      if (!planningLabelSymbols.containsKey(label)) label,
  ];
}

/// The names of a card's labels on one line, such as "Labels: macos, security, build"; null when it carries none.
String? planningLabelNames(List<String> labels) => labels.isEmpty
    ? null
    : 'Labels: ${[for (final label in planningLabelOrder(labels)) planningLine(label)].join(', ')}';

/// The labels of one card as symbols on one line, and how much room they take, measured before layout.
class LabelSymbols {
  /// Measures the symbols of [labels], a card's in any order, for the texts of [context].
  LabelSymbols(this.context, this.item, List<String> labels) : names = planningLabelOrder(labels) {
    final painter = TextPainter(
      textDirection: Directionality.of(context),
      textScaler: MediaQuery.textScalerOf(context),
      maxLines: 1,
    );
    _counts = [
      for (var rest = 0; rest <= names.length; rest++)
        math.max(
          side,
          (painter
                    ..text = TextSpan(text: '+$rest', style: _countStyle(context))
                    ..layout())
                  .width
                  .ceilToDouble() +
              8,
        ),
    ];
    painter.dispose();
  }

  /// The side of one symbol's square.
  static const double side = 18;

  /// Where the symbols stand.
  final BuildContext context;

  /// The id of the card's story.
  final String item;

  /// The labels in the order shown.
  final List<String> names;

  late final List<double> _counts;

  static TextStyle? _countStyle(BuildContext context) =>
      Theme.of(context).textTheme.labelSmall?.copyWith(color: Theme.of(context).colorScheme.onSurface);

  /// The width of the first [shown] symbols and, where some are left, their count.
  double _width(int shown) {
    final rest = names.length - shown;
    return shown * side + (shown - 1) * Space.tight + (rest == 0 ? 0 : Space.tight + _counts[rest]);
  }

  /// The least room they need: one symbol, and the count of the rest where there is one.
  double get least => names.isEmpty ? 0 : math.min(_width(1), _width(names.length));

  /// The symbols that fit into [room], at least one, and the count of the rest.
  ///
  /// A screen reader hears them as one node naming every label, and they are one stop of the keyboard, where Enter
  /// or the space bar shows all names.
  Widget within(double room) {
    var shown = names.length;
    while (shown > 1 && _width(shown) > room) {
      shown--;
    }
    return _LabelSymbolsLine(item: item, names: names, shown: shown, count: _counts[names.length - shown]);
  }
}

class _LabelSymbolsLine extends StatefulWidget {
  const _LabelSymbolsLine({required this.item, required this.names, required this.shown, required this.count});

  final String item;
  final List<String> names;

  /// How many symbols stand there.
  final int shown;

  /// The width of the count.
  final double count;

  @override
  State<_LabelSymbolsLine> createState() => _LabelSymbolsLineState();
}

class _LabelSymbolsLineState extends State<_LabelSymbolsLine> {
  final _tooltip = GlobalKey<TooltipState>();
  bool _focused = false;
  bool _marked = false;

  void _show() => _tooltip.currentState?.ensureTooltipVisible();

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    String named(Iterable<String> labels) => [for (final label in labels) planningLine(label)].join('\n');
    final rest = widget.names.skip(widget.shown);
    return Tooltip(
      key: _tooltip,
      message: named(widget.names),
      excludeFromSemantics: true,
      child: Semantics(
        key: Key('planning-symbols ${widget.item}'),
        container: true,
        focusable: true,
        focused: _focused,
        label: planningLabelNames(widget.names),
        onTap: _show,
        child: ExcludeSemantics(
          child: FocusableActionDetector(
            onFocusChange: (on) => setState(() => _focused = on),
            onShowFocusHighlight: (on) => setState(() => _marked = on),
            shortcuts: const {
              SingleActivator(LogicalKeyboardKey.enter): ActivateIntent(),
              SingleActivator(LogicalKeyboardKey.space): ActivateIntent(),
            },
            actions: {ActivateIntent: CallbackAction<ActivateIntent>(onInvoke: (_) => _show())},
            child: DecoratedBox(
              position: DecorationPosition.foreground,
              decoration: BoxDecoration(
                borderRadius: BorderRadius.circular(Space.tight),
                border: _marked ? Border.all(color: scheme.primary, width: 2) : null,
              ),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                spacing: Space.tight,
                children: [
                  for (final label in widget.names.take(widget.shown))
                    Tooltip(message: named([label]), child: _symbol(context, label)),
                  if (rest.isNotEmpty)
                    Tooltip(
                      message: named(rest),
                      child: Container(
                        key: Key('planning-symbols-more ${widget.item}'),
                        width: widget.count,
                        height: LabelSymbols.side,
                        alignment: Alignment.center,
                        decoration: BoxDecoration(
                          color: scheme.surface,
                          border: Border.all(color: scheme.outlineVariant),
                          borderRadius: BorderRadius.circular(Space.tight),
                        ),
                        child: Text(
                          '+${rest.length}',
                          maxLines: 1,
                          softWrap: false,
                          style: LabelSymbols._countStyle(context)?.copyWith(height: 1),
                        ),
                      ),
                    ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  /// One label's square: its symbol dark on a pale tone, in the dark theme the other way round; a person's own label
  /// is a gray tag.
  Widget _symbol(BuildContext context, String label) {
    final scheme = Theme.of(context).colorScheme;
    final dark = scheme.brightness == Brightness.dark;
    final known = planningLabelSymbols[label];
    Color tone(double strength, double lightness) =>
        HSLColor.fromAHSL(1, known!.hue, math.min(known.strength, strength), lightness).toColor();
    return Container(
      key: Key('planning-symbol ${widget.item} $label'),
      width: LabelSymbols.side,
      height: LabelSymbols.side,
      alignment: Alignment.center,
      decoration: BoxDecoration(
        color: known == null ? scheme.surfaceContainerHighest : tone(dark ? 0.45 : 0.75, dark ? 0.24 : 0.87),
        borderRadius: BorderRadius.circular(Space.tight),
      ),
      child: Icon(
        known?.icon ?? Icons.sell_outlined,
        size: 13,
        color: known == null ? scheme.onSurfaceVariant : tone(0.8, dark ? 0.85 : 0.2),
      ),
    );
  }
}

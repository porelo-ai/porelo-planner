/// The example an empty draft shows in place of its picture.
library;

import 'package:material_ui/material_ui.dart';

/// A small fixed picture of what a plan looks like, marked as an example. No pointer reaches it, nothing in it takes
/// the focus, and a screen reader hears its sentence alone; a [narrow] one is that sentence without the picture.
class PlanExample extends StatelessWidget {
  /// The example, without its picture where [narrow].
  const PlanExample({super.key, this.narrow = false});

  /// Whether the page is too narrow for the picture.
  final bool narrow;

  /// Its height with the line above and the one below it, between which everything else stands.
  static const _height = 262.0;

  /// Where the time begins beside the lanes' names, and the width the picture is drawn for; the time alone stretches.
  static const _begin = 170.0;
  static const _drawn = 1216.0;

  static const _hours = [('Start', 170.0), ('+1 h', 410.0), ('+2 h', 650.0), ('+3 h', 890.0), ('+4 h', 1130.0)];

  /// Each bar's lane, left edge, width and words.
  static const _bars = [
    (0, 186.0, 246.0, 'First issue'),
    (0, 460.0, 186.0, 'Next issue'),
    (1, 460.0, 296.0, 'Waits for the first issue'),
    (1, 774.0, 176.0, 'Follow-up'),
    (2, 186.0, 166.0, 'Side by side'),
    (2, 370.0, 256.0, 'Another issue'),
    (3, 774.0, 326.0, 'Waits for both'),
  ];

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final text = theme.textTheme.bodyMedium?.copyWith(fontSize: 15, height: 1.4, color: scheme.onSurface);
    const sentence = 'This is how your plan will look. The real one appears with the first issue you add.';
    if (narrow) return Text(sentence, style: text);
    return IgnorePointer(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 12,
        children: [
          Row(
            spacing: 12,
            children: [
              ExcludeSemantics(
                child: Container(
                  padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
                  decoration: BoxDecoration(
                    color: scheme.surfaceContainerHighest,
                    borderRadius: BorderRadius.circular(14),
                  ),
                  child: Text('Example', style: text?.copyWith(fontWeight: FontWeight.w500)),
                ),
              ),
              Expanded(child: Text(sentence, style: text)),
            ],
          ),
          // The picture's bars keep their size, so its words do too; the sentence above grows with the person's text.
          ExcludeSemantics(
            child: MediaQuery.withNoTextScaling(
              child: LayoutBuilder(builder: (context, box) => _picture(scheme, text, box.maxWidth)),
            ),
          ),
        ],
      ),
    );
  }

  Widget _picture(ColorScheme scheme, TextStyle? text, double width) {
    double at(double x) => _begin + (x - _begin) * (width - _begin) / (_drawn - _begin);
    final small = text?.copyWith(fontSize: 13, color: scheme.onSurfaceVariant);
    return SizedBox(
      height: _height,
      child: CustomPaint(
        painter: _Lines(at: at, scheme: scheme, hours: [for (final (_, x) in _hours) at(x)]),
        child: Stack(
          children: [
            for (final (words, x) in _hours)
              // The last hour's words are left out where they would be cut.
              if (width - at(x) > 44)
                Positioned(
                  left: at(x) + 7,
                  top: 7,
                  child: Text(words, style: small, softWrap: false),
                ),
            for (final (lane, name) in const ['Agent A', 'Agent B', 'Agent C', 'Agent D'].indexed)
              Positioned(
                left: 0,
                top: 37 + 56.0 * lane,
                width: 158,
                height: 56,
                child: Align(
                  alignment: Alignment.centerLeft,
                  child: Text(name, style: text),
                ),
              ),
            for (final (lane, x, long, words) in _bars)
              Positioned(
                left: at(x),
                top: 47 + 56.0 * lane,
                width: at(x + long) - at(x),
                height: 36,
                child: Container(
                  alignment: Alignment.centerLeft,
                  padding: const EdgeInsets.symmetric(horizontal: 8),
                  decoration: BoxDecoration(color: scheme.outlineVariant, borderRadius: BorderRadius.circular(6)),
                  child: Text(words, style: small, maxLines: 1, overflow: TextOverflow.ellipsis),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

/// The example's hour lines, its frame above and below, and the arrows between its bars.
class _Lines extends CustomPainter {
  _Lines({required this.at, required this.scheme, required this.hours});

  final double Function(double x) at;
  final ColorScheme scheme;
  final List<double> hours;

  /// Each arrow: from the end of a bar, down where it turns, to the start of another.
  static const _arrows = [
    (432.0, 65.0, 439.0, 460.0, 121.0),
    (756.0, 121.0, 763.0, 774.0, 233.0),
    (626.0, 177.0, 633.0, 774.0, 233.0),
  ];

  @override
  void paint(Canvas canvas, Size size) {
    final frame = Paint()..color = scheme.outlineVariant;
    final hour = Paint()..color = scheme.outlineVariant.withValues(alpha: 0.6);
    for (final x in hours) {
      canvas.drawLine(Offset(x + 0.5, 0), Offset(x + 0.5, size.height), hour);
    }
    canvas
      ..drawLine(const Offset(0, 0.5), Offset(size.width, 0.5), frame)
      ..drawLine(Offset(0, size.height - 0.5), Offset(size.width, size.height - 0.5), frame);
    final arrow = Paint()
      ..color = scheme.outline
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.5;
    for (final (from, top, turn, to, bottom) in _arrows) {
      canvas.drawPath(
        Path()
          ..moveTo(at(from), top)
          ..lineTo(at(turn), top)
          ..lineTo(at(turn), bottom)
          ..lineTo(at(to), bottom)
          ..moveTo(at(to) - 5, bottom - 4)
          ..relativeLineTo(5, 4)
          ..relativeLineTo(-5, 4),
        arrow,
      );
    }
  }

  @override
  bool shouldRepaint(_Lines old) => old.scheme != scheme || old.hours.last != hours.last;
}

/// The one sign of a task that runs or ran with less protection than Porelo's own, and its words, for every place that
/// shows a task. Whether it does is Porelo's word alone; nothing of it is worked out here.
library;

import 'package:material_ui/material_ui.dart';

/// The sign, as the window draws it for its own tasks.
const IconData weakerProtectionSign = Icons.gpp_maybe_outlined;

/// The sign's color, the one of what waits in the window.
Color weakerProtectionInk(Brightness brightness) =>
    brightness == Brightness.dark ? const Color(0xFFFFB020) : const Color(0xFF8A5300);

/// The sign with its [words] small and muted beside it.
class WeakerProtectionLine extends StatelessWidget {
  const WeakerProtectionLine(this.words, {this.ink, this.style, super.key});

  /// What the window's shared words say of the task.
  final String words;

  /// The sign's color, for a page with colors of its own; the theme's where null.
  final Color? ink;

  /// The words' style, for a page with colors of its own; the theme's small muted one where null.
  final TextStyle? style;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.only(top: 4),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          ExcludeSemantics(
            child: Icon(weakerProtectionSign, size: 18, color: ink ?? weakerProtectionInk(theme.brightness)),
          ),
          const SizedBox(width: 8),
          Flexible(
            child: Text(
              words,
              style: style ?? theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant),
            ),
          ),
        ],
      ),
    );
  }
}

/// Where the sign of a chart's bar at [bar] stands: over its lower left corner, clear of its words and of the corner of
/// a late one.
Rect weakerProtectionSpot(Rect bar) => Rect.fromCircle(center: Offset(bar.left + 3, bar.bottom - 1), radius: 8);

/// Paints the sign at [spot] on a ground of its own, so it reads on every lane's color.
void paintWeakerProtection(Canvas canvas, Rect spot, ThemeData theme, {double alpha = 1}) {
  final ink = weakerProtectionInk(theme.brightness).withValues(alpha: alpha);
  canvas.drawCircle(spot.center, spot.width / 2, Paint()..color = theme.colorScheme.surface);
  final painter = TextPainter(
    text: TextSpan(
      text: String.fromCharCode(weakerProtectionSign.codePoint),
      style: TextStyle(
        fontFamily: weakerProtectionSign.fontFamily,
        package: weakerProtectionSign.fontPackage,
        fontSize: 15,
        height: 1,
        color: ink,
      ),
    ),
    textDirection: TextDirection.ltr,
  )..layout();
  painter.paint(canvas, spot.center - Offset(painter.width / 2, painter.height / 2));
  painter.dispose();
}

/// The sign as the chart's legend shows it.
class WeakerProtectionSwatch extends CustomPainter {
  WeakerProtectionSwatch(this.theme);

  final ThemeData theme;

  @override
  void paint(Canvas canvas, Size size) => paintWeakerProtection(canvas, Offset.zero & size, theme);

  @override
  bool shouldRepaint(WeakerProtectionSwatch old) => old.theme != theme;
}

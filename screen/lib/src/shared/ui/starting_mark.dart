import 'dart:math' as math;

import 'package:flutter/widgets.dart';

/// The still mark of something under way: three quarters of a ring. It never turns, since nothing here moves by a
/// clock.
class StartingMark extends StatelessWidget {
  /// Draws it [size] wide in [color].
  const StartingMark({required this.size, required this.color, super.key});

  /// Its width and height.
  final double size;

  /// Its color.
  final Color color;

  @override
  Widget build(BuildContext context) => CustomPaint(size: Size.square(size), painter: _Ring(color));
}

class _Ring extends CustomPainter {
  const _Ring(this.color);

  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    // Measured as the icons beside it: a ring of 8 and a line of 2 in a square of 24.
    final unit = size.width / 24;
    canvas.drawArc(
      Rect.fromCircle(center: size.center(Offset.zero), radius: 8 * unit),
      -math.pi / 2,
      math.pi * 3 / 2,
      false,
      Paint()
        ..color = color
        ..style = PaintingStyle.stroke
        ..strokeWidth = 2 * unit
        ..strokeCap = StrokeCap.round,
    );
  }

  @override
  bool shouldRepaint(_Ring old) => old.color != color;
}

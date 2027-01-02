/// The figures of the agents that stand by the person: the assistant with its headset, the deputy with its star.
library;

import 'dart:math' as math;

import 'package:material_ui/material_ui.dart';

/// A round head with big eyes and a smile above shoulders. It says nothing to a screen reader: words or a named button
/// stand beside it.
class AgentFigure extends StatelessWidget {
  /// The assistant, in one plain color where its button is [disabled].
  const AgentFigure.assistant({required this.size, this.disabled = false, super.key})
    : _star = null,
      _edge = null,
      awake = true;

  /// The deputy with a [star] and its [edge], its eyes closed and everything a gray outline where it is not [awake].
  const AgentFigure.deputy({
    required this.size,
    required this.awake,
    required Color this._star,
    required Color this._edge,
    super.key,
  }) : disabled = false;

  /// Its width and height.
  final double size;

  /// Whether the button it stands on takes no press.
  final bool disabled;

  /// Whether its eyes are open.
  final bool awake;

  final Color? _star;
  final Color? _edge;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final light = scheme.brightness == Brightness.light;
    // Blended first: the disabled color lets what lies below it through, so overlapping parts would show.
    final plain = disabled ? Color.alphaBlend(theme.disabledColor, scheme.surface) : null;
    return ExcludeSemantics(
      child: CustomPaint(
        size: Size.square(size),
        painter: _FigurePainter(
          main: plain ?? scheme.primary,
          gear: plain ?? scheme.secondary,
          ground: scheme.surface,
          white: disabled ? scheme.surface : Colors.white,
          pupil: plain ?? (light ? scheme.onPrimaryContainer : scheme.onPrimary),
          mouth: disabled ? scheme.surface : scheme.onPrimary,
          outline: scheme.outline,
          star: _star,
          edge: _edge,
          awake: awake,
        ),
      ),
    );
  }
}

/// Draws a figure on a grid of 24 by 24.
class _FigurePainter extends CustomPainter {
  const _FigurePainter({
    required this.main,
    required this.gear,
    required this.ground,
    required this.white,
    required this.pupil,
    required this.mouth,
    required this.outline,
    required this.star,
    required this.edge,
    required this.awake,
  });

  final Color main;
  final Color gear;
  final Color ground;
  final Color white;
  final Color pupil;
  final Color mouth;
  final Color outline;

  /// The deputy's star and its edge; null for the assistant.
  final Color? star;
  final Color? edge;
  final bool awake;

  static const _head = Offset(12, 8);

  static final _shoulders = Path()
    ..moveTo(1.8, 23)
    ..cubicTo(1.8, 17.2, 5.4, 14.2, 12, 14.2)
    ..cubicTo(18.6, 14.2, 22.2, 17.2, 22.2, 23)
    ..close();

  static final _smile = Path()
    ..moveTo(10.3, 10.9)
    ..quadraticBezierTo(12, 12.7, 13.7, 10.9);

  static final _band = Path()
    ..moveTo(4.3, 7.6)
    ..arcToPoint(const Offset(19.7, 7.6), radius: const Radius.elliptical(7.75, 7.4));

  static final _arm = Path()
    ..moveTo(19.6, 11)
    ..quadraticBezierTo(19.3, 14.2, 15, 13.9);

  static Paint _fill(Color color) => Paint()..color = color;

  static Paint _line(Color color, double width, {StrokeCap cap = StrokeCap.butt}) => Paint()
    ..color = color
    ..style = PaintingStyle.stroke
    ..strokeWidth = width
    ..strokeJoin = StrokeJoin.round
    ..strokeCap = cap;

  static RRect _pad(double left, double top, double width, double height, double radius) =>
      RRect.fromRectAndRadius(Rect.fromLTWH(left, top, width, height), Radius.circular(radius));

  @override
  void paint(Canvas canvas, Size size) {
    canvas
      ..save()
      ..scale(size.width / 24, size.height / 24);
    final gold = star;
    if (!awake) {
      _asleep(canvas);
    } else if (gold == null) {
      _figure(canvas, 7.2);
      _headset(canvas);
    } else {
      _figure(canvas, 7.7);
      _badge(canvas, const Offset(12, 18.5), 4.2, gold, edge!, 0.9);
    }
    canvas.restore();
  }

  /// The awake figure, its head parted from the shoulders by a ring of the ground with the radius [gap].
  void _figure(Canvas canvas, double gap) {
    canvas
      ..drawPath(_shoulders, _fill(main))
      ..drawCircle(_head, gap, _fill(ground))
      ..drawCircle(_head, 6.7, _fill(main));
    for (final x in [9.3, 14.7]) {
      canvas
        ..drawCircle(Offset(x, 7.5), 2.35, _fill(white))
        ..drawCircle(Offset(x, 7.5), 2.35, _line(main, 0.5))
        ..drawCircle(Offset(x, 7.5), 1.36, _fill(pupil))
        ..drawCircle(Offset(x - 0.47, 6.91), 0.47, _fill(white));
    }
    canvas.drawPath(_smile, _line(mouth, 1.1, cap: StrokeCap.round));
  }

  void _headset(Canvas canvas) => canvas
    ..drawPath(_band, _line(gear, 1.9, cap: StrokeCap.round))
    ..drawRRect(_pad(2.6, 5.6, 3.3, 6, 1.6), _fill(gear))
    ..drawRRect(_pad(18.1, 5.6, 3.3, 6, 1.6), _fill(gear))
    ..drawPath(_arm, _line(gear, 1.3))
    ..drawRRect(_pad(12.6, 12.7, 3.3, 2.4, 1.2), _fill(gear));

  void _asleep(Canvas canvas) {
    final line = _line(outline, 1.5);
    canvas
      ..drawPath(_shoulders, _fill(ground))
      ..drawPath(_shoulders, line)
      ..drawCircle(_head, 7.2, _fill(ground))
      ..drawCircle(_head, 6.1, line);
    for (final x in [9.4, 14.6]) {
      final lid = Path()
        ..moveTo(x - 1.6, 7.6)
        ..quadraticBezierTo(x, 9.3, x + 1.6, 7.6);
      canvas.drawPath(lid, _line(outline, 1.4, cap: StrokeCap.round));
    }
    _badge(canvas, const Offset(12, 18.4), 3.7, ground, outline, 1.1);
  }

  /// A sheriff's star of the radius [reach] around [at], with a ball on each tip.
  static void _badge(Canvas canvas, Offset at, double reach, Color fill, Color edge, double width) {
    final points = [
      for (var i = 0; i < 10; i++)
        at + Offset.fromDirection(-math.pi / 2 + i * math.pi / 5, i.isEven ? reach : reach * 0.56),
    ];
    final shape = Path()..addPolygon(points, true);
    canvas
      ..drawPath(shape, _fill(fill))
      ..drawPath(shape, _line(edge, width));
    for (var i = 0; i < 5; i++) {
      final tip = at + Offset.fromDirection(-math.pi / 2 + i * 2 * math.pi / 5, reach * 1.06);
      canvas
        ..drawCircle(tip, reach * 0.2, _fill(fill))
        ..drawCircle(tip, reach * 0.2, _line(edge, width * 0.7));
    }
  }

  @override
  bool shouldRepaint(_FigurePainter old) =>
      old.main != main ||
      old.gear != gear ||
      old.ground != ground ||
      old.white != white ||
      old.pupil != pupil ||
      old.mouth != mouth ||
      old.outline != outline ||
      old.star != star ||
      old.edge != edge ||
      old.awake != awake;
}

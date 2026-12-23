/// What the plan's chart draws of the plan's deputy: when it ran and what it did.
library;

import 'package:flutter/material.dart';
import 'package:porelo_contracts_planner/planner.dart' show DeputyAnswerWord, PlanDeputy, PlanDeputyAct, ReportOutcome;

/// When a plan's deputy ran, and what it did.
class PlanDeputyRead {
  /// Reads [deputy]; a time in it that is none is a [FormatException].
  PlanDeputyRead(PlanDeputy deputy)
    : ran = [
        for (final run in deputy.ran)
          (DateTime.parse(run.since), run.until == null ? null : DateTime.parse(run.until!)),
      ],
      marks = [for (final act in deputy.acts) PlanDeputyMark(act)];

  /// Each time it ran: since when, and until when, null while it runs.
  final List<(DateTime, DateTime?)> ran;

  /// Its answers and reports, in their order.
  final List<PlanDeputyMark> marks;

  /// Every time the chart has to show.
  Iterable<DateTime> get times => [for (final (since, _) in ran) since, for (final mark in marks) mark.at];
}

/// One answer or report of a plan's deputy, at its time.
class PlanDeputyMark {
  PlanDeputyMark(PlanDeputyAct act)
    : at = DateTime.parse(act.at),
      issue = act.issue,
      report = act.answer == null,
      words = '${act.issue} ${_did(act)}';

  final DateTime at;
  final String issue;

  /// Whether it is a report, else an answer.
  final bool report;

  /// The issue and what the deputy did.
  final String words;

  static String _did(PlanDeputyAct act) => switch (act.answer) {
    DeputyAnswerWord.retryStart => 'started again',
    DeputyAnswerWord.offerRework => 'sent to rework',
    DeputyAnswerWord.returnToWorking => 'moved back',
    DeputyAnswerWord.leave => 'left to you',
    _? => 'answered',
    null => switch (act.outcome) {
      ReportOutcome.stopped => 'reported, its task stopped',
      ReportOutcome.personAsked => 'reported, left to you',
      _ => 'reported',
    },
  };
}

/// The color of the deputy's bars and of the edge of its marks.
const planDeputyInk = Color(0xFF546E7A);

/// Draws a mark of the deputy at [at]: a white dot for an answer, an orange diamond for a report.
void paintPlanDeputyMark(Canvas canvas, Offset at, {required bool report}) {
  final edge = Paint()
    ..color = planDeputyInk
    ..style = PaintingStyle.stroke
    ..strokeWidth = 1.5;
  if (!report) {
    canvas
      ..drawCircle(at, 5, Paint()..color = Colors.white)
      ..drawCircle(at, 5, edge);
    return;
  }
  final diamond = Path()
    ..moveTo(at.dx, at.dy - 7)
    ..lineTo(at.dx + 7, at.dy)
    ..lineTo(at.dx, at.dy + 7)
    ..lineTo(at.dx - 7, at.dy)
    ..close();
  canvas
    ..drawPath(diamond, Paint()..color = const Color(0xFFFFB74D))
    ..drawPath(diamond, edge);
}

/// The legend's picture of a mark.
class PlanDeputySwatch extends CustomPainter {
  const PlanDeputySwatch({required this.report});

  final bool report;

  @override
  void paint(Canvas canvas, Size size) => paintPlanDeputyMark(canvas, size.center(Offset.zero), report: report);

  @override
  bool shouldRepaint(PlanDeputySwatch old) => old.report != report;
}

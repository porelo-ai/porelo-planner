/// What the plan's chart draws of the plan's deputy: when it ran and what it did.
library;

import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart' show weakerProtectionWords;
import 'package:porelo_contracts_planner/planner.dart' show DeputyAnswerWord, PlanDeputy, PlanDeputyAct, ReportOutcome;

/// When a plan's deputy ran, and what it did.
class PlanDeputyRead {
  /// Reads [deputy]; a time in it that is none is a [FormatException].
  PlanDeputyRead(PlanDeputy deputy)
    : ran = [
        for (final run in deputy.ran)
          (
            DateTime.parse(run.since),
            run.until == null ? null : DateTime.parse(run.until!),
            weakerProtectionWords(weaker: run.weaker, runtime: run.runtime, lacks: run.lacks),
          ),
      ],
      marks = _marks(deputy.acts);

  /// Each time it ran: since when, until when, null while it runs, and what is to say of a weaker protection, null for
  /// none.
  final List<(DateTime, DateTime?, String?)> ran;

  /// Its answers and reports, in their order.
  final List<PlanDeputyMark> marks;

  /// A mark for each answer and one for each report, whose task may have had several issues: an act for each of them,
  /// one after the other with the same time, finding and outcome.
  static List<PlanDeputyMark> _marks(List<PlanDeputyAct> acts) {
    final marks = <List<PlanDeputyAct>>[];
    for (final act in acts) {
      final last = marks.lastOrNull?.first;
      final same =
          last != null &&
          act.answer == null &&
          last.answer == null &&
          last.at == act.at &&
          last.finding == act.finding &&
          last.outcome == act.outcome;
      same ? marks.last.add(act) : marks.add([act]);
    }
    return [for (final each in marks) PlanDeputyMark(each)];
  }

  /// Every time the chart has to show.
  Iterable<DateTime> get times => [for (final (since, _, _) in ran) since, for (final mark in marks) mark.at];
}

/// One answer or report of a plan's deputy, at its time.
class PlanDeputyMark {
  /// The mark of [acts], one for each issue: one for an answer, one or more for a report.
  PlanDeputyMark(List<PlanDeputyAct> acts)
    : at = DateTime.parse(acts.first.at),
      issue = acts.first.issue,
      report = acts.first.answer == null,
      words = '${acts.map((act) => act.issue).join(', ')} ${_did(acts.first)}';

  final DateTime at;

  /// The issue a press opens, the first.
  final String issue;

  /// Whether it is a report, else an answer.
  final bool report;

  /// Each issue and what the deputy did.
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

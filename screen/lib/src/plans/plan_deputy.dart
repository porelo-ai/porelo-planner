/// What the plan's chart draws of the plan's deputy: when it ran and what it did.
library;

import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart' show weakerProtectionWords;
import 'package:porelo_contracts_planner/planner.dart'
    show DeputyAnswerWord, PlanDeputy, PlanDeputyAct, PlanDeputyState, ReportOutcome;

import '../shared/ui/agent_figure.dart';

/// How a plan's deputy stands, when it was switched and ran, and what it did.
class PlanDeputyRead {
  /// Reads [deputy]; a time in it that is none is a [FormatException].
  PlanDeputyRead(PlanDeputy deputy)
    : standing = PlanDeputyStanding.of(deputy),
      why = deputy.why,
      switches = [for (final each in deputy.switches) (DateTime.parse(each.at), each.on)],
      ran = [
        for (final run in deputy.ran)
          (
            DateTime.parse(run.since),
            run.until == null ? null : DateTime.parse(run.until!),
            weakerProtectionWords(weaker: run.weaker, runtime: run.runtime, lacks: run.lacks),
          ),
      ],
      marks = _marks(deputy.acts);

  /// How it stands now.
  final PlanDeputyStanding standing;

  /// Why it does not run, in the planner's words; null where nothing keeps it from running.
  final String? why;

  /// Each time the person switched it: when, and whether on.
  final List<(DateTime, bool)> switches;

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
  Iterable<DateTime> get times => [
    for (final (at, _) in switches) at,
    for (final (since, _, _) in ran) since,
    for (final mark in marks) mark.at,
  ];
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

/// How a plan's deputy stands, as the person reads it.
enum PlanDeputyStanding {
  /// Switched off.
  off('off'),

  /// Switched off, with its task still there, which answers nothing any more.
  ending('off, its task is ending'),

  /// Switched on and about to run.
  starting('starting…'),

  /// Switched on and at work.
  running('running'),

  /// Switched on, but something keeps it from running.
  notRunning('not running');

  const PlanDeputyStanding(this.words);

  /// How [deputy] stands. A state this screen does not know reads as the person last switched it, and as not running
  /// where that was on, so nobody counts on a deputy that may not be there.
  factory PlanDeputyStanding.of(PlanDeputy deputy) => switch (deputy.state) {
    PlanDeputyState.starting => starting,
    PlanDeputyState.running => running,
    PlanDeputyState.notRunning => notRunning,
    PlanDeputyState.off => deputy.ran.lastOrNull?.until == null && deputy.ran.isNotEmpty ? ending : off,
    _ => deputy.switches.lastOrNull?.on ?? false ? notRunning : off,
  };

  /// The words beside the switch.
  final String words;

  /// Whether the person switched it on.
  bool get on => index >= starting.index;
}

/// The switch of a plan's deputy with what stands now, for the line above the chart.
class PlanDeputySwitch extends StatelessWidget {
  /// Shows [standing]; [onSwitch] takes the other value, null while one is under way.
  const PlanDeputySwitch({required this.standing, required this.onSwitch, this.words, super.key});

  final PlanDeputyStanding standing;
  final ValueChanged<bool>? onSwitch;

  /// The words beside the switch where they are not the standing's, as before a release; no figure stands there.
  final String? words;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return MergeSemantics(
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (words == null) ...[PlanDeputyFigure(standing: standing, size: 28), const SizedBox(width: 6)],
          SizedBox(
            height: 32,
            child: FittedBox(
              child: Switch(
                key: const Key('plan-deputy-switch'),
                value: standing.on,
                onChanged: onSwitch,
                materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
              ),
            ),
          ),
          const SizedBox(width: 8),
          Flexible(
            child: Text.rich(
              key: const Key('plan-deputy-standing'),
              TextSpan(
                children: [
                  const TextSpan(text: 'Deputy '),
                  TextSpan(
                    text: words ?? standing.words,
                    style: TextStyle(
                      color: standing == PlanDeputyStanding.notRunning
                          ? theme.colorScheme.error
                          : theme.colorScheme.onSurfaceVariant,
                    ),
                  ),
                ],
              ),
              style: theme.textTheme.labelLarge,
            ),
          ),
        ],
      ),
    );
  }
}

/// Draws the mark of a switch at [at], a line over the row's [height] with a flag: to the right and filled where the
/// deputy was switched on, to the left and empty where it was switched off.
void paintPlanDeputySwitched(Canvas canvas, Offset at, {required bool on, required double height}) {
  final top = at.dy - height / 2;
  final line = Paint()
    ..color = planDeputyInk
    ..style = PaintingStyle.stroke
    ..strokeWidth = 2;
  canvas.drawLine(Offset(at.dx, top), Offset(at.dx, top + height), line);
  final flag = Path()
    ..moveTo(at.dx, top)
    ..lineTo(at.dx + (on ? 11 : -11), top + 5.5)
    ..lineTo(at.dx, top + 11)
    ..close();
  // The edge is the other color, so the flag stands out on a bar of the deputy's own color.
  canvas
    ..drawPath(
      flag,
      Paint()
        ..color = Colors.white
        ..style = PaintingStyle.stroke
        ..strokeWidth = 3,
    )
    ..drawPath(flag, Paint()..color = on ? planDeputyInk : Colors.white)
    ..drawPath(flag, line..strokeWidth = 1.5);
}

/// The legend's picture of a switch.
class PlanDeputySwitchedSwatch extends CustomPainter {
  const PlanDeputySwitchedSwatch({required this.on});

  final bool on;

  @override
  void paint(Canvas canvas, Size size) =>
      paintPlanDeputySwitched(canvas, Offset(on ? 4 : size.width - 4, size.height / 2), on: on, height: size.height);

  @override
  bool shouldRepaint(PlanDeputySwitchedSwatch old) => old.on != on;
}

/// The color of the deputy's bars and of the edge of its marks.
const planDeputyInk = Color(0xFF546E7A);

/// The gold of the star the deputy's figure wears, and the star's edge on a light ground.
const planDeputyGold = Color(0xFFFFB020);
const planDeputyGoldEdge = Color(0xFF8A5300);

/// The deputy's figure: in color while it starts or runs, else a gray outline with closed eyes.
class PlanDeputyFigure extends StatelessWidget {
  /// The figure for [standing].
  const PlanDeputyFigure({required this.standing, required this.size, super.key});

  final PlanDeputyStanding standing;

  /// Its width and height.
  final double size;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return AgentFigure.deputy(
      size: size,
      awake: standing == PlanDeputyStanding.starting || standing == PlanDeputyStanding.running,
      star: planDeputyGold,
      edge: scheme.brightness == Brightness.light ? planDeputyGoldEdge : scheme.surface,
    );
  }
}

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

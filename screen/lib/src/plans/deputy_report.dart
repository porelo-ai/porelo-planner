import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show IssueReported, PlanWorkIssueReason, ReportFindingWord, ReportOutcome;

import '../shared/reading.dart';

/// The reason of an issue whose task its plan's deputy reported.
const planningReported = PlanWorkIssueReason.stoppedOnReport;

/// The report of a plan's deputy an issue asks the person for, in words.
@immutable
class DeputyReport {
  /// Takes what the planner told of the report; [plan] is the plan's name, null while the plans read do not name it, which shows its id,
  /// and [atWork] whether the reported task is at work.
  const DeputyReport(this.told, {this.plan, this.atWork = false});

  /// What the planner told.
  final IssueReported told;

  /// The plan's name, or null.
  final String? plan;

  /// Whether the task is at work.
  final bool atWork;

  /// Whether the report left the task at work, since the plan's stops of the hour were used up.
  bool get leftAtWork => told.outcome == ReportOutcome.personAsked;

  /// Whether the task the report left at work still is.
  bool get runsOn => leftAtWork && atWork;

  /// Why the issue asks.
  String get reason => switch ((leftAtWork, atWork)) {
    (false, _) => 'its task was stopped on a report of the deputy',
    (true, true) => 'the deputy reported its task, which still runs',
    (true, false) => 'the deputy reported its task',
  };

  /// What the deputy found, of which plan.
  String get finding =>
      planningShown('The deputy of plan “${plan ?? told.plan}” reported it: $_found.', multiline: false);

  String get _found => switch (told.finding) {
    ReportFindingWord.stalled => 'no sign of work for ${_count(told.measured, 'minute')}, ${_allowed(told.bound)}',
    ReportFindingWord.roundsExceeded => 'read in ${_count(told.measured, 'round')}, ${_allowed(told.bound)}',
    ReportFindingWord.ruleBroken => 'it broke the work rule “${told.rule ?? 'not reported'}”',
    final unknown => unknown,
  };

  static String _count(int? count, String unit) => '${count ?? '?'} $unit${count == 1 ? '' : 's'}';

  static String _allowed(int? bound) => '${bound ?? '?'} ${bound == 1 ? 'is' : 'are'} allowed';

  @override
  bool operator ==(Object other) =>
      other is DeputyReport && other.reason == reason && other.finding == finding && other.leftAtWork == leftAtWork;

  @override
  int get hashCode => Object.hash(reason, finding, leftAtWork);
}

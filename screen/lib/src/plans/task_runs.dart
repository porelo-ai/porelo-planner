import 'package:porelo_contracts_planner/planner.dart' show PlanWork;

import 'plan_keys.dart';
import 'planner_source.dart';

/// What the screen keeps of one source's story run: whether a stop cut it, and where its plan's keys are certified.
///
/// The planner starts and follows the run's tasks itself; the screen starts none and reports none.
class PlanningRun {
  PlanningRun._(this.source, this.project, this.story);

  static final _runs = Expando<Map<(String, String), PlanningRun>>();

  /// Returns the same state to forms, reads and stops for this origin.
  static PlanningRun on(PlannerSource source, String project, String story) =>
      (_runs[source] ??= {}).putIfAbsent((project, story), () => PlanningRun._(source, project, story));

  final PlannerSource source;
  final String project, story;

  /// Moves on with each stop, so an answer asked for before it is known to be older.
  int epoch = 0;

  /// Where the plans' keys are certified; none certifies while it is null.
  PlanKeys? keys;

  /// Marks a stop before it goes to the planner.
  void cancel() => epoch++;

  /// Takes a read of the run: its plan's keys are told of its run, and a recorded stop moves the epoch on.
  void observe(PlanWork? work) {
    keys?.workSeen(source, project, story, work?.run);
    if (work?.issues.any((issue) => issue.reason == 'STOPPED') == true) cancel();
  }
}

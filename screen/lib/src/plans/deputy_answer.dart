import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart' show DeputyAnswerWord, IssueAnswered, PlanWork, PlanWorkTask;

import '../board/ui/planning_detail_widgets.dart' show planningLocalTime;
import '../shared/reading.dart';
import 'run_attention.dart';
import 'story_work.dart' show PlanningPutAway;

/// The last answer a plan's deputy gave an issue that asked, in words.
@immutable
class DeputyAnswer {
  /// Takes what the planner told of the answer; [plan] is the plan's name, null while the plans read do not name it,
  /// which shows its id, and [task] the ended one the issue was moved back from, null where the run does not tell it.
  const DeputyAnswer(this.told, {this.plan, this.task});

  /// The answer [told] for [issue], whose run is [work]; [planNamed] gives a plan's name.
  factory DeputyAnswer.of(
    IssueAnswered told, {
    required String issue,
    PlanWork? work,
    String? Function(String plan)? planNamed,
  }) => DeputyAnswer(told, plan: planNamed?.call(told.plan), task: _returnedFrom(told, issue, work));

  /// What the planner told.
  final IssueAnswered told;

  /// The plan's name, or null.
  final String? plan;

  /// The ended task the issue was moved back from, to be worked again in the same state, or null.
  final PlanWorkTask? task;

  /// Whether the deputy left the issue to the person, for whom it still waits.
  bool get left => told.answer == DeputyAnswerWord.leave;

  /// Why the issue needed the person.
  String get asked => planningShown('It needed you: $_askedFor', multiline: false);

  /// What the deputy did, of which plan and when.
  String get deed => planningShown(
    'The deputy of plan “${plan ?? told.plan}” $_did at ${planningLocalTime(told.at)}.',
    multiline: false,
  );

  /// The deputy's own words for why.
  String get why => planningShown('Its reason: ${told.reason}', multiline: false);

  /// What the window keeps when a person marks this answer to [issue] seen. It names the answer alone, so it hides
  /// neither a later one nor the issue asking anew, and the issue's work going on does not bring it back.
  PlanningPutAway putAway({required String machine, required String project, required String issue}) => PlanningPutAway(
    machine: machine,
    project: project,
    issue: issue,
    reason: '${told.answer} ${told.plan} ${told.at}',
    state: '',
  );

  String get _askedFor => switch (told.askedFor) {
    'START_REFUSED' => 'Porelo refused the start',
    final reason => planningReasonWords(reason),
  };

  String get _did => switch (told.answer) {
    DeputyAnswerWord.retryStart => 'had it started again',
    DeputyAnswerWord.offerRework => 'sent it to rework once more',
    DeputyAnswerWord.returnToWorking => 'moved it back${task == null ? '' : ' to ${task!.state}'}',
    DeputyAnswerWord.leave => 'left it to you',
    _ => 'answered it',
  };

  /// The task the answer moved [issue] back from: its last one that had ended by then, as the planner judges it.
  static PlanWorkTask? _returnedFrom(IssueAnswered told, String issue, PlanWork? work) {
    final at = DateTime.tryParse(told.at);
    if (at == null || told.answer != DeputyAnswerWord.returnToWorking) return null;
    return work?.tasks.reversed
        .where((task) => task.issues.contains(issue) && task.state.isNotEmpty)
        .where((task) => DateTime.tryParse(task.ended?.at ?? '')?.isAfter(at) == false)
        .firstOrNull;
  }

  @override
  bool operator ==(Object other) =>
      other is DeputyAnswer &&
      other.told.answer == told.answer &&
      other.told.at == told.at &&
      other.asked == asked &&
      other.deed == deed &&
      other.why == why;

  @override
  int get hashCode => Object.hash(told.answer, told.at, asked, deed, why);
}

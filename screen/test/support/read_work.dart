/// The planner's answers about work, read and checked as the screen reads them, from the records a test writes.
library;

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        BrokenAnswer,
        Finding,
        IdeaDiscussionStarted,
        IssueWork,
        IssueWorkReply,
        PassOver,
        PlanRepositoryWork,
        PlanWork,
        PlanWorkIssue,
        PlanWorkTask,
        PlanningStartTask,
        ProjectRow,
        ReadingReply,
        RunPlace,
        StartedTask,
        StoryWorkOrder,
        StoryWorkProposal,
        StoryWorkReply,
        StoryWorkRequest,
        TaskRefusal,
        TaskRole,
        WorkFrame;
import 'package:porelo_planning/src/fake/mock_work.dart';
import 'package:porelo_planning/src/plans/run_models.dart';
import 'package:porelo_planning/src/plans/story_work_order.dart';
import 'package:porelo_planning/src/shared/planning_machines.dart';
import 'package:porelo_planning/src/shared/task_role.dart';

/// An answer the screen takes for no answer of the planner's, by the contract's own reader or by a check of the screen.
final throwsNoAnswer = throwsA(anyOf(isA<BrokenAnswer>(), isA<FormatException>()));

/// A run with the members [named].
PlanWork readRun(Map<String, dynamic> named) => PlanWork.fromJson(wholeRun(named));

/// A task of a run with the members [named].
PlanWorkTask readRunTask(Map<String, dynamic> named) => PlanWorkTask.fromJson(wholeRunTask(named));

/// An issue's step in a run with the members [named].
PlanWorkIssue readRunIssue(Map<String, dynamic> named) => PlanWorkIssue.fromJson(wholeRunIssue(named));

/// One issue's work with the members [named].
IssueWork readIssueWork(Map<String, dynamic> named) => IssueWork.fromJson(wholeIssueWork(named));

/// A finding with the members [named].
Finding readFinding(Map<String, dynamic> named) => Finding.fromJson(wholeFinding(named));

/// The answer of one issue's work with the members [named].
IssueWorkReply readIssueReply(Map<String, dynamic> named) => IssueWorkReply.fromJson(wholeIssueWorkReply(named));

/// The answer of a story's run with the members [named].
StoryWorkReply readRunReply(Map<String, dynamic> named) => StoryWorkReply.fromJson(wholeRunReply(named));

/// The answer to a reading decision with the members [named].
ReadingReply readReadingReply(Map<String, dynamic> named) => ReadingReply.fromJson(wholeActionReply(named));

/// A frame of the runs told with the members [named].
WorkFrame readFrame(Map<String, dynamic> named) => WorkFrame.fromJson(wholeWorkFrame(named));

/// One task's order as served.
PlanningStartTask readTask(Map<String, dynamic> served) => PlanningStartTask.fromJson(served)..check();

/// What became of one start, as served.
StartedTask readStart(Map<String, dynamic> served) => StartedTask.fromJson(served)..check();

/// A discussion and its start, as served.
IdeaDiscussionStarted readDiscussion(Map<String, dynamic> served) => IdeaDiscussionStarted.fromJson(served)..check();

/// A role as served.
TaskRole readRole(Map<String, dynamic> served) => TaskRole.fromJson(served)..check();

/// Where a run works, as served.
RunPlace readPlace(Map<String, dynamic> served) => RunPlace.fromJson(served)..check();

/// A proposal with the members [named].
StoryWorkProposal readProposal(Map<String, dynamic> named) => StoryWorkProposal.fromJson(wholeProposal(named))..check();

/// The order served for [request] over [proposal].
StoryWorkOrder readOrder(
  Map<String, dynamic> served, {
  required StoryWorkRequest request,
  required StoryWorkProposal proposal,
}) => StoryWorkOrder.fromJson(served)..check(request: request, proposal: proposal);

/// A refusal of Porelo named [name].
TaskRefusal taskRefusal({required String name, Map<String, String> parameters = const {}, String detail = ''}) =>
    TaskRefusal(name: name, parameters: parameters, detail: detail);

/// The request of a start over [proposedRepositories] with the main agents [repositories] and the helpers' choices
/// [subAgents] a person made; without a proposed repository it asks for the planner's own proposal.
StoryWorkRequest chosenRequest({
  required String project,
  required String story,
  required String to,
  required String mode,
  required Map<String, String> seen,
  List<StoryWorkChoice> subAgents = const [],
  List<StoryWorkMainAgent> repositories = const [],
  List<PlanRepositoryWork> proposedRepositories = const [],
  String? comment,
  int? readingRounds,
  Map<String, int> issueReadingRounds = const {},
  List<String>? issues,
  String? replaces,
  PassOver? passOver,
  String? findings,
}) => StoryWorkRequest(
  project: project,
  story: story,
  to: to,
  mode: mode,
  seen: seen,
  repositories: proposedRepositories.isEmpty
      ? null
      : chosenWork(proposedRepositories, mains: repositories, helpers: subAgents),
  comment: comment,
  readingRounds: readingRounds,
  issueReadingRounds: readingLimits(issueReadingRounds),
  issues: issues,
  replaces: replaces,
  passOver: passOver,
  findings: findings,
);

/// One project of the planner's list.
ProjectRow readProjectRow(Object? json) {
  final row = ProjectRow.fromJson(json);
  row.check();
  return row;
}

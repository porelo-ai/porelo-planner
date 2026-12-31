import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanWork, PlanWorkTask;

import 'analysis_models.dart';
import 'deputy_report.dart';
import 'run_models.dart';
import '../shared/task_role.dart';

/// A reported issue reason in words a person can act on; a reason without words shows its wire name.
String planningReasonWords(String reason) => switch (reason) {
  'BLOCKING_FINDINGS' => 'its reading found what blocks it',
  'ROUND_LIMIT' => 'its reading rounds ran out',
  'FAILED' => 'its work failed',
  'BLOCKED' => 'its work is blocked',
  'UNPUSHED' => 'its work was not pushed',
  'INVALID_FINDINGS' => 'its findings could not be read',
  'STOPPED' => 'its work was stopped',
  'SAVE_REFUSED' => 'saving its findings was refused',
  'NEXT_STEP_UNAVAILABLE' => 'its next step is not available',
  'START_REFUSED' => 'Porelo did not start its task',
  'NO_CERTIFIED_KEY' => 'it has started all the tasks you released',
  'NOT_RELEASED' => 'its repository is not released',
  'RESULT_WAITS' => 'its result waits until the planner may reach the forge',
  'ANALYSIS_WAITS' => 'the analysis of its story waits for you to start and accept it',
  planningReported => 'its task was stopped on a report of the deputy',
  _ => reason,
};

/// The reasons of a stopped reading, which the Reworking dialog answers.
const planningStopReasons = {'BLOCKING_FINDINGS', 'ROUND_LIMIT'};

/// The reasons of a task's end whose result the window can open: the task failed, declared its work blocked, left
/// its work unpushed, or read without a findings block.
const planningTaskEndReasons = {'FAILED', 'BLOCKED', 'UNPUSHED', 'INVALID_FINDINGS'};

/// Whether [task]'s end is one that raises [reason], so a row may open that task's result.
bool planningEndRaised(String reason, PlanWorkTask task) {
  final ended = task.ended;
  if (ended == null) return false;
  return switch (reason) {
    'BLOCKED' => ended.outcome == 'BLOCKED',
    'FAILED' => ended.outcome != 'BLOCKED' && (!ended.finished || ended.outcome == 'FAILED'),
    // A task that reads the work delivers only its answer, so what it left unpushed raises nothing.
    'UNPUSHED' => !task.role.readsWork && !ended.declaredStop && ended.finished && ended.unpushed > 0,
    'INVALID_FINDINGS' => task.role.readsWork && !ended.declaredStop && ended.finished,
    _ => false,
  };
}

/// The task whose end raised [reason] for [issue]: the latest ended task of the issue, when its end is one that
/// raises that reason; null where none can be told, such as an issue in a working state with no run.
PlanWorkTask? planningRaisingTask(PlanWork? work, String issue, String reason) {
  final latest = work?.tasks.reversed.where((task) => task.issues.contains(issue) && task.ended != null).firstOrNull;
  return latest != null && planningEndRaised(reason, latest) ? latest : null;
}

/// One issue of a story's run that needs a person, with what the machine reported for it.
@immutable
class PlanningIssueAttention {
  /// Takes the issue and what was reported for it.
  const PlanningIssueAttention(
    this.issue, {
    this.reason = '',
    this.readingStopped = false,
    this.needsYou = false,
    this.report,
  });

  /// The issue's identifier.
  final String issue;

  /// The reported reason's wire name, empty or `NONE` when none was reported.
  final String reason;

  /// Whether its reading stopped and waits for a decision.
  final bool readingStopped;

  /// Whether it was reported as needing a person.
  final bool needsYou;

  /// The report of its plan's deputy it asks for, or null.
  final DeputyReport? report;

  /// Why it needs attention, in words, never empty.
  List<String> get causes {
    final words = [
      if (planReasonNeedsAttention(reason)) report?.reason ?? planningReasonWords(reason),
      if (readingStopped && !planningStopReasons.contains(reason)) 'its reading stopped',
      if (needsYou) 'it needs you',
    ];
    return words.isEmpty ? const ['it needs attention'] : words;
  }

  @override
  bool operator ==(Object other) =>
      other is PlanningIssueAttention &&
      other.issue == issue &&
      other.reason == reason &&
      other.readingStopped == readingStopped &&
      other.needsYou == needsYou &&
      other.report == report;

  @override
  int get hashCode => Object.hash(issue, reason, readingStopped, needsYou, report);
}

/// What in a story's run needs a person before its work can start again.
@immutable
class PlanningRunAttention {
  /// Takes the run's end and the issues that need attention.
  const PlanningRunAttention({this.ended = false, this.issues = const [], this.analysis});

  /// Whether the run ended and its end is not settled.
  final bool ended;

  /// The issues that need attention, in the order reported.
  final List<PlanningIssueAttention> issues;

  /// The story's analysis, where it alone is what waits and the screen knows it; null otherwise.
  final ({String id, AnalysisStanding standing})? analysis;

  /// What needs attention, in words: the analysis's for the story, a reason all its issues share once, and different
  /// ones by issue.
  String get words {
    if (analysis case (id: _, :final standing)?) return _analysisWords(standing);
    final causes = [for (final issue in issues) issue.causes.join(', ')];
    final named = [
      if (ended) 'the run ended',
      if (causes.length > 1 && causes.toSet().length == 1)
        causes.first
      else
        for (final (index, issue) in issues.indexed) '${issue.issue}: ${causes[index]}',
    ];
    return named.isEmpty ? 'the run needs attention' : 'the run needs attention - ${named.join('; ')}';
  }

  static String _analysisWords(AnalysisStanding standing) => switch (standing) {
    AnalysisStanding.notStarted => 'its analysis is not started yet',
    AnalysisStanding.running => 'its analysis is running',
    AnalysisStanding.question => 'its analysis has a question for you',
    AnalysisStanding.ready => 'its analysis waits for you to accept it',
    AnalysisStanding.stopped => 'its analysis stopped',
  };

  @override
  bool operator ==(Object other) =>
      other is PlanningRunAttention &&
      other.ended == ended &&
      other.analysis == analysis &&
      listEquals(other.issues, issues);

  @override
  int get hashCode => Object.hash(ended, analysis, Object.hashAll(issues));
}

/// Why an action cannot run now, and whether a run's attention is what holds it.
@immutable
class PlanningStartHold {
  /// Takes the words and, when attention holds it, that attention.
  const PlanningStartHold(this.words, {this.attention});

  /// Why it cannot run, in words.
  final String words;

  /// The attention that holds it, or null for any other reason.
  final PlanningRunAttention? attention;
}

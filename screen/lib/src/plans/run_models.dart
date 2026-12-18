/// The records of a story's runs: their tasks, readings and findings, what a start offers and what a report tells.
library;

import 'work_models.dart';

import 'dart:convert';

import 'package:flutter/foundation.dart' show immutable, listEquals;

import '../board/board_models.dart';
import '../shared/reading.dart';
import 'story_work_order.dart';
import 'work_reply.dart';

/// Work reported for a story, without inferring whether anyone is working.
class StoryRun {
  /// Reads the complete durable work record.
  StoryRun.from(Map<String, dynamic> map)
    : basis = _planBasis(map),
      run = map['run'] is String ? map['run'] as String : null,
      _tasksReported = mapsReported(map['tasks']),
      tasks = readRecords(map['tasks'], RunTask.from),
      coordinator = map['coordinator'] is String ? map['coordinator'] as String : null,
      since = readText(map, 'since'),
      atWork = map['atWork'] is bool ? map['atWork'] as bool : null,
      repositories = readRecords(map['repositories'], RunRepositoryWork.from),
      comment = readText(map, 'comment'),
      readingRounds = map['readingRounds'] is int ? map['readingRounds'] as int : null,
      issueReadingRounds = readRecords(map['issueReadingRounds'], ReadingRounds.from),
      issues = readRecords(map['issues'], RunIssue.from);

  /// The record as the planner sent it, in one text: two records are the same work exactly when their texts are equal.
  final String basis;

  /// The run the planner drew when the work started, compared only for equality; null from a planner without it.
  final String? run;

  /// The tasks reported by the daemon.
  final List<RunTask> tasks;

  /// The coordinator reported by the daemon.
  final String? coordinator;

  /// The since reported by the daemon.
  final String since;

  /// The atWork reported by the daemon.
  final bool? atWork;

  /// The repositories reported by the daemon.
  final List<RunRepositoryWork> repositories;

  /// The comment reported by the daemon.
  final String comment;

  /// The readingRounds reported by the daemon.
  final int? readingRounds;

  /// The issueReadingRounds reported by the daemon.
  final List<ReadingRounds> issueReadingRounds;

  /// The issues reported by the daemon.
  final List<RunIssue> issues;

  /// The first recorded outcome requiring attention, if any.
  WorkEnded? get ended => tasks
      .map((task) => task.ended)
      .whereType<WorkEnded>()
      .where((end) => end.finished != true || (end.unpushed ?? 0) > 0 || end.declaredStop)
      .firstOrNull;

  /// The reported value presented to the window.
  bool get tasksReported => _tasksReported;

  /// The _tasksReported reported by the daemon.
  final bool _tasksReported;

  /// The reported value presented to the window.
  String get mode => tasks.firstOrNull?.mode ?? '';

  /// The reported value presented to the window.
  String get agent => tasks.firstOrNull?.agent ?? '';

  /// The reported value presented to the window.
  String get model => tasks.firstOrNull?.model ?? '';
}

/// One recorded runtime participant; identity is never inferred from its name.
class RunTask {
  /// Reads the fields reported by the daemon.
  RunTask.from(Map<String, dynamic> map)
    : task = readText(map, 'task'),
      containerId = readText(map, 'containerId'),
      machine = map['machine'] is String ? map['machine'] as String : null,
      repository = readText(map, 'repository'),
      issues = readStrings(map['issues']),
      state = readText(map, 'state'),
      done = readText(map, 'done'),
      mode = readText(map, 'mode'),
      agent = readText(map, 'agent'),
      model = readText(map, 'model'),
      role = PlanningTaskRole.fromJson(map['role']),
      readLanded = readStrings(map['readLanded']),
      since = readText(map, 'since'),
      atWork = map['atWork'] is bool ? map['atWork'] as bool : null,
      ended = map['ended'] is Map<String, dynamic> ? WorkEnded.from(map['ended'] as Map<String, dynamic>) : null,
      place = _readPlace(map['place']),
      placeUnreadable = map['place'] != null && _readPlace(map['place']) == null,
      held = map['held'] is int && (map['held'] as int) >= 0 ? map['held'] as int : null;

  /// The place as served, or null where none is served or the one served cannot be read.
  static PlanningRunPlace? _readPlace(Object? value) {
    try {
      return value == null ? null : PlanningRunPlace.fromJson(value);
    } on FormatException {
      return null;
    }
  }

  /// The role the task was started with, as the project's work rules defined it then. The contract requires it, so
  /// a task whose role cannot be read refuses the whole answer, never stands as a builder by default.
  final PlanningTaskRole role;

  /// The Porelo task names whose forwarded work the task was started to read besides; empty for none.
  final List<String> readLanded;

  /// Where the run works; null for a new task's own gate push, and where [placeUnreadable].
  final PlanningRunPlace? place;

  /// Whether the planner served a place the screen refuses, which is shown as unreadable and never as a default.
  final bool placeUnreadable;

  /// The undecided held items Porelo's newest record of the task gave, as served; null where the planner read no
  /// record of the task, which is not none held. Shown, never judged.
  final int? held;

  /// The task, containerId, repository, state, done, mode, agent, model, since reported by the daemon.
  final String task, containerId, repository, state, done, mode, agent, model, since;

  /// The machine name as reported, preserved verbatim.
  final String? machine;

  /// The issues reported by the daemon.
  final List<String> issues;

  /// The atWork reported by the daemon.
  final bool? atWork;

  /// The recorded outcome, absent while a task has no outcome.
  final WorkEnded? ended;
}

/// A saved per-issue reading allowance.
class ReadingRounds {
  /// Reads the fields reported by the daemon.
  ReadingRounds.from(Map<String, dynamic> map)
    : issue = readText(map, 'issue'),
      rounds = validRound(map['rounds']) ? map['rounds'] as int : null;

  /// The issue reported by the daemon.
  final String issue;

  /// The rounds reported by the daemon.
  final int? rounds;
}

/// A durable issue result, including the reason for its stop.
class RunIssue {
  /// Reads the fields reported by the daemon.
  RunIssue.from(Map<String, dynamic> map)
    : issue = readText(map, 'issue'),
      rounds = validRound(map['rounds']) ? map['rounds'] as int : null,
      roundsMost = validRound(map['roundsMost'], minimum: 1) ? map['roundsMost'] as int : null,
      atWork = map['atWork'] is bool ? map['atWork'] as bool : null,
      needsYou = map['needsYou'] is bool ? map['needsYou'] as bool : null,
      readingStopped = map['readingStopped'] is bool ? map['readingStopped'] as bool : null,
      findings = readRecords(map['findings'], RunFinding.from),
      reason = readText(map, 'reason'),
      startRefusal = PlanningStartRefusal.read(map['startRefusal']);

  /// The issue, reason reported by the daemon.
  final String issue, reason;

  /// What Porelo refused the Start of the issue's offered task with, while that refusal stands; null otherwise.
  final PlanningStartRefusal? startRefusal;

  /// The rounds, roundsMost reported by the daemon.
  final int? rounds, roundsMost;

  /// The atWork, needsYou, readingStopped reported by the daemon.
  final bool? atWork, needsYou, readingStopped;

  /// The findings reported by the daemon.
  final List<RunFinding> findings;
}

/// Whether an issue's durable [reason] asks for a person: `NONE` does not, nor `MANUAL`, an issue a person works.
bool planReasonNeedsAttention(String reason) => reason.isNotEmpty && reason != 'NONE' && reason != 'MANUAL';

/// One finding from the reader's last report, preserving unknown severities.
class RunFinding {
  /// Reads optional locations without manufacturing a file or line.
  RunFinding.from(Map<String, dynamic> map)
    : number = map['number'] is int ? map['number'] as int : null,
      severity = readText(map, 'severity'),
      text = readText(map, 'text'),
      file = map['file'] is String && (map['file'] as String).isNotEmpty ? map['file'] as String : null,
      line = map['line'] is int ? map['line'] as int : null;

  /// The reported number, absent when malformed or unsaid.
  final int? number;

  /// BLOCKING, NOTE, an unknown value, or empty when unsaid.
  final String severity;

  /// The reader's words.
  final String text;

  /// The file, if given.
  final String? file;

  /// The line, if given.
  final int? line;
}

/// A sub-agent reported for an issue.
class RunWorker {
  /// Preserves each field independently.
  RunWorker.from(Map<String, dynamic> map)
    : name = readText(map, 'name'),
      role = PlanningTaskRole.read(map['role']),
      agent = readText(map, 'agent'),
      model = readText(map, 'model'),
      brief = readText(map, 'brief'),
      effort = map['effort'] is String ? map['effort'] as String : null,
      chosenBy = map['chosenBy'] is String ? map['chosenBy'] as String : null,
      offered = List.unmodifiable(
        readRecords(map['offered'], RunOffer.from).where((offer) => offer.agent.isNotEmpty && offer.model.isNotEmpty),
      );

  /// The effort proposed, null for none.
  final String? effort;

  /// Where the rule's choice of agent, model and effort came from, as the planner says it; null when unsaid.
  final String? chosenBy;

  /// Every agent the rule offers with its model, in the rule's order, the proposed first; empty from an older planner.
  final List<RunOffer> offered;

  /// Its name.
  final String name;

  /// The role the work rule offers the task, as the project's work rules define it; null where it cannot be read.
  final PlanningTaskRole? role;

  /// Its agent.
  final String agent;

  /// Its model.
  final String model;

  /// Its brief.
  final String brief;
}

/// An agent the rule offers a task, with the model it offers it.
class RunOffer {
  /// Reads the agent and model, empty when unsaid.
  RunOffer.from(Map<String, dynamic> map) : agent = readText(map, 'agent'), model = readText(map, 'model');

  /// The agent, as a start names it.
  final String agent;

  /// The model the rule offers the agent.
  final String model;
}

/// The machine's reason for an ended story run.
class WorkEnded {
  /// Reads the fields reported by the daemon.
  WorkEnded.from(Map<String, dynamic> map)
    : at = readText(map, 'at'),
      finished = map['finished'] is bool ? map['finished'] as bool : null,
      unpushed = map['unpushed'] is int ? map['unpushed'] as int : null,
      why = readText(map, 'why'),
      answer = readText(map, 'answer'),
      outcome = map['outcome'] is String ? map['outcome'] as String : null,
      neverLands = map['neverLands'] is String ? map['neverLands'] as String : null;

  /// The original end record, without mapping the agent’s result.
  final String at, why, answer;
  final bool? finished;
  final int? unpushed;

  /// The outcome the task declared, absent when it declared none.
  final String? outcome;

  /// Why the planner settled that the task's work never lands, absent while it may still land.
  final String? neverLands;

  /// Whether the task declared its work blocked or failed, which no finished run overrides.
  bool get declaredStop => outcome == 'BLOCKED' || outcome == 'FAILED';

  /// The reported value presented to the window.
  String get reason => [why, answer].where((text) => text.isNotEmpty).join('\n');
}

/// The planner's word for a helper, the one kind of helper a start keeps or changes; a helper is no task and has no
/// role.
const planningHelper = 'HELPER';

/// One proposed helper inside its repository's main task.
class RunAssignment {
  /// Reads the fields reported by the daemon.
  RunAssignment.from(Map<String, dynamic> map)
    : id = readText(map, 'id'),
      issue = readText(map, 'issue'),
      name = readText(map, 'name'),
      kind = readText(map, 'kind'),
      agent = readText(map, 'agent'),
      model = readText(map, 'model'),
      workingState = readText(map, 'workingState'),
      brief = readText(map, 'brief'),
      choice = readText(map, 'choice'),
      effort = map['effort'] is String ? map['effort'] as String : null,
      chosenBy = map['chosenBy'] is String ? map['chosenBy'] as String : null;

  /// The effort proposed, null for none.
  final String? effort;

  /// Where the rule's choice of agent, model and effort came from, as the planner says it; null when unsaid.
  final String? chosenBy;

  /// The id, issue, name, kind, agent, model, workingState, brief, choice reported by the daemon.
  final String id, issue, name, kind, agent, model, workingState, brief, choice;

  /// Whether it is of the planner's helper kind, the one a start may keep or change.
  bool get isHelper => kind == planningHelper;

  /// Serializes the complete record with its stable identity.
  Map<String, dynamic> toMap() => {
    'id': id,
    'issue': issue,
    'name': name,
    'kind': kind,
    'agent': agent,
    'model': model,
    'workingState': workingState,
    'brief': brief,
    'choice': choice,
    'effort': ?effort,
  };
}

/// A repository's task and its proposed participants.
class RunRepositoryWork {
  /// Reads the fields reported by the daemon.
  RunRepositoryWork.from(Map<String, dynamic> map)
    : repository = readText(map, 'repository'),
      issues = readStrings(map['issues']),
      main = RunWorker.from(map['main'] is Map<String, dynamic> ? map['main'] as Map<String, dynamic> : {}),
      subAgents = readRecords(map['subAgents'], RunAssignment.from);

  /// The repository reported by the daemon.
  final String repository;

  /// The issues reported by the daemon.
  final List<String> issues;

  /// The required main worker for this repository.
  final RunWorker main;

  /// The subAgents reported by the daemon.
  final List<RunAssignment> subAgents;

  /// The reported value presented to the window.
  String get agent => main.agent;

  /// The reported value presented to the window.
  String get model => main.model;

  /// The reported value presented to the window.
  String get task => main.name;

  /// The reported value presented to the window.
  String get workOrder => main.brief;

  /// Serializes the complete record with its stable identity.
  Map<String, dynamic> toMap() => {
    'repository': repository,
    'issues': issues,
    'main': {
      'name': main.name,
      'role': main.role?.toJson(),
      'agent': main.agent,
      'model': main.model,
      'brief': main.brief,
      'effort': ?main.effort,
    },
    'subAgents': subAgents.map((sub) => sub.toMap()).toList(),
  };
}

/// An issue whose reading limit can be overridden at start.
class StoryWorkIssue {
  /// Reads the machine’s reported fields.
  StoryWorkIssue.from(Map<String, dynamic> map) : id = readText(map, 'id'), repository = readText(map, 'repository');

  /// The issue identifier supplied by the machine.
  final String id;

  /// The repository name supplied by the machine.
  final String repository;
}

/// The complete proposal for a start; missing limits are never invented.
class StoryWorkProposal {
  /// Reads the fields reported by the daemon.
  StoryWorkProposal.from(Map<String, dynamic> map)
    : modes = readStrings(map['modes']),
      repositories = readRecords(map['repositories'], RunRepositoryWork.from),
      coordinator = readText(map, 'coordinator'),
      comment = readText(map, 'comment'),
      readingRounds = map['readingRounds'] is int ? map['readingRounds'] as int : null,
      issueReadingRounds = readRecords(map['issueReadingRounds'], ReadingRounds.from),
      revision = readText(map, 'revision'),
      manual = readStrings(map['manual']),
      held = _heldOnce(readRecords(map['held'], StoryWorkHeld.from)),
      noModel = readStrings(map['noModel']);

  /// The modes reported by the daemon.
  final List<String> modes;

  /// The repositories reported by the daemon.
  final List<RunRepositoryWork> repositories;

  /// The coordinator, comment, revision reported by the daemon.
  final String coordinator, comment, revision;

  /// The readingRounds reported by the daemon.
  final int? readingRounds;

  /// The issueReadingRounds reported by the daemon.
  final List<ReadingRounds> issueReadingRounds;

  /// The story's open issues a person works, which no task of the proposal names; empty from an older planner.
  final List<String> manual;

  /// The story's open issues the board holds back, such as by a blocker not done, each with why; no task of the
  /// proposal names them.
  final List<StoryWorkHeld> held;

  /// The agents of the planner's machine that take no model: Porelo refuses any model for them, so none is asked.
  final List<String> noModel;

  /// The proposed issue identities grouped by repository.
  List<StoryWorkIssue> get issues => [
    for (final repo in repositories)
      for (final issue in repo.issues) StoryWorkIssue.from({'id': issue, 'repository': repo.repository}),
  ];
}

/// An open issue of the story the board holds back from the proposal's work, and why.
/// Each held issue once, in the order served, leaving out an entry that names no issue.
List<StoryWorkHeld> _heldOnce(List<StoryWorkHeld> all) {
  final seen = <String>{};
  return [
    for (final held in all)
      if (held.issue.isNotEmpty && seen.add(held.issue)) held,
  ];
}

class StoryWorkHeld {
  /// Reads one held issue as served.
  StoryWorkHeld.from(Map<String, dynamic> map) : issue = readText(map, 'issue'), reason = readText(map, 'reason');

  /// The held issue.
  final String issue;

  /// Why it is held, in the planner's words, such as the blocker it waits on.
  final String reason;
}

/// The main agent and model chosen for one repository.
class StoryWorkMainAgent {
  /// Keeps the repository identity and explicit main-agent choice.
  const StoryWorkMainAgent({required this.repository, required this.agent, required this.model, this.effort});

  /// The repository the choice applies to.
  final String repository;

  /// The chosen agent identifier.
  final String agent;

  /// The chosen model identifier.
  final String model;

  /// The chosen effort, null for none.
  final String? effort;
}

/// The explicit choice for one proposed sub-agent.
class StoryWorkChoice {
  /// Keeps the source facts and choices for this view or decision.
  const StoryWorkChoice({
    required this.repository,
    required this.name,
    required this.choice,
    this.agent,
    this.model,
    this.effort,
  });

  /// The repository name supplied by the machine.
  final String repository;

  /// The proposed participant’s name within its repository.
  final String name;

  /// The explicit KEEP, CHANGE or DROP choice.
  final String choice;

  /// The agent identifier named by the machine or selected for a replacement.
  final String? agent;

  /// The model identifier, including an explicitly empty default.
  final String? model;

  /// The effort chosen for a replacement, null for none.
  final String? effort;
}

/// A revision-bound start decision.
class StoryWorkRequest {
  /// Keeps the source facts and choices for this view or decision.
  const StoryWorkRequest({
    required this.project,
    required this.story,
    required this.to,
    required this.mode,
    required this.seen,
    required this.subAgents,
    this.repositories = const [],
    this.proposedRepositories = const [],
    this.comment,
    this.readingRounds,
    this.issueReadingRounds = const {},
    this.issues,
    this.replaces,
    this.passOver,
    this.findings,
  });

  /// What the person found, sent only for a rework from outside its reading, such as of a story sent back from Review.
  final String? findings;

  /// The story's issues the work is for, or null for the story's own work.
  final List<String>? issues;

  /// The run this Start replaces, as the board showed it, or null where the board showed none.
  final String? replaces;

  /// The reason of one issue this Start answers with a new run, or null for a Start from the story.
  final PlanningPassOver? passOver;

  /// The project name sent to the machine.
  final String project;

  /// The story identifier reported by the board.
  final String story;

  /// The target working state named by the workflow.
  final String to;

  /// The explicitly selected wire mode.
  final String mode;

  /// The versions the person saw of the story and its issues, by id, which bind this decision.
  final Map<String, String> seen;

  /// The proposed participants, or the explicit choices sent at start.
  final List<StoryWorkChoice> subAgents;

  /// The chosen main agent and model for every proposed repository.
  final List<StoryWorkMainAgent> repositories;

  /// The proposedRepositories reported by the daemon.
  final List<RunRepositoryWork> proposedRepositories;

  /// The explanation for changed or dropped participants.
  final String? comment;

  /// The proposed or selected overall reading limit, null when unsaid.
  final int? readingRounds;

  /// Explicit issue limits, omitted on the wire when there are no overrides.
  final Map<String, int> issueReadingRounds;

  Map<String, dynamic> _selectedRepository(RunRepositoryWork repo) {
    final main = repositories.where((each) => each.repository == repo.repository).firstOrNull;
    final worker = {
      ...(repo.toMap()['main'] as Map<String, dynamic>),
      if (main != null) 'agent': main.agent,
      if (main != null) 'model': main.model,
    };
    // The effort chosen is sent back as chosen; none is no effort, never the proposal's.
    if (main != null) {
      worker.remove('effort');
      if (main.effort != null) worker['effort'] = main.effort;
    }
    return {
      ...repo.toMap(),
      'main': worker,
      'subAgents': [for (final sub in repo.subAgents) _selectedAssignment(repo.repository, sub)],
    };
  }

  Map<String, dynamic> _selectedAssignment(String repository, RunAssignment sub) {
    final choice = subAgents.where((each) => each.repository == repository && each.name == sub.id).firstOrNull;
    final selected = {
      ...sub.toMap(),
      'choice': !sub.isHelper ? 'DROP' : choice?.choice ?? sub.choice,
      if (choice?.choice == 'CHANGE') 'agent': choice!.agent,
      if (choice?.choice == 'CHANGE') 'model': choice!.model,
    };
    if (choice?.choice == 'CHANGE') {
      selected.remove('effort');
      if (choice!.effort != null) selected['effort'] = choice.effort;
    }
    return selected;
  }

  /// Serializes the exact fields sent to the daemon, omitting absent overrides.
  Map<String, dynamic> toMap() => {
    'project': project,
    'story': story,
    'to': to,
    'mode': mode,
    'seen': seen,
    if (proposedRepositories.isNotEmpty)
      'repositories': [for (final repo in proposedRepositories) _selectedRepository(repo)],
    'comment': ?comment,
    'findings': ?findings,
    if (readingRounds != null) 'readingRounds': readingRounds,
    if (issueReadingRounds.isNotEmpty)
      'issueReadingRounds': [
        for (final each in issueReadingRounds.entries) {'issue': each.key, 'rounds': each.value},
      ],
    'issues': ?issues,
    'replaces': ?replaces,
    if (passOver case final passOver?) 'passOver': passOver.toMap(),
  };
}

/// The reason of one issue a Start from its row answers, as the row showed it.
@immutable
class PlanningPassOver {
  /// Takes the issue, its reason and the run the row showed.
  const PlanningPassOver({required this.issue, required this.reason, required this.run});

  /// The reasons a row's Start may pass over; a blocked task said it cannot go on unless something changes.
  static const reasons = {'NEXT_STEP_UNAVAILABLE', 'SAVE_REFUSED', 'STOPPED', 'FAILED'};

  /// The issue whose row it is.
  final String issue;

  /// The reason the row showed.
  final String reason;

  /// The run the row showed.
  final String run;

  /// The fields sent to the planner.
  Map<String, dynamic> toMap() => {'issue': issue, 'reason': reason, 'run': run};

  @override
  bool operator ==(Object other) =>
      other is PlanningPassOver && other.issue == issue && other.reason == reason && other.run == run;

  @override
  int get hashCode => Object.hash(issue, reason, run);
}

/// The work and any ended outcome returned by GetStoryWork.
class StoryWorkStatus {
  /// Reads the fields reported by the daemon.
  StoryWorkStatus.from(Map<String, dynamic> map)
    : work = map['work'] is Map<String, dynamic> ? StoryRun.from(map['work'] as Map<String, dynamic>) : null;

  /// The work record returned by the daemon.
  final StoryRun? work;

  /// The first recorded outcome requiring attention, if any.
  WorkEnded? get ended => work?.ended;
}

/// One issue's work with its last findings, as a read of its own answers them.
class PlanningIssueDetail {
  /// Reads the machine’s reported fields.
  factory PlanningIssueDetail.from(Map<String, dynamic> map) => PlanningIssueDetail._(
    map['work'] is Map<String, dynamic> ? map['work'] as Map<String, dynamic> : {},
    readText(map, 'revision'),
  );
  PlanningIssueDetail._(Map<String, dynamic> map, this.revision)
    : issue = IssueWork.from(map),
      findings = readRecords(map['findings'], RunFinding.from),
      findingsReported = reportedFindings(map['findings']);

  /// The exact revision and issue whose findings were read.
  final String revision;
  final IssueWork issue;

  /// Whether the reply supplied a complete, correctly shaped findings list.
  final bool findingsReported;

  /// The last findings returned by the machine.
  final List<RunFinding> findings;

  /// Findings in reported order within blocking and remaining severities.
  List<RunFinding> get blockingFirst => [
    ...findings.where((each) => each.severity == 'BLOCKING'),
    ...findings.where((each) => each.severity != 'BLOCKING'),
  ];
}

/// Signed work settings for a working state.
class WorkRule {
  /// Reads the fields reported by the daemon.
  WorkRule.from(Map<String, dynamic> map)
    : basis = _planBasis(map),
      state = readText(map, 'state'),
      from = readStrings(map['from']),
      done = readText(map, 'done'),
      then = map['then'] is String ? map['then'] as String : null,
      blocked = map['blocked'] is String ? map['blocked'] as String : null,
      per = readText(map, 'per'),
      modes = readStrings(map['modes']),
      order = readText(map, 'order'),
      models = {
        if (map['models'] case final Map<String, dynamic> models)
          for (final entry in models.entries)
            if (entry.value case final String model) entry.key: model,
      };

  /// The state, done, per, order reported by the daemon.
  final String state, done, per, order;

  /// The then, blocked reported by the daemon.
  final String? then, blocked;

  /// The from, modes reported by the daemon.
  final List<String> from, modes;

  /// Each agent's model, in the rule's order of preference.
  final Map<String, String> models;

  /// The rule as the planner sent it, in one text: two rules are the same exactly when their texts are equal.
  final String basis;
}

/// The project's work rules as the planner read them from its files: the sound ones and what it found wrong.
@immutable
class WorkRules {
  /// Takes the sound [rules] and the [faults] found reading them.
  const WorkRules(this.rules, {this.faults = const []}) : unread = null;

  /// Stands for rules that could not be read, for the reason [unread]: no rule of them is known.
  const WorkRules.unread(String this.unread) : rules = const [], faults = const [];

  /// Reads the planner's [answer]; one that names its rules or its faults in another form is no answer.
  factory WorkRules.from(Map<String, dynamic> answer) {
    final (rules, faults) = (answer['rules'], answer['faults']);
    if (!mapsReported(rules) || faults is! List || faults.any((fault) => fault is! String)) {
      throw const FormatException('the work rules are named in another form');
    }
    return WorkRules(
      List.unmodifiable(readRecords(rules, WorkRule.from)),
      faults: List.unmodifiable(readStrings(faults)),
    );
  }

  /// The sound rules, in the order of the project's file.
  final List<WorkRule> rules;

  /// What the planner found wrong reading the rules, in its words.
  final List<String> faults;

  /// Why the rules could not be read, in words for the person; null for rules the planner answered.
  final String? unread;

  /// The rule of the working state [state]; null where the project has no sound one.
  WorkRule? of(String? state) => rules.where((rule) => rule.state == state).firstOrNull;

  @override
  bool operator ==(Object other) =>
      other is WorkRules &&
      other.unread == unread &&
      listEquals([for (final rule in rules) rule.basis], [for (final rule in other.rules) rule.basis]) &&
      listEquals(faults, other.faults);

  @override
  int get hashCode => Object.hash(unread, Object.hashAll(rules.map((rule) => rule.basis)), Object.hashAll(faults));
}

/// [map] in one text, for telling whether two answers of the planner are equal; a value JSON has no form for is
/// written as its own text.
String _planBasis(Map<String, dynamic> map) => jsonEncode(map, toEncodable: (value) => '$value');

/// The authoritative outcome of a reading decision.
class ReadingResolution {
  /// Reads the fields reported by the daemon.
  ReadingResolution.from(Map<String, dynamic> map)
    : issue = map['issue'] is Map<String, dynamic> ? BoardIssue.from(map['issue'] as Map<String, dynamic>) : null,
      work = map['work'] is Map<String, dynamic> ? StoryRun.from(map['work'] as Map<String, dynamic>) : null,
      revision = readText(map, 'revision'),
      tasks = readFollowUps(map, readWork(map['work']));

  /// Checks the exact issue and the kind of task the reading choice authorized before Start: one more round reads
  /// the work again, a rework pushes it.
  void checkDecision(String decidedIssue, String choice) {
    bool fits(PlanningTaskRole? role) => switch (choice) {
      'ONE_MORE_ROUND' => role?.readsWork == true,
      'REWORK' => role?.pushesWork == true,
      _ => false,
    };
    final stopped = work?.issues.any((step) => step.issue == decidedIssue && step.readingStopped == true) ?? true;
    if (issue?.id != decidedIssue ||
        stopped ||
        tasks.any((task) => !fits(task.role) || task.issues.single != decidedIssue)) {
      throw const FormatException('The reading answer does not confirm this decision.');
    }
  }

  /// All checked follow-up Start arguments.
  final List<PlanningTaskOrder> tasks;

  /// The issue record returned by the daemon.
  final BoardIssue? issue;

  /// The work record returned by the daemon.
  final StoryRun? work;

  /// The revision reported by the daemon.
  final String revision;
}

/// Where a task's work landed, copied unchanged from Porelo's task row; the planner checks it.
class PlanningLanding {
  const PlanningLanding({required this.branch, required this.ref, required this.remote, required this.commit});

  /// The branch, the ref Porelo serves it under, the name a reader sees after a plain fetch, and the commit.
  final String branch, ref, remote, commit;

  /// The exact fields Porelo supplied.
  Map<String, dynamic> toMap() => {'branch': branch, 'ref': ref, 'remote': remote, 'commit': commit};
}

/// What Porelo refused a Start with, as the planner reports it: Porelo's name for the refusal, its parameters and its
/// words. The planner keeps any well-shaped name as given and judges none.
class PlanningStartRefusal {
  const PlanningStartRefusal({required this.name, this.parameters = const {}, this.detail = ''});

  /// Reads the refusal the planner answers an issue with; null when the issue stands under none.
  static PlanningStartRefusal? read(Object? value) {
    if (value is! Map<String, dynamic>) return null;
    final parameters = value['parameters'];
    return PlanningStartRefusal(
      name: readText(value, 'name'),
      parameters: parameters is Map
          ? {
              for (final entry in parameters.entries)
                if (entry.key is String && entry.value is String) entry.key as String: entry.value as String,
            }
          : const {},
      detail: readText(value, 'detail'),
    );
  }

  /// Porelo's name for the refusal, 1 to 64 letters and digits.
  final String name;

  /// The refusal's parameters, at most 16, each key 1 to 64 characters and each value at most 500.
  final Map<String, String> parameters;

  /// Porelo's words, at most 1000 characters; line breaks allowed.
  final String detail;

  /// The exact fields Porelo supplied.
  Map<String, dynamic> toMap() => {'name': name, 'parameters': parameters, 'detail': detail};

  /// Whether this refusal lies within the planner's own bounds: a name of 1 to 64 ASCII letters and digits, at most 16
  /// parameters, each key 1 to 64 and each value at most 500 code points, a detail of at most 1000, and no control
  /// character nor line or paragraph separator, but for a line break in the detail.
  bool get fitsPlanner {
    if (!RegExp(r'^[A-Za-z0-9]{1,64}$').hasMatch(name) ||
        parameters.length > 16 ||
        !_fits(detail, 0, 1000, lines: true)) {
      return false;
    }
    return parameters.entries.every((each) => _fits(each.key, 1, 64) && _fits(each.value, 0, 500));
  }

  /// Whether [text] counts [least] to [most] code points, as Java counts them, and holds no ISO control character,
  /// U+2028 or U+2029; [lines] lets `\n` and `\r` pass.
  static bool _fits(String text, int least, int most, {bool lines = false}) {
    final points = text.runes.toList();
    return points.length >= least &&
        points.length <= most &&
        !points.any(
          (point) =>
              !(lines && (point == 0x0a || point == 0x0d)) &&
              (point <= 0x1f || (point >= 0x7f && point <= 0x9f) || point == 0x2028 || point == 0x2029),
        );
  }
}

/// Porelo's original end record, sent without interpreting or rewriting any field.
class PlanningTaskEnded {
  const PlanningTaskEnded({
    required this.at,
    required this.finished,
    required this.why,
    required this.answer,
    required this.unpushed,
    this.landed = const [],
    this.outcome,
  });

  final String at, why, answer;
  final bool finished;
  final int unpushed;

  /// The outcome the task declared, Porelo's `DONE`, `BLOCKED` or `FAILED`; null when it declared none.
  final String? outcome;

  /// Where the work landed; empty while it still waits at Porelo's gate.
  final List<PlanningLanding> landed;

  /// The exact fields Porelo supplied.
  Map<String, dynamic> toMap() => {
    'at': at,
    'finished': finished,
    'why': why,
    'answer': answer,
    'unpushed': unpushed,
    if (landed.isNotEmpty) 'landed': [for (final landing in landed) landing.toMap()],
    if (outcome != null) 'outcome': outcome,
  };
}

/// A checked task report answer, including every still-valid follow-up offer.
class TaskEventResolution {
  TaskEventResolution.from(Map<String, dynamic> map)
    : revision = readText(map, 'revision'),
      work = readWork(map['work']),
      tasks = readFollowUps(map, readWork(map['work']));

  final String revision;
  final StoryRun work;
  final List<PlanningTaskOrder> tasks;
}

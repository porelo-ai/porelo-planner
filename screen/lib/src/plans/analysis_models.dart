import 'package:flutter/foundation.dart';

/// An analysis's state, as the planner answers it.
enum AnalysisState {
  /// Made, its agents not started yet.
  made,

  /// Its agents work.
  running,

  /// A bound stopped its agents.
  stopped,

  /// The person accepted it.
  accepted,
}

/// Which bound stopped an analysis.
enum AnalysisBound {
  /// Its end time.
  time,

  /// Its usage bound.
  usage,
}

/// An agent's live state, as the planner answers it.
enum AnalysisLive {
  /// Not started yet.
  waiting,

  /// Works, or answers another agent.
  running,

  /// Waits for an answer.
  asking,

  /// Gave a result to the current revision.
  resultGiven,

  /// Its newest result is to an older revision.
  revising,

  /// Its task was stopped.
  ended,
}

/// What a point of an analysis is.
enum AnalysisPointKind {
  /// An issue's analysis.
  issue,

  /// A finding across issues.
  finding,

  /// A proposed change on the board.
  proposal,
}

/// Where the person stands to a point.
enum AnalysisStanding {
  /// Not answered.
  open,

  /// Put into its agent's inbox; still to be accepted or rejected.
  inDiscussion,

  /// Accepted.
  accepted,

  /// Rejected, with a reason.
  rejected,
}

/// The person's answer to one point.
enum AnalysisAnswer {
  /// Accepts it.
  accept,

  /// Rejects it, with a reason.
  reject,

  /// Puts it into its agent's inbox.
  discuss,
}

FormatException _bad(String what, Object? json) => FormatException('The planner answered an analysis $what', json);

String _text(Map<String, dynamic> json, String key) {
  final value = json[key];
  if (value is! String) throw _bad('without $key', json);
  return value;
}

String? _maybeText(Map<String, dynamic> json, String key) {
  final value = json[key];
  if (value != null && value is! String) throw _bad('with a $key that is no text', json);
  return value as String?;
}

int _number(Map<String, dynamic> json, String key) {
  final value = json[key];
  if (value is! int || value < 0) throw _bad('without a count $key', json);
  return value;
}

int? _maybeNumber(Map<String, dynamic> json, String key) {
  final value = json[key];
  if (value != null && value is! int) throw _bad('with a $key that is no number', json);
  return value as int?;
}

bool _flag(Map<String, dynamic> json, String key) {
  final value = json[key] ?? false;
  if (value is! bool) throw _bad('with a $key that is no flag', json);
  return value;
}

List<String> _texts(Map<String, dynamic> json, String key) {
  final value = json[key] ?? const <Object?>[];
  if (value is! List || value.any((each) => each is! String)) throw _bad('with $key that are no texts', json);
  return List.unmodifiable(value.cast<String>());
}

List<Map<String, dynamic>> _objects(Map<String, dynamic> json, String key) {
  final value = json[key] ?? const <Object?>[];
  if (value is! List || value.any((each) => each is! Map<String, dynamic>)) {
    throw _bad('with $key that are no objects', json);
  }
  return value.cast<Map<String, dynamic>>();
}

Map<String, dynamic>? _maybeObject(Map<String, dynamic> json, String key) {
  final value = json[key];
  if (value != null && value is! Map<String, dynamic>) throw _bad('with a $key that is no object', json);
  return value as Map<String, dynamic>?;
}

T _named<T extends Enum>(List<T> values, Object? word, Map<String, dynamic> json, String what) {
  final wanted = word is String ? word.replaceAll('_', '').toLowerCase() : null;
  for (final value in values) {
    if (value.name.toLowerCase() == wanted) return value;
  }
  throw _bad('with the unknown $what $word', json);
}

/// An agent's Porelo task: its machine, its project on Porelo and its name, which together open its terminal.
@immutable
class AnalysisTaskRef {
  /// Takes the three names.
  const AnalysisTaskRef({required this.machine, required this.project, required this.name});

  /// Reads `AnalysisTask`.
  factory AnalysisTaskRef.from(Map<String, dynamic> json) =>
      AnalysisTaskRef(machine: _text(json, 'machine'), project: _text(json, 'project'), name: _text(json, 'name'));

  /// The machine it runs on.
  final String machine;

  /// Its project on Porelo.
  final String project;

  /// Its name.
  final String name;

  @override
  bool operator ==(Object other) =>
      other is AnalysisTaskRef && other.machine == machine && other.project == project && other.name == name;

  @override
  int get hashCode => Object.hash(machine, project, name);
}

AnalysisTaskRef? _task(Map<String, dynamic> json, String key) {
  final task = _maybeObject(json, key);
  return task == null ? null : AnalysisTaskRef.from(task);
}

/// One repository a release names, with the tasks wanted there.
@immutable
class AnalysisReleaseRepository {
  /// Takes the values.
  const AnalysisReleaseRepository({required this.repository, required this.wanted});

  /// The repository's name.
  final String repository;

  /// The tasks wanted there.
  final int wanted;
}

/// The values the analysis's key stock is released with; the planner fills every one.
@immutable
class AnalysisReleaseRead {
  /// Takes the values.
  const AnalysisReleaseRead({
    required this.stock,
    required this.tasksWanted,
    required this.repositories,
    required this.wholeProject,
    required this.until,
  });

  /// Reads `AnalysisRelease`.
  factory AnalysisReleaseRead.from(Map<String, dynamic> json) {
    final until = _text(json, 'until');
    final tasks = _number(json, 'tasksWanted');
    if (tasks < 1) throw _bad('release of no task', json);
    return AnalysisReleaseRead(
      stock: _text(json, 'stock'),
      tasksWanted: tasks,
      repositories: [
        for (final each in _objects(json, 'releaseRepositories'))
          AnalysisReleaseRepository(repository: _text(each, 'repository'), wanted: _number(each, 'wanted')),
      ],
      wholeProject: _flag(json, 'wholeProject'),
      until: DateTime.tryParse(until) ?? (throw _bad('release with an unreadable until', json)),
    );
  }

  /// The stock's purpose, `planner/analysis/<id>`.
  final String stock;

  /// The stock's total of tasks.
  final int tasksWanted;

  /// The repositories the lanes work.
  final List<AnalysisReleaseRepository> repositories;

  /// Whether a task reads all repositories of the project.
  final bool wholeProject;

  /// The analysis's end as it will be, or null where the planner names none.
  final DateTime until;
}

/// One agent of an analysis.
@immutable
class AnalysisAgentRead {
  /// Takes the values.
  const AnalysisAgentRead({
    required this.name,
    required this.reviewer,
    required this.repositories,
    required this.wholeProject,
    required this.model,
    required this.live,
    required this.resultRevision,
    this.task,
  });

  /// Reads `AnalysisAgent`.
  factory AnalysisAgentRead.from(Map<String, dynamic> json) => AnalysisAgentRead(
    name: _text(json, 'name'),
    reviewer: switch (json['kind']) {
      'LANE' => false,
      'REVIEWER' => true,
      _ => throw _bad('agent of an unknown kind', json),
    },
    repositories: _texts(json, 'repositories'),
    wholeProject: _flag(json, 'wholeProject'),
    model: _text(json, 'model'),
    live: _named(AnalysisLive.values, json['live'], json, 'live state'),
    resultRevision: _number(json, 'resultRevision'),
    task: _task(json, 'task'),
  );

  /// Its name.
  final String name;

  /// Whether it is a whole-set reviewer rather than a lane's agent.
  final bool reviewer;

  /// The repositories its lane works.
  final List<String> repositories;

  /// Whether its task reads all repositories, read only.
  final bool wholeProject;

  /// Its model.
  final String model;

  /// Its live state.
  final AnalysisLive live;

  /// The revision its newest result is to, 0 before its first.
  final int resultRevision;

  /// Its task, null before its start.
  final AnalysisTaskRef? task;
}

/// One point of an agent's newest result, with the person's answer.
@immutable
class AnalysisPointRead {
  /// Takes the values.
  const AnalysisPointRead({
    required this.key,
    required this.agent,
    required this.kind,
    required this.standing,
    this.task,
    this.reason,
    this.revision,
    this.issue,
    this.issues = const [],
    this.plan,
    this.size,
    this.estimate,
    this.findingKind,
    this.blocks = false,
    this.text,
    this.proposalKind,
    this.repository,
    this.title,
    this.blocker,
  });

  /// Reads `AnalysisPoint`.
  factory AnalysisPointRead.from(Map<String, dynamic> json) => AnalysisPointRead(
    key: _text(json, 'key'),
    agent: _text(json, 'agent'),
    task: _task(json, 'task'),
    kind: _named(AnalysisPointKind.values, json['kind'], json, 'point kind'),
    standing: _named(AnalysisStanding.values, json['standing'], json, 'standing'),
    reason: _maybeText(json, 'reason'),
    revision: _maybeNumber(json, 'revision'),
    issue: _maybeText(json, 'issue'),
    issues: _texts(json, 'issues'),
    plan: _maybeText(json, 'plan'),
    size: _maybeText(json, 'size'),
    estimate: _maybeNumber(json, 'estimate'),
    findingKind: _maybeText(json, 'findingKind'),
    blocks: _flag(json, 'blocks'),
    text: _maybeText(json, 'text'),
    proposalKind: _maybeText(json, 'proposalKind'),
    repository: _maybeText(json, 'repository'),
    title: _maybeText(json, 'title'),
    blocker: _maybeText(json, 'blocker'),
  );

  /// The key an answer names.
  final String key;

  /// The agent that gave it.
  final String agent;

  /// That agent's task.
  final AnalysisTaskRef? task;

  /// What it is.
  final AnalysisPointKind kind;

  /// Where the person stands to it.
  final AnalysisStanding standing;

  /// Why the person rejected it.
  final String? reason;

  /// The revision an accepted proposal formed.
  final int? revision;

  /// The issue it is about, for an issue's analysis or a proposal.
  final String? issue;

  /// The issues a finding names.
  final List<String> issues;

  /// An issue's plan.
  final String? plan;

  /// A size.
  final String? size;

  /// An estimate in minutes.
  final int? estimate;

  /// A finding's kind: CONTRACT, OVERLAP, SCOPE or TIME.
  final String? findingKind;

  /// Whether a finding holds the acceptance until it is rejected.
  final bool blocks;

  /// A finding's or a proposal's words.
  final String? text;

  /// A proposal's kind.
  final String? proposalKind;

  /// A new issue's repository.
  final String? repository;

  /// A new issue's title.
  final String? title;

  /// A blocker a proposal adds or removes.
  final String? blocker;

  /// Whether the person still has to accept or reject it.
  bool get toDecide => standing == AnalysisStanding.open || standing == AnalysisStanding.inDiscussion;

  /// Whether it holds the acceptance now.
  bool get blocking => kind == AnalysisPointKind.finding && blocks && toDecide;

  /// The issues it names, each once: one for an issue's analysis or a proposal on one issue.
  List<String> get named => {?issue, ...issues}.toList();
}

/// Where a question to the person stands.
enum AnalysisQuestionStanding {
  /// Not answered yet.
  open,

  /// Discussed in the asking agent's console, not answered yet.
  inDiscussion,

  /// Answered.
  answered,
}

/// One choice a question offers.
@immutable
class AnalysisChoiceRead {
  /// Takes the values.
  const AnalysisChoiceRead({required this.id, required this.text, this.line = '', this.recommended = false});

  /// Reads one of `AnalysisQuestion.choices`.
  factory AnalysisChoiceRead.from(Map<String, dynamic> json) => AnalysisChoiceRead(
    id: _text(json, 'id'),
    text: _text(json, 'text'),
    line: _maybeText(json, 'line') ?? '',
    recommended: _flag(json, 'recommended'),
  );

  /// Its id, as an answer names it.
  final String id;

  /// What it says.
  final String text;

  /// The line under it; empty where it has none.
  final String line;

  /// Whether the asking agent recommends it.
  final bool recommended;
}

/// The person's answer to one question: a choice it offers, the person's own words, or both.
@immutable
class AnalysisQuestionAnswer {
  /// Takes the values.
  const AnalysisQuestionAnswer({required this.question, this.choice, this.words});

  /// Reads `AnalysisQuestionAnswer`.
  factory AnalysisQuestionAnswer.from(Map<String, dynamic> json) => AnalysisQuestionAnswer(
    question: _text(json, 'question'),
    choice: _maybeText(json, 'choice'),
    words: _maybeText(json, 'words'),
  );

  /// The question's key.
  final String question;

  /// The chosen choice's id, or null.
  final String? choice;

  /// The person's own words, or null.
  final String? words;

  /// As `AnalysisQuestionAnswer`.
  Map<String, Object> toJson() => {'question': question, 'choice': ?choice, 'words': ?words};

  @override
  bool operator ==(Object other) =>
      other is AnalysisQuestionAnswer && other.question == question && other.choice == choice && other.words == words;

  @override
  int get hashCode => Object.hash(question, choice, words);

  @override
  String toString() => 'AnalysisQuestionAnswer($question, $choice, $words)';
}

/// One question of an agent to the person.
@immutable
class AnalysisQuestionRead {
  /// Takes the values.
  const AnalysisQuestionRead({
    required this.key,
    this.agent = '',
    this.task,
    this.text = '',
    this.example = '',
    this.issues = const [],
    this.choices = const [],
    this.standing = AnalysisQuestionStanding.open,
    this.answer,
  });

  /// Reads `AnalysisQuestion`.
  factory AnalysisQuestionRead.from(Map<String, dynamic> json) => AnalysisQuestionRead(
    key: _text(json, 'key'),
    agent: _text(json, 'agent'),
    task: _task(json, 'task'),
    text: _text(json, 'text'),
    example: _maybeText(json, 'example') ?? '',
    issues: _texts(json, 'issues'),
    choices: List.unmodifiable(_objects(json, 'choices').map(AnalysisChoiceRead.from)),
    standing: _named(AnalysisQuestionStanding.values, json['standing'], json, 'standing'),
    answer: switch (_maybeObject(json, 'answer')) {
      null => null,
      final answer => AnalysisQuestionAnswer.from(answer),
    },
  );

  /// Its key.
  final String key;

  /// The asking agent.
  final String agent;

  /// The asking agent's task, or null where it has none now.
  final AnalysisTaskRef? task;

  /// The question.
  final String text;

  /// Its example; empty where it has none.
  final String example;

  /// The issues it is about.
  final List<String> issues;

  /// The choices it offers.
  final List<AnalysisChoiceRead> choices;

  /// Where it stands.
  final AnalysisQuestionStanding standing;

  /// The person's answer, once answered.
  final AnalysisQuestionAnswer? answer;

  /// Whether it is still open: not answered, discussed or not.
  bool get open => standing != AnalysisQuestionStanding.answered;
}

/// An open question of one agent to another.
@immutable
class AnalysisBetweenRead {
  /// Takes the values.
  const AnalysisBetweenRead({required this.key, required this.from, required this.to, required this.text});

  /// Reads `AnalysisBetween`.
  factory AnalysisBetweenRead.from(Map<String, dynamic> json) => AnalysisBetweenRead(
    key: _text(json, 'key'),
    from: _text(json, 'from'),
    to: _text(json, 'to'),
    text: _text(json, 'text'),
  );

  /// Its key.
  final String key;

  /// The agent that asks.
  final String from;

  /// The agent asked.
  final String to;

  /// The question.
  final String text;
}

/// One change the person's accepted proposals made.
@immutable
class AnalysisChange {
  /// Takes the values.
  const AnalysisChange({required this.revision, required this.line});

  /// The revision it formed.
  final int revision;

  /// What it changed.
  final String line;
}

/// An analysis as it stands.
@immutable
class AnalysisRead {
  /// Takes the values.
  const AnalysisRead({
    required this.id,
    required this.stories,
    required this.chat,
    required this.revision,
    required this.state,
    required this.bound,
    required this.release,
    required this.agents,
    required this.points,
    required this.questions,
    required this.between,
    required this.changes,
    this.stoppedBy,
    this.end,
    this.hours,
  });

  /// Reads `Analysis`.
  factory AnalysisRead.from(Map<String, dynamic> json) {
    final end = _maybeText(json, 'end');
    final stopped = json['stoppedBy'];
    final revision = _number(json, 'revision');
    return AnalysisRead(
      id: _text(json, 'analysis'),
      stories: _texts(json, 'stories'),
      chat: _text(json, 'chat'),
      revision: revision,
      state: _named(AnalysisState.values, json['state'], json, 'state'),
      stoppedBy: stopped == null ? null : _named(AnalysisBound.values, stopped, json, 'bound'),
      end: end == null ? null : DateTime.tryParse(end) ?? (throw _bad('with an unreadable end', json)),
      hours: _maybeNumber(json, 'hours'),
      bound: _number(json, 'bound'),
      release: AnalysisReleaseRead.from(_maybeObject(json, 'release') ?? (throw _bad('without its release', json))),
      agents: List.unmodifiable(_objects(json, 'agents').map(AnalysisAgentRead.from)),
      points: List.unmodifiable(_objects(json, 'points').map(AnalysisPointRead.from)),
      questions: List.unmodifiable(_objects(json, 'questions').map(AnalysisQuestionRead.from)),
      between: List.unmodifiable(_objects(json, 'between').map(AnalysisBetweenRead.from)),
      changes: List.unmodifiable([
        for (final each in _objects(json, 'changes'))
          AnalysisChange(revision: _number(each, 'revision'), line: _text(each, 'line')),
      ]),
    );
  }

  /// Its id.
  final String id;

  /// The stories it analyzes.
  final List<String> stories;

  /// Its chat.
  final String chat;

  /// Its revision, 1 at its start.
  final int revision;

  /// Its state.
  final AnalysisState state;

  /// Which bound stopped it, while it is stopped.
  final AnalysisBound? stoppedBy;

  /// When its time bound stops its agents; null before its start.
  final DateTime? end;

  /// How many hours its time bound gave it, as the planner names them; null where it names none.
  final int? hours;

  /// Its usage bound in tokens.
  final int bound;

  /// The release its next start, Extend or Analyze again draws on.
  final AnalysisReleaseRead release;

  /// Its agents.
  final List<AnalysisAgentRead> agents;

  /// The points of its agents' newest results.
  final List<AnalysisPointRead> points;

  /// Its questions to the person.
  final List<AnalysisQuestionRead> questions;

  /// Its open questions between agents.
  final List<AnalysisBetweenRead> between;

  /// The changes the person's answers made.
  final List<AnalysisChange> changes;

  /// The points still to decide.
  int get toDecide => points.where((point) => point.toDecide).length;

  /// The open questions to the person.
  int get questionsOpen => questions.where((question) => question.open).length;

  /// The agents in the order the view lists them: per repository, then the whole-set reviewers.
  List<AnalysisAgentRead> get lanes => agents.where((agent) => !agent.reviewer).toList();

  /// The whole-set reviewers.
  List<AnalysisAgentRead> get reviewers => agents.where((agent) => agent.reviewer).toList();
}

/// An analysis made, before its agents start.
@immutable
class AnalysisMadeRead {
  /// Takes the values.
  const AnalysisMadeRead({required this.id, required this.chat, required this.release});

  /// Reads `AnalysisMade`.
  factory AnalysisMadeRead.from(Map<String, dynamic> json) => AnalysisMadeRead(
    id: _text(json, 'analysis'),
    chat: _text(json, 'chat'),
    release: AnalysisReleaseRead.from(_maybeObject(json, 'release') ?? (throw _bad('without its release', json))),
  );

  /// Its id.
  final String id;

  /// Its chat.
  final String chat;

  /// Its release.
  final AnalysisReleaseRead release;
}

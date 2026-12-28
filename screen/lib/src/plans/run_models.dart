/// What the screen asks of a story's runs: their tasks, readings and findings, what a start offers and what a report
/// tells; and the choices a person makes over a proposal.
library;

import 'dart:convert';

import 'package:porelo_contracts_planner/planner.dart'
    show
        Finding,
        FindingSeverity,
        HeldIssue,
        IssueReadingRounds,
        IssueWork,
        IssueWorkReply,
        PassOverReason,
        PlanAssignment,
        PlanAssignmentChoice,
        PlanRepositoryWork,
        PlanWork,
        PlanWorkIssue,
        PlanWorkIssueReason,
        PlanWorkTask,
        PlanWorker,
        PlanningStartTask,
        ReadingChoice,
        ReadingReply,
        RunPlace,
        StoryWorkProposal,
        TaskEnded,
        TaskEventReply,
        TaskOutcome,
        TaskRefusal,
        TaskRole;

import 'story_work_order.dart';
import 'work_reply.dart';
import '../shared/task_role.dart';

/// What the screen asks of a story's run.
extension PlanWorkView on PlanWork {
  /// The record in one text: two records are the same work exactly when their texts are equal.
  String get basis => jsonEncode(this);

  /// The first recorded outcome requiring attention, if any.
  TaskEnded? get ended => endedBeside(const {});

  /// The first recorded outcome requiring attention, if any, but for the tasks [settled].
  TaskEnded? endedBeside(Set<PlanWorkTask> settled) => tasks
      .where((task) => !settled.contains(task))
      .map((task) => task.ended)
      .nonNulls
      .where((end) => !end.finished || end.unpushed > 0 || end.declaredStop)
      .firstOrNull;

  /// The mode of its first task; empty without one.
  String get mode => tasks.firstOrNull?.mode ?? '';

  /// The agent of its first task; empty without one.
  String get agent => tasks.firstOrNull?.agent ?? '';

  /// The model of its first task; empty without one.
  String get model => tasks.firstOrNull?.model ?? '';
}

/// What the screen asks of one recorded task; its identity is never inferred from its name.
extension PlanWorkTaskView on PlanWorkTask {
  /// Whether the planner served a place the screen refuses, which is shown as unreadable and never as a default.
  bool get placeUnreadable => place?.readable == false;

  /// Where the run works; null for a new task's own gate push, and where [placeUnreadable].
  RunPlace? get placeShown => placeUnreadable ? null : place;

  /// The held items that wait for the person, as Porelo's newest record of the task gave them; null where the planner
  /// read no record of the task, which is not none held. Shown, never judged.
  int? get heldCount => held == null || held! < 0 ? null : held;
}

/// What the screen asks of one issue's step in a story's run.
extension PlanWorkIssueView on PlanWorkIssue {
  /// The readings done; null for a number that is none.
  int? get roundsDone => validRound(rounds) ? rounds : null;

  /// The most readings its rule allows; null for a number that is none.
  int? get roundsAllowed => validRound(roundsMost, minimum: 1) ? roundsMost : null;
}

/// Whether an issue's durable [reason] asks for a person: `NONE` does not, nor `MANUAL`, an issue a person works.
bool planReasonNeedsAttention(String reason) =>
    reason.isNotEmpty && reason != PlanWorkIssueReason.none && reason != PlanWorkIssueReason.manual;

/// What the screen asks of the end of one task.
extension TaskEndedView on TaskEnded {
  /// Whether the task declared its work blocked or failed, which no finished run overrides.
  bool get declaredStop => outcome == TaskOutcome.blocked || outcome == TaskOutcome.failed;

  /// Why it ended and what it answered, as Porelo recorded them.
  String get reason => [why, answer].where((text) => text.isNotEmpty).join('\n');
}

/// The planner's word for a helper, the one kind of helper a start keeps or changes; a helper is no task and has no
/// role.
const planningHelper = 'HELPER';

/// What the screen asks of one proposed helper inside its repository's main task.
extension PlanAssignmentView on PlanAssignment {
  /// Whether it is of the planner's helper kind, the one a start may keep or change.
  bool get isHelper => kind == planningHelper;
}

/// What the screen asks of a repository's task and its proposed participants.
extension PlanRepositoryWorkView on PlanRepositoryWork {
  /// The agent of its main worker.
  String get agent => main.agent;

  /// The model of its main worker.
  String get model => main.model;

  /// The name of its task.
  String get task => main.name;

  /// What its task is told to do.
  String get workOrder => main.brief;
}

/// What the screen asks of the complete proposal for a start.
extension StoryWorkProposalView on StoryWorkProposal {
  /// The story's open issues the board holds back, such as by a blocker not done, each once with why; no task of the
  /// proposal names them.
  List<HeldIssue> get heldOnce {
    final seen = <String>{};
    return [
      for (final each in held)
        if (each.issue.isNotEmpty && seen.add(each.issue)) each,
    ];
  }

  /// The names of the repositories the release of the Start's stock has to name, held back issues' included.
  List<String> get releaseNames => [
    for (final each in releaseRepositories)
      if (each.repository.isNotEmpty) each.repository,
  ];

  /// The one issue the work is for, where its stock serves that issue alone; null for the work of a story.
  String? get issueAlone => issue?.isEmpty == true ? null : issue;

  /// The proposed issues, each with its repository.
  List<({String id, String repository})> get issues => [
    for (final repo in repositories)
      for (final issue in repo.issues) (id: issue, repository: repo.repository),
  ];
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

/// The work [proposed], with the main agents and the helpers' choices a person made, as a start sends it back. Where a
/// choice came from and what else the rule offers stay the planner's.
List<PlanRepositoryWork> chosenWork(
  List<PlanRepositoryWork> proposed, {
  Iterable<StoryWorkMainAgent> mains = const [],
  Iterable<StoryWorkChoice> helpers = const [],
}) => [
  for (final repo in proposed)
    PlanRepositoryWork(
      repository: repo.repository,
      issues: repo.issues,
      main: _chosenMain(repo.main, mains.where((each) => each.repository == repo.repository).firstOrNull),
      subAgents: [
        for (final sub in repo.subAgents)
          _chosenHelper(
            sub,
            helpers.where((each) => each.repository == repo.repository && each.name == sub.id).firstOrNull,
          ),
      ],
    ),
];

// The effort chosen is sent back as chosen; none is no effort, never the proposal's.
PlanWorker _chosenMain(PlanWorker main, StoryWorkMainAgent? chosen) => PlanWorker(
  name: main.name,
  role: main.role,
  agent: chosen?.agent ?? main.agent,
  model: chosen?.model ?? main.model,
  brief: main.brief,
  effort: chosen == null ? main.effort : chosen.effort,
);

PlanAssignment _chosenHelper(PlanAssignment sub, StoryWorkChoice? chosen) {
  final change = chosen?.choice == PlanAssignmentChoice.change ? chosen : null;
  return PlanAssignment(
    id: sub.id,
    issue: sub.issue,
    name: sub.name,
    kind: sub.kind,
    agent: change == null ? sub.agent : change.agent ?? '',
    model: change == null ? sub.model : change.model ?? '',
    workingState: sub.workingState,
    brief: sub.brief,
    choice: !sub.isHelper ? PlanAssignmentChoice.drop : chosen?.choice ?? sub.choice,
    effort: change == null ? sub.effort : change.effort,
  );
}

/// The reading limits [limits] names by their issue, as a start sends them; null for none.
List<IssueReadingRounds>? readingLimits(Map<String, int> limits) => limits.isEmpty
    ? null
    : [
        for (final MapEntry(key: issue, value: rounds) in limits.entries)
          IssueReadingRounds(issue: issue, rounds: rounds),
      ];

/// The reasons a row's Start may pass over; a blocked task said it cannot go on unless something changes.
const passOverReasons = {
  PassOverReason.nextStepUnavailable,
  PassOverReason.saveRefused,
  PassOverReason.stopped,
  PassOverReason.failed,
  PassOverReason.stoppedOnReport,
};

/// What the screen asks of one finding.
extension FindingView on Finding {
  /// The file, if given.
  String? get fileNamed => file?.isEmpty == true ? null : file;
}

/// What the screen asks of one issue's work.
extension IssueWorkView on IssueWork {
  /// The readings done; null when no reading record is known.
  int? get roundsDone => validRound(rounds) ? rounds : null;

  /// The most readings its rule allows; null when no reading record is known.
  int? get roundsAllowed => validRound(roundsMost, minimum: 1) ? roundsMost : null;

  /// BLOCKING first, NOTE next, then unknown severities; report order within each group.
  List<Finding> get orderedFindings {
    final all = findings ?? const <Finding>[];
    return [
      ...all.where((finding) => finding.severity == FindingSeverity.blocking),
      ...all.where((finding) => finding.severity == FindingSeverity.note),
      ...all.where((finding) => !_severities.contains(finding.severity)),
    ];
  }
}

const _severities = {FindingSeverity.blocking, FindingSeverity.note};

/// What the screen asks of one issue's work with its last findings, as a read of its own answers them.
extension IssueWorkReplyView on IssueWorkReply {
  /// Whether the reply supplied its findings, each of a severity the screen knows and with words.
  bool get findingsReported =>
      work.findings?.every((each) => _severities.contains(each.severity) && each.text.trim().isNotEmpty) ?? false;

  /// The last findings in reported order within blocking and remaining severities.
  List<Finding> get blockingFirst {
    final all = work.findings ?? const <Finding>[];
    return [
      ...all.where((each) => each.severity == FindingSeverity.blocking),
      ...all.where((each) => each.severity != FindingSeverity.blocking),
    ];
  }
}

/// The checks of the authoritative outcome of a reading decision.
extension ReadingReplyCheck on ReadingReply {
  /// Refuses an answer whose work or follow-ups the screen cannot act on, or that does not confirm the decision
  /// [choice] on [decided]: one more round reads the work again, a rework pushes it.
  void check(String decided, String choice) {
    checkFollowUps(revision, tasks, work);
    bool fits(TaskRole? role) => switch (choice) {
      ReadingChoice.oneMoreRound => role?.readsWork == true,
      ReadingChoice.rework => role?.pushesWork == true,
      _ => false,
    };
    if (issue.id != decided ||
        work.issues.any((step) => step.issue == decided && step.readingStopped) ||
        tasks.any((PlanningStartTask task) => !fits(task.role) || task.issues.single != decided)) {
      throw const FormatException('The reading answer does not confirm this decision.');
    }
  }
}

/// The checks of what a report of a task answers.
extension TaskEventReplyCheck on TaskEventReply {
  /// Refuses an answer whose work or still-valid follow-up offers the screen cannot act on.
  void check() => checkFollowUps(revision, tasks, work);
}

/// The checks of what Porelo refused a Start with, as the planner reports it: Porelo's name for the refusal, its
/// parameters and its words. The planner keeps any well-shaped name as given and judges none.
extension TaskRefusalView on TaskRefusal {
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

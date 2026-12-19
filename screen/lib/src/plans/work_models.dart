import 'package:flutter/foundation.dart';

import '../board/board_models.dart';
import '../shared/reading.dart';
import 'run_models.dart';
import 'work_reply.dart';

/// What the planner says of this computer's installation.
enum InstallationKind {
  /// The Matrix homeserver is installed; the planner makes plans.
  ready,

  /// The Matrix homeserver is not installed, or not completely; a story's tasks run without a plan.
  homeserverMissing,

  /// Cannot be read now; the planner makes no plan write.
  unreadable,
}

/// Whether this computer has what plans need, as the planner reads it from Porelo.
@immutable
class MachineInstallation {
  /// An installation with the Matrix homeserver, which makes plans.
  const MachineInstallation.ready() : kind = InstallationKind.ready, reason = '';

  /// An installation without the Matrix homeserver.
  const MachineInstallation.homeserverMissing() : kind = InstallationKind.homeserverMissing, reason = '';

  /// An installation that cannot be read, for [reason].
  const MachineInstallation.unreadable(this.reason) : kind = InstallationKind.unreadable;

  /// Reads the planner's `installation`; null where it is absent, so that a read that names none leaves the one named
  /// before standing; a kind the screen does not know hides no plan.
  static MachineInstallation? from(Object? json) {
    if (json is! Map<String, dynamic>) return null;
    return switch (json['kind']) {
      'HOMESERVER_MISSING' => const MachineInstallation.homeserverMissing(),
      'UNREADABLE' => MachineInstallation.unreadable(readText(json, 'reason')),
      _ => const MachineInstallation.ready(),
    };
  }

  /// Which it is.
  final InstallationKind kind;

  /// Under an unreadable installation, why it cannot be read; empty otherwise.
  final String reason;

  /// Whether plans need the Matrix homeserver this computer lacks.
  bool get plansNeedHomeserver => kind == InstallationKind.homeserverMissing;

  @override
  bool operator ==(Object other) => other is MachineInstallation && other.kind == kind && other.reason == reason;

  @override
  int get hashCode => Object.hash(kind, reason);

  @override
  String toString() => 'MachineInstallation.${kind.name}($reason)';
}

/// What the planner's runs know of one issue, apart from the issue the tracker holds.
@immutable
class IssueWork {
  /// Takes the issue's work; left at its defaults, an issue no run ever worked.
  const IssueWork(
    this.issue, {
    this.rounds,
    this.roundsMost,
    this.atWork = false,
    this.needsYou = false,
    this.readingStopped = false,
    this.noRunHere = false,
    this.attention = '',
    this.findings = const [],
    this.findingsReported = true,
  });

  /// Reads [map]; a record without its issue or with a flag of another form is no work.
  factory IssueWork.from(Map<String, dynamic> map) {
    final issue = map['issue'];
    if (issue is! String || issue.isEmpty) throw const FormatException('an issue\'s work names no issue');
    bool flag(String field) => switch (map[field]) {
      final bool value => value,
      _ => throw FormatException('the work of $issue does not say $field'),
    };
    return IssueWork(
      issue,
      rounds: validRound(map['rounds']) ? map['rounds'] as int : null,
      roundsMost: validRound(map['roundsMost'], minimum: 1) ? map['roundsMost'] as int : null,
      atWork: flag('atWork'),
      needsYou: flag('needsYou'),
      readingStopped: flag('readingStopped'),
      noRunHere: flag('noRunHere'),
      attention: readText(map, 'attention'),
      findings: readRecords(map['findings'], RunFinding.from),
      // Absent is how the planner says none.
      findingsReported: switch (map['findings']) {
        null => true,
        final List<dynamic> listed => listed.every((finding) => finding is Map<String, dynamic>),
        _ => false,
      },
    );
  }

  /// The issue's id.
  final String issue;

  /// The readings done and the most its rule allows; null when no reading record is known.
  final int? rounds, roundsMost;

  /// Whether a task works it now, whether the person must act on it, whether its reading stopped, and whether it
  /// stands in a working state no run of this planner works.
  final bool atWork, needsYou, readingStopped, noRunHere;

  /// Why the person must act, as the planner names it.
  final String attention;

  /// The last reading's findings, those that could be read.
  final List<RunFinding> findings;

  /// Whether every finding reported could be read; only then do no [findings] mean that there are none.
  final bool findingsReported;

  /// BLOCKING first, NOTE next, then unknown severities; report order within each group.
  List<RunFinding> get orderedFindings => [
    ...findings.where((finding) => finding.severity == 'BLOCKING'),
    ...findings.where((finding) => finding.severity == 'NOTE'),
    ...findings.where((finding) => !{'BLOCKING', 'NOTE'}.contains(finding.severity)),
  ];
}

/// One issue that needs a person, with what its run and its work say of it.
@immutable
class AttentionIssue {
  /// Joins what the board holds of [id], null for an issue no longer in the story, with its [work] and its step in the
  /// story's [run], which is the newer word where it speaks.
  AttentionIssue(this.id, {BoardIssue? issue, IssueWork? work, RunIssue? run})
    : repository = issue?.repository ?? '',
      title = issue?.title ?? '',
      state = issue?.state ?? '',
      parent = issue?.parent,
      rounds = run?.rounds ?? work?.rounds,
      roundsMost = run?.roundsMost ?? work?.roundsMost,
      readingStopped = run?.readingStopped ?? work?.readingStopped ?? false,
      attention = work?.attention ?? '';

  /// The issue's id, its repository, title and state as the board holds them.
  final String id, repository, title, state;

  /// The issue it is a part of, or null.
  final String? parent;

  /// The readings done and the most its rule allows; null when not reported.
  final int? rounds, roundsMost;

  /// Whether its reading stopped and waits for a decision.
  final bool readingStopped;

  /// Why it was raised, as the planner names it.
  final String attention;
}

/// What the runs of a project are, as of one board revision.
@immutable
class WorkRead {
  /// Takes the work read with the board at [revision].
  const WorkRead({
    required this.revision,
    this.frame = 0,
    this.unavailable,
    this.stories = const {},
    this.issues = const {},
    this.plan,
    this.installation,
    this.resavable = const {},
    this.rules,
  });

  /// The revision of the board the work was read with; it is joined to that board alone.
  final String revision;

  /// The stream's frame it stands at.
  final int frame;

  /// Why the work record cannot be read, in the planner's words; null while it can. Nothing is known of any run then.
  final String? unavailable;

  /// Each story's recorded run, by the story's id; one left out has none.
  final Map<String, StoryRun> stories;

  /// Each issue's work, by the issue's id; one left out has none.
  final Map<String, IssueWork> issues;

  /// The project's newest running plan, or null when none runs.
  final String? plan;

  /// What this computer has of what plans need; null when the planner did not say, which hides no plan.
  final MachineInstallation? installation;

  /// The held saves the run of a story saves again when the person asks, by the story's id; one left out has none.
  final Map<String, List<String>> resavable;

  /// A digest of the project's work rules, another one once they changed; null when the planner could not read them.
  final String? rules;

  /// The work of [issue]: an issue left out has none.
  IssueWork of(String issue) => issues[issue] ?? IssueWork(issue);

  /// [held] with the frame [data] of the stream's event `work` applied, or null when it does not follow [held], so the
  /// stream is opened again for a whole one. Frame 0 replaces all that was held.
  static WorkRead? applied(WorkRead? held, Map<String, dynamic> data) {
    final frame = data['frame'];
    final revision = data['revision'];
    if (frame is! int || frame < 0 || revision is! String || revision.isEmpty) {
      throw const FormatException('the work names no frame or no revision');
    }
    if (frame > 0 && (held == null || held.unavailable != null || frame != held.frame + 1)) return null;
    final unavailable = data['unavailable'];
    if (unavailable != null && unavailable is! String) {
      throw const FormatException('the work says in another form why it cannot be read');
    }
    final base = frame == 0 ? null : held;
    final stories = {...?base?.stories};
    final issues = {...?base?.issues};
    final resavable = {...?base?.resavable};
    for (final id in _ids(data['removedStories'])) {
      stories.remove(id);
      resavable.remove(id);
    }
    for (final id in _ids(data['removedIssues'])) {
      issues.remove(id);
    }
    for (final each in _records(data['stories'])) {
      final (story, work) = (each['story'], each['work']);
      if (story is! String || story.isEmpty || work is! Map<String, dynamic>) {
        throw const FormatException('a story\'s work names no story or no run');
      }
      stories[story] = StoryRun.from(work);
      resavable[story] = List.unmodifiable(_ids(each['resavable']));
    }
    for (final each in _records(data['issues'])) {
      final work = IssueWork.from(each);
      issues[work.issue] = work;
    }
    final plan = data['plan'];
    if (plan != null && plan is! String) throw const FormatException('the work names its plan in another form');
    final rules = data['rules'];
    if (rules != null && rules is! String) throw const FormatException('the work names its rules in another form');
    return WorkRead(
      revision: revision,
      frame: frame,
      unavailable: unavailable as String?,
      stories: Map.unmodifiable(stories),
      issues: Map.unmodifiable(issues),
      plan: plan as String? ?? base?.plan,
      installation: MachineInstallation.from(data['installation']) ?? base?.installation,
      resavable: Map.unmodifiable(resavable),
      rules: rules as String? ?? base?.rules,
    );
  }

  static List<String> _ids(Object? listed) {
    if (listed == null) return const [];
    if (listed is! List || listed.any((id) => id is! String)) {
      throw const FormatException('the work names what has none any more in another form');
    }
    return listed.cast<String>();
  }

  static List<Map<String, dynamic>> _records(Object? listed) {
    if (listed == null) return const [];
    if (listed is! List || listed.any((each) => each is! Map<String, dynamic>)) {
      throw const FormatException('the work lists something that is no record');
    }
    return listed.cast<Map<String, dynamic>>();
  }
}

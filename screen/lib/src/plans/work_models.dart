import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show Installation, InstallationKind, Issue, IssueWork, PlanWork, PlanWorkIssue, StoryWork, WorkFrame;

import '../shared/task_role.dart';
import 'run_models.dart';

/// Whether this computer has what plans need, as the planner reads it from Porelo; a kind the screen does not know
/// hides no plan.
extension InstallationView on Installation {
  /// Whether plans need the Matrix homeserver this computer lacks.
  bool get plansNeedHomeserver => kind == InstallationKind.homeserverMissing;

  /// Whether [other] says the same.
  bool same(Installation? other) => other != null && jsonEncode(other) == jsonEncode(this);
}

/// The work of [issue], which no run ever worked.
IssueWork noWorkOf(String issue) =>
    IssueWork(issue: issue, atWork: false, needsYou: false, readingStopped: false, noRunHere: false, attention: '');

/// One issue that needs a person, with what its run and its work say of it.
@immutable
class AttentionIssue {
  /// Joins what the board holds of [id], null for an issue no longer in the story, with its [work] and its step in the
  /// story's [run], which is the newer word where it speaks.
  AttentionIssue(this.id, {Issue? issue, IssueWork? work, PlanWorkIssue? run})
    : repository = issue?.repository ?? '',
      title = issue?.title ?? '',
      state = issue?.state ?? '',
      parent = issue?.parent,
      rounds = run?.roundsDone ?? work?.roundsDone,
      roundsMost = run?.roundsAllowed ?? work?.roundsAllowed,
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
  final Map<String, PlanWork> stories;

  /// Each issue's work, by the issue's id; one left out has none.
  final Map<String, IssueWork> issues;

  /// The project's newest running plan, or null when none runs.
  final String? plan;

  /// What this computer has of what plans need; null when the planner did not say, which hides no plan.
  final Installation? installation;

  /// The held saves the run of a story saves again when the person asks, by the story's id; one left out has none.
  final Map<String, List<String>> resavable;

  /// A digest of the project's work rules, another one once they changed; null when the planner could not read them.
  final String? rules;

  /// The work of [issue]: an issue left out has none.
  IssueWork of(String issue) => issues[issue] ?? noWorkOf(issue);

  /// [held] with [frame] of the stream's event `work` applied, or null when it does not follow [held], so the stream is
  /// opened again for a whole one. Frame 0 replaces all that was held.
  static WorkRead? applied(WorkRead? held, WorkFrame frame) {
    if (frame.frame < 0 || frame.revision.isEmpty) {
      throw const FormatException('the work names no frame or no revision');
    }
    if (frame.frame > 0 && (held == null || held.unavailable != null || frame.frame != held.frame + 1)) return null;
    final base = frame.frame == 0 ? null : held;
    final stories = {...?base?.stories};
    final issues = {...?base?.issues};
    final resavable = {...?base?.resavable};
    for (final id in frame.removedStories ?? const <String>[]) {
      stories.remove(id);
      resavable.remove(id);
    }
    (frame.removedIssues ?? const <String>[]).forEach(issues.remove);
    for (final told in frame.stories ?? const <StoryWork>[]) {
      if (told.story.isEmpty) throw const FormatException('a story\'s work names no story');
      for (final task in told.work.tasks) {
        task.role.check();
      }
      stories[told.story] = told.work;
      resavable[told.story] = told.resavable;
    }
    for (final work in frame.issues ?? const <IssueWork>[]) {
      if (work.issue.isEmpty) throw const FormatException('an issue\'s work names no issue');
      issues[work.issue] = work;
    }
    return WorkRead(
      revision: frame.revision,
      frame: frame.frame,
      unavailable: frame.unavailable,
      stories: Map.unmodifiable(stories),
      issues: Map.unmodifiable(issues),
      plan: frame.plan ?? base?.plan,
      installation: frame.installation ?? base?.installation,
      resavable: Map.unmodifiable(resavable),
      rules: frame.rules ?? base?.rules,
    );
  }
}

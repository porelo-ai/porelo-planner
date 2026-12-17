import 'package:flutter/widgets.dart';
import 'package:porelo_block/porelo_block.dart';

import 'client.dart';
import 'planning_board.dart';
import 'story_work_order.dart';

/// What the window does for a start the person pressed, once the planner's answer names its offer: it certifies the
/// key the planner draws for that start. The planner, not the window, starts the task.
typedef PlanningPress = Future<void> Function(
  PlanningSource source,
  String project,
  String story,
  PlanningTaskOrder task,
);

/// The agent and model a person chose for a discussion of an idea; a model of null is the planner's work rule's.
typedef PlanningDiscussionChoice = ({String agent, String? model});

/// Asks the person which agent and model discuss an idea in [project] of [source]; null where they turned it away.
typedef PlanningChooseDiscussion = Future<PlanningDiscussionChoice?> Function(PlanningSource source, String project);

/// A task the planner started, named by its container; never inferred from a prepared order.
class PlanningTaskStarted {
  const PlanningTaskStarted({required this.task, required this.container});

  final String task;
  final String container;
}

/// What the screen shows of a run, and what the window does with it.
abstract interface class PlanningTaskChanges {
  /// Why the window cannot open the task in [container] of [board]'s project now, or null when it can.
  String? unavailable(PlanningBoard board, String container);

  /// Opens the task in [container] of [board]'s project in the window.
  void open(PlanningBoard board, String container);
}

/// How the window shows a wizard of the screen's steps with its own wizard frame.
abstract interface class PlanningWizards {
  /// Shows [steps] and a review with a Change per step, redrawn on each of [changes], and ends with the button
  /// [startLabel] names, read on each redraw, which runs [start] and closes when it answers true; answers whether it
  /// was started. Cancel is offered while [canCancel] answers true.
  Future<bool> show(
    BuildContext context, {
    required String title,
    required List<BlockWizardStep> steps,
    required Listenable changes,
    required String Function() startLabel,
    required Future<bool> Function() start,
    required bool Function() canCancel,
  });
}

/// The agents and models a start may choose. A model is typed as it is named; agents come from the window.
abstract interface class PlanningAgents {
  /// The agents [source]'s provider offers a start.
  Future<BlockAgents> on(PlanningSource source);
}

/// What a start from a Needs you row asks of the window, held by the row's board before the screen was ever shown.
class PlanningStartHooks {
  /// Takes what the window does for a pressed start, the agents it may choose, the machines it may run on and, when the
  /// window has one, the wizard that shows its steps.
  const PlanningStartHooks({
    this.press,
    this.chooseDiscussion,
    required this.agents,
    required this.machines,
    required this.unavailableMachines,
    this.wizards,
  });

  /// What the window does for a start the person pressed; null where it does nothing.
  final PlanningPress? press;

  /// Asks the person which agent and model discuss an idea; null where the planner's work rule chooses.
  final PlanningChooseDiscussion? chooseDiscussion;

  /// The agents a start may choose.
  final PlanningAgents agents;

  /// The machines a start from a board may choose, each with the name the person knows it by, the board among them.
  final Map<PlanningBoard, String> Function(PlanningBoard board) machines;

  /// The machines that have not supplied a board's project, by name.
  final List<String> Function(PlanningBoard board) unavailableMachines;

  /// The window's wizard that shows Start work's steps, or null for the screen's own frame.
  final PlanningWizards? wizards;
}

/// Which list the planning screen shows: a project's board, its stories by what is left of them, one of its plans, or
/// every plan of the machine.
enum PlanningView {
  /// The board, its stories by state in columns.
  board,

  /// The stories by what is left to build of them.
  openWork,

  /// The plan: each agent's lane over time, with the issues placed on it.
  plan,

  /// Every plan the machine's planner keeps, of every project it plans, from which a plan is opened.
  plans,
}

/// Which stories the board shows by their open work; each value keeps the stories with at least one issue of it.
///
/// A state group gathers the workflow's states by what they mean, since a workflow names its states itself; a group
/// the workflow has no state for cannot be used, and the screen then falls back to no filter.
enum PlanningFilter {
  /// Stories with issues left to build.
  openWork,

  /// Stories with issues being built, in a working state of building.
  implementing,

  /// Stories with issues in analysis or estimation.
  analysis,

  /// Stories with issues an open issue blocks.
  blocked,

  /// Stories with issues waiting for the person's review, as the work rules define review.
  review,

  /// Stories with issues in the backlog.
  backlog,

  /// Stories with estimated issues.
  estimated,

  /// Stories with issues that are ideas.
  idea,
}

/// Where the screen stands: the board, a story, or one of its issues, on the provider that supplied it, with the
/// view and the board's filter it was reached from.
@immutable
class PlanningPlace {
  /// Takes the place; all absent is the board of the chosen project, unfiltered.
  const PlanningPlace({
    this.project,
    this.source,
    this.story,
    this.issue,
    this.view = PlanningView.board,
    this.filter,
    this.plan,
  });

  /// The project's name.
  final String? project;

  /// The provider's name supplying a story or issue.
  final String? source;

  /// The story opened, or null for the view.
  final String? story;

  /// The issue opened under [story], or null for the story itself.
  final String? issue;

  /// The view shown; on a story or an issue, the view it was opened from, to which the way back returns.
  final PlanningView view;

  /// The board's filter, or null to show every story; kept on a story or an issue for the way back.
  final PlanningFilter? filter;

  /// The plan opened from the machine's plans, by its id, or null for none named.
  final String? plan;

  /// This place with the fields given changed; a nullable field is given as a function, so it can be cleared.
  PlanningPlace copyWith({
    ValueGetter<String?>? project,
    ValueGetter<String?>? source,
    ValueGetter<String?>? story,
    ValueGetter<String?>? issue,
    PlanningView? view,
    ValueGetter<PlanningFilter?>? filter,
    ValueGetter<String?>? plan,
  }) => PlanningPlace(
    project: project == null ? this.project : project(),
    source: source == null ? this.source : source(),
    story: story == null ? this.story : story(),
    issue: issue == null ? this.issue : issue(),
    view: view ?? this.view,
    filter: filter == null ? this.filter : filter(),
    plan: plan == null ? this.plan : plan(),
  );

  @override
  bool operator ==(Object other) =>
      other is PlanningPlace &&
      other.project == project &&
      other.source == source &&
      other.story == story &&
      other.issue == issue &&
      other.view == view &&
      other.filter == filter &&
      other.plan == plan;

  @override
  int get hashCode => Object.hash(project, source, story, issue, view, filter, plan);

  @override
  String toString() =>
      'PlanningPlace(project: $project, source: $source, story: $story, issue: $issue, view: ${view.name}, '
      'filter: ${filter?.name}, plan: $plan)';
}

/// What the window does for the screen: where it stands, how it moves and what it opens.
///
/// It notifies its listeners when [place] changes.
abstract interface class PlanningHost implements Listenable {
  /// Where the screen stands now.
  PlanningPlace get place;

  /// Moves the screen to [place], kept in the window's history.
  void go(PlanningPlace place);

  /// Opens a web address in the person's browser.
  Future<void> openLink(Uri address);

  /// Opens Needs you, where a stopped reading is decided.
  void openNeedsYou();
}

/// What a window may also do for the screen: put the person's forge token into the vault of the machine whose
/// planner refused the board for it.
///
/// Optional: the screen finds it by `host is PlanningForgeAccess` and offers nothing to a host without it.
abstract interface class PlanningForgeAccess {
  /// Puts the person's token for [address], a forge's https origin, into the vault of [provider], the machine whose
  /// planner refused with `NoForgeAccess`, asking the person for it where none is kept there.
  ///
  /// Answers whether a token now stands there; the screen reads the board again only after `true`.
  Future<bool> handOnForgeToken({required String provider, required String address});
}

/// What a window may also do for the screen: open its own page of the machine whose planner holds a plan, where the
/// person lifts a hold of the account's starts, or that page's entry of the machine's installation, where the person
/// takes the step from the minimal installation to the full one.
///
/// Optional: the screen finds it by `host is PlanningMachinePage` and offers no way there to a host without it.
abstract interface class PlanningMachinePage {
  /// The [openMachinePage] section of the machine's Installation entry.
  static const installation = 'installation';

  /// Opens the window's page of [provider], the machine whose planner the screen shows; answers whether the window
  /// lists that machine and opened its page.
  ///
  /// [section] names the entry of that page to open: null opens the page as it opens, [installation] its
  /// Installation entry.
  bool openMachinePage({required String provider, String? section});
}

/// What a window may also do for the screen: open the Porelo-Vault of the machine whose planner said it is locked.
///
/// Optional: the screen finds it by `host is PlanningVaultUnlock` and offers no unlock to a host without it. The
/// screen asks the planner nothing after an unlock: the planner notices it by itself and reads the board again.
abstract interface class PlanningVaultUnlock {
  /// Opens the window's unlock of the Porelo-Vault on [provider], the machine whose planner said its vault is locked.
  ///
  /// Answers whether the vault is open now; the screen then shows that the planner reads the board again.
  Future<bool> unlockVault({required String provider});
}

import 'deputy_answer.dart';
import 'deputy_report.dart';
import 'work_models.dart';
import 'analysis_release.dart';
import 'analysis_source.dart';
import 'board_runs.dart';
import '../board/board_models.dart' show StateView;

import 'dart:async';
import 'dart:math' show max;

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        AnalysisState,
        ChosenAnalysis,
        ChosenAnalysisAgent,
        FindingSeverity,
        Issue,
        IssueWorkReply,
        PassOver,
        PlanOffer,
        PlanRepositoryWork,
        PlanningStartTask,
        StartedTask,
        StartedTaskState,
        Story,
        StoryWorkProposal,
        StoryWorkReply,
        StoryWorkRequest,
        TaskEnded,
        TaskRefusal,
        WorkRule;

import '../shared/client.dart';
import 'analysis_models.dart';
import 'run_models.dart';
import '../shared/reading.dart';
import 'plan_keys.dart';
import 'plan_release.dart';
import '../board/planning_board.dart';
import '../board/story_issue_counts.dart';
import 'story_work_order.dart';
import 'task_runs.dart';
import 'work_rule.dart';
import 'planner_source.dart';
import 'start_hooks.dart';
import '../shared/run_worker.dart';
import '../shared/task_role.dart';

/// The planner's answer of the starts of an order keeps the tasks it started alongside the one Porelo refused.
class StoryWorkTask {
  /// The task of [order] whose start the planner answered with [start]; [problem] says a refused one in words.
  StoryWorkTask(this.order, this.start, {this.problem});

  /// The task as the planner offered it.
  final PlanningStartTask order;

  /// What became of the planner's start of it.
  final StartedTask start;

  /// Why its start was refused, in words for the person, or null.
  final String? problem;

  /// The task started, named by its container, or null while it is not started.
  PlanningTaskStarted? get started => switch (start) {
    StartedTask(state: StartedTaskState.started, container: final container?) => PlanningTaskStarted(
      task: container,
      container: container,
    ),
    _ => null,
  };

  /// The refusal of its start, or null.
  TaskRefusal? get refusal => start.refusal;
}

/// What the planner proposes for one entry of Who, the task of a repository or an agent of an analysis: its name, the
/// agent, model and effort, and every agent the rule offers it with its model.
typedef StoryWorkOffered = ({String name, String agent, String model, String? effort, List<PlanOffer> offers});

/// A proposal and start bound to one watched machine and board revision.
class StoryWork extends ChangeNotifier {
  /// Captures the initial source and the watched alternatives for the same project.
  StoryWork(
    this.board,
    this.story,
    this.to, {
    this.press,
    required this.agentChoices,
    Map<ProjectBoard, String>? machines,
    this.unavailableMachines = const [],
    this.issues,
    this.passOver,
    this.keys,
  }) : backend = board.runs.planner,
       project = board.project,
       revision = board.snapshot?.revision ?? '',
       machines = machines ?? {board: board.runs.planner.label},
       analyzes = _rulesAnalysis(board, to) {
    _stopFollowing = board.follow(_changed);
  }

  /// The currently chosen machine's board.
  ProjectBoard board;

  /// The story being started, as reported by this source.
  Story story;

  /// The selected working state.
  String to;

  /// The story's issues the work is for, as a move of those issues chose them; null for the story's own work.
  final List<String>? issues;

  /// The reason of one issue this start answers from its Needs you row, or null for a start from the story.
  final PassOver? passOver;

  /// Where the plan's keys are certified once the planner took the order; null where the window certifies none, and
  /// then the order asks for no end.
  final PlanKeys? keys;

  /// The least time from now to the end proposed: the minutes left are the building's alone, and the readings and the
  /// reworks after it need keys that still hold.
  static const leastEnd = Duration(hours: 8);

  /// The latest end of the work as typed, in local time as `yyyy-MM-dd HH:mm`; proposed from the story's minutes left,
  /// and at least [leastEnd] from now.
  String untilText = '';

  /// The most tasks the work may start, as typed; empty while the proposal stands.
  String tasksText = '';

  bool _untilTyped = false;

  /// Whether the end proposed is earlier than [leastEnd] from now, as no release may hold longer.
  bool endCut = false;

  /// Watched providers of this project, labeled by their machine identities.
  final Map<ProjectBoard, String> machines;

  /// Watched machines that have not supplied this project's planning.
  final List<String> unavailableMachines;

  /// What the window does for a task the person works with, once the planner's answer names it; null for nothing.
  final PlanningPress? press;

  /// Where the agents a start may choose come from.
  final PlanningAgents agentChoices;

  /// The project name sent to the chosen machine.
  String project;

  /// The opaque board revision used by this proposal.
  String revision;

  /// The chosen machine's backend.
  PlannerSource backend;

  /// The daemon's proposal, once supplied.
  StoryWorkProposal? proposal;

  /// Whether [board]'s rule of the working state [state] makes an analysis.
  static bool _rulesAnalysis(ProjectBoard board, String state) => board.runs.rules?.of(state)?.analyzes ?? false;

  /// Whether the working state chosen asks for an analysis in place of tasks: as the proposal says, and until it is read
  /// as the state's work rule does.
  bool analyzes;

  /// The analysis the last start made, once its keys are released; null for none.
  String? analysis;

  /// The most hours the analysis runs, as typed; the proposal's until the person changes it.
  String hoursText = '';

  /// The most million tokens the analysis uses for each issue, as typed; the proposal's until the person changes it.
  String tokensText = '';

  /// The end of the release of an analysis's keys: its hours from the moment they were proposed or typed, never past the
  /// latest end a release may have.
  DateTime? _analysisEnd;

  /// The entries of Who as the proposal names them: each repository's task, or each agent of the analysis; none before
  /// it is read.
  List<StoryWorkOffered> get offered => _offeredBy(proposal);

  static List<StoryWorkOffered> _offeredBy(StoryWorkProposal? proposal) => [
    if (proposal?.analysis case final analysis?)
      for (final each in analysis.agents)
        (name: each.name, agent: each.agent, model: each.model, effort: each.effort, offers: each.offered)
    else
      for (final repo in proposal?.repositories ?? const <PlanRepositoryWork>[])
        (
          name: repo.repository,
          agent: repo.main.agent,
          model: repo.main.model,
          effort: repo.main.effort,
          offers: repo.main.offers,
        ),
  ];

  /// The story's open issues the analysis analyzes: of those chosen, the ones no person works and nothing holds back.
  List<Issue> get analyzedIssues {
    final proposal = this.proposal;
    if (proposal == null) return const [];
    final left = {...proposal.manual, for (final held in proposal.heldOnce) held.issue};
    final story = board.stories.where((each) => each.id == this.story.id).firstOrNull ?? this.story;
    return [
      for (final issue in story.issues)
        if (!left.contains(issue.id) &&
            (issues?.contains(issue.id) ?? true) &&
            board.state(issue.state)?.kind != 'CLOSED')
          issue,
    ];
  }

  /// The hours typed, or null where they are no whole number from 1 to [analysisHoursMost].
  int? get hours {
    final value = int.tryParse(hoursText.trim());
    return value != null && value >= 1 && value <= analysisHoursMost ? value : null;
  }

  // Twelve digits of millions stay within the 64 bits the planner counts tokens in.
  static final _millions = RegExp(r'^[0-9]{1,12}(?:\.[0-9]{1,6})?$');

  /// The tokens for each issue the million typed stand for, or null where they are no number above 0 the planner takes.
  int? get tokensPerIssue {
    final typed = tokensText.trim();
    if (!_millions.hasMatch(typed)) return null;
    final [whole, ...rest] = typed.split('.');
    final tokens = int.parse(whole) * 1000000 + int.parse((rest.firstOrNull ?? '').padRight(6, '0'));
    return tokens > 0 ? tokens : null;
  }

  /// [tokens] in millions, as the person types them.
  static String millionTokens(int tokens) {
    final part = '${tokens % 1000000}'.padLeft(6, '0').replaceFirst(RegExp(r'0+$'), '');
    return '${tokens ~/ 1000000}${part.isEmpty ? '' : '.$part'}';
  }

  /// Keeps the hours as the person typed them.
  void setHours(String value) {
    if (!current || busy) return;
    hoursText = value;
    _hoursTyped = true;
    _endAnalysis();
    _changed();
  }

  /// Keeps the million tokens for each issue as the person typed them.
  void setTokens(String value) {
    if (!current || busy) return;
    tokensText = value;
    _tokensTyped = true;
    _changed();
  }

  void _endAnalysis() => _analysisEnd = switch (hours) {
    final hours? => keys?.endIn(Duration(hours: hours)),
    null => null,
  };

  /// The explicitly selected involvement mode.
  String? mode;

  /// The person's comment for the tasks, as typed; empty for none.
  String comment = '';

  bool _hoursTyped = false;
  bool _tokensTyped = false;
  bool _commentTyped = false;

  /// The entries of Who whose agent the person chose.
  final _chosen = <String>{};

  /// What the person chose for those entries before the proposal asked for now, kept over one that is refused.
  final _kept = <String, StoryWorkMainAgent>{};

  /// Lets another machine or working state propose everything anew but the end.
  void _forgetChoices() {
    _hoursTyped = _tokensTyped = _commentTyped = false;
    _chosen.clear();
    _kept.clear();
  }

  /// What the person found, as typed, for a rework from outside its reading.
  String findings = '';

  /// The planner's words when it refused the last start for findings it needs (ReworkNeedsFindings), until the person
  /// changes them; null otherwise.
  String? findingsRefused;

  /// The most characters the person's findings hold, as the planner takes them.
  static const mostFindings = 4000;

  /// Whether this start reworks an issue from outside the readings whose blocking findings lead to [to], such as a
  /// story dropped from Review onto Reworking: no reading's findings stand for it, so it works from the person's.
  bool get needsFindings {
    // The planner's own judgment, on the board as it stood at the start, outweighs the screen's.
    if (findingsRefused != null) return true;
    if (analyzes) return false;
    final work = board.runs.rules?.rules ?? const <WorkRule>[];
    if (!work.any((rule) => rule.blocked == to)) return false;
    final chosen = proposal == null ? issues : [for (final repository in proposal!.repositories) ...repository.issues];
    final story = board.stories.where((each) => each.id == this.story.id).firstOrNull ?? this.story;
    return story.issues.where((issue) => chosen == null || chosen.contains(issue.id)).any((issue) {
      if (issue.state == to) return false;
      return work.where((rule) => rule.state == issue.state).firstOrNull?.blocked != to;
    });
  }

  /// Why the findings do not permit a start, or null when they do or none are asked.
  String? get findingsProblem {
    if (!needsFindings) return null;
    if (findingsRefused case final refused?) return refused;
    if (findings.trim().isEmpty) return 'Say what you found: the rework works from it.';
    if (findings.runes.length > mostFindings) return 'At most $mostFindings characters.';
    return null;
  }

  /// Retains the person's findings as typed.
  void setFindings(String value) {
    if (current && !busy) {
      findings = value;
      findingsRefused = null;
      _changed();
    }
  }

  /// The overall reading limit retained as text for validation.
  String rounds = '';

  /// Explicit per-issue reading limits.
  final Map<String, String> issueRounds = {};

  /// The main agent and model selected per repository.
  final Map<String, StoryWorkMainAgent> repositories = {};

  /// Installed agents reported by the chosen machine.
  List<BlockAgent> agents = [];

  /// Why an installed agent cannot be used on the chosen machine, by its name, in the window's words: it is named and
  /// not offered, and the work starts with any other.
  Map<String, String> unlisted = const {};

  /// Per repository, why the agent preselected is not the proposal's, in words shown above the choice.
  final Map<String, String> passedOver = {};

  /// The current refusal or incomplete-answer explanation.
  String? problem;

  /// Whether the proposal or start is awaiting its answer.
  bool busy = false;

  /// Whether a submitted start has not answered yet; its machine cannot change.
  bool starting = false;

  /// Keeps the checked arguments even when only part of the order starts.
  List<StoryWorkTask> tasks = const [];

  List<(PlanningStartTask, PlanningTaskStarted)> get startedTasks => List.unmodifiable([
    for (final task in tasks)
      if (task.started case final started?) (task.order, started),
  ]);
  bool _disposed = false;
  int _generation = 0;
  late VoidCallback _stopFollowing;

  /// Attaches a view while this form exists, with disposal-safe cancellation.
  VoidCallback follow(VoidCallback listener) {
    if (_disposed) return () {};
    addListener(listener);
    return () {
      if (!_disposed) removeListener(listener);
    };
  }

  /// Whether the form can still use its captured board revision.
  bool get sourceCurrent =>
      !_disposed &&
      !board.isDisposed &&
      revision.isNotEmpty &&
      identical(board.runs.planner, backend) &&
      board.project == project &&
      board.live &&
      board.snapshot?.complete == true &&
      board.snapshot?.revision == revision;

  /// Whether the selected story and target exist on the captured source.
  bool get current =>
      sourceCurrent && board.stories.any((each) => each.id == story.id) && (board.state(to)?.startsWork ?? false);

  /// The latest end typed, or null where none is typed or it is no date and time of the form.
  DateTime? get until => planEndFrom(untilText);

  /// Whether the project's work rules let a reading follow the working state chosen. While the rules are not known
  /// nothing starts, and a reading is taken to follow.
  bool get readingFollows {
    final rules = board.runs.rules;
    if (rules == null) return true;
    final rule = rules.of(to);
    return rule?.then != null || rule?.blocked != null;
  }

  /// The number of tasks proposed from the steps before: the first tasks, those of issues held back, and, where a
  /// reading follows, for each open issue an agent works one reading and, for each further round, a rework and a
  /// reading.
  ReleaseProposal? get tasksProposed {
    final proposal = this.proposal;
    if (proposal == null) return null;
    final most = _rounds(rounds) ?? proposal.readingRounds;
    int roundsOf(String issue) => _rounds(issueRounds[issue] ?? '') ?? most;
    return ReleaseProposal.of(
      first: proposal.repositories.length,
      held: proposal.heldOnce.length,
      rounds: [
        if (readingFollows) ...[
          for (final issue in proposal.issues) roundsOf(issue.id),
          for (final held in proposal.heldOnce) roundsOf(held.issue),
        ],
      ],
    );
  }

  /// The most tasks the work may start: as typed, else as proposed; null where the typed text is no whole number from
  /// 1 to 1000.
  int? get tasksMost => tasksText.trim().isEmpty ? tasksProposed?.tasks : releaseTasksFrom(tasksText);

  /// The one issue the work is for, where its stock serves that issue alone, as the planner says; null for a story's.
  String? get issueAlone => proposal?.issueAlone;

  /// The words after `Work on`: the issue's where the work is for one issue alone, else the story's.
  String get workWords {
    if (analyzes) return 'the ${analysisWorkWords([(story.id, story.title)])}';
    final issue = issueAlone;
    if (issue == null) return storyWorkWords(story.title);
    final title = story.issues.where((each) => each.id == issue).firstOrNull?.title ?? '';
    return issueWorkWords(issue, title);
  }

  /// What the person releases with Start, or null where the end or the number are not taken yet.
  PlanRelease? get release {
    final proposal = this.proposal;
    final (end, tasks) = analyzes ? (_analysisEnd, proposal?.analysis?.agents.length) : (until, tasksMost);
    if (end == null || tasks == null || proposal == null) return null;
    return PlanRelease(
      work: workWords,
      repositories: proposal.releaseNames,
      wholeProject: proposal.wholeProject,
      tasks: tasks,
      until: end,
    );
  }

  /// The release as [release] forms it, while no end is set or the number typed is none: each of them that is not
  /// set stands for none and is never shown or signed; null where the proposal is not known or [release] stands.
  PlanRelease? get releaseUnset {
    final proposal = this.proposal;
    if (release != null || proposal == null || analyzes) return null;
    return PlanRelease(
      work: workWords,
      repositories: proposal.releaseNames,
      wholeProject: proposal.wholeProject,
      tasks: tasksMost ?? 0,
      until: until ?? DateTime.fromMillisecondsSinceEpoch(0),
    );
  }

  /// Why the end or the number cannot be released, in words, or null when they can or none is asked.
  String? get untilProblem {
    final keys = this.keys;
    if (analyzes) return _analysisLimitsProblem;
    if (keys == null) return null;
    final end = until;
    if (untilText.trim().isNotEmpty && end == null) return 'Write the latest end as year-month-day hour:minute.';
    if (keys.releaseEndProblem(end) case final problem?) return problem;
    if (tasksMost == null) return 'The most tasks must be a whole number from 1 to $releaseTasksMost.';
    return release?.workProblem;
  }

  String? get _analysisLimitsProblem {
    final keys = this.keys;
    if (keys == null) return 'This window cannot release keys, so no agent is started.';
    if (hours == null) return 'The hours must be a whole number from 1 to $analysisHoursMost.';
    if (tokensPerIssue == null) return 'The million tokens per issue must be a number above 0.';
    return keys.releaseEndProblem(_analysisEnd) ?? release?.workProblem;
  }

  /// Keeps the latest end as the person typed it.
  void setUntil(String value) {
    if (!current || busy) return;
    untilText = value;
    _untilTyped = true;
    _changed();
  }

  /// Keeps the most tasks as the person typed it; empty takes the proposal again.
  void setTasks(String value) {
    if (!current || busy) return;
    tasksText = value;
    _changed();
  }

  /// The agent the window listed by [name], or null when it listed none by that name.
  BlockAgent? _listed(String name) => agents.where((each) => each.name == name).firstOrNull;

  /// Why the window says [name] cannot work on the machine, or null when it does not say so.
  String? _unready(String name) => switch (_listed(name)) {
    null => unlisted[name] ?? 'this machine does not list it as installed',
    final listed => listed.unready,
  };

  /// Why [name] cannot work on the machine, in the window's words, or null when it can or the window cannot say. Where
  /// the planner offered agents to choose from, an agent the window does not list cannot work there either. Whether an
  /// agent followed by the window's sign-in is signed in is that sign-in's to say, as the list was read before it.
  String? unreadyWhy(String name) {
    final offering = offered.any((each) => each.offers.isNotEmpty);
    final why = offering || unlisted.containsKey(name) ? _unready(name) : _listed(name)?.unready;
    return why != null && _signIns.containsKey(name) && _saysNotSignedIn.hasMatch(why) ? null : why;
  }

  // The window gives its reason in words alone, so a missing sign-in is known by them.
  static final _saysNotSignedIn = RegExp('not signed in', caseSensitive: false);

  /// Keeps the proposal's agent for [entry] where it can work on the machine, else preselects the first agent the rule
  /// offers that can, with its offered model, or none, and says which were passed over and why.
  void _preselect(StoryWorkOffered entry) {
    // An older planner offers no list, so its proposal stands as it did.
    if (entry.offers.isEmpty || _unready(entry.agent) == null) return;
    final candidates = [
      PlanOffer(agent: entry.agent, model: entry.model),
      ...entry.offers.where((offer) => offer.agent != entry.agent),
    ];
    final passed = <String>[];
    for (final offer in candidates) {
      final why = _unready(offer.agent);
      if (why == null) {
        repositories[entry.name] = StoryWorkMainAgent(
          repository: entry.name,
          agent: offer.agent,
          model: offer.model.trim(),
          effort: entry.effort,
        );
        passedOver[entry.name] =
            'Preselected ${planningShown(offer.agent)}, the first agent the rule offers that can work there. '
            'Passed over: ${passed.join('; ')}.';
        return;
      }
      passed.add('${planningShown(offer.agent)}, ${planningShown(why, multiline: false)}');
    }
    repositories[entry.name] = StoryWorkMainAgent(repository: entry.name, agent: '', model: '');
    passedOver[entry.name] = 'No agent the rule offers can work there, so none is preselected: ${passed.join('; ')}.';
  }

  /// What is proposed for the entry [name] of Who, or null when nothing is.
  StoryWorkOffered? _proposed(String name) => offered.where((each) => each.name == name).firstOrNull;

  /// Whether [entry] can still go to [agent]: one its rule offers, or one the window lists where the rule offers none.
  bool _offers(StoryWorkOffered entry, String agent) =>
      agent == entry.agent ||
      (entry.offers.isEmpty ? _listed(agent) != null : entry.offers.any((offer) => offer.agent == agent));

  /// The model the proposal offers [agent] for [entry], or empty when it offers none.
  static String _offeredModel(StoryWorkOffered? entry, String agent) {
    if (entry == null) return '';
    if (agent == entry.agent) return entry.model.trim();
    return entry.offers.where((offer) => offer.agent == agent).firstOrNull?.model.trim() ?? '';
  }

  /// The proposed effort for [agent]: kept where the agent lists it or its efforts are unknown, else none.
  String? _effortFor(String agent, String? proposed) {
    final efforts = _listed(agent)?.efforts;
    return proposed == null || efforts == null || efforts.contains(proposed) ? proposed : null;
  }

  /// Whether [agent] takes no model, as the planner's machine lists it.
  bool takesNoModel(String? agent) => agent != null && (proposal?.noModel.contains(agent) ?? false);

  /// Why [what]'s agent, model or effort cannot start, or null when they can.
  String? _assignmentProblem(String what, String? agent, String? model, String? effort) {
    if (agent == null || agent.isEmpty) return 'Choose an agent for $what.';
    if (unreadyWhy(agent) case final unready?) {
      final end = _listed(agent) == null && !unready.trimRight().endsWith('.') ? '.' : '';
      return '${planningShown(agent)} cannot work there: ${planningShown(unready)}$end';
    }
    if (!takesNoModel(agent)) {
      if (model == null || model.trim().isEmpty) return 'Choose a model for $what.';
      if (model.contains(RegExp(r'[\r\n\u2028\u2029]'))) return 'The model for $what must be one line.';
    }
    if (!_soundEffort(effort)) return 'The effort for $what must be one line of at most 128 characters.';
    return null;
  }

  /// Why the chosen agents, models and efforts cannot start, in words, or null when they can.
  String? get whoProblem {
    final proposal = this.proposal;
    if (proposal == null) return 'The planner has not proposed the work yet.';
    return offered.map((entry) => entryProblem(entry.name)).nonNulls.firstOrNull ??
        _signIns.values.map((each) => each.holds).nonNulls.firstOrNull;
  }

  /// The window's sign-in of each different agent chosen, by the agent's name.
  final _signIns = <String, BlockSignIn>{};

  /// The window's sign-in of the agent chosen for the entry [name], or null where it has none or an entry before it
  /// shows it already.
  BlockSignIn? signInOf(String name) {
    final agent = repositories[name]?.agent;
    final first = offered.where((each) => repositories[each.name]?.agent == agent).firstOrNull;
    return first?.name == name ? _signIns[agent] : null;
  }

  /// Follows each agent chosen with a sign-in of its own and lets go of those no longer chosen. Never called while a
  /// page builds.
  void _followAgents() {
    final chosen = {
      if (!_disposed && proposal != null)
        for (final main in repositories.values)
          if (main.agent.isNotEmpty) main.agent,
    };
    for (final gone in _signIns.keys.where((agent) => !chosen.contains(agent)).toList()) {
      _signIns.remove(gone)!
        ..removeListener(_changed)
        ..dispose();
    }
    for (final agent in chosen.where((agent) => !_signIns.containsKey(agent))) {
      final signIn = agentChoices.signIn(backend);
      if (signIn == null) return;
      _signIns[agent] = signIn
        ..addListener(_changed)
        ..follow(agent, label: _listed(agent)?.words);
    }
  }

  /// Why the agent, model and effort chosen for the entry [entry] of Who cannot start, in words, or null when they can.
  String? entryProblem(String entry) {
    final name = planningShown(entry);
    // Any role the rule offers is one the planner's work rules define.
    final repo = proposal?.repositories.where((each) => each.repository == entry).firstOrNull;
    if (repo != null && !repo.main.role.readable) return 'The planner proposed no main agent for $name.';
    final main = repositories[entry];
    if (main == null) return 'Choose the agent for $name.';
    return _assignmentProblem(name, main.agent, main.model, main.effort);
  }

  /// Why the reading rounds cannot start, in words, or null when they can.
  String? get readingProblem {
    if (analyzes || !readingFollows) return null;
    if (_rounds(rounds) == null) return 'The most reading rounds must be a whole number from 1 to 10.';
    for (final each in issueRounds.entries) {
      if (each.value.isNotEmpty && _rounds(each.value) == null) {
        return 'The reading rounds of ${planningShown(each.key)} must be a whole number from 1 to 10.';
      }
    }
    return null;
  }

  /// An effort typed empty is none.
  static String? _chosenEffort(String typed) => typed.trim().isEmpty ? null : typed;

  /// Whether an effort may reach Start: none, or one line of at most 128 characters.
  static bool _soundEffort(String? effort) =>
      effort == null ||
      effort.runes.length <= 128 && !RegExp(r'[\u0000-\u001F\u007F-\u009F\u2028\u2029]').hasMatch(effort);

  static int? _rounds(String text) {
    final value = int.tryParse(text);
    return value != null && value >= 1 && value <= 10 ? value : null;
  }

  /// Whether every required choice and source fact permits a start.
  bool get canStart =>
      current &&
      !busy &&
      problem == null &&
      tasks.isEmpty &&
      proposal != null &&
      offered.isNotEmpty &&
      board.runs.startUnavailable(story, passOver: passOver) == null &&
      (analyzes || proposal!.modes.contains(mode) && ['UNATTENDED', 'AGENT'].contains(mode)) &&
      repositories.length == offered.length &&
      whoProblem == null &&
      readingProblem == null &&
      findingsProblem == null &&
      untilProblem == null;

  /// The daemon's action-specific label, or a count from its proposed tasks.
  String get startLabel => proposal == null
      ? 'Start work'
      : analyzes
      ? 'Start ${offered.length} ${offered.length == 1 ? 'task' : 'tasks'}'
      : proposal!.repositories.length == 1
      ? 'Start $to'
      : 'Start ${proposal!.repositories.length} ${proposal!.repositories.length == 1 ? 'task' : 'tasks'}';

  /// Reads the proposal and agent list from the same captured machine.
  Future<void> load() async {
    if (_disposed || starting || tasks.isNotEmpty) return;
    // The machine chosen last is read first: its board, once live, asks for the proposal itself.
    if (_awaitingBoard) return _boardChanged();
    // Nothing started yet: the proposal is asked on the board as it stands now, as a change of machine does.
    revision = board.snapshot?.revision ?? '';
    if (!current) {
      problem = !board.stories.any((each) => each.id == story.id)
          ? 'The planner did not report story ${story.id}.'
          : 'The planner did not report a current working state for this story.';
      _changed();
      return;
    }
    final generation = ++_generation;
    final source = backend;
    final name = project;
    final id = story.id;
    final target = to;
    bool valid() => !_disposed && generation == _generation;
    // What the person changed stands over a proposal asked again, an agent only while it is offered.
    for (final name in _chosen) {
      if (repositories[name] case final chosen?) _kept[name] = chosen;
    }
    busy = true;
    problem = null;
    tasks = const [];
    proposal = null;
    repositories.clear();
    passedOver.clear();
    issueRounds.clear();
    agents = [];
    unlisted = const {};
    _changed();
    try {
      final answer = await source.proposeStoryWork(name, id, target, issues: issues);
      if (!valid()) return;
      analyzes = answer.analysis != null;
      mode = answer.modes.where((each) => ['UNATTENDED', 'AGENT'].contains(each)).firstOrNull;
      rounds = '${answer.readingRounds}';
      if (!_commentTyped) comment = answer.comment;
      for (final override in answer.issueReadingRounds) {
        issueRounds[override.issue] = '${override.rounds}';
      }
      if (answer.revision != revision) {
        problem = 'The planning revision changed. Reopen Start work.';
        unawaited(board.reload(fresh: true));
        return;
      }
      final entries = _offeredBy(answer);
      for (final entry in entries) {
        repositories[entry.name] = StoryWorkMainAgent(
          repository: entry.name,
          agent: entry.agent,
          model: entry.model.trim(),
          effort: entry.effort,
        );
      }
      final listed = await agentChoices.on(source);
      if (!valid()) return;
      agents = listed.agents;
      unlisted = listed.failures;
      for (final entry in entries) {
        final chosen = _kept.remove(entry.name);
        if (chosen != null && _offers(entry, chosen.agent)) {
          repositories[entry.name] = chosen;
        } else {
          _chosen.remove(entry.name);
          _preselect(entry);
        }
      }
      for (final main in repositories.values.toList()) {
        final effort = _effortFor(main.agent, main.effort);
        if (effort != main.effort) {
          repositories[main.repository] = StoryWorkMainAgent(
            repository: main.repository,
            agent: main.agent,
            model: main.model,
            effort: effort,
          );
        }
      }
      // The person's own end stands over a proposal asked again.
      if (!_untilTyped) {
        final minutes = max(storyMinutesLeft(story) ?? 0, leastEnd.inMinutes.toDouble());
        if (keys?.proposedEnd(minutes) case final end?) untilText = planEndWords(end);
        endCut = keys?.endCut(minutes) ?? false;
      }
      if (answer.analysis case final analysis?) {
        if (!_hoursTyped) hoursText = '${analysis.hours}';
        if (!_tokensTyped) tokensText = millionTokens(analysis.tokensPerIssue);
        _endAnalysis();
      }
      // Shown only once the agents are preselected, so no agent the window may pass over stands as the choice.
      proposal = answer;
      if (agents.isEmpty && unlisted.isNotEmpty) {
        problem = [
          'No agent of this machine can be used:',
          for (final each in unlisted.entries) planningShown('${each.key}: ${each.value}', multiline: false),
        ].join('\n');
      }
    } catch (error) {
      if (valid()) {
        problem = planningFailureWords(error);
        if (planningRefused(error, 'NotYetBuilt') || planningRefused(error, 'NotOffered')) {
          board.unavailableActions['ProposeStoryWork'] = problem!;
        }
      }
    } finally {
      if (valid()) {
        busy = false;
        _followAgents();
        _changed();
      }
    }
  }

  /// Changes the machine and re-asks its own proposal at its own revision. The chosen machine's board becomes the one
  /// its boards follow, its stream opened and the one followed before let go; a board not read yet is waited for,
  /// and its proposal asked once it stands live and whole.
  void changeMachine(ProjectBoard next) {
    if (_disposed || starting || tasks.isNotEmpty || !machines.containsKey(next) || next.isDisposed) return;
    _generation++;
    _forgetChoices();
    _stopFollowing();
    board = next;
    backend = next.runs.planner;
    project = next.project;
    proposal = null;
    repositories.clear();
    passedOver.clear();
    issueRounds.clear();
    agents = [];
    unlisted = const {};
    mode = null;
    problem = null;
    _awaitingBoard = true;
    _followAgents();
    _stopFollowing = next.follow(_boardChanged);
    next.selectThis?.call();
    _boardChanged();
  }

  /// Whether the board of the machine chosen last has not stood live and whole since it was chosen.
  bool _awaitingBoard = false;

  /// Whether the board of the machine chosen last cannot be read: [problem] says why, and nothing is waited for.
  bool get boardUnread => _awaitingBoard && !busy && problem != null;

  void _boardChanged() {
    if (_disposed) return;
    if (_awaitingBoard) {
      final next = board;
      if (next.isDisposed || !next.live || next.snapshot?.complete != true || next.snapshot!.revision.isEmpty) {
        // A board still coming is waited for. One that cannot be read is not: its words say why, a stream that ended
        // though the board names no problem and a planner without the project's planning too, and the person chooses
        // it again, another machine, or cancels.
        final why =
            next.problem ??
            (next.unsupported
                ? 'The planner of this machine has no planning for the project. Choose another machine or cancel.'
                : switch (next.lostError) {
                    final lost? =>
                      'The planning of this machine could not be read: ${planningFailureWords(lost)}. '
                          'Choose it again to retry, choose another machine, or cancel.',
                    null => null,
                  });
        busy = why == null;
        problem = why;
        _changed();
        return;
      }
      _awaitingBoard = false;
      _machineRead(next);
    }
    _changed();
  }

  /// Takes the story, the working state and the proposal from the chosen machine's board, now read.
  void _machineRead(ProjectBoard next) {
    final id = story.id;
    revision = next.snapshot?.revision ?? '';
    final reported = next.stories.where((each) => each.id == id).firstOrNull;
    story =
        reported ??
        Story(
          version: '',
          id: id,
          sortKey: id,
          shortName: id,
          title: '',
          state: '',
          closedAt: null,
          priority: '',
          leastPriority: null,
          size: null,
          labels: const [],
          link: null,
          issues: const [],
          warnings: const [],
        );
    final working = next.states.where((state) => state.startsWork);
    if (!working.any((state) => state.name == to) && working.isNotEmpty) {
      to = (next.runs.workingStateFrom(story.state) ?? working.first).name;
      analyzes = _rulesAnalysis(board, to);
    }
    busy = false;
    problem = null;
    if (reported == null) {
      problem = 'The planner did not report story $id.';
    } else if (working.isEmpty) {
      problem = 'No working state was reported by the planner.';
    } else {
      unawaited(load());
    }
  }

  /// Asks a fresh proposal for another working state on this machine.
  void changeTarget(String target) {
    if (busy ||
        tasks.isNotEmpty ||
        !sourceCurrent ||
        !board.stories.any((each) => each.id == story.id) ||
        !(board.state(target)?.startsWork ?? false)) {
      return;
    }
    to = target;
    _forgetChoices();
    analyzes = _rulesAnalysis(board, target);
    unawaited(load());
  }

  /// Selects the agent, model or effort of one entry of Who, a repository's or an analysis's agent.
  void chooseMain(String repository, {String? agent, String? model, String? effort}) {
    if (!current || busy) return;
    final previous = repositories[repository];
    if (previous == null) return;
    repositories[repository] = _choice(previous, _proposed(repository), agent: agent, model: model, effort: effort);
    _chosen.add(repository);
    _followAgents();
    _changed();
  }

  /// [previous] with the agent, model or effort given, the rest from what is [proposed] where the agent changes.
  StoryWorkMainAgent _choice(
    StoryWorkMainAgent previous,
    StoryWorkOffered? proposed, {
    String? agent,
    String? model,
    String? effort,
  }) {
    final next = agent ?? previous.agent;
    // Another agent's model and effort were proposed for the one before, so they start again from the proposal.
    final changed = next != previous.agent;
    return StoryWorkMainAgent(
      repository: previous.repository,
      agent: next,
      model: model?.trim() ?? (!changed ? previous.model : _offeredModel(proposed, next)),
      effort: effort != null
          ? _chosenEffort(effort)
          : changed
          ? _effortFor(next, proposed?.effort)
          : previous.effort,
    );
  }

  /// What one choice for every entry of Who starts from: the first one's proposal.
  StoryWorkMainAgent get allProposed {
    final first = offered.first;
    return StoryWorkMainAgent(
      repository: first.name,
      agent: first.agent,
      model: first.model.trim(),
      effort: _effortFor(first.agent, first.effort),
    );
  }

  /// [all] with another agent, model or effort, as [chooseMain] changes one repository's.
  StoryWorkMainAgent allChanged(StoryWorkMainAgent all, {String? agent, String? model, String? effort}) =>
      _choice(all, _proposed(all.repository), agent: agent, model: model, effort: effort);

  /// What every entry of Who is called together, such as `all 4 agents`.
  String get allWords => 'all ${offered.length} ${analyzes ? 'agents' : 'tasks'}';

  /// Why [all] cannot start as the choice of every entry, in words, or null when it can.
  String? allProblem(StoryWorkMainAgent all) => _assignmentProblem(allWords, all.agent, all.model, all.effort);

  /// Selects the agent, model and effort of [all] for every entry.
  void chooseAll(StoryWorkMainAgent all) {
    for (final repository in repositories.keys.toList()) {
      chooseMain(repository, agent: all.agent, model: all.model, effort: all.effort ?? '');
    }
  }

  /// Chooses one of the known modes offered by the proposal.
  void chooseMode(String value) {
    if (current && !busy) {
      mode = value;
      _changed();
    }
  }

  /// Retains the person's comment as typed.
  void setComment(String value) {
    if (current && !busy) {
      comment = value;
      _commentTyped = true;
      _changed();
    }
  }

  /// Retains the overall or per-issue reading limit.
  void setRounds(String value, [String? issue]) {
    if (!current || busy) return;
    if (issue == null) {
      rounds = value;
    } else {
      issueRounds[issue] = value;
    }
    _changed();
  }

  /// Hands the checked order to the planner while its original binding holds; once the planner took it, it stands as
  /// taken until the run is stopped or the board leaves its source and project.
  Future<bool> start() async {
    if (!canStart) return false;
    final origin = board;
    final source = backend;
    final name = project;
    final id = story.id;
    final generation = _generation;
    final boardGeneration = origin.generation;
    // The values of the sentence as the person read it at the press.
    final pressed = release;
    // An agent that takes no model is sent the one its rule offers, which the order's checks hold to and Start drops.
    final mains = [
      for (final entry in offered)
        if (repositories[entry.name] case final chosen?)
          takesNoModel(chosen.agent)
              ? StoryWorkMainAgent(
                  repository: entry.name,
                  agent: chosen.agent,
                  model: _offeredModel(entry, chosen.agent),
                  effort: chosen.effort,
                )
              : chosen,
    ];
    final request = StoryWorkRequest(
      project: name,
      story: id,
      to: to,
      // An analysis runs in no mode, yet an order names one.
      mode: mode ?? 'UNATTENDED',
      seen: origin.seenOfStory(id, [for (final repository in proposal!.repositories) ...repository.issues]),
      repositories: analyzes ? null : chosenWork(proposal!.repositories, mains: mains),
      analysis: analyzes
          ? ChosenAnalysis(
              agents: [
                for (final main in mains)
                  ChosenAnalysisAgent(name: main.repository, agent: main.agent, model: main.model, effort: main.effort),
              ],
              hours: hours!,
              tokensPerIssue: tokensPerIssue!,
            )
          : null,
      comment: comment.isEmpty ? null : comment,
      readingRounds: readingFollows && !analyzes ? _rounds(rounds) : null,
      issueReadingRounds: readingLimits({
        for (final each in issueRounds.entries)
          if (readingFollows && !analyzes && each.value.isNotEmpty) each.key: _rounds(each.value)!,
      }),
      issues: issues,
      replaces: origin.runs.workOf(story)?.run,
      passOver: passOver,
      findings: needsFindings ? findings.trim() : null,
    );
    final standing = _standingTasks(mains);
    Object? token;
    final run = origin.runs.runOf(id);
    final epoch = run.epoch;
    bool owned() =>
        run.epoch == epoch &&
        !_disposed &&
        generation == _generation &&
        identical(board, origin) &&
        origin.generation == boardGeneration &&
        identical(backend, source) &&
        project == name &&
        story.id == id;
    final asked = revision;
    bool valid() =>
        owned() &&
        revision == asked &&
        current &&
        origin.runs.startUnavailable(story, ownStart: token, passOver: passOver) == null;
    token = origin.runs.beginStoryStart(story, passOver: passOver);
    if (token == null) return false;
    busy = true;
    starting = true;
    _changed();
    var handed = false;
    // The planner took the order and starts its tasks itself, so the order stands as taken wherever this form's board
    // still stands on its source and project and the run was not stopped; what the board showed meanwhile, such as
    // the run the planner's own start made, changes nothing of that.
    bool taken() =>
        run.epoch == epoch &&
        !origin.isDisposed &&
        identical(origin.runs.planner, source) &&
        origin.project == name &&
        identical(board, origin) &&
        story.id == id;
    try {
      if (standing.isNotEmpty && pressed != null) {
        if (await _certifyStanding(source, name, standing, pressed.until, owned) case final why?) {
          // Whatever the board showed meanwhile, the person is told in the form they see.
          if (!_disposed && generation == _generation && identical(board, origin)) problem = why;
          return false;
        }
        // The person may have been asked meanwhile: a form that left its board or a run that was stopped orders nothing.
        if (!owned()) return false;
      }
      final order = await source.startStoryWork(request);
      // An order for a board that moved on is not shown, so the form stays open to choose again.
      if (!taken()) return false;
      if (order.analysis case final made?) {
        if (await _releaseAnalysis(origin, source, made, pressed!, request.replaces) case final why?) {
          // Whatever the board showed meanwhile, such as another window's stop, the person is told in the form they see.
          if (!_disposed && generation == _generation && identical(board, origin)) problem = why;
          return false;
        }
        handed = true;
        origin.runs.endStoryStart(source, name, id, token, accepted: true);
        analysis = made;
        return true;
      }
      handed = true;
      origin.runs.endStoryStart(source, name, id, token, accepted: true);
      // Exactly what the person read is released for the run the planner took, whether the form closed meanwhile or
      // not.
      if (pressed case final release? when keys != null) {
        keys!.released(source: source, project: name, story: id, release: release, replaces: request.replaces);
      }
      final started = List<StoryWorkTask>.unmodifiable([
        for (final (index, task) in order.tasks.indexed)
          StoryWorkTask(task, order.starts[index], problem: _refusedWords(origin, task, order.starts[index])),
      ]);
      if (!_disposed && generation == _generation) {
        tasks = started;
        _changed();
      }
      origin.runs.noteStartWaits(id, [for (final task in started) task.start]);
      await _pressWaiting(origin, source, name, id, run, epoch, started);
      return true;
    } catch (error) {
      // The start of an analysis moves the story's issues, so the board may have moved on though it was refused, as it
      // may have while the person was asked to certify the standing tasks.
      if (valid() ||
          request.analysis != null && owned() ||
          standing.isNotEmpty && !_disposed && generation == _generation && taken()) {
        problem = planningFailureWords(error);
        if (planningRefused(error, 'NotYetBuilt') || planningRefused(error, 'NotOffered')) {
          origin.unavailableActions['StartStoryWork'] = problem!;
        }
        if (planningRefused(error, 'ItemChanged') || planningRefused(error, 'BasisIncomplete')) {
          unawaited(origin.reload(fresh: true));
        }
        if (planningRefused(error, 'ReworkNeedsFindings')) findingsRefused = problem;
      }
      return false;
    } finally {
      if (!handed) origin.runs.endStoryStart(source, name, id, token, accepted: false);
      if (!_disposed && generation == _generation) {
        starting = false;
        busy = false;
        _changed();
      }
    }
  }

  /// The standing tasks this start goes on in, as the proposal names them. A task takes no other agent, model or effort
  /// and nobody attends it, so a repository whose choice among [mains] is not the proposed one names none.
  List<String> _standingTasks(List<StoryWorkMainAgent> mains) => [
    if (keys != null && !analyzes && mode == 'UNATTENDED')
      for (final repo in proposal!.repositories)
        if (mains.where((each) => each.repository == repo.repository).firstOrNull case final chosen?
            when chosen.agent == repo.main.agent &&
                chosen.model == repo.main.model.trim() &&
                // No effort is no choice: the task keeps its own.
                (chosen.effort == null || chosen.effort == repo.main.effort))
          ...?repo.goesOnIn,
  ];

  /// Has the [standing] tasks of [project] certified until [until] while the start is [wanted], and answers why nothing
  /// is ordered, or null where none was refused.
  Future<String?> _certifyStanding(
    PlannerSource source,
    String project,
    List<String> standing,
    DateTime until,
    bool Function() wanted,
  ) async {
    try {
      await keys!.certifyTasks(source: source, project: project, tasks: standing, until: until, wanted: wanted);
      return null;
    } catch (error) {
      return 'Nothing was started. ${planningFailureWords(error)}';
    }
  }

  /// Releases the keys of [analysis], which the planner just made on [origin], exactly as the person read them in
  /// [pressed], and starts its agents, which goes on after this answers null. Where nothing is released, the run is
  /// stopped again, whose issues go back, and this answers why.
  Future<String?> _releaseAnalysis(
    ProjectBoard origin,
    PlannerSource source,
    String analysis,
    PlanRelease pressed,
    String? replaced,
  ) async {
    final (name, id, starts) = (project, story.id, origin.runs.analysisStarts);
    starts.made(analysis);
    try {
      if (source is! AnalysesOffered) {
        throw const PlanningRefusal('NoAnalyses', {}, 'This planner analyzes no stories.');
      }
      final analyses = (source as AnalysesOffered).analyses;
      final wanted = (await analyses.readAnalysis(name, analysis)).release;
      if (wanted.tasksWanted != pressed.tasks ||
          wanted.wholeProject != pressed.wholeProject ||
          !listEquals(analysisReleaseRepositories(wanted), pressed.repositories)) {
        throw const PlanningRefusal(
          'ReleaseChanged',
          {},
          'The analysis asks for other keys than this start names. Ask for the proposal again.',
        );
      }
      await keys!.certifyAnalysis(source: source, project: name, stock: wanted.stock, release: pressed);
      unawaited(starts.start(analyses, name, analysis));
      return null;
    } catch (error) {
      final why = 'Nothing was started: ${planningFailureWords(error)}';
      void apply(StoryWorkReply answer) {
        origin.runs.runOf(id).observe(answer.work);
        if (identical(origin.runs.planner, source) && origin.project == name) origin.runs.applyWork(id, answer);
      }

      try {
        // A story whose analysis is open takes no other start, so the run read before the analysis was seen open is the
        // one this start made. Any other belongs to somebody else.
        final standing = await source.getStoryWork(name, id);
        if (source is AnalysesOffered) {
          final read = await (source as AnalysesOffered).analyses.readAnalysis(name, analysis);
          if (read.over || read.state == AnalysisState.accepted) {
            apply(standing);
            return '$why\nIts analysis had ended already, so nothing was stopped.';
          }
        }
        final run = standing.work?.run;
        if (run == null || run == replaced) {
          apply(standing);
          return '$why\nThe analysis could not be ended, so end it with Stop work: its run was not found.';
        }
        apply(await source.stopStoryWork(name, id, run: run));
        return why;
      } catch (failed) {
        return '$why\nThe analysis could not be ended, so end it with Stop work: ${planningFailureWords(failed)}';
      } finally {
        starts.undone(analysis);
      }
    }
  }

  /// Why [start] of [task] on [origin] was refused, in words, or null where it was not.
  String? _refusedWords(ProjectBoard origin, PlanningStartTask task, StartedTask start) => switch (start.refusal) {
    final refusal? => origin.runs.refusedStartWords(
      refusal,
      agentLabel: refusedAgentLabel(refusal, agents, chosen: task.agent),
    ),
    null => null,
  };

  /// Hands each task the person works with whose start waits for their key to [press], which certifies that key; a
  /// press the window refuses is said on the board. A board that moved on, or a run that was stopped, since the order
  /// was taken is asked for no key and told of no problem.
  Future<void> _pressWaiting(
    ProjectBoard origin,
    PlannerSource source,
    String name,
    String id,
    PlanningRun run,
    int epoch,
    List<StoryWorkTask> tasks,
  ) async {
    final press = this.press;
    if (press == null) return;
    bool standing() =>
        !origin.isDisposed && run.epoch == epoch && identical(origin.runs.planner, source) && origin.project == name;
    for (final task in tasks) {
      if (task.order.mode != 'AGENT' || !task.start.waitsForKey) continue;
      if (!standing()) return;
      Future<void> certify() async {
        try {
          await press(source, name, id, task.order);
        } catch (error) {
          if (standing()) origin.runs.reportStartProblem(id, error, again: certify);
        }
      }

      await certify();
    }
  }

  void _changed() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _stopFollowing();
    _disposed = true;
    _generation++;
    _followAgents();
    super.dispose();
  }
}

/// The last source facts for a story outcome or a stopped reading.
class PlanningAttention {
  /// Keeps the source facts and choices for this view or decision.
  PlanningAttention(this.board, this.story, {this.issue, this.ended, this.reason = '', this.report, this.answer})
    : project = board.project,
      source = board.runs.planner,
      revision = board.snapshot?.revision ?? '';

  /// The project identity when these facts were observed.
  final String project;

  /// The provider that supplied these facts.
  final PlannerSource source;

  /// The revision that supplied this row and its reading round.
  final String revision;

  /// The board whose source and revision this decision uses.
  final ProjectBoard board;

  /// The story reported by that board.
  final Story story;

  /// The issue whose reading stopped, when this row is a reading decision.
  final AttentionIssue? issue;

  /// The machine’s reported reason and instant for an ended story run.
  final TaskEnded? ended;

  /// The durable issue reason, independent of the agent’s finished flag.
  final String reason;

  /// The report of the plan's deputy the issue asks for, or null.
  final DeputyReport? report;

  /// The last answer of the plan's deputy, or null.
  final DeputyAnswer? answer;

  /// Whether the issue is in no story, so [story] stands for the issue itself.
  bool get alone => issue?.id == story.id;

  /// Whether the plan's deputy answered the issue, so the row only tells of it and nothing waits for the person.
  bool get answered => answer?.left == false;

  /// What the window keeps when a person puts this issue's row away on [machine], or null for a row with an end, which
  /// only [endOn] marks, so a later end is never hidden by an older put-away.
  PlanningPutAway? putAwayOn(String machine) => switch ((issue, ended)) {
    (final issue?, _) when answered => answer!.putAway(machine: machine, project: project, issue: issue.id),
    (final issue?, null) => PlanningPutAway(
      machine: machine,
      project: project,
      issue: issue.id,
      reason: planReasonNeedsAttention(reason) ? reason : issue.attention,
      state: issue.state,
    ),
    _ => null,
  };

  /// What the window keeps when a person marks this row's end seen on [machine]: the story's run's end, or an issue's
  /// task's end, by the story and the end's time; null for a row without an end.
  PlanningStoryEnd? endOn(String machine) => switch (ended) {
    final ended? => PlanningStoryEnd(machine: machine, project: project, story: story.id, at: ended.at),
    null => null,
  };
}

/// What a person marked seen in Needs you, kept by the window alone; the screen asks it and keeps no copy.
///
/// It notifies its listeners when a mark is added or taken back, so the cards and Needs you follow.
abstract interface class PlanningSeen implements Listenable {
  /// Whether the person marked this issue's row seen with this reason and state.
  bool putAwaySeen(PlanningPutAway row);

  /// Whether the person marked this story's run seen as ended at this time.
  bool endSeen(PlanningStoryEnd end);
}

/// A story's ended run a person marked seen, kept by the window alone.
///
/// It names the end's time, so a later end of the story is seen anew.
@immutable
class PlanningStoryEnd {
  /// Takes the run's source, project, story and the time its end was reported at.
  const PlanningStoryEnd({required this.machine, required this.project, required this.story, required this.at});

  /// The provider that reported the end.
  final String machine;

  /// The project the story belongs to.
  final String project;

  /// The story's identifier.
  final String story;

  /// The end's reported time, as the planner wrote it.
  final String at;

  @override
  bool operator ==(Object other) =>
      other is PlanningStoryEnd &&
      other.machine == machine &&
      other.project == project &&
      other.story == story &&
      other.at == at;

  @override
  int get hashCode => Object.hash(machine, project, story, at);
}

/// An issue's Needs you row a person put away, kept by the window alone.
///
/// It names the reason and the state the row was put away with, so the row comes back once either changes.
@immutable
class PlanningPutAway {
  /// Takes the row's source, issue, reason and state.
  const PlanningPutAway({
    required this.machine,
    required this.project,
    required this.issue,
    required this.reason,
    required this.state,
  });

  /// The provider that reported the row.
  final String machine;

  /// The project the issue belongs to.
  final String project;

  /// The issue's identifier.
  final String issue;

  /// The reason's wire name the row showed, or what names the deputy's answer it told of.
  final String reason;

  /// The issue's state when it was put away; empty for a deputy's answer.
  final String state;

  @override
  bool operator ==(Object other) =>
      other is PlanningPutAway &&
      other.machine == machine &&
      other.project == project &&
      other.issue == issue &&
      other.reason == reason &&
      other.state == state;

  @override
  int get hashCode => Object.hash(machine, project, issue, reason, state);
}

/// The state of one stopped reading's decision, shared by every view of it on one board.
class _SharedReading extends ChangeNotifier {
  _SharedReading(this._key, this._all);

  final (String, int?, String) _key;
  final Map<(String, int?, String), _SharedReading> _all;
  IssueWorkReply? detail;
  String? problem;
  bool busy = false;
  bool submitted = false;
  bool resolving = false;
  int generation = 0;
  int holders = 0;
  bool gone = false;

  void changed() {
    if (!gone) notifyListeners();
  }

  void release() {
    if (--holders > 0) return;
    if (identical(_all[_key], this)) _all.remove(_key);
    gone = true;
    dispose();
  }
}

/// Each board's shared reading decisions, by issue, reading round and revision.
final _sharedReadings = Expando<Map<(String, int?, String), _SharedReading>>();

/// Findings and a revision-bound reading decision. A success waits for the board's echo.
///
/// Every decision of one board's issue, round and revision shares its findings, its answer and whether it was sent,
/// so two views of one stopped reading cannot both send a decision.
class ReadingDecision extends ChangeNotifier {
  /// Keeps the source facts and choices for this view or decision.
  ReadingDecision(this.row) : revision = row.revision, backend = row.source, project = row.project {
    final all = _sharedReadings[row.board] ??= {};
    final key = (row.issue?.id ?? '', row.issue?.rounds, row.revision);
    _shared = all[key] ??= _SharedReading(key, all);
    _shared.holders++;
    _shared.addListener(_notify);
    _stopFollowing = row.board.follow(_notify);
  }

  late final _SharedReading _shared;

  /// The source facts retained by this attention row.
  final PlanningAttention row;

  /// The opaque revision used to bind this decision.
  final String revision;

  /// The machine receiving this decision.
  final PlannerSource backend;

  /// The project name sent to the machine.
  final String project;

  /// The last findings returned by GetIssue.
  IssueWorkReply? get detail => _shared.detail;
  set detail(IssueWorkReply? value) => _shared.detail = value;

  /// The daemon’s refusal or an incomplete-answer explanation.
  String? get problem => _shared.problem;
  set problem(String? value) => _shared.problem = value;

  /// Whether a request is awaiting its answer.
  bool get busy => _shared.busy;
  set busy(bool value) => _shared.busy = value;

  /// Whether a decision was accepted and is awaiting the board’s echo.
  bool get submitted => _shared.submitted;
  set submitted(bool value) => _shared.submitted = value;

  bool get _resolving => _shared.resolving;
  set _resolving(bool value) => _shared.resolving = value;
  int get _generation => _shared.generation;
  set _generation(int value) => _shared.generation = value;
  bool _disposed = false;
  late final VoidCallback _stopFollowing;

  /// Whether this decision still belongs to a live board at its original revision.
  bool get current =>
      !_disposed &&
      !row.board.isDisposed &&
      revision.isNotEmpty &&
      identical(row.board.runs.planner, backend) &&
      row.board.project == project &&
      row.board.live &&
      row.board.snapshot?.complete == true &&
      row.board.snapshot?.revision == revision &&
      row.issue?.readingStopped == true &&
      [...row.board.stories, if (row.alone) ...row.board.runs.alone].any(
        (story) =>
            story.id == row.story.id &&
            row.board.runs
                .attentionIssues(story)
                .any(
                  (issue) =>
                      issue.id == row.issue?.id && issue.readingStopped == true && issue.rounds == row.issue?.rounds,
                ),
      );

  /// Why the decision cannot run, retained beside the disabled choices.
  String? get unavailable =>
      row.board.unavailableActions['ResolveIssueReading'] ??
      (row.board.isDisposed
          ? 'The planning source is no longer watched.'
          : !current
          ? 'The board changed or is no longer live.'
          : busy
          ? 'Waiting for the planner’s answer.'
          : submitted
          ? 'Waiting for the board to confirm the decision.'
          : problem ??
                (detail?.findingsReported != true
                    ? 'The last findings have not been reported.'
                    : row.issue?.rounds == null
                    ? 'The reading round was not reported.'
                    : null));

  /// Whether current findings, round and revision allow a reading decision.
  bool get canResolve =>
      !row.board.unavailableActions.containsKey('ResolveIssueReading') &&
      current &&
      problem == null &&
      detail?.findingsReported == true &&
      detail?.revision == revision &&
      detail?.work.issue == row.issue?.id &&
      detail?.work.readingStopped == true &&
      detail?.work.roundsDone == row.issue?.rounds &&
      !busy &&
      !submitted &&
      row.issue?.rounds != null;

  /// Reads the proposal or findings from the captured machine.
  Future<void> load() async {
    if (_disposed || _resolving || submitted || row.issue?.readingStopped != true) return;
    final generation = ++_generation;
    // A read nobody watches any more is dropped quietly; one a view remounted meanwhile still lands.
    bool valid() => !_shared.gone && _shared.holders > 1 && generation == _generation;
    // The read holds the shared state until it settles, so a view mounted meanwhile takes its answer.
    final shared = _shared;
    shared.holders++;
    busy = true;
    problem = null;
    _changed();
    try {
      final answer = await backend.getPlanningIssue(project, row.issue!.id);
      if (valid()) {
        if (answer.findingsReported &&
            answer.revision == revision &&
            answer.work.issue == row.issue!.id &&
            answer.work.readingStopped == true &&
            answer.work.roundsDone == row.issue!.rounds) {
          detail = answer;
        } else {
          detail ??= answer;
          problem = 'The planner did not report the last findings.';
        }
      }
    } catch (error) {
      if (valid()) {
        problem = planningFailureWords(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          row.board.unavailableActions['ResolveIssueReading'] = problem!;
        }
        if (planningRefused(error, 'SaveRefused')) row.board.runs.runOf(row.story.id).cancel();
        if ([
          'ItemChanged',
          'BasisIncomplete',
          'ReadingNotStopped',
          'ReadingRoundChanged',
          'ReworkNeedsFindings',
          'SaveRefused',
        ].any((name) => planningRefused(error, name))) {
          unawaited(row.board.reload(fresh: true));
        }
      }
    } finally {
      if (valid()) {
        busy = false;
        _changed();
      }
      shared.release();
    }
  }

  /// Whether the last findings hold a blocking one, which a rework takes without the person's words.
  bool get blocking => detail?.work.findings?.any((finding) => finding.severity == FindingSeverity.blocking) == true;

  /// The Reworking rule this reading's rework would run under, or null when the board reports none.
  WorkRule? get reworking {
    final work = row.board.runs.rules?.rules ?? const <WorkRule>[];
    final state = [...row.board.stories, if (row.alone) ...row.board.runs.alone]
        .where((story) => story.id == row.story.id)
        .expand((story) => story.issues)
        .where((issue) => issue.id == row.issue?.id)
        .firstOrNull
        ?.state;
    final blocked = work.where((rule) => rule.state == state).firstOrNull?.blocked;
    return blocked == null ? null : work.where((rule) => rule.state == blocked).firstOrNull;
  }

  /// Sends one explicit reading decision and waits for the board to clear the stop.
  Future<void> resolve(String choice, {String? comment, PlanningRework? rework}) async {
    if (_disposed ||
        !canResolve ||
        !['REVIEW_ANYWAY', 'ONE_MORE_ROUND', 'REWORK'].contains(choice) ||
        choice == 'REWORK' && !blocking && (comment == null || comment.trim().isEmpty) ||
        choice != 'REWORK' && rework != null ||
        (comment?.runes.length ?? 0) > 4000) {
      return;
    }
    // The decision holds the shared state until it settles, so no view mounted meanwhile can send it again.
    final shared = _shared;
    shared.holders++;
    busy = true;
    problem = null;
    _changed();
    _resolving = true;
    final run = row.board.runs.runOf(row.story.id);
    try {
      final answer = await backend.resolveIssueReading(
        project,
        row.story.id,
        row.issue!.id,
        row.issue!.rounds!,
        choice,
        row.board.seenOfStory(row.story.id, [row.issue!.id]),
        comment: choice == 'REWORK' ? comment : '',
        rework: rework,
      );
      answer.check(row.issue!.id, choice);
      // The planner starts the tasks the decision offers itself.
      run.observe(answer.work);
      if (!_shared.gone) {
        submitted = true;
        await row.board.reload();
      }
    } catch (error) {
      if (!_shared.gone) {
        problem = planningFailureWords(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          row.board.unavailableActions['ResolveIssueReading'] = problem!;
        }
        if (planningRefused(error, 'SaveRefused')) row.board.runs.runOf(row.story.id).cancel();
        if ([
          'ItemChanged',
          'BasisIncomplete',
          'ReadingNotStopped',
          'ReadingRoundChanged',
          'ReworkNeedsFindings',
          'SaveRefused',
        ].any((name) => planningRefused(error, name))) {
          unawaited(row.board.reload(fresh: true));
        }
      }
    } finally {
      _resolving = false;
      if (!_shared.gone) {
        busy = false;
        _changed();
      }
      shared.release();
    }
  }

  void _changed() => _shared.changed();

  void _notify() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _shared.removeListener(_notify);
    _shared.release();
    _stopFollowing();
    super.dispose();
  }
}

/// One entry of Needs you from planning: a story's ended run or an issue's stopped reading.
class PlanningNeedsYou {
  /// Takes the entry's stable identity, its provider and its facts.
  const PlanningNeedsYou(this.id, this.machine, this.attention);

  /// The stable identity, the same while the same facts stand.
  final String id;

  /// The provider that reported it.
  final String machine;

  /// The facts and the board they came from.
  final PlanningAttention attention;
}

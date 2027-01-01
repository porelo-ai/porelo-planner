import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        AssistantStart,
        AssistantStarted,
        ChosenAnalysis,
        GatePush,
        GivenFile,
        HeldGroup,
        PlanRepositoryWork,
        PlanningStartParameters,
        PlanningStartTask,
        PlanningStartTaskKind,
        ProposedAnalysis,
        RunPlace,
        StartedTask,
        StartedTaskState,
        StartedTaskWaitsOn,
        StoryWorkOrder,
        StoryWorkProposal,
        StoryWorkProposalCoordinator,
        StoryWorkRequest,
        TaskRole,
        TaskWorkspace;

import 'run_models.dart';
import '../shared/http/planning_json.dart';
import '../shared/reading.dart';
import '../shared/task_role.dart';

final _repositoryName = RegExp(r'^[a-z0-9][a-z0-9._-]{0,99}$');
// A pull request's address in the grammar the planner's `java.net.URI` reads a host from: https, an IPv4 address or a
// host name of letter, digit and inner `-` labels whose last starts with a letter when there are several, an optional
// port, and a path of the URI's own characters and `%` escapes; no user info, query or fragment.
final _pullRequestAddress = RegExp(
  r'^https://(?:(?<ipv4>[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+)'
  r'|[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.?'
  r'|(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[A-Za-z](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.?)'
  r'(?::(?<port>[0-9]*))?'
  r"(?:/(?:[A-Za-z0-9\-_.!~*'();:@&=+$,/]|%[0-9A-Fa-f]{2})*)?$",
);
// The name an issue's file is given, as the description bounds it.
final _fileName = RegExp(r'^(?!.*\.\.)[A-Za-z0-9][A-Za-z0-9._-]{0,139}\.md$');
// An issue as the start names it to the tracker: a name of the tracker's own.
final _mention = RegExp(r'^(?!-)(?!.*\.\.)[!-~]{1,200}$');
const _modes = {'SHELL', 'AGENT', 'UNATTENDED'};

/// The most hours an analysis may run, as the planner takes them.
const analysisHoursMost = 168;

const _stageResults = {'analysis.json', 'estimate.json', 'readiness.json'};

final _uuid = RegExp(r'^[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$');

Never _invalid(String reason) => throw FormatException(reason);

/// Refuses the text [value] of the member [name] that is blank, or longer than [most] code points.
void _text(String name, String value, {bool blank = false, int? most}) {
  if (!blank && value.trim().isEmpty || most != null && value.runes.length > most) {
    _invalid('The work answer has an invalid $name.');
  }
}

/// Refuses [names] that repeat one or hold one other than [pattern].
void _names(List<String> names, {RegExp? pattern}) {
  if (pattern != null && !names.every(pattern.hasMatch)) _invalid('The work answer has an invalid list of names.');
  if (names.toSet().length != names.length) _invalid('The work answer repeats a name.');
}

// An effort reaches the planner's Start as a name: one line, no control or separator character, as the planner checks.
final _unsound = RegExp(r'[\u0000-\u001F\u007F-\u009F\u2028\u2029]');

/// Refuses an effort that is no sound name; null is none.
void _effort(String? effort) {
  if (effort != null && (effort.trim().isEmpty || effort.runes.length > 128 || _unsound.hasMatch(effort))) {
    _invalid('The work answer has an invalid effort.');
  }
}

/// Refuses the planner's words for where a choice came from beyond their bound.
void _chosenBy(String? chosenBy) {
  if (chosenBy != null && chosenBy.runes.length > 4000) _invalid('The work answer has an invalid chosenBy.');
}

void _rounds(int rounds) {
  if (rounds < 1 || rounds > 10) _invalid('Initial reading rounds must be between 1 and 10.');
}

void _repository(PlanRepositoryWork repo) {
  if (!_repositoryName.hasMatch(repo.repository)) _invalid('The repository name is invalid.');
  _names(repo.issues, pattern: PlanningJson.itemId);
  final main = repo.main;
  main.role.check();
  _text('agent', main.agent);
  _text('model', main.model);
  _text('brief', main.brief, blank: true, most: 4000);
  _effort(main.effort);
  _chosenBy(main.chosenBy);
}

/// What the screen asks of an order the planner took: it records the run and starts each task itself, and answers in
/// `starts` what became of each start.
extension StoryWorkOrderView on StoryWorkOrder {
  /// Each group of the order the plan holds back now; it is offered by itself once the plan places it.
  List<HeldGroup> get heldGroups => held ?? const [];

  /// How many tasks the plan places to start now; none where every group waits, which is no refusal.
  int get placed => tasks.length;

  /// Refuses the entire answer unless its scope and workers exactly match the choices [request] made over [proposal].
  void check({required StoryWorkRequest request, required StoryWorkProposal proposal}) {
    _text('revision', revision);
    // The order's revision is the board's when the planner took it, which a change to an item the decision did not
    // see may have moved past the proposal's; the versions seen bind the decision.
    if (!proposal.modes.contains(request.mode)) _invalid('The order does not match the requested mode.');
    if (proposal.analysis case final proposed?) return _checkAnalysis(request.analysis, proposed);
    if (analysis != null) _invalid('The order names an analysis nobody asked for.');
    final repositories = request.repositories ?? proposal.repositories;
    final expected = <_Expected>[];
    final names = <String>{};
    for (final repo in repositories) {
      _repository(repo);
      final name = repo.repository;
      if (!names.add(name)) _invalid('The request repeats a repository.');
      final original = proposal.repositories.where((item) => item.repository == name).firstOrNull;
      if (original == null || !listEquals(original.issues, repo.issues)) {
        _invalid('The request changes the proposed issues.');
      }
      final main = repo.main;
      if (main.name != original.main.name || main.brief != original.main.brief) {
        _invalid('The request changes the main identity or brief.');
      }
      // The role offered is the proposal's, and one sent back is that role in every member.
      final role = original.main.role;
      if (!role.same(main.role)) _invalid('The request changes the offered role.');
      _Expected task(List<String> issues) =>
          _Expected(name, issues, role, main.agent, main.model, request.mode, main.effort);
      if (role.readsWork) {
        // A reading by hand is one task per issue, each reading a build only the planner knows.
        expected.addAll([
          for (final issue in repo.issues) task([issue]),
        ]);
        continue;
      }
      expected.add(task(repo.issues));
    }
    if (names.length != proposal.repositories.length) _invalid('The request omits a proposed repository.');
    for (final task in tasks) {
      task.check();
    }
    for (final group in heldGroups) {
      group.check();
    }
    final offers = <String>{};
    // A group the plan holds back is still one of the order's: together the two name every requested task once.
    for (final task in [...tasks, for (final group in heldGroups) group.task]) {
      if (!offers.add(task.offer)) _invalid('The order repeats an offer.');
      final index = expected.indexWhere((each) => each.matches(task));
      if (index < 0) _invalid('The order changes a requested task.');
      final asked = expected.removeAt(index);
      final left = [
        for (final issue in asked.issues)
          if (!task.issues.contains(issue)) issue,
      ];
      if (left.isNotEmpty) expected.add(asked.over(left));
    }
    if (expected.isNotEmpty) _invalid('The order omits a requested task.');
    if (tasks.where((task) => task.opensTerminal == true).length > 1) {
      _invalid('The order opens more than one terminal.');
    }
    if (starts.length != tasks.length) _invalid('The order does not say the start of each task.');
    for (final (index, start) in starts.indexed) {
      start.check();
      if (start.offer != tasks[index].offer) _invalid('The order says the start of another offer.');
    }
  }

  /// Refuses an answer to a start that asks for an analysis unless it names that analysis and starts no task beside it.
  void _checkAnalysis(ChosenAnalysis? chosen, ProposedAnalysis proposed) {
    final agents = {for (final agent in proposed.agents) agent.name};
    if (chosen != null &&
        (chosen.agents.length != agents.length || !agents.containsAll(chosen.agents.map((each) => each.name)))) {
      _invalid('The request does not name each agent of the analysis once.');
    }
    if (analysis?.trim().isEmpty ?? true) _invalid('The order names no analysis.');
    if (tasks.isNotEmpty || starts.isNotEmpty || heldGroups.isNotEmpty) {
      _invalid('The order names tasks beside its analysis.');
    }
  }
}

/// The checks of a proposal before the person chooses from it.
extension StoryWorkProposalCheck on StoryWorkProposal {
  /// Refuses a proposal whose repositories, workers or limits do not fit each other.
  void check() {
    _text('revision', revision);
    _names(modes);
    if (modes.isEmpty || !modes.every(_modes.contains)) _invalid('The proposal has an invalid mode.');
    if (!{StoryWorkProposalCoordinator.start, StoryWorkProposalCoordinator.tell}.contains(coordinator)) {
      _invalid('The coordinator choice is invalid.');
    }
    _text('comment', comment, blank: true, most: 4000);
    _rounds(readingRounds);
    if (analysis case final proposed?) return _checkAnalysis(proposed);
    if (repositories.isEmpty) _invalid('The proposal has no repository.');
    final names = <String>{};
    final issues = <String>{};
    for (final repo in repositories) {
      _repository(repo);
      if (!names.add(repo.repository)) _invalid('The proposal repeats a repository.');
      for (final issue in repo.issues) {
        if (!issues.add(issue)) _invalid('The proposal repeats an issue.');
      }
    }
    final limits = <String>{};
    for (final limit in issueReadingRounds) {
      if (!issues.contains(limit.issue) || !limits.add(limit.issue)) {
        _invalid('The proposal has an invalid issue limit.');
      }
      _rounds(limit.rounds);
    }
    // An issue a person works that is named beside a task would be worked twice.
    _names(manual, pattern: PlanningJson.itemId);
    if (manual.any(issues.contains)) _invalid('The proposal gives an issue a person works to a task.');
  }

  /// Refuses an analysis no agent of which could be chosen for, or whose limits a start could not name.
  void _checkAnalysis(ProposedAnalysis proposed) {
    if (repositories.isNotEmpty) _invalid('The proposal has tasks beside its analysis.');
    if (proposed.agents.isEmpty) _invalid('The analysis proposed has no agent.');
    final names = <String>{};
    for (final agent in proposed.agents) {
      _text('agent of the analysis', agent.name);
      if (!names.add(agent.name)) _invalid('The analysis proposed names an agent twice.');
      _text('agent', agent.agent);
    }
    if (proposed.hours < 1 || proposed.hours > analysisHoursMost) _invalid('The analysis proposed has invalid hours.');
    if (proposed.tokensPerIssue < 1) _invalid('The analysis proposed has an invalid usage bound.');
  }
}

/// The checks of one group of an order the plan holds back, with its reason; it is offered by itself, with the
/// settings the person chose, once the plan places it to start.
extension HeldGroupCheck on HeldGroup {
  /// Refuses a group without its name, with half a reason or with a task that is refused itself.
  void check() {
    if (reason != null && reason!.trim().isEmpty || (reason == null) != (reasonText == null)) {
      _invalid('A held group has an invalid reason.');
    }
    _text('group', group);
    task.check();
  }
}

/// Whether a pull request's address is one the planner takes: at most 2048 characters in [_pullRequestAddress], each
/// part of an IPv4 address at most 255 and a port within Java's `int`. An IPv6 address, which the planner takes, is
/// refused here.
bool _pullRequestTaken(String address) {
  if (address.length > 2048) return false;
  final match = _pullRequestAddress.firstMatch(address);
  if (match == null) return false;
  final ipv4 = match.namedGroup('ipv4');
  final port = match.namedGroup('port');
  return (ipv4 == null || ipv4.split('.').every((part) => (int.tryParse(part) ?? 256) <= 255)) &&
      (port == null || port.isEmpty || (int.tryParse(port) ?? 0x80000000) <= 0x7fffffff);
}

/// The checks of where a run works, as Start is handed it: exactly one of a push at the gate, a pull request by the
/// branch it comes from, or the task's own pull request.
extension RunPlaceView on RunPlace {
  /// Refuses a place naming not exactly one place, or one the planner does not take.
  void check() {
    if ([gatePush, pullRequest, ownPullRequest].nonNulls.length != 1) _invalid('The task place names not one place.');
    if (gatePush case GatePush(:final name, :final repository)) {
      if (!validTaskLabel(name)) _invalid('The gate push names no task.');
      if (repository != null && !_repositoryName.hasMatch(repository)) {
        _invalid('The gate push names an invalid repository.');
      }
    }
    if (pullRequest case final address? when !_pullRequestTaken(address)) _invalid('The task place is invalid.');
    if (ownPullRequest == false) _invalid('The task place is invalid.');
  }

  /// Whether the screen can say the place, as [check] reads it.
  bool get readable {
    try {
      check();
      return true;
    } on FormatException {
      return false;
    }
  }
}

/// What the screen asks of the planner's start of one offer.
extension StartedTaskView on StartedTask {
  /// Whether Porelo started the task.
  bool get isStarted => state == StartedTaskState.started;

  /// What the start waits for, where it waits; null otherwise.
  String? get waiting => state == StartedTaskState.waiting ? waitsOn : null;

  /// Whether the start waits for the key of a start the person presses, which the window certifies.
  bool get waitsForKey => waiting == StartedTaskWaitsOn.noCertifiedKey;

  /// Every function this machine's Porelo does not offer and the start waits for, by the contract's names, one the
  /// window does not know included.
  String get missingFunctions =>
      [for (final name in functions ?? const <String>[]) planningShown(name, multiline: false)].join(', ');

  /// Refuses a start that does not carry exactly the members of its state.
  void check() {
    final (names, waits, refuses) = switch (state) {
      StartedTaskState.starting => (false, false, false),
      StartedTaskState.started => (true, false, false),
      StartedTaskState.waiting => (false, true, false),
      StartedTaskState.refused => (false, false, true),
      _ => _invalid('A start has no known state.'),
    };
    if ((container != null) != names ||
        (machine != null) != names ||
        (waitsOn != null) != waits ||
        (functions != null) != (waitsOn == StartedTaskWaitsOn.functionNotOffered) ||
        (signInAgent != null) != (waitsOn == StartedTaskWaitsOn.signInNeeded) ||
        (refusal != null) != refuses) {
      _invalid('A start does not carry exactly the members of its state.');
    }
    if (!_uuid.hasMatch(offer)) _invalid('A start is of an offer that is no UUID.');
    if (key != offer) _invalid('A start names a key other than its offer.');
    _label('container', container);
    _label('machine', machine);
    _label('agent', signInAgent);
    if (functions?.isEmpty ?? false) _invalid('A start waits for functions and names none.');
    for (final name in functions ?? const <String>[]) {
      _label('function', name);
    }
    if (waitsOn != null && !_waits.contains(waitsOn)) _invalid('A waiting start says not what it waits for.');
    if (refusal?.fitsPlanner == false) _invalid('A refusal lies outside the planner\'s bounds.');
  }
}

const _waits = {
  StartedTaskWaitsOn.vaultLocked,
  StartedTaskWaitsOn.startsHeld,
  StartedTaskWaitsOn.noCertifiedKey,
  StartedTaskWaitsOn.notReleased,
  StartedTaskWaitsOn.conversationUnreachable,
  StartedTaskWaitsOn.functionNotOffered,
  StartedTaskWaitsOn.memoryShort,
  StartedTaskWaitsOn.signInNeeded,
};

/// Refuses a name the planner shows as given that is not 1 to 128 code points with no control character.
void _label(String name, String? value) {
  if (value == null) return;
  _text(name, value, most: 128);
  if (_unsound.hasMatch(value)) _invalid('The work answer has an unprintable $name.');
}

/// The check of what the project's file still lacks for an assistant.
extension AssistantStartCheck on AssistantStart {
  /// Refuses a line the person could not copy as it is shown.
  void check() {
    if (!projectFileLines.every(planningCopyable)) _invalid('A line of the project file is not one line.');
    last?.check();
  }
}

/// The checks of an assistant the planner offered and what became of its start.
extension AssistantStartedCheck on AssistantStarted {
  /// Refuses an answer that is no assistant or whose start is of another offer.
  void check() {
    task.check();
    if (!task.assistant) _invalid('The planner answered a task that is no assistant.');
    start.check();
    if (start.offer != task.offer) _invalid('The assistant says the start of another offer.');
  }
}

/// What the screen asks of the planner's exact arguments for one future Start.
extension PlanningStartTaskView on PlanningStartTask {
  /// Whether the task is the person's assistant rather than work a rule offers.
  bool get assistant => kind == PlanningStartTaskKind.assistant;

  /// Refuses an order whose parts contradict each other or its role.
  void check() {
    if (kind != PlanningStartTaskKind.work && !assistant) _invalid('The task kind is invalid.');
    final role = this.role;
    if (assistant != (role == null)) _invalid('Work names its role and an assistant none.');
    role?.check();
    _names(issues, pattern: PlanningJson.itemId);
    if (!_modes.contains(mode)) _invalid('The task mode is invalid.');
    final result = this.result;
    if (assistant) {
      // An assistant reads every repository of the project; one named here would narrow or redirect its Start.
      if (repository != null) _invalid('An assistant names no repository.');
      if (mode != 'AGENT' || issues.isNotEmpty) _invalid('An assistant is an agent task over no issue.');
      // It writes to the board through the planner's tools; a file it handed back would be read by nobody.
      if (result != null) _invalid('An assistant hands back no result file.');
      // What it may do is the planner's to grant, never a right of Porelo's gate.
      if (rights.isNotEmpty) _invalid('An assistant holds no right.');
    } else {
      if (!_repositoryName.hasMatch(repository ?? '')) _invalid('The task repository is invalid.');
      // A stage that hands back its result writes one of the planner's three files, never an idea.
      if (result != null && !role!.handsBackResult) _invalid('Only a role that hands back a result names one.');
      if (result != null && !_stageResults.contains(result)) {
        _invalid('A stage hands back analysis.json, estimate.json or readiness.json.');
      }
    }
    if (given case final given?) {
      _given(given, issues);
      if (given.isNotEmpty && (assistant || result == null)) _invalid('Only a stage with a result is given files.');
    }
    if (utf8.encode(prompt).length > 65536) _invalid('The task prompt exceeds 64 KiB.');
    _names(readLanded);
    if (!readLanded.every(validTaskLabel)) _invalid('A task whose work it reads has an invalid name.');
    // Another task's branches are given read only, and only to a role that reads them besides; a task at another
    // task's work reads that work through its place.
    if (readLanded.isNotEmpty && role?.readLanded != true) _invalid('Only a role that reads landed work names it.');
    if (parameters case final parameters?) {
      // Only a planned stage names a tracker's issues; an assistant works over none.
      if (assistant) _invalid('An assistant names no tracker issue.');
      _parameters(parameters, issues);
    }
    if (!_uuid.hasMatch(offer)) _invalid('The task offer is not a UUID.');
    for (final flag in [ownTask, opensTerminal, readOnly, allRepositories, noGate]) {
      // A flag is present only as true.
      if (flag == false) _invalid('The task names a flag other than as true.');
    }
    _checkPlace(role);
    if (role != null && projectServices != role.projectServices) {
      _invalid('The task has the project services other than its role.');
    }
    // Start's workspace members are the role's workspace in Start's words, one at most, since Start refuses two; an
    // assistant reads every repository.
    final workspace = role?.workspace ?? TaskWorkspace.allRepositories;
    if ((readOnly == true) != (workspace == TaskWorkspace.readOnly) ||
        (allRepositories == true) != (workspace == TaskWorkspace.allRepositories) ||
        (noGate == true) != (workspace == TaskWorkspace.none)) {
      _invalid("The task's workspace members are not its role's workspace.");
    }
    checkRights(rights);
    // The person reads the role's rights; Porelo would be handed others.
    if (role != null && !setEquals(rights.toSet(), role.rights.toSet())) {
      _invalid('The task holds other rights than its role.');
    }
    _text('agent', agent, most: 128);
    _text('model', model, most: 128);
    _effort(effort);
    _chosenBy(chosenBy);
  }

  /// Refuses a task run again at another place than its own, and a task at another task's work under that task's name.
  void _checkPlace(TaskRole? role) {
    final place = this.place;
    place?.check();
    final task = this.task;
    if (task != null) {
      if (!validTaskLabel(task)) _invalid('The task to run again has an invalid name.');
      // Only a task's own work is run again; at another task's work Start would hand it that task's workspace.
      if (assistant || role!.workspace == TaskWorkspace.foreign) {
        _invalid('Only work at its own place runs a task again.');
      }
      // A task is run again only where it left its work: its gate push, which names it, or its own pull request.
      if (place == null || place.pullRequest != null) _invalid('A task is run again only at its own place.');
      if (place.gatePush != null && place.gatePush!.name != task) {
        _invalid('A task run again at a gate push is the task whose push waits there.');
      }
    }
    // An author sent back to its own work resumes its task; a new task in its place would leave the work behind.
    if (role?.workspace == TaskWorkspace.own &&
        (place?.gatePush != null || place?.ownPullRequest == true) &&
        task == null) {
      _invalid('Work sent back to its own place names the task it runs again.');
    }
    // A task name of its own and the name of a task run again exclude each other.
    if (ownTask == true && task != null) _invalid('A task run again is asked under its own name.');
    // A task at another task's work reads it at that task's place, under a name of its own, never its own work under
    // that task's name.
    if (role?.workspace == TaskWorkspace.foreign && (place == null || ownTask != true)) {
      _invalid("A task at another task's work names its place and a task name of its own.");
    }
  }
}

/// Refuses [parameters] that name more issues than the task's [issues], or not one phase.
void _parameters(PlanningStartParameters parameters, List<String> issues) {
  final tracked = parameters.ISSUE;
  _names(tracked, pattern: _mention);
  // One to sixteen issues, as the planner orders them.
  if (tracked.isEmpty || tracked.length > 16) _invalid('The task parameters name between 1 and 16 issues.');
  // Start names the tracker's issues the planner ordered, never one beyond the task's own issues.
  if (tracked.length > issues.length) {
    _invalid('The task parameters name an issue the task does not work.');
  }
  final phase = parameters.PHASE;
  if (phase.length != 1 ||
      phase.single.trim().isEmpty ||
      phase.single.runes.length > 64 ||
      _unsound.hasMatch(phase.single)) {
    _invalid('The task parameters have an invalid phase.');
  }
}

/// Refuses [files] that are more than the task's [issues], share a name, or are beyond what one task is given.
void _given(List<GivenFile> files, List<String> issues) {
  final names = <String>{};
  var all = 0;
  for (final GivenFile(:name, :text) in files) {
    if (files.length > issues.length || !_fileName.hasMatch(name) || !names.add(name)) {
      _invalid('A given file is not one of the task\'s issues, once.');
    }
    final bytes = utf8.encode(text).length;
    if (bytes > 65536) _invalid('A given file exceeds 64 KiB.');
    all += bytes;
  }
  if (files.length > 16 || all > 1048576) _invalid('The given files exceed 16 files or 1 MiB.');
}

/// A task the person's choices ask the order for: its scope, agent, model, effort and mode, and the role offered, in
/// every member.
class _Expected {
  const _Expected(this.repository, this.issues, this.role, this.agent, this.model, this.mode, this.effort);

  final String repository;
  final List<String> issues;
  final TaskRole role;
  final String agent, model, mode;
  final String? effort;

  /// The same task over the [issues] no task of the order works yet.
  _Expected over(List<String> issues) => _Expected(repository, issues, role, agent, model, mode, effort);

  /// Whether [order] works these issues, or a part of them where its role builds: the planner orders the issues of one
  /// repository apart by the standing task that built each.
  bool matches(PlanningStartTask order) =>
      !order.assistant &&
      repository == order.repository &&
      (listEquals(issues, order.issues) ||
          role.pushesWork && order.issues.isNotEmpty && order.issues.every(issues.contains)) &&
      role.same(order.role) &&
      agent == order.agent &&
      model == order.model &&
      // The effort the person confirmed, none included, is the one the planner may start.
      effort == order.effort &&
      mode == order.mode;
}

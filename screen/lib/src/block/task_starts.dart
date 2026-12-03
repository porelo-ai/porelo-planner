import 'dart:async';

import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../hooks.dart';
import '../story_work_order.dart';
import 'block_window.dart';
import 'kept_starts.dart';
import 'task_names.dart';

/// The agent and model a person chose for a discussion of an idea, or null where they turned it away.
typedef DiscussionChoice = ({String agent, String model});

/// Asks the person on [machine] which agent and model discuss [task]'s idea for [project].
typedef ChooseDiscussion = Future<DiscussionChoice?> Function(
  BlockMachine machine,
  String project,
  PlanningTaskOrder task,
);

/// Starts each task the planner orders on the machine that carries its project, through the window, and keeps its offer
/// beside the machine and the container the start made.
class PlannedTaskStarts {
  final _unanswered = <String>{};

  /// Whether [offer]'s start got no answer in this window, so its task may stand though no machine lists it yet.
  bool unanswered(String offer) => _unanswered.contains(offer);

  /// Asks [window], keeps offers in [kept] and names each provider by [providerOf].
  PlannedTaskStarts({required this.window, required this.kept, required this.providerOf});

  /// The window.
  final BlockHost window;

  /// Where an offer is kept.
  final KeptStarts kept;

  /// The name of the provider of planning whose source this is, or null where none is.
  final String? Function(PlanningSource source) providerOf;

  /// The machine a project's tasks run on, or null where none is watched.
  BlockMachine? machineFor(String project) => plannedTaskMachine(
    window.machines.value,
    (machine) => machine.watched && (machine.projects ?? const []).any((each) => each.name == project),
  );

  /// The machine listed by that name, or null where none is, or more than one: then no task is followed or stopped by
  /// a guess.
  BlockMachine? machineNamed(String name) {
    final named = window.machines.value.where((machine) => machine.name == name).toList();
    return named.length == 1 ? named.single : null;
  }

  /// Told each start confirmed with its task's name.
  void Function(PlannedOffer kept)? onConfirmed;

  /// Asks the person for a discussion's agent and model; where none asks, the order's own are taken.
  ChooseDiscussion? chooseDiscussion;

  final _startedOn = <(String, String), String>{};

  /// The machine a task this window started for [project] runs on, by the container Start made; after a restart, the
  /// watched machine its kept offer names.
  BlockMachine? startedOn(String project, String container) => switch (_startedOn[(project, container)]) {
    final id? => window.machines.value.where((machine) => machine.id == id).firstOrNull,
    null => switch (kept.plannedOffers
        .where((each) => each.container == container && each.project == project)
        .toList()) {
      [final only] => machineNamed(only.machine),
      _ => null,
    },
  };

  /// Starts [task] of [story] for [project] with exactly what the order gives, as the planning screen's start hook.
  ///
  /// A discussion of an idea is the person's: they choose its agent and model through [chooseDiscussion], and it starts
  /// over every repository of the project, read only, as no story's task.
  ///
  /// A refusal, by the machine or for want of one, is a [PlanningRefusal] in the machine's words.
  ///
  /// The window lists its operation only: a start the planner ordered after a report was pressed by nobody.
  Future<PlanningTaskStarted> call(PlanningSource source, String project, String story, PlanningTaskOrder task) =>
      _keptWhileStarting(source, project, story, task, pressed: false);

  /// Starts [task] as [call] does, for a press on the planning screen: the window opens its operation, so the
  /// person sees how far it is.
  ///
  /// The screen's run calls it having reserved the offer, so that run is told the task's reports.
  Future<PlanningTaskStarted> pressed(
    PlanningSource source,
    String project,
    String story,
    PlanningTaskOrder task,
  ) async {
    final offer = task.offer;
    final returned = Completer<void>();
    if (offer != null) _fromTheScreen[offer] = (source, returned.future);
    try {
      return await _keptWhileStarting(source, project, story, task, pressed: true);
    } on Object {
      // A Start Porelo refused is reported through the run that holds its failure; nothing else of it is.
      if (offer != null && !kept.refusedStarts.any((each) => each.offer == offer)) _fromTheScreen.remove(offer);
      rethrow;
    } finally {
      // The run keeps what Start answered only once this returned, after the microtasks it waits through.
      Timer.run(returned.complete);
    }
  }

  final _fromTheScreen = <String, (PlanningSource, Future<void>)>{};

  /// The source of the screen's run that handed [offer] to Start in this window's life, once that run holds what
  /// Start answered; null where the window asked Start itself, or before this window started.
  Future<PlanningSource?> screenRunOf(String offer) async {
    final (source, returned) = _fromTheScreen[offer] ?? (null, null);
    if (returned == null) return null;
    await returned;
    return source;
  }

  /// Forgets that the screen's run handed [offer] on, where its reports go past that run.
  void notFromTheScreen(String offer) => _fromTheScreen.remove(offer);

  Future<PlanningTaskStarted> _keptWhileStarting(
    PlanningSource source,
    String project,
    String story,
    PlanningTaskOrder task, {
    required bool pressed,
  }) async {
    final offer = task.offer;
    if (offer != null) _starting.add(offer);
    try {
      return await _start(source, project, story, task, pressed: pressed);
    } finally {
      if (offer != null) {
        _starting.remove(offer);
        _ownNames.remove(offer);
      }
    }
  }

  final _starting = <String>[];

  /// How many names a reviewer of one repository is tried under before its start is refused.
  static const mostReviewerNames = 9;

  /// The names of their own a start of this window holds until it ends, by its offer: a second such start of the same
  /// repository reads the machine's tasks before the first one's stands.
  final _ownNames = <String, (String, String, String)>{};

  /// The task name a [reviewer] of [repository], or an author building an issue its run held back, starts under: never
  /// the repository's own task, which the push's reviewer may not take and whose running author would take the build
  /// over, never one a task of [project] holds, stopped or not, since Start would take that one up again with its older
  /// head and points, and never one Porelo would refuse as a name. Refused before any offer is handed where the
  /// machine's tasks cannot be read or no name is left.
  Future<String> _ownName(
    BlockMachine machine,
    String project,
    String repository,
    String? offer, {
    required bool reviewer,
  }) async {
    final who = reviewer ? 'the reviewer' : 'the build';
    final List<BlockTaskRow> listed;
    try {
      listed = await window.readTasks(machine.id);
    } on Exception catch (error) {
      final words = 'The tasks on ${machine.name} could not be read to name $who of $repository: $error';
      throw PlanningRefusal('StartRefused', {'detail': words}, words);
    }
    final taken = {
      for (final each in listed)
        if (each.task.project == project) each.name,
      for (final (onMachine, ofProject, name) in _ownNames.values)
        if (onMachine == machine.id && ofProject == project) name,
    };
    String? problem;
    final first = reviewer ? '$repository-reviewer' : '$repository-2';
    final last = reviewer ? '$repository-reviewer-$mostReviewerNames' : '$repository-$mostReviewerNames';
    for (var n = reviewer ? 1 : 2; n <= mostReviewerNames; n++) {
      final name = reviewer ? (n == 1 ? first : '$repository-reviewer-$n') : '$repository-$n';
      if (taken.contains(name)) continue;
      problem = taskNameProblem(name, project: project);
      if (problem != null) continue;
      if (offer != null) _ownNames[offer] = (machine.id, project, name);
      return name;
    }
    final words = problem != null
        ? 'No task name for $who of $repository in $project is one Porelo takes: $problem'
        : reviewer
        ? 'Every reviewer name of $repository in $project on ${machine.name} is held by a task, up to '
              '$last; remove a reviewer that is done, then start this one again.'
        : 'Every name from $first to $last in $project on ${machine.name} is held by a task; remove one that is done, '
              'then start this one again.';
    throw PlanningRefusal(reviewer ? 'NoReviewerName' : 'NoTaskName', {'detail': words}, words);
  }

  /// Whether a start of [offer] runs in this window: its task is kept by that start, never by a sweep.
  bool isStarting(String offer) => _starting.contains(offer);

  Future<PlanningTaskStarted> _start(
    PlanningSource source,
    String project,
    String story,
    PlanningTaskOrder task, {
    required bool pressed,
  }) async {
    final machine = machineFor(project);
    if (machine == null) {
      const words = 'No watched machine to start the task on. Watch the machine that carries the project.';
      throw PlanningRefusal('NoMachine', {'detail': words}, words);
    }
    final discussion = task.discussion;
    // Before the offer is handed and before anything is asked of the machine: an order the window cannot start as
    // it stands starts nothing.
    final parts = _partsOf(task);
    final BlockStartOrder order;
    switch ((discussion, task.repository, task.result)) {
      case (true, _, _):
        // Asked before the offer is handed and before the person chooses: a machine that cannot is said at once.
        final String? why;
        try {
          why = await window.whyNotStart(machine.id, discussion: true);
        } on Exception catch (error) {
          final words = 'Whether ${machine.name} can start a discussion could not be read: $error';
          throw PlanningRefusal('StartRefused', {'detail': words}, words);
        }
        if (why != null) throw PlanningRefusal('NoDiscussion', {'detail': why}, why);
        final chosen = await (chooseDiscussion ?? _asOrdered)(machine, project, task);
        if (chosen == null) {
          const words = 'The discussion was not started.';
          throw const PlanningRefusal('NotStarted', {'detail': words}, words);
        }
        // The person chose for the machine the form named; one no longer watched, or no longer the project's, is
        // never started on in its place.
        if (machineFor(project)?.id != machine.id) {
          final words = '${machine.name} no longer carries $project for this window; the discussion was not started.';
          throw PlanningRefusal('NoMachine', {'detail': words}, words);
        }
        order = BlockStartOrder(
          project: project,
          agent: chosen.agent,
          model: chosen.model,
          mode: task.mode,
          prompt: task.prompt,
          parts: parts,
          callerKey: task.offer,
          title: 'Discuss an idea in $project',
          pressed: pressed,
        );
      case (false, final repository?, final result):
        // Which task Start is asked for is the order's to say, never read from a role: one it marks to run beside
        // the repository's own task gets a free name here, since only the window reads the machine's tasks; an
        // author sent back runs the task the order names again; any other is the repository's own. The role's
        // workspace only shapes a name of the window's own.
        final named = task.ownTask
            ? await _ownName(machine, project, repository, task.offer, reviewer: task.role?.workspace == 'foreign')
            : task.task;
        order = BlockStartOrder(
          project: project,
          repository: repository,
          task: named,
          agent: task.agent,
          model: task.model,
          mode: task.mode,
          prompt: task.prompt,
          parts: parts,
          callerKey: task.offer,
          result: result,
          // The issues as the planner holds them now, each a name and a text; Start mounts them read only.
          given: {for (final file in task.given) file.name: file.text},
          // The tracker issue and phase a task of a project kept in a tracker works; absent for one kept in Markdown.
          work: switch (task.work) {
            final work? => (issue: work.issue, phase: work.phase),
            null => null,
          },
          title: 'Start ${_named(task, story)}',
          pressed: pressed,
        );
      default:
        final words = 'The planner ordered ${_named(task, story)}, which this window cannot start.';
        throw PlanningRefusal('UnknownOrder', {'detail': words}, words);
    }
    // Handed before Start is asked: whatever Start answers, this offer is not started again, unless a later window finds
    // that Start never made its task.
    if (task.offer case final offer?) {
      if (kept.planningOfferHanded(offer)) {
        const words = 'This offer has already been handed to Start.';
        throw const PlanningRefusal('OfferConsumed', {'detail': words}, words);
      }
      // Kept until its task is: a window that ends before Start answers finds the task again by the offer.
      await kept.handPlanningOffer(
        offer,
        // Nothing is kept of a discussion, so nothing of one waits to be found again.
        pending: switch (providerOf(source)) {
          _ when discussion => null,
          final provider? => PendingStart(
            offer: offer,
            machine: machine.name,
            provider: provider,
            project: project,
            story: story,
            discussion: discussion,
            result: discussion ? null : task.result,
            role: task.role?.name,
            endKind: task.role?.endKind.wire,
            issues: discussion ? const [] : task.issues,
          ),
          null => null,
        },
      );
    }
    final BlockStarted answer;
    try {
      answer = await window.startTask(machine.id, order);
    } on BlockRefusal catch (refused) {
      final words = refused.words.isEmpty ? '${machine.name} refused: ${refused.name}.' : refused.words;
      final agent = refused.parameters['agent'];
      // Said only where the window answered that its row stands.
      final offered =
          refused.name == 'SignInNeeded' &&
          agent is String &&
          window.signInNeeded(machine.id, agent, switch (refused.parameters['label']) {
            final String label when label.isNotEmpty => label,
            _ => agent,
          });
      // The window may have said so in its own words.
      const offers = 'Needs you offers its sign-in.';
      final told = offered && !words.endsWith(offers) ? '$words $offers' : words;
      // The planner is told what Porelo refused, never what the window refused before it asked.
      if (refused.byMachine) {
        await _keepRefused(source, project, story, task, machine, refused.name, refused.parameters, words);
      }
      await _refused(task.offer);
      _sayRefused(machine, project, story, task, words);
      // The board reads a refusal's detail first: it carries these words, which say the machine's own within them.
      throw PlanningRefusal(refused.name, {...refused.parameters, 'detail': told}, told, refused.notOffered);
    } on Exception catch (error) {
      if (task.offer case final offer?) _unanswered.add(offer);
      // Not answered: the task may stand, so its start stays pending and the task is found by the offer, its key.
      final words = '${machine.name} did not answer the start of ${_named(task, story)}: $error';
      _sayRefused(machine, project, story, task, words);
      throw PlanningRefusal('StartRefused', {'detail': words}, words);
    }
    if (answer.task.machine != machine.id || answer.task.project != project) {
      final words = 'The window answered a start of ${_named(task, story)} with a task elsewhere; it is not followed.';
      _sayRefused(machine, project, story, task, words);
      throw PlanningRefusal('StartRefused', {'detail': words}, words);
    }
    final container = answer.task.name;
    _startedOn[(project, container)] = machine.id;
    // A start may answer the container alone; the task's name within the project is what the machine lists for it.
    final listed =
        answer.row ?? (await window.readTasks(machine.id)).where((each) => each.task == answer.task).firstOrNull;
    final name = listed?.name ?? '';
    if (name.isEmpty) {
      final words = '${machine.name} started $container but does not list its task name.';
      throw PlanningRefusal('NotListed', {'detail': words}, words);
    }
    if ((discussion, listed) case (true, final started?)) {
      // Its idea comes back as a report its planner reads itself: nothing more is kept of it.
      if (task.offer case final offer?) await kept.forgetPendingStart(offer);
      // The person started it, so it is shown at once, as a task started by hand.
      window.openTerminal(started.task, startedNow: true);
    }
    // A discussion is no story's task: its end is the person's, not a run's to report.
    if ((task.offer, providerOf(source)) case (final offer?, final provider?) when !discussion) {
      // An end the task showed as it started is an earlier run's, never this one's.
      await kept.rememberPlanningOffer(
        machine: machine.name,
        container: container,
        offer: offer,
        provider: provider,
        project: project,
        story: story,
        task: name,
        ended: switch (listed?.agentEnd) {
          final ended? => plannedEndKey(ended),
          null => null,
        },
        run: listed?.run,
        // A planned stage hands its result file in before its end is reported.
        result: task.result,
        // What the task works on, for its tile and row.
        role: task.role?.name,
        endKind: task.role?.endKind.wire,
        issues: task.issues,
      );
      if (kept.plannedOffer(machine.name, container) case final stands?) onConfirmed?.call(stands);
    }
    return PlanningTaskStarted(task: name, container: container);
  }

  /// Writes a refused Start of [task] to the window's log, alike on every way Start refuses. The person reads it once,
  /// where it was asked for: a start pressed on the board in the board's line, a start the planner ordered after a
  /// report where the window says a refused report.
  void _sayRefused(BlockMachine machine, String project, String story, PlanningTaskOrder task, String words) {
    final said = 'Start of ${_named(task, story)} for $project on ${machine.name} was refused: $words';
    window.log(BlockLogLevel.warn, said, machine: machine.id);
  }

  /// The parts [task]'s order names, as they are: its rights always, an order naming none as an empty list, so the
  /// machine's default set never applies to a planned start. An order that reaches here was read by the planning
  /// screen, which takes none without its rights, its services and the tasks it reads, none with a right, a
  /// place or an account that is no such thing, none whose workspace is not its role's, none at another task's
  /// work without a task name of its own, and no role whose name holds a control or a direction character.
  ///
  /// One order is refused here, before anything is handed or asked: a discussion that would write. The person is
  /// told it reads every repository and pushes nothing, so one ordered otherwise is not started under those words.
  static Map<String, Object?> _partsOf(PlanningTaskOrder task) {
    if (task.discussion &&
        (!task.allRepositories || task.noGate || task.place != null || task.rights.contains('push'))) {
      const words =
          'The planner ordered a discussion that does not read every repository read only without the right to '
          'push, so nothing was started.';
      throw const PlanningRefusal('UnknownOrder', {'detail': words}, words);
    }
    return {
      'rights': task.rights,
      'projectServices': task.projectServices,
      if (task.readOnly) 'readOnly': true,
      if (task.allRepositories) 'allRepositories': true,
      if (task.noGate) 'noGate': true,
      'place': ?task.place?.toJson(),
      if (task.readLanded.isNotEmpty) 'readLanded': task.readLanded,
      'writeAs': ?task.writeAs,
    };
  }

  /// What an order's task is called where the window speaks of it: its role by the name its project gave it, as it
  /// is, never a word of the window's own.
  static String _named(PlanningTaskOrder task, String story) => task.discussion
      ? 'a discussion'
      : 'the task of the role ${task.role?.name ?? 'not named'} of $story'
            '${task.repository == null ? '' : ' in ${task.repository}'}';

  /// The refusals of Start the planner names, whose parameters it is handed; any other goes by its name and words.
  static const plannerNamedRefusals = {
    'UnknownForge',
    'NoPullRequest',
    'NotTheTasksPush',
    'StartRuleBroken',
    'RightsChanged',
    'PlaceUnreadable',
    'AdapterNotInstalled',
  };

  /// Told each refusal Porelo answered to a start of story work this window handed an offer to Start for, once it is
  /// kept to be reported to the offer's planner.
  void Function(RefusedStart refused)? onRefused;

  /// Keeps that Porelo refused [task]'s start, to be reported to its planner: only story work whose offer was handed to
  /// Start, never a discussion, which is no story's task. Not kept is said in the log; the start's refusal stands.
  Future<void> _keepRefused(
    PlanningSource source,
    String project,
    String story,
    PlanningTaskOrder task,
    BlockMachine machine,
    String name,
    Map<String, Object?> parameters,
    String words,
  ) async {
    final (offer, provider) = (task.offer, providerOf(source));
    if (offer == null || provider == null || task.discussion) return;
    try {
      final refused = RefusedStart.bounded(
        offer: offer,
        machine: machine.name,
        provider: provider,
        project: project,
        story: story,
        // The run's own name where it pushes at a gate, else its offer, as the planner keys a run that made no task.
        task: task.task ?? task.place?.gatePush ?? offer,
        name: name,
        // Only a refusal the planner names carries its values on: any other may hold what the window never shows.
        parameters: plannerNamedRefusals.contains(name) ? parameters : const {},
        detail: words,
      );
      await kept.keepRefusedStart(refused);
    } on Object catch (error) {
      window.log(
        BlockLogLevel.warn,
        'The refused start of $offer could not be kept to report: $error',
        machine: machine.id,
      );
    }
    // Told also where it could not be written: it is still reported in this window's life.
    if (kept.refusedStarts.where((each) => each.offer == offer).firstOrNull case final refused?) {
      onRefused?.call(refused);
    }
  }

  /// No task stands for [offer]: nothing is left to find again.
  Future<void> _refused(String? offer) async {
    if (offer != null) await kept.forgetPendingStart(offer);
  }

  static Future<DiscussionChoice?> _asOrdered(BlockMachine machine, String project, PlanningTaskOrder task) async =>
      (agent: task.agent, model: task.model);
}

/// How the window tells one end of a task's agent from another: when it ended, whether it finished, what it left.
/// Kept as a short line, whatever the machine wrote into its time.
String plannedEndKey(BlockAgentEnd ended) {
  final key = '${ended.at}|${ended.finished}|${ended.unpushed}'.replaceAll(RegExp(r'[\x00-\x1f]'), '?');
  return key.length > 300 ? key.substring(key.length - 300) : key;
}

part of '../board/planning_board.dart';

/// The work and the starts of a board: what its stories are at, whether one may be started or stopped, and the reservation of a start.
extension StoryStarts on ProjectBoard {
  static final _storyStarts = Expando<Map<(String, String), _StoryStart>>();

  /// Whether the board still shows [name] of the runs' source [source], which an answer asked of it was for.
  bool _sameRuns(PlannerSource source, String name) => !_disposed && identical(planner, source) && project == name;

  Map<(String, String), _StoryStart> _startsOn(PlannerSource source) => _storyStarts[source] ??= {};

  /// Prevents separate forms from requesting concurrent orders for the same story.
  Object? beginStoryStart(BoardStory story, {PlanningPassOver? passOver}) {
    if (startUnavailable(story, passOver: passOver) != null) return null;
    final token = _StoryStart();
    startWaits.remove(story.id);
    _startsOn(planner)[(project, story.id)] = token;
    _changed();
    return token;
  }

  /// An old completion must not release a newer form's reservation.
  void endStoryStart(PlannerSource source, String project, String story, Object token, {required bool accepted}) {
    final key = (project, story);
    final starts = _startsOn(source);
    final start = starts[key];
    if (start == null || !identical(start, token)) return;
    start.pending = false;
    if (!accepted || start.confirmed) starts.remove(key);
    _changed();
  }

  /// Whether the window marked seen every row of [story] that needs a person, its run's end among them, so its card
  /// no longer says so.
  bool attentionSeen(BoardStory story) {
    final seen = rowSeen;
    if (seen == null) return false;
    final rows = MachineBoards.storyAttention(this, story);
    return rows.isNotEmpty && rows.every(seen);
  }

  /// All forms share the same origin and stop epoch.
  PlanningRun runOf(String story) {
    final run = PlanningRun.on(planner, project, story);
    if (keys != null) run.keys = keys;
    return run;
  }

  void _acknowledgeStoryStart(BoardStory story) {
    final key = (project, story.id);
    final starts = _startsOn(planner);
    final start = starts[key];
    if (workOf(story)?.atWork == true) startWaits.remove(story.id);
    if (start == null) return;
    // After the order ended, the planner refuses another while a recorded run is active.
    if (!start.pending) {
      starts.remove(key);
    } else if (workOf(story)?.atWork == true) {
      start.confirmed = true;
    }
  }

  /// The latest explicit call for this snapshot, otherwise the work from its watch.
  StoryRun? workOf(BoardStory story) =>
      identical(_workSnapshots[story.id], snapshot) ? storyWork[story.id]?.work : story.work;

  /// Task outcomes are authoritative only after a complete work read.
  WorkEnded? endedOf(BoardStory story) => workOf(story)?.ended;

  bool _needsWorkRead(BoardStory story) =>
      state(story.state)?.kind == 'WORKING' &&
      (!story.workReported || story.work != null && !story.work!.tasksReported);

  /// Whether an ended outcome is current enough to resolve a retained attention row.
  bool endedCurrent(BoardStory story) =>
      !_needsWorkRead(story) ||
      identical(_workSnapshots[story.id], snapshot) &&
          !workProblems.containsKey(story.id) &&
          !workUnsupported.contains(story.id);

  /// Why a story cannot start, preserving unknown work as unknown; a row's [passOver] lets its own reason through.
  String? startUnavailable(
    BoardStory story, {
    Object? ownStart,
    List<PlanningTaskStarted> ownTasks = const [],
    PlanningPassOver? passOver,
  }) => startHold(story, ownStart: ownStart, ownTasks: ownTasks, passOver: passOver)?.words;

  /// Why a story cannot start, with the run's attention when that is what holds it.
  PlanningStartHold? startHold(
    BoardStory story, {
    Object? ownStart,
    List<PlanningTaskStarted> ownTasks = const [],
    PlanningPassOver? passOver,
  }) {
    return switch (_startUnavailable(story, ownStart: ownStart, ownTasks: ownTasks, passOver: passOver)) {
      final PlanningRunAttention attention => PlanningStartHold(attention.words, attention: attention),
      final String words => PlanningStartHold(words),
      _ => null,
    };
  }

  /// What in the story's run needs a person: its end and each issue with its reason, or null when nothing does.
  PlanningRunAttention? runAttention(BoardStory story) {
    final work = workOf(story);
    final reported = <String, RunIssue>{for (final issue in work?.issues ?? <RunIssue>[]) issue.issue: issue};
    final issues = [
      for (final id in <String>{
        for (final issue in story.issues)
          if (issue.needsYou == true || issue.readingStopped == true) issue.id,
        for (final issue in work?.issues ?? <RunIssue>[])
          if (planReasonNeedsAttention(issue.reason) || issue.needsYou == true || issue.readingStopped == true)
            issue.issue,
      })
        _issueAttention(id, reported[id], story.issues.where((issue) => issue.id == id).firstOrNull),
    ];
    if (work?.ended == null && issues.isEmpty) return null;
    return PlanningRunAttention(ended: work?.ended != null, issues: issues);
  }

  static PlanningIssueAttention _issueAttention(String id, RunIssue? work, BoardIssue? issue) => PlanningIssueAttention(
    id,
    reason: work?.reason ?? '',
    readingStopped: work?.readingStopped == true || issue?.readingStopped == true,
    needsYou: work?.needsYou == true || issue?.needsYou == true,
  );

  /// Whether [passOver] names the run shown and exactly the reason that holds the start: its issue's, with no other
  /// issue raised for another reason and no task at work; the versions the start sends bind it to the issue shown.
  bool _passes(BoardStory story, PlanningRunAttention attention, PlanningPassOver? passOver) {
    final work = workOf(story);
    if (passOver == null ||
        work == null ||
        work.atWork == true ||
        work.run != passOver.run ||
        !PlanningPassOver.reasons.contains(passOver.reason)) {
      return false;
    }
    return attention.issues.any((issue) => issue.issue == passOver.issue && issue.reason == passOver.reason) &&
        attention.issues.every((issue) => issue.reason == passOver.reason && !issue.readingStopped);
  }

  /// Why a run cannot be stopped now, or null when it can: one at work, ended with reasons or halted can.
  String? stopUnavailable(BoardStory story) {
    if (unavailableActions['StopStoryWork'] case final reason?) return reason;
    // Unlike a move, kept on a live watch: a stop ends the tasks of the run shown, which a board whose watch opens
    // anew may show at work after it ended or another started.
    if (_disposed || !live) return 'the planning board is not live';
    if (actionBusy) return 'waiting for the planner';
    final work = workOf(story);
    if (work == null) return 'no run was reported';
    final open =
        work.atWork == true ||
        work.issues.any((issue) => planReasonNeedsAttention(issue.reason) && issue.reason != 'STOPPED');
    if (!open) return 'no running or raised work was reported';
    return null;
  }

  /// A reason in words, or the run's attention when that is what holds the start.
  Object? _startUnavailable(
    BoardStory story, {
    Object? ownStart,
    List<PlanningTaskStarted> ownTasks = const [],
    PlanningPassOver? passOver,
  }) {
    final reported = stories.where((each) => each.id == story.id).firstOrNull;
    if (reported == null) return 'the story is no longer reported';
    story = reported;
    if (_startsOn(planner).containsKey((project, story.id)) &&
        !identical(_startsOn(planner)[(project, story.id)], ownStart)) {
      return 'a story start is awaiting confirmation';
    }
    if (unavailableActions['StartStoryWork'] ?? unavailableActions['ProposeStoryWork'] case final reason?) {
      return reason;
    }
    if (planner is NoPlanner) return 'this project has no planner that keeps runs';
    if (_disposed || !live || snapshot?.complete != true) return 'the planning board is not live and complete';
    if (snapshot!.revision.isEmpty) return 'the planning revision was not reported';
    if (ProjectBoard.heldBy(story.warnings) case final words?) return words;
    final kind = state(story.state)?.kind;
    if (!{'WAITING', 'WORKING', 'REVIEW', 'CLOSED'}.contains(kind)) {
      return 'the story state does not permit starting work';
    }
    if (_needsWorkRead(story) && !identical(_workSnapshots[story.id], snapshot)) {
      return workProblems[story.id] ??
          (workUnsupported.contains(story.id)
              ? 'the planner does not offer story work status'
              : 'work status not reported');
    }
    if (_needsWorkRead(story)) {
      if (workProblems[story.id] case final problem?) return problem;
      if (workUnsupported.contains(story.id)) return 'the planner does not offer story work status';
    }
    final work = workOf(story);
    if (runAttention(story) case final attention? when !_passes(story, attention, passOver)) return attention;
    if (work == null && (kind != 'WORKING' || workedByHand(story))) return null;
    return switch (work?.atWork) {
      false => null,
      true =>
        ownStart != null &&
                work!.tasks.any((task) => task.atWork == true) &&
                work.tasks
                    .where((task) => task.atWork == true)
                    .every((task) => ownTasks.any((own) => own.task == task.task && own.container == task.containerId))
            ? null
            : 'work is already running',
      null => 'work status not reported',
    };
  }

  /// Reports an action error and redraws every consumer of this board.
  void reportActionProblem(Object error, {Future<void> Function()? again}) {
    if (_disposed) return;
    _keepRefusal(error, action: true);
    actionProblem = planningFailureWords(error);
    certifyAgain = again;
    _changed();
  }

  /// Asks the window once more for the key it refused, as the person asked by Certify again.
  Future<void> retryCertify() async {
    final again = certifyAgain;
    if (_disposed || again == null) return;
    certifyAgain = null;
    actionProblem = null;
    _changed();
    await again();
  }

  /// Says on the board what the starts of [story]'s order wait for in Porelo, which only the person lifts there; a wait
  /// for the person's key is not said, for the window presses that.
  void noteStartWaits(String story, Iterable<PlanningStartedTask> starts) {
    if (_disposed) return;
    final waits = {
      for (final start in starts)
        if (start.state == PlanningStartState.waiting) ?start.waitsOn,
    };
    final words = [
      if (waits.contains(PlanningStartWait.vaultLocked)) 'the Porelo-Vault is locked. Unlock it in Porelo',
      if (waits.contains(PlanningStartWait.startsHeld))
        'Porelo holds the starts on this machine. Lift the hold in Porelo',
    ];
    if (words.isEmpty) return;
    startWaits[story] = 'The start of ${planningShown(story, multiline: false)} waits: ${words.join('; ')}.';
    _changed();
  }

  /// Says why [story]'s start, which goes on after its form closed, was refused or failed.
  ///
  /// With [again], the board offers Certify again for a key the window refused, which runs it once more.
  void reportStartProblem(String story, Object error, {Future<void> Function()? again}) {
    if (_disposed) return;
    _keepRefusal(error, action: true);
    actionProblem = 'Start work on ${planningShown(story, multiline: false)}: ${planningFailureWords(error)}';
    certifyAgain = again;
    _changed();
  }

  Future<void> _readWork(BoardSnapshot reply, int generation) async {
    final source = planner;
    // A board without a planner has no runs to ask for, and lacks nothing a planner would offer.
    if (source is NoPlanner) return;
    final name = project;
    bool current() => !_disposed && generation == _generation && identical(snapshot, reply);
    for (final story in reply.stories) {
      if (!current()) return;
      storyWork.remove(story.id);
      _workSnapshots.remove(story.id);
      if (!_needsWorkRead(story)) {
        workProblems.remove(story.id);
        workUnsupported.remove(story.id);
        _acknowledgeStoryStart(story);
        continue;
      }
      try {
        final answer = await source.getStoryWork(name, story.id);
        if (!current()) return;
        if (answer.work != null && !answer.work!.tasksReported) {
          throw const FormatException('The planner did not report the work tasks.');
        }
        runOf(story.id).observe(answer.work);
        storyWork[story.id] = answer;
        _workSnapshots[story.id] = reply;
        _acknowledgeStoryStart(story);
        workProblems.remove(story.id);
        workUnsupported.remove(story.id);
      } catch (error) {
        if (!current()) return;
        storyWork.remove(story.id);
        _workSnapshots.remove(story.id);
        if (planningUnsupported(error)) {
          workUnsupported.add(story.id);
          workProblems.remove(story.id);
        } else {
          workProblems[story.id] = planningFailureWords(error);
        }
      }
      _changed();
    }
    if (!current()) return;
    final ids = reply.stories.map((story) => story.id).toSet();
    storyWork.removeWhere((id, _) => !ids.contains(id));
    _workSnapshots.removeWhere((id, _) => !ids.contains(id));
    workProblems.removeWhere((id, _) => !ids.contains(id));
    workUnsupported.removeWhere((id) => !ids.contains(id));
    _changed();
  }

  /// Asks the person through [choose] which agent and model discuss [idea], then the planner for the discussion, which
  /// it starts itself; [press] then does the window's part for a start the person pressed. Answers the planner's
  /// start, or null where the person turned the form away or the planner did not take it.
  ///
  /// The task belongs to no story: no run is started or told of it.
  Future<PlanningStartedTask?> discussIdea(
    String idea, {
    PlanningChooseDiscussion? choose,
    PlanningPress? press,
  }) async {
    if (_disposed || discussing) return null;
    final source = planner;
    final name = project;
    discussing = true;
    _beginAction();
    _changed();
    try {
      final PlanningDiscussionChoice? chosen;
      if (choose != null) {
        chosen = await choose(source, name);
        // The person turned the form away: their own choice, and nothing is asked of the planner.
        if (chosen == null || !_sameRuns(source, name)) return null;
      } else {
        chosen = null;
      }
      final discussion = await source.discussIdea(name, idea, agent: chosen?.agent, model: chosen?.model);
      // A board that moved to another project meanwhile asks nothing more of the person for this discussion.
      if (!_sameRuns(source, name)) return discussion.start;
      if (discussion.start.refusal case final refusal?) {
        throw PlanningRefusal(refusal.name, refusal.parameters, refusal.detail);
      }
      if (press != null && discussion.start.waitsForKey) {
        Future<void> certify() async {
          try {
            await press(source, name, '', discussion.task);
          } catch (error) {
            if (_sameRuns(source, name)) reportActionProblem(error, again: certify);
          }
        }

        await certify();
      }
      return discussion.start;
    } catch (error) {
      if (_sameRuns(source, name)) {
        reportActionProblem(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          unavailableActions['DiscussIdea'] = planningFailureWords(error);
        }
      }
      return null;
    } finally {
      // A watch that failed or opened anew meanwhile leaves the board the discussion was asked on.
      if (_sameRuns(source, name)) {
        discussing = false;
        _changed();
      }
    }
  }

  /// Stops work without moving the story locally, naming [run], the run shown when the person asked to stop.
  Future<void> stopWork(
    String story, {
    required String? run,
    required String revision,
    required PlannerSource source,
    required String sourceProject,
  }) async {
    if (_disposed || actionBusy) return;
    if (!live ||
        !identical(planner, source) ||
        project != sourceProject ||
        snapshot?.complete != true ||
        !stories.any((each) => each.id == story && stopUnavailable(each) == null)) {
      actionProblem = 'The board changed while Stop work was open. Open it again for the current run.';
      _changed();
      return;
    }
    final tasks = runOf(story)..cancel();
    actionBusy = true;
    _beginAction();
    final name = sourceProject;
    _changed();
    final write = _beginWrite(tracker, name);
    try {
      final answer = await source.stopStoryWork(name, story, run: run);
      tasks.observe(answer.work);
      // The planner stops the run's tasks itself.
      if (_sameRuns(source, name)) applyWork(story, answer);
      // The stop changes the work at the revision the board stands at, so any board since it began ends its wait.
      _awaitShown(write);
    } catch (error) {
      _endWrite(write);
      if (_sameRuns(source, name)) {
        reportActionProblem(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          unavailableActions['StopStoryWork'] = planningFailureWords(error);
        }
      }
    } finally {
      if (_sameRuns(source, name)) _endAction();
    }
  }

  /// The versions the board shows of [ids], by id, from its stories, their issues, the issues in no story and the
  /// issues made outside the project; an id it does not show is left out, so the planner names it as missing rather
  /// than taking it as seen.
  Map<String, String> seenOf(Iterable<String> ids) => snapshot?.versionsOf(ids) ?? <String, String>{};

  /// Applies a run reply immediately, independently of a subsequent board reload.
  void applyWork(String story, StoryWorkStatus status) {
    if (_disposed) return;
    storyWork[story] = status;
    if (snapshot case final current?) _workSnapshots[story] = current;
    _changed();
  }

  /// Marks each run a confirmed save stopped as cut, as the story's Stop does; the planner stops their tasks itself.
  Future<void> _endStopped(TrackerSource source, String name, List<StoppedRun> stopped) async {
    for (final each in stopped) {
      runOf(each.story).cancel();
    }
  }
}

part of 'planning_board.dart';

/// What the person asks of the board: moves, corrections, choices, creating and reloading; each is saved through the board.
extension BoardCommands on PlanningBoard {
  /// Why a new issue cannot be added now, or null when it can.
  String? get newIssueUnavailable =>
      unavailableActions['CreateIssue'] ??
      (_disposed || !live
          ? 'the planning board is not live'
          : snapshot == null || snapshot!.revision.trim().isEmpty
          ? 'the planning revision was not reported'
          : actionBusy || saving
          ? 'waiting for the planner'
          : repositories.isEmpty
          ? 'no repository was reported'
          : null);

  /// Adds an idea as a new issue against the revision the board shows; answers its id, or null after a refusal,
  /// whose words stand in [actionProblem] and which stays in [refusal], as every board action's does. [confirm] sends
  /// it with the lines the planner warned of confirmed.
  Future<String?> createIssue(
    String repository,
    String title,
    String mustBeTrue,
    String? size, {
    IssueWorker worker = IssueWorker.agent,
    String? task,
    bool confirm = false,
  }) async {
    if (newIssueUnavailable case final reason?) {
      actionProblem = 'No new issue: $reason.';
      _changed();
      return null;
    }
    final source = backend;
    final name = project;
    actionBusy = true;
    _beginAction();
    _changed();
    try {
      // A new issue in no story changes no item that stands, so it names no versions.
      return (await source.createIssue(
        name,
        repository,
        title,
        mustBeTrue,
        size,
        const {},
        worker: worker,
        task: task,
        confirm: confirm,
      )).id;
    } catch (error) {
      if (_sameBoard(source, name)) {
        reportActionProblem(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          unavailableActions['CreateIssue'] = planningFailureWords(error);
        }
      }
      return null;
    } finally {
      if (_sameBoard(source, name)) _endAction();
    }
  }

  Future<bool> _saveChoice({
    required String id,
    required String? seen,
    required String revision,
    required PlanningSource source,
    required String name,
    required ({String? value})? Function(PlanningSnapshot) valueOn,
    required Future<void> Function(Map<String, String>) save,
  }) async {
    try {
      await save(seenOf([id]));
      return true;
    } catch (error, stack) {
      if (!planningRefused(error, 'ItemChanged')) rethrow;
      if (!_sameBoard(source, name)) return false;
      if (snapshot?.revision == revision) {
        final (PlanningSnapshot, int) reply;
        try {
          reply = await _read();
        } catch (_) {
          // The board read's own failure reaches the person through the watch; the action stays refused as stale.
          Error.throwWithStackTrace(error, stack);
        }
        if (!_sameBoard(source, name)) return false;
        _acceptNewest(reply.$1, reply.$2);
      }
      if (!_sameBoard(source, name)) return false;
      final current = snapshot;
      if (current == null || !current.complete || current.revision.isEmpty || current.revision == revision) {
        rethrow;
      }
      final found = valueOn(current);
      if (found == null) {
        reportActionProblem('$id is no longer on the board; choose again.');
        return false;
      }
      if (found.value != seen) {
        reportActionProblem('$id changed meanwhile to ${found.value ?? 'none'}; choose again.');
        return false;
      }
      // Changed elsewhere but not in what was chosen: saved again over the version now shown.
      await save(seenOf([id]));
      return true;
    }
  }

  /// Why [story]'s priority cannot be changed now, or null when it can.
  String? priorityUnavailable(String story) =>
      unavailableActions['SetPriority'] ??
      (_disposed || !live
          ? 'the planning board is not live'
          : snapshot == null || snapshot!.revision.trim().isEmpty
          ? 'the planning revision was not reported'
          : actionBusy || saving
          ? 'waiting for the planner'
          : story.isEmpty || !snapshot!.stories.any((reported) => reported.id == story)
          ? 'the story is not on the board'
          : PlanningBoard.heldBy(
              snapshot!.stories.firstWhere((reported) => reported.id == story).warnings,
              change: true,
            ));

  /// Why [story]'s priority cannot be set to [choice] now, or null when it can: as [priorityUnavailable], and a
  /// choice below the highest priority of the story's open issues, which the planner refuses.
  String? priorityChoiceUnavailable(String story, String choice) {
    if (priorityUnavailable(story) case final reason?) return reason;
    final least = snapshot!.stories.firstWhere((reported) => reported.id == story).leastPriority;
    final floor = least == null ? -1 : planningPriorities.indexOf(least);
    return floor >= 0 && planningPriorities.indexOf(choice) > floor ? 'its open issues ask for $least or higher' : null;
  }

  /// Sets [story]'s priority, one of [planningPriorities], against the revision the board shows; the choice stays
  /// pending until a board carries it. Answers whether the planner took it; a refusal's words stand in
  /// [actionProblem] as every board action's do.
  Future<bool> setPriority(String story, String priority) async {
    if (priorityChoiceUnavailable(story, priority) case final reason?) {
      actionProblem = 'No priority: $reason.';
      _changed();
      return false;
    }
    _beginAction();
    final source = backend;
    final name = project;
    final revision = snapshot!.revision;
    final seen = snapshot!.stories.firstWhere((each) => each.id == story).priority;
    final pending = _PendingPriority(priority, revision);
    _priorities[story] = pending;
    actionBusy = true;
    _changed();
    try {
      final saved = await _saveChoice(
        id: story,
        seen: seen,
        revision: revision,
        source: source,
        name: name,
        valueOn: (board) => switch (board.stories.where((each) => each.id == story).firstOrNull) {
          final found? => (value: found.priority),
          null => null,
        },
        save: (seen) async {
          pending.revision = snapshot?.revision ?? revision;
          await source.setPriority(name, story, priority, seen);
        },
      );
      if (!saved) {
        if (_sameBoard(source, name) && identical(_priorities[story], pending)) _priorities.remove(story);
        return false;
      }
      if (_sameBoard(source, name) && identical(_priorities[story], pending)) {
        pending.answered = true;
        // A board that arrived before the answer may carry it already.
        if (snapshot case final current?) _reconcilePriorities(current);
      }
      return true;
    } catch (error) {
      if (_sameBoard(source, name)) {
        if (identical(_priorities[story], pending)) _priorities.remove(story);
        reportActionProblem(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          unavailableActions['SetPriority'] = planningFailureWords(error);
        }
      }
      return false;
    } finally {
      if (_sameBoard(source, name)) _endAction();
    }
  }

  /// Whether [id] is being read anew now.
  bool readingAnew(String id) => _readingAnew.contains(id);

  /// Why [id] cannot be read anew now, or null when it can. A read anew holds no move and no save: the board read
  /// after it comes on the watch, as any other.
  String? readAnewUnavailable(String id) =>
      unavailableActions['RefreshItem'] ??
      (_disposed || !live
          ? 'the planning board is not live'
          : id.isEmpty
          ? 'the item has no id'
          : _readingAnew.contains(id)
          ? 'it is being read anew'
          : null);

  /// Has the planner read the story or issue [id] anew from the tracker, so a change made there by hand shows without
  /// a read of the whole project. Answers whether the planner read it; a refusal's words stand in [actionProblem], and
  /// a store that reads only whole takes the action off this board.
  Future<bool> readAnew(String id) async {
    if (readAnewUnavailable(id) case final reason?) {
      actionProblem = 'Not read anew: $reason.';
      _changed();
      return false;
    }
    final source = backend;
    final name = project;
    _readingAnew.add(id);
    _changed();
    try {
      await source.refreshItem(name, id);
      return true;
    } catch (error) {
      if (_sameBoard(source, name)) {
        reportActionProblem(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          unavailableActions['RefreshItem'] = planningFailureWords(error);
        }
      }
      return false;
    } finally {
      _readingAnew.remove(id);
      if (!_disposed) _changed();
    }
  }

  /// Why [issue]'s priority cannot be set to [choice] now, or null when it can: as a story's, and its own priority.
  String? issuePriorityUnavailable(PlanIssue issue, String choice) =>
      unavailableActions['SetIssueFields'] ??
      (_disposed || !live
          ? 'the planning board is not live'
          : snapshot == null || snapshot!.revision.trim().isEmpty
          ? 'the planning revision was not reported'
          : actionBusy || saving
          ? 'waiting for the planner'
          : seenOf([issue.id]).isEmpty
          ? 'the issue is not on the board'
          : PlanningBoard.heldBy(issue.warnings, change: true) ??
                ((_issuePriorities[issue.id]?.priority ?? issue.priority) == choice
                    ? 'it is the issue\'s priority'
                    : null));

  /// Sets [issue]'s priority, one of [planningPriorities], against the version the board shows; a priority above its
  /// story's raises the story in the same save, as the planner answers. Answers whether the planner took it; a
  /// refusal's words stand in [actionProblem].
  Future<bool> setIssuePriority(PlanIssue issue, String priority) async {
    if (issuePriorityUnavailable(issue, priority) case final reason?) {
      actionProblem = 'No priority: $reason.';
      _changed();
      return false;
    }
    _beginAction();
    final source = backend;
    final name = project;
    final revision = snapshot!.revision;
    final pending = _PendingPriority(priority, revision);
    _issuePriorities[issue.id] = pending;
    actionBusy = true;
    _changed();
    try {
      final saved = await _saveChoice(
        id: issue.id,
        seen: issue.priority,
        revision: revision,
        source: source,
        name: name,
        valueOn: (board) => switch ([
          ...board.stories.expand((story) => story.issues),
          ...board.noStory,
        ].where((each) => each.id == issue.id).firstOrNull) {
          final found? => (value: found.priority),
          null => null,
        },
        save: (seen) async {
          pending.revision = snapshot?.revision ?? revision;
          await source.setIssuePriority(name, issue.id, priority, seen);
        },
      );
      if (_sameBoard(source, name) && identical(_issuePriorities[issue.id], pending)) {
        if (!saved) {
          _issuePriorities.remove(issue.id);
        } else {
          // Pending until a board carries it, so the same choice is not offered again meanwhile.
          pending.answered = true;
          if (snapshot case final current?) _reconcilePriorities(current);
        }
      }
      return saved;
    } catch (error) {
      if (_sameBoard(source, name)) {
        if (identical(_issuePriorities[issue.id], pending)) _issuePriorities.remove(issue.id);
        reportActionProblem(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          unavailableActions['SetIssueFields'] = planningFailureWords(error);
        }
      }
      return false;
    } finally {
      if (_sameBoard(source, name)) _endAction();
    }
  }

  /// Why the held save [save] cannot be resent or dropped now, or null when it can.
  /// A line whose list of folded saves cannot be read is neither resent nor dropped, as the view offers neither.
  String? heldSaveUnavailable(String save) {
    if (_disposed || !live) return 'the planning board is not live';
    if (actionBusy || saving) return 'waiting for the planner';
    final held = heldSaves.where((each) => each.id == save).firstOrNull;
    if (held == null) return 'the save is no longer held';
    return held.savesUnreadable ? 'the planner\'s list of the saves in this line cannot be read' : null;
  }

  /// Sends the held save [save] again; answers whether the planner wrote it. The board that follows no longer holds
  /// it; a refusal's words stand in [actionProblem].
  Future<bool> resendSave(String save) async {
    final held = heldSaves.where((each) => each.id == save).firstOrNull;
    if (held != null && !held.resendable) {
      actionProblem = 'The save was not resent: the planner does not resend it.';
      heldSavesProblem = actionProblem;
      _changed();
      return false;
    }
    return _heldSaveCall(save, 'resent', (source, name) => source.resendSave(name, save));
  }

  /// Drops the held save [save], writing nothing; answers whether the planner dropped it. The board no longer holds
  /// it at the revision it stands at, so the drop ends on any board the watch brings since it began.
  Future<bool> dropSave(String save) =>
      _heldSaveCall(save, 'dropped', (source, name) => source.dropSave(name, save), awaitsBoard: true);

  Future<bool> _heldSaveCall(
    String save,
    String done,
    Future<void> Function(PlanningSource, String) call, {
    bool awaitsBoard = false,
  }) async {
    if (heldSaveUnavailable(save) case final reason?) {
      actionProblem = 'The save was not $done: $reason.';
      heldSavesProblem = actionProblem;
      _changed();
      return false;
    }
    _beginAction();
    final source = backend;
    final name = project;
    actionBusy = true;
    _changed();
    final write = awaitsBoard ? _beginWrite(source, name) : null;
    try {
      await call(source, name);
      // A save no longer held shows only on the stream's board, which alone names the held saves.
      if (write != null) _awaitShown(write, streamOnly: true);
      return true;
    } catch (error) {
      if (write != null) _endWrite(write);
      if (_sameBoard(source, name)) {
        heldSavesProblem = planningFailureWords(error);
        reportActionProblem(error);
      }
      return false;
    } finally {
      if (_sameBoard(source, name)) _endAction();
    }
  }

  /// Drops each pending priority the board carries, or whose save was answered and a newer board has come since.
  void _reconcilePriorities(PlanningSnapshot reply) {
    if (!reply.complete || reply.revision.isEmpty) return;
    _priorities.removeWhere((story, pending) {
      final reported = reply.stories.where((candidate) => candidate.id == story).firstOrNull;
      return reported == null ||
          reported.priority == pending.priority ||
          pending.answered && reply.revision != pending.revision;
    });
    final issues = [...reply.stories.expand((story) => story.issues), ...reply.noStory];
    _issuePriorities.removeWhere((id, pending) {
      final reported = issues.where((candidate) => candidate.id == id).firstOrNull;
      return reported == null ||
          reported.priority == pending.priority ||
          pending.answered && reply.revision != pending.revision;
    });
  }

  /// Why the labels of [item], a story when [story] holds and an issue otherwise, cannot be changed now, or null when
  /// they can.
  String? labelsUnavailable(String item, {required bool story}) =>
      unavailableActions['SetLabels'] ??
      (_disposed || !live
          ? 'the planning board is not live'
          : snapshot?.complete != true
          ? 'the planning board is not complete'
          : snapshot!.revision.trim().isEmpty
          ? 'the planning revision was not reported'
          : actionBusy || saving
          ? 'waiting for the planner'
          : switch (_labelled(snapshot!, item, story: story)) {
              null => story ? 'the story is not on the board' : 'the issue is not on the board',
              final found => PlanningBoard.heldBy(found.warnings, change: true),
            });

  /// The labels and warnings of [item] on [board], a story's when [story] holds; null when the board does not show it.
  ({List<String> labels, List<PlanWarning> warnings})? _labelled(
    PlanningSnapshot board,
    String item, {
    required bool story,
  }) {
    if (story) {
      final found = board.stories.where((each) => each.id == item).firstOrNull;
      return found == null ? null : (labels: found.labels, warnings: found.warnings);
    }
    final found = [
      ...board.stories.expand((each) => each.issues),
      ...board.noStory,
    ].where((each) => each.id == item).firstOrNull;
    return found == null ? null : (labels: found.labels, warnings: found.warnings);
  }

  /// The topic labels among [labels], in any case, in the order of [planningTopicLabels], as one value to compare.
  static String _topicOf(List<String> labels) {
    final carried = {for (final label in labels) ?planningTopicLabelOf(label)};
    return [
      for (final label in planningTopicLabels)
        if (carried.contains(label)) label,
    ].join(',');
  }

  /// Sets the topic labels [item] carries after the save, a story's when [story] holds, against the revision the board
  /// shows; a label of the person's own on it stays. Answers the planner's words for a refusal, which also stand in
  /// [actionProblem], or null once it is saved.
  Future<String?> setLabels(String item, List<String> labels, {required bool story}) async {
    if (labelsUnavailable(item, story: story) case final reason?) {
      actionProblem = 'No labels change: $reason.';
      _changed();
      return actionProblem;
    }
    _beginAction();
    final source = backend;
    final name = project;
    final revision = snapshot!.revision;
    final chosen = [
      for (final label in planningTopicLabels)
        if (labels.contains(label)) label,
    ];
    actionBusy = true;
    _changed();
    try {
      final saved = await _saveChoice(
        id: item,
        seen: _topicOf(_labelled(snapshot!, item, story: story)!.labels),
        revision: revision,
        source: source,
        name: name,
        valueOn: (board) => switch (_labelled(board, item, story: story)) {
          final found? => (value: _topicOf(found.labels)),
          null => null,
        },
        save: (seen) async {
          await source.setLabels(name, item, chosen, seen, story: story);
        },
      );
      if (!saved) return actionProblem ?? 'The board changed before the labels could be saved.';
      return null;
    } catch (error) {
      if (_sameBoard(source, name)) {
        reportActionProblem(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          unavailableActions['SetLabels'] = planningFailureWords(error);
        }
      }
      return planningFailureWords(error);
    } finally {
      if (_sameBoard(source, name)) _endAction();
    }
  }

  /// Why who works [issue] cannot be changed now, or null when it can.
  String? workerUnavailable(PlanIssue issue) =>
      unavailableActions['SetWorker'] ??
      (issue.parent != null
          ? 'a sub-issue is worked as its parent ${issue.parent} is'
          : issue.worker == null
          ? 'the planner did not report who works it'
          // Unlike a move, kept on a live watch: who works an issue decides whether a run takes it, and a board whose
          // watch opens anew may show a run that ended or miss one that started.
          : _disposed || !live
          ? 'the planning board is not live'
          : snapshot?.complete != true
          ? 'the planning board is not complete'
          : snapshot!.revision.trim().isEmpty
          ? 'the planning revision was not reported'
          : actionBusy || saving
          ? 'waiting for the planner'
          : _moving(issue)
          ? 'it or a sub-issue has a move being saved'
          : null);

  /// Whether [issue] or one of its sub-issues has a move being saved, which a worker change would make the save refuse.
  bool _moving(PlanIssue issue) {
    final moving = pendingIssues.keys.toSet();
    return moving.contains(issue.id) ||
        [
          ...stories.expand((story) => story.issues),
          ...noStory,
        ].any((each) => each.parent == issue.id && moving.contains(each.id));
  }

  /// Sets who works [issue] against the revision the board shows; answers the planner's words for a refusal, which
  /// also stand in [actionProblem], or null once it is saved.
  Future<String?> setWorker(PlanIssue issue, IssueWorker worker) async {
    if (workerUnavailable(issue) case final reason?) {
      actionProblem = 'No worker change: $reason.';
      _changed();
      return actionProblem;
    }
    _beginAction();
    final source = backend;
    final name = project;
    final revision = snapshot!.revision;
    actionBusy = true;
    _changed();
    try {
      final saved = await _saveChoice(
        id: issue.id,
        seen: issue.worker?.wire,
        revision: revision,
        source: source,
        name: name,
        valueOn: (board) => switch ([
          ...board.stories.expand((story) => story.issues),
          ...board.noStory,
        ].where((each) => each.id == issue.id).firstOrNull) {
          final found? => (value: found.worker?.wire),
          null => null,
        },
        save: (seen) async {
          await source.setWorker(name, issue.id, worker, seen);
        },
      );
      if (!saved) return actionProblem ?? 'The board changed before the worker could be saved.';
      return null;
    } catch (error) {
      if (_sameBoard(source, name)) {
        reportActionProblem(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          unavailableActions['SetWorker'] = planningFailureWords(error);
        }
      }
      return planningFailureWords(error);
    } finally {
      if (_sameBoard(source, name)) _endAction();
    }
  }

  /// Ends a story action's wait for the planner, on the board it was asked on whatever its watch did meanwhile; a
  /// Reload's reopen asked for during it opens now.
  void _endAction() {
    actionBusy = false;
    _changed();
    if (_reopenQueued) unawaited(_reopen());
    // Moves made while it waited are saved against the board it left.
    _drainQueue();
  }

  /// Replaces the source, canceling its silent watch before accepting another project's replies.
  Future<void> changeProject(PlanningSource next, String name) async {
    if (_disposed) return;
    // A move still asked about was never confirmed, so it goes with the project it was shown for, said, and the save it
    // held ends, so the switch runs now.
    if (question case final asked?) {
      _addProblem(planningShown('${asked.move.id} was not moved: planning was opened anew before it was confirmed.'));
      if (asked.queued) {
        // Asked early, it holds no save of its own: it leaves the queue, and the save it waited behind runs on.
        _dropEarlyQuestion(asked);
      } else {
        _dropQuestion();
        _reopenQueued = false;
        _finishOperation(drain: false);
      }
    }
    // Moves queued on this board are never saved against another one.
    if (!identical(backend, next) || project != name) _dropQueue();
    if (saving) {
      _queuedProject = (next, name);
      return;
    }
    final sameProject = identical(backend, next) && project == name;
    // Story ids repeat across projects, so a fold made in one must not fold a card of another.
    if (project != name) {
      preferences.expandedNoStoryStates.clear();
      preferences.allNoStoryStates.clear();
    }
    final generation = ++_generation;
    _stopFollowingReconnect();
    catchingUp = false;
    live = false;
    reopening = false;
    _reopenQueued = false;
    if (!sameProject) {
      // Ended before the old watch is cancelled, so no deadline reads the old project from under the new one.
      for (final write in _writes) {
        write.deadline?.cancel();
        write.deadline = null;
        write.waiting = false;
      }
      _writes.clear();
    }
    final watching = _watching;
    _watching = null;
    if (watching != null) await watching.cancel();
    if (_disposed || generation != _generation) return;
    backend = next;
    project = name;
    if (!sameProject) {
      snapshot = null;
      _shownSynthetic = false;
      _readSince = null;
      _repositories = const [];
      _repositoryWarnings = const [];
      _pending.clear();
      _priorities.clear();
      moveProblem = null;
      storyWork.clear();
      startWaits.clear();
      workProblems.clear();
      _workSnapshots.clear();
      workUnsupported.clear();
      unavailableActions.clear();
      _clearRefusal(action: true);
      actionProblem = null;
      heldSavesProblem = null;
      _queue.clear();
      _cardRefusals.clear();
    }
    actionBusy = false;
    discussing = false;
    problem = null;
    unsupported = false;
    live = false;
    _listen();
    _changed();
  }

  /// Restarts this project's watch after a failure, retaining its last snapshot and view choices.
  Future<void> retry() => changeProject(backend, project);

  /// Reads the board again from the planner's store, without a fetch, once a save under way has ended: the project's
  /// store was opened anew on another directory, whose board stands in for the one shown. A watch that ended, as on a
  /// directory refused, is opened anew; a live one is read beside. Nothing is read once another board is shown.
  Future<void> readAgain() async {
    final source = backend;
    final name = project;
    while (saving && !_disposed && _sameBoard(source, name)) {
      await _nextChange();
    }
    if (_disposed || !_sameBoard(source, name)) return;
    if (live) return reload();
    return retry();
  }

  Future<void> _nextChange() {
    final changed = Completer<void>();
    void once() {
      removeListener(once);
      if (!changed.isCompleted) changed.complete();
    }

    addListener(once);
    return changed.future;
  }

  /// Brings the board to what the repositories hold now, whatever its state: the planner fetches them, and a stream
  /// that is down or a board whose watch failed has its watch opened anew, whose first answer is the board read anew.
  /// The board shown keeps taking moves meanwhile.
  Future<void> reloadPlanning() async {
    if (_disposed || saving || fetching) return;
    _beginAction();
    if (live) return reload(fetch: true);
    final source = backend;
    final name = project;
    String? refused;
    Object? refusedError;
    // Taken at once, so a move made while the planner fetches is saved against the board shown.
    reopening = snapshot?.complete == true;
    fetching = true;
    _changed();
    // Moves queued while the watch was lost go on against the board shown.
    _drainQueue();
    try {
      await source.refreshProject(name);
    } catch (error) {
      // The watch is opened anew all the same; a fetch the planner refused is said, not taken for a fresh board.
      refused = planningFailureWords(error);
      refusedError = error;
    } finally {
      fetching = false;
    }
    if (!_sameBoard(source, name)) return;
    moveProblem = refused;
    // A fetch that timed out while the read it began goes on is taken back by that read's progress.
    if (refusedError == null) {
      _reloadProblem = null;
      _reloadRead = null;
    } else {
      _bindReloadProblem(refusedError);
    }
    if (_queuedProject != null) {
      // A project chosen meanwhile is opened by the save's end instead.
      reopening = false;
      _changed();
      return;
    }
    await _reopen();
    // Kept past the new watch's start, so a board it reads afterwards is what clears it.
    if (refusedError != null && _sameBoard(source, name)) {
      _keepReloadRefusal(refusedError);
      _changed();
    }
  }

  /// Opens this project's watch anew and keeps everything shown: the board, its moves in flight, its figures and the
  /// view's choices. While a save runs, a move is asked about or a story action waits for the planner, it waits for
  /// their end, so their answer reaches the board they were made on.
  Future<void> _reopen() async {
    if (_disposed) return;
    if (saving || question != null || actionBusy) {
      _reopenQueued = true;
      _changed();
      return;
    }
    _reopenQueued = false;
    reopening = snapshot?.complete == true;
    final generation = ++_generation;
    _stopFollowingReconnect();
    catchingUp = false;
    live = false;
    final watching = _watching;
    _watching = null;
    if (watching != null) await watching.cancel();
    if (_disposed || generation != _generation) return;
    problem = null;
    unsupported = false;
    _listen();
    _changed();
    _drainQueue();
  }

  /// Moves one issue at once, as [move] moves a story.
  ///
  /// [shown] is the state the person saw when choosing, or [reported]'s; [revision] is the board's when the choice was
  /// offered.
  Future<void> moveIssue(String id, String to, {PlanIssue? reported, String? shown, String? revision}) async {
    if (_disposed) return;
    _dropCorrection();
    if (_oneAtATime(id, queues: true)) return;
    if (!takesMoves || snapshot!.revision.isEmpty) {
      return refuseMove(id, 'the board is not live and complete.');
    }
    // Judged on the board's issue: the page's copy may be older or newer in any field.
    final onBoard = [
      ...stories.expand((story) => story.issues),
      ...noStory,
    ].where((issue) => issue.id == id).firstOrNull;
    // Absence is known only where the board names both parts: each story's issues and those in no story.
    final complete = stories.every((story) => story.issuesReported) && snapshot!.noStoryReported;
    final issue = onBoard ?? (complete || reported?.id != id ? null : reported);
    if (issue == null) return refuseMove(id, 'it is no longer on the board.');
    if (issue.state.isEmpty) return refuseMove(id, 'its state was not reported.');
    // A menu shows the issue as it stood when it opened; a task may have moved it since.
    final seen = shown ?? (reported?.id == id ? reported!.state : null);
    if (seen != null && seen != issue.state) return refuseMove(id, 'it now stands in ${issue.state}; choose again.');
    final target = state(to);
    // A move into the state an issue shows is dropped as no change, but for one its tracker disagrees with: that move
    // closes or reopens it there.
    final moving = _shownMove('issue $id');
    if (to == (moving?.to ?? issue.state) && !(moving == null && PlanWarning.repairable(issue.warnings))) return;
    if (!issueMayEnter(issue, target)) {
      return refuseMove(
        id,
        PlanWarning.holdingChange(issue.warnings)
            ? PlanningBoard.heldBy(issue.warnings, change: true)!
            : 'it may not enter $to from ${issue.state}.',
      );
    }
    await _moveNow(
      'issue $id',
      PlanningIssueMove(id, to),
      PendingPlanningMove(issue.state, to, isIssue: true, version: issue.version),
      revision: revision,
    );
  }

  /// Why no correction can be asked for now, or null when one can: one change is asked about or saved at a time.
  String? get correctionUnavailable => _disposed || !takesMoves || snapshot!.revision.isEmpty
      ? 'the board is not live and complete'
      : holdsMoves ||
            _queue.isNotEmpty ||
            _anyUnanswered ||
            actionBusy ||
            question != null ||
            correctionQuestion != null
      ? 'another change is being saved; set it right once it is saved'
      : null;

  /// Moves issue [id] into [to] to set its warning of kind [warning] right, as that warning's correction offers on the
  /// board shown: its preview is always asked about, and nothing is saved before the person confirms. [shown] is the
  /// state the person saw when choosing, [revision] the board's then.
  Future<void> correctIssue(String id, String warning, String to, {String? shown, String? revision}) async {
    if (_disposed) return;
    if (correctionUnavailable case final why?) return refuseMove(id, '$why.');
    final found = [...stories.expand((story) => story.issues), ...noStory].where((issue) => issue.id == id).toList();
    if (found.length != 1) return refuseMove(id, 'it is not on the board once.');
    final issue = found.single;
    if (shown != null && shown != issue.state) return refuseMove(id, 'it now stands in ${issue.state}; choose again.');
    final offered = PlanningBoard.offeredCorrection(issue.warnings, story: false);
    if (offered == null || offered.$1.kind != warning || !offered.$2.choices.contains(to)) {
      return refuseMove(id, 'the board no longer offers that correction; choose again.');
    }
    if (state(to) == null) return refuseMove(id, 'the workflow has no state $to.');
    await _moveNow(
      'issue $id',
      PlanningIssueMove(id, to),
      PendingPlanningMove(issue.state, to, isIssue: true, corrects: offered.$1),
      revision: revision,
    );
  }

  /// Sets story [id]'s warning of kind [warning] right with [choice], as that warning's correction offers on the board
  /// shown: the planner previews it, and the preview waits in [correctionQuestion] for the person's confirm. [revision]
  /// is the board's when the choice was offered; a board changed since is refused. A refusal is said in
  /// [actionProblem], and the board is read again.
  Future<void> correctStory(String id, String warning, String choice, {String? revision}) async {
    if (_disposed) return;
    if (unavailableActions['SaveCorrection'] ?? correctionUnavailable case final why?) {
      return _correctionRefused(id, why);
    }
    if (revision != null && revision != snapshot!.revision) {
      return _correctionRefused(id, 'the board changed since it was offered; choose again');
    }
    final found = stories.where((story) => story.id == id).toList();
    if (found.length != 1) return _correctionRefused(id, 'it is not on the board once');
    final offered = PlanningBoard.offeredCorrection(found.single.warnings, story: true);
    if (offered == null || offered.$1.kind != warning || !offered.$2.choices.contains(choice)) {
      return _correctionRefused(id, 'the board no longer offers that correction; choose again');
    }
    await _askCorrection(PlanningCorrection(story: id, warning: warning, choice: choice), offered.$1);
  }

  /// Sets repository [repository]'s warning of kind [warning] right, as its Labels correction offers on the board
  /// shown: the planner previews every call it would make on the forge, and the preview waits in
  /// [correctionQuestion] for the person's confirm. A refusal is said in [actionProblem], and the board is read again.
  Future<void> correctRepository(String repository, String warning) async {
    if (_disposed) return;
    if (unavailableActions['SaveCorrection'] ?? correctionUnavailable case final why?) {
      return _correctionRefused(repository, why);
    }
    final found = repositoryWarnings.where((each) => each.repository == repository && each.kind == warning).toList();
    final offered = found.length == 1 ? found.single.correction : null;
    if (offered == null || offered.kind != PlanCorrection.labels) {
      return _correctionRefused(repository, 'the board no longer offers that correction; choose again');
    }
    await _askCorrection(
      PlanningCorrection(repository: repository, warning: warning),
      PlanWarning(warning, found.single.words, correction: offered),
    );
  }

  /// Asks the planner to preview [correction], which sets [warning] right, and keeps the preview in
  /// [correctionQuestion] for the person's confirm; nothing is saved.
  Future<void> _askCorrection(PlanningCorrection correction, PlanWarning warning) async {
    final id = correction.id;
    _beginAction();
    actionBusy = true;
    _changed();
    final source = backend;
    final name = project;
    final asked = snapshot!.revision;
    try {
      final preview = await source.previewCorrection(name, correction);
      if (!_sameBoard(source, name)) return;
      // A preview of another change than the one asked must never be confirmed as this one.
      if (!preview.answers(correction)) {
        throw const PlanningRefusal('BadAnswer', {}, 'The planner did not answer a preview of the correction asked.');
      }
      // The planner previews the items as it holds them; one the board shows at another version changed meanwhile.
      final shown = seenOf(preview.targets.keys);
      final changed = [
        for (final target in preview.targets.entries)
          if (shown[target.key] != target.value) target.key,
      ];
      if (changed.isNotEmpty || snapshot?.revision != asked) {
        throw PlanningRefusal('ItemChanged', {
          'changed': changed.isEmpty ? [id] : changed,
        });
      }
      correctionQuestion = PlanningCorrectionQuestion(correction, preview, warning);
    } catch (error) {
      if (_sameBoard(source, name)) await _correctionFailed(source, name, id, error);
    } finally {
      if (_sameBoard(source, name)) _endAction();
    }
  }

  /// Saves the correction [correctionQuestion] holds, sending its preview's targets back as seen with its digest. A
  /// refusal is said in [actionProblem], and the board is read again.
  Future<void> confirmCorrection() async {
    final asked = correctionQuestion;
    if (_disposed || asked == null) return;
    correctionQuestion = null;
    _beginAction();
    actionBusy = true;
    _changed();
    final source = backend;
    final name = project;
    final id = asked.correction.id;
    final write = _beginWrite(source, name);
    try {
      final saved = await source.saveCorrection(
        name,
        asked.correction,
        asked.preview.targets,
        digest: asked.preview.digest,
      );
      if (!_sameBoard(source, name)) return _endWrite(write);
      _addNotice(planningShown('$id was set right.'));
      if (asked.correction.repository == null) {
        _awaitShown(write, revision: saved.revision);
      } else {
        // A repository's labels are no item of the board: its warning goes at the revision the board stands at, and
        // only the stream's board names the warnings.
        _awaitShown(write, streamOnly: true);
      }
    } catch (error) {
      _endWrite(write);
      if (_sameBoard(source, name)) await _correctionFailed(source, name, id, error);
    } finally {
      if (_sameBoard(source, name)) _endAction();
    }
  }

  /// Drops the correction asked about; nothing was sent.
  void cancelCorrection() {
    if (_disposed || correctionQuestion == null) return;
    correctionQuestion = null;
    _changed();
  }

  /// Drops the correction asked about, unsaved, before another change goes out: its preview was of the board before.
  void _dropCorrection() {
    if (correctionQuestion == null) return;
    correctionQuestion = null;
    _changed();
  }

  void _correctionRefused(String id, String why) {
    _beginAction();
    actionProblem = planningShown('$id was not set right: $why.');
    _changed();
  }

  /// Says why a correction of [id] was refused, in the screen's words, and reads the board again, since the warning
  /// it set right may have changed or gone.
  Future<void> _correctionFailed(PlanningSource source, String name, String id, Object error) async {
    _keepRefusal(error, action: true);
    final words = planningShown('$id was not set right: ${planningFailureWords(error)}');
    if (planningUnsupported(error)) unavailableActions['SaveCorrection'] = planningFailureWords(error);
    try {
      final reply = await _read();
      if (_sameBoard(source, name)) _acceptNewest(reply.$1, reply.$2);
    } catch (readError) {
      if (_sameBoard(source, name)) {
        actionProblem = '$words\n${planningFailureWords(readError)}';
        _changed();
      }
      return;
    }
    if (!_sameBoard(source, name)) return;
    actionProblem = words;
    _changed();
  }

  /// Appends an issue in no story to the story's complete list at the revision currently shown.
  Future<void> hangIssue(String issue, String story, {String? revision}) async {
    if (_disposed) return;
    _dropCorrection();
    if (_oneAtATime(issue) || _oneAtATime(story)) return;
    if (actionBusy) {
      moveProblem = 'Waiting for the planner before changing the story list.';
      _changed();
      return;
    }
    final target = stories.where((each) => each.id == story).firstOrNull;
    if (!takesMoves ||
        snapshot?.complete != true ||
        snapshot!.revision.isEmpty ||
        revision != null && revision != snapshot!.revision ||
        target == null ||
        !target.issuesReported ||
        !noStory.any((each) => each.id == issue)) {
      moveProblem = 'The board or the complete issue list changed. Choose the story again.';
      _changed();
      return;
    }
    final source = backend;
    final name = project;
    final issues = [for (final each in target.issues) each.id, issue];
    // The story and the issue hung in are the items the list changes.
    final seen = seenOf([story, issue]);
    _moveTurns++;
    saving = true;
    moveProblem = null;
    moveRefusal = null;
    moveNotice = null;
    _changed();
    var refused = false;
    final write = _beginWrite(source, name);
    try {
      final saved = await source.setStoryIssues(name, story, issues, seen);
      if (!_sameBoard(source, name)) return _endWrite(write);
      moveNotice = 'Issue changes saved.';
      // The watch shows the list once the save has ended, so it holds no move; the queue waits for it.
      _awaitShown(write, revision: saved);
    } catch (error) {
      _endWrite(write);
      if (!_sameBoard(source, name)) return;
      refused = true;
      moveProblem = planningFailureWords(error);
      if (error is PlanningRefusal && {'ItemChanged', 'BasisIncomplete', 'PartlySaved'}.contains(error.name)) {
        try {
          final reply = await _read();
          if (!_sameBoard(source, name)) return;
          _acceptNewest(reply.$1, reply.$2, reconcile: error.name != 'PartlySaved');
        } catch (readError) {
          if (!_sameBoard(source, name)) return;
          moveProblem = '$moveProblem\n${planningFailureWords(readError)}';
        }
      }
      _keepRefusal(error);
      moveRefusal = error is PlanningRefusal ? error : null;
    } finally {
      if (_sameBoard(source, name)) _finishOperation(reconcile: !refused);
    }
  }

  /// Adds an issue the board offers as made outside the project to the project, at the revision currently shown.
  Future<void> addUnlistedIssue(String issue, {String? revision}) async {
    if (_disposed) return;
    _dropCorrection();
    if (_oneAtATime(issue)) return;
    if (actionBusy || listing != null) {
      moveProblem = 'Waiting for the planner before adding an issue.';
      _changed();
      return;
    }
    if (!takesMoves ||
        snapshot!.revision.isEmpty ||
        revision != null && revision != snapshot!.revision ||
        !unlisted.any((each) => each.id == issue)) {
      moveProblem = '$issue was not added: the board no longer offers it.';
      _changed();
      return;
    }
    final source = backend;
    final name = project;
    final seen = seenOf([issue]);
    final story = unlisted.firstWhere((each) => each.id == issue).story;
    _moveTurns++;
    saving = true;
    listing = issue;
    moveProblem = null;
    moveRefusal = null;
    moveNotice = null;
    _changed();
    var refused = false;
    final write = _beginWrite(source, name);
    try {
      final saved = await source.addUnlistedIssue(name, issue, seen);
      if (!_sameBoard(source, name)) return _endWrite(write);
      moveNotice = '$issue added to the project.';
      _awaitShown(write, revision: saved);
    } catch (error) {
      _endWrite(write);
      if (!_sameBoard(source, name)) return;
      refused = true;
      final words = planningFailureWords(error);
      final refusedAs = error is PlanningRefusal ? error.name : null;
      moveProblem = refusedAs != 'PartlySaved'
          ? '$issue was not added: $words'
          : story
          ? '$issue may stand on the project without its priority and rank: $words'
          : '$issue may stand on the project outside the workflow, without its state: $words';
      // The planner streams the board whenever the add changed it or found it changed, so the offer shown follows that;
      // a read of the parts would carry no offer.
      _keepRefusal(error);
      moveRefusal = error is PlanningRefusal ? error : null;
    } finally {
      if (_sameBoard(source, name)) {
        listing = null;
        _finishOperation(reconcile: !refused);
      }
    }
  }

  /// Says why a move of [id] was not made, where the board and the story's page show it.
  void refuseMove(String id, String why) {
    _beginAction();
    _moveTurns++;
    moveProblem = '$id was not moved: $why';
    moveNotice = null;
    _changed();
  }

  /// Refuses a change while another is previewed, asked about, saved or unanswered; with [queues], a move is refused
  /// only while its own card's save went unanswered, and is queued otherwise.
  bool _oneAtATime(String id, {bool queues = false}) {
    if (_pending[id]?.unanswered == true || _pending['issue $id']?.unanswered == true) {
      refuseMove(
        id,
        'Saving… its save may still land; move it again once the board shows it, or it is told as not saved.',
      );
      return true;
    }
    // A move of a card whose own move is out waits behind it.
    if (queues) return false;
    if (!holdsMoves) return false;
    refuseMove(id, 'Saving… another move is still being saved; move it again once it is saved.');
    return true;
  }

  String? _reportedState(PlanningSnapshot reply, String key, PendingPlanningMove move) => move.isIssue
      ? [
          ...reply.stories.expand((story) => story.issues),
          ...reply.noStory,
        ].where((issue) => 'issue ${issue.id}' == key).firstOrNull?.state
      : reply.stories.where((story) => story.id == key).firstOrNull?.state;

  Future<void> _moveNow(String key, PlanningMove move, PendingPlanningMove shown, {String? revision}) async {
    _beginAction();
    _moveTurns++;
    _cardRefusals.remove(key);
    _earlyFailed.remove(key);
    // The card's move asked about early is made again: the question about the move it replaces goes, and the new one
    // is asked about in its place.
    if (question case final asked? when asked.queued && asked.key == key) question = null;
    final inFlight = _pending[key];
    final place = _queue.indexWhere((queued) => queued.key == key);
    final waits = holdsMoves || _queue.isNotEmpty || _anyUnanswered || actionBusy || inFlight != null;
    if (!waits) {
      _pending[key] = shown;
      // The gesture's revision: a board that changed during it is refused instead of being read anew.
      return _startMove(key, move, revision ?? snapshot!.revision);
    }
    // A queued move is saved against a later revision, so one made on a board that changed during it moves nothing.
    if (revision != null && revision != snapshot!.revision) {
      refuseMove(move.id, 'planning changed while it was moved; move it again.');
      _cardRefusals[key] = (words: moveProblem!, state: _stateOfKey(snapshot!, key));
      return;
    }
    // A queued move goes from where the card will stand: a move already queued for it starts from the same state, and
    // one behind its own save from where that save goes.
    final only = place >= 0 && _queuedOnly(key);
    final from = place >= 0 ? _queue[place].shown.from : inFlight?.to ?? shown.from;
    final queued = (
      key: key,
      move: move,
      shown: PendingPlanningMove(
        from,
        shown.to,
        isIssue: shown.isIssue,
        corrects: shown.corrects,
        version: shown.version,
      ),
      source: backend,
      name: project,
      confirmed: null,
    );
    if (place >= 0) _queue.removeAt(place);
    if (only) _pending.remove(key);
    if (queued.shown.to != from) {
      // A card's move made while nothing of its last one was sent replaces it in its place.
      _queue.insert(place >= 0 ? place : _queue.length, queued);
      if (inFlight == null || only) _pending[key] = queued.shown;
    }
    _changed();
    unawaited(_askEarly());
  }

  /// Drops [asked], a queued move's early question: the move leaves the queue and its card stands where it was.
  void _dropEarlyQuestion(PlanningMoveQuestion asked) {
    question = null;
    final at = _queue.indexWhere((queued) => queued.key == asked.key && queued.confirmed == null);
    if (at >= 0) {
      final queued = _queue.removeAt(at);
      if (identical(_pending[queued.key], queued.shown)) _pending.remove(queued.key);
    }
    _changed();
  }

  /// A warning's identity across previews: its kind and the item it names.
  static String _warningKey(PlanningMoveWarning warning) => '${warning.kind} ${warning.item}';

  /// The move [key]'s card has out, as the planner was sent it.
  PlanningMove _moveOf(String key, PendingPlanningMove shown) =>
      shown.isIssue ? PlanningIssueMove(key.substring('issue '.length), shown.to) : PlanningStoryMove(key, shown.to);

  /// Asks about the first queued move not asked about yet at once, while the saves before it run: it is previewed
  /// with the moves out and queued before it, so its warnings count them, and only the warnings it adds are asked
  /// about. A move whose own card has a save out, or whose preview cannot be had now, is asked about in its turn.
  Future<void> _askEarly() async {
    // Beside a story action nothing is sent: the action replaces the revision a preview would be judged on.
    if (_disposed || _askingEarly || question != null || !takesMoves || actionBusy) return;
    if (_queue.isEmpty) _earlyFailed.clear();
    final at = _queue.indexWhere(
      (queued) =>
          queued.confirmed == null &&
          !_earlyFailed.contains(queued.key) &&
          identical(_pending[queued.key], queued.shown),
    );
    if (at < 0) return;
    final queued = _queue[at];
    if (!_sameBoard(queued.source, queued.name)) return;
    final before = [
      for (final entry in _pending.entries)
        if (!_queuedOnly(entry.key)) _moveOf(entry.key, entry.value),
      for (final earlier in _queue.take(at)) earlier.move,
    ];
    final source = backend;
    final name = project;
    final revision = snapshot!.revision;
    _askingEarly = true;
    final PlanningMovePreview preview;
    final Set<String> already;
    try {
      preview = await source.previewMoves(name, [...before, queued.move]);
      already = before.isEmpty
          ? const {}
          : {for (final warning in (await source.previewMoves(name, before)).warnings) _warningKey(warning)};
    } catch (_) {
      // Asked about in its turn, where the error is said; the moves behind it are asked about meanwhile.
      _askingEarly = false;
      _earlyFailed.add(queued.key);
      return _askEarly();
    } finally {
      if (_disposed) _askingEarly = false;
    }
    _askingEarly = false;
    if (!_sameBoard(source, name)) return;
    final now = _queue.indexWhere((each) => identical(each, queued));
    // The move was made again, taken back or started meanwhile: the next one is asked about instead.
    if (now < 0 || question != null) return _askEarly();
    final own = [
      for (final warning in preview.warnings)
        if (!already.contains(_warningKey(warning))) warning,
      ..._localWarnings(queued.move, preview),
    ];
    final asksReason = _asksReason(queued.move);
    if (own.isEmpty && !asksReason) {
      _queue[now] = _withConfirmed(queued, queued.move, const []);
      return _askEarly();
    }
    question = PlanningMoveQuestion(
      queued.key,
      queued.move,
      PlanningMovePreview(
        revision: preview.revision,
        digest: preview.digest,
        targets: preview.targets,
        issues: preview.issues,
        warnings: own,
      ),
      revision,
      asksReason: asksReason,
      queued: true,
    );
    _changed();
  }

  static _QueuedMove _withConfirmed(_QueuedMove queued, PlanningMove move, List<PlanningMoveWarning> confirmed) => (
    key: queued.key,
    move: move,
    shown: queued.shown,
    source: queued.source,
    name: queued.name,
    confirmed: confirmed,
  );

  /// Previews and saves [move] of [key]'s pending card, made on the board at [revision]; a [drained] one keeps the
  /// words of the moves before it and adds its own.
  Future<void> _startMove(
    String key,
    PlanningMove move,
    String revision, {
    bool drained = false,
    List<PlanningMoveWarning>? confirmed,
  }) async {
    saving = true;
    if (!drained) {
      moveProblem = null;
      moveNotice = null;
    }
    moveRefusal = null;
    final source = backend;
    final name = project;
    _changed();
    await _preview(key, move, revision, source, name, confirmed: confirmed);
  }

  /// Previews [move] made on the board at [revision]; with no warning it is saved at once, else asked about.
  Future<void> _preview(
    String key,
    PlanningMove move,
    String revision,
    PlanningSource source,
    String name, {
    bool again = false,
    List<PlanningMoveWarning>? confirmed,
  }) async {
    final corrects = _pending[key]?.corrects;
    final PlanningMovePreview preview;
    try {
      // The gesture began on another board than the one shown: what the person chose on may have changed meanwhile.
      if (revision != snapshot?.revision) {
        throw PlanningRefusal('ItemChanged', {
          'changed': [move.id],
        });
      }
      preview = await source.previewMoves(name, [move]);
      // The planner previews the items as it holds them; one the board shows at another version, or does not show,
      // changed while it was moved, so the move is made again on the board read now rather than saved over what the
      // person did not see.
      final shown = seenOf(preview.targets.keys);
      // A move from an issue's page is judged on the page's copy while the board's part holding it is still unread.
      if (_pending[key]?.version case final version? when version.isNotEmpty) shown.putIfAbsent(move.id, () => version);
      final changed = [
        for (final target in preview.targets.entries)
          if (shown[target.key] != target.value) target.key,
      ];
      if (changed.isNotEmpty) throw PlanningRefusal('ItemChanged', {'changed': changed});
    } catch (error) {
      if (!_sameBoard(source, name)) return;
      final stale = error is PlanningRefusal && {'ItemChanged', 'BasisIncomplete'}.contains(error.name);
      final words = _refuseCard(
        key,
        corrects != null
            ? planningShown('${move.id} was not set right: ${planningFailureWords(error)}')
            : stale
            ? planningShown('Planning changed while ${move.id} was moved; nothing was moved. Move it again.')
            : planningShown('${move.id} was not moved: ${planningFailureWords(error)}'),
      );
      final before = moveProblem;
      // A queued move goes on only after the board is read again, so it is not refused as stale in turn.
      final readAgain = stale || corrects != null;
      _finishOperation(drain: !readAgain);
      // The board the gesture began on is gone; the person moves again on the one read now. A refused correction
      // reads the board too, since the warning it set right may have changed or gone.
      if (readAgain) {
        await reload();
        // The words stand on the board read again, where the refusal left the card.
        if (_cardRefusals[key] case final said? when snapshot != null) {
          _cardRefusals[key] = (words: said.words, state: _stateOfKey(snapshot!, key));
        }
        // A read that could not run leaves the queue to go on against the board shown.
        if (!saving) _drainQueue();
      }
      if (!_sameBoard(source, name)) return;
      moveRefusal = error is PlanningRefusal ? error : null;
      _keepRefusal(error, action: true);
      // The board read again clears the words; those of the moves before this one stay.
      if (before != null) _addProblem(before);
      _addProblem(words);
      _changed();
      return;
    }
    if (!_sameBoard(source, name)) return;
    final shown = preview.withWarnings(_localWarnings(move, preview));
    if (confirmed != null) {
      // Asked about at once when it was queued: saved without a further question, unless its save would do harm the
      // person did not confirm.
      final known = {for (final warning in confirmed) _warningKey(warning)};
      final fresh = [
        for (final warning in shown.warnings)
          if (!known.contains(_warningKey(warning))) warning,
      ];
      if (fresh.isEmpty) {
        await _save(key, move, shown, revision, source, name, confirmed: shown.warnings.isNotEmpty);
        return;
      }
      final words = _refuseCard(
        key,
        planningShown(
          '${move.id} was not moved: since it was confirmed, its move would also '
          '${fresh.map((warning) => warning.kind).toSet().join(', ')}. Move it again.',
        ),
      );
      _finishOperation();
      _addProblem(words);
      _changed();
      return;
    }
    final asksReason = _asksReason(move);
    // A correction's preview is always shown: the person confirms what it would change.
    if (shown.warnings.isEmpty && !again && !asksReason && corrects == null) {
      await _save(key, move, shown, revision, source, name);
      return;
    }
    question = PlanningMoveQuestion(
      key,
      move,
      shown,
      revision,
      again: again,
      asksReason: asksReason,
      corrects: corrects,
    );
    _changed();
  }

  /// Whether a move closes its item on a store that keeps the person's reason, so it is asked about first.
  bool _asksReason(PlanningMove move) => snapshot?.reasons == true && state(move.to)?.kind == 'CLOSED';

  /// A start this window handed to Porelo that the planner does not report yet, a story's own or a follow-up task's,
  /// which no digest covers.
  List<PlanningMoveWarning> _localWarnings(PlanningMove move, PlanningMovePreview preview) {
    final story = switch (move) {
      PlanningStoryMove(:final story) => story,
      PlanningIssueMove(:final issue) =>
        stories.where((each) => each.issues.any((item) => item.id == issue)).firstOrNull?.id,
    };
    if (story == null || !_startsOn(backend).containsKey((project, story))) return const [];
    if (preview.warnings.any((warning) => warning.kind == PlanningMoveWarning.runningWork && warning.item == story)) {
      return const [];
    }
    return [PlanningMoveWarning(PlanningMoveWarning.runningWork, story, local: true)];
  }

  /// Saves the move asked about, confirmed: the planner stops the running work it named with the save, after the
  /// preview's digest matched, and the window ends exactly the tasks the save names; a start this window handed on
  /// that the planner does not report yet is cancelled here.
  ///
  /// The reason typed goes with the move, trimmed, or none when it is empty; a question that asked only for the reason
  /// confirms no warning.
  Future<void> confirmMove() async {
    final asked = question;
    if (_disposed || asked == null || asked.reasonRefused != null) return;
    question = null;
    if (asked.queued) {
      final at = _queue.indexWhere((queued) => queued.key == asked.key && queued.confirmed == null);
      if (at >= 0) {
        for (final warning in asked.warnings) {
          if (warning.kind == PlanningMoveWarning.runningWork && warning.local) runOf(warning.item).cancel();
        }
        final move = asked.asksReason ? asked.move.withReason(asked.reason.value) : asked.move;
        _queue[at] = _withConfirmed(_queue[at], move, asked.warnings);
      }
      _changed();
      // A reopen asked for while the question stood runs first, as after any question.
      if (_reopenQueued) unawaited(_reopen());
      _drainQueue();
      return _askEarly();
    }
    _changed();
    for (final warning in asked.warnings) {
      if (warning.kind == PlanningMoveWarning.runningWork && warning.local) runOf(warning.item).cancel();
    }
    final move = asked.asksReason ? asked.move.withReason(asked.reason.value) : asked.move;
    await _save(
      asked.key,
      move,
      asked.preview,
      asked.revision,
      backend,
      project,
      confirmed: asked.warnings.isNotEmpty || asked.again,
    );
  }

  /// Drops the move asked about; nothing was sent, so its card stands where the planner reports it.
  void cancelMove() {
    final asked = question;
    if (_disposed || asked == null) return;
    if (asked.queued) {
      _dropEarlyQuestion(asked);
      if (_reopenQueued) unawaited(_reopen());
      _drainQueue();
      unawaited(_askEarly());
      return;
    }
    _dropQuestion();
    _finishOperation();
    unawaited(_askEarly());
  }

  void _dropQuestion() {
    final asked = question;
    if (asked == null) return;
    question = null;
    _pending.remove(asked.key);
    // A next move of the card waited for this one, which is not made.
    if (_queue.any((queued) => queued.key == asked.key)) {
      _addProblem(_refuseCard(asked.key, planningShown('${asked.move.id} was not moved.')));
    }
  }

  /// Reloads and reconciles pending destinations while retaining their individual refusals; with [fetch], the
  /// provider first fetches the repositories, so the board read is what they hold now, not what it last polled.
  ///
  /// Without [fetch] it also runs while a Reload fetches or reads, as after a refusal for a stale revision, whose
  /// board is newer than the one the Reload's read may bring.
  Future<void> reload({bool fetch = false}) async {
    if (_disposed || saving || fetch && (fetching || _reloading)) return;
    final generation = _generation;
    if (fetch && _tellsReads && snapshot == null) {
      // Before its first board the planner is still reading it: the watch opened anew joins that read and brings the
      // board, where a refresh and a read beside it would wait for the same read and time out.
      await _reopen();
      return;
    }
    if (fetch) {
      final turns = _moveTurns;
      // The planner's read of the whole board holds nothing: a change made meanwhile is saved at once, and the watch
      // brings the board the read ends with.
      fetching = true;
      _changed();
      try {
        await backend.refreshProject(project);
      } catch (error) {
        if (!_disposed && generation == _generation) {
          moveProblem = planningFailureWords(error);
          _keepReloadRefusal(error);
          _bindReloadProblem(error);
        }
        _endFetch();
        return;
      }
      if (_disposed) return;
      if (_tellsReads) {
        // The planner answers at once and reads behind its answer: the bar stands until the watch tells that read, and
        // the watch brings its board; a read beside it would only bring the board held before the read.
        _fetchWait?.cancel();
        _fetchWait = Timer(PlanningBoard.fetchTold, _endFetch);
        if (generation == _generation && turns == _moveTurns && !saving && question == null) moveProblem = null;
        _changed();
        return;
      } else {
        // A provider that tells no read on its watch has read the board when it answers.
        _endFetch();
      }
      // A change saved meanwhile reads the board at its own end.
      if (_disposed || generation != _generation || saving) return;
      // The read beside the fetch holds no move: a board it brings late is shown only where it is the newest.
      final source = backend;
      final name = project;
      _reloading = true;
      try {
        // With the workflow, so a mended fault or a changed workflow shows.
        final shown = await _readBeside(source, name, workflow: true);
        if (!shown || !_sameBoard(source, name)) return;
        final faults = snapshot?.faults ?? const <String>[];
        problem = faults.isEmpty ? null : planningShown(faults.join('\n'));
        // A word of a move made or refused since the Reload began stays: the board read may not have seen it.
        if (turns != _moveTurns || saving || question != null) return;
        moveProblem = null;
        _clearRefusal();
      } catch (error) {
        if (_sameBoard(source, name)) {
          _keepRefusal(error);
          moveProblem = planningFailureWords(error);
        }
      } finally {
        _reloading = false;
        _changed();
      }
      return;
    }
    saving = true;
    _changed();
    try {
      if (_disposed || generation != _generation) return;
      final reply = await _read();
      if (_disposed || generation != _generation) return;
      moveProblem = null;
      _clearRefusal();
      _acceptNewest(reply.$1, reply.$2);
      final faults = snapshot?.faults ?? const <String>[];
      problem = faults.isEmpty ? null : planningShown(faults.join('\n'));
    } catch (error) {
      if (!_disposed && generation == _generation) {
        _keepRefusal(error);
        moveProblem = planningFailureWords(error);
      }
    } finally {
      _finishOperation();
    }
  }
}

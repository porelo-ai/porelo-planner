part of 'planning_board.dart';

/// What the person asks of the board: moves, corrections, choices, creating and reloading; each is saved through the board.
extension BoardCommands on ProjectBoard {
  /// Whether a save of this board whose answer was lost is being looked up at the planner: any, or one of [method], as
  /// [TrackerSource] names it.
  bool looksUpSave([String? method]) => saveKeys.looksUp(tracker, project, method);

  /// What a button says that waits for another call of this board.
  String get waitingWords => looksUpSave() ? planningLookUpWords : 'waiting for the planner';

  /// Sends a save of this board that writes at once under a key of its own, as [SaveKeys.send] does; [stood] makes its
  /// answer from the state of a save the planner wrote whole.
  Future<T> _send<T>(
    TrackerSource source,
    String name,
    String method,
    List<Object?> content,
    Future<T> Function(String key) call, {
    required T? Function(SaveState state) stood,
  }) => sendSave(
    source: source,
    name: name,
    method: method,
    content: content,
    stands: () => _sameBoard(source, name),
    call: call,
    stood: (state) => state.state == 'SAVED' ? stood(state) : null,
  );

  /// Sends a save by [SaveKeys.send]. Where the planner cannot say whether it was made, the board is read again, and
  /// the save fails with the words on it, which [reportActionProblem] says as [ProjectBoard.saveUntold].
  Future<T> sendSave<T>({
    required TrackerSource source,
    required String name,
    required String method,
    required List<Object?> content,
    required bool Function() stands,
    required Future<T> Function(String key) call,
    T? Function(SaveState state)? stood,
  }) async {
    try {
      return await saveKeys.send(
        source: source,
        project: name,
        method: method,
        content: content,
        stands: stands,
        call: call,
        stood: stood,
      );
    } on SaveUntold catch (untold) {
      final unread = await _readForUntold(source, name);
      final read = unread == null
          ? 'The board was read again: look there before you send it again.'
          : 'The board could not be read again: $unread Look at it before you send it again.';
      throw PlanningRefusal(_untold, const {}, switch ((untold.state, method)) {
        ('HELD', _) => 'The planner holds the change for you; see the held saves.',
        ('SAVED', _) => 'The planner saved the change, but no longer knows its answer. $read',
        (_, 'createIssue') => 'The planner cannot tell whether the issue was written. $read',
        (_, 'startAssistant') =>
          'The planner cannot tell whether the assistant was started. Look in Porelo whether it runs before you '
              'start it again.',
        _ => 'The planner cannot tell whether the change was saved. $read',
      });
    }
  }

  static const _untold = 'SaveUntold';

  /// Reads the board again for a save nobody can tell of; answers why it could not be read, or null.
  Future<String?> _readForUntold(TrackerSource source, String name) async {
    if (!_sameBoard(source, name)) return null;
    try {
      final reply = await _read(fresh: true);
      if (_sameBoard(source, name)) _acceptNewest(reply.$1, reply.$2);
      return null;
    } catch (error) {
      return '${planningFailureWords(error).replaceFirst(RegExp(r'[.]$'), '')}.';
    }
  }

  /// Says [error] as [ProjectBoard.saveUntold] where it is of a save nobody can tell of; answers whether it was.
  bool _saysUntold(Object error) {
    if (!planningRefused(error, _untold)) return false;
    _addUntold(planningFailureWords(error));
    return true;
  }

  void _addUntold(String words) {
    final now = saveUntold;
    if (now == null || !now.split('\n').contains(words)) saveUntold = now == null ? words : '$now\n$words';
    _changed();
  }

  /// Why a new issue cannot be added now, or null when it can.
  String? get newIssueUnavailable =>
      unavailableActions['CreateIssue'] ??
      (_disposed || !live
          ? 'the planning board is not live'
          : snapshot == null || snapshot!.revision.trim().isEmpty
          ? 'the planning revision was not reported'
          : actionBusy || saving
          ? waitingWords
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
    String worker = IssueWorker.agent,
    String? proposedBy,
    bool confirm = false,
  }) async {
    if (newIssueUnavailable case final reason?) {
      actionProblem = 'No new issue: $reason.';
      _changed();
      return null;
    }
    final source = tracker;
    final name = project;
    actionBusy = true;
    _beginAction();
    _changed();
    try {
      // A new issue in no story changes no item that stands, so it names no versions.
      final added = await _send(
        source,
        name,
        'createIssue',
        [repository, title, mustBeTrue, size, worker, proposedBy, confirm],
        (key) => source.createIssue(
          name,
          repository,
          title,
          mustBeTrue,
          size,
          const {},
          worker: worker,
          proposedBy: proposedBy,
          confirm: confirm,
          requestKey: key,
        ),
        stood: (state) => state.items.isEmpty
            ? null
            : IssueAdded(id: state.items.first, revision: state.revision ?? '', versions: const {}),
      );
      return added.id;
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
    required TrackerSource source,
    required String name,
    required ({String? value})? Function(BoardSnapshot) valueOn,
    required Future<void> Function(Map<String, String>) save,
  }) async {
    try {
      await save(seenOf([id]));
      return true;
    } catch (error, stack) {
      if (!planningRefused(error, 'ItemChanged')) rethrow;
      if (!_sameBoard(source, name)) return false;
      if (snapshot?.revision == revision) {
        final (BoardSnapshot, int) reply;
        try {
          // A stale refusal takes the first board of the stream opened anew; the refusal stands until it comes.
          reply = await _read(fresh: true);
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
          ? waitingWords
          : story.isEmpty || !snapshot!.stories.any((reported) => reported.id == story)
          ? 'the story is not on the board'
          : ProjectBoard.heldBy(
              snapshot!.stories.firstWhere((reported) => reported.id == story).warnings,
              change: true,
            ));

  /// Why [story]'s priority cannot be set to [choice] now, or null when it can: as [priorityUnavailable], and a
  /// choice the tracker has no option for or below the highest priority of the story's open issues, which the planner
  /// refuses.
  String? priorityChoiceUnavailable(String story, String choice) {
    if (priorityUnavailable(story) case final reason?) return reason;
    if (!priorities.contains(choice)) return '$trackerName has no priority $choice';
    final least = snapshot!.stories.firstWhere((reported) => reported.id == story).leastPriority;
    final floor = least == null ? -1 : planningPriorities.indexOf(least);
    return floor >= 0 && planningPriorities.indexOf(choice) > floor ? 'its open issues ask for $least or higher' : null;
  }

  /// Sets [story]'s priority, one of [priorities], against the revision the board shows; the choice stays
  /// pending until a board carries it. Answers whether the planner took it; a refusal's words stand in
  /// [actionProblem] as every board action's do.
  Future<bool> setPriority(String story, String priority) async {
    if (priorityChoiceUnavailable(story, priority) case final reason?) {
      actionProblem = 'No priority: $reason.';
      _changed();
      return false;
    }
    _beginAction();
    final source = tracker;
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
          await _send(
            source,
            name,
            'setPriority',
            [story, priority, seen],
            (key) => source.setPriority(name, story, priority, seen, requestKey: key),
            stood: (state) => state.revision ?? '',
          );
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
    final source = tracker;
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

  /// Why [issue]'s priority cannot be set to [choice] now, or null when it can: as a story's, a choice the tracker has
  /// no option for, and its own priority.
  String? issuePriorityUnavailable(Issue issue, String choice) =>
      unavailableActions['SetIssueFields'] ??
      (_disposed || !live
          ? 'the planning board is not live'
          : snapshot == null || snapshot!.revision.trim().isEmpty
          ? 'the planning revision was not reported'
          : actionBusy || saving
          ? waitingWords
          : seenOf([issue.id]).isEmpty
          ? 'the issue is not on the board'
          : !priorities.contains(choice)
          ? '$trackerName has no priority $choice'
          : ProjectBoard.heldBy(issue.warnings, change: true) ??
                ((_issuePriorities[issue.id]?.priority ?? issue.priority) == choice
                    ? 'it is the issue\'s priority'
                    : null));

  /// Sets [issue]'s priority, one of [priorities], against the version the board shows; a priority above its
  /// story's raises the story in the same save, as the planner answers. Answers whether the planner took it; a
  /// refusal's words stand in [actionProblem].
  Future<bool> setIssuePriority(Issue issue, String priority) async {
    if (issuePriorityUnavailable(issue, priority) case final reason?) {
      actionProblem = 'No priority: $reason.';
      _changed();
      return false;
    }
    _beginAction();
    final source = tracker;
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
          await _send(
            source,
            name,
            'setIssuePriority',
            [issue.id, priority, seen],
            (key) => source.setIssuePriority(name, issue.id, priority, seen, requestKey: key),
            stood: (state) => state.revision ?? '',
          );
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
    if (!heldSavesReported) return 'the held saves have not been read';
    if (actionBusy || saving) return waitingWords;
    final held = heldSaves.where((each) => each.id == save).firstOrNull;
    if (held == null) return 'the save is no longer held';
    return held.savesUnreadable ? 'the planner\'s list of the saves in this line cannot be read' : null;
  }

  /// Sends the held save [save] again; answers whether the planner wrote it. The list that follows no longer holds
  /// it; a refusal's words stand in [actionProblem].
  Future<bool> resendSave(String save) async {
    final held = heldSaves.where((each) => each.id == save).firstOrNull;
    if (held != null && !held.mayResend) {
      actionProblem = 'The save was not resent: the planner does not resend it.';
      heldSavesProblem = actionProblem;
      _changed();
      return false;
    }
    return _heldSaveCall(save, 'resent', (source, name) => source.resendSave(name, save));
  }

  /// Has the run that made the held save [save] save it again; answers whether it did. The list that follows no longer
  /// holds it; a refusal's words stand in [actionProblem].
  Future<bool> resaveSave(String save) => _heldSaveCall(save, 'saved again', (_, _) async {
    final story = work.storyResaving(save);
    if (story == null) throw PlanningRefusal('SaveOfRun', {'save': save}, '');
    await work.resave(story, save);
  });

  /// Drops the held save [save], writing nothing, and reads the held list after the answer.
  Future<bool> dropSave(String save) => _heldSaveCall(save, 'dropped', (source, name) => source.dropSave(name, save));

  Future<bool> _heldSaveCall(String save, String done, Future<void> Function(TrackerSource, String) call) async {
    if (heldSaveUnavailable(save) case final reason?) {
      actionProblem = 'The save was not $done: $reason.';
      heldSavesProblem = actionProblem;
      _changed();
      return false;
    }
    _beginAction();
    final source = tracker;
    final name = project;
    actionBusy = true;
    _changed();
    // The save leaves the list by the person's own drop or resend: its state is not read for a note.
    _ownHeldEnds.add(save);
    try {
      await call(source, name);
      if (_sameBoard(source, name)) await _readHeldSaves();
      return true;
    } catch (error) {
      _ownHeldEnds.remove(save);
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
  void _reconcilePriorities(BoardSnapshot reply) {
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
          ? waitingWords
          : switch (_labelled(snapshot!, item, story: story)) {
              null => story ? 'the story is not on the board' : 'the issue is not on the board',
              final found => ProjectBoard.heldBy(found.warnings, change: true),
            });

  /// The labels and warnings of [item] on [board], a story's when [story] holds; null when the board does not show it.
  ({List<String> labels, List<ItemWarning> warnings})? _labelled(
    BoardSnapshot board,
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
    final source = tracker;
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
          await _send(
            source,
            name,
            'setLabels',
            [item, chosen, seen, story],
            (key) => source.setLabels(name, item, chosen, seen, story: story, requestKey: key),
            stood: (state) => state.revision ?? '',
          );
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
  String? workerUnavailable(Issue issue) =>
      unavailableActions['SetWorker'] ??
      (issue.parent != null
          ? 'a sub-issue is worked as its parent ${issue.parent} is'
          // Unlike a move, kept on a live watch: who works an issue decides whether a run takes it, and a board whose
          // watch opens anew may show a run that ended or miss one that started.
          : _disposed || !live
          ? 'the planning board is not live'
          : snapshot?.complete != true
          ? 'the planning board is not complete'
          : snapshot!.revision.trim().isEmpty
          ? 'the planning revision was not reported'
          : actionBusy || saving
          ? waitingWords
          : _moving(issue)
          ? 'it or a sub-issue has a move being saved'
          : null);

  /// Whether [issue] or one of its sub-issues has a move being saved, which a worker change would make the save refuse.
  bool _moving(Issue issue) {
    final moving = pendingIssues.keys.toSet();
    return moving.contains(issue.id) ||
        [
          ...stories.expand((story) => story.issues),
          ...noStory,
        ].any((each) => each.parent == issue.id && moving.contains(each.id));
  }

  /// Sets who works [issue] against the revision the board shows; answers the planner's words for a refusal, which
  /// also stand in [actionProblem], or null once it is saved.
  Future<String?> setWorker(Issue issue, String worker) async {
    if (workerUnavailable(issue) case final reason?) {
      actionProblem = 'No worker change: $reason.';
      _changed();
      return actionProblem;
    }
    _beginAction();
    final source = tracker;
    final name = project;
    final revision = snapshot!.revision;
    actionBusy = true;
    _changed();
    try {
      final saved = await _saveChoice(
        id: issue.id,
        seen: issue.worker,
        revision: revision,
        source: source,
        name: name,
        valueOn: (board) => switch ([
          ...board.stories.expand((story) => story.issues),
          ...board.noStory,
        ].where((each) => each.id == issue.id).firstOrNull) {
          final found? => (value: found.worker),
          null => null,
        },
        save: (seen) async {
          await _send(
            source,
            name,
            'setWorker',
            [issue.id, worker, seen],
            (key) => source.setWorker(name, issue.id, worker, seen, requestKey: key),
            stood: (state) => WorkerSaved(revision: state.revision ?? '', versions: const {}),
          );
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

  /// Reports an action error, in the words [said] where given, and redraws every consumer of this board; with [again]
  /// the board offers to do the refused part once more, unless that cannot succeed.
  void reportActionProblem(Object error, {String? said, Future<void> Function()? again}) {
    if (_disposed || _saysUntold(error)) return;
    _keepRefusal(error, action: true);
    final never = planningRefused(error, PlanningRefusal.neverCertified);
    sayActionProblem(said ?? planningFailureWords(error), again: never ? null : again);
  }

  /// Says [words] as the last action's problem.
  void sayActionProblem(String words, {Future<void> Function()? again}) {
    if (_disposed) return;
    actionProblem = words;
    certifyAgain = again;
    _changed();
  }

  /// Does the refused part of the last action once more, as the person asked.
  Future<void> retryCertify() async {
    final again = certifyAgain;
    if (_disposed || again == null) return;
    certifyAgain = null;
    actionProblem = null;
    _changed();
    await again();
  }

  /// Clears what the last action said, as the next one begins.
  void beginAction() => _beginAction();

  /// Begins an action on a story beside the board's own, which no other one is begun beside until [endStoryAction].
  void beginStoryAction() {
    actionBusy = true;
    _beginAction();
    _changed();
  }

  /// Ends what [beginStoryAction] began.
  void endStoryAction() => _endAction();

  /// Tells this board's listeners that what its cards and pages show from beside the board changed.
  void placesChanged() => _changed();

  /// Runs [end] once, when this board is closed.
  void whenClosed(VoidCallback end) => _closing.add(end);

  /// Ends a story action's wait for the planner, on the board it was asked on whatever its watch did meanwhile; a
  /// Reload's reopen asked for during it opens now.
  void _endAction() {
    actionBusy = false;
    _changed();
    if (_reopenQueued) unawaited(_reopen());
  }

  /// Replaces the source, canceling its silent watch before accepting another project's replies; [bound] is called as
  /// the board takes it, for what works its stories to change with it.
  Future<void> changeProject(TrackerSource next, String name, {VoidCallback? bound}) async {
    if (_disposed) return;
    // A move still asked about was never confirmed, so it goes with the project it was shown for, said.
    for (final asked in [?question, ..._laterQuestions]) {
      _addProblem(planningShown('${asked.move.id} was not moved: planning was opened anew before it was confirmed.'));
      _pending.remove(asked.key);
    }
    question = null;
    _laterQuestions.clear();
    if (saving) {
      _queuedProject = (next, name, bound);
      return;
    }
    final sameProject = identical(tracker, next) && project == name;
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
      _settleDeadline?.cancel();
      _settleDeadline = null;
      _settleReading = false;
      _settleTries = 0;
    }
    final watching = _watching;
    _watching = null;
    if (watching != null) await watching.cancel();
    if (_disposed || generation != _generation) return;
    // What worked the stories of one tracker is never asked about another's.
    if (!identical(tracker, next)) work.leave();
    bound?.call();
    tracker = next;
    project = name;
    if (!sameProject) {
      attachments.leave();
      snapshot = null;
      _heldSaves = const [];
      heldSavesReported = false;
      heldNotes = const [];
      _ownHeldEnds.clear();
      _savesEventsRead = _savesEvents;
      _shownSynthetic = false;
      _readSince = null;
      _repositories = const [];
      _offeredPriorities = null;
      _repositoryWarnings = const [];
      _pending.clear();
      _priorities.clear();
      moveProblem = null;
      unavailableActions.clear();
      _clearRefusal(action: true);
      actionProblem = null;
      saveUntold = null;
      heldSavesProblem = null;
      _listedSaves.clear();
      _cardRefusals.clear();
    }
    actionBusy = false;
    problem = null;
    unsupported = false;
    live = false;
    _listen();
    _changed();
  }

  /// Restarts this project's watch after a failure, retaining its last snapshot and view choices.
  Future<void> retry() => changeProject(tracker, project);

  /// Reads the board again from the planner's store, without a fetch, once a save under way has ended: the project's
  /// store was opened anew on another directory, whose board stands in for the one shown. A watch that ended, as on a
  /// directory refused, is opened anew; a live one too, keeping the board shown until the first board of the stream
  /// opened anew comes. Nothing is read once another board is shown.
  Future<void> readAgain() async {
    final source = tracker;
    final name = project;
    while (saving && !_disposed && _sameBoard(source, name)) {
      await _nextChange();
    }
    if (_disposed || !_sameBoard(source, name)) return;
    if (live) return reload(fresh: true);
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
    if (_disposed || !_following || saving || fetching) return;
    _beginAction();
    if (live) return reload(fetch: true);
    final source = tracker;
    final name = project;
    String? refused;
    Object? refusedError;
    // Taken at once, so a move made while the planner fetches is saved against the board shown.
    reopening = snapshot?.complete == true;
    fetching = true;
    _changed();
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
    if (_disposed || !_following) return;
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
  }

  /// Moves one issue at once, as [move] moves a story.
  ///
  /// [shown] is the state the person saw when choosing, or [reported]'s; [revision] is the board's when the choice was
  /// offered.
  Future<void> moveIssue(String id, String to, {Issue? reported, String? shown, String? revision}) async {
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
    // Absence is known only where the board names the issues in no story too.
    final complete = snapshot!.noStoryReported;
    final issue = onBoard ?? (complete || reported?.id != id ? null : reported);
    if (issue == null) return refuseMove(id, 'it is no longer on the board.');
    if (issue.state.isEmpty) return refuseMove(id, 'its state was not reported.');
    // A menu shows the issue as it stood when it opened; a task may have moved it since.
    final seen = shown ?? (reported?.id == id ? reported!.state : null);
    if (seen != null && seen != issue.state) return refuseMove(id, 'it now stands in ${issue.state}; choose again.');
    final target = state(to);
    // A move into the state an issue shows is dropped as no change, but for one its tracker disagrees with: that move
    // closes or reopens it there.
    final moving = _pending['issue $id'];
    if (to == (moving?.to ?? issue.state) && !(moving == null && issue.warnings.repairable)) return;
    if (!issueMayEnter(issue, target)) {
      return refuseMove(
        id,
        issue.warnings.holdingChange
            ? ProjectBoard.heldBy(issue.warnings, change: true)!
            : 'it may not enter $to from ${issue.state}.',
      );
    }
    await _moveNow(
      'issue $id',
      Move(issue: id, to: to),
      PendingMove(issue.state, to, isIssue: true, version: issue.version),
      revision: revision,
    );
  }

  /// Why no correction can be asked for now, or null when one can: one change is asked about or saved at a time.
  String? get correctionUnavailable => _disposed || !takesMoves || snapshot!.revision.isEmpty
      ? 'the board is not live and complete'
      : holdsMoves ||
            _pending.values.any((move) => move.unanswered) ||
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
    final offered = ProjectBoard.offeredCorrection(issue.warnings, story: false);
    if (offered == null || offered.$1.kind != warning || !offered.$2.choices.contains(to)) {
      return refuseMove(id, 'the board no longer offers that correction; choose again.');
    }
    if (state(to) == null) return refuseMove(id, 'the workflow has no state $to.');
    await _moveNow(
      'issue $id',
      Move(issue: id, to: to),
      PendingMove(issue.state, to, isIssue: true, corrects: offered.$1),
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
    final offered = ProjectBoard.offeredCorrection(found.single.warnings, story: true);
    if (offered == null || offered.$1.kind != warning || !offered.$2.choices.contains(choice)) {
      return _correctionRefused(id, 'the board no longer offers that correction; choose again');
    }
    await _askCorrection(CorrectionRequest(story: id, warning: warning, choice: choice), offered.$1);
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
    final offered = found.length == 1 ? found.single.offered : null;
    if (offered == null || offered.kind != CorrectionKind.labels) {
      return _correctionRefused(repository, 'the board no longer offers that correction; choose again');
    }
    await _askCorrection(
      CorrectionRequest(repository: repository, warning: warning),
      ItemWarning(
        kind: warning,
        text: found.single.words(trackerName),
        holds: false,
        holdsChange: false,
        correction: offered,
      ),
    );
  }

  /// Asks the planner to preview [correction], which sets [warning] right, and keeps the preview in
  /// [correctionQuestion] for the person's confirm; nothing is saved.
  Future<void> _askCorrection(CorrectionRequest correction, ItemWarning warning) async {
    final id = correction.id;
    _beginAction();
    actionBusy = true;
    _changed();
    final source = tracker;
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
      final shown = seenOf(preview.targets.versions.keys);
      final changed = [
        for (final target in preview.targets)
          if (shown[target.id] != target.version) target.id,
      ];
      if (changed.isNotEmpty || snapshot?.revision != asked) {
        throw PlanningRefusal('ItemChanged', {
          'changed': changed.isEmpty ? [id] : changed,
        });
      }
      correctionQuestion = CorrectionQuestion(correction, preview, warning);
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
    final source = tracker;
    final name = project;
    final id = asked.correction.id;
    final write = _beginWrite(source, name);
    try {
      final saved = await _send(
        source,
        name,
        'saveCorrection',
        [asked.correction.toJson(), asked.preview.targets.versions, asked.preview.digest],
        (key) => source.saveCorrection(
          name,
          asked.correction,
          asked.preview.targets.versions,
          digest: asked.preview.digest,
          requestKey: key,
        ),
        stood: (state) => CorrectionSaved(revision: state.revision ?? '', versions: const {}),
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
      if (_sameBoard(source, name) && !_saysUntold(error)) await _correctionFailed(source, name, id, error);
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

  /// Says why a correction of [id] was refused, in the screen's words, and takes the first board of the stream opened
  /// anew, since the warning it set right may have changed or gone.
  Future<void> _correctionFailed(TrackerSource source, String name, String id, Object error) async {
    _keepRefusal(error, action: true);
    final words = planningShown('$id was not set right: ${planningFailureWords(error)}');
    if (planningUnsupported(error)) unavailableActions['SaveCorrection'] = planningFailureWords(error);
    try {
      final reply = await _read(fresh: true);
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
        !noStory.any((each) => each.id == issue)) {
      moveProblem = 'The board or the complete issue list changed. Choose the story again.';
      _changed();
      return;
    }
    final source = tracker;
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
      final saved = await _send(
        source,
        name,
        'setStoryIssues',
        [story, issues, seen],
        (key) => source.setStoryIssues(name, story, issues, seen, requestKey: key),
        stood: (state) => state.revision ?? '',
      );
      if (!_sameBoard(source, name)) return _endWrite(write);
      moveNotice = 'Issue changes saved.';
      // The watch shows the list once the save has ended, so it holds no move; the queue waits for it.
      _awaitShown(write, revision: saved);
    } catch (error) {
      _endWrite(write);
      if (!_sameBoard(source, name)) return;
      refused = true;
      if (_saysUntold(error)) return;
      moveProblem = planningFailureWords(error);
      if (error is PlanningRefusal && {'ItemChanged', 'BasisIncomplete', 'PartlySaved'}.contains(error.name)) {
        try {
          final reply = await _read(fresh: true);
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
    final source = tracker;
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
      final saved = await _send(
        source,
        name,
        'addUnlistedIssue',
        [issue, seen],
        (key) => source.addUnlistedIssue(name, issue, seen, requestKey: key),
        stood: (state) => state.revision ?? '',
      );
      if (!_sameBoard(source, name)) return _endWrite(write);
      moveNotice = '$issue added to the project.';
      _awaitShown(write, revision: saved);
    } catch (error) {
      _endWrite(write);
      if (!_sameBoard(source, name)) return;
      refused = true;
      if (_saysUntold(error)) return;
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
  /// only while its own card's save went unanswered, and is made otherwise.
  bool _oneAtATime(String id, {bool queues = false}) {
    if (_pending[id]?.unanswered == true || _pending['issue $id']?.unanswered == true) {
      refuseMove(
        id,
        'Saving… its save may still land; move it again once the board shows it, or it is told as not saved.',
      );
      return true;
    }
    if (_pending[id]?.stopping == true || _pending['issue $id']?.stopping == true) {
      refuseMove(id, 'the tasks at work on it are being stopped for its move; move it again once that is saved.');
      return true;
    }
    // A move of a card whose own move is out waits behind it.
    if (queues) return false;
    if (!holdsMoves) return false;
    refuseMove(id, 'Saving… another move is still being saved; move it again once it is saved.');
    return true;
  }

  String? _reportedState(BoardSnapshot reply, String key, PendingMove move) => move.isIssue
      ? [
          ...reply.stories.expand((story) => story.issues),
          ...reply.noStory,
        ].where((issue) => 'issue ${issue.id}' == key).firstOrNull?.state
      : reply.stories.where((story) => story.id == key).firstOrNull?.state;

  /// The state the board shown holds the story or issue [id] in, or null where it shows none.
  String? _shownState(String id) {
    final shown = snapshot;
    if (shown == null) return null;
    return shown.stories.where((story) => story.id == id).firstOrNull?.state ??
        [
          ...shown.stories.expand((story) => story.issues),
          ...shown.noStory,
        ].where((issue) => issue.id == id).firstOrNull?.state;
  }

  /// Sends [key]'s move at once, whatever moves of this window are out: previewed, then saved, or first asked about
  /// when the preview warns. A card moved again while its last move is out goes from where that move takes it; one
  /// whose last move was not sent yet replaces it.
  Future<void> _moveNow(String key, Move move, PendingMove shown, {String? revision}) async {
    _beginAction();
    _moveTurns++;
    _cardRefusals.remove(key);
    final earlier = _pending[key];
    final unsent = earlier != null && earlier.save == null && !earlier.sending && !earlier.unanswered;
    _dropQuestionsOf(key);
    final from = earlier == null ? shown.from : (unsent ? earlier.from : earlier.to);
    if (shown.to == from && unsent) {
      // Moved back before anything of it was sent: nothing is left to save.
      _pending.remove(key);
      _changed();
      return;
    }
    final next = PendingMove(from, shown.to, isIssue: shown.isIssue, corrects: shown.corrects, version: shown.version);
    _pending[key] = next;
    // The gesture's revision: a board that changed during it is refused instead of being read anew.
    return _startMove(key, move, revision ?? snapshot!.revision);
  }

  /// Drops every question about [key]'s move, asked or waiting its turn; the next one waiting is asked.
  void _dropQuestionsOf(String key) {
    _laterQuestions.removeWhere((asked) => asked.key == key);
    if (question?.key == key) {
      question = null;
      _nextQuestion();
    }
  }

  /// Asks about the next move waiting its turn whose card still has it out; a reopen asked for meanwhile runs once no
  /// question stands.
  void _nextQuestion() {
    while (question == null && _laterQuestions.isNotEmpty) {
      final next = _laterQuestions.removeAt(0);
      if (_pending[next.key]?.to == next.move.to) question = next;
    }
    if (question == null && _reopenQueued) unawaited(_reopen());
  }

  /// Asks [asked] now, or in its turn behind the question that stands.
  void _ask(MoveQuestion asked) {
    if (question == null) {
      question = asked;
    } else {
      _laterQuestions.add(asked);
    }
  }

  /// Previews and saves [move] of [key]'s pending card, made on the board at [revision].
  Future<void> _startMove(String key, Move move, String revision) async {
    moveProblem = null;
    moveNotice = null;
    moveRefusal = null;
    final source = tracker;
    final name = project;
    _changed();
    await _preview(key, move, revision, source, name);
  }

  /// Previews [move] made on the board at [revision] and asks what works on its items; with no warning and nothing at
  /// work it is saved at once, else asked about. Where the planner cannot say what works there, nothing is sent, since
  /// the move would go over running tasks unasked. A move the card's next move replaced meanwhile goes no further.
  Future<void> _preview(
    String key,
    Move move,
    String revision,
    TrackerSource source,
    String name, {
    bool again = false,
  }) async {
    final mine = _pending[key];
    final corrects = mine?.corrects;
    final MovePreview preview;
    final List<RunAtWork> runs;
    try {
      // The gesture began on another board than the one shown: what the person chose on may have changed meanwhile.
      if (revision != snapshot?.revision) {
        throw PlanningRefusal('ItemChanged', {
          'changed': [move.id],
        });
      }
      // Asked beside the preview, which answers first; a failure of it is told only where the preview passed.
      final asked = Future.sync(() => work.over([move])).then<(List<RunAtWork>, Object?)>(
        (runs) => (runs, null),
        onError: (Object error) => (const <RunAtWork>[], error),
      );
      preview = await source.previewMoves(name, [move]);
      if (!_sameBoard(source, name) || !identical(_pending[key], mine)) return;
      // The planner previews the items as it holds them; one the board shows at another version, or does not show,
      // changed while it was moved, so the move is made again on the board read now rather than saved over what the
      // person did not see.
      final shown = seenOf(preview.targets.versions.keys);
      // A move from an issue's page is judged on the page's copy while the board's part holding it is still unread.
      if (mine?.version case final version? when version.isNotEmpty) shown.putIfAbsent(move.id, () => version);
      // An item a pending save writes is previewed on the version that save leaves, which no board shows yet.
      final queued = {
        for (final save in pendingSaves)
          for (final change in save.changes) change.target,
      };
      // While a save of the person is out, the planner previews on the board that save leaves, where it may work an
      // item's derived fields out anew; only what the preview changes, the state it moves each item from, is compared
      // then, so the person's second move is never refused by the first.
      final outstanding =
          pendingSaves.isNotEmpty ||
          _pending.entries.any(
            (entry) => entry.key != key && (entry.value.sending || entry.value.save != null || entry.value.unanswered),
          );
      final from = preview.from;
      final changed = [
        for (final target in preview.targets)
          if (shown[target.id] != target.version &&
              !queued.contains(target.id) &&
              (!outstanding ||
                  !shown.containsKey(target.id) ||
                  from[target.id] == null ||
                  from[target.id] != _shownState(target.id)))
            target.id,
      ];
      if (changed.isNotEmpty) throw PlanningRefusal('ItemChanged', {'changed': changed});
      final (over, untold) = await asked;
      if (!_sameBoard(source, name) || !identical(_pending[key], mine)) return;
      if (untold != null) {
        final why = corrects == null ? '${move.id} was not moved' : '${move.id} was not set right';
        _addProblem(
          _refuseCard(
            key,
            planningShown(
              '$why: the planner could not tell which tasks work on it. Try again. ${planningFailureWords(untold)}',
            ),
          ),
        );
        moveRefusal = untold is PlanningRefusal ? untold : null;
        _keepRefusal(untold, action: true);
        _changed();
        return;
      }
      runs = over;
    } catch (error) {
      if (!_sameBoard(source, name) || !identical(_pending[key], mine)) return;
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
      // The board the gesture began on is gone; the person moves again on the one read now. A refused correction
      // reads the board too, since the warning it set right may have changed or gone.
      if (stale || corrects != null) {
        await reload(fresh: true);
        // The words stand on the board read again, where the refusal left the card.
        if (_cardRefusals[key] case final said? when snapshot != null) {
          _cardRefusals[key] = (words: said.words, state: _stateOfKey(snapshot!, key));
        }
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
    final starting = _startingOver(move, runs);
    final asksReason = _asksReason(move);
    // A correction's preview is always shown: the person confirms what it would change.
    if (preview.warnings.isEmpty && runs.isEmpty && starting == null && !again && !asksReason && corrects == null) {
      await _save(key, move, preview, revision, source, name);
      return;
    }
    _ask(
      MoveQuestion(
        key,
        move,
        preview,
        revision,
        runs: runs,
        starting: starting,
        again: again,
        asksReason: asksReason,
        corrects: corrects,
      ),
    );
    _changed();
  }

  /// Whether a move closes its item on a store that keeps the person's reason, so it is asked about first.
  bool _asksReason(Move move) => snapshot?.reasons == true && state(move.to)?.kind == 'CLOSED';

  /// The story [move] touches whose start this window handed to Porelo and the planner does not report yet, a story's
  /// own or a follow-up task's, so no run of [runs] tells it; null for none.
  String? _startingOver(Move move, List<RunAtWork> runs) {
    final story =
        move.story ?? stories.where((each) => each.issues.any((item) => item.id == move.issue)).firstOrNull?.id;
    if (story == null || !work.startPending(story) || runs.any((run) => run.story == story)) return null;
    return story;
  }

  /// Saves the move asked about, confirmed: each run at work over it is stopped first, only as it was shown, and the
  /// planner ends its tasks; a start this window handed on that the planner does not report yet is cancelled here. The
  /// next move waiting its turn is asked about.
  ///
  /// The reason typed goes with the move, trimmed, or none when it is empty; a question that asked only for the reason
  /// confirms no warning.
  Future<void> confirmMove() async {
    final asked = question;
    if (_disposed || asked == null || asked.reasonRefused != null) return;
    question = null;
    _nextQuestion();
    _changed();
    final move = asked.asksReason ? asked.move.withReason(asked.reason.value) : asked.move;
    await _save(
      asked.key,
      move,
      asked.preview,
      asked.revision,
      tracker,
      project,
      confirmed: asked.warnings.isNotEmpty || asked.stops || asked.again,
      runs: asked.runs,
      starting: asked.starting,
    );
  }

  /// Drops the move asked about; nothing was sent, so its card stands where the planner reports it.
  void cancelMove() {
    final asked = question;
    if (_disposed || asked == null) return;
    _dropQuestion();
    _changed();
  }

  void _dropQuestion() {
    final asked = question;
    if (asked == null) return;
    question = null;
    _pending.remove(asked.key);
    _nextQuestion();
  }

  /// Reloads and reconciles pending destinations while retaining their individual refusals; with [fetch], the
  /// provider first fetches the repositories, so the board read is what they hold now, not what it last polled.
  ///
  /// Without [fetch] it also runs while a Reload fetches or reads, as after a refusal for a stale revision, whose
  /// board is newer than the one the Reload's read may bring. With [fresh] the stream is opened anew and its first
  /// board taken, as after such a refusal; without it the board the open stream showed last stands.
  Future<void> reload({bool fetch = false, bool fresh = false}) async {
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
        await tracker.refreshProject(project);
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
        _fetchWait = Timer(ProjectBoard.fetchTold, _endFetch);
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
      final source = tracker;
      final name = project;
      _reloading = true;
      try {
        // With the workflow, so a mended fault or a changed workflow shows. A live stream's board is the board read.
        final shown = await _readBeside(source, name, workflow: true);
        if (!_sameBoard(source, name) || !shown && _streamedBoard(source, name) == null) return;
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
      final source = tracker;
      final name = project;
      final reply = await _read(fresh: fresh);
      // A stream opened anew moves the generation; its board is still this board's.
      if (!_sameBoard(source, name) || !fresh && generation != _generation) return;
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

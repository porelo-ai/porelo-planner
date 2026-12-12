part of 'planning_board.dart';

/// The saves of a board: the moves in flight and queued, the writes the watch has yet to show, and the save itself.
extension SaveTracker on PlanningBoard {
  /// The moves in flight by card: the one previewed, asked about or saved, those answered too late, and those
  /// queued; where a card's next move waits behind its own save, that next move, whose destination is shown.
  Map<String, PendingPlanningMove> get pending =>
      Map.unmodifiable({..._pending, for (final queued in _queue) queued.key: queued.shown});

  /// The move [key]'s card shows: its queued next move, else its move in flight.
  PendingPlanningMove? _shownMove(String key) =>
      _queue.where((queued) => queued.key == key).lastOrNull?.shown ?? _pending[key];

  /// The keys of the queued moves, in their order.
  List<String> get queuedMoves => [for (final queued in _queue) queued.key];

  /// Whether [key]'s card has only a queued move, with nothing of it sent yet.
  bool _queuedOnly(String key) => _queue.any((queued) => queued.key == key && identical(_pending[key], queued.shown));

  bool get _anyUnanswered => _pending.values.any((move) => move.unanswered);

  bool get _savesAwaited => _writes.any((write) => write.waiting);

  /// Begins a write on the board shown; what the watch delivers from now on is recorded for it.
  _SaveWait _beginWrite(PlanningSource source, String name) {
    final write = _SaveWait(source, name, snapshot?.revision);
    write.earlier.addAll(_writes.where((each) => each.waiting));
    _writes.add(write);
    return write;
  }

  /// Ends [write]: refused, shown by the watch, or read after its deadline; the queue it held goes on.
  void _endWrite(_SaveWait write) {
    write.deadline?.cancel();
    write.deadline = null;
    if (!_writes.remove(write) || !write.waiting) return;
    write.waiting = false;
    if (_disposed) return;
    _changed();
    _drainQueue();
  }

  /// Waits for the watch to show [write], answered now: a board at [revision], or with none any board, since such a
  /// write changes the board at the revision it stands at. A board the watch delivered since the write began, at
  /// [revision] where one is given, ends it at once, as does the revision the board stood at before it, which a
  /// write that saved nothing answers. The end only frees the queue; a board that comes later is shown all the same.
  /// Past [readWait], or where no watch is left to bring it, the board is read whole once instead.
  ///
  /// A write whose change only the stream's board carries, [streamOnly], opens the watch anew once past [readWait]
  /// instead, since a read beside the watch lacks what it changed.
  void _awaitShown(_SaveWait write, {String? revision, bool streamOnly = false}) {
    if (!_writes.contains(write)) return;
    if (!_sameBoard(write.source, write.name)) return _endWrite(write);
    if (revision != null) _landed.add(revision);
    if (revision != null && (revision == write.before || write.seen.contains(revision))) return _endWrite(write);
    if (revision == null && write.frames > 0) return _endWrite(write);
    write.awaited = revision;
    write.waiting = true;
    write.streamOnly = streamOnly;
    if (_watching == null && !reopening) {
      unawaited(_readForSave(write));
    } else {
      write.deadline = Timer(readWait, () => unawaited(_readForSave(write)));
    }
  }

  /// Tells every write of a board the watch delivered at [revision].
  void _delivered(String revision) {
    for (final write in _writes.toList()) {
      write.seen.add(revision);
      write.frames++;
    }
    for (final write in _writes.toList()) {
      if (!write.waiting || !_writes.contains(write)) continue;
      if (write.awaited == null) {
        _endWrite(write);
      } else if (write.awaited == revision) {
        // The board that shows this write shows every write answered before it began.
        for (final earlier in write.earlier) {
          if (earlier.waiting) _endWrite(earlier);
        }
        _endWrite(write);
      }
    }
  }

  /// Reads the board whole for every answered write once the watch failed or ended, which brings no board any more.
  void _watchLost() {
    for (final write in _writes.toList()) {
      if (write.waiting) unawaited(_readForSave(write));
    }
  }

  /// Reads the board whole once for [write], whose change the watch did not show; a failed read is said, the save
  /// stands.
  Future<void> _readForSave(_SaveWait write) async {
    write.deadline?.cancel();
    write.deadline = null;
    if (write.reading || !_writes.contains(write)) return;
    if (write.streamOnly && !write.reopened && _sameBoard(write.source, write.name) && _watching != null) {
      // A read beside the watch lacks the change; the watch opened anew brings the board with it.
      write.reopened = true;
      write.deadline = Timer(readWait, () => unawaited(_readForSave(write)));
      if (!reopening) unawaited(_reopen());
      return;
    }
    write.reading = true;
    try {
      // A board of another revision streamed while the read ran supersedes it: the read is made once more.
      for (var attempt = 0; attempt < 2 && _sameBoard(write.source, write.name); attempt++) {
        final shown = await _readBeside(write.source, write.name);
        if (shown || saving || !_writes.contains(write) || !_unsatisfied(write)) break;
      }
    } catch (error) {
      if (_sameBoard(write.source, write.name) && _writes.contains(write)) {
        _addProblem('Saved, but planning could not be read again: ${planningFailureWords(error)}');
      }
    } finally {
      _endWrite(write);
    }
  }

  /// Whether the board shown is not the one [write] waits for.
  bool _unsatisfied(_SaveWait write) {
    final awaited = write.awaited;
    return awaited != null && !write.seen.contains(awaited) && snapshot?.revision != awaited;
  }

  /// Why the last move of [key]'s card was refused, or null.
  String? refusalOf(String key) => _cardRefusals[key]?.words;

  /// What [key]'s card says of its move: being saved, waiting in the queue, or waiting for the watch; null without
  /// one.
  String? movingWords(String key) {
    if (_pending[key] == null && !_queue.any((queued) => queued.key == key)) return null;
    if (_pending[key] != null && !_queuedOnly(key)) return 'Saving…';
    return takesMoves ? 'Waiting for the moves before it…' : 'Waiting for planning to be live';
  }

  /// The state [key]'s card stands in on [reply]: a story's, or an issue's on it or in no story; null where unknown.
  String? _stateOfKey(PlanningSnapshot reply, String key) => key.startsWith('issue ')
      ? [
          ...reply.stories.expand((story) => story.issues),
          ...reply.noStory,
        ].where((issue) => 'issue ${issue.id}' == key).firstOrNull?.state
      : reply.stories.where((story) => story.id == key).firstOrNull?.state;

  void _addProblem(String words) {
    final now = moveProblem;
    if (now != null && now.split('\n').contains(words)) return;
    moveProblem = now == null ? words : '$now\n$words';
  }

  void _addNotice(String words) {
    final now = moveNotice;
    if (now != null && now.split('\n').contains(words)) return;
    moveNotice = now == null ? words : '$now\n$words';
  }

  /// Takes back [key]'s refused move and says [words] on its card; a next move queued behind it goes too, said.
  /// Answers the words said.
  String _refuseCard(String key, String words) {
    _pending.remove(key)?.sentLaterDeadline?.cancel();
    if (question case final asked? when asked.queued && asked.key == key) question = null;
    var said = words;
    final next = _queue.where((queued) => queued.key == key).lastOrNull;
    if (next != null) {
      _queue.removeWhere((queued) => queued.key == key);
      said = '$words\n${planningShown('Its next move to ${next.shown.to} was not made.')}';
    }
    _cardRefusals[key] = (words: said, state: snapshot == null ? null : _stateOfKey(snapshot!, key));
    return said;
  }

  /// Drops every queued move and its pending card; nothing of it is saved.
  void _dropQueue() {
    for (final queued in _queue) {
      if (identical(_pending[queued.key], queued.shown)) _pending.remove(queued.key);
    }
    _queue.clear();
  }

  /// Starts the next queued move once nothing holds the moves, the board takes them, no story action, project switch
  /// or reopen waits to run first, no save answered too late may still land, and the watch showed every save
  /// answered. A move whose card no longer stands where it was made from is refused, and the queue goes on.
  void _drainQueue() {
    if (_disposed || _queue.isEmpty || holdsMoves || !takesMoves || question != null || actionBusy) return;
    if (_queuedProject != null || _reopenQueued || snapshot!.revision.isEmpty) return;
    if (_anyUnanswered || _savesAwaited) return;
    final next = _queue.first;
    if (!_sameBoard(next.source, next.name)) {
      _queue.removeAt(0);
      if (identical(_pending[next.key], next.shown)) _pending.remove(next.key);
      _changed();
      return _drainQueue();
    }
    final shown = next.shown;
    final now = _stateOfKey(snapshot!, next.key);
    _queue.removeAt(0);
    _pending[next.key] = shown;
    final moved = now != shown.from;
    if (moved) {
      // Never saved from a state the person did not see.
      _addProblem(
        _refuseCard(
          next.key,
          planningShown('Planning changed: ${next.move.id} now stands in ${now ?? 'no state'}; it was not moved.'),
        ),
      );
      _changed();
      return _drainQueue();
    }
    _dropCorrection();
    unawaited(_startMove(next.key, next.move, snapshot!.revision, drained: true, confirmed: next.confirmed));
  }

  void _reconcileMoves(PlanningSnapshot reply) {
    if (!reply.complete || reply.revision.isEmpty) return;
    // Only a save answered too late waits on the board: it landed once the board shows it.
    final landed = <PendingPlanningMove>[];
    for (final entry in _pending.entries.toList()) {
      if (!entry.value.unanswered) continue;
      final reported = _reportedState(reply, entry.key, entry.value);
      // An issue's absence is known only where the board names both parts it may stand in.
      if (reported == null &&
          entry.value.isIssue &&
          (!reply.noStoryReported || reply.stories.any((story) => !story.issuesReported))) {
        continue;
      }
      if (reported == null || reported == entry.value.to) {
        _pending.remove(entry.key)?.sentLaterDeadline?.cancel();
        if (reported != null) landed.add(entry.value);
      }
    }
    if (!_pending.values.any((move) => move.unanswered)) {
      _unansweredDeadline?.cancel();
      _unansweredDeadline = null;
      if (landed.isNotEmpty) moveNotice = _savedNotice(landed);
      // The queue held behind a save answered too late goes on once it landed.
      _drainQueue();
    }
  }

  void _awaitUnanswered() {
    if (_disposed || _unansweredDeadline != null || !_pending.values.any((move) => move.unanswered)) return;
    _unansweredDeadline = Timer(unansweredWait, _unansweredTooLong);
  }

  void _unansweredTooLong() {
    _unansweredDeadline = null;
    // A save running now arms the deadline again when it ends.
    if (_disposed || saving) return;
    // A save the planner sends itself later keeps its own deadline.
    final late = _pending.entries
        .where((entry) => entry.value.unanswered && !entry.value.sentLater)
        .map((entry) => entry.key)
        .toList();
    if (late.isEmpty) return;
    _giveUp(late);
  }

  /// Takes back the cards of [late], whose saves were not seen in time, and lets the queue behind them go on.
  void _giveUp(List<String> late) {
    final words = planningShown('The save of ${late.join(', ')} was not seen on the planning board. Move it again.');
    moveNotice = null;
    for (final key in late) {
      final said = _refuseCard(key, words);
      if (said != words) _addProblem(said.substring(words.length + 1));
    }
    _addProblem(words);
    _changed();
    // The queue held behind those saves goes on.
    _drainQueue();
  }

  static String _savedNotice(Iterable<PendingPlanningMove> moves) =>
      moves.every((move) => move.isIssue) ? 'Issue changes saved.' : 'Planning changes saved.';

  /// Ends the save or read under way; with [drain], the next queued move starts.
  void _finishOperation({bool reconcile = true, bool drain = true}) {
    if (_disposed) return;
    saving = false;
    final deferred = _deferredSnapshot;
    _deferredSnapshot = null;
    if (deferred != null) {
      _accept(deferred.$1, order: deferred.$2, reconcile: reconcile);
      deferred.$3();
    }
    _changed();
    final queued = _queuedProject;
    _queuedProject = null;
    if (queued != null) {
      unawaited(changeProject(queued.$1, queued.$2));
      return;
    }
    // A reopen opens first, so the queued moves go on against the board it keeps shown.
    if (_reopenQueued) unawaited(_reopen());
    if (drain) _drainQueue();
    unawaited(_askEarly());
  }

  /// Saves the one move against the revision its preview was answered for, sending the preview's digest, and applies
  /// only the planner's complete answer; a board changed meanwhile is read again and the move asked about anew.
  Future<void> _save(
    String key,
    PlanningMove move,
    PlanningMovePreview preview,
    String revision,
    PlanningSource source,
    String name, {
    bool confirmed = false,
  }) async {
    var handedOn = false;
    var refused = false;
    final shown = _pending[key];
    final write = _beginWrite(source, name);
    try {
      final reply = await source.saveMoves(name, [move], preview.targets, digest: preview.digest, confirm: confirmed);
      if (reply.stopped.isNotEmpty) {
        try {
          await _endStopped(source, name, reply.stopped);
        } catch (error) {
          if (_sameBoard(source, name)) {
            moveProblem = planningShown(
              '${move.id} was moved and its work stopped, but its tasks could not be ended: '
              '${planningFailureWords(error)}',
            );
          }
        }
      }
      if (!_sameBoard(source, name)) return _endWrite(write);
      if (!reply.complete || reply.revision.isEmpty) {
        throw const FormatException('The planner did not report the saved revision and moved issues.');
      }
      final previous = snapshot!;
      final destinations = <String, String>{};
      final storyDestinations = <String, String>{};
      final story = previous.stories.where((story) => story.id == move.id).firstOrNull;
      final expected = move is PlanningIssueMove
          ? [move.id]
          : story?.closedIssues(previous.states, previous.work, move.to)?.map((issue) => issue.id).toList();
      _pending.remove(key);
      if (expected != null && expected.every(reply.moved.contains)) {
        for (final issue in expected) {
          destinations[issue] = move.to;
        }
        if (move is PlanningStoryMove) {
          // A story closed stands in its closed state; one reopened in the state its confirmed reopen names, with no
          // day its test passed, until the watch brings where its issues give.
          storyDestinations[move.id] = move.to;
        }
        _addNotice(move is PlanningIssueMove ? 'Issue changes saved.' : 'Planning changes saved.');
      } else {
        _addProblem(planningShown('${move.id}: the planner did not confirm this destination.'));
      }
      // SaveMoves does not return computed story states: the watch's board at the saved revision brings them. One it
      // delivered while the save was out is shown at the save's end, and the destinations stand in for it only until
      // it comes; a board streamed before it was read before the save was made, so they are numbered after it.
      if (!write.seen.contains(reply.revision)) {
        _accept(
          PlanningSnapshot.saved(previous, reply.revision, destinations, storyDestinations),
          order: _readStarts(),
          reconcile: false,
          synthetic: true,
        );
      }
      _changed();
      // The queue waits for that board.
      _awaitShown(write, revision: reply.revision);
    } on PlanningRefusal catch (error) {
      _endWrite(write);
      if (!_sameBoard(source, name)) return;
      if (error.name == 'TimedOut') {
        // Only the screen stopped waiting; the planner finishes the save, and the streamed board shows when it landed.
        _pending[key]?.unanswered = true;
        _addNotice('Still saving. The move shows as saved once planning shows it.');
        return;
      }
      if (planningSentLater(error) case final until?) {
        // The tracker limited the save: the planner sends it itself at that time, so it is never sent again here,
        // and the card waits past that time before it is given up.
        if (_pending[key] case final waiting?) {
          waiting
            ..unanswered = true
            ..sentLater = true;
          final at = DateTime.tryParse(error.parameters['until'] as String);
          final left = at == null ? Duration.zero : at.difference(DateTime.now());
          waiting.sentLaterDeadline?.cancel();
          waiting.sentLaterDeadline = Timer((left.isNegative ? Duration.zero : left) + unansweredWait, () {
            waiting.sentLaterDeadline = null;
            if (_disposed || !identical(_pending[key], waiting) || !waiting.unanswered) return;
            _giveUp([key]);
          });
        }
        _addNotice(planningShown('The tracker limited the save; the planner moves ${move.id} itself after $until.'));
        return;
      }
      refused = true;
      final detail = planningFailureWords(error);
      if (error.name == 'ItemChanged' || error.name == 'BasisIncomplete' || error.name == 'PreviewChanged') {
        // Never saved unseen: the board is read again and the move previewed and asked about anew.
        try {
          final reply = await _read();
          if (!_sameBoard(source, name)) return;
          _acceptNewest(reply.$1, reply.$2);
          final now = shown == null ? null : _reportedState(snapshot!, key, shown);
          if (shown != null && now == shown.to) {
            // Made elsewhere meanwhile: nothing is left to save, and nothing went wrong.
            _pending.remove(key);
            _addNotice(planningShown('Planning already shows ${move.id} in $now.'));
            return;
          }
          if (shown == null || now != shown.from) {
            _addProblem(
              _refuseCard(
                key,
                planningShown('Planning changed: ${move.id} now stands in ${now ?? 'no state'}; it was not moved.'),
              ),
            );
            return;
          }
          handedOn = true;
          await _preview(key, move, snapshot!.revision, source, name, again: true);
        } catch (readError) {
          if (!_sameBoard(source, name)) return;
          _addProblem(
            _refuseCard(key, planningShown('${move.id} was not moved: $detail\n${planningFailureWords(readError)}')),
          );
        }
        return;
      }
      moveRefusal = error;
      _keepRefusal(error, action: true);
      final corrects = shown?.corrects != null;
      _addProblem(
        _refuseCard(
          key,
          planningShown(corrects ? '${move.id} was not set right: $detail' : '${move.id} was not moved: $detail'),
        ),
      );
      if (error.name == 'NotYetBuilt' || error.name == 'NotOffered') unavailableActions['SaveMoves'] = detail;
      // A refused correction reads the board again, since the warning it set right may have changed or gone.
      if (error.name == 'PartlySaved' || corrects) {
        try {
          final reply = await _read();
          if (_sameBoard(source, name)) _acceptNewest(reply.$1, reply.$2, reconcile: false);
        } catch (readError) {
          if (_sameBoard(source, name)) moveProblem = '$moveProblem\n${planningFailureWords(readError)}';
        }
      }
    } catch (error) {
      _endWrite(write);
      if (_sameBoard(source, name)) {
        refused = true;
        _keepRefusal(error, action: true);
        _addProblem(_refuseCard(key, planningShown('${move.id} was not moved: ${planningFailureWords(error)}')));
      }
    } finally {
      if (!handedOn && _sameBoard(source, name)) {
        _finishOperation(reconcile: !refused);
        _awaitUnanswered();
      }
    }
  }
}

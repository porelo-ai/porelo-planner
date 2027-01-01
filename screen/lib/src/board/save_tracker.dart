part of 'planning_board.dart';

/// The saves of a board: the moves this window sent and the planner's queue, the writes the watch has yet to show,
/// and the save itself.
extension SaveTracker on ProjectBoard {
  /// The moves of this window not yet seen ended, by card: one previewed, asked about or being sent, one the planner
  /// took into its queue until the board shows it written or held, and one whose answer came too late.
  Map<String, PendingMove> get pending => Map.unmodifiable(_pending);

  /// The saves of the planner's queue not yet ended on this board, oldest first, as the last whole board named them.
  List<PendingSave> get pendingSaves => snapshot?.pendingSaves ?? const [];

  /// Whether a move of this window is being previewed, asked about or sent, which a leave or another edit waits for;
  /// a move the planner took into its queue holds nothing.
  bool get _movesUnsent => _pending.values.any((move) => move.save == null && !move.unanswered);

  /// Whether a move of this window is being sent to the planner now, whose answer a leave waits for.
  bool get sendsMoves => _pending.values.any((move) => move.sending);

  /// Begins a write on the board shown; what the watch delivers from now on is recorded for it.
  _SaveWait _beginWrite(TrackerSource source, String name) {
    final write = _SaveWait(source, name, snapshot?.revision);
    write.earlier.addAll(_writes.where((each) => each.waiting));
    _writes.add(write);
    return write;
  }

  /// Ends [write]: refused, shown by the watch, or read after its deadline.
  void _endWrite(_SaveWait write) {
    write.deadline?.cancel();
    write.deadline = null;
    if (!_writes.remove(write) || !write.waiting) return;
    write.waiting = false;
    if (_disposed) return;
    _changed();
  }

  /// Waits for the watch to show [write], answered now: a board at [revision], or with none any board, since such a
  /// write changes the board at the revision it stands at. A board the watch delivered since the write began, at
  /// [revision] where one is given, ends it at once, as does the revision the board stood at before it, which a
  /// write that saved nothing answers. Past [readWait], or where no watch is left to bring it, the board is read whole
  /// once instead.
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
    if (!_following) return;
    for (final write in _writes.toList()) {
      if (write.waiting) unawaited(_readForSave(write));
    }
    // No watch is left to bring the end of a save this window sent, so the board is read at once: the first time only,
    // so a stream that fails again on each opening is opened again only after the settle read's growing wait.
    if (_pending.values.any((move) => move.save != null)) _awaitSettled(now: !_settleReading && _settleTries == 0);
  }

  /// Reads the board whole once for [write], whose change the watch did not show; a failed read is said, the save
  /// stands.
  Future<void> _readForSave(_SaveWait write) async {
    write.deadline?.cancel();
    write.deadline = null;
    if (!_following || write.reading || !_writes.contains(write)) return;
    // The window reads no board beside its stream: a stream that stands is opened anew at once, even while an
    // operation runs, and its first board is the whole board with the change.
    final fresh =
        (write.streamOnly || _streamedBoard(write.source, write.name) != null) &&
        _sameBoard(write.source, write.name) &&
        _watching != null;
    // A stream that failed or ended is opened anew once for the saves waiting on it, which share that opening; one
    // that fails again on it is opened again by the settle read's growing wait or the person's Reload.
    final reopens = !fresh && _watching == null && _lostError != null && !_lostReopened;
    if (reopens) _lostReopened = true;
    write.reading = true;
    try {
      // A board of another revision streamed while the read ran supersedes it: the read is made once more.
      for (var attempt = 0; attempt < 2 && _sameBoard(write.source, write.name); attempt++) {
        final shown = await _readBeside(
          write.source,
          write.name,
          fresh: fresh && attempt == 0,
          reopensLost: reopens && attempt == 0,
        );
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

  /// Why the last move of [key]'s card was refused, or why a save of its item is held, as the board names it; null
  /// without either.
  String? refusalOf(String key) => _cardRefusals[key]?.words ?? _heldWords(key);

  /// The words of a save the board holds that would move [key]'s item, by how the planner says it ended, with its
  /// reason; null without one.
  String? _heldWords(String key) {
    final id = key.startsWith('issue ') ? key.substring('issue '.length) : key;
    for (final held in heldSaves) {
      if (held.earlier || !held.changes.any((change) => change.target == id && change.field == 'state')) continue;
      return planningShown(switch (held.endingKnown) {
        // One that may stand is never said as not saved, or the person makes it again.
        'UNKNOWN' =>
          held.reason.isEmpty
              ? '$id may have been saved; the planner is reading the board again to tell.'
              : held.reason,
        'HELD' =>
          held.reason.isEmpty
              ? 'A save of $id waits for you; see Held saves.'
              : 'A save of $id waits for you: ${held.reason}',
        _ => held.reason.isEmpty ? '$id was not saved; see Held saves.' : '$id was not saved: ${held.reason}',
      });
    }
    return null;
  }

  /// What [key]'s card says of its move: being saved, as this window's move or as a save the planner's queue holds
  /// for its item; null without one.
  String? movingWords(String key) {
    if (_pending[key] case final move?) return move.lookedUp ? 'Looking up the save…' : 'Saving…';
    final id = key.startsWith('issue ') ? key.substring('issue '.length) : key;
    final queued = pendingSaves.any(
      (save) => save.changes.any((change) => change.target == id && change.field == 'state'),
    );
    return queued ? 'Saving…' : null;
  }

  /// The state [key]'s card stands in on [reply]: a story's, or an issue's on it or in no story; null where unknown.
  String? _stateOfKey(BoardSnapshot reply, String key) => key.startsWith('issue ')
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

  /// Takes back [key]'s refused move and says [words] on its card. Answers the words said.
  String _refuseCard(String key, String words) {
    _pending.remove(key);
    _dropQuestionsOf(key);
    _cardRefusals[key] = (words: words, state: snapshot == null ? null : _stateOfKey(snapshot!, key));
    return words;
  }

  void _reconcileMoves(BoardSnapshot reply) {
    if (!reply.complete || reply.revision.isEmpty) return;
    // A save answered too late waits on the board: it landed once the board shows it.
    final landed = <PendingMove>[];
    for (final entry in _pending.entries.toList()) {
      if (!entry.value.unanswered) continue;
      final reported = _reportedState(reply, entry.key, entry.value);
      // An issue's absence is known only where the board names the issues in no story too.
      if (reported == null && entry.value.isIssue && !reply.noStoryReported) {
        continue;
      }
      if (reported == null || reported == entry.value.to) {
        _pending.remove(entry.key);
        if (reported != null) landed.add(entry.value);
      }
    }
    if (!_pending.values.any((move) => move.unanswered)) {
      _unansweredDeadline?.cancel();
      _unansweredDeadline = null;
      if (landed.isNotEmpty) moveNotice = _savedNotice(landed);
    }
  }

  /// Ends the moves of this window whose saves the board shows ended: one the planner's queue no longer lists is
  /// written, once the board listed it or shows its card where it went, and one the board holds is said on its card
  /// and in the held saves. With [decisive], a board read whole after the save was queued, a save it lists nowhere
  /// ended too, as written and changed since; a board that names no pending saves decides nothing that way. A save the
  /// board does not show ended yet is read once past [readWait], at once without a watch; after that read, only a later
  /// board ends it.
  ///
  /// While the last read of the held saves failed, a save ended is not said as written, since it may be held.
  void _settleSaves({bool decisive = false}) {
    final board = snapshot;
    if (board == null) return;
    for (final save in board.pendingSaves) {
      _listedSaves.add(save.id);
    }
    final written = <PendingMove>[];
    var open = false;
    for (final entry in _pending.entries.toList()) {
      final move = entry.value;
      final save = move.save;
      if (save == null) continue;
      if (board.pendingSaves.any((each) => each.id == save)) {
        open = true;
        continue;
      }
      if (heldSaves.any((held) => held.id == save || held.folded.contains(save))) {
        // The held save's card and the card's own words say why; nothing of it is lost.
        _pending.remove(entry.key);
        continue;
      }
      // Ended only where a board shows it so: a board read after the answer, one that listed it before, one of a
      // revision other than the one shown at the answer that lists it nowhere, or one that came since the move was sent
      // and shows the card where it went; a planner that names no pending saves shows it by the card's place alone.
      if (decisive && board.pendingSavesReported) move.readSince = true;
      final shownEnded =
          move.readSince ||
          _listedSaves.contains(save) ||
          board.pendingSavesReported &&
              move.sentAt != null &&
              board.revision != move.sentAt &&
              _reportedState(board, entry.key, move) == move.to ||
          board.pendingSavesReported && move.answeredAt != null && board.revision != move.answeredAt ||
          !board.pendingSavesReported && _reportedState(board, entry.key, move) == move.to;
      // The held saves come from their own read: while the stream told a change of them that no read covers yet,
      // the save may be held, so it ends once that read is made.
      if (shownEnded && !_heldSavesStale) {
        _pending.remove(entry.key);
        written.add(move);
        // The save stands, yet the planner may have a note on it that nothing on the board tells.
        _noteOnce(tracker, project, save);
        continue;
      }
      open = true;
    }
    if (written.isNotEmpty) {
      if (_heldSavesReadFailure == null) _addNotice(_savedNotice(written));
      // The first board of a watch opened anew is judged against the board that showed these saves written.
      if (board.revision.isNotEmpty) _landed.add(board.revision);
    }
    if (!open) {
      _settleDeadline?.cancel();
      _settleDeadline = null;
      _settleTries = 0;
    } else if (!decisive && !_settleReading) {
      if (_settleNeedsRead) {
        // Without a watch, no board would bring the end; with one, a save it neither lists nor shows ended is read
        // on a stream opened anew all the same, so no card stays saving for ever.
        _awaitSettled(now: _watching == null && !reopening);
      } else {
        // The live stream lists every open save as pending, so it shows each one's end itself; a save held for hours,
        // as behind a tracker's limit, opens no stream anew meanwhile.
        _settleDeadline?.cancel();
        _settleDeadline = null;
      }
    }
  }

  /// Whether a save this window sent is open and the stream does not show its end by itself: no live stream stands,
  /// or the save is neither listed as pending on the board it shows nor shown ended.
  bool get _settleNeedsRead {
    if (_streamedBoard(tracker, project) == null) return true;
    final listed = {for (final save in snapshot?.pendingSaves ?? const <PendingSave>[]) save.id};
    return _pending.values.any((move) => move.save != null && !listed.contains(move.save));
  }

  /// Reads the board whole once past [readWait], or [now], while a save this window sent is neither listed nor shown
  /// ended.
  void _awaitSettled({bool now = false}) {
    if (_disposed || !_following || _settleDeadline != null && !now) return;
    _settleDeadline?.cancel();
    // Each read that left a save open doubles the wait before the next, up to sixteen times [readWait].
    final wait = now ? Duration.zero : readWait * (1 << (_settleTries < 4 ? _settleTries : 4));
    _settleDeadline = Timer(wait, () async {
      _settleDeadline = null;
      final source = tracker;
      final name = project;
      if (_disposed || !_following || !_pending.values.any((move) => move.save != null) || !_settleNeedsRead) return;
      _settleReading = true;
      try {
        // The window reads no board beside its stream: one that stands but missed the save's board is opened anew,
        // sharing a stream a write's own wait opened, and its first board is the whole board read after the save. A
        // stream that failed or ended is opened anew too, paced by this read's own growing wait. A board of another
        // revision streamed while the read ran supersedes it: the read is made once more. The held saves are read in
        // case an event was missed too.
        final streamed = _streamedBoard(source, name) != null;
        var shown = false;
        for (var attempt = 0; attempt < 2 && _sameBoard(source, name); attempt++) {
          shown = await _readBeside(source, name, fresh: streamed && attempt == 0, reopensLost: true);
          if (shown) break;
        }
        if (_sameBoard(source, name)) await _readHeldSaves();
        // Only a board read after the save, and shown, decides a save it lists nowhere as written.
        if (_sameBoard(source, name)) _settleSaves(decisive: shown);
      } catch (error) {
        if (_sameBoard(source, name)) _addProblem('Planning could not be read again: ${planningFailureWords(error)}');
      } finally {
        _settleReading = false;
      }
      // A save still open, after a read that failed too, is read again later, never left saving for ever.
      if (!_disposed &&
          _sameBoard(source, name) &&
          _pending.values.any((move) => move.save != null) &&
          _settleNeedsRead) {
        _settleTries++;
        _awaitSettled();
      }
      _changed();
    });
  }

  /// Whether only the board can still tell of [move]'s save, since the planner could not.
  static bool _waitsOnBoard(PendingMove move) => move.unanswered && !move.lookedUp;

  void _awaitUnanswered() {
    if (_disposed || _unansweredDeadline != null || !_pending.values.any(_waitsOnBoard)) return;
    _unansweredDeadline = Timer(unansweredWait, _unansweredTooLong);
  }

  void _unansweredTooLong() {
    _unansweredDeadline = null;
    // A save running now arms the deadline again when it ends.
    if (_disposed || saving) return;
    final late = _pending.entries.where((entry) => _waitsOnBoard(entry.value)).map((entry) => entry.key).toList();
    if (late.isEmpty) return;
    _giveUp(late);
  }

  /// Takes back the cards of [late], whose saves were not seen in time.
  void _giveUp(List<String> late) {
    final words = planningShown('The save of ${late.join(', ')} was not seen on the planning board. Move it again.');
    moveNotice = null;
    for (final key in late) {
      _refuseCard(key, words);
    }
    _addProblem(words);
    _changed();
  }

  static String _savedNotice(Iterable<PendingMove> moves) =>
      moves.every((move) => move.isIssue) ? 'Issue changes saved.' : 'Planning changes saved.';

  /// Ends the save or read under way.
  void _finishOperation({bool reconcile = true}) {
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
      unawaited(changeProject(queued.$1, queued.$2, bound: queued.$3));
      return;
    }
    if (_reopenQueued) unawaited(_reopen());
  }

  /// Sends the one move as its preview showed it, sending the preview's digest and its targets as seen. The planner
  /// takes it into its queue at once and answers the save's id; the board shows when it was written or held. A
  /// refusal at once takes the card back; one for a board changed meanwhile reads the board again and asks anew.
  ///
  /// The [runs] at work over it are stopped first, each as the person was shown it and for this very batch, so the
  /// planner stops nothing for a move it would refuse. A run that changed since is asked about anew, and no move goes
  /// out after a stop that failed.
  ///
  /// When the answer is lost, its card waits on the board and holds nothing else while the planner is asked what
  /// became of the save, which goes on after this returns.
  Future<void> _save(
    String key,
    Move move,
    MovePreview preview,
    String revision,
    TrackerSource source,
    String name, {
    bool confirmed = false,
    List<RunAtWork> runs = const [],
    String? starting,
  }) {
    final lost = Completer<void>();
    return Future.any([
      _saveToEnd(
        key,
        move,
        preview,
        revision,
        source,
        name,
        confirmed: confirmed,
        runs: runs,
        starting: starting,
        onLost: lost.complete,
      ),
      lost.future,
    ]);
  }

  Future<void> _saveToEnd(
    String key,
    Move move,
    MovePreview preview,
    String revision,
    TrackerSource source,
    String name, {
    required bool confirmed,
    required List<RunAtWork> runs,
    required String? starting,
    required void Function() onLost,
  }) async {
    final shown = _pending[key];
    shown?.sending = true;
    _changed();
    // A board that showed the move meanwhile took the card's move back already.
    var wasLost = false;
    bool ended() => wasLost && !identical(_pending[key], shown);
    void answered() {
      shown?.stopping = false;
      shown?.sending = false;
      shown?.lookedUp = false;
      shown?.unanswered = false;
    }

    final batch = Moves(moves: [move], seen: preview.targets.versions, digest: preview.digest, confirm: confirmed);
    final stopped = <String>[];
    // What a refusal leaves out: the tasks an earlier stop ended, and a stop nobody answered.
    String words(Object error) {
      final open = shown?.stopping == true && stopped.length < runs.length && SaveKeys.lost(error)
          ? ' The planner did not say whether it stopped the tasks of ${runs[stopped.length].story}; look at its work '
                'before you move it again.'
          : '';
      final ended = stopped.isEmpty ? '' : ' The tasks of ${stopped.join(', ')} were stopped.';
      return '${planningFailureWords(error)}$open$ended';
    }

    try {
      if (runs.isNotEmpty) {
        shown?.stopping = true;
        await work.stopFor(runs, batch, stopped.add);
        shown?.stopping = false;
      }
      if (starting != null) work.stopping(starting);
      shown?.sentAt = snapshot?.revision;
      // Confirmed and its tasks stopped, the move goes out whatever the board shows by now.
      final reply = await saveKeys.send(
        source: source,
        project: name,
        method: 'saveMoves',
        content: [move.toJson(), preview.targets.versions, preview.digest, confirmed],
        stands: () => _sameBoard(source, name) && !ended(),
        call: (requestKey) => source.saveMoves(
          name,
          batch.moves,
          batch.seen,
          digest: preview.digest,
          confirm: confirmed,
          requestKey: requestKey,
        ),
        // Whether it was written, waits or is held shows on the board by the save's id.
        stood: (state) => SaveQueued(save: state.id, items: const []),
        onLost: () {
          wasLost = true;
          shown?.sending = false;
          shown?.lookedUp = true;
          shown?.unanswered = true;
          onLost();
        },
      );
      answered();
      if (!_sameBoard(source, name)) return;
      if (ended()) return;
      final save = reply.save;
      if (save == null) {
        // Nothing to save: planning already shows the move, so the card stays where it was put.
        _pending.remove(key);
        _addNotice(planningShown('Planning already shows ${move.id} in ${move.to}.'));
        _changed();
        return;
      }
      shown?.save = save;
      shown?.answeredAt = snapshot?.revision;
      _settleSaves();
      _changed();
    } on SaveUntold catch (untold) {
      // Whatever the lost answer was, the move may stand: the board read again tells it, not a word of a failure.
      final unread = await _readForUntold(source, name);
      if (!_sameBoard(source, name) || ended()) return;
      answered();
      final read = unread == null ? 'Planning was read again' : 'Planning could not be read again: $unread';
      if (untold.kept) {
        // The planner may still write it, so its card waits for the board.
        shown?.unanswered = true;
        _addNotice(
          planningShown(
            'The planner cannot tell yet whether ${move.id} was moved to ${move.to}. '
            '${unread == null ? '$read.' : read} The card shows it as saved once planning does.',
          ),
        );
        _awaitUnanswered();
      } else {
        _pending.remove(key);
        _dropQuestionsOf(key);
        _addUntold(
          planningShown(
            'The planner cannot tell whether ${move.id} was moved to ${move.to}. '
            '${unread == null ? '$read:' : read} ${unread == null ? 'look' : 'Look'} where it stands before you move '
            'it again.',
          ),
        );
      }
      _changed();
    } on PlanningRefusal catch (error) {
      final detail = words(error);
      answered();
      if (!_sameBoard(source, name)) return;
      if (ended()) return;
      if (const {'ItemChanged', 'BasisIncomplete', 'PreviewChanged', 'RunChanged'}.contains(error.name)) {
        // Never saved unseen: the stream is opened anew, its first board taken, and the move previewed and asked
        // about anew.
        try {
          final reply = await _read(fresh: true);
          if (!_sameBoard(source, name)) return;
          _acceptNewest(reply.$1, reply.$2);
          if (!identical(_pending[key], shown)) return;
          final now = shown == null ? null : _reportedState(snapshot!, key, shown);
          if (shown != null && now == shown.to) {
            // Made elsewhere meanwhile: nothing is left to save, and nothing went wrong.
            _pending.remove(key);
            _addNotice(planningShown('Planning already shows ${move.id} in $now.'));
            _changed();
            return;
          }
          if (shown == null || now != shown.from) {
            _addProblem(
              _refuseCard(
                key,
                planningShown('Planning changed: ${move.id} now stands in ${now ?? 'no state'}; it was not moved.'),
              ),
            );
            _changed();
            return;
          }
          await _preview(key, move, snapshot!.revision, source, name, again: true);
        } catch (readError) {
          if (!_sameBoard(source, name)) return;
          _addProblem(
            _refuseCard(key, planningShown('${move.id} was not moved: $detail\n${planningFailureWords(readError)}')),
          );
          _changed();
        }
        return;
      }
      moveRefusal = error;
      _keepRefusal(error, action: true);
      final corrects = shown?.corrects != null;
      if (identical(_pending[key], shown)) {
        _addProblem(
          _refuseCard(
            key,
            planningShown(corrects ? '${move.id} was not set right: $detail' : '${move.id} was not moved: $detail'),
          ),
        );
      } else {
        _addProblem(planningShown('${move.id} was not moved: $detail'));
      }
      if (error.name == 'NotYetBuilt' || error.name == 'NotOffered') unavailableActions['SaveMoves'] = detail;
      _changed();
      // A refused correction reads the board again, since the warning it set right may have changed or gone.
      if (corrects) {
        try {
          final reply = await _read(fresh: true);
          if (_sameBoard(source, name)) _acceptNewest(reply.$1, reply.$2, reconcile: false);
        } catch (readError) {
          if (_sameBoard(source, name)) moveProblem = '$moveProblem\n${planningFailureWords(readError)}';
        }
        _changed();
      }
    } catch (error) {
      final detail = words(error);
      answered();
      if (_sameBoard(source, name) && !ended()) {
        _keepRefusal(error, action: true);
        final said = planningShown('${move.id} was not moved: $detail');
        _addProblem(identical(_pending[key], shown) ? _refuseCard(key, said) : said);
        _changed();
      }
    }
  }
}

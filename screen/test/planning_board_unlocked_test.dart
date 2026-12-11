import 'dart:async';

import 'package:fake_async/fake_async.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/planning.dart';

import 'support/fake_planning.dart';
import 'support/fake_time.dart';

/// A source whose watches, saves and story reads the test holds and answers one by one.
class _Source extends FakePlanningSource {
  _Source([Map<String, dynamic>? board]) : super(board ?? _counted());

  final watches = <StreamController<PlanningSnapshot>>[];
  Completer<void>? saveHeld;
  Object? saveFailure;
  Completer<void>? refreshHeld;

  /// While set, the workflow read answers only once the test completes it.
  Completer<void>? workflowHeld;

  /// While set, cancelling a watch ends only once the test completes it.
  Completer<void>? cancelHeld;
  Object? watchFailure;

  /// The held saves dropped, in order.
  final dropped = <String>[];
  int storyReads = 0;

  /// Whether a save of moves or of a story's list is shown on the newest watch before it answers, as the planner
  /// shows it.
  bool shows = true;

  /// While set, each story read takes its reply at once, as the planner read it then, and answers it only once the
  /// test completes the read's own hold in [heldReads].
  bool holdReads = false;
  final heldReads = <Completer<void>>[];

  /// Every story list asked of it: the story, its issues and the revision.
  final lists = <(String, List<String>, String)>[];

  /// While set, the issues in no story are answered at this revision, as a planner whose list is behind its board.
  String? listedAt;

  /// The moves whose preview the planner refuses as not allowed, by id.
  final Set<String> notAllowed = {};

  /// The moves whose own preview, of the move alone, finds the board moved on unseen to r9 first, their item changed as
  /// another person's change would, by id.
  final Set<String> movesOnAtPreviewOf = {};

  /// The refusal each move's save answers with, by id; the preview takes it.
  final Map<String, String> refusedAtSave = {};

  @override
  Future<PlanningMovePreview> previewMoves(String project, List<PlanningMove> moves) {
    if (moves.any((move) => notAllowed.contains(move.id))) {
      return Future.error(PlanningRefusal('MoveNotAllowed', {}, '${moves.first.id} may not go there.'));
    }
    // At the move's own preview in its turn, not at a preview of the queue that asks about it early.
    if (moves.length == 1 && movesOnAtPreviewOf.remove(moves.single.id)) {
      board = _changedElsewhere(board, moves.single.id);
    }
    return super.previewMoves(project, moves);
  }

  @override
  Future<PlanIssueList> listIssues(String project) async => PlanIssueList.from({
    'revision': listedAt ?? board['revision'],
    'issues': [
      for (final issue in (board['issues'] as List? ?? const []).cast<Map<String, dynamic>>())
        {...issue, 'version': mockItemVersion(issue)},
    ],
  });

  PlanningSnapshot get shown => versioned(board);

  /// Sends the board as the planner holds it now on the newest watch.
  void send() => watches.last.add(shown);

  @override
  Stream<PlanningSnapshot> watchStories(String project) {
    if (watchFailure case final failure?) throw failure;
    final watch = StreamController<PlanningSnapshot>(
      sync: true,
      // A future of the running zone, so that cancelling a watch under fake time ends there.
      onCancel: () => cancelHeld?.future ?? Future<void>.value(),
    );
    watches.add(watch);
    return watch.stream;
  }

  @override
  Future<PlanningSaveQueued> saveMoves(
    String project,
    List<PlanningMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
  }) async {
    if (saveHeld case final held?) await held.future;
    if (saveFailure case final failure?) {
      saves.add((project, moves, board['revision'] as String));
      throw failure;
    }
    if (refusedAtSave.remove(moves.single.id) case final name?) {
      saves.add((project, moves, board['revision'] as String));
      throw PlanningRefusal(name, {}, '${moves.single.id} was refused at its save.');
    }
    final saved = await super.saveMoves(project, moves, seen, digest: digest, confirm: confirm);
    if (shows) send();
    return saved;
  }

  @override
  Future<String?> refreshProject(String project) async {
    if (refreshHeld case final held?) await held.future;
    return super.refreshProject(project);
  }

  @override
  Future<PlanningSnapshot> stories(String project) async {
    storyReads++;
    final reply = await super.stories(project);
    if (holdReads) {
      final held = Completer<void>();
      heldReads.add(held);
      await held.future;
    }
    return reply;
  }

  @override
  Future<void> dropSave(String project, String save) async {
    dropped.add(save);
    board = {
      ...board,
      'heldSaves': [
        for (final held in (board['heldSaves'] as List).cast<Map<String, dynamic>>())
          if (held['id'] != save) held,
      ],
    };
    if (shows) send();
  }

  @override
  Future<PlanningSnapshot> planningWorkflow(String project) async {
    if (workflowHeld case final held?) await held.future;
    return PlanningSnapshot.from({
      'states': board['states'],
      'phases': board['phases'],
      'faults': board['faults'] ?? <Object>[],
    });
  }

  @override
  Future<String> setStoryIssues(String project, String story, List<String> issues, Map<String, String> seen) async {
    lists.add((story, List.of(issues), board['revision'] as String));
    board = applyPlanningStoryIssues(board, story, issues, seen);
    if (shows) send();
    return board['revision'] as String;
  }

  @override
  Future<PlanStoryDetail> getStory(String project, String story) async =>
      PlanStoryDetail.from({'story': mockPlanningStory(board, story), 'revision': board['revision']});

  @override
  Future<PlanIssueList> listStoryIssues(String project, String story) async =>
      PlanIssueList.from({'issues': mockPlanningStory(board, story)!['issues'], 'revision': board['revision']});
}

/// [board] moved on to r9 with the story or issue [id] changed, as another person's change would leave it.
Map<String, dynamic> _changedElsewhere(Map<String, dynamic> board, String id) {
  Map<String, dynamic> changed(Map<String, dynamic> item) =>
      item['id'] == id ? {...item, 'title': 'Changed elsewhere'} : item;
  return {
    ...board,
    'revision': 'r9',
    'stories': [
      for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
        changed({
          ...story,
          if (story['issues'] case final List<dynamic> issues)
            'issues': [for (final issue in issues.cast<Map<String, dynamic>>()) changed(issue)],
        }),
    ],
    if (board['issues'] case final List<dynamic> issues)
      'issues': [for (final issue in issues.cast<Map<String, dynamic>>()) changed(issue)],
  };
}

/// The small board with its open-work figures, so the counts are known.
Map<String, dynamic> _counted() => {
  ...smallBoard(),
  'open': _open(2),
  'stories': [
    for (final story in (smallBoard()['stories'] as List).cast<Map<String, dynamic>>()) {...story, 'open': _open(1)},
  ],
};

/// The counted board with an issue in no story and one outside the workflow.
Map<String, dynamic> _wide() {
  final counted = _counted();
  final stories = (counted['stories'] as List).cast<Map<String, dynamic>>();
  return {
    ...counted,
    'stories': [stories.first, stories.last],
    'issues': [
      {
        'id': 'repo#900',
        'repository': 'repo',
        'title': 'Work in no story',
        'state': 'Backlog',
        'blockedBy': <String>[],
        'worker': 'AGENT',
      },
    ],
  };
}

Map<String, dynamic> _open(int left) => {
  'states': [
    {'name': 'Backlog', 'issues': left},
  ],
  'blocked': 0,
  'sizes': <Object>[],
  'unsized': left,
  'left': left,
  'minutes': null,
  'unestimated': left,
  'review': 0,
};

/// One save the planner holds for the person.
List<Map<String, dynamic>> _held() => [
  {
    'id': 'held-1',
    'saves': ['held-1'],
    'reason': 'I2 was changed elsewhere since it was read.',
    'changes': <Object>[],
    'tries': <Object>[],
    'run': false,
    'earlier': false,
    'resendable': true,
    'commands': <Object>[],
  },
];

Future<void> _turns() async {
  for (var turn = 0; turn < 10; turn++) {
    await Future<void>.delayed(Duration.zero);
  }
}

/// A source and the board on it, whose watch has not yet been given its first board.
(_Source, PlanningBoard) _watched({Map<String, dynamic>? data, Duration? readWait}) {
  final source = _Source(data);
  final board = readWait == null ? PlanningBoard(source, 'demo') : PlanningBoard(source, 'demo', readWait: readWait);
  addTearDown(() {
    if (!board.disposed) board.dispose();
  });
  return (source, board);
}

void _answered(PlanningBoard board) {
  expect(board.live, isTrue, reason: 'the watch answered');
  expect(board.snapshot?.open, isNotNull, reason: 'the board came with its figures');
}

Future<(_Source, PlanningBoard)> _liveBoard({Map<String, dynamic>? data, Duration? readWait}) async {
  final (source, board) = _watched(data: data, readWait: readWait);
  source.send();
  await _turns();
  _answered(board);
  return (source, board);
}

/// A live board under fake time, which only [FakeAsync.elapse] and [turns] move on.
(_Source, PlanningBoard) _liveFake(FakeAsync async, {Map<String, dynamic>? data, Duration? readWait}) {
  final (source, board) = _watched(data: data, readWait: readWait);
  source.send();
  turns(async);
  _answered(board);
  return (source, board);
}

/// A board whose watch failed, so only a Reload makes it take moves again.
Future<(_Source, PlanningBoard)> _downBoard({Map<String, dynamic>? data, Duration? readWait}) async {
  final (source, board) = await _liveBoard(data: data, readWait: readWait);
  source.watches.last.addError(const PlanningRefusal('Unreachable', {}, 'The planner stopped answering.'));
  await _turns();
  expect(board.live, isFalse, reason: 'the watch failed');
  return (source, board);
}

/// A failed board under fake time, whose Reload has opened its watch anew and been answered by nothing yet.
(_Source, PlanningBoard) _reopenedFake(FakeAsync async, {Duration? readWait}) {
  final (source, board) = _liveFake(async, readWait: readWait);
  source.watches.last.addError(const PlanningRefusal('Unreachable', {}, 'The planner stopped answering.'));
  turns(async);
  expect(board.live, isFalse, reason: 'the watch failed');
  source.refreshHeld = Completer<void>();
  unawaited(board.reloadPlanning());
  turns(async);
  expect(board.reopening, isTrue, reason: 'the Reload runs');
  source.refreshHeld!.complete();
  turns(async);
  expect(source.watches, hasLength(2), reason: 'the watch opened anew and sent nothing yet');
  return (source, board);
}

/// Starts a Reload of a failed watch whose fetch the test holds, so the board is reopening.
Future<void> _reloadHeld(_Source source, PlanningBoard board) async {
  source.refreshHeld = Completer<void>();
  unawaited(board.reloadPlanning());
  await _turns();
  expect(board.reopening, isTrue, reason: 'the Reload runs');
}

bool _figuresShown(PlanningBoard board) => planningFiguresKnown(board) && board.snapshot?.open != null;

/// Where story [id] stands, as the board shows it: a move sent shows on its card at once.
String? _stateOf(PlanningBoard board, String id) =>
    switch (board.stories.where((story) => story.id == id).firstOrNull) {
      final story? => board.displayedState(story),
      null => null,
    };

void main() {
  // Harm: the watch fails while a slow save runs, the save's end is skipped, and the board stays locked for good.
  test('a save that answers after its watch failed still ends and shows its move', () async {
    final (source, board) = await _liveBoard();
    source.saveHeld = Completer<void>();
    unawaited(board.move('S1', 'Finished'));
    await _turns();
    expect(board.sendsMoves, isTrue, reason: 'the move is being sent');
    source.watches.last.addError(const PlanningRefusal('Unreachable', {}, 'The planner stopped answering.'));
    await _turns();
    source.saveHeld!.complete();
    await _turns();
    expect(board.sendsMoves, isFalse, reason: 'the planner answered');
    expect(board.pending, isEmpty, reason: 'its move is no longer in flight');
    expect(_stateOf(board, 'S1'), 'Finished', reason: 'the saved move is shown');
  });

  // Harm: a save whose watch fails before it showed the save holds the moves queued behind it until the deadline,
  // although no board can come any more.
  test('a save whose watch fails while it waits for its board is read whole at once', () async {
    final (source, board) = await _liveBoard();
    source.shows = false;
    await board.move('S1', 'Finished');
    expect(source.storyReads, 0, reason: 'the watch may still bring the board');
    source.watches.last.addError(const PlanningRefusal('Unreachable', {}, 'The planner stopped answering.'));
    await _turns();
    expect(source.storyReads, 1, reason: 'no watch is left to bring it');
    expect(board.snapshot?.revision, 'r2');
    expect(_stateOf(board, 'S1'), 'Finished');
  });

  // Harm: a Reload's read of the story list holds every move and blanks the counts for as long as the planner reads.
  // The Reload's late read of the older revision must also never replace the board saved meanwhile.
  test('a drag during a Reload\'s read is saved and the known counts stay', () async {
    final (source, board) = await _liveBoard();
    source.holdReads = true;
    unawaited(board.reloadPlanning());
    await _turns();
    expect(source.heldReads, hasLength(1), reason: 'the Reload read the story list at r1 and waits');
    expect(_figuresShown(board), isTrue, reason: 'the counts known stay while it reads');
    unawaited(board.move('S1', 'Finished'));
    await _turns();
    expect(source.saves, hasLength(1), reason: 'the drag was saved during the read');
    expect(board.saving, isFalse, reason: 'the save ended');
    expect(board.snapshot?.revision, 'r2', reason: 'the saved revision is shown');
    expect(_stateOf(board, 'S1'), 'Finished', reason: 'the saved move is shown');
    expect(_figuresShown(board), isTrue, reason: 'the counts known stay');
    expect(source.heldReads, hasLength(1), reason: 'the save itself reads nothing: the watch showed it');
    source.holdReads = false;
    source.heldReads.single.complete();
    await _turns();
    expect(board.snapshot?.revision, 'r2', reason: 'the Reload\'s late read of r1 never replaces r2');
    expect(_stateOf(board, 'S1'), 'Finished', reason: 'the Reload\'s late read never takes the move back');
  });

  // Harm: a save whose board the watch has yet to bring keeps the board locked until it comes.
  test('a save the watch has yet to show ends at once and the next drag is saved', () async {
    final (source, board) = await _liveBoard();
    source.shows = false;
    unawaited(board.move('S1', 'Finished'));
    await _turns();
    expect(source.saves, hasLength(1), reason: 'the move was saved');
    expect(board.saving, isFalse, reason: 'the save ended before the watch showed it');
    expect(board.holdsMoves, isFalse);
    expect(_stateOf(board, 'S1'), 'Finished', reason: 'the saved move is shown');
    unawaited(board.move('S2', 'Finished'));
    await _turns();
    expect(source.saves, hasLength(2), reason: 'the next drag was saved');
    source.send();
    await _turns();
    expect(board.saving, isFalse);
    expect(board.snapshot?.revision, 'r3', reason: 'the watch\'s board after the second save is the board shown');
    expect(_stateOf(board, 'S1'), 'Finished');
    expect(_stateOf(board, 'S2'), 'Finished');
    expect(source.storyReads, 0, reason: 'nothing was read beside the watch');
  });

  // Harm: a change of a story's list whose board the watch has yet to bring keeps the board locked until it comes.
  test('a story-list change the watch has yet to show ends at once and moves are taken', () async {
    final (source, board) = await _liveBoard(data: _wide());
    expect(board.noStory.map((issue) => issue.id), ['repo#900']);
    source.shows = false;
    unawaited(board.hangIssue('repo#900', 'S1'));
    await _turns();
    expect(source.lists, hasLength(1), reason: 'the change was saved');
    expect(board.saving, isFalse, reason: 'the change ended before the watch showed it');
    expect(board.holdsMoves, isFalse, reason: 'moves are taken meanwhile');
    expect(board.moveNotice, 'Issue changes saved.');
    source.send();
    await _turns();
    expect(board.snapshot?.revision, 'r1:issues', reason: 'the watch\'s board after the change is shown');
    expect(board.stories.first.issues.map((issue) => issue.id), ['I1', 'repo#900']);
    expect(board.noStory, isEmpty);
    expect(source.storyReads, 0, reason: 'nothing was read beside the watch');
  });

  // Harm: a save that only the window stopped waiting for blanks every count and locks the other cards (the 2-minute
  // write timeout against a planner retrying GitHub's 502s).
  // A move of another card is sent at once meanwhile.
  test('a save that timed out keeps the counts known and the other cards take moves', () async {
    final (source, board) = await _liveBoard();
    source.saveFailure = const PlanningRefusal('TimedOut', {}, 'The planner did not answer in time.');
    await board.move('S1', 'Finished');
    expect(board.pending['S1']?.unanswered, isTrue, reason: 'the save may still land');
    expect(board.saving, isFalse, reason: 'the window stopped waiting');
    expect(_figuresShown(board), isTrue, reason: 'the counts known stay');
    source.saveFailure = null;
    await board.move('S2', 'Finished');
    await _turns();
    expect(source.saves, hasLength(2), reason: 'another card\'s drag was sent at once');
    expect(_stateOf(board, 'S2'), 'Finished');
    // The late save lands: the planner's board shows S1 moved, at a revision of its own.
    final stories = (source.board['stories'] as List).cast<Map<String, dynamic>>();
    source.board = {
      ...source.board,
      'revision': 'r5',
      'stories': [
        {
          ...stories.first,
          'state': 'Finished',
          'issues': [
            for (final issue in (stories.first['issues'] as List).cast<Map<String, dynamic>>())
              {...issue, 'state': 'Finished'},
          ],
        },
        stories.last,
      ],
    };
    source.send();
    await _turns();
    expect(board.pending.containsKey('S1'), isFalse, reason: 'the late save landed');
    expect(_stateOf(board, 'S1'), 'Finished');
  });

  // Harm: a Reload asked for while a move is sent loses the move's end, or waits for the planner's answer to it.
  test('a Reload whose watch opens anew while a move is sent opens at once and keeps its move', () async {
    final (source, board) = await _downBoard();
    await _reloadHeld(source, board);
    source.saveHeld = Completer<void>();
    unawaited(board.move('S1', 'Finished'));
    await _turns();
    expect(board.sendsMoves, isTrue, reason: 'the move made during the Reload is being sent');
    source.refreshHeld!.complete();
    await _turns();
    expect(source.watches, hasLength(2), reason: 'a move sent holds no watch opened anew');
    source.saveHeld!.complete();
    await _turns();
    expect(board.sendsMoves, isFalse, reason: 'the planner answered');
    expect(_stateOf(board, 'S1'), 'Finished', reason: 'its move is shown');
    source.send();
    await _turns();
    expect(board.live, isTrue, reason: 'live again');
    expect(_stateOf(board, 'S1'), 'Finished', reason: 'the move is kept by the new watch\'s board');
  });

  // Harm: a move on the board shown during a Reload is saved blind over a newer board.
  test('a move during a Reload against a revision the planner moved past is refused as stale', () async {
    final (source, board) = await _downBoard();
    await _reloadHeld(source, board);
    source.board = _changedElsewhere(source.board, 'S1');
    await board.move('S1', 'Finished');
    expect(source.saves, isEmpty, reason: 'nothing was saved');
    expect(board.moveProblem, contains('Planning changed'), reason: 'the stale move is said');
    source.refreshHeld!.complete();
  });

  group('a Reload\'s reopening ends', () {
    // Harm: a board whose reopen ended keeps taking moves against a watch that no longer brings anything.
    test('when the new watch fails', () async {
      final (source, board) = await _downBoard();
      await _reloadHeld(source, board);
      source.refreshHeld!.complete();
      await _turns();
      source.watches.last.addError(const PlanningRefusal('Unreachable', {}, 'Down again.'));
      await _turns();
      expect(board.reopening, isFalse);
      expect(board.takesMoves, isFalse);
    });

    test('when the new watch ends', () async {
      final (source, board) = await _downBoard();
      await _reloadHeld(source, board);
      source.refreshHeld!.complete();
      await _turns();
      await source.watches.last.close();
      await _turns();
      expect(board.reopening, isFalse);
      expect(board.takesMoves, isFalse);
    });

    test('when the watch cannot be opened', () async {
      final (source, board) = await _downBoard();
      await _reloadHeld(source, board);
      source.watchFailure = const PlanningRefusal('Unreachable', {}, 'No planner.');
      source.refreshHeld!.complete();
      await _turns();
      expect(board.reopening, isFalse);
      expect(board.takesMoves, isFalse);
    });

    test('when another project is shown', () async {
      final (source, board) = await _downBoard();
      await _reloadHeld(source, board);
      await board.changeProject(source, 'other');
      expect(board.reopening, isFalse);
      expect(board.takesMoves, isFalse);
      source.refreshHeld!.complete();
      await _turns();
      expect(board.reopening, isFalse, reason: 'the old project\'s fetch reopens nothing');
    });

    test('when the board is closed', () async {
      final source = _Source();
      final board = PlanningBoard(source, 'demo');
      source.send();
      await _turns();
      source.watches.last.addError(const PlanningRefusal('Unreachable', {}, 'Down.'));
      await _turns();
      await _reloadHeld(source, board);
      board.dispose();
      expect(board.reopening, isFalse);
      source.refreshHeld!.complete();
    });
  });

  // Harm: a move made in one project is saved or shown on another project's board.
  test('a move in flight when another project is chosen is never shown on that project', () async {
    final (source, board) = await _liveBoard();
    source.saveHeld = Completer<void>();
    unawaited(board.move('S1', 'Finished'));
    await _turns();
    unawaited(board.changeProject(source, 'other'));
    await _turns();
    expect(board.project, 'other', reason: 'a move sent holds no switch: the planner writes it all the same');
    source.saveHeld!.complete();
    await _turns();
    expect(board.pending, isEmpty, reason: 'no move of demo is carried over');
    expect(source.saves.where((save) => save.$1 == 'other'), isEmpty, reason: 'nothing of demo was saved on other');
  });

  // Harm: the watch fails while a story action waits for the planner, and the action never ends: every further
  // action waits for good. A Reload asked for meanwhile opens the watch only once the action ended.
  test('a story action that answers after its watch failed and a Reload was asked ends', () async {
    final (source, board) = await _liveBoard();
    source.priorityHeld = Completer<void>();
    unawaited(board.setPriority('S1', 'Low'));
    await _turns();
    expect(board.actionBusy, isTrue, reason: 'the priority waits for the planner');
    source.watches.last.addError(const PlanningRefusal('Unreachable', {}, 'The planner stopped answering.'));
    await _turns();
    unawaited(board.reloadPlanning());
    await _turns();
    expect(source.watches, hasLength(1), reason: 'the reopen waits for the action');
    source.priorityHeld!.complete();
    await _turns();
    expect(board.actionBusy, isFalse, reason: 'the action ended');
    expect(board.pendingPriorities, {'S1': 'Low'}, reason: 'the answered priority waits for a board to carry it');
    expect(source.watches, hasLength(2), reason: 'the watch opened anew once the action ended');
    source.send();
    await _turns();
    expect(board.live, isTrue);
    expect(board.pendingPriorities, isEmpty, reason: 'the new board carries it');
    expect(board.stories.first.priority, 'Low');
  });

  // Harm: a save lands while the watch opens anew, its wait ends on the deadline's read, and the new watch's first
  // board, which the planner read before the save, then takes the move back for good.
  test(
    'the first board of a watch opened anew, read before a save, is read again after it',
    () => fakeAsync((async) {
      final (source, board) = _reopenedFake(async, readWait: const Duration(milliseconds: 40));
      final before = source.shown;
      source.shows = false;
      unawaited(board.move('S1', 'Finished'));
      turns(async);
      async.elapse(const Duration(milliseconds: 41));
      turns(async);
      expect(source.storyReads, 1, reason: 'the deadline read the board');
      expect(board.snapshot?.revision, 'r2');
      source.watches.last.add(before);
      turns(async);
      expect(source.storyReads, 2, reason: 'the older first board is read again');
      expect(board.snapshot?.revision, 'r2');
      expect(_stateOf(board, 'S1'), 'Finished', reason: 'the saved move stays');
    }),
  );

  // Harm: a board of another revision streams while the read after a save's deadline runs, the read's answer is
  // dropped as older than it, and the save's wait ends with the board left on the other revision for good.
  test(
    'a board of another revision streamed while the deadline\'s read runs is followed by one more read',
    () => fakeAsync((async) {
      final (source, board) = _liveFake(async, readWait: const Duration(milliseconds: 40));
      final other = versioned({...source.board, 'revision': 'r1b'});
      source.shows = false;
      unawaited(board.move('S1', 'Finished'));
      turns(async);
      expect(_stateOf(board, 'S1'), 'Finished');
      source.holdReads = true;
      async.elapse(const Duration(milliseconds: 41));
      turns(async);
      expect(source.heldReads, hasLength(1), reason: 'the deadline\'s read waits');
      source.watches.last.add(other);
      turns(async);
      expect(board.snapshot?.revision, 'r1b', reason: 'the watch\'s board is the newest shown');
      source.heldReads.first.complete();
      turns(async);
      expect(source.heldReads, hasLength(2), reason: 'the read the board superseded is made once more');
      source.heldReads.last.complete();
      turns(async);
      expect(board.snapshot?.revision, 'r2', reason: 'the board of the save ends on the revision it saved');
      expect(_stateOf(board, 'S1'), 'Finished');
    }),
  );

  // Harm: a read of the board beside the watch carries no held saves, the lock or the unlisted issues, and wipes the
  // ones the last whole board named.
  test('a read of the board beside the watch keeps the held saves the watch named', () async {
    final (source, board) = await _liveBoard(data: {..._counted(), 'heldSaves': _held()});
    expect(board.heldSaves.map((held) => held.id), ['held-1']);
    await board.reload();
    await _turns();
    expect(source.storyReads, 1, reason: 'the board was read beside the watch');
    expect(board.heldSaves.map((held) => held.id), ['held-1'], reason: 'the read names none, so the board\'s stand');
  });

  // Harm: a held save dropped shows only on the stream's board; a read beside the watch cannot name the held saves, so
  // the deadline reads the board and the dropped save stays shown.
  test(
    'a dropped save the watch did not show opens the watch anew once, and reads nothing',
    () => fakeAsync((async) {
      final (source, board) = _liveFake(
        async,
        data: {..._counted(), 'heldSaves': _held()},
        readWait: const Duration(milliseconds: 40),
      );
      source.shows = false;
      unawaited(board.dropSave('held-1'));
      turns(async);
      expect(source.dropped, ['held-1']);
      expect(board.heldSaves, hasLength(1), reason: 'the watch has until the deadline');
      async.elapse(const Duration(milliseconds: 41));
      turns(async);
      expect(source.watches, hasLength(2), reason: 'the watch was opened anew');
      expect(source.storyReads, 0, reason: 'a read beside the watch cannot name the held saves');
      source.send();
      turns(async);
      expect(board.heldSaves, isEmpty, reason: 'the new watch\'s board names none');
      async.elapse(const Duration(milliseconds: 200));
      turns(async);
      expect(source.watches, hasLength(2), reason: 'opened once');
      expect(source.storyReads, 0);
    }),
  );

  // Harm: a project chosen while the old watch still cancels leaves a save's deadline to read the old project, or its
  // writes to tell the board of the new project a state of the old.
  test(
    'a project chosen while the old watch is cancelled ends the waiting saves before it',
    () => fakeAsync((async) {
      final (source, board) = _liveFake(async, readWait: const Duration(milliseconds: 40));
      source.shows = false;
      unawaited(board.move('S1', 'Finished'));
      turns(async);
      expect(source.saves, hasLength(1));
      source.cancelHeld = Completer<void>();
      unawaited(board.changeProject(_Source(), 'other'));
      turns(async);
      async.elapse(const Duration(milliseconds: 200));
      turns(async);
      expect(source.storyReads, 0, reason: 'no deadline reads the old project once another is chosen');
      source.cancelHeld!.complete();
      turns(async);
      expect(board.project, 'other');
    }),
  );

  group('a Reload\'s read', () {
    // Harm: a Reload clears the word of a move refused while it read, so the person never learns it was not made.
    test('keeps the word of a move refused while it read', () async {
      final (source, board) = await _liveBoard();
      source.holdReads = true;
      unawaited(board.reloadPlanning());
      await _turns();
      await board.moveIssue('NOPE', 'Review');
      expect(board.moveProblem, contains('NOPE was not moved'));
      source.heldReads.single.complete();
      await _turns();
      expect(board.moveProblem, contains('NOPE was not moved'), reason: 'the Reload\'s read did not see it');
    });

    // Harm: a Reload whose read was not shown clears the words of the board that stands.
    test('whose board is not shown clears nothing', () async {
      final (source, board) = await _liveBoard();
      await board.moveIssue('NOPE', 'Review');
      source.holdReads = true;
      unawaited(board.reloadPlanning());
      await _turns();
      source.board = {...source.board, 'revision': 'r7'};
      source.send();
      await _turns();
      source.heldReads.single.complete();
      await _turns();
      expect(board.snapshot?.revision, 'r7', reason: 'the streamed board is newer than the Reload\'s read');
      expect(board.moveProblem, contains('NOPE was not moved'), reason: 'the read was not shown');
    });

    // Harm: a Reload shows a fault the planner mended, or misses a workflow changed at the store.
    test('reads the workflow, so a mended fault and a changed workflow show', () async {
      final faulty = {
        ..._counted(),
        'faults': ['GitHub asked to wait.'],
      };
      final (source, board) = await _liveBoard(data: faulty);
      expect(board.problem, contains('GitHub asked to wait.'));
      source.board = {
        ..._counted(),
        'faults': <Object>[],
        'states': [
          ...(_counted()['states'] as List),
          {'name': 'Parked', 'kind': 'WAITING'},
        ],
        'phases': [
          ...(_counted()['phases'] as List),
          {
            'name': 'Aside',
            'states': ['Parked'],
          },
        ],
      };
      await board.reloadPlanning();
      await _turns();
      expect(board.problem, isNull, reason: 'the mended fault is gone');
      expect(board.states.map((state) => state.name), contains('Parked'), reason: 'the changed workflow shows');
    });

    // Harm: a Reload's read that hangs holds every later Reload for good.
    test(
      'that hangs ends at the read timeout, and a later Reload reads again',
      () => fakeAsync((async) {
        final (source, board) = _liveFake(async, readWait: const Duration(milliseconds: 50));
        source.holdReads = true;
        unawaited(board.reloadPlanning());
        turns(async);
        async.elapse(const Duration(milliseconds: 49));
        expect(board.moveProblem, isNull, reason: 'the read has until its timeout');
        async.elapse(const Duration(milliseconds: 2));
        turns(async);
        expect(board.moveProblem, contains('did not answer'), reason: 'the hung read is said');
        source.holdReads = false;
        unawaited(board.reloadPlanning());
        turns(async);
        expect(source.storyReads, 2, reason: 'the later Reload read again');
      }),
    );
  });

  group('a stale revision while a Reload runs reads the board again', () {
    // Harm: a move refused as stale while the planner fetches leaves the older board shown, and every move on it is
    // refused again.
    test('while the planner fetches', () async {
      final (source, board) = await _liveBoard();
      source.refreshHeld = Completer<void>();
      unawaited(board.reloadPlanning());
      await _turns();
      expect(board.fetching, isTrue);
      source.board = _changedElsewhere(source.board, 'S1');
      await board.move('S1', 'Finished');
      expect(source.saves, isEmpty, reason: 'nothing was saved');
      expect(board.moveProblem, contains('Planning changed'));
      expect(board.snapshot?.revision, 'r9', reason: 'the board was read again');
      source.refreshHeld!.complete();
      await _turns();
    });

    test('while its read runs', () async {
      final (source, board) = await _liveBoard();
      source.holdReads = true;
      unawaited(board.reloadPlanning());
      await _turns();
      expect(source.heldReads, hasLength(1), reason: 'the Reload\'s read of r1 waits');
      source.holdReads = false;
      source.board = _changedElsewhere(source.board, 'S1');
      await board.move('S1', 'Finished');
      expect(board.moveProblem, contains('Planning changed'));
      expect(board.snapshot?.revision, 'r9', reason: 'the board was read again');
      source.heldReads.single.complete();
      await _turns();
      expect(board.snapshot?.revision, 'r9', reason: 'the Reload\'s older read never replaces it');
    });
  });

  group('while a Reload opens the watch anew, the board shown takes', () {
    // Harm: a board whose watch opens anew refuses a move of each kind, or saves it against another revision.
    test('an issue move', () async {
      final (source, board) = await _downBoard(data: _wide());
      await _reloadHeld(source, board);
      await board.moveIssue('I1', 'Review');
      expect(source.saves.single.$3, 'r1', reason: 'saved against the revision shown');
      source.refreshHeld!.complete();
    });

    test('a change of a story\'s list', () async {
      final (source, board) = await _downBoard(data: _wide());
      await _reloadHeld(source, board);
      await board.hangIssue('repo#900', 'S1');
      expect(source.lists.single.$3, 'r1', reason: 'saved against the revision shown');
      source.refreshHeld!.complete();
    });

    // Harm: the story's page refuses issue moves the board takes.
    test('an issue move from the story\'s page', () async {
      final (source, board) = await _downBoard(data: _wide());
      await _reloadHeld(source, board);
      final detail = PlanningDetail(board, 'S1', null);
      addTearDown(detail.dispose);
      await _turns();
      expect(detail.moveUnavailable, isNull);
      source.refreshHeld!.complete();
    });
  });

  // Harm: a card's refusal stands on a card the board shows elsewhere since, or goes with another card's change.
  test('a card\'s refusal goes once the board shows the card elsewhere', () async {
    final (source, board) = await _liveBoard();
    source.notAllowed.add('S2');
    await board.move('S2', 'Finished');
    expect(board.refusalOf('S2'), contains('may not go there'));
    source.board = {...source.board, 'revision': 'r4'};
    source.send();
    await _turns();
    expect(board.refusalOf('S2'), isNotNull, reason: 'the card still stands where it was refused');
    final stories = (source.board['stories'] as List).cast<Map<String, dynamic>>();
    source.board = {
      ...source.board,
      'revision': 'r5',
      'stories': [
        stories.first,
        {...stories.last, 'state': 'Backlog'},
      ],
    };
    source.send();
    await _turns();
    expect(board.refusalOf('S2'), isNull, reason: 'the board shows it elsewhere now');
  });
}

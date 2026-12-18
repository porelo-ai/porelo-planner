import 'dart:async';

import 'package:fake_async/fake_async.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/fake_time.dart';

Map<String, dynamic> _looseIssue() {
  final issue = <String, dynamic>{
    'id': 'B900',
    'repository': 'porelo',
    'title': 'Planning work in no story',
    'state': 'Backlog',
    'size': 'S',
    'worker': 'AGENT',
    'blockedBy': <String>[],
  };
  return _stamped(issue);
}

Map<String, dynamic> _stamped(Map<String, dynamic> issue) => {...issue, 'version': mockItemVersion(issue)};

class _Source extends MockPlanningSource {
  final lists = <(String, String, List<String>, String)>[];
  Object? editFailure;
  bool previewChangesOnce = false;
  bool takeOutOnPreviewChange = false;
  bool b902TimesOut = false;
  int previews = 0;

  /// The streams opened after the first, each of which brings the whole board.
  int boardReads = -1;

  /// What every stream opened after the first fails with, while set.
  Object? boardReadFailure;

  /// Whether a save reaches no watch, as when the planner's stream loses its change.
  bool unshown = false;

  /// Whether a change of a story's issues answers the revision the board stands at and writes nothing, as the planner
  /// answers a list that already stands.
  bool listStands = false;

  /// Holds back the answer of a save of moves the planner already made and showed, while set.
  Completer<void>? answerGate;

  /// The title the first story carries on every board shown from now on, which only the planner's board brings.
  String? retitled;

  bool _muted = false;

  @override
  void push(String project, Map<String, dynamic> board) {
    final stories = (board['stories'] as List).cast<Map<String, dynamic>>();
    final shown = retitled == null
        ? board
        : {
            ...board,
            'stories': [
              {...stories.first, 'title': retitled},
              ...stories.skip(1),
            ],
          };
    if (_muted) {
      boards[project] = shown;
    } else {
      super.push(project, shown);
    }
  }

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    boardReads++;
    if (boardReadFailure case final error? when boardReads > 0) return Stream.error(error);
    return super.watchStories(project);
  }

  @override
  Future<MovePreview> previewMoves(String project, List<BoardMove> moves) {
    previews++;
    if (b902TimesOut && moves.any((move) => move.id == 'B902')) {
      return Future.value(
        MovePreview.from({
          'revision': board(project)['revision'],
          'digest': FakePlanningSource.digestAt(board(project)['revision']),
          'issues': <Object>[],
          'stories': <Object>[],
          'warnings': <Object>[],
        }),
      );
    }
    return super.previewMoves(project, moves);
  }

  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<BoardMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    if (previewChangesOnce) {
      previewChangesOnce = false;
      final current = board(project);
      final stories = (current['stories'] as List).cast<Map<String, dynamic>>();
      final removed = (stories.first['issues'] as List).cast<Map<String, dynamic>>().first;
      boards[project] = {
        ...current,
        'revision': 'changed-preview',
        if (takeOutOnPreviewChange) ...{
          'stories': [
            {...stories.first, 'issues': <Object>[]},
            stories.last,
          ],
          'issues': [...(current['issues'] as List), removed],
        },
      };
      throw const PlanningRefusal('PreviewChanged');
    }
    if (b902TimesOut && moves.any((move) => move.id == 'B902')) {
      throw const PlanningRefusal('TimedOut');
    }
    _muted = unshown;
    final SaveQueued saved;
    try {
      saved = await super.saveMoves(project, moves, seen, digest: digest, confirm: confirm, requestKey: requestKey);
    } finally {
      _muted = false;
    }
    if (answerGate case final gate?) await gate.future;
    return saved;
  }

  @override
  Future<String> setStoryIssues(
    String project,
    String story,
    List<String> issues,
    Map<String, String> seen, {
    String? requestKey,
  }) async {
    lists.add((project, story, List.of(issues), board(project)['revision'] as String));
    if (editFailure case final error?) throw error;
    if (listStands) return board(project)['revision'] as String;
    _muted = unshown;
    try {
      return await super.setStoryIssues(project, story, issues, seen, requestKey: requestKey);
    } finally {
      _muted = false;
    }
  }
}

Future<void> _turn() => Future<void>.delayed(Duration.zero);

/// The source and the board on it, before the board's watch has answered.
(_Source, ProjectBoard) _open({Duration? readWait}) {
  final source = _Source();
  final small = smallBoard();
  source.boards['demo'] = {
    ...small,
    // A story with open issues is closed only by its rejection here.
    'states': [
      ...small['states'] as List,
      {'name': 'Rejected', 'kind': 'CLOSED'},
    ],
    'issues': [_looseIssue()],
  };
  final board = ProjectBoard(source, 'demo', readWait: readWait)..runs.planner = source;
  addTearDown(() async {
    board.dispose();
    await source.end();
  });
  return (source, board);
}

Future<(_Source, ProjectBoard)> _opened({Duration? readWait}) async {
  final opened = _open(readWait: readWait);
  await _turn();
  return opened;
}

void main() {
  // Harm: an issue the planner now shows warned, its parent cut, is dropped from the no-story area, so it is on no card.
  // A guard of behavior the screen already had: the no-story area showed such an issue before it was warned.
  test('an issue in no story that carries a warning is shown there', () async {
    final source = _Source();
    final warned = {
      ..._looseIssue(),
      'id': 'B901',
      'parent': null,
      'warnings': [
        {
          'kind': 'ParentInOtherRepository',
          'text': 'Its parent is in another repository, so it is shown without its parent.',
        },
      ],
    };
    source.boards['demo'] = {
      ...smallBoard(),
      'issues': [_looseIssue(), warned],
    };
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(() async {
      board.dispose();
      await source.end();
    });
    await _turn();
    expect(board.noStoryIn('Backlog').map((issue) => issue.id), ['B900', 'B901']);
  });

  // Harm: an issue in no story in a state outside the workflow cannot be moved into it, or its unanswered move is
  // released before the board shows where it stands.
  test('an issue in no story outside the workflow is moved from its own state and waits for the board', () async {
    final (source, board) = await _opened();
    final data = source.board('demo');
    final strayed = _stamped({..._looseIssue(), 'id': 'B902', 'state': 'Accepted'});
    source.push('demo', {
      ...data,
      'revision': 'unknown-state',
      'issues': [_looseIssue(), strayed],
    });
    await _turn();
    source.b902TimesOut = true;
    await board.moveIssue('B902', 'Backlog');
    expect(board.pendingIssues['B902']!.from, 'Accepted', reason: 'moved from the state it stands in');
    expect(board.pendingIssues['B902']!.unanswered, isTrue);
    source.push('demo', {
      ...data,
      'revision': 'still-there',
      'issues': [_looseIssue(), strayed],
    });
    await _turn();
    expect(board.pendingIssues, contains('B902'), reason: 'the board still shows it where it stood');
    source.push('demo', {
      ...data,
      'revision': 'returned',
      'issues': [
        _looseIssue(),
        _stamped({..._looseIssue(), 'id': 'B902'}),
      ],
    });
    await _turn();
    expect(board.pendingIssues, isEmpty);
    expect(board.noStoryIn('Backlog').map((issue) => issue.id), ['B900', 'B902']);
  });

  // Harm: preview recovery drops a move when the issue left its story while the save was refused.
  test('preview recovery finds a story issue that is now in no story', () async {
    final (source, board) = await _opened();
    source.previewChangesOnce = true;
    source.takeOutOnPreviewChange = true;
    await board.moveIssue('I1', 'Finished');
    expect(source.previews, 2);
    expect(source.boardReads, 1, reason: 'the stream opened anew names the issues in no story');
    expect(board.noStory.map((issue) => issue.id), contains('I1'));
    expect(board.question?.again, isTrue);
    await board.confirmMove();
    await _turn();
    expect(board.noStoryIn('Finished').map((issue) => issue.id), ['I1']);
    expect(board.moveProblem, isNull);
  });

  // Harm: a board read beside the watch, as after a refusal, shows no issue in no story, so they vanish from the
  // screen and a move of one is refused as gone.
  test('a board read again names the issues in no story at once', () async {
    final (source, board) = await _opened();
    await board.reload(fresh: true);
    expect(board.noStory.map((issue) => issue.id), ['B900']);
    source.boards['demo'] = {
      ...source.board('demo'),
      'revision': 'r2',
      'issues': [
        _looseIssue(),
        _stamped({..._looseIssue(), 'id': 'B901'}),
      ],
    };
    await board.reload(fresh: true);
    expect(board.snapshot!.revision, 'r2');
    expect(board.noStory.map((issue) => issue.id), ['B900', 'B901']);
  });

  // Harm: a saved assignment is reported as unsaved and the person may repeat it.
  test(
    'a failed board read after a saved hang the watch did not show reports that the save succeeded',
    () => fakeAsync((async) {
      final (source, board) = _open(readWait: const Duration(milliseconds: 20));
      turns(async);
      source.unshown = true;
      source.boardReadFailure = const PlanningRefusal('Unreachable', {}, 'read failed');
      unawaited(board.hangIssue('B900', 'S1'));
      turns(async);
      async.elapse(const Duration(milliseconds: 19));
      expect(source.boardReads, 0, reason: 'the watch has until the deadline');
      async.elapse(const Duration(milliseconds: 2));
      turns(async);
      expect(source.boardReads, greaterThan(0), reason: 'the stream was opened anew');
      expect(board.moveProblem, contains('Saved, but planning could not be read again:'));
      expect(board.moveProblem, contains('read failed'));
      expect(board.moveRefusal, isNull, reason: 'the write was accepted');
      expect(source.lists, hasLength(1));
    }),
  );

  // Harm: a saved assignment whose stream is lost before it shows the change is said as not read again, and the board
  // stays without a stream until the person reloads it.
  test(
    'a saved hang whose stream is lost opens the stream anew once and shows the change',
    () => fakeAsync((async) {
      final (source, board) = _open(readWait: const Duration(milliseconds: 20));
      turns(async);
      source.unshown = true;
      unawaited(board.hangIssue('B900', 'S1'));
      turns(async);
      source.unshown = false;
      source.fail(StateError('connection lost'));
      turns(async);
      expect(source.boardReads, 1, reason: 'the lost stream was opened anew once');
      expect(board.live, isTrue);
      expect(board.moveProblem, isNull);
      expect(board.noStory, isEmpty, reason: 'the board of the stream opened anew shows the issue hung');
      async.elapse(const Duration(milliseconds: 200));
      turns(async);
      expect(source.boardReads, 1);
    }),
  );

  // Harm: each save waiting on a lost stream opens it anew on its own, so the planner reads the whole board once for
  // every one of them.
  test(
    'two saved hangs waiting on a lost stream share one opening of it',
    () => fakeAsync((async) {
      final (source, board) = _open(readWait: const Duration(milliseconds: 20));
      turns(async);
      // The board with a second issue in no story, shown before the hangs.
      source.push('demo', {
        ...source.boards['demo']!,
        'revision': 'r2',
        'issues': [
          _looseIssue(),
          _stamped({..._looseIssue(), 'id': 'B901'}),
        ],
      });
      turns(async);
      expect(board.noStory.map((issue) => issue.id), ['B900', 'B901']);
      source.unshown = true;
      unawaited(board.hangIssue('B900', 'S1'));
      turns(async);
      unawaited(board.hangIssue('B901', 'S2'));
      turns(async);
      expect(source.lists, hasLength(2), reason: 'both hangs were saved');
      source.unshown = false;
      source.fail(StateError('connection lost'));
      turns(async);
      expect(source.boardReads, 1, reason: 'one opening for both saves');
      expect(board.moveProblem, isNull);
      expect(board.noStory, isEmpty);
    }),
  );

  // Harm: a save's wait for its board outlives the stream let go while the project was not shown, so on return it
  // holds back the new stream's check of its first board for ever and says the save not read again long after.
  test(
    'a saved hang waiting when the board is let go waits no more once the board is followed again',
    () => fakeAsync((async) {
      final (source, board) = _open(readWait: const Duration(milliseconds: 20));
      turns(async);
      source.unshown = true;
      unawaited(board.hangIssue('B900', 'S1'));
      turns(async);
      source.unshown = false;
      board.watch(false);
      source.boards['demo'] = {...source.boards['demo']!, 'revision': 'later'};
      board.watch(true);
      turns(async);
      expect(board.snapshot!.revision, 'later');
      final reads = source.boardReads;
      source.boardReadFailure = const PlanningRefusal('Unreachable', {}, 'read failed');
      source.fail(StateError('connection lost'));
      turns(async);
      async.elapse(const Duration(milliseconds: 200));
      turns(async);
      expect(source.boardReads, reads, reason: 'no save waits on the stream any more');
      expect(board.moveProblem, isNull, reason: 'no save is said as not read again');
    }),
  );

  for (final name in ['ItemChanged', 'PartlySaved']) {
    // Harm: a refused assignment leaves the board showing planning that the store no longer holds.
    test('a $name hang refusal rereads the board and its issues in no story', () async {
      final (source, board) = await _opened();
      source.boards['demo'] = {...source.board('demo'), 'revision': 'new-store', 'issues': <Object>[]};
      source.editFailure = PlanningRefusal(name, {}, 'save refused');
      await board.hangIssue('B900', 'S1');
      expect(source.boardReads, 1);
      expect(board.snapshot!.revision, 'new-store');
      expect(board.noStory, isEmpty);
      expect(board.moveRefusal?.name, name);
      expect(board.moveProblem, contains(name == 'ItemChanged' ? 'Changed meanwhile' : 'save refused'));
    });
  }

  // Harm: a hang changes a story while that story's unanswered move may still land.
  test('a story with an unanswered move cannot take another issue', () async {
    final (source, board) = await _opened();
    source.moveFailure = const PlanningRefusal('TimedOut');
    await board.move('S1', 'Rejected');
    await board.confirmMove();
    expect(board.waitsOnItsSave('S1'), isTrue);
    await board.hangIssue('B900', 'S1');
    expect(source.lists, isEmpty);
    expect(board.moveProblem, contains('may still land'));
  });

  // Harm: a parent's worker changes while a standalone sub-issue still has an unanswered move.
  test('a moving standalone sub-issue holds its parent worker change', () async {
    final (source, board) = await _opened();
    final child = _stamped({..._looseIssue(), 'id': 'B901', 'parent': 'B900'});
    source.push('demo', {
      ...source.board('demo'),
      'revision': 'family',
      'issues': [_looseIssue(), child],
    });
    await _turn();
    source.moveFailure = const PlanningRefusal('TimedOut');
    await board.moveIssue('B901', 'Finished');
    await board.setWorker(board.noStory.first, IssueWorker.manual);
    expect(source.workerCalls, isEmpty);
    expect(board.actionProblem, contains('sub-issue has a move'));
  });

  // Harm: removing a story membership releases an unanswered issue move before its destination is known.
  test('an unanswered story issue taken out of its story waits where the board shows it', () async {
    final (source, board) = await _opened();
    source.moveFailure = const PlanningRefusal('TimedOut');
    await board.moveIssue('I1', 'Finished');
    final data = source.board('demo');
    final stories = (data['stories'] as List).cast<Map<String, dynamic>>();
    source.push('demo', {
      ...data,
      'revision': 'taken-out',
      'stories': [
        {...stories.first, 'issues': <Object>[]},
        stories.last,
      ],
      'issues': [
        _stamped({..._looseIssue(), 'id': 'I1'}),
      ],
    });
    await _turn();
    expect(board.noStory.map((issue) => issue.id), ['I1']);
    expect(board.pendingIssues, contains('I1'), reason: 'the unanswered move has not landed');
  });

  // Harm: one project's expanded cards expose another project's rows or retain an unbounded list after folding.
  test('folding clears show all and changing projects clears standalone card choices', () async {
    final (source, board) = await _opened();
    board.expandNoStory('Backlog');
    board.showAllNoStory('Backlog');
    board.expandNoStory('Backlog');
    expect(board.preferences.allNoStoryStates, isEmpty);
    board.expandNoStory('Backlog');
    board.showAllNoStory('Backlog');
    source.boards['other'] = {...source.board('demo')};
    await board.changeProject(source, 'other', bound: () => board.runs.planner = source);
    await _turn();
    expect(board.preferences.expandedNoStoryStates, isEmpty);
    expect(board.preferences.allNoStoryStates, isEmpty);
  });

  // Harm: an issue remains in no story after a save has hung it into a story, or every hang costs reads of the whole
  // board beside the watch that brings it.
  test(
    'a hang is shown by the watch\'s board, with no read beside it',
    () => fakeAsync((async) {
      final (source, board) = _open(readWait: const Duration(milliseconds: 20));
      turns(async);
      expect(board.noStory.map((issue) => issue.id), ['B900']);
      unawaited(board.hangIssue('B900', 'S1'));
      turns(async);
      expect(board.noStory, isEmpty);
      expect(board.stories.firstWhere((story) => story.id == 'S1').issues.map((issue) => issue.id), ['I1', 'B900']);
      // Past the deadline: a save the watch had not ended would have read the board by now.
      async.elapse(const Duration(milliseconds: 80));
      turns(async);
      expect(source.boardReads, 0);
      expect(board.moveProblem, isNull);
    }),
  );

  // Harm: an issue in no story cannot move through the same checked save as any other issue.
  test('an issue in no story moves through the existing issue move call', () async {
    final (source, board) = await _opened();
    await board.moveIssue('B900', 'Finished');
    expect(board.noStoryIn('Finished').map((issue) => issue.id), ['B900']);
    expect(source.moveCalls.single['moves'], [
      {'issue': 'B900', 'to': 'Finished'},
    ]);
    expect(source.board('demo')['issues'], contains(containsPair('state', 'Finished')));
    await _turn();
    expect(board.noStoryIn('Finished').map((issue) => issue.id), ['B900'], reason: 'as the planner\'s board shows it');
  });

  // Harm: the planner's board of a save, which came before the save's answer, is dropped, so the story's own state and
  // figures stay stale until some later change, or a read beside the watch fetches them.
  test(
    'a board the watch brings before the save\'s answer is shown at once, with no read',
    () => fakeAsync((async) {
      final (source, board) = _open(readWait: const Duration(milliseconds: 20));
      turns(async);
      source.answerGate = Completer<void>();
      source.retitled = 'As the planner holds it';
      unawaited(board.moveIssue('B900', 'Finished'));
      turns(async);
      source.answerGate!.complete();
      turns(async);
      expect(board.snapshot!.revision, source.board('demo')['revision']);
      expect(
        board.stories.first.title,
        'As the planner holds it',
        reason: 'the planner\'s board, not the screen\'s stand-in for it',
      );
      expect(board.noStoryIn('Finished').map((issue) => issue.id), ['B900']);
      async.elapse(const Duration(milliseconds: 80));
      turns(async);
      expect(source.boardReads, 0, reason: 'the save ended on the board the watch had brought');
    }),
  );

  // Harm: a save whose board the watch never brings shows as saving for good, or each such save reads the board.
  test(
    'saves whose board never comes are read whole once after the deadline',
    () => fakeAsync((async) {
      final (source, board) = _open(readWait: const Duration(milliseconds: 40));
      turns(async);
      source.unshown = true;
      source.answerGate = Completer<void>();
      unawaited(board.moveIssue('I1', 'Finished'));
      turns(async);
      unawaited(board.moveIssue('I2', 'Finished'));
      turns(async);
      expect(source.moveCalls, hasLength(2), reason: 'both were sent at once');
      source.answerGate!.complete();
      source.answerGate = null;
      turns(async);
      source.unshown = false;
      async.elapse(const Duration(milliseconds: 39));
      expect(source.boardReads, 0, reason: 'the watch has until the deadline');
      expect(board.pending, hasLength(2));
      async.elapse(const Duration(milliseconds: 2));
      turns(async);
      expect(board.pending, isEmpty, reason: 'the board read shows both written');
      expect(source.boardReads, 1, reason: 'read once, for both saves');
      expect(board.noStory.map((issue) => issue.id), ['B900'], reason: 'the board read names them');
      expect(board.moveProblem, isNull);
    }),
  );

  // Harm: a change the planner answers as already standing, which no watch shows, waits out the deadline and reads
  // the whole board for nothing, holding the queue meanwhile.
  test(
    'a save that wrote nothing ends at once, with no read',
    () => fakeAsync((async) {
      final (source, board) = _open(readWait: const Duration(milliseconds: 20));
      turns(async);
      source.listStands = true;
      unawaited(board.hangIssue('B900', 'S1'));
      turns(async);
      async.elapse(const Duration(milliseconds: 80));
      turns(async);
      expect(source.lists, hasLength(1));
      expect(source.boardReads, 0);
      expect(board.moveProblem, isNull);
    }),
  );

  // Harm: an unanswered move is released before it lands, letting the same issue be moved twice.
  test('an unanswered standalone move waits for the board that shows its destination', () async {
    final (source, board) = await _opened();
    source.moveFailure = const PlanningRefusal('TimedOut');
    await board.moveIssue('B900', 'Finished');
    expect(board.pendingIssues['B900']!.unanswered, isTrue);
    final data = source.board('demo');
    source.push('demo', {...data, 'revision': 'r2'});
    await _turn();
    expect(board.pendingIssues, contains('B900'), reason: 'it is still in its source state');
    source.push('demo', {
      ...data,
      'revision': 'r3',
      'issues': [
        _stamped({..._looseIssue(), 'state': 'Finished'}),
      ],
    });
    await _turn();
    expect(board.pendingIssues, isEmpty, reason: 'the board now proves the destination');
    expect(board.moveNotice, 'Issue changes saved.');
  });

  // Harm: a changed preview leaves a movable standalone issue stranded as if it had vanished.
  test('a changed preview rereads the issues in no story before previewing the move again', () async {
    final (source, board) = await _opened();
    source.previewChangesOnce = true;
    await board.moveIssue('B900', 'Finished');
    expect(source.previews, 2);
    expect(source.boardReads, 1, reason: 'the stream opened anew names the issues in no story');
    expect(board.question?.again, isTrue, reason: 'the changed preview needs a fresh confirmation');
    await board.confirmMove();
    expect(board.noStoryIn('Finished').map((issue) => issue.id), ['B900']);
    expect(source.moveCalls.single['moves'], [
      {'issue': 'B900', 'to': 'Finished'},
    ]);
    expect(board.moveProblem, isNull);
  });

  // Harm: hanging an issue drops the other issues from the story's whole list.
  test('hanging an issue appends it to the whole story list at the board revision', () async {
    final (source, board) = await _opened();
    await board.hangIssue('B900', 'S1');
    await _turn();
    final call = source.lists.single;
    expect(call.$1, 'demo');
    expect(call.$2, 'S1');
    expect(call.$3, ['I1', 'B900']);
    expect(call.$4, 'r1');
    expect(board.stories.firstWhere((story) => story.id == 'S1').issues.map((issue) => issue.id), ['I1', 'B900']);
  });

  // Harm: the board after a hang shows no issue in no story but the one hung in, so its neighbors vanish and a
  // following action judges an empty list.
  test('the board a hang brings names the other issues in no story', () async {
    final (source, board) = await _opened();
    source.boards['demo'] = {
      ...source.board('demo'),
      'issues': [
        _looseIssue(),
        _stamped({..._looseIssue(), 'id': 'B901'}),
      ],
    };
    await board.hangIssue('B900', 'S1');
    await _turn();
    expect(board.noStory.map((issue) => issue.id), ['B901']);
    expect(board.stories.firstWhere((story) => story.id == 'S1').issues.map((issue) => issue.id), ['I1', 'B900']);
  });

  // Harm: a refused edit hides an issue or drops the story's other issues.
  test('a refused hang shows the save refusal and leaves both lists unchanged', () async {
    final (source, board) = await _opened();
    const refusal = PlanningRefusal('EditNotAllowed', {}, 'the story is incomplete');
    source.editFailure = refusal;
    await board.hangIssue('B900', 'S1');
    expect(board.moveProblem, contains('the story is incomplete'));
    expect(board.moveRefusal, same(refusal));
    expect(board.noStory.map((issue) => issue.id), ['B900']);
    expect(board.stories.firstWhere((story) => story.id == 'S1').issues.map((issue) => issue.id), ['I1']);
  });

  // Harm: the board search and priority filter hide the wrong issues in no story.
  test('issues in no story follow the board search and the treatment of missing priorities', () async {
    final (_, board) = await _opened();
    expect(board.noStoryIn('Backlog').map((issue) => issue.id), ['B900']);
    expect(board.noStoryIn('Review'), isEmpty);
    board.search('planning work');
    expect(board.noStoryIn('Backlog').map((issue) => issue.id), ['B900']);
    board.search('B900');
    expect(board.noStoryIn('Backlog').map((issue) => issue.id), ['B900']);
    board.search('unrelated');
    expect(board.noStoryIn('Backlog'), isEmpty);
    board.search('');
    board.filter(PriorityLimit.high);
    expect(board.noStoryIn('Backlog'), isEmpty, reason: 'issues without a story have no priority');
    board.filter(PriorityLimit.all);
    expect(board.noStoryIn('Backlog').map((issue) => issue.id), ['B900']);
  });

  // Harm: writing a partial story list silently removes issues that were not reported.
  test('an incomplete story cannot take an issue through a whole list save', () async {
    final (source, board) = await _opened();
    final data = source.board('demo');
    ((data['stories'] as List).first as Map<String, dynamic>).remove('issues');
    source.push('demo', {...data, 'revision': 'r2'});
    await _turn();
    await board.hangIssue('B900', 'S1');
    expect(source.lists, isEmpty, reason: 'unreported issues cannot be preserved by this edit');
    expect(board.moveProblem, isNotNull);
    expect(board.noStory.map((issue) => issue.id), ['B900']);
  });
}

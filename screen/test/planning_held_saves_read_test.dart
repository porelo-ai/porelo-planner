import 'dart:async';

import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show HeldSave, SaveState;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/whole_answers.dart';

import 'package:porelo_planning/src/plans.dart';

/// A planner whose stream tells held-save changes by `saves` events, as the planner's own does, and whose list read
/// a test fails or holds.
class _Planner extends MockPlanningSource {
  final savesTold = ValueNotifier<int>(0);
  final reconnecting = ValueNotifier<bool>(false);

  /// How many times the list was read.
  int listReads = 0;

  /// What the next list read fails with; null answers it.
  Object? listFailure;

  /// Holds each list read until completed.
  Completer<void>? listHeld;

  /// Whether every list read fails, as a planner whose work record cannot be read answers each one.
  bool listFailing = false;

  /// Whether every read of one save fails.
  bool readSaveFails = false;

  /// The note told with each save this window sent, once it is written; null for none.
  String? ownNote;

  @override
  Future<SaveState> readSave(String project, String save) async {
    if (ownNote case final note?) {
      saveReads.add(save);
      return SaveState.fromJson({'id': save, 'state': 'SAVED', 'revision': 'r2', 'items': <String>[], 'note': note});
    }
    final state = await super.readSave(project, save);
    if (readSaveFails) throw const PlanningRefusal('RecordUnavailable', {}, 'the work record cannot be read');
    return state;
  }

  @override
  Stream<BoardSnapshot> watchStories(String project) =>
      PlanningWatch(super.watchStories(project), reconnecting, savesChanged: savesTold);

  @override
  Future<List<HeldSave>> listHeldSaves(String project) async {
    listReads++;
    if (listHeld case final held?) await held.future;
    if (listFailing) throw const PlanningRefusal('RecordUnavailable', {}, 'the work record cannot be read');
    if (listFailure case final failure?) {
      listFailure = null;
      throw failure;
    }
    return super.listHeldSaves(project);
  }
}

Map<String, dynamic> _held(String id) =>
    wholeHeldSave({'id': id, 'reason': 'The forge did not answer the save.', 'resendable': true});

/// One open story and a closed state, so a move has one card to save.
Map<String, dynamic> _board() => {
  'states': [
    {'name': 'Ready', 'kind': 'WAITING'},
    {'name': 'Done', 'kind': 'CLOSED', 'box': 'Prepare done'},
  ],
  'phases': [
    {
      'name': 'Work',
      'states': ['Ready', 'Done'],
    },
  ],
  'stories': [
    {'id': 'S1', 'title': 'Story S1', 'state': 'Ready', 'issues': <Map<String, dynamic>>[]},
  ],
  'revision': 'r1',
};

/// The planner of [_board] with S1's move held for the person, its held list read by the board: the planner, the
/// plans, the board and the held save's id.
Future<(_Planner, MachinePlans, ProjectBoard, String)> _heldMove() async {
  final planner = _Planner()
    ..boards['demo'] = _board()
    ..queueMoves = true;
  final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
  addTearDown(() async {
    plans.dispose();
    await planner.end();
  });
  await pumpEventQueue();
  final board = plans.boards.selected!;
  await board.move('S1', 'Done');
  await pumpEventQueue();
  final save = planner.queuedSaves.single;
  planner.endSaveHeld(save, 'The forge did not answer the save.');
  planner.savesTold.value++;
  await pumpEventQueue();
  expect(board.heldSaves.map((held) => held.id), [save], reason: 'the board read the save held');
  return (planner, plans, board, save);
}

/// The held saves of [board] on a window.
Widget _heldView(ProjectBoard board) => MaterialApp(
  home: Scaffold(body: BoardHeldSavesView(board: board)),
);

void main() {
  // Harm: the planner settles or resends a held save on its own and the person never learns what it says of it, or
  // learns it again and again, or reads it with characters that turn the line around.
  testWidgets('the note on a held save the planner settled itself is read once and shown once, on one safe line', (
    tester,
  ) async {
    late _Planner planner;
    late ProjectBoard board;
    late String save;
    await tester.runAsync(() async {
      (planner, _, board, save) = await _heldMove();
      planner.settleHeld('demo', save, note: 'Written once the forge answered.\u202e\nAgain later.');
      planner.savesTold.value++;
      await pumpEventQueue();
    });
    expect(planner.saveReads, [save], reason: 'the save that left the list on its own is read once');
    expect(board.heldNotes.single.words, 'Written once the forge answered.Again later.');
    await tester.pumpWidget(_heldView(board));
    expect(find.byKey(Key('held-save-note $save')), findsOneWidget);
    expect(find.text('Written once the forge answered.Again later.'), findsOneWidget);

    await tester.runAsync(() async {
      planner.savesTold.value++;
      await pumpEventQueue();
    });
    await tester.pump();
    expect(planner.saveReads, [save], reason: 'no read again on the next list');
    expect(find.byKey(Key('held-save-note $save')), findsOneWidget, reason: 'one line, not two');

    await tester.tap(find.byKey(Key('held-save-note-close $save')));
    await tester.pump();
    await tester.runAsync(() async {
      planner.savesTold.value++;
      await pumpEventQueue();
    });
    await tester.pump();
    expect(find.byKey(Key('held-save-note $save')), findsNothing, reason: 'closed, it does not come back');
    expect(board.heldNotes, isEmpty);
  });

  // Harm: the tracker refuses a part of a move the planner wrote, and the person who made the move is never told.
  testWidgets('the note on a move this window made is read once it is written and shown once', (tester) async {
    const note =
        "The save stands, but the tracker refused to write the story's state; the planner writes it again with the next "
        'save that moves, makes or adds an issue of the story.';
    final planner = _Planner()
      ..boards['demo'] = _board()
      ..queueMoves = true
      ..ownNote = note;
    late ProjectBoard board;
    late String save;
    await tester.runAsync(() async {
      final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
      addTearDown(() async {
        plans.dispose();
        await planner.end();
      });
      await pumpEventQueue();
      board = plans.boards.selected!;
      await board.move('S1', 'Done');
      await pumpEventQueue();
      save = planner.queuedSaves.single;
      expect(planner.saveReads, isEmpty, reason: 'nothing is read while the save waits');
      planner.endSaveWritten(save);
      await pumpEventQueue();
      planner.savesTold.value++;
      await pumpEventQueue();
    });

    expect(planner.saveReads, [save], reason: 'the written save is read once');
    expect(board.heldNotes.map((each) => each.words), [note], reason: 'its note is told once');
    await tester.pumpWidget(_heldView(board));
    expect(find.text(note), findsOneWidget, reason: 'in the held saves\' place, though none is held');
    await tester.tap(find.byKey(Key('held-save-note-close $save')));
    await tester.pump();
    expect(find.text(note), findsNothing, reason: 'closed by the person');
  });

  // Harm: on a narrow window a note is cut to one line, so the person loses the planner's words; and with no saves left
  // the notes stand without a word of whose saves they speak.
  testWidgets('a note wraps to at most three lines on a narrow window, under the held saves\' heading', (tester) async {
    tester.view
      ..physicalSize = const Size(420, 800)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    late _Planner planner;
    late ProjectBoard board;
    late String save;
    await tester.runAsync(() async {
      (planner, _, board, save) = await _heldMove();
      planner.settleHeld('demo', save, note: 'Written after GitHub answered again.');
      await pumpEventQueue();
      planner.savesTold.value++;
      await pumpEventQueue();
    });
    await tester.pumpWidget(_heldView(board));
    final note = find.byKey(Key('held-save-note $save'));
    final paragraph = tester.renderObject<RenderParagraph>(find.descendant(of: note, matching: find.byType(RichText)));
    expect(paragraph.didExceedMaxLines, isFalse, reason: 'every word of the note shows');
    expect(tester.getSize(note).height, greaterThan(20), reason: 'wrapped onto a second line');
    expect(tester.widget<Text>(note).maxLines, 3, reason: 'a long note ends after three lines');
    expect(find.text('Held saves · demo'), findsOneWidget, reason: 'the card says whose saves the note speaks of');
  });

  // Harm: a settled save without a note leaves an empty line where the held saves stood.
  for (final (what, note) in [('no note', null), ('an empty note', '  ')]) {
    testWidgets('a held save the planner settled itself with $what shows nothing', (tester) async {
      late _Planner planner;
      late ProjectBoard board;
      late String save;
      await tester.runAsync(() async {
        (planner, _, board, save) = await _heldMove();
        planner.settleHeld('demo', save, note: note);
        planner.savesTold.value++;
        await pumpEventQueue();
      });
      expect(planner.saveReads, [save]);
      expect(board.heldNotes, isEmpty);
      await tester.pumpWidget(_heldView(board));
      expect(find.byKey(const Key('held-save-notes demo')), findsNothing);
      expect(find.byKey(Key('held-save-note $save')), findsNothing);
    });
  }

  // Harm: the held saves cannot be read and, with none listed, the window says nothing, so the person cannot tell an
  // empty list from one that is not known; or the words stay after the list was read.
  testWidgets('a failed read of the held saves is said in their area with none listed, until a read succeeds', (
    tester,
  ) async {
    // Narrow, so the words wrap rather than being cut.
    tester.view
      ..physicalSize = const Size(420, 800)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    late _Planner planner;
    late MachinePlans plans;
    late ProjectBoard board;
    await tester.runAsync(() async {
      planner = _Planner()..boards['demo'] = _board();
      plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
      await pumpEventQueue();
      board = plans.boards.selected!;
      planner.listFailing = true;
      planner.savesTold.value++;
      await pumpEventQueue();
    });
    addTearDown(() async {
      plans.dispose();
      await planner.end();
    });
    expect(board.heldSaves, isEmpty);
    await tester.pumpWidget(_heldView(board));
    final line = find.byKey(const Key('held-saves-read-problem demo'));
    expect(line, findsOneWidget);
    expect(find.textContaining('the work record cannot be read'), findsOneWidget);
    final paragraph = tester.renderObject<RenderParagraph>(find.descendant(of: line, matching: find.byType(RichText)));
    expect(paragraph.didExceedMaxLines, isFalse, reason: 'every word of the problem shows on a narrow window');
    expect(tester.getSize(line).height, greaterThan(20), reason: 'wrapped onto a second line');
    expect(tester.widget<Text>(line).maxLines, 3);

    await tester.runAsync(() async {
      planner.listFailing = false;
      planner.savesTold.value++;
      await pumpEventQueue();
    });
    await tester.pump();
    expect(board.heldSavesReadProblem, isNull);
    expect(find.byKey(const Key('held-saves-read-problem demo')), findsNothing, reason: 'the list was read');
    expect(find.byKey(const Key('held-save-notes demo')), findsNothing, reason: 'nothing is left in the area');
  });

  // Harm: a stream opened anew reads the same settled save again and shows its note a second time.
  test('a stream opened anew neither reads a settled save again nor shows its note twice', () async {
    final (planner, _, board, save) = await _heldMove();
    planner.settleHeld('demo', save, note: 'Written once the forge answered.');
    planner.savesTold.value++;
    await pumpEventQueue();
    expect(board.heldNotes, hasLength(1));

    planner.fail(StateError('connection lost'));
    await pumpEventQueue();
    await board.retry();
    await pumpEventQueue();
    expect(board.live, isTrue, reason: 'the stream was opened anew');
    planner.savesTold.value++;
    await pumpEventQueue();

    expect(planner.saveReads, [save], reason: 'read once over both streams');
    expect(board.heldNotes, hasLength(1), reason: 'shown once');
  });

  // Harm: opening a project whose board still loads shows a fault for a list that only waits for that board, or never
  // reads the list once the board is there.
  test('a held list that waits for the first board shows no problem and is read with it', () async {
    final planner = _Planner()..boards['demo'] = _board();
    final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
    addTearDown(() async {
      plans.dispose();
      await planner.end();
    });
    await pumpEventQueue();
    final board = plans.boards.selected!;
    planner.listFailure = const PlanningRefusal('BoardLoading', {}, 'The board is being read.');
    planner.savesTold.value++;
    await pumpEventQueue();
    expect(board.heldSavesReadProblem, isNull);
    expect(board.heldSavesProblem, isNull);
    final before = planner.listReads;

    planner.push('demo', {..._board(), 'revision': 'r2'});
    await pumpEventQueue();
    expect(planner.listReads, before + 1, reason: 'read again with the board');
    expect(board.heldSavesReported, isTrue);
  });

  // Harm: a run's refused save can be saved again by nobody, or the card offers what the run no longer takes.
  testWidgets('a run\'s save is saved again from its card while its run takes it', (tester) async {
    tester.view
      ..physicalSize = const Size(1280, 900)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    late _Planner planner;
    late ProjectBoard board;
    Map<String, dynamic> save(String id) => {..._held(id), 'settledByMaker': true, 'resendable': false};
    await tester.runAsync(() async {
      planner = _Planner()
        ..boards['demo'] = {
          ..._board(),
          'stories': [
            {
              'id': 'S1',
              'title': 'Story S1',
              'state': 'Ready',
              'issues': <Map<String, dynamic>>[],
              'resavable': ['refused'],
            },
          ],
          'heldSaves': [save('refused'), save('halted')],
        };
      final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
      addTearDown(() async {
        plans.dispose();
        await planner.end();
      });
      await pumpEventQueue();
      board = plans.boards.selected!;
      planner.savesTold.value++;
      await pumpEventQueue();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(child: BoardHeldSavesView(board: board)),
        ),
      ),
    );
    final again = find.byKey(const Key('held-save-resave refused'));
    expect(again, findsOneWidget);
    expect(find.byKey(const Key('held-save-resave halted')), findsNothing, reason: 'its run takes it no more');
    expect(find.byKey(const Key('held-save-resend refused')), findsNothing, reason: 'the list sends no run\'s save');
    for (final (id, words) in [
      ('refused', 'Save again has the run save it'),
      ('halted', 'stop the work of its story'),
    ]) {
      await tester.tap(find.byKey(Key('held-save-open $id')));
      await tester.pump();
      expect(find.textContaining(words), findsOneWidget, reason: 'the card says what to do with $id');
    }

    await tester.tap(again);
    await tester.runAsync(pumpEventQueue);
    await tester.pump();
    expect(board.actionProblem, isNull);
    expect(board.heldSaves.map((held) => held.id), ['halted'], reason: 'the run saved it');
    expect(again, findsNothing);
  });

  // Harm: the window reads the state of a save the person dropped or resent, a read for every ordinary action.
  for (final action in ['dropped', 'resent']) {
    test('a held save this window $action itself is not read for a note', () async {
      final (planner, _, board, save) = await _heldMove();
      expect(action == 'dropped' ? await board.dropSave(save) : await board.resendSave(save), isTrue);
      planner.savesTold.value++;
      await pumpEventQueue();
      expect(board.heldSaves, isEmpty);
      expect(planner.saveReads, isEmpty);
      expect(board.heldNotes, isEmpty);
    });
  }

  // Harm: a failed read of a settled save is made again on each list, asking the planner without end.
  test('a failed read of a settled save shows nothing and is not made again', () async {
    final (planner, _, board, save) = await _heldMove();
    planner.readSaveFails = true;
    planner.settleHeld('demo', save, note: 'Written once the forge answered.');
    planner.savesTold.value++;
    await pumpEventQueue();
    planner.savesTold.value++;
    await pumpEventQueue();
    expect(planner.saveReads, [save]);
    expect(board.heldNotes, isEmpty);
  });

  // Harm: a planner that cannot answer the list of held saves keeps a card "Saving…" for ever after the board showed
  // its save ended, with nothing saying why.
  test('a save the board shows ended ends once the held saves cannot be read, and the problem is said', () async {
    final planner = _Planner()
      ..boards['demo'] = _board()
      ..queueMoves = true;
    final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
    addTearDown(() async {
      plans.dispose();
      await planner.end();
    });
    await pumpEventQueue();
    final board = plans.boards.selected!;
    expect(board.live, isTrue);

    await board.move('S1', 'Done');
    await pumpEventQueue();
    expect(board.pendingSaves, hasLength(1), reason: 'the stream lists the save');
    planner.listFailing = true;
    planner.savesTold.value++;
    planner.endSaveWritten(planner.queuedSaves.single);
    await pumpEventQueue();

    expect(board.pendingSaves, isEmpty, reason: 'the board shows the save ended');
    expect(board.movingWords('S1'), isNull, reason: 'the card does not stay saving');
    expect(board.heldSavesProblem, isNotNull, reason: 'the failed read is said');
    expect(
      board.moveNotice ?? '',
      isNot(contains('changes saved')),
      reason: 'not said as written while it may be held',
    );
  });

  // Harm: a list of held saves that failed to read once is never read again while no held save changes, so a held
  // save stays unseen and the person's saves are never taken as written.
  test('a failed read of the held saves is made again on the next board until it succeeds', () async {
    final planner = _Planner()
      ..boards['demo'] = {
        ...mockPlanningBoard(),
        'heldSaves': [_held('save-9')],
      };
    final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
    addTearDown(() async {
      plans.dispose();
      await planner.end();
    });
    await pumpEventQueue();
    final board = plans.boards.selected!;
    expect(board.live, isTrue);

    planner.listFailure = const PlanningRefusal('PlannerUnreachable', {}, 'the planner cannot be reached');
    planner.savesTold.value++;
    await pumpEventQueue();
    expect(board.heldSavesReported, isFalse, reason: 'the read failed');
    final reads = planner.listReads;

    // A board with no saves event, as the planner sends one for any change of the board.
    planner.push('demo', {...planner.boards['demo']!, 'revision': 'r-next'});
    await pumpEventQueue();

    expect(planner.listReads, reads + 1, reason: 'read again on the next board');
    expect(board.heldSavesReported, isTrue);
    expect(board.heldSaves.map((save) => save.id), ['save-9']);

    planner.push('demo', {...planner.boards['demo']!, 'revision': 'r-after'});
    await pumpEventQueue();
    expect(planner.listReads, reads + 1, reason: 'a list read once is read again only on a saves event');
  });

  // Harm: the shown project's count says a number before its held saves are read, or leaves out what its Needs-you
  // rows show, so the rail shows a figure that is not known or does not match the rows.
  test('the shown project counts its Needs-you items and its held saves, unknown until the saves are read', () async {
    final planner = _Planner()
      ..boards['demo'] = {
        ...mockPlanningBoard(),
        'heldSaves': [_held('save-1'), _held('save-2')],
      }
      ..listHeld = Completer<void>();
    final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
    addTearDown(() async {
      plans.dispose();
      await planner.end();
    });
    await pumpEventQueue();
    final board = plans.boards.selected!;
    expect(board.live, isTrue);

    planner.savesTold.value++;
    await pumpEventQueue();
    expect(board.heldSavesReported, isFalse);
    expect(plans.needsCount(board), isNull, reason: 'the held saves are not read yet');

    planner.listHeld!.complete();
    await pumpEventQueue();
    expect(board.heldSavesReported, isTrue);
    final items =
        board.stories.fold<int>(0, (sum, story) => sum + board.runs.attentionIssues(story).length) +
        board.noStory
            .where((issue) => board.runs.issueWork(issue.id).needsYou || board.runs.issueWork(issue.id).readingStopped)
            .length;
    expect(plans.needsCount(board), items + 2, reason: 'the items of its Needs-you rows and the two held saves');
  });
}

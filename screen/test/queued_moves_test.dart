import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Move, MovePreview, ProjectRow, ProjectRowState, SaveQueued;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/machine_host.dart';
import 'support/story_work_support.dart';
import 'support/whole_answers.dart';

/// Three open stories without issues, and a closed state with its box.
Map<String, dynamic> _board() => {
  'states': [
    {'name': 'Ready', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Done', 'kind': 'CLOSED', 'box': 'Prepare done'},
  ],
  'phases': [
    {
      'name': 'Work',
      'states': ['Ready', 'Building', 'Done'],
    },
  ],
  'stories': [
    for (final id in ['S1', 'S2', 'S3'])
      {'id': id, 'title': 'Story $id', 'state': 'Ready', 'issues': <Map<String, dynamic>>[]},
  ],
  'revision': 'r1',
};

/// The planning board of [source] shown on a wide window, with the boards that serve it.
Future<MachinePlans> _show(WidgetTester tester, MockPlanningSource source) async {
  tester.view
    ..physicalSize = const Size(1280, 800)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final plans = MachinePlans(MockPlanningClient.of(source, name: 'local', projects: ['checkout']));
  final host = MachineHost(
    machine: machineOf('m1', 'Laptop', host: 'laptop'),
    machines: [machineOf('m1', 'Laptop', host: 'laptop')],
    projects: [ProjectRow(name: 'checkout', state: ProjectRowState.open, needsYou: 0)],
  );
  addTearDown(plans.dispose);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: planningView(plans: plans, host: host),
      ),
    ),
  );
  await settle(tester);
  return plans;
}

/// [_board] as a planner that keeps a field it derives sends it: each story names a least priority the planner would
/// work out anew on any write, though none of its issues asks for it.
Map<String, dynamic> _derivedBoard() {
  final board = _board();
  for (final story in (board['stories'] as List).cast<Map<String, dynamic>>()) {
    story['leastPriority'] = 'P1';
  }
  return board;
}

/// A mock planner that counts the streams opened on it.
class _CountedSource extends MockPlanningSource {
  int opened = 0;

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    opened++;
    return super.watchStories(project);
  }
}

Finder _cardText(String story, String text) =>
    find.descendant(of: find.byKey(Key('planning-story $story')), matching: find.text(text));

void main() {
  // Harm: a person's moves wait for one another, so a quick sequence of moves stalls behind the tracker's writes.
  testWidgets('three moves made at once are three saves sent at once, each card saving until its save ends', (
    tester,
  ) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;

    for (final story in ['S1', 'S2', 'S3']) {
      await board.move(story, 'Done');
    }
    await settle(tester);

    expect(source.moveCalls, hasLength(3), reason: 'every move was sent without waiting for the one before');
    expect(source.queuedSaves, hasLength(3), reason: 'each is a save of its own in the queue');
    expect(board.pendingSaves.map((save) => save.id), source.queuedSaves, reason: 'the board lists them in order');
    for (final story in ['S1', 'S2', 'S3']) {
      expect(board.movingWords(story), 'Saving…', reason: '$story shows its save under way');
    }
    expect(_cardText('S1', 'Saving…'), findsOneWidget, reason: 'on its card');

    source.startSave(source.queuedSaves.first);
    await settle(tester);
    expect(board.pendingSaves.first.state, 'SAVING', reason: 'the board tells the save being written');
    expect(_cardText('S1', 'Saving…'), findsOneWidget, reason: 'still saving while it is written');

    for (final save in source.queuedSaves.toList()) {
      source.endSaveWritten(save);
    }
    await settle(tester);
    expect(find.text('Saving…'), findsNothing, reason: 'every card is back to normal once written');
    for (final story in ['S1', 'S2', 'S3']) {
      expect(board.movingWords(story), isNull, reason: '$story is back to normal once written');
      expect(board.stories.firstWhere((each) => each.id == story).state, 'Done', reason: 'the board shows it saved');
    }
    expect(board.pending, isEmpty, reason: 'nothing of the window waits any more');
    expect(board.moveProblem, isNull);
  });

  // Harm: a move planning already shows when it is saved stays "Saving…" on its card for ever, since the planner
  // queues no save for it.
  testWidgets('a move the planner answers unchanged leaves no card saving and says planning already shows it', (
    tester,
  ) async {
    final gate = Completer<void>();
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true
      ..moveGate = gate;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;

    unawaited(board.move('S1', 'Done'));
    await settle(tester);
    // Someone else made the same move while the save was on its way.
    ((source.boards['checkout']!['stories'] as List).first as Map<String, dynamic>)['state'] = 'Done';
    gate.complete();
    await settle(tester);

    expect(source.queuedSaves, isEmpty, reason: 'the planner queues nothing for a move that changes nothing');
    expect(board.movingWords('S1'), isNull, reason: 'the card is not saving');
    expect(find.text('Saving…'), findsNothing);
    expect(board.pending, isEmpty);
    expect(board.moveNotice, contains('already shows S1 in Done'));
  });

  // Harm: a card stays "Saving…" for ever once the watch that was to show its save written is lost.
  testWidgets('a save whose end a lost watch missed is read again until the card ends, past a failed read too', (
    tester,
  ) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;

    await board.move('S1', 'Done');
    await settle(tester);
    expect(board.pendingSaves, hasLength(1), reason: 'the board listed the save');
    source.quiet = true;
    source.endSaveWritten(source.queuedSaves.single);
    source.quiet = false;
    source.failure = StateError('planning is away');
    source.fail(StateError('connection lost'));
    await tester.pump(board.readWait * 2);
    await settle(tester);
    expect(board.movingWords('S1'), 'Saving…', reason: 'nothing showed the end yet, and the read failed');
    source.failure = null;
    for (var wait = 0; wait < 6 && board.movingWords('S1') != null; wait++) {
      await tester.pump(board.readWait * 4);
      await settle(tester);
    }
    expect(board.movingWords('S1'), isNull, reason: 'a later read showed the save ended');
    expect(board.stories.firstWhere((story) => story.id == 'S1').state, 'Done');
  });

  // Harm: a move held for hours behind the tracker's limit reopens the live stream again and again, each time a whole
  // read for the planner, while that stream lists the save and would show its end itself.
  testWidgets('a save the live stream lists as pending opens no stream anew while it waits', (tester) async {
    final source = _CountedSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;
    final opened = source.opened;

    await board.move('S1', 'Done');
    await settle(tester);
    expect(board.pendingSaves, hasLength(1), reason: 'the live stream lists the save');
    for (var wait = 0; wait < 8; wait++) {
      await tester.pump(board.readWait * 16);
      await settle(tester);
    }
    expect(source.opened, opened, reason: 'the stream that lists the save stays the only one');
    expect(board.movingWords('S1'), 'Saving…');
    source.endSaveWritten(source.queuedSaves.single);
    await settle(tester);
    expect(board.movingWords('S1'), isNull, reason: 'the stream showed the save ended');
    expect(source.opened, opened);
  });

  // Harm: a card reads "saved" from a board that only shows another's move, before its own save is written.
  testWidgets('a board that shows the card where it went ends no save it does not show ended', (tester) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true
      ..quiet = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;

    await board.move('S1', 'Done');
    await settle(tester);
    source.quiet = false;
    // A board from before the save was queued, in which someone else moved the card there.
    final earlier = _board();
    ((earlier['stories'] as List).first as Map<String, dynamic>)['state'] = 'Done';
    source.push('checkout', {...earlier, 'pendingSaves': <Object>[]});
    await tester.pump();
    expect(board.movingWords('S1'), 'Saving…', reason: 'its own save is not shown ended');
    source.endSaveWritten(source.queuedSaves.single);
    await settle(tester);
    expect(board.movingWords('S1'), isNull, reason: 'the board showing it written ends it');
  });

  // Harm: a second move of the same card is refused by the person's own first move, which the tracker has not
  // written yet.
  testWidgets('a card moved again while its first save is queued is sent at once and written after it', (tester) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;

    await board.move('S1', 'Done');
    await settle(tester);
    await board.reopen('S1');
    await settle(tester);

    expect(source.moveCalls, hasLength(2), reason: 'the reopen did not wait for the close');
    expect(source.queuedSaves, hasLength(2));
    for (final save in source.queuedSaves.toList()) {
      source.endSaveWritten(save);
    }
    await settle(tester);
    expect(board.heldSaves, isEmpty, reason: 'the second save was judged on what the first left');
    expect(board.stories.firstWhere((story) => story.id == 'S1').state, 'Ready');
    expect(board.pending, isEmpty);
  });

  // Harm: a save the tracker refused after the person left is lost, or shown nowhere when the board opens again.
  testWidgets('a save ended held shows its reason on the card and in the held saves, also after opening again', (
    tester,
  ) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;
    await board.move('S2', 'Done');
    await settle(tester);
    final save = source.queuedSaves.single;

    source.endSaveHeld(save, 'S2 was changed elsewhere since it was read.');
    await settle(tester);
    expect(_cardText('S2', 'Saving…'), findsNothing, reason: 'no longer saving');
    expect(
      find.byKey(const Key('planning-card-refused S2')),
      findsOneWidget,
      reason: 'the card says its move was not saved',
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-card-refused S2'))).data,
      contains('S2 was changed elsewhere since it was read.'),
    );
    expect(board.heldSaves.single.id, save, reason: 'the board holds it for the person');
    expect(board.stories.firstWhere((story) => story.id == 'S2').state, 'Ready', reason: 'nothing was written');

    // The window is closed and opened again: a new board knows nothing of the move but what the planner holds.
    await tester.pumpWidget(const SizedBox());
    final again = await _show(tester, source);
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-card-refused S2'))).data,
      contains('S2 was changed elsewhere since it was read.'),
      reason: 'said on the card on every open',
    );
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: BoardHeldSavesView(board: again.boards.selected!)),
      ),
    );
    await settle(tester);
    expect(find.byKey(Key('held-save $save')), findsOneWidget, reason: 'and in the held saves, with Resend and Drop');
    expect(find.byKey(Key('held-save-resend $save')), findsOneWidget);
  });

  // Harm: a move that may stand on the tracker is told as not saved, so the person makes it a second time by hand.
  testWidgets('a move the tracker did not confirm is said as perhaps written on its card and in the held saves', (
    tester,
  ) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;
    await board.move('S2', 'Done');
    await settle(tester);
    final save = source.queuedSaves.single;
    const reason =
        'The save to S2 may have been written; the tracker did not say, and the planner is reading the board again '
        'to tell.';

    source.endSaveHeld(save, reason, ending: 'UNKNOWN');
    await settle(tester);

    expect(tester.widget<Text>(find.byKey(const Key('planning-card-refused S2'))).data, reason);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(child: BoardHeldSavesView(board: board)),
        ),
      ),
    );
    await settle(tester);
    String text(String key) => tester.widget<Text>(find.byKey(Key(key))).data!;
    expect(text('held-save-chip $save held'), 'Being looked up');
    expect(text('held-saves-explanation checkout'), isNot(contains('did not accept')));
    expect(
      find.byKey(const Key('held-saves-resend-all checkout')),
      findsNothing,
      reason: 'the planner sends it itself',
    );
    await tester.tap(find.byKey(Key('held-save-open $save')));
    await settle(tester);
    expect(text('held-save-why $save'), reason);
    expect(find.textContaining('not saved'), findsNothing);
    expect(source.moveCalls, hasLength(1));
  });

  // Harm: a board opened while the planner still writes the person's earlier moves shows them as standing still.
  testWidgets('a board opened anew shows a card saving while the planner\'s queue holds its move', (tester) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final first = await _show(tester, source);
    await first.boards.selected!.move('S3', 'Done');
    await settle(tester);
    await tester.pumpWidget(const SizedBox());

    final plans = await _show(tester, source);
    // Each card shows its open work, so the board needs the room to hold the card this test reaches.
    tester.view.physicalSize = const Size(1280, 1600);
    await settle(tester);
    expect(plans.boards.selected!.pending, isEmpty, reason: 'the new board sent nothing itself');
    expect(_cardText('S3', 'Saving…'), findsOneWidget, reason: 'the queued save shows on its card');
    source.endSaveWritten(source.queuedSaves.single);
    await settle(tester);
    expect(_cardText('S3', 'Saving…'), findsNothing, reason: 'gone once written');
  });

  // Harm: the person is held at a dialog, or kept from leaving, while the planner writes moves it already took.
  testWidgets('leaving with saves pending asks nothing', (tester) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    await plans.boards.selected!.move('S1', 'Done');
    await settle(tester);
    expect(source.queuedSaves, hasLength(1), reason: 'the save is pending');

    expect(plans.boards.hasPendingMoves, isFalse, reason: 'a queued save holds no leave');
    final context = tester.element(find.byType(Scaffold).first);
    final leaving = confirmPlanningLeave(context, plans.boards.sources);
    await settle(tester);
    expect(find.byType(AlertDialog), findsNothing, reason: 'no dialog asks');
    expect(await leaving, isTrue, reason: 'the leave goes on');
    // The save ends, so no later read of it is left waiting.
    source.endSaveWritten(source.queuedSaves.single);
    await settle(tester);
  });

  // Harm: a person's second move is refused by the first, since the planner's derived fields, worked out anew for the
  // board the first move leaves, look like a change made elsewhere.
  testWidgets('two moves in a row both reach the planner and are written, whatever fields the planner derives', (
    tester,
  ) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _derivedBoard()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;

    await board.move('S1', 'Done');
    await settle(tester);
    await board.move('S2', 'Done');
    await settle(tester);

    expect(board.moveProblem, isNull, reason: 'the second move is not refused by the first');
    expect(source.moveCalls, hasLength(2), reason: 'both moves reached the planner');
    for (final save in source.queuedSaves.toList()) {
      source.endSaveWritten(save);
    }
    await settle(tester);
    expect(board.heldSaves, isEmpty, reason: 'neither save is held for a field the other one derived');
    for (final story in ['S1', 'S2']) {
      expect(board.stories.firstWhere((each) => each.id == story).state, 'Done');
    }
  });

  // Harm: a planner that works its derived fields out anew for the board its pending saves leave makes the screen
  // refuse a move of an item that save leaves as it is.
  testWidgets('with a save pending, a target whose derived fields alone differ never refuses the move', (tester) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;
    await board.move('S1', 'Done');
    await settle(tester);
    // The planner derives a field of S2 anew that the board shown does not carry yet.
    ((source.boards['checkout']!['stories'] as List)[1] as Map<String, dynamic>)['leastPriority'] = 'P1';

    await board.move('S2', 'Done');
    await settle(tester);

    expect(board.moveProblem, isNull, reason: 'what the preview changes, S2 from Ready, is what the board shows');
    expect(source.moveCalls, hasLength(2));
    for (final save in source.queuedSaves.toList()) {
      source.endSaveWritten(save);
    }
    await settle(tester);
  });

  // Harm: a move of an item someone else moved meanwhile is saved from a state the person never saw.
  testWidgets('with a save pending, a target the planner holds in another state refuses the move', (tester) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;
    await board.move('S1', 'Done');
    await settle(tester);
    ((source.boards['checkout']!['stories'] as List)[1] as Map<String, dynamic>)['state'] = 'Building';

    await board.move('S2', 'Done');
    await settle(tester);

    expect(board.moveProblem, contains('Planning changed while S2 was moved'));
    expect(source.moveCalls, hasLength(1), reason: 'the move of S2 was not sent');
    source.endSaveWritten(source.queuedSaves.single);
    await settle(tester);
  });

  // Harm: the person leaves while a move is still on its way to the planner and it is lost, or is held at a question
  // once the planner has taken the move.
  testWidgets('leaving asks while a move is sent, and asks nothing once the planner took it', (tester) async {
    final gate = Completer<void>();
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true
      ..moveGate = gate;
    final plans = await _show(tester, source);
    final moving = plans.boards.selected!.move('S1', 'Done');
    await tester.pump();
    final context = tester.element(find.byType(Scaffold).first);

    final asked = confirmPlanningLeave(context, plans.boards.sources);
    await settle(tester);
    expect(find.text('Planning is saving'), findsOneWidget, reason: 'the planner has not answered the move yet');
    expect(find.byKey(const Key('planning-leave')), findsNothing);
    await tester.tap(find.byKey(const Key('planning-stay')));
    await settle(tester);
    expect(await asked, isFalse);

    gate.complete();
    await moving;
    await settle(tester);
    expect(source.queuedSaves, hasLength(1), reason: 'the planner took the move into its queue');
    final queued = confirmPlanningLeave(context, plans.boards.sources);
    await settle(tester);
    expect(find.byType(AlertDialog), findsNothing, reason: 'a queued save asks nothing');
    expect(await queued, isTrue);

    source.startSave(source.queuedSaves.single);
    await settle(tester);
    final saving = confirmPlanningLeave(context, plans.boards.sources);
    await settle(tester);
    expect(find.byType(AlertDialog), findsNothing, reason: 'a save being written asks nothing');
    expect(await saving, isTrue);
    source.endSaveWritten(source.queuedSaves.single);
    await settle(tester);
  });

  // Harm: the Planning board shows a panel of held saves above its columns, which gets in the way; held saves belong
  // under Needs you alone, and a refused card keeps its reason on itself.
  testWidgets('the Planning board shows no held saves above its columns, only the refused card\'s reason', (
    tester,
  ) async {
    final source = MockPlanningSource()
      ..boards['checkout'] = _board()
      ..queueMoves = true;
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;

    await board.move('S2', 'Done');
    await settle(tester);
    final save = source.queuedSaves.single;
    source.endSaveHeld(save, 'S2 was changed elsewhere since it was read.');
    await settle(tester);

    expect(find.byKey(const Key('held-saves checkout')), findsNothing, reason: 'no panel above the columns');
    expect(
      find.descendant(of: find.byKey(const Key('planning-board')), matching: find.byKey(Key('held-save $save'))),
      findsNothing,
      reason: 'the held save stands under Needs you, not on the Planning board',
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-card-refused S2'))).data,
      contains('S2 was changed elsewhere since it was read.'),
      reason: 'the card keeps its own words',
    );
  });

  group('the mock planner\'s queue', () {
    Future<(MockPlanningSource, MovePreview)> queued(String story) async {
      final source = MockPlanningSource()
        ..boards['demo'] = _board()
        ..queueMoves = true;
      final moves = [Move(story: story, to: 'Done')];
      final preview = await source.previewMoves('demo', moves);
      await source.saveMoves('demo', moves, preview.targets.versions, digest: preview.digest);
      return (source, preview);
    }

    // Harm: the stand-in refuses or holds a person's second move for fields it works out anew on the board its pending
    // saves leave, where the planner's versions change only for the items a save writes.
    test('a pending save changes the version of no item it does not write, previewed or written', () async {
      final source = MockPlanningSource()
        ..boards['demo'] = _derivedBoard()
        ..queueMoves = true;
      final shown = mockItemVersions(source.boards['demo']!);
      final moves = [const Move(story: 'S1', to: 'Done')];
      final preview = await source.previewMoves('demo', moves);
      await source.saveMoves('demo', moves, preview.targets.versions, digest: preview.digest);

      final second = await source.previewMoves('demo', [const Move(story: 'S2', to: 'Done')]);
      expect(second.targets.versions, {'S2': shown['S2']}, reason: 'S2 is previewed at the version the board shows');
      source.endSaveWritten(source.queuedSaves.single);
      final after = mockItemVersions(source.boards['demo']!);
      expect(after['S2'], shown['S2'], reason: 'writing S1 left S2 as it was');
      expect(after['S3'], shown['S3']);
      expect(after['S1'], isNot(shown['S1']), reason: 'S1 was written');
    });

    // Harm: on the window's mock board a queued move of one story makes every story the stand-in settles anew look
    // changed, so the person's next move of another story is refused.
    test(
      'on the mock board a queued move of ST293 leaves every other item at its version for a move of ST291',
      () async {
        final source = MockPlanningSource()..queueMoves = true;
        final shown = mockItemVersions(source.board('demo'));
        final first = [const Move(story: 'ST293', to: 'Rejected')];
        final preview = await source.previewMoves('demo', first);
        await source.saveMoves('demo', first, preview.targets.versions, digest: preview.digest);

        final second = await source.previewMoves('demo', [const Move(story: 'ST291', to: 'Rejected')]);
        expect(second.targets, isNotEmpty);
        for (final target in second.targets.versions.entries) {
          expect(target.value, shown[target.key], reason: '${target.key} is previewed at the version the board shows');
        }
      },
    );

    // Harm: the window's scenarios cannot tell a queued save from a written one, or end it as they need.
    test('a queued save waits until the test ends it, written or held', () async {
      final (source, _) = await queued('S1');
      final save = source.queuedSaves.single;
      expect(save, 'save-1');
      expect((source.boards['demo']!['pendingSaves'] as List).single, {
        'id': save,
        'state': 'QUEUED',
        'changes': [
          {'target': 'S1', 'field': 'state', 'saved': 'Done'},
        ],
      });
      source.startSave(save);
      expect(((source.boards['demo']!['pendingSaves'] as List).single as Map)['state'], 'SAVING');
      source.endSaveHeld(save, 'held for a test');
      expect(source.queuedSaves, isEmpty);
      expect(source.boards['demo']!['pendingSaves'], isEmpty);
      final held = (source.boards['demo']!['heldSaves'] as List).single as Map<String, dynamic>;
      expect(held['id'], save);
      expect(held['reason'], 'held for a test');
      expect(held['resendable'], isTrue);
      expect(() => source.endSaveWritten(save), throwsStateError, reason: 'an ended save is no longer queued');
      expect(() => source.startSave('save-9'), throwsStateError, reason: 'an unknown id is refused');
    });

    // Harm: Resend or Drop of a held save does nothing in the window's scenarios.
    test('a held save resent is queued again under its id, and one dropped is gone', () async {
      final (source, _) = await queued('S1');
      final save = source.queuedSaves.single;
      source.endSaveHeld(save, 'held');
      await source.resendSave('demo', save);
      expect(source.queuedSaves, [save], reason: 'queued again under the same id');
      expect(source.boards['demo']!['heldSaves'], isEmpty);
      source.endSaveHeld(save, 'held again');
      await source.dropSave('demo', save);
      expect(source.boards['demo']!['heldSaves'], isEmpty);
      expect(source.queuedSaves, isEmpty);
      await expectLater(source.dropSave('demo', save), throwsA(isA<PlanningRefusal>()));
      await expectLater(source.resendSave('demo', 'save-7'), throwsA(isA<PlanningRefusal>()));
    });

    // Harm: a save written over an item someone else changed meanwhile.
    test('a save whose item changed elsewhere since it was seen ends held, not written', () async {
      final (source, _) = await queued('S1');
      final board = source.boards['demo']!;
      source.boards['demo'] = {
        ...board,
        'stories': [
          for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
            story['id'] == 'S1' ? {...story, 'title': 'Renamed elsewhere'} : story,
        ],
      };
      source.endSaveWritten(source.queuedSaves.single);
      final held = (source.boards['demo']!['heldSaves'] as List).single as Map<String, dynamic>;
      expect(held['reason'], contains('S1'));
      expect(
        (source.boards['demo']!['stories'] as List).cast<Map<String, dynamic>>().first['state'],
        'Ready',
        reason: 'nothing was written',
      );
    });

    // Harm: the window's scenarios that never end a save themselves see it stand queued for good.
    test('without queueMoves a save is written at once and answered queued', () async {
      final source = MockPlanningSource()..boards['demo'] = _board();
      final moves = [const Move(story: 'S2', to: 'Done')];
      final preview = await source.previewMoves('demo', moves);
      final answer = await source.saveMoves('demo', moves, preview.targets.versions, digest: preview.digest);
      expect(answer.save, 'save-1');
      expect([for (final item in answer.items) (item.id, item.state)], [('S2', 'QUEUED')]);
      expect(source.queuedSaves, isEmpty);
      expect(source.boards['demo']!['pendingSaves'], isEmpty);
      expect((source.boards['demo']!['stories'] as List).cast<Map<String, dynamic>>()[1]['state'], 'Done');
    });
  });

  // Harm: the window cannot read the planner's answer to a queued save, or a board's pending saves.
  test('the queued answer and the pending saves are read as the planner sends them', () {
    final answer = SaveQueued.fromJson(
      wholeSaveQueued({
        'save': '11111111-1111-4111-8111-111111111111',
        'items': [
          {'id': 'I1', 'state': 'QUEUED'},
        ],
      }),
    );
    expect(answer.save, '11111111-1111-4111-8111-111111111111');
    expect(answer.items.single.id, 'I1');
    // A save that changes nothing is answered without a save, every item unchanged.
    final unchanged = SaveQueued.fromJson(
      wholeSaveQueued({
        'items': [
          {'id': 'I1', 'state': 'UNCHANGED'},
        ],
      }),
    );
    expect(unchanged.save, isNull);
    expect(unchanged.items.single.state, 'UNCHANGED');
    final snapshot = boardRead({
      'revision': 'r1',
      'states': <Object>[],
      'stories': <Object>[],
      'pendingSaves': [
        {
          'id': 'p1',
          'state': 'SAVING',
          'changes': [
            {'target': 'I1', 'field': 'state', 'saved': 'Done'},
          ],
        },
      ],
    });
    expect(snapshot.pendingSavesReported, isTrue);
    expect(snapshot.pendingSaves.single.state, 'SAVING');
    expect(snapshot.pendingSaves.single.changes.single.target, 'I1');
    expect(boardRead({'revision': 'r1'}).pendingSavesReported, isFalse);
  });
}

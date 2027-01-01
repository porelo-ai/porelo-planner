import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show HeldSave, Move, SaveQueued;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/fake_planning.dart';
import 'support/whole_answers.dart';

/// A planner that writes a move before it answers it: its stream brings the written board, which never listed the
/// save as pending, and only then does the answer come.
class _WritesFirst extends MockPlanningSource {
  final savesTold = ValueNotifier<int>(0);
  final reconnecting = ValueNotifier<bool>(false);

  /// Holds each move's answer until completed, its board written and shown by then.
  final answer = Completer<void>();

  /// Whether the stream brings the written board before the answer; else no board comes until a stream is opened anew.
  bool streamed = true;

  /// Whether the written board still shows the card where it was, as where the move's state is another's to set.
  bool elsewhere = false;

  int opened = 0;
  int listReads = 0;
  final _boards = StreamController<BoardSnapshot>.broadcast();

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    opened++;
    // Each stream tells the held saves once as it opens, as the planner's own does.
    Stream<BoardSnapshot> boards() async* {
      yield boardRead(planningSummary(board(project)));
      savesTold.value++;
      yield* _boards.stream;
    }

    return PlanningWatch(boards(), reconnecting, savesChanged: savesTold);
  }

  @override
  Future<List<HeldSave>> listHeldSaves(String project) async {
    listReads++;
    await Future<void>.delayed(const Duration(milliseconds: 5));
    return const [];
  }

  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<Move> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    final written = Map<String, dynamic>.of(board(project))..['revision'] = 'r2';
    if (!elsewhere) {
      written['stories'] = [
        {...(written['stories'] as List).first as Map<String, dynamic>, 'state': moves.single.to},
      ];
    }
    boards[project] = written;
    if (streamed) _boards.add(boardRead(planningSummary(board(project))));
    await answer.future;
    return SaveQueued.fromJson({
      'save': 'save-1',
      'items': [
        {'id': 'S1', 'state': 'QUEUED'},
      ],
    });
  }
}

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

Future<ProjectBoard> _shown(WidgetTester tester, _WritesFirst planner) async {
  final plans = MachinePlans(FakePlanningClient([provider('local', planner..boards['demo'] = _board())]));
  addTearDown(plans.dispose);
  await tester.pump(const Duration(milliseconds: 20));
  await tester.pump(const Duration(milliseconds: 20));
  return plans.boards.selected!;
}

void main() {
  // Harm: a move the planner saved stays "Saving…" and takes no other move, so the person is stuck at its card.
  testWidgets('a move whose written board came before its answer ends with the answer', (tester) async {
    final planner = _WritesFirst();
    final board = await _shown(tester, planner);

    final moved = board.move('S1', 'Done');
    await tester.pump(const Duration(milliseconds: 20));
    expect(board.snapshot?.revision, 'r2', reason: 'the written board is shown before the answer');
    expect(board.movingWords('S1'), 'Saving…', reason: 'unanswered, the move is still being sent');
    planner.answer.complete();
    await tester.pump(const Duration(milliseconds: 20));
    await moved;

    expect(board.movingWords('S1'), isNull, reason: 'the board shown has the move');
    expect(board.moveNotice, 'Planning changes saved.');
    expect(planner.opened, 1, reason: 'no board is read again for it');
  });

  // Harm: the one read that would free a card whose end no board shows leaves it saving as well.
  testWidgets('a move no board shows ended ends with the board read after the wait', (tester) async {
    final planner = _WritesFirst()..elsewhere = true;
    final board = await _shown(tester, planner);

    final moved = board.move('S1', 'Done');
    await tester.pump(const Duration(milliseconds: 20));
    planner.answer.complete();
    await tester.pump(const Duration(milliseconds: 20));
    await moved;
    expect(board.movingWords('S1'), 'Saving…', reason: 'nothing shows its end yet');

    await tester.pump(board.readWait);
    await tester.pump(const Duration(milliseconds: 20));
    await tester.pump(const Duration(milliseconds: 20));
    expect(planner.opened, 2, reason: 'the stream is opened anew once');
    expect(board.movingWords('S1'), isNull, reason: 'the board read after the save lists it nowhere');
  });
}

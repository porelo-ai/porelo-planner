import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show Move, SaveQueued;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';

/// A provider whose saves wait until a test lets them answer.
class _HeldSource extends FakePlanningSource {
  _HeldSource(super.board, {super.label});

  Completer<void> gate = Completer<void>();

  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<Move> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    await gate.future;
    return super.saveMoves(project, moves, seen, digest: digest, confirm: confirm, requestKey: requestKey);
  }
}

void main() {
  // Harm: leaving the planning place while a move's save is still out loses it without asking first.
  test('a move whose save is out holds a leave until it is answered', () async {
    final source = _HeldSource(smallBoard());
    final plans = MachinePlans(FakePlanningClient([provider('local', source)]));
    addTearDown(plans.dispose);
    await pumpEventQueue();
    final board = plans.boards.selected!;
    expect(board.live, isTrue, reason: 'the fake answered the watch');
    expect(plans.boards.hasPendingMoves, isFalse, reason: 'nothing is saved yet');

    final moving = board.move('S1', 'Finished');
    await pumpEventQueue();

    expect(board.pending.keys, ['S1']);
    expect(plans.boards.hasPendingMoves, isTrue, reason: 'its save is still out');
    source.gate.complete();
    await moving;
    await pumpEventQueue();
    expect(source.saves.single.$2.single.to, 'Finished');
    expect(plans.boards.hasPendingMoves, isFalse, reason: 'the provider confirmed the move');
  });

  // Harm: a save out on a provider that is no longer selected is lost on leaving without a question.
  test('a save out on a provider not shown still holds the leave', () async {
    final local = FakePlanningSource(smallBoard(), label: 'local');
    final other = _HeldSource(smallBoard(), label: 'other');
    final client = FakePlanningClient([provider('local', local), provider('other', other, project: 'second')]);
    final plans = MachinePlans(client);
    addTearDown(plans.dispose);
    await pumpEventQueue();
    plans.boards.select('second');
    await pumpEventQueue();
    final hidden = plans.boards.selected!;

    final moving = hidden.move('S2', 'Finished');
    await pumpEventQueue();
    plans.boards.select('demo');
    await pumpEventQueue();

    expect(plans.boards.selected, isNot(same(hidden)));
    expect(plans.boards.hasPendingMoves, isTrue);
    other.gate.complete();
    await moving;
    expect(plans.boards.hasPendingMoves, isFalse);
  });
}

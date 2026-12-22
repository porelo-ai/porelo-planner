import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show Move, SaveQueued;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/whole_answers.dart';

/// A provider whose save is queued and not written yet, and whose stream opened anew after it fails, so the board shows
/// what it took from the reply alone.
class _ReplyOnlySource extends FakePlanningSource {
  _ReplyOnlySource(super.board);

  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<Move> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    saves.add((project, moves, board['revision'] as String));
    seens.add(seen);
    storiesFailure = const PlanningRefusal('Unavailable');
    return SaveQueued.fromJson(
      wholeSaveQueued({
        'save': 'save-1',
        'items': [
          for (final move in moves) {'id': move.id, 'state': 'QUEUED'},
        ],
      }),
    );
  }
}

Map<String, dynamic> _closedBoard() {
  final board = smallBoard();
  final stories = (board['stories'] as List).cast<Map<String, dynamic>>();
  final second = stories[1];
  return {
    ...board,
    'stories': [
      stories[0],
      {
        ...second,
        'state': 'Finished',
        'closedAt': '2026-03-04T05:06:07Z',
        'issues': [
          {...(second['issues'] as List).cast<Map<String, dynamic>>().single, 'state': 'Finished'},
        ],
      },
    ],
  };
}

void main() {
  // Harm: a reopened story still shows Finished until the planner wrote the reopen, as if it had not been made.
  test('a story reopened shows in the state its reopen names while its save is queued', () async {
    final source = _ReplyOnlySource(_closedBoard());
    final plans = MachinePlans(FakePlanningClient([provider('local', source)]));
    addTearDown(plans.dispose);
    await pumpEventQueue();
    final board = plans.boards.selected!;
    expect(board.snapshot!.stories.firstWhere((story) => story.id == 'S2').closedAt, isNotNull);

    await board.move('S2', 'Backlog');
    await pumpEventQueue();

    expect(source.saves.single.$2.single.to, 'Backlog', reason: 'the reopen was sent');
    final story = board.snapshot!.stories.firstWhere((story) => story.id == 'S2');
    expect(board.displayedState(story), 'Backlog', reason: 'the state its reopen names');
    expect(board.movingWords('S2'), 'Saving…', reason: 'until the board shows it written');
    expect(board.moveProblem, isNull);
  });
}

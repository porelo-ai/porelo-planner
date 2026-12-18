import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';

/// A planner that counts the streams opened; the window's source offers no read of the stories beside them.
class _Planner extends MockPlanningSource {
  int opened = 0;

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    opened++;
    return super.watchStories(project);
  }
}

void main() {
  // Harm: with no live stream the window pages the planner's stories, which reads the whole tracker beside the
  // stream, in place of opening the shown project's stream and taking its first board.
  test('a board read without a live stream opens the stream anew and takes its first board, paging nothing', () async {
    final planner = _Planner()..boards['demo'] = mockPlanningBoard();
    final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
    addTearDown(() async {
      plans.dispose();
      await planner.end();
    });
    await pumpEventQueue();
    final board = plans.boards.selected!;
    expect(board.live, isTrue);
    expect(planner.opened, 1);

    planner.fail(StateError('the stream broke'));
    await pumpEventQueue();
    expect(board.live, isFalse, reason: 'no live stream');
    planner.boards['demo'] = {...planner.boards['demo']!, 'revision': 'r-after'};

    await board.reload();
    await pumpEventQueue();

    expect(planner.opened, 2, reason: 'the stream is opened anew');
    expect(board.snapshot?.revision, 'r-after', reason: 'its first board is the board');
    expect(board.live, isTrue);
  });

  // Harm: after a refusal for a stale revision the board shown stays the stale one until a poll, or a paged read
  // stands in for the stream's own board.
  test('a stale refusal opens the stream anew and shows its first board', () async {
    final planner = _Planner()..boards['demo'] = mockPlanningBoard();
    final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
    addTearDown(() async {
      plans.dispose();
      await planner.end();
    });
    await pumpEventQueue();
    final board = plans.boards.selected!;
    // The planner holds a board the stream has not told.
    planner.boards['demo'] = {...planner.boards['demo']!, 'revision': 'r-elsewhere'};

    await board.reload(fresh: true);
    await pumpEventQueue();

    expect(planner.opened, 2, reason: 'opened anew');
    expect(board.snapshot?.revision, 'r-elsewhere');
  });
}

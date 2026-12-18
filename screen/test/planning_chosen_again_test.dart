import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';

import 'support/fake_planning.dart';

/// A mock planner that counts the streams opened on it.
class _Planner extends MockPlanningSource {
  int opened = 0;

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    opened++;
    return super.watchStories(project);
  }
}

void main() {
  // Harm: the person chooses the only board of a project again after its stream failed, and nothing opens it: the
  // board stays without a stream until the window is restarted.
  test('choosing again the board already followed opens its failed stream anew', () async {
    final planner = _Planner();
    final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
    addTearDown(() async {
      plans.dispose();
      await planner.end();
    });
    await pumpEventQueue();
    final board = plans.boards.selected!;
    expect(board.live, isTrue);
    final opened = planner.opened;

    planner.fail(StateError('connection lost'));
    await pumpEventQueue();
    expect(board.live, isFalse);
    expect(planner.opened, opened, reason: 'nothing opens the stream of itself');

    board.selectThis!();
    await pumpEventQueue();
    expect(identical(plans.boards.selected, board), isTrue, reason: 'the only board of the project');
    expect(planner.opened, opened + 1, reason: 'the board chosen again opens its stream anew');
    expect(board.live, isTrue);
  });
}

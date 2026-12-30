import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectWorkReply;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/plans/plan_held_line.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/fake_planning.dart';

/// A planner whose stream tells held-save changes by `saves` events, as the planner's own does, and that counts the
/// reads of the project's running work.
class _Planner extends MockPlanningSource {
  _Planner() {
    boards['demo'] = mockPlanningBoard();
    projectWork['demo'] = {'runs': <Object>[], 'needsYou': <Object>[]};
  }

  final savesTold = ValueNotifier<int>(0);
  final reconnecting = ValueNotifier<bool>(false);

  /// How many times `GET /projects/demo/work` was read.
  int workReads = 0;

  /// Whether a read of the work fails.
  bool failing = false;

  @override
  Stream<BoardSnapshot> watchStories(String project) =>
      PlanningWatch(super.watchStories(project), reconnecting, savesChanged: savesTold);

  @override
  Future<ProjectWorkReply> readProjectWork(String project) {
    workReads++;
    if (failing) return Future.error(StateError('not answered'));
    return super.readProjectWork(project);
  }
}

/// A window that offers nothing beyond the board.
class _Window extends Fake implements PlanningHost {}

/// [board] at revision `moved-[n]` with its first issue moved to another state and its freshness told anew: a frame
/// that changes issues alone.
Map<String, dynamic> _issueMoved(Map<String, dynamic> board, int n) {
  final states = [for (final state in (board['states'] as List).cast<Map<String, dynamic>>()) state['name'] as String];
  var moved = false;
  return {
    ...board,
    'revision': 'moved-$n',
    'confirmedAt': '2026-12-09T09:0$n:00Z',
    'stories': [
      for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
        if (!moved && (story['issues'] as List?)?.isNotEmpty == true)
          () {
            moved = true;
            final issues = (story['issues'] as List).cast<Map<String, dynamic>>();
            return {
              ...story,
              'issues': [
                {...issues.first, 'state': states[n % states.length]},
                ...issues.skip(1),
              ],
            };
          }()
        else
          story,
    ],
  };
}

/// [board] at revision `worked` with the work of its first story that has work changed.
Map<String, dynamic> _workChanged(Map<String, dynamic> board) {
  var changed = false;
  return {
    ...board,
    'revision': 'worked',
    'stories': [
      for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
        if (!changed && story['work'] is Map<String, dynamic>)
          () {
            changed = true;
            return {
              ...story,
              'work': {...story['work'] as Map<String, dynamic>, 'comment': 'Changed by the run.'},
            };
          }()
        else
          story,
    ],
  };
}

Future<(_Planner, MachinePlans, ProjectBoard)> _opened() async {
  final planner = _Planner();
  final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
  addTearDown(() async {
    plans.dispose();
    await planner.end();
  });
  await pumpEventQueue();
  final board = plans.boards.selected!;
  expect(board.live, isTrue, reason: 'the stream brought the first board');
  return (planner, plans, board);
}

void main() {
  // Harm: the shown project's running work is read again on every frame, saves event and refresh, so each window asks
  // the planner for its work record over and over although no work changed.
  test('the shown project reads its work once on open, and not for a saves event, a refresh or issue moves', () async {
    final (planner, plans, board) = await _opened();
    expect(planner.workReads, 1, reason: 'read once the board is live');
    expect(plans.workOf(board)?.value, isA<ProjectWorkKnown>());

    planner.savesTold.value++;
    await pumpEventQueue();
    await board.reloadPlanning();
    await pumpEventQueue();
    for (var n = 1; n <= 3; n++) {
      planner.push('demo', _issueMoved(planner.board('demo'), n));
      await pumpEventQueue();
    }

    expect(board.snapshot?.revision, 'moved-3', reason: 'every frame was shown');
    expect(planner.workReads, 1, reason: 'no frame changed the work, so it was not read again');
  });

  // Harm: a plan's start waits for a sign-in, which changes no story, and the board never says so.
  testWidgets('a hold that changes no story is shown while a plan runs, and goes again', (tester) async {
    const nothing = {'runs': <Object>[], 'needsYou': <Object>[], 'plan': 'p1'};
    final planner = _Planner()..projectWork['demo'] = nothing;
    final plans = MachinePlans(FakePlanningClient([provider('local', planner)]));
    await tester.pump();
    final board = plans.boards.selected!;
    ProjectWorkReply read() => (plans.workOf(board)!.value as ProjectWorkKnown).read;
    expect(read().heldReasons, isEmpty);
    planner.projectWork['demo'] = {
      ...nothing,
      'planHeld': [
        {'code': 'SIGN_IN_NEEDED', 'text': 'claude has no sign-in here.', 'holds': <Object>[], 'agent': 'claude'},
      ],
    };
    planner.failing = true;
    await tester.pump(const Duration(seconds: 20));
    await tester.pump();
    expect(plans.workOf(board)!.value, isA<ProjectWorkUnknown>());
    planner.failing = false;
    await tester.pump(const Duration(seconds: 20));
    await tester.pump();
    expect(read().heldReasons.single.agent, 'claude', reason: 'one read that failed ends nothing');
    planner.projectWork['demo'] = {'runs': <Object>[], 'needsYou': <Object>[]};
    await tester.pump(const Duration(seconds: 20));
    await tester.pump();
    expect(read().heldReasons, isEmpty);
    final reads = planner.workReads;
    await tester.pump(const Duration(minutes: 2));
    expect(planner.workReads, reads, reason: 'no plan runs, so nothing is asked again');
    plans.dispose();
    await tester.runAsync(planner.end);
  });

  // Harm: a run's work changes on the shown board and the work read stays old, so its tasks and keys go stale.
  test('a frame whose work part changed reads the shown project\'s work once more', () async {
    final (planner, _, board) = await _opened();
    expect(planner.workReads, 1);

    planner.push('demo', _workChanged(planner.board('demo')));
    await pumpEventQueue();

    expect(board.snapshot?.revision, 'worked');
    expect(planner.workReads, 2, reason: 'the story\'s work changed');
  });

  // Harm: each short loss of the shown board's stream reads the project's work again on its return, though the work
  // part of the board did not change, so a flaky connection asks the planner for its work record over and over.
  test('a board back live with the same work part shows its work again without reading it', () async {
    final (planner, plans, board) = await _opened();
    expect(planner.workReads, 1);
    final work = plans.workOf(board)!;
    expect(work.value, isA<ProjectWorkKnown>());

    planner.reconnecting.value = true;
    await pumpEventQueue();
    expect(board.live, isFalse);
    expect(work.value, isA<ProjectWorkUnknown>(), reason: 'not known while the board is not live');
    planner.reconnecting.value = false;
    planner.push('demo', {...planner.board('demo'), 'revision': 'back'});
    await pumpEventQueue();

    expect(board.live, isTrue);
    expect(planner.workReads, 1, reason: 'the work part did not change');
    expect(work.value, isA<ProjectWorkKnown>(), reason: 'the last read shows again');

    planner.reconnecting.value = true;
    await pumpEventQueue();
    planner.reconnecting.value = false;
    planner.push('demo', _workChanged(planner.board('demo')));
    await pumpEventQueue();
    expect(planner.workReads, 2, reason: 'a return with changed work reads it once');
  });

  // Harm: the held line reads the running work beside the boards' own read, so each frame costs a second read.
  testWidgets('a held line given the work reads nothing itself', (tester) async {
    final planner = _Planner();
    final board = ProjectBoard(planner, 'demo')..runs.planner = planner;
    addTearDown(board.dispose);
    final work = ValueNotifier<ProjectWorkState>(const ProjectWorkUnknown('Not read in this test.'));
    addTearDown(work.dispose);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanHeldLine(board: board, host: _Window(), provider: 'workstation', work: work),
        ),
      ),
    );
    await tester.pump();
    expect(board.snapshot, isNotNull, reason: 'the board came');
    planner.push('demo', _workChanged(planner.board('demo')));
    await tester.pump();

    expect(planner.workReads, 0, reason: 'the line shows the work it was given and reads none');
  });
}

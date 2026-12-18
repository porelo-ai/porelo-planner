import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';

import 'package:porelo_planning/src/plans.dart';

/// Serves one board and nothing of a run or a plan.
class _Tracker extends Fake implements TrackerSource {
  final _boards = StreamController<BoardSnapshot>();

  @override
  String get label => 'tracker';

  @override
  Stream<BoardSnapshot> watchStories(String project) => _boards.stream;

  @override
  Future<BoardSnapshot> planningWorkflow(String project) async => versioned(smallBoard());

  @override
  Future<List<HeldSave>> listHeldSaves(String project) async => const [];
}

void main() {
  // Harm: the board of a project whose planner keeps no runs is not shown, or offers a start nobody can take.
  testWidgets('a board is shown from a tracker source alone and offers no start', (tester) async {
    final tracker = _Tracker();
    final boards = MachineBoards(
      FakePlanningClient([
        PlanningProvider(name: 'local', connected: true, projects: const ['demo'], tracker: tracker),
      ]),
    );
    addTearDown(boards.dispose);
    final working = smallBoard();
    ((working['stories'] as List).first as Map<String, dynamic>)['state'] = 'Building';
    tracker._boards.add(versioned(working));
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(boards: boards)),
      ),
    );
    await tester.pumpAndSettle();

    final board = boards.selected!;
    expect(board.stories, isNotEmpty);
    expect(find.text(board.stories.first.title), findsOneWidget);
    for (final story in board.stories) {
      expect(board.runs.startUnavailable(story), isNotNull, reason: 'no run can be started for ${story.id}');
    }
    expect(board.problem, isNull);
    expect(find.textContaining('does not offer'), findsNothing, reason: 'no planner is asked for a story at work');
  });
}

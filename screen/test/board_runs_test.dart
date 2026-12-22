import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

void main() {
  Future<(MockPlanningSource, ProjectBoard)> shown({bool held = false}) async {
    final source = MockPlanningSource()
      ..boards['demo'] = mockPlanningBoard()
      ..workHeld = held;
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(() async {
      board.dispose();
      await source.end();
    });
    await pumpEventQueue();
    return (source, board);
  }

  Story startable(ProjectBoard board) =>
      board.stories.firstWhere((story) => story.issues.isNotEmpty && board.runs.startUnavailable(story) == null);

  // Harm: before the planner told its runs, a story with a running task offers a second start.
  test('no story is started before the runs are told, after they cannot be read and once a frame was lost', () async {
    final (source, board) = await shown();
    final story = startable(board);
    for (final (what, change) in <(String, void Function())>[
      ('unavailable', () => source.pushWork('demo', {'frame': 0, 'unavailable': 'The work record is closed.'})),
      ('a lost frame', () => source.pushWork('demo', {'frame': 7})),
    ]) {
      change();
      expect(board.runs.known, isFalse, reason: what);
      expect(board.runs.startUnavailable(story), isNotNull, reason: what);
      expect(board.runs.holds(story.issues.first), isTrue, reason: 'a run that may stand holds its issue: $what');
      source.push('demo', mockPlanningBoard());
      await pumpEventQueue();
      expect(board.runs.startUnavailable(startable(board)), isNull, reason: 'known again after $what');
    }
    final (_, first) = await shown(held: true);
    expect(first.stories, isNotEmpty, reason: 'the board is shown without its runs');
    expect(first.runs.startUnavailable(first.stories.first), isNotNull);
  });

  // Harm: runs read with another board let a start through on what no longer stands.
  test('runs of another board revision start nothing until both name one', () async {
    final (source, board) = await shown();
    final story = startable(board);
    source.pushWork('demo', {'revision': 'later'});
    expect(board.runs.known, isTrue);
    expect(board.runs.joined, isFalse);
    expect(board.runs.startUnavailable(story), isNotNull);
  });

  // Harm: each save flashes a fault, as the board is told a moment before the runs that follow it.
  test('a board told ahead of its runs shows no fault and starts nothing until they follow', () async {
    final (source, board) = await shown();
    final story = startable(board);
    source
      ..workHeld = true
      ..push('demo', {...mockPlanningBoard(), 'revision': 'ahead'});
    await pumpEventQueue();
    expect(board.snapshot!.revision, 'ahead');
    expect(board.runs.known, isTrue, reason: 'the runs of before stand');
    expect(board.runs.problems, isEmpty);
    expect(board.problem, isNull);
    expect(board.runs.startUnavailable(board.stories.firstWhere((each) => each.id == story.id)), isNotNull);

    source.pushWork('demo', {'revision': 'ahead'});
    expect(board.runs.startUnavailable(board.stories.firstWhere((each) => each.id == story.id)), isNull);
  });
}

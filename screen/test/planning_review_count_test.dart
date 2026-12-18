import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';

/// One work, from Backlog through Building to Review, where a story waits for the person's review.
const _work = [
  {
    'state': 'Building',
    'from': ['Backlog'],
    'done': 'Review',
    'per': 'story',
    'modes': ['UNATTENDED'],
    'order': 'Build {story}',
    'models': {'codex': 'gpt'},
  },
];

/// A board with [review] stories in Review, where its work ends.
Map<String, dynamic> _board(int review) => {
  'revision': 'r1',
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Review', 'kind': 'REVIEW'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog', 'Building', 'Review', 'Finished'],
    },
  ],
  'work': _work,
  'faults': <Object>[],
  'repositories': ['repo'],
  'stories': [
    for (var n = 0; n < review; n++)
      {'id': 'R$n', 'title': 'A story', 'state': 'Review', 'priority': 'High', 'issues': <Object>[]},
  ],
};

void main() {
  // Harm: Needs you promising reviews for issues in review under a story still being built, though only a story as
  // a whole can be tested.
  test('the window counts the stories standing in review, never the issues in review', () async {
    final building = {
      ..._board(0),
      'stories': [
        {
          'id': 'B1',
          'title': 'A story',
          'state': 'Building',
          'priority': 'High',
          'issues': [
            for (final id in ['I1', 'I2'])
              {'id': id, 'repository': 'repo', 'title': 'An issue', 'state': 'Review', 'blockedBy': <String>[]},
          ],
        },
        {'id': 'R1', 'title': 'A story', 'state': 'Review', 'priority': 'High', 'issues': <Object>[]},
      ],
    };
    final local = MockPlanningSource()..boards['alpha'] = building;
    final plans = MachinePlans(FakePlanningClient([provider('local', local, project: 'alpha')]));
    addTearDown(() async {
      plans.dispose();
      await local.end();
    });
    await pumpEventQueue();

    expect(plans.boards.review.value, 1, reason: 'R1 alone stands in review; the two issues in review do not count');
  });

  // Harm: a hidden project's count replaces the shown board's, or a board that stopped answering keeps saying what
  // waits.
  test('the review count is that of the project selected and becomes unknown when it stops answering', () async {
    final local = MockPlanningSource()
      ..boards['alpha'] = _board(2)
      ..boards['beta'] = _board(1);
    final remote = MockPlanningSource()..boards['alpha'] = _board(1);
    final client = FakePlanningClient([
      provider('local', local, project: 'alpha'),
      provider('local2', local, project: 'beta'),
      provider('remote', remote, project: 'alpha'),
    ]);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      await local.end();
      await remote.end();
    });

    expect(plans.boards.review.value, isNull, reason: 'nothing read yet');
    await pumpEventQueue();

    expect(plans.boards.review.value, 2, reason: 'the selected alpha board supplies its review count');

    local.fail(StateError('gone'));
    await pumpEventQueue();

    // The other machine that plans alpha supplies the board once the shown one stopped answering.
    expect(plans.boards.sourceOf(plans.boards.selected!), 'remote');
    expect(plans.boards.review.value, 1, reason: 'the count is the other machine\'s, never the failed board\'s');

    remote.fail(StateError('gone'));
    await pumpEventQueue();

    expect(plans.boards.review.value, isNull, reason: 'no board of alpha answers any more');
  });

  // Harm: a count once known turns into "?" while a move is saved, so every move blanks the window's count.
  test('the count known before a move stays while it is saved', () async {
    // S2 of the small board stands in Review.
    final source = _HeldSource({...smallBoard(), 'work': _work});
    final plans = MachinePlans(FakePlanningClient([provider('local', source)]));
    addTearDown(plans.dispose);
    await pumpEventQueue();
    expect(plans.boards.review.value, 1, reason: 'the count as read');

    final moving = plans.boards.selected!.move('S1', 'Review');
    await pumpEventQueue();

    expect(plans.boards.review.value, 1, reason: 'the count known before the move, until the read after it');
    source.gate.complete();
    await moving;
  });

  // Harm: a moved issue still showing minutes left, which its new state may not have.
  test('a saved move drops the moved issue\'s minutes until the next read', () {
    final board = smallBoard();
    final stories = (board['stories'] as List).cast<Map<String, dynamic>>();
    final first = stories.first;
    final issue = (first['issues'] as List).first as Map<String, dynamic>;
    issue['minutesLeft'] = 30;
    final read = BoardSnapshot.from(board);
    expect(read.stories.first.issues.first.minutesLeft, 30, reason: 'the minutes as read');

    final saved = BoardSnapshot.saved(read, 'r2', {issue['id'] as String: 'Finished'}, const {});

    expect(saved.stories.first.issues.first.minutesLeft, isNull, reason: 'the moved issue');
  });
}

/// A provider whose saves wait until a test lets them answer.
class _HeldSource extends FakePlanningSource {
  _HeldSource(super.board);

  Completer<void> gate = Completer<void>();

  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<BoardMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    await gate.future;
    return super.saveMoves(project, moves, seen, digest: digest, confirm: confirm, requestKey: requestKey);
  }
}

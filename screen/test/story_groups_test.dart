import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue, State;
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/board/story_groups.dart';

import 'support/porelo_workflow.dart';
import 'support/whole_answers.dart';

Issue _issue(String id, String state, {List<String> blockedBy = const []}) => Issue.fromJson(
  wholeIssue({
    'id': id,
    'repository': 'repo',
    'title': 'Issue $id',
    'state': state,
    'size': 'S',
    'blockedBy': blockedBy,
  }),
);

final _states = [
  for (final (name, kind) in [
    ('Backlog', 'WAITING'),
    ('Implementing', 'WORKING'),
    ('Review', 'REVIEW'),
    ('Finished', 'CLOSED'),
    ('Rejected', 'CLOSED'),
  ])
    State.fromJson(wholeState({'name': name, 'kind': kind})),
];

/// Each issue's group, by its id.
Map<String, String> _groupOf(List<StoryIssueGroup> groups) => {
  for (final group in groups)
    for (final row in group.rows) row.issue.id: group.key,
};

void main() {
  // Harm: an issue shown ready to start while it waits on an open issue in another story or in no story, or one held as
  // blocked by work that is finished or that the board does not hold.
  test('an open blocker anywhere on the board blocks, a closed or absent one gives the issue its own state', () {
    final groups = groupStoryIssues(
      issues: [
        _issue('A1', 'Backlog', blockedBy: ['B1']),
        _issue('A2', 'Backlog', blockedBy: ['N1']),
        _issue('A3', 'Implementing', blockedBy: ['B2']),
        _issue('A4', 'Backlog', blockedBy: ['GONE']),
      ],
      board: [_issue('B1', 'Implementing'), _issue('B2', 'Finished'), _issue('N1', 'Backlog')],
      states: _states,
    );

    expect(_groupOf(groups), {
      'A1': 'blocked Blocked',
      'A2': 'blocked Blocked',
      'A3': 'working Implementing',
      'A4': 'waiting Backlog',
    }, reason: 'B1 and N1 are open, B2 is closed and GONE is not on the board');
    final blocked = groups.singleWhere((group) => group.kind == StoryGroupKind.blocked);
    expect(
      [for (final row in blocked.rows) row.blockers.map((each) => each.id).toList()],
      [
        ['B1'],
        ['N1'],
      ],
      reason: 'each blocked issue waits on its open blockers alone',
    );
  });

  // Harm: an issue in a state the workflow lacks vanishes from its story's page, review is read from a fixed state
  // name instead of its kind, or a finished issue's old blocker pulls it out of its closed group.
  test('a misfit goes to Other, review follows the kind of the state, and every closed state folds', () {
    final issues = [
      _issue('A1', 'Parked'),
      _issue('A2', 'Review', blockedBy: ['B1']),
      _issue('A3', 'Finished', blockedBy: ['B1']),
      _issue('A4', 'Rejected'),
      _issue('A5', ''),
    ];
    final board = [_issue('B1', 'Backlog')];

    final groups = groupStoryIssues(issues: issues, board: board, states: _states);
    expect(_groupOf(groups), {
      'A1': 'other Other',
      'A2': 'review Review',
      'A3': 'closed Finished',
      'A4': 'closed Rejected',
      'A5': 'other Other',
    }, reason: 'what waits for review or is closed is no longer left to build, so nothing blocks it');
    expect(
      [for (final group in groups) (group.kind, group.foldedByDefault)],
      [
        (StoryGroupKind.review, false),
        (StoryGroupKind.other, false),
        (StoryGroupKind.closed, true),
        (StoryGroupKind.closed, true),
      ],
      reason: 'the groups stand in their order and only the closed ones fold',
    );

    final unmarked = groupStoryIssues(
      issues: issues,
      board: board,
      states: [
        for (final state in _states)
          state.review ? State.fromJson(wholeState({'name': state.name, 'kind': 'WAITING'})) : state,
      ],
    );
    expect(
      _groupOf(unmarked)['A2'],
      'blocked Blocked',
      reason: 'not marked for review, Review is an ordinary waiting state, left to build',
    );
  });

  // Harm: a story whose issues are not all known reads as having nothing left, or one with nothing left as unknown.
  test('the head figures stay unknown without a count, and a count of nothing left stays 0', () {
    final unknown = StoryHeadFigures(null, _states);
    expect(
      [unknown.left, unknown.total, unknown.minutes, unknown.sizes, unknown.bar],
      everyElement(isNull),
      reason: 'no count, so no figure',
    );

    final done = StoryHeadFigures(
      StoryIssueCounter(_states, const {
        'Review',
      }, const []).count([_issue('A1', 'Review'), _issue('A2', 'Finished'), _issue('A3', 'Finished')]),
      _states,
    );
    expect((done.left, done.total), (0, 3), reason: 'nothing left of three');
    expect(done.sizes, isEmpty, reason: 'no open size');
    expect(done.bar, {
      StoryGroupKind.review: 1,
      StoryGroupKind.closed: 2,
    }, reason: 'the bar holds every counted issue by its group');
  });

  // Harm: the story page groups and counts an analyzed or estimated issue as waiting for review, though only the end
  // of the last work is review and the board and the planner count it as left to build.
  test('under Porelo\'s own rules an analyzed or estimated issue waits under its state and only Review is review', () {
    final states = [for (final state in poreloStates) State.fromJson(wholeState(state))];
    final groups = groupStoryIssues(
      issues: [_issue('A1', 'Analyzed'), _issue('A2', 'Estimated'), _issue('A3', 'Review')],
      board: const [],
      states: states,
    );
    expect(_groupOf(groups), {'A1': 'waiting Analyzed', 'A2': 'waiting Estimated', 'A3': 'review Review'});
    final figures = StoryHeadFigures(
      StoryIssueCounter(states, const {
        'Review',
      }, const []).count([_issue('A1', 'Analyzed'), _issue('A2', 'Estimated'), _issue('A3', 'Review')]),
      states,
    );
    expect(figures.bar, {StoryGroupKind.waiting: 2, StoryGroupKind.review: 1}, reason: 'the head counts as the page');
  });

  // Harm: an issue listed twice adds its minutes twice, so a run's end is proposed too late, or a wait outside the
  // workflow's states loses an issue from what is left.
  test('each issue counts once, and one in a state the workflow lacks is left but in no state', () {
    final counts = StoryIssueCounter(_states, const {'Review'}, const []).count([
      for (final state in ['Backlog', 'Backlog', 'Parked'])
        Issue.fromJson(
          wholeIssue({
            'id': state,
            'state': state,
            'size': state == 'Parked' ? '' : 'M',
            'blockedBy': <String>[],
            'minutesLeft': state == 'Parked' ? null : 40,
          }),
        ),
    ]);
    expect((counts.left, counts.states['Backlog'], counts.states['Parked']), (2, 1, null));
    expect((counts.minutes, counts.unestimated), (40, 1), reason: 'the issue without minutes is told apart');
    expect(counts.sizes, {'M': 1});
    expect(counts.unsized, 1);
  });
}

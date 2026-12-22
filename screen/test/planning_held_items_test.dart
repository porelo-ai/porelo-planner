import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue, State, Story;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

const _outside = 'Its state is none of the workflow\'s states, so no work starts on it.';
const _twice = 'Its id names another item too, so it can be neither worked nor moved until one id is changed.';
const _parent = 'Its parent is outside the project and is not shown.';
const _priority = 'It has no priority, so it is sorted as Medium.';

Map<String, dynamic> _warning(String kind, String text, {required bool holds}) => {
  'kind': kind,
  'text': text,
  'holds': holds,
  'holdsChange': holds,
};

/// A warning that its tracker disagrees with the state shown: it may hold work, never a move or an edit.
Map<String, dynamic> _trackerWarning(String kind, {required bool holds}) => {
  'kind': kind,
  'text': 'The tracker disagrees with its state.',
  'holds': holds,
  'holdsChange': false,
};

Map<String, dynamic> _issue(String id, String state, {List<Object>? warnings}) => {
  'id': id,
  'repository': 'repo',
  'title': 'Issue $id',
  'state': state,
  'size': 'S',
  'worker': 'MANUAL',
  'blockedBy': <String>[],
  'warnings': ?warnings,
};

Map<String, dynamic> _story(String id, String state, {List<Object>? issues, List<Object>? warnings}) => {
  'id': id,
  'title': 'Story $id',
  'state': state,
  'priority': 'High',
  'issues': issues ?? <Object>[],
  'warnings': ?warnings,
};

/// A live board in the states Ready, Building, Review and Finished, with the stories S1 named twice, S2 parked by hand, S3
/// parked by hand and named twice, S4 without a priority, S5 sound and S7 in Review; S5 holds the issues I1 to I3.
Future<ProjectBoard> _board({MockPlanningSource? given}) async {
  final source = given ?? MockPlanningSource();
  source.boards['demo'] = {
    'states': [
      {'name': 'Ready', 'kind': 'WAITING'},
      {'name': 'Building', 'kind': 'WORKING'},
      {'name': 'Review', 'kind': 'REVIEW'},
      {'name': 'Finished', 'kind': 'CLOSED'},
    ],
    'phases': [
      {
        'name': 'Work',
        'states': ['Ready', 'Building', 'Review', 'Finished'],
      },
    ],
    'stories': [
      _story('S1', 'Ready', warnings: [_warning('IdTwice', _twice, holds: true)]),
      _story('S2', 'Parked', warnings: [_warning('StateOutsideWorkflow', _outside, holds: true)]),
      _story(
        'S3',
        'Parked',
        warnings: [_warning('StateOutsideWorkflow', _outside, holds: true), _warning('IdTwice', _twice, holds: true)],
      ),
      _story('S4', 'Ready', warnings: [_warning('NoPriority', _priority, holds: false)]),
      _story(
        'S5',
        'Ready',
        issues: [
          _issue('I1', 'Ready', warnings: [_warning('ParentOutsideProject', _parent, holds: true)]),
          _issue('I2', 'Parked', warnings: [_warning('StateOutsideWorkflow', _outside, holds: true)]),
          _issue('I3', 'Ready'),
        ],
      ),
      _story(
        'S6',
        'Ready',
        issues: [
          _issue('I4', 'Ready', warnings: [_trackerWarning('ClosedUnderOpenState', holds: true)]),
          _issue('I5', 'Finished', warnings: [_trackerWarning('OpenUnderClosedState', holds: false)]),
        ],
      ),
      _story('S7', 'Review'),
    ],
    'revision': 'r1',
  };
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  addTearDown(() async {
    board.dispose();
    await source.end();
  });
  await pumpEventQueue();
  expect(board.takesMoves, isTrue, reason: 'the board is live and complete');
  return board;
}

Story _of(ProjectBoard board, String id) => board.stories.firstWhere((story) => story.id == id);

Issue _issueOf(ProjectBoard board, String id) =>
    board.stories.expand((story) => story.issues).firstWhere((issue) => issue.id == id);

List<String> _into(ProjectBoard board, bool Function(State) enters) => [
  for (final state in board.states)
    if (enters(state)) state.name,
];

void main() {
  // Harm: Start work is offered on a story the planner refuses to work, so the person waits on a refusal; a warning
  // that holds nothing must not take Start away.
  test(
    'a story a warning holds offers no Start, in the warning\'s words; one whose warning holds nothing does',
    () async {
      final board = await _board();

      expect(board.runs.startUnavailable(_of(board, 'S1')), 'the planner holds it: $_twice');
      expect(board.runs.startUnavailable(_of(board, 'S4')), isNull, reason: 'a missing priority holds nothing back');
      expect(board.runs.startUnavailable(_of(board, 'S5')), isNull);
      expect(
        board.runs.startUnavailable(_of(board, 'S7')),
        isNull,
        reason: 'a story waiting for review is started anew',
      );
    },
  );

  // Harm: a priority is offered on a story the planner refuses to edit.
  test('a story a warning holds offers no priority; one whose warning holds nothing does', () async {
    final board = await _board();

    expect(board.priorityUnavailable('S1'), 'the planner holds it: $_twice');
    expect(board.priorityUnavailable('S4'), isNull);
  });

  // Harm: a held story is dropped into a state the planner refuses, or one parked by hand cannot be set right by the
  // one move the planner takes, its close; an open story is offered no other open state.
  test('a held story moves only out of a state the workflow lacks, into a closed state', () async {
    final board = await _board();

    expect(_into(board, (state) => board.storyMayEnter(_of(board, 'S1'), state)), isEmpty, reason: 'named twice');
    expect(_into(board, (state) => board.storyMayEnter(_of(board, 'S2'), state)), [
      'Finished',
    ], reason: 'out of its unknown state by its close, never into work');
    expect(
      _into(board, (state) => board.storyMayEnter(_of(board, 'S3'), state)),
      isEmpty,
      reason: 'a second holding warning holds the move too',
    );
    expect(_into(board, (state) => board.storyMayEnter(_of(board, 'S5'), state)), [
      'Building',
      'Finished',
    ], reason: 'an open story is started or closed, never moved to another open state');
    expect(
      [
        for (final id in ['S1', 'S2', 'S3', 'S5']) board.heldInPlace(_of(board, id).state, _of(board, id).warnings),
      ],
      [true, false, true, false],
      reason: 'which cards take no drag',
    );

    await board.move('S1', 'Finished', revision: 'r1');

    expect(board.moveProblem, 'S1 was not moved: the planner holds it: $_twice');
    expect(_of(board, 'S1').state, 'Ready');
  });

  // Harm: the issue rows' move offers a held issue states the planner refuses.
  test('a held issue moves only out of a state the workflow lacks, into a waiting or closed state', () async {
    final board = await _board();

    expect(_into(board, (state) => board.issueMayEnter(_issueOf(board, 'I1'), state)), isEmpty);
    expect(_into(board, (state) => board.issueMayEnter(_issueOf(board, 'I2'), state)), ['Ready', 'Review', 'Finished']);
    expect(_into(board, (state) => board.issueMayEnter(_issueOf(board, 'I3'), state)), [
      'Ready',
      'Building',
      'Review',
      'Finished',
    ]);
  });

  // Harm: an issue its tracker closed under an open state is held from every move and edit, though only its work is
  // held; or one open under a closed state is held for a warning that holds nothing.
  test('an issue whose tracker disagrees with its state takes moves and edits; only the first holds work', () async {
    final board = await _board();
    final closedUnder = _issueOf(board, 'I4');
    final openUnder = _issueOf(board, 'I5');

    expect(closedUnder.warnings.holding, isTrue, reason: 'no work starts on it');
    expect(closedUnder.warnings.holdingChange, isFalse);
    expect(openUnder.warnings.holding, isFalse);
    expect(_into(board, (state) => board.issueMayEnter(closedUnder, state)), [
      'Ready',
      'Building',
      'Review',
      'Finished',
    ]);
    expect(_into(board, (state) => board.issueMayEnter(openUnder, state)), ['Ready', 'Building', 'Review', 'Finished']);
    expect(board.issuePriorityUnavailable(closedUnder, 'High'), isNull, reason: 'its priority may be edited');
    expect(board.labelsUnavailable('I4', story: false), isNull, reason: 'and its labels');
  });

  // Harm: the one move that sets such an issue right, into the state it shows, is dropped as no change, so the
  // person can never close or reopen it from the board.
  test('a move into the state an issue shows is sent while its tracker disagrees and dropped otherwise', () async {
    final source = MockPlanningSource();
    final board = await _board(given: source);

    await board.moveIssue('I3', 'Ready');
    expect(source.previewCalls, isEmpty, reason: 'an issue that agrees stays where it is');

    await board.moveIssue('I4', 'Ready');
    expect(source.previewCalls, hasLength(1), reason: 'closed on the tracker under Ready: reopened by the move');
    expect(source.previewCalls.single['moves'], [
      {'issue': 'I4', 'to': 'Ready'},
    ]);
    expect(board.moveProblem, isNull);
  });
}

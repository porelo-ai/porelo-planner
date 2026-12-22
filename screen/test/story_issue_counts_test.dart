import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/board/ui/board_filter_state.dart';

import 'support/story_work_support.dart';
import 'support/whole_work.dart';

/// A live board that answers [data].
Future<ProjectBoard> _board(Map<String, dynamic> data) async {
  final source = MockPlanningSource()..boards['demo'] = data;
  final board = ProjectBoard(source, 'demo');
  addTearDown(() async {
    board.dispose();
    await source.end();
  });
  await pumpEventQueue();
  expect(board.live, isTrue, reason: 'the board answered');
  return board;
}

/// The stories [filter] keeps on [board], in the board's order.
List<String> _kept(ProjectBoard board, PlanningFilter filter) {
  final state = BoardFilterState(board)..read(asked: filter, host: TestHost(), mounted: () => false);
  return [
    for (final story in board.stories)
      if (state.byWorkflow.keeps(story, state.applied)) story.id,
  ];
}

Map<String, dynamic> _issue(
  String id,
  String state, {
  List<String> blockedBy = const [],
  List<bool?> waits = const [],
  String? parent,
}) => {
  'id': id,
  'repository': 'repo',
  'title': 'Issue $id',
  'state': state,
  'blockedBy': blockedBy,
  'waitsOn': [
    for (final (index, done) in waits.indexed) {'reference': 'other/web#$index', 'done': done, 'link': null},
  ],
  'parent': parent,
};

Map<String, dynamic> _story(String id, List<Map<String, dynamic>> issues, {List<String> warnings = const []}) => {
  'id': id,
  'title': 'Story $id',
  'state': 'Backlog',
  'priority': 'High',
  'issues': issues,
  'warnings': [
    for (final kind in warnings) {'kind': kind, 'text': 'A warning.'},
  ],
};

Map<String, dynamic> _boardOf(List<Map<String, dynamic>> stories) => {
  'revision': 'r1',
  'states': const [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Implementing', 'kind': 'WORKING'},
    {'name': 'Review', 'kind': 'REVIEW'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': const [
    {
      'name': 'All',
      'states': ['Backlog', 'Implementing', 'Review', 'Finished'],
    },
  ],
  'work': [
    wholeWorkRule({
      'state': 'Implementing',
      'from': ['Backlog'],
      'done': 'Review',
    }),
  ],
  'faults': const <Object>[],
  'repositories': const ['repo'],
  'stories': stories,
  'issues': [_issue('OPEN', 'Implementing'), _issue('REVIEWED', 'Review'), _issue('DONE', 'Finished')],
};

void main() {
  // Harm: a filter hides a story whose work it names, or keeps one it does not, so the person misses blocked work.
  test('on the planner\'s recorded board each filter keeps the stories whose own issues match it', () async {
    final recorded = jsonDecode(File('test/served/mock/board-event.json').readAsStringSync()) as Map<String, dynamic>;
    final board = await _board({...recorded, 'issues': recorded['noStory']});

    expect(_kept(board, PlanningFilter.blocked), ['ST291', 'ST292']);
    expect(_kept(board, PlanningFilter.implementing), ['ST72', 'ST291', 'ST27', 'ST12', 'ST5', 'ST193']);
    expect(_kept(board, PlanningFilter.analysis), ['ST14']);
    expect(_kept(board, PlanningFilter.backlog), ['ST72', 'ST291', 'ST292', 'ST23', 'ST295']);
    expect(_kept(board, PlanningFilter.estimated), ['ST15']);
    expect(_kept(board, PlanningFilter.idea), isEmpty);
    expect(_kept(board, PlanningFilter.review), [
      for (final story in board.stories)
        if (story.state == 'Review') story.id,
    ]);
  });

  // Harm: work held back reads as ready, or work whose blocker is built reads as held back.
  test('an issue is blocked by an open blocker on the board or an outside wait not known to be done', () async {
    final board = await _board(
      _boardOf([
        _story('onBoard', [
          _issue('A1', 'Backlog', blockedBy: ['OPEN']),
        ]),
        _story('onReview', [
          _issue('A2', 'Backlog', blockedBy: ['REVIEWED']),
        ]),
        _story('onClosed', [
          _issue('A3', 'Backlog', blockedBy: ['DONE']),
        ]),
        _story('onUnheld', [
          _issue('A4', 'Backlog', blockedBy: ['GONE']),
        ]),
        _story('waits', [
          _issue('A5', 'Backlog', waits: [false]),
        ]),
        _story('waitsUnread', [
          _issue('A6', 'Backlog', waits: [true, null]),
        ]),
        _story('waitDone', [
          _issue('A7', 'Backlog', waits: [true]),
        ]),
        _story('inReview', [
          _issue('A8', 'Review', blockedBy: ['OPEN']),
        ]),
        _story('subIssue', [
          _issue('A9', 'Implementing'),
          _issue('A9.1', 'Backlog', blockedBy: ['OPEN'], parent: 'A9'),
        ]),
      ]),
    );

    expect(_kept(board, PlanningFilter.blocked), ['onBoard', 'waits', 'waitsUnread', 'subIssue']);
    expect(_kept(board, PlanningFilter.backlog), [
      'onReview',
      'onClosed',
      'onUnheld',
      'waitDone',
    ], reason: 'a blocked issue counts as blocked and not under its state');
    expect(_kept(board, PlanningFilter.implementing), ['subIssue']);
  });

  // Harm: a story the board shows in part counted as if all its issues were known.
  test('a story whose issues the board does not hold whole matches no filter over issues', () async {
    final board = await _board(
      _boardOf([
        _story('whole', [_issue('B1', 'Backlog')]),
        for (final kind in ['IssueOutsideProject', 'AlsoNeedsNotOnBoard', 'PastOnePage', 'BodyTooLong'])
          _story(kind, [_issue('B-$kind', 'Backlog')], warnings: [kind]),
        _story('otherWarning', [_issue('B2', 'Backlog')], warnings: ['NoPriority']),
      ]),
    );

    expect(_kept(board, PlanningFilter.backlog), ['whole', 'otherWarning']);
  });
}

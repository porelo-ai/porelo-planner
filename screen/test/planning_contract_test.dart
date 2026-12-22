import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show IssueReply, State, Story;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/whole_answers.dart';
import 'support/read_work.dart';

void main() {
  // Harm: a daemon outcome disappears because the client reads obsolete fields.
  test('task outcomes remain available on story work', () {
    final run = readRun({
      'atWork': false,
      'tasks': [
        {
          'task': 'story-repo',
          'role': mockRole('author'),
          'readLanded': <String>[],
          'ended': {
            'finished': false,
            'unpushed': 0,
            'why': 'Need access',
            'answer': 'Please grant access',
            'at': 'instant',
          },
        },
      ],
    });
    expect(run.ended?.reason, contains('Need access'));
  });

  // Harm: nested acceptance text is lost in the issue screen.
  test('issue details read the served nested record', () {
    final detail = IssueReply.fromJson(
      wholeIssueReply({
        'issue': {'id': 'item', 'whatMustBeTrue': 'Preserve the data.'},
        'revision': 'r1',
      }),
    );
    expect(detail.issue.whatMustBeTrue, 'Preserve the data.');
  });

  // Harm: a story's tested day read from an open or rejected story, or a board that fails on a story without one.
  test('a story reads the day it was closed, and none when the planner sends none', () {
    final closed = Story.fromJson(wholeStory({'id': 'ST1', 'state': 'Finished', 'closedAt': '2026-03-04T05:06:07Z'}));
    expect(closed.closedOn, DateTime.utc(2026, 3, 4, 5, 6, 7), reason: 'the tested day is read');
    expect(
      Story.fromJson(wholeStory({'id': 'ST1', 'state': 'Review', 'closedAt': null})).closedOn,
      isNull,
      reason: 'open',
    );
  });

  // Harm: a rejected story whose issue is held back is saved, yet the window says the planner did not confirm it.
  test('a story closed carries no issue held back, as the planner carries none', () {
    final states = [
      for (final (name, kind) in [
        ('Backlog', 'WAITING'),
        ('Review', 'REVIEW'),
        ('Done', 'CLOSED'),
        ('Cancelled', 'CLOSED'),
      ])
        State.fromJson(wholeState({'name': name, 'kind': kind})),
    ];
    final story = Story.fromJson(
      wholeStory({
        'id': 'ST1',
        'state': 'Backlog',
        'issues': [
          {'id': 'PL1', 'state': 'Backlog'},
          {
            'id': 'PL2',
            'state': 'Backlog',
            'warnings': [
              {'kind': 'UnknownWorker', 'text': 'Its worker is unknown.', 'holds': true, 'holdsChange': true},
            ],
          },
          {'id': 'PL3', 'state': 'Backlog', 'parent': 'PL2'},
          {'id': 'PL4', 'state': 'Review'},
        ],
      }),
    );
    expect(story.closedIssues(states, 'Cancelled')!.map((issue) => issue.id), [
      'PL1',
      'PL4',
    ], reason: 'neither the held issue nor the one under it');
    expect(story.closedIssues(states, 'Done')!.map((issue) => issue.id), [
      'PL4',
    ], reason: 'the first closed state completes, whatever the later one is named');
  });

  // Harm: after a save, a reopened story still showing the day it was closed until the board is read again.
  test('a save keeps the closed day of a story it left alone and drops it from one it moved', () {
    final story = Story.fromJson(
      wholeStory({
        'id': 'ST1',
        'state': 'Finished',
        'closedAt': '2026-03-04T05:06:07Z',
        'issues': [
          {'id': 'PL1', 'state': 'Finished'},
        ],
      }),
    );
    expect(story.withMoves({'PL9': 'Review'}, null).closedAt, isNotNull, reason: 'left alone');
    expect(story.withMoves(const {}, 'Backlog').closedAt, isNull, reason: 'reopened');
  });
}

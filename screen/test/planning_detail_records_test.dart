import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show IssueReply, Move, SaveQueued, StoryReply;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/whole_answers.dart';
import 'support/read_work.dart';

void main() {
  // Harm: findings lose their locations or an unknown severity crashes the issue screen.
  test('findings preserve numbers locations and unknown severity without invented values', () {
    final absent = readFinding({'number': 3});
    expect(absent.file, isNull);
    expect(absent.line, isNull);
    final finding = readFinding({
      'number': 4,
      'severity': 'LATER',
      'text': 'Check this',
      'file': 'lib/a.dart',
      'line': 0,
    });
    expect(finding.number, 4);
    expect(finding.severity, 'LATER');
    expect(finding.text, 'Check this');
    expect(finding.file, 'lib/a.dart');
    expect(finding.line, 0);
    expect(readFinding({'number': 1, 'line': 7}).fileNamed, isNull);
    expect(readFinding({'number': 1, 'file': 'lib/a.dart'}).line, isNull);
  });

  // Harm: empty optional strings render invalid locations.
  test('empty optional locations remain absent', () {
    expect(readFinding({'number': 1, 'file': '', 'line': 42}).fileNamed, isNull);
    expect(readFinding({'number': 1, 'file': ''}).fileNamed, isNull);
  });

  // Harm: a blocking finding is buried behind notes or readers lose the report order.
  test('blocking findings precede notes and unknown severities in stable report order', () {
    final reply = readIssueWork({
      'issue': 'A',
      'atWork': false,
      'needsYou': false,
      'readingStopped': false,
      'noRunHere': false,
      'attention': 'NONE',
      'findings': [
        {'number': 5, 'severity': 'NOTE'},
        {'number': 9, 'severity': 'BLOCKING'},
        {'number': 3, 'severity': 'LATER'},
        {'number': 8, 'severity': 'BLOCKING'},
        {'number': 2, 'severity': 'NOTE'},
      ],
    });
    expect(reply.orderedFindings.map((finding) => finding.number), [9, 8, 5, 2, 3]);
    expect(reply.findings!.map((finding) => finding.number), [5, 9, 3, 8, 2]);
  });

  // Harm: issue ownership or source text is lost and navigation reaches the wrong item.
  test('standalone records preserve source text revisions and ownership', () {
    final story = StoryReply.fromJson(
      wholeStoryReply({
        'story': {'id': 'S2', 'description': '# Source'},
        'revision': 'story-rev',
      }),
    );
    expect(story.story.id, 'S2');
    expect(story.revision, 'story-rev');
    expect(story.story.description, '# Source');
    final issue = IssueReply.fromJson(
      wholeIssueReply({
        'revision': 'issue-rev',
        'issue': {'id': 'I2', 'repository': 'frontend', 'whatMustBeTrue': 'First\nSecond'},
      }),
    );
    expect(issue.issue.id, 'I2');
    expect(issue.issue.repository, 'frontend');
    expect(issue.revision, 'issue-rev');
    expect(issue.issue.whatMustBeTrue, 'First\nSecond');
  });
  // Harm: the stand-in overwrites the daemon fixture's reported or absent issue owner.
  test('the stand-in preserves an explicit issue owner and explicit absence', () {
    final fixture = <String, dynamic>{
      'stories': [
        {
          'id': 'S2',
          'issues': [
            {'id': 'I2', 'story': 'S3'},
            {'id': 'I3', 'story': null},
            {'id': 'I4'},
          ],
        },
      ],
    };
    expect(mockPlanningIssue(fixture, 'I2')!['story'], 'S3');
    expect(mockPlanningIssue(fixture, 'I3')!['story'], isNull);
    expect(mockPlanningIssue(fixture, 'I4')!.containsKey('story'), isFalse);
  });
  // Harm: move serialization changes the selected issue, target or the queued save's id.
  test('issue move records preserve the exact wire fields and the queued save', () {
    const move = Move(issue: 'sample', to: 'Review');
    expect(move.toJson(), {'issue': 'sample', 'to': 'Review'});
    expect(SaveQueued.fromJson(wholeSaveQueued({'save': 'next', 'ignored': true})).save, 'next');
    expect(SaveQueued.fromJson(wholeSaveQueued(<String, dynamic>{})).save, isNull);
  });

  // Harm: a rejected batch partially changes the store or a write over an older version overwrites newer work.
  test('the move stand-in is atomic and uses the exact refusal contracts', () {
    final board = <String, dynamic>{
      'revision': 'r1',
      'states': [
        {'name': 'Ready', 'kind': 'WAITING'},
        {'name': 'Working', 'kind': 'WORKING'},
        {'name': 'Done', 'kind': 'CLOSED'},
      ],
      'stories': [
        {
          'id': 'story',
          'issues': [
            {'id': 'first', 'state': 'Working'},
            {'id': 'second', 'state': 'Working'},
          ],
          'work': <String, dynamic>{},
        },
      ],
    };
    expect(
      () => mockCheckSeen(board, {'first': 'old'}, ['first']),
      throwsA(
        isA<PlanningRefusal>().having((error) => error.name, 'name', 'ItemChanged').having(
          (error) => error.parameters,
          'parameters',
          {
            'changed': ['first'],
            'items': [
              {'id': 'first', 'gone': false},
            ],
          },
        ),
      ),
    );
    expect(
      () => mockCheckSeen(board, const {}, ['first']),
      throwsA(
        isA<PlanningRefusal>().having((error) => error.name, 'name', 'BasisIncomplete').having(
          (error) => error.parameters,
          'parameters',
          {
            'missing': ['first'],
          },
        ),
      ),
    );
    expect(
      () => applyPlanningMove(board, {
        'moves': [
          {'issue': 'first', 'to': 'Done'},
          {'story': 'story', 'to': 'Working'},
        ],
        'revision': 'r1',
      }),
      throwsA(
        isA<PlanningRefusal>().having((error) => error.name, 'name', 'EnteredOnlyByWork').having(
          (error) => error.parameters,
          'parameters',
          {'item': 'story', 'to': 'Working'},
        ),
      ),
    );
    expect(mockPlanningIssue(board, 'first')!['state'], 'Working');
    expect(
      () => applyPlanningMove(board, {
        'moves': [
          {'issue': 'first', 'to': 'unknown'},
        ],
        'revision': 'r1',
      }),
      throwsA(
        isA<PlanningRefusal>().having((error) => error.name, 'name', 'StateNotAllowed').having(
          (error) => error.parameters.keys.toSet(),
          'fields',
          {'item', 'from', 'to', 'reason'},
        ),
      ),
    );
    expect(
      () => applyPlanningMove(board, {
        'moves': [
          {'issue': 'missing', 'to': 'Done'},
        ],
        'revision': 'r1',
      }),
      throwsA(
        isA<PlanningRefusal>().having((error) => error.name, 'name', 'NoSuchIssue').having(
          (error) => error.parameters.keys.toSet(),
          'fields',
          {'issue'},
        ),
      ),
    );
    final moved = applyPlanningMove(board, {
      'moves': [
        {'issue': 'first', 'to': 'Done'},
      ],
      'revision': 'r1',
    });
    expect(mockPlanningIssue(moved, 'first')!['state'], 'Done');
    expect(mockPlanningIssue(moved, 'second')!['state'], 'Working');
    expect(mockPlanningIssue(board, 'first')!['state'], 'Working');
    expect(moved['revision'], isNot('r1'));
  });
}

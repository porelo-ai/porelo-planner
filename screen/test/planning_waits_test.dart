import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/board/ui/planning_issue_row.dart';

import 'support/story_work_support.dart';
import 'support/whole_answers.dart';

Map<String, dynamic> _issue({Object? waitsOn = const <Map<String, dynamic>>[]}) => {
  'id': 'PL1',
  'repository': 'repo',
  'title': 'Issue PL1',
  'state': 'Backlog',
  'size': 'S',
  'blockedBy': <String>[],
  'waitsOn': waitsOn,
  'parent': null,
  'link': 'https://example.org/issues/PL1',
  'worker': 'AGENT',
};

const _waits = [
  {'reference': 'other-org/done#1', 'done': true, 'link': 'https://github.com/other-org/done/issues/1'},
  {'reference': 'other-org/open#2', 'done': false, 'link': null},
  {'reference': null, 'done': null, 'link': null},
];

Future<void> _row(WidgetTester tester, Map<String, dynamic> issue) => tester.pumpWidget(
  MaterialApp(
    home: Scaffold(
      body: BoardIssueRow(issue: Issue.fromJson(wholeIssue(issue)), onOpen: () {}),
    ),
  ),
);

void main() {
  // Harm: a wait not known to be done is read as done, so the person takes a held issue as free.
  test('an empty waitsOn is nothing to wait on, and a wait holds until it is known to be done', () {
    final empty = Issue.fromJson(wholeIssue(_issue()));
    expect(empty.waitsOn, isEmpty);
    final waiting = Issue.fromJson(wholeIssue(_issue(waitsOn: _waits)));
    expect(waiting.waitsOn.map((wait) => (wait.spoken, wait.done)), [
      ('other-org/done#1', true),
      ('other-org/open#2', false),
      ('something not readable', null),
    ]);
    expect(waiting.waitsHolding.map((wait) => wait.spoken), ['other-org/open#2', 'something not readable']);
    expect(waiting.withState('Building').waitsOn, hasLength(3), reason: 'a moved issue keeps its waits');
  });

  // Harm: a row shows an issue free whose blocker in another repository is open or unknown.
  testWidgets('a row names the waits that still hold it', (tester) async {
    await _row(tester, _issue(waitsOn: _waits));
    expect(find.text('Waits on other-org/open#2, something not readable'), findsOneWidget);

    await _row(tester, _issue(waitsOn: [_waits.first]));
    expect(find.byKey(const Key('planning-waits PL1')), findsNothing, reason: 'a done wait holds nothing');
  });

  // Harm: the issue page hides what an issue waits on, or offers a link the planner did not give.
  testWidgets('the issue page lists each wait with its state and a link when it has one', (tester) async {
    final source = MockPlanningSource()
      ..boards['demo'] = {
        'revision': 'r1',
        'states': [
          {'name': 'Backlog', 'kind': 'WAITING'},
        ],
        'phases': [
          {
            'name': 'All',
            'states': ['Backlog'],
          },
        ],
        'work': <dynamic>[],
        'faults': <dynamic>[],
        'stories': [
          {
            'id': 'ST1',
            'title': 'A story',
            'state': 'Backlog',
            'priority': 'High',
            'link': 'https://example.org/stories/ST1',
            'issues': [_issue(waitsOn: _waits)],
          },
        ],
      };
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    final detail = ItemDetail(board, 'ST1', 'PL1');
    addTearDown(() async {
      detail.dispose();
      board.dispose();
      await tester.runAsync(source.end);
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: ListenableBuilder(
              listenable: detail,
              builder: (_, _) => BoardIssueView(
                detail: detail,
                onStory: (_) {},
                onIssue: (_) {},
                places: runPlaces(detail.board, unavailable: (task) => 'unknown $task'),
                openLink: (_) async {},
              ),
            ),
          ),
        ),
      ),
    );
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    await tester.pumpAndSettle();

    expect(find.text('Waits on'), findsOneWidget);
    for (final (spoken, state) in [
      ('other-org/done#1', 'done'),
      ('other-org/open#2', 'open'),
      ('something not readable', 'not read'),
    ]) {
      final wait = find.byKey(Key('planning-waits-on $spoken'));
      expect(wait, findsOneWidget, reason: spoken);
      expect(
        find.descendant(
          of: find.ancestor(of: wait, matching: find.byType(Wrap)).first,
          matching: find.text(state),
        ),
        findsOneWidget,
        reason: 'the state of $spoken',
      );
    }
    expect(find.byType(BoardWebLink), findsNWidgets(2), reason: 'the issue\'s own link and the done wait\'s');
  });
}

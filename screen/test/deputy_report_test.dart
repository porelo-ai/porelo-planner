import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart' show IssueReported, PassOver;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/needs_you_runs.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/deputy_report.dart';

import 'support/both_blocks.dart';
import 'support/story_work_support.dart';

const _run = '00000000-0000-4000-9000-0000000000aa';

/// A board whose issue AA1 asks for the report of its plan's deputy; with [atWork] its task works on, with
/// [readingStopped] its reading rounds are used up.
Map<String, dynamic> _board(Map<String, dynamic> reported, {bool atWork = false, bool readingStopped = false}) => {
  'revision': 'r1',
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Review', 'kind': 'REVIEW'},
  ],
  'phases': [
    {
      'name': 'Work',
      'states': ['Backlog', 'Building', 'Review'],
    },
  ],
  'work': [
    {
      'state': 'Building',
      'from': ['Backlog', 'Building'],
      'done': 'Review',
      'then': null,
      'blocked': null,
      'per': 'repository',
      'modes': ['UNATTENDED'],
      'order': 'Work {issues}',
      'models': {'codex': 'model'},
    },
  ],
  'stories': [
    {
      'id': 'ST1',
      'title': 'A reported story',
      'state': 'Building',
      'issues': [
        {
          'id': 'AA1',
          'repository': 'repo',
          'state': 'Building',
          'needsYou': true,
          'worker': 'AGENT',
          'readingStopped': readingStopped,
          'rounds': 0,
          'roundsMost': 2,
          'reported': reported,
        },
      ],
      'work': {
        'run': _run,
        'atWork': atWork,
        'tasks': [
          {
            'task': 'reported-task',
            'containerId': 'container',
            'machine': 'local',
            'repository': 'repo',
            'issues': ['AA1'],
            'state': 'Building',
            'done': 'Review',
            'mode': 'UNATTENDED',
            'agent': 'codex',
            'model': 'model',
            'role': mockRole('author'),
            'readLanded': <String>[],
            'since': '',
            'atWork': atWork,
            'ended': atWork
                ? null
                : {
                    'at': '2026-01-01T00:00:00Z',
                    'finished': false,
                    'why': 'Stopped by the planner',
                    'answer': '',
                    'unpushed': 0,
                  },
          },
        ],
        'issues': [
          {
            'issue': 'AA1',
            'reason': 'STOPPED_ON_REPORT',
            'needsYou': true,
            'readingStopped': readingStopped,
            'findings': <Object>[],
            'rounds': 0,
            'roundsMost': 2,
          },
        ],
      },
    },
  ],
};

Map<String, dynamic> _stalled(String outcome) => {
  'finding': 'STALLED',
  'plan': 'P1',
  'measured': 64,
  'bound': 60,
  'reason': 'No sign of work.',
  'outcome': outcome,
};

const _finding = 'The deputy of plan “The mock round” reported it: no sign of work for 64 minutes, 60 are allowed.';

/// The plan of the board's story, ended since the report, as the planner lists it.
Map<String, dynamic> _plan() => {
  'id': 'P1',
  'name': 'The mock round',
  'state': 'ENDED',
  'project': 'checkout',
  'revision': 4,
  'stories': [
    {'story': 'ST1'},
  ],
  'issues': 1,
  'built': 0,
  'bounds': {'end': '2099-01-01T18:00:00Z', 'tokens': 600000000},
  'needsYou': 1,
  'lanes': <Object>[],
};

void main() {
  late MockPlanningSource backend;
  late MockPlanningClient client;
  late FakeBlockHost host;
  late BothBlocks block;

  /// Shows the card of AA1 under Needs you, as the window does.
  Future<void> show(WidgetTester tester, Map<String, dynamic> board) async {
    tester.view
      ..physicalSize = const Size(1200, 900)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.runAsync(() async {
      backend = MockPlanningSource()
        ..boards['checkout'] = board
        ..machinePlans = [_plan()];
      client = MockPlanningClient.of(backend, projects: ['checkout']);
      host = FakeBlockHost();
      block = BothBlocks(host, client: client);
      await pumpEventQueue();
    });
    addTearDown(() async {
      block.dispose();
      host.dispose();
      client.dispose();
      await backend.end();
    });
    final row = block.panels.value.whereType<NeedsYouWork>().firstWhere((panel) => panel.row.issue?.id == 'AA1');
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: Builder(builder: row.build)),
      ),
    );
    await settle(tester);
  }

  // Harm: the person reads only that the issue needs them, not that a deputy had its task stopped and why, and is
  // offered to stop a task that is stopped already.
  testWidgets('a task stopped on a report says so, what the deputy found, and starts again or moves on', (
    tester,
  ) async {
    await show(tester, _board(_stalled('STOPPED')));

    expect(find.text('its task was stopped on a report of the deputy'), findsOneWidget, reason: 'why it asks');
    expect(find.text(_finding), findsOneWidget, reason: 'what the deputy found, of which plan');
    expect(find.byKey(const Key('story-work-start AA1')), findsOneWidget, reason: 'it may start again');
    expect(find.byKey(const Key('story-work-move-on AA1')), findsOneWidget, reason: 'it may move on');
    expect(find.byKey(const Key('story-work-stop AA1')), findsNothing, reason: 'nothing is left to stop');
  });

  // Harm: a second task starts beside the reported one that still works, or the person is told it was stopped.
  testWidgets('a task reported past the plan\'s stops of the hour still runs and is stopped, never started again', (
    tester,
  ) async {
    await show(tester, _board(_stalled('PERSON_ASKED'), atWork: true));

    expect(find.text('the deputy reported its task, which still runs'), findsOneWidget, reason: 'it works on');
    expect(find.text(_finding), findsOneWidget, reason: 'what the deputy found stays');
    expect(find.byKey(const Key('story-work-stop AA1')), findsOneWidget, reason: 'the person may stop it');
    expect(find.byKey(const Key('story-work-start AA1')), findsNothing, reason: 'no second task beside it');
    expect(find.byKey(const Key('story-work-move-on AA1')), findsNothing, reason: 'the issue is still worked');
  });

  // Harm: a task that ended by itself after the report can only be stopped, so the issue neither starts nor moves on.
  testWidgets('a task reported past the plan\'s stops of the hour that ended since starts again or moves on', (
    tester,
  ) async {
    await show(tester, _board(_stalled('PERSON_ASKED')));

    expect(find.text('the deputy reported its task'), findsOneWidget, reason: 'it runs no more');
    expect(find.text(_finding), findsOneWidget, reason: 'what the deputy found stays');
    expect(find.byKey(const Key('story-work-start AA1')), findsOneWidget, reason: 'it may start again');
    expect(find.byKey(const Key('story-work-move-on AA1')), findsOneWidget, reason: 'it may move on');
    expect(find.byKey(const Key('story-work-stop AA1')), findsNothing, reason: 'nothing is left to stop');
  });

  // Harm: the person decides on the reading and never learns that the deputy had its task stopped, or the Start the
  // card offers is held by the very reading it passes over.
  testWidgets('a report of too many rounds shows its finding and starts again or moves on, without a reading choice', (
    tester,
  ) async {
    await show(
      tester,
      _board({
        'finding': 'ROUNDS_EXCEEDED',
        'plan': 'P1',
        'measured': 3,
        'bound': 3,
        'reason': 'Read again and again.',
        'outcome': 'STOPPED',
      }, readingStopped: true),
    );

    expect(find.text('its task was stopped on a report of the deputy'), findsOneWidget, reason: 'why it asks');
    expect(
      find.text('The deputy of plan “The mock round” reported it: read in 3 rounds, 3 are allowed.'),
      findsOneWidget,
      reason: 'what the deputy found',
    );
    expect(find.byKey(const Key('story-work-start AA1')), findsOneWidget, reason: 'it may start again');
    expect(find.byKey(const Key('story-work-move-on AA1')), findsOneWidget, reason: 'it may move on');
    expect(find.byKey(const Key('story-work-stop AA1')), findsNothing, reason: 'nothing is left to stop');
    for (final choice in ['REVIEW_ANYWAY', 'ONE_MORE_ROUND', 'REWORK']) {
      expect(find.byKey(Key('reading-resolve AA1 $choice')), findsNothing, reason: 'the report asks, not the reading');
    }
    final board = block.boards.following!;
    final hold = board.runs.startHold(
      board.stories.single,
      passOver: const PassOver(issue: 'AA1', reason: 'STOPPED_ON_REPORT', run: _run),
    );
    expect(hold?.attention, isNull, reason: 'the Start passes over what the card shows');
  });

  // Harm: the person is told that a rule was broken but not which.
  testWidgets('a broken rule is shown by its name', (tester) async {
    await show(
      tester,
      _board({'finding': 'RULE_BROKEN', 'plan': 'P1', 'rule': 'Building', 'reason': 'Outside.', 'outcome': 'STOPPED'}),
    );

    expect(
      find.text('The deputy of plan “The mock round” reported it: it broke the work rule “Building”.'),
      findsOneWidget,
    );
  });

  // Harm: the row beside the plan says less than the one under Needs you, or a held Start names no cause.
  testWidgets('the story\'s attention says the report too', (tester) async {
    await show(tester, _board(_stalled('PERSON_ASKED'), atWork: true));
    final board = block.boards.following!;

    expect(board.runs.runAttention(board.stories.single)?.issues.single.causes, [
      'the deputy reported its task, which still runs',
      'it needs you',
    ]);
  });

  // Harm: a count of one reads as broken English, or a plan whose name is not known yet shows no plan.
  test('a report is told in words for every count and before its plan\'s name is read', () {
    DeputyReport told(String finding, int measured, int bound) => DeputyReport(
      IssueReported(finding: finding, plan: 'P1', measured: measured, bound: bound, reason: '', outcome: 'STOPPED'),
    );
    expect(
      told('STALLED', 1, 1).finding,
      'The deputy of plan “P1” reported it: no sign of work for 1 minute, 1 is allowed.',
    );
    expect(
      told('ROUNDS_EXCEEDED', 3, 3).finding,
      'The deputy of plan “P1” reported it: read in 3 rounds, 3 are allowed.',
    );
  });
}

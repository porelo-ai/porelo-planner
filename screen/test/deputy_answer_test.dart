import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlansList, ProjectRow, ProjectRowState, ProjectWorkReply;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/needs_you_runs.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/both_blocks.dart';
import 'support/fake_planning.dart';
import 'support/story_work_support.dart';
import 'support/whole_work.dart';

/// 14:05 of today where the test runs, as the planner writes it.
String _at(int minute) {
  final now = DateTime.now();
  return DateTime(now.year, now.month, now.day, 14, minute).toUtc().toIso8601String();
}

Map<String, dynamic> _answered(String answer, String askedFor, {int minute = 5}) => {
  'answer': answer,
  'plan': 'P1',
  'at': _at(minute),
  'reason': 'The registry answers again.',
  'askedFor': askedFor,
};

/// A task of the issue AA1 that failed at [ended], or is at work without one.
Map<String, dynamic> _task(String name, {String? ended}) => {
  'task': name,
  'containerId': name,
  'machine': 'local',
  'repository': 'repo',
  'issues': ['AA1'],
  'state': 'Implementing',
  'done': 'Review',
  'mode': 'UNATTENDED',
  'agent': 'codex',
  'model': 'model',
  'role': mockRole('author'),
  'readLanded': <String>[],
  'since': '',
  'atWork': ended == null,
  'ended': ended == null ? null : {'at': ended, 'finished': false, 'why': 'It failed', 'answer': '', 'unpushed': 0},
};

/// The task that failed before every answer.
final _failed = _task('failed-task', ended: '2026-01-01T00:00:00Z');

/// A board whose issue AA1 asks for [asks], or for nothing, with the deputy's last answer [answered],
/// after its run's [tasks].
Map<String, dynamic> _board(
  String revision, {
  String? asks,
  Map<String, dynamic>? answered,
  String state = 'Building',
  List<Map<String, dynamic>> tasks = const [],
}) => {
  'revision': revision,
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Implementing', 'kind': 'WORKING'},
    {'name': 'Review', 'kind': 'REVIEW'},
  ],
  'phases': [
    {
      'name': 'Work',
      'states': ['Backlog', 'Building', 'Implementing', 'Review'],
    },
  ],
  'stories': [
    {
      'id': 'ST1',
      'title': 'An answered story',
      'state': 'Building',
      'issues': [
        {
          'id': 'AA1',
          'title': 'An issue',
          'repository': 'repo',
          'state': state,
          'needsYou': asks != null,
          'attention': asks ?? 'NONE',
          'worker': 'AGENT',
          'rounds': 0,
          'roundsMost': 2,
          'answered': answered,
        },
      ],
      'work': {
        'run': '00000000-0000-4000-9000-0000000000aa',
        'atWork': tasks.any((task) => task['atWork'] == true),
        'tasks': tasks,
        'issues': [
          {
            'issue': 'AA1',
            'reason': asks ?? 'NONE',
            'needsYou': asks != null,
            'readingStopped': false,
            'findings': <Object>[],
            'rounds': 0,
            'roundsMost': 2,
          },
        ],
      },
    },
  ],
};

/// [board] with its issue AA1 in no story, whose run stands under the issue's own id.
Map<String, dynamic> _alone(Map<String, dynamic> board) {
  final story = (board['stories'] as List).cast<Map<String, dynamic>>().single;
  return {
    ...board,
    'stories': <Object>[],
    'issues': [
      {...(story['issues'] as List).cast<Map<String, dynamic>>().single, 'work': story['work']},
    ],
  };
}

Map<String, dynamic> _plan(String project) => {
  'id': 'P1',
  'name': 'The mock round',
  'state': 'RUNNING',
  'project': project,
  'revision': 4,
  'stories': [
    {'story': 'ST1'},
  ],
  'issues': 1,
  'built': 0,
  'bounds': {'end': '2099-01-01T18:00:00Z', 'tokens': 600000000},
  'needsYou': 0,
  'lanes': <Object>[],
};

/// Two projects of one planner, `first` shown and `second` not, whose running work the test sets.
class _Hidden extends FakePlanningSource {
  _Hidden() : super(smallBoard());

  Map<String, dynamic> work = {'runs': <Object>[], 'needsYou': <Object>[]};

  @override
  Future<ProjectWorkReply> readProjectWork(String project) async => ProjectWorkReply.fromJson(
    wholeProjectWork(project == 'second' ? work : {'runs': <Object>[], 'needsYou': <Object>[]}),
  );

  @override
  Future<PlansList> readPlans() async => PlansList.fromJson({
    'plans': [_plan('second')],
  });
}

PlanningProvider _listed(_Hidden source, {required int second}) => PlanningProvider(
  name: 'local',
  connected: true,
  projects: ['first', 'second'],
  tracker: source,
  planner: source,
  projectEntries: [
    ProjectRow(name: 'first', state: ProjectRowState.open, needsYou: 0, atWork: 0),
    ProjectRow(name: 'second', state: ProjectRowState.open, needsYou: second, atWork: 0),
  ],
);

const _needs = {'issue': 'I9', 'story': 'S9', 'reason': 'START_REFUSED', 'since': ''};

/// The work of I9, which asks where [asks], with the deputy's last answer.
Map<String, dynamic> _issue(Map<String, dynamic>? answered, {bool asks = false}) => {
  'issue': 'I9',
  'atWork': false,
  'needsYou': asks,
  'readingStopped': false,
  'noRunHere': false,
  'attention': asks ? 'START_REFUSED' : 'NONE',
  'answered': ?answered,
};

void main() {
  late MockPlanningSource backend;
  late MockPlanningClient client;
  late FakeBlockHost host;
  late BothBlocks block;

  Future<void> open(WidgetTester tester, Map<String, dynamic> board) async {
    tester.view
      ..physicalSize = const Size(1200, 1400)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.runAsync(() async {
      backend = MockPlanningSource()
        ..boards['checkout'] = board
        ..machinePlans = [_plan('checkout')];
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
  }

  Future<void> tell(WidgetTester tester, Map<String, dynamic> board) => tester.runAsync(() async {
    backend.push('checkout', board);
    await pumpEventQueue();
  });

  List<(String, BlockUrgency)> cards() => [for (final card in block.panels.value) (card.id, card.urgency)];

  Future<void> draw(WidgetTester tester) async {
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: ValueListenableBuilder(
              valueListenable: block.panels,
              builder: (context, panels, _) => Column(children: [for (final each in panels) each.build(context)]),
            ),
          ),
        ),
      ),
    );
    await settle(tester);
  }

  Future<void> seen(WidgetTester tester) async {
    await draw(tester);
    await tester.tap(find.text('Seen'));
    await tester.pump();
    await tester.runAsync(pumpEventQueue);
    await tester.pump();
  }

  const id = 'reading mock/checkout/AA1';

  // Harm: the window says an answered issue needs the person, or takes its card for resolved and raises a new one; or
  // one that asks anew stays among the answered, where nobody looks.
  testWidgets('a card keeps its id while its issue waits, is answered by the deputy and asks anew', (tester) async {
    await open(tester, _board('r1', asks: 'START_REFUSED'));
    expect(cards(), [(id, BlockUrgency.waiting)]);
    final board = block.boards.following!;
    expect(block.plans.needsCount(board), 1);

    await tell(tester, _board('r2', answered: _answered('RETRY_START', 'START_REFUSED')));
    expect(cards(), [(id, BlockUrgency.answered)], reason: 'answered, under the same id');
    expect(block.plans.needsCount(board), 0, reason: 'an answered issue waits for nobody');
    expect(board.runs.runAttention(board.stories.single), isNull, reason: 'and holds no start');

    await tell(tester, _board('r3', asks: 'FAILED'));
    expect(cards(), [(id, BlockUrgency.waiting)], reason: 'it asks anew');
    expect(block.plans.needsCount(board), 1);
  });

  // Harm: the person does not learn that a deputy acted for them, what it did or why; or is offered a second start
  // beside the deputy's.
  for (final (answer, askedFor, asked, did) in [
    ('RETRY_START', 'START_REFUSED', 'Porelo refused the start', 'had it started again'),
    ('OFFER_REWORK', 'BLOCKING_FINDINGS', 'its reading found what blocks it', 'sent it to rework once more'),
    ('RETURN_TO_WORKING', 'FAILED', 'its work failed', 'moved it back to Implementing'),
  ]) {
    testWidgets('a card answered with $answer says why it needed the person, what the deputy did and why', (
      tester,
    ) async {
      await open(
        tester,
        _board(
          'r1',
          answered: _answered(answer, askedFor),
          tasks: answer == 'RETURN_TO_WORKING' ? [_failed, _task('next-task')] : const [],
        ),
      );
      await draw(tester);

      expect(find.text('Answered · checkout · mock'), findsOneWidget);
      expect(find.text('It needed you: $asked'), findsOneWidget);
      expect(find.text('The deputy of plan “The mock round” $did at 14:05.'), findsOneWidget);
      expect(find.text('Its reason: The registry answers again.'), findsOneWidget);
      expect(find.bySubtype<ButtonStyleButton>(), findsOneWidget, reason: 'Seen is its one button');
      expect(find.text('Seen'), findsOneWidget);
    });
  }

  // Harm: an issue the deputy left to the person stands among the answered and is never decided, or says nothing of
  // the deputy's reason.
  for (final asks in ['FAILED', 'BLOCKING_FINDINGS']) {
    testWidgets('an issue that asks for $asks and was left to the person waits, with the deputy\'s reason', (
      tester,
    ) async {
      await open(tester, _board('r1', asks: asks, answered: _answered('LEAVE', asks, minute: 21)));
      expect(cards(), [(id, BlockUrgency.waiting)]);
      expect(block.plans.needsCount(block.boards.following!), 1);
      await draw(tester);

      expect(find.text('Needs you · checkout · mock'), findsOneWidget);
      expect(find.text('The deputy of plan “The mock round” left it to you at 14:21.'), findsOneWidget);
      expect(find.text('Its reason: The registry answers again.'), findsOneWidget);
      expect(find.byKey(const Key('story-work-stop AA1')), findsOneWidget, reason: 'the person can still act');
    });
  }

  group('an issue of no story', () {
    int waiting() => cards().where((card) => card.$2 == BlockUrgency.waiting).length;

    // Harm: the menu counts an issue that needs the person, and the page that should show it is empty; or the person
    // cannot stop its work there, or it comes back after they marked it seen.
    testWidgets('that waits has its card, as an issue of a story has, and is counted once', (tester) async {
      await open(tester, _alone(_board('r1', asks: 'START_REFUSED')));
      final board = block.boards.following!;
      expect(cards(), [(id, BlockUrgency.waiting)]);
      expect(block.plans.needsCount(board), waiting());
      await draw(tester);

      expect(find.text('Needs you · checkout · mock'), findsOneWidget);
      expect(find.text('AA1 — An issue'), findsOneWidget);
      expect(find.textContaining('story'), findsNothing);
      await tester.tap(find.byKey(const Key('story-work-stop AA1')));
      await tester.pumpAndSettle();
      expect(find.text('Stop work on AA1?'), findsOneWidget);
      expect(find.textContaining('The issue stays in its working state'), findsOneWidget);
      await tester.tap(find.byKey(const Key('story-work-stop-confirm')));
      await tester.pumpAndSettle();
      await tester.runAsync(pumpEventQueue);
      expect(board.actionProblem, isNull);
      expect(board.runs.read?.stories['AA1']?.issues.single.reason, 'STOPPED', reason: 'its own run was stopped');
    });

    testWidgets('that was marked seen stays away while it asks the same', (tester) async {
      await open(tester, _alone(_board('r1', asks: 'START_REFUSED')));
      await seen(tester);
      expect(cards(), isEmpty);
      await tell(tester, _alone(_board('r2', asks: 'START_REFUSED')));
      expect(cards(), isEmpty, reason: 'the mark stands');
      await tell(tester, _alone(_board('r3', asks: 'SAVE_REFUSED')));
      expect(cards(), [(id, BlockUrgency.waiting)], reason: 'it asks for another reason');
    });

    // Harm: the person never learns that a deputy acted for them on it.
    testWidgets('that the deputy answered tells of the answer and waits for nobody', (tester) async {
      await open(tester, _alone(_board('r1', answered: _answered('RETRY_START', 'START_REFUSED'))));
      expect(cards(), [(id, BlockUrgency.answered)]);
      expect(block.plans.needsCount(block.boards.following!), 0);
      await draw(tester);
      expect(find.text('Answered · checkout · mock'), findsOneWidget);
      expect(find.text('AA1 — An issue'), findsOneWidget);
      expect(find.text('It needed you: Porelo refused the start'), findsOneWidget);
      expect(find.text('The deputy of plan “The mock round” had it started again at 14:05.'), findsOneWidget);
      expect(find.bySubtype<ButtonStyleButton>(), findsOneWidget, reason: 'Seen is its one button');
      await seen(tester);
      expect(cards(), isEmpty);
    });

    // Harm: the card opens a story there is none of, or offers a start only a story has.
    testWidgets('whose task failed opens the issue and is listed once', (tester) async {
      await open(tester, _alone(_board('r1', asks: 'FAILED', tasks: [_failed])));
      expect(cards(), [(id, BlockUrgency.waiting)], reason: 'one card, which tells of the end too');
      expect(block.plans.needsCount(block.boards.following!), waiting());
      await draw(tester);
      expect(find.text('Open story'), findsNothing);
      expect(find.byKey(const Key('story-work-start AA1')), findsNothing);
      await tester.tap(find.text('Open issue'));
      await tester.pumpAndSettle();
      expect(
        find.descendant(of: find.byType(AlertDialog), matching: find.text('AA1 — An issue')),
        findsOneWidget,
        reason: 'the issue itself',
      );
    });

    // Harm: the menu counts an issue twice whose running plan asks for it already, in a row of its own.
    testWidgets('that waits for its plan\'s key is asked for by its plan alone', (tester) async {
      await open(tester, _alone(_board('r1', asks: 'NO_CERTIFIED_KEY')));
      final board = block.boards.following!;
      board.runs.keys = PlanKeys(FakeKeyCertifier(), machineOf: (_, _) => 'laptop')
        ..keysRead(
          board.runs.planner,
          'checkout',
          const PlanRunKeys(run: '00000000-0000-4000-9000-0000000000aa', plan: 'P1', keysWanted: null, keysLeft: null),
        );
      expect(board.runs.needing, 0);
    });
  });

  const ended = 'story ended mock/checkout/ST1';

  // Harm: beside the answered card another says the work ended and asks for a decision the deputy took already; or it
  // is gone although the deputy decided nothing.
  testWidgets('the failed task the deputy moved the issue back from has no card while its answer stands', (
    tester,
  ) async {
    final tasks = [_failed, _task('next-task')];
    await open(tester, _board('r1', asks: 'FAILED', tasks: [_failed]));
    expect(cards().map((card) => card.$1), [ended, id]);

    await tell(tester, _board('r2', answered: _answered('RETURN_TO_WORKING', 'FAILED'), tasks: tasks));
    expect(cards(), [(id, BlockUrgency.answered)]);
    await seen(tester);
    expect(cards(), isEmpty, reason: 'a seen answer still stands');

    await tell(tester, _board('r3', asks: 'FAILED', tasks: tasks));
    expect(cards().map((card) => card.$1), [ended, id], reason: 'the answer stands no more');

    final left = _answered('LEAVE', 'FAILED');
    await tell(tester, _board('r4', asks: 'FAILED', answered: left, tasks: tasks));
    expect(cards().map((card) => card.$1), [ended, id], reason: 'left to the person');
  });

  // Harm: a task that failed after the deputy's answer is never told.
  testWidgets('a task that failed after the answer has its card beside the answered one', (tester) async {
    final later = _at(50);
    final tasks = [_failed, _task('next-task', ended: later)];
    await open(tester, _board('r1', answered: _answered('RETURN_TO_WORKING', 'FAILED'), tasks: tasks));
    expect(cards(), [(ended, BlockUrgency.finishedBadly), (id, BlockUrgency.answered)]);
    expect(block.panels.value.whereType<NeedsYouWork>().first.row.ended?.at, later);
  });

  // Harm: an end the person marked seen comes back because the deputy answered in between.
  testWidgets('an end marked seen stays away after the deputy\'s answer stands no more', (tester) async {
    await open(tester, _board('r1', asks: 'FAILED', tasks: [_failed]));
    await tester.runAsync(() async {
      block.panels.value.whereType<NeedsYouWork>().firstWhere((card) => card.id == ended).onSeen();
      await pumpEventQueue();
    });
    expect(cards().map((card) => card.$1), isNot(contains(ended)));
    await tell(tester, _board('r2', answered: _answered('RETURN_TO_WORKING', 'FAILED'), tasks: [_failed]));
    await tell(tester, _board('r3', asks: 'FAILED', tasks: [_failed]));
    expect(cards().map((card) => card.$1), isNot(contains(ended)));
  });

  // Harm: an answer marked seen hides the issue when it needs the person again, or a later answer; or comes back each
  // time the issue's work goes on.
  testWidgets('an answer marked seen stays away and hides neither the issue asking anew nor a later answer', (
    tester,
  ) async {
    final first = _answered('RETRY_START', 'START_REFUSED');
    await open(tester, _board('r1', answered: first));
    await seen(tester);
    expect(cards(), isEmpty);

    await tell(tester, _board('r2', answered: first, state: 'Review'));
    expect(cards(), isEmpty, reason: 'its work went on; the answer is the same');

    await tell(tester, _board('r3', answered: _answered('RETRY_START', 'START_REFUSED', minute: 40)));
    expect(cards(), [(id, BlockUrgency.answered)], reason: 'a later answer, its asking missed by this window');
    await seen(tester);
    expect(cards(), isEmpty);

    await tell(tester, _board('r4', asks: 'START_REFUSED'));
    expect(cards(), [(id, BlockUrgency.waiting)], reason: 'it asks anew for the same reason');
  });

  // Harm: beside the plan the story still says the issue needs attention, or the answer stands there for ever.
  testWidgets('the story beside the plan tells of the answer until it is marked seen', (tester) async {
    await open(tester, _board('r1', answered: _answered('RETRY_START', 'START_REFUSED')));
    final board = block.boards.following!;
    final detail = ItemDetail(board, 'ST1', null);
    addTearDown(detail.dispose);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: ListenableBuilder(
            listenable: board,
            builder: (context, _) => SingleChildScrollView(
              child: Column(children: runPlaces(board).storySections(context, detail, board.stories.single)),
            ),
          ),
        ),
      ),
    );
    await settle(tester);
    expect(find.text('AA1: answered by the deputy'), findsOneWidget);
    await tester.tap(find.text('AA1: answered by the deputy'));
    await settle(tester);
    expect(find.text('The deputy of plan “The mock round” had it started again at 14:05.'), findsOneWidget);
    expect(find.text('Seen'), findsNothing, reason: 'it is marked seen under Needs you alone');
  });

  group('a project not shown', () {
    late _Hidden source;
    late FakePlanningClient listed;
    const hidden = 'reading local/second/I9';

    Future<void> start(int second, Map<String, dynamic> work) async {
      source = _Hidden()..work = work;
      listed = FakePlanningClient([_listed(source, second: second)]);
      host = FakeBlockHost();
      block = BothBlocks(host, client: listed);
      addTearDown(() async {
        block.dispose();
        host.dispose();
        listed.dispose();
        await source.close();
      });
      await pumpEventQueue();
    }

    // Harm: the card of an issue the deputy answered is taken for resolved, so what the deputy did is never told.
    test('its card keeps its id when the deputy answers its one item', () async {
      await start(1, {
        'runs': <Object>[],
        'needsYou': [_needs],
        'issues': [_issue(null, asks: true)],
      });
      expect(cards(), [(hidden, BlockUrgency.waiting)]);

      final told = <List<(String, BlockUrgency)>>[];
      block.panels.addListener(() => told.add(cards()));
      source.work = {
        'runs': <Object>[],
        'needsYou': <Object>[],
        'issues': [_issue(_answered('RETRY_START', 'START_REFUSED'))],
      };
      listed.providers = [_listed(source, second: 0)];
      await pumpEventQueue();
      expect(cards(), [(hidden, BlockUrgency.answered)]);
      expect(told.where((each) => each.isEmpty), isEmpty, reason: 'the card never left meanwhile');

      source.work = {
        'runs': <Object>[],
        'needsYou': [_needs],
        'issues': [_issue(null, asks: true)],
      };
      listed.providers = [_listed(source, second: 1)];
      await pumpEventQueue();
      expect(cards(), [(hidden, BlockUrgency.waiting)], reason: 'it asks anew');
    });

    // Harm: an item the person settled stays under Needs you for a project not shown.
    test('its card goes when its one item was settled without the deputy', () async {
      await start(1, {
        'runs': <Object>[],
        'needsYou': [_needs],
      });
      source.work = {'runs': <Object>[], 'needsYou': <Object>[]};
      listed.providers = [_listed(source, second: 0)];
      await pumpEventQueue();
      expect(cards(), isEmpty);
    });

    // Harm: why Porelo refused a start is told only where the project is shown.
    testWidgets('its card says why Porelo refused the start, in the words of the project shown', (tester) async {
      await tester.runAsync(
        () => start(1, {
          'runs': <Object>[],
          'needsYou': [_needs],
          'stories': [
            {
              'story': 'S9',
              'work': wholeRun({
                'issues': [
                  {
                    'issue': 'I9',
                    'needsYou': true,
                    'reason': 'START_REFUSED',
                    'startRefusal': {
                      'name': 'SignInNeeded',
                      'parameters': {'agent': 'claude'},
                      'detail': 'Sign in to claude.',
                    },
                  },
                ],
              }),
              'resavable': <Object>[],
            },
          ],
        }),
      );
      await draw(tester);
      expect(
        find.text('Porelo refused the start: claude is not signed in on this machine. Sign in to claude.'),
        findsOneWidget,
      );
      expect(find.textContaining('SignInNeeded'), findsNothing);
    });

    // Harm: the person reads less of the deputy's answer because another project is shown.
    testWidgets('its card says what the deputy did, or that it left the item to the person', (tester) async {
      await tester.runAsync(
        () => start(1, {
          'runs': <Object>[],
          'needsYou': [_needs],
          'issues': [_issue(_answered('LEAVE', 'START_REFUSED', minute: 21), asks: true)],
        }),
      );
      expect(cards(), [(hidden, BlockUrgency.waiting)]);
      await draw(tester);
      expect(find.text('The deputy of plan “The mock round” left it to you at 14:21.'), findsOneWidget);
      expect(find.text('Its reason: The registry answers again.'), findsOneWidget);
      expect(find.text('Porelo did not start its task'), findsOneWidget, reason: 'why it waits, in words');
      expect(find.textContaining('START_REFUSED'), findsNothing);
      expect(
        (block.panels.value.single as NeedsYouProjectItem).words,
        isNot(contains('START_REFUSED')),
        reason: 'nor is it found by the name',
      );

      await tester.runAsync(() async {
        source.work = {
          'runs': <Object>[],
          'needsYou': <Object>[],
          'issues': [_issue(_answered('RETRY_START', 'START_REFUSED'))],
          'stories': [
            {
              'story': 'S9',
              'work': wholeRun({
                'issues': [
                  {'issue': 'I9'},
                ],
              }),
              'resavable': <Object>[],
            },
          ],
        };
        listed.providers = [_listed(source, second: 0)];
        await pumpEventQueue();
      });
      await draw(tester);
      expect(find.text('I9 · S9 · second on local'), findsOneWidget, reason: 'its story still opens');
      expect(find.text('It needed you: Porelo refused the start'), findsOneWidget);
      expect(find.text('The deputy of plan “The mock round” had it started again at 14:05.'), findsOneWidget);
    });
  });
}

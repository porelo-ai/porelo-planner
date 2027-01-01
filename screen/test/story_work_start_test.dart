import 'dart:async';
import 'dart:math';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show PlanningStartTask, Story, StoryWorkOrder, StoryWorkProposal, StoryWorkRequest;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/block_work.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/read_work.dart';
import 'support/served_story_work.dart';
import 'support/story_work_support.dart';
import 'support/whole_answers.dart';

class _Source extends MockPlanningSource {
  _Source() {
    boards['demo'] = {
      'revision': 'r1',
      'states': [
        {'name': 'Backlog', 'kind': 'WAITING'},
        {'name': 'Building', 'kind': 'WORKING'},
      ],
      'phases': <Map<String, dynamic>>[],
      'stories': [
        {'id': 'ST1', 'state': 'Backlog', 'issues': <Map<String, dynamic>>[]},
      ],
    };
  }

  Completer<void>? orderGate;
  Object? refusal;
  int orders = 0;

  /// How the planner answers each task's start, in order; started where it says nothing.
  List<String> states = const [];

  /// The members of each task's start besides its offer and key, in order, where a test names them whole.
  List<Map<String, dynamic>> answers = const [];

  /// The members the first task has besides, where a test names them.
  Map<String, dynamic> first = const {};

  /// The mode its tasks are ordered in.
  String orderMode = 'AGENT';

  /// Whether the plan holds back every group of the order, so it answers no task.
  bool allWait = false;

  /// The standing tasks the work of each repository goes on in, as the planner names them with its proposal.
  Map<String, List<String>> goesOnIn = const {};

  /// The proposal, with an issue of its own for each standing task of `tools`.
  StoryWorkProposal _proposal() {
    final proposal = servedProposal();
    for (final repo in (proposal['repositories'] as List).cast<Map<String, dynamic>>()) {
      if (goesOnIn[repo['repository']] case final tasks?) repo['goesOnIn'] = tasks;
      if (repo['repository'] == 'tools') repo['issues'] = _toolsIssues;
    }
    return readProposal(proposal);
  }

  List<String> get _toolsIssues => [
    for (var task = 1; task <= max(1, goesOnIn['tools']?.length ?? 0); task++) 'TO$task',
  ];

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async =>
      _proposal();

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    orders++;
    if (orderGate case final gate?) await gate.future;
    if (refusal case final refusal?) throw refusal;
    final order = servedOrder()..remove('starts');
    // The planner orders the issues of one repository apart by the standing task that built each.
    final tools = (order['tasks'] as List).removeLast() as Map<String, dynamic>;
    final tasks = [
      ...(order['tasks'] as List).cast<Map<String, dynamic>>(),
      for (final (index, issue) in _toolsIssues.indexed)
        {
          ...tools,
          'offer': servedOffer(2 + index),
          'issues': [issue],
        },
    ];
    order['tasks'] = tasks;
    for (final task in tasks) {
      task['mode'] = orderMode;
    }
    tasks.first.addAll(first);
    if (allWait) {
      final held = {
        'revision': order['revision'],
        'tasks': const <Map<String, dynamic>>[],
        'starts': const <Map<String, dynamic>>[],
        'held': [
          for (final task in tasks)
            {
              'group': 'ST1/repo',
              'lane': 'repo',
              'task': task,
              'reason': 'LANE_BUSY',
              'reasonText': 'Another group works in the lane.',
            },
        ],
      };
      return readOrder(held, request: request, proposal: _proposal());
    }
    final served = answers.isEmpty
        ? servedStarts(order, states: states)
        : {
            ...order,
            'starts': [
              for (final (index, task) in tasks.indexed)
                {'offer': task['offer'], 'key': task['offer'], ...answers[index]},
            ],
          };
    return readOrder(served, request: request, proposal: _proposal());
  }
}

const _laptop = BlockMachine(
  id: 'laptop',
  name: 'laptop',
  kind: 'local',
  isThisComputer: true,
  current: true,
  watched: true,
  reached: true,
  reach: '',
  projects: [BlockProject('demo')],
);

/// The task in the container [container] as the window lists it, started by the key [key].
BlockTaskRow _row(String container, {required String key, String name = 'main'}) => BlockTaskRow(
  task: BlockTask(machine: 'laptop', project: 'demo', name: container),
  name: name,
  running: true,
  callerKey: key,
);

final _now = DateTime(2030, 1, 15, 9, 7);
const _waitsForKey = {'state': 'waiting', 'waitsOn': 'noCertifiedKey'};

void main() {
  late _Source source;
  late ProjectBoard board;
  final forms = <StoryWork>[];
  Future<StoryWork> form({PlanningPress? press, String mode = 'AGENT', PlanKeys? keys}) async {
    final work = planningStoryWork(board, board.stories.single, 'Building', press: press, keys: keys);
    forms.add(work);
    await work.load();
    work.chooseMode(mode);
    if (keys != null) work.setUntil('2030-01-15 18:30');
    return work;
  }

  setUp(() async {
    source = _Source();
    board = ProjectBoard(source, 'demo')..runs.planner = source;
    await pumpEventQueue();
  });
  tearDown(() async {
    for (final work in forms) {
      work.dispose();
    }
    forms.clear();
    board.dispose();
    await source.end();
  });

  // Harm: a late order is shown, and a key certified, for a board, provider, project or story no longer selected.
  test('a late order is not shown after its binding changes, and nothing is pressed for it', () async {
    for (final change in ['source', 'project', 'story', 'board']) {
      final next = _Source();
      addTearDown(next.end);
      final pressed = <PlanningStartTask>[];
      source.states = ['waiting'];
      final work = await form(press: (source, project, story, task) async => pressed.add(task));
      source.orderGate = Completer<void>();
      final pending = work.start();
      switch (change) {
        case 'source':
          await board.changeProject(next, 'demo', bound: () => board.runs.planner = next);
        case 'project':
          await board.changeProject(source, 'other', bound: () => board.runs.planner = source);
        case 'story':
          work.story = Story.fromJson(wholeStory({'id': 'ST2'}));
        case 'board':
          work.board = ProjectBoard(source, 'demo')..runs.planner = source;
          addTearDown(work.board.dispose);
      }
      source.orderGate!.complete();
      source.orderGate = null;
      expect(await pending, isFalse, reason: change);
      expect(pressed, isEmpty, reason: change);
      if (forms.remove(work)) work.dispose();
      await board.changeProject(source, 'demo', bound: () => board.runs.planner = source);
      source.push('demo', {...source.boards['demo']!, 'revision': 'r1'});
      await pumpEventQueue();
    }
  });

  // Harm: an order the planner took reads as failed because the board changed meanwhile, so the person orders again
  // beside running tasks and the start that waits for their key is never pressed.
  for (final change in ['revision', 'generation', 'run']) {
    test('an order the planner answered stands as taken though the board changed by $change meanwhile', () async {
      final pressed = <PlanningStartTask>[];
      source.states = ['waiting'];
      final work = await form(press: (source, project, story, task) async => pressed.add(task));
      source.orderGate = Completer<void>();
      final pending = work.start();
      switch (change) {
        case 'revision':
          source.push('demo', {...source.boards['demo']!, 'revision': 'r2'});
        case 'generation':
          await board.retry();
        case 'run':
          source.push('demo', {
            ...source.boards['demo']!,
            'stories': [
              {
                'id': 'ST1',
                'state': 'Backlog',
                'issues': <Map<String, dynamic>>[],
                'work': {
                  'atWork': true,
                  'tasks': [
                    {'task': 'main', 'atWork': true, 'role': mockRole('author'), 'readLanded': <String>[]},
                  ],
                },
              },
            ],
          });
      }
      await pumpEventQueue();
      source.orderGate!.complete();
      source.orderGate = null;

      expect(await pending, isTrue, reason: 'the planner took the order');
      expect(work.tasks, hasLength(2), reason: 'the order is shown as taken');
      expect(pressed, hasLength(1), reason: 'the one start that waits for the person\'s key is pressed');
    });
  }

  // Harm: a stop of the run while its order was out leaves a key certified, or a start pressed, for tasks the person
  // ended.
  test('an order whose run was stopped while it was out is not shown and nothing is pressed', () async {
    final pressed = <PlanningStartTask>[];
    source.states = ['waiting'];
    final work = await form(press: (source, project, story, task) async => pressed.add(task));
    source.orderGate = Completer<void>();
    final pending = work.start();
    board.runs.runOf('ST1').cancel();
    source.orderGate!.complete();
    source.orderGate = null;

    expect(await pending, isFalse, reason: 'the run was stopped');
    expect(work.tasks, isEmpty);
    expect(pressed, isEmpty);
  });

  // Harm: an order the planner took while the form was closing reads as failed, so the board offers a second start
  // beside running tasks, or a start that waits for the person's key is never pressed.
  test('an order taken after the form closed stands as taken and its waiting start is pressed', () async {
    final pressed = <PlanningStartTask>[];
    source.states = ['waiting'];
    final work = await form(press: (source, project, story, task) async => pressed.add(task));
    source.orderGate = Completer<void>();
    final pending = work.start();
    work.dispose();
    forms.remove(work);
    source.orderGate!.complete();
    source.orderGate = null;
    expect(await pending, isTrue, reason: 'the planner took the order');
    expect(pressed, hasLength(1), reason: 'the start that waits for the person\'s key is pressed');
    expect(board.runs.startUnavailable(board.stories.single), isNotNull, reason: 'the taken order holds the story');
  });

  // Harm: a second order of the same story goes out while the first is still with the planner.
  test('a second start is unavailable until the first order is refused', () async {
    final first = await form();
    final second = await form();
    source.orderGate = Completer<void>();
    source.refusal = mockRefusal('WorkConflict', {'detail': 'Taken.'});
    final pending = first.start();
    expect(second.canStart, isFalse);
    expect(await second.start(), isFalse);
    expect(source.orders, 1);
    source.orderGate!.complete();
    expect(await pending, isFalse, reason: 'the planner refused the order');
    expect(second.canStart, isTrue);
  });

  // Harm: a successful but unreported order allows a duplicate order before the board shows its run.
  test('a taken order blocks another start until its reported work ends', () async {
    final first = await form();
    final second = await form();
    expect(await first.start(), isTrue);
    expect(second.canStart, isFalse);
    expect(await second.start(), isFalse);
    expect(source.orders, 1);
    for (final running in [true, false]) {
      source.push('demo', {
        ...source.boards['demo']!,
        'stories': [
          {
            'id': 'ST1',
            'state': 'Backlog',
            'issues': <Map<String, dynamic>>[],
            'work': {
              'atWork': running,
              'tasks': [
                {'task': 'main', 'atWork': running, 'role': mockRole('author'), 'readLanded': <String>[]},
              ],
            },
          },
        ],
      });
      await pumpEventQueue();
      expect(second.canStart, !running);
    }
  });

  // Harm: a story ordered once can never be ordered again while its machine records no run.
  test('a taken order releases the story on the next board that shows no run', () async {
    final first = await form();
    expect(await first.start(), isTrue);
    final second = await form();
    expect(second.canStart, isFalse, reason: 'held until a board answers');
    source.push('demo', {...source.boards['demo']!, 'revision': 'r1'});
    await pumpEventQueue();
    expect(board.runs.startUnavailable(board.stories.single), isNull);
  });

  // Harm: the screen starts a task through the window, so an order the planner took reads as failed because the window
  // could not start it, or a start that waits for a key reads as a failure.
  test('an order reads as started once the planner took it, and a start waiting for a key is no failure', () async {
    source.states = ['started', 'waiting'];
    final work = await form();

    expect(await work.start(), isTrue, reason: 'the order reads as started once the planner took it');

    expect(work.tasks.first.started?.container, 'container-${servedOffer(1)}');
    expect(work.tasks.first.problem, isNull);
    expect(work.tasks.last.started, isNull);
    expect(work.tasks.last.problem, isNull, reason: 'a start waiting for a key is no failure');
  });

  // Harm: an order whose groups all wait is read as a failure, so the wizard stays open and the person orders twice.
  test('an order whose groups all wait answers no task, is taken and closes as started', () async {
    source.allWait = true;
    final work = await form();

    expect(await work.start(), isTrue, reason: 'no task is no refusal: the planner took the order');
    expect(work.problem, isNull, reason: 'nothing failed');
    expect(work.tasks, isEmpty, reason: 'no task is placed to start now');
  });

  // Harm: a start Porelo refused reads as started, or its refusal hides the task the planner did start.
  test('a refused start is said on its task with Porelo\'s words, and the order still reads as taken', () async {
    source.states = ['started', 'refused'];
    final work = await form();

    expect(await work.start(), isTrue);

    expect(work.tasks.first.started?.container, 'container-${servedOffer(1)}');
    expect(work.tasks.last.started, isNull);
    expect(work.tasks.last.refusal?.name, 'AgentNotOffered');
    expect(work.tasks.last.problem, contains('No.'));
  });

  // Harm: the key of a task the person works with is never certified, so the planner waits for it for ever; or one is
  // certified for a task already started, or for one of the plan, whose plan holds its keys.
  test('only a task worked with the person that waits for its key is pressed, once', () async {
    source.states = ['waiting', 'waiting'];
    final pressed = <PlanningStartTask>[];
    final work = await form(press: (source, project, story, task) async => pressed.add(task));

    expect(await work.start(), isTrue);

    expect([for (final task in pressed) task.offer], [servedOffer(1), servedOffer(2)]);
    source.states = ['started', 'waiting'];
    pressed.clear();
    source.push('demo', {...source.boards['demo']!, 'revision': 'r1'});
    await pumpEventQueue();
    final again = await form(press: (source, project, story, task) async => pressed.add(task));
    expect(await again.start(), isTrue);
    expect([for (final task in pressed) task.offer], [servedOffer(2)]);
  });

  // Harm: a refused press, as a key the window could not certify, is lost and the person never learns why.
  test('a press the window refuses is said on the board, and the order stays taken', () async {
    source.states = ['waiting'];
    final work = await form(
      press: (source, project, story, task) async => throw const PlanningRefusal('NotCertified', {}, 'No agent.'),
    );

    expect(await work.start(), isTrue);

    expect(board.actionProblem, contains('No agent.'));
  });

  // Harm: a key is certified for a start nobody waits on the person for: a plan's task, whose plan holds its keys, or
  // one Porelo holds for another reason, which a key does not lift.
  for (final (name, mode, answer) in [
    ('a plan\'s task that waits for a key', 'UNATTENDED', _waitsForKey),
    ('a start that waits for the vault', 'AGENT', {'state': 'waiting', 'waitsOn': 'vaultLocked'}),
    ('a start that waits for the hold on starts to lift', 'AGENT', {'state': 'waiting', 'waitsOn': 'startsHeld'}),
    ('a start still going on', 'AGENT', {'state': 'starting'}),
    ('a start that is started', 'AGENT', {'state': 'started', 'container': 'c', 'machine': 'here'}),
    (
      'a start Porelo refused',
      'AGENT',
      {
        'state': 'refused',
        'refusal': {'name': 'No', 'parameters': <String, dynamic>{}, 'detail': ''},
      },
    ),
  ]) {
    test('$name is pressed for no key', () async {
      final pressed = <PlanningStartTask>[];
      source
        ..orderMode = mode
        ..answers = [answer, answer];
      final keys = PlanKeys(FakeKeyCertifier(), machineOf: (_, _) => 'laptop', now: () => _now);
      final work = await form(
        press: (source, project, story, task) async => pressed.add(task),
        mode: mode,
        keys: mode == 'UNATTENDED' ? keys : null,
      );

      expect(await work.start(), isTrue, reason: 'the planner took the order');

      expect(pressed, isEmpty, reason: name);
    });
  }

  // Harm: the plan's keys are never certified for an order taken while the form closed, so every task of the plan
  // waits for ever.
  for (final closed in [false, true]) {
    test(
      'the keys of a plan are released once its order is taken, ${closed ? 'the form closed' : 'the form open'}',
      () async {
        source
          ..orderMode = 'UNATTENDED'
          ..answers = [_waitsForKey, _waitsForKey];
        final certifier = FakeKeyCertifier();
        final keys = PlanKeys(certifier, machineOf: (_, _) => 'laptop', now: () => _now);
        final work = await form(mode: 'UNATTENDED', keys: keys);
        source.orderGate = Completer<void>();
        final pending = work.start();
        if (closed) {
          work.dispose();
          forms.remove(work);
        }
        source.orderGate!.complete();
        source.orderGate = null;
        expect(await pending, isTrue, reason: 'the planner took the order');

        keys.workSeen(source, 'demo', 'ST1', 'r9');
        keys.keysRead(source, 'demo', const PlanRunKeys(run: 'r9', keysWanted: 2, keysLeft: 0));
        await pumpEventQueue();

        expect(certifier.calls, hasLength(1), reason: 'one certify for the plan taken');
        expect(certifier.calls.single.purpose, 'planner/r9', reason: 'the plan\'s own stock');
      },
    );
  }

  group('a start that goes on in standing tasks', () {
    late FakeKeyCertifier certifier;
    Future<StoryWork> rework({String mode = 'UNATTENDED'}) {
      source
        ..orderMode = mode
        ..goesOnIn = const {
          'repo': ['repo-build'],
          'tools': ['tools-build', 'tools-build-2'],
        };
      certifier = FakeKeyCertifier();
      return form(
        mode: mode,
        keys: PlanKeys(certifier, machineOf: (_, _) => 'laptop', now: () => _now),
      );
    }

    List<String> certified() => [for (final each in certifier.tasks) each.task];

    // Harm: the order goes out while a task's certificate has ended, so Porelo refuses its start and the person has to
    // certify by hand, stop the work and start it again.
    test('has each certified until the end chosen, one after the other, and then orders', () async {
      final work = await rework();
      final ordersAtCertify = <int>[];
      certifier.asked = () => ordersAtCertify.add(source.orders);

      expect(await work.start(), isTrue, reason: 'the planner took the order');

      expect(certifier.tasks, [
        for (final task in ['repo-build', 'tools-build', 'tools-build-2'])
          (machine: 'laptop', project: 'demo', task: task, until: DateTime(2030, 1, 15, 18, 30)),
      ], reason: 'every task, on its machine, until the end chosen');
      expect(ordersAtCertify, [0, 0, 0], reason: 'no order before the last certificate');
      expect(source.orders, 1, reason: 'one order after them');
      expect(
        [for (final task in work.tasks) (task.order.repository, task.order.issues.join(' '))],
        [('repo', 'PR1 PR1.1'), ('tools', 'TO1'), ('tools', 'TO2')],
        reason: 'the order is shown as taken, with a task for each standing one',
      );
    });

    // Harm: part of a rework starts without the rest, or an order goes out though its task may not push.
    test('orders nothing where one is not certified, and says which and why', () async {
      final work = await rework();
      certifier.refusesTasks['tools-build'] = const BlockRefusal('Cancelled', 'You closed the vault.');

      expect(await work.start(), isFalse, reason: 'nothing was ordered');

      expect(source.orders, 0, reason: 'no order went out');
      expect(certified(), ['repo-build', 'tools-build'], reason: 'nothing is asked after the refusal');
      expect(
        work.problem,
        'Nothing was started. Task tools-build was not certified: You closed the vault.',
        reason: 'the page says which task and why',
      );
      expect((work.starting, work.busy), (false, false), reason: 'the form is the person\'s again');
    });

    // Harm: after a refusal the person cannot start again, or is asked for a task they certified already as if it were new.
    test('can be started again once it was refused', () async {
      final work = await rework();
      certifier.refusesTasks['repo-build'] = const BlockRefusal('Cancelled', 'You closed the vault.');
      expect(await work.start(), isFalse, reason: 'refused first');
      certifier.refusesTasks.clear();
      await work.load();
      work.chooseMode('UNATTENDED');

      expect(await work.start(), isTrue, reason: 'the planner took the order');
      expect(source.orders, 1, reason: 'one order');
    });

    // Harm: a task the rework does not go on in gets a certificate nobody needs.
    for (final (what, agent, model, effort) in [
      ('agent', 'other-agent', 'm', null),
      ('model', null, 'another-model', null),
      ('effort', null, null, 'high'),
    ]) {
      test('certifies no task for a repository whose $what the person changed', () async {
        final work = await rework();
        work.chooseMain('tools', agent: agent, model: model, effort: effort);

        await work.start();

        expect(source.orders, 1, reason: 'the order goes out with the choice');
        expect(certified(), ['repo-build'], reason: 'the repository left as proposed alone');
      });
    }

    // Harm: a task is certified though the person attends the work, for which a new task starts.
    test('certifies none for work the person attends', () async {
      final work = await rework(mode: 'AGENT');

      expect(await work.start(), isTrue, reason: 'the order goes out');
      expect(certified(), isEmpty, reason: 'no standing task takes an attended order');
    });

    // Harm: the person closes the form while they are asked, and the order goes out all the same, or the tasks left are
    // certified for a start nobody wants any more.
    test('orders nothing once the form closed while the person was asked', () async {
      final work = await rework();
      certifier.asked = () {
        certifier.asked = null;
        forms.remove(work);
        work.dispose();
      };

      expect(await work.start(), isFalse, reason: 'nothing was ordered');
      expect(source.orders, 0, reason: 'no order went out');
      expect(certified(), ['repo-build'], reason: 'nobody is asked for the tasks left');
    });

    // Harm: the person certified every task and nothing starts, and the page does not say why.
    test('says why the order was refused though the board changed while the person was asked', () async {
      final work = await rework();
      certifier.asked = () => source.push('demo', {...source.boards['demo']!, 'revision': 'r2'});
      source.refusal = mockRefusal('ItemChanged', {'item': 'ST1', 'detail': 'Changed meanwhile.'});

      expect(await work.start(), isFalse, reason: 'the planner refused the order');
      expect(source.orders, 1, reason: 'the order went out');
      expect(work.problem, planningFailureWords(source.refusal!), reason: 'the planner\'s reason is said');
    });

    // Harm: a changed line elsewhere on the board drops the order though every key stands.
    test('orders though the board changed while the person was asked', () async {
      final work = await rework();
      certifier.asked = () => source.push('demo', {...source.boards['demo']!, 'revision': 'r2'});

      expect(await work.start(), isTrue, reason: 'the planner judges the order');
      expect(source.orders, 1, reason: 'one order');
    });
  });

  // Harm: a first start, or a rework that begins in a new task, asks the person for a certificate nobody needs.
  test('a start the planner names no standing task for certifies none', () async {
    source.orderMode = 'UNATTENDED';
    final certifier = FakeKeyCertifier();
    final work = await form(
      mode: 'UNATTENDED',
      keys: PlanKeys(certifier, machineOf: (_, _) => 'laptop', now: () => _now),
    );

    expect(await work.start(), isTrue, reason: 'the planner took the order');
    expect(certifier.tasks, isEmpty, reason: 'nobody is asked');
  });

  // Harm: a start the person works with is pressed on a board they left, so its key is certified for another project.
  test('a board that moved on after the first press has no later start pressed', () async {
    final pressed = <String>[];
    source.states = ['waiting', 'waiting'];
    final work = await form(
      press: (_, project, story, task) async {
        pressed.add(task.offer);
        await board.changeProject(source, 'other', bound: () => board.runs.planner = source);
      },
    );

    expect(await work.start(), isTrue, reason: 'the planner took the order');

    expect(pressed, [servedOffer(1)], reason: 'the second start belongs to the project the person left');
  });

  // Harm: a refusal of a press on a board the person left is written on the board they moved to.
  test('a press refused after the board moved on is said on no board', () async {
    source.states = ['waiting'];
    final work = await form(
      press: (_, project, story, task) async {
        await board.changeProject(source, 'other', bound: () => board.runs.planner = source);
        throw const PlanningRefusal('NotCertified', {}, 'Not certified here.');
      },
    );

    expect(await work.start(), isTrue, reason: 'the planner took the order');

    expect(board.actionProblem, isNull, reason: 'the board shows another project now');
  });

  // Harm: a start that waits for the vault or a lifted hold closes its dialog and says nothing, so the person never
  // learns why nothing runs.
  for (final (wait, words) in [
    ('vaultLocked', 'Porelo-Vault is locked'),
    ('startsHeld', 'holds the starts'),
    ('conversationUnreachable', 'chat cannot be reached'),
    ('functionNotOffered', 'does not offer Gate, Machine'),
    ('memoryShort', 'too little of your memory on the host is free'),
    ('signInNeeded', 'claude is not signed in on this machine'),
  ]) {
    test('an order whose start waits on $wait is said on the board', () async {
      source.answers = [
        {
          'state': 'waiting',
          'waitsOn': wait,
          if (wait == 'functionNotOffered') 'functions': ['Gate', 'Machine'],
          if (wait == 'signInNeeded') 'signInAgent': 'claude',
        },
        {'state': 'started', 'container': 'c', 'machine': 'here'},
      ];
      final work = await form(mode: 'AGENT');

      expect(await work.start(), isTrue, reason: 'the planner took the order');

      expect(board.runs.startWaits.keys, ['ST1'], reason: 'one line for the story whose order waits');
      expect(board.runs.startWaits['ST1'], contains(words), reason: 'the line says what the start waits for');
    });
  }

  // Harm: the person is told to unlock the vault for a start that waits for the key the window pressed.
  test('an order whose start waits for a key says nothing on the board', () async {
    source.states = ['waiting'];
    final work = await form(press: (source, project, story, task) async {});

    expect(await work.start(), isTrue, reason: 'the planner took the order');

    expect(board.runs.startWaits, isEmpty, reason: 'the window pressed that key');
  });

  // Harm: the line stays on the board after the task runs, and tells the person a lie.
  test('the line of a waiting order goes once the board shows the story at work', () async {
    source.answers = [
      {'state': 'waiting', 'waitsOn': 'vaultLocked'},
      {'state': 'waiting', 'waitsOn': 'vaultLocked'},
    ];
    final work = await form();
    expect(await work.start(), isTrue);
    source.push('demo', {...source.boards['demo']!, 'revision': 'r1'});
    await pumpEventQueue();
    expect(board.runs.startWaits, isNotEmpty, reason: 'a new board that shows nothing at work leaves the line');

    source.push('demo', {
      ...source.boards['demo']!,
      'revision': 'r1',
      'stories': [
        {
          'id': 'ST1',
          'state': 'Backlog',
          'issues': <Map<String, dynamic>>[],
          'work': {
            'atWork': true,
            'tasks': [
              {'task': 'main', 'atWork': true, 'role': mockRole('author'), 'readLanded': <String>[]},
            ],
          },
        },
      ],
    });
    await pumpEventQueue();

    expect(board.runs.startWaits, isEmpty, reason: 'the task runs');
  });

  // Harm: the old line stands beside a new order whose start does not wait.
  test('the line of a waiting order goes when the person starts anew', () async {
    source.answers = [
      {'state': 'waiting', 'waitsOn': 'startsHeld'},
      {'state': 'waiting', 'waitsOn': 'startsHeld'},
    ];
    final first = await form();
    expect(await first.start(), isTrue);
    source.push('demo', {...source.boards['demo']!, 'revision': 'r1'});
    await pumpEventQueue();
    expect(board.runs.startWaits, isNotEmpty);

    source.answers = const [];
    expect(board.runs.startUnavailable(board.stories.single), isNull, reason: 'the order is no longer awaited');
    final second = await form();
    expect(await second.start(), isTrue, reason: 'the hold on the story ended with the board read');

    expect(board.runs.startWaits, isEmpty, reason: 'the new order started everything');
  });

  // Harm: a terminal opens over what the person does meanwhile.
  test('no terminal opens by itself, for a start answered as started nor for one that runs later', () async {
    final window = FakeBlockHost();
    addTearDown(window.dispose);
    final listed = window.tasks('laptop');
    board.runs.taskChanges = BlockWork(window, (_, _) => _laptop);
    source.states = ['started', 'waiting'];
    listed.value = [_row('container-${servedOffer(1)}', key: servedOffer(1))];
    final work = await form(press: (source, project, story, task) async {});

    expect(await work.start(), isTrue, reason: 'the planner took the order');
    listed.value = [...listed.value!, _row('second', key: servedOffer(2), name: 'second')];

    expect(window.openedTerminals, isEmpty);
  });
}

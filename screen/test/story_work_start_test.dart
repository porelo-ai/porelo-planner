import 'dart:async';

import 'package:flutter/foundation.dart';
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

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async =>
      readProposal(servedProposal());

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    orders++;
    if (orderGate case final gate?) await gate.future;
    if (refusal case final refusal?) throw refusal;
    final order = servedOrder()..remove('starts');
    final tasks = (order['tasks'] as List).cast<Map<String, dynamic>>();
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
      return readOrder(held, request: request, proposal: readProposal(servedProposal()));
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
    return readOrder(served, request: request, proposal: readProposal(servedProposal()));
  }
}

class _Window extends FakeBlockHost {
  BlockRefusal? refusing;

  @override
  void openTerminal(BlockTask task, {bool startedNow = false}) {
    if (refusing case final refusal?) throw refusal;
    super.openTerminal(task, startedNow: startedNow);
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
BlockTaskRow _row(
  String container, {
  required String key,
  String name = 'main',
  String project = 'demo',
  bool running = true,
}) => BlockTaskRow(
  task: BlockTask(machine: 'laptop', project: project, name: container),
  name: name,
  running: running,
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
  ]) {
    test('an order whose start waits on $wait is said on the board', () async {
      source.answers = [
        {
          'state': 'waiting',
          'waitsOn': wait,
          if (wait == 'functionNotOffered') 'functions': ['Gate', 'Machine'],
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

  group('the terminal of a start With you', () {
    late _Window window;
    late BlockWork tasks;
    late ValueNotifier<List<BlockTaskRow>?> listed;

    setUp(() {
      window = _Window();
      tasks = BlockWork(window, (_, _) => _laptop);
      listed = window.tasks('laptop');
      board.runs.taskChanges = tasks;
    });
    tearDown(() {
      tasks.dispose();
      window.dispose();
    });

    List<String> opened() => [for (final (task, _) in window.openedTerminals) task.name];

    // Harm: the agent of a task that already runs waits for the person, and nothing shows it.
    test('opens at once for a start answered as started, and only once', () async {
      final row = _row('container-${servedOffer(1)}', key: servedOffer(1));
      listed.value = [row];
      final work = await form();

      expect(await work.start(), isTrue, reason: 'the planner took the order');
      expect(opened(), [row.task.name], reason: 'its container stands already');
      listed.value = [row];
      expect(opened(), hasLength(1), reason: 'a later change of the list opens nothing more');
    });

    // Harm: the wrong task's terminal opens and takes what the person types.
    test('opens for the marked task alone, once it runs', () async {
      source.states = ['waiting', 'waiting'];
      final work = await form(press: (source, project, story, task) async {});
      expect(await work.start(), isTrue, reason: 'the planner took the order');

      listed.value = [
        _row('unmarked', key: servedOffer(2), name: 'second'),
        _row('foreign', key: servedOffer(3), name: 'third'),
        _row('elsewhere', key: servedOffer(1), project: 'other'),
        _row('marked', key: servedOffer(1), running: false),
      ];
      expect(opened(), isEmpty, reason: 'none of them is the marked task with its container up');
      listed.value = [...listed.value!, _row('marked', key: servedOffer(1))];
      expect(opened(), ['marked']);
    });

    // The run as the planner records it: [first]'s task in the container [container] since [since], at work.
    void recorded(
      String container, {
      String since = '2030-01-15T09:08:00Z',
      String mode = 'AGENT',
      bool atWork = true,
    }) {
      final task = (servedOrder()['tasks'] as List).first as Map<String, dynamic>;
      source.push('demo', {
        ...source.boards['demo']!,
        'stories': [
          {
            'id': 'ST1',
            'state': 'Backlog',
            'issues': <Map<String, dynamic>>[],
            'work': {
              'atWork': atWork,
              'tasks': [
                {
                  'task': 'author-task',
                  'containerId': container,
                  'repository': task['repository'],
                  'issues': task['issues'],
                  'mode': mode,
                  'since': since,
                  'atWork': atWork,
                  'role': mockRole('author'),
                  'readLanded': <String>[],
                },
              ],
            },
          },
        ],
      });
    }

    // Harm: an author that goes on in its own standing task keeps the key of its first start in the list, so it waits
    // for the person unseen; or the terminal opens on its old run, before this start happened, and never again.
    for (final named in [true, false]) {
      test('opens once for a standing task that goes on, the order ${named ? '' : 'not '}naming it', () async {
        source.states = ['waiting', 'waiting'];
        if (named) {
          source.first = {
            'task': 'author-task',
            'place': {'ownPullRequest': true},
          };
        }
        listed.value = [_row('standing', key: servedOffer(9), name: 'author-task')];
        final work = await form(press: (source, project, story, task) async {});
        expect(await work.start(), isTrue, reason: 'the planner took the order');
        expect(opened(), isEmpty, reason: 'the start still waits, so what runs there is the earlier run');

        recorded('standing', mode: 'UNATTENDED');
        await pumpEventQueue();
        expect(opened(), isEmpty, reason: 'a task that runs without the person opens none');
        recorded('standing');
        await pumpEventQueue();
        expect(opened(), ['standing'], reason: 'the planner recorded the start');
        recorded('standing', since: '2030-01-15T10:00:00Z');
        await pumpEventQueue();
        expect(opened(), hasLength(1), reason: 'opened once');
      });
    }

    // Harm: a start that never came is still followed, so the next one opens its terminal twice over the person's work.
    test('opens once though an earlier order of the same issues never started', () async {
      source.states = ['waiting', 'waiting'];
      for (var order = 0; order < 2; order++) {
        final work = await form(press: (source, project, story, task) async {});
        expect(await work.start(), isTrue, reason: 'the planner took the order');
        if (order > 0) break;
        for (final atWork in [true, false]) {
          recorded('another', mode: 'UNATTENDED', atWork: atWork);
          await pumpEventQueue();
        }
      }
      listed.value = [_row('standing', key: servedOffer(9))];
      recorded('standing');
      await pumpEventQueue();

      expect(opened(), ['standing']);
    });

    // Harm: the agent waits for the person all the time their key is asked for elsewhere.
    test('opens while a key is still asked for', () async {
      source.states = ['waiting', 'waiting'];
      final asking = Completer<void>();
      final work = await form(press: (source, project, story, task) => asking.future);
      final pending = work.start();
      await pumpEventQueue();
      listed.value = [_row('marked', key: servedOffer(1))];

      expect(opened(), ['marked']);
      asking.complete();
      await pending;
    });

    // Harm: the planner starts the task, but the person moved to another project before it answered and is never shown it.
    test('opens though the board shows another project when the planner answers', () async {
      source
        ..states = ['waiting', 'waiting']
        ..orderGate = Completer<void>();
      final work = await form(press: (source, project, story, task) async {});
      final pending = work.start();
      await board.changeProject(source, 'other', bound: () => board.runs.planner = source);
      source.orderGate!.complete();
      expect(await pending, isFalse, reason: 'the order is not shown on the other project');
      listed.value = [_row('marked', key: servedOffer(1))];

      expect(opened(), ['marked']);
    });

    // Harm: a terminal opens over what the person does now, for work they stopped.
    test('opens for no task that comes after its run was stopped', () async {
      source.states = ['waiting', 'waiting'];
      final work = await form(press: (source, project, story, task) async {});
      expect(await work.start(), isTrue, reason: 'the planner took the order');

      board.runs.runOf('ST1').cancel();
      listed.value = [_row('late', key: servedOffer(1))];

      expect(opened(), isEmpty);
    });

    // Harm: a block that is gone still moves the window.
    test('opens for no task that comes after the block went', () async {
      source.states = ['waiting', 'waiting'];
      final work = await form(press: (source, project, story, task) async {});
      expect(await work.start(), isTrue, reason: 'the planner took the order');

      tasks.dispose();
      listed.value = [_row('late', key: servedOffer(1))];

      expect(opened(), isEmpty);
    });

    // Harm: the window could not open the terminal and the person is never told that an agent waits for them.
    test('that the window refuses is said on the board', () async {
      window.refusing = const BlockRefusal('NoFrame', 'The window is not on screen.');
      listed.value = [_row('marked', key: servedOffer(1))];
      final work = await form();

      expect(await work.start(), isTrue, reason: 'the task runs on');

      expect(board.actionProblem, contains('The window is not on screen.'));
    });
  });
}

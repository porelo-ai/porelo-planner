import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/planning.dart';
import 'package:porelo_planning/src/block/block_place.dart';
import 'package:porelo_planning/src/block/block_window.dart';
import 'package:porelo_planning/src/block/local_planner.dart';

import 'support/fake_planning.dart';
import 'support/planned_orders.dart';
import 'support/planned_window.dart';

/// A window that knows the block by the contract alone.
class _Window extends StatelessWidget {
  const _Window(this.block, this.host);

  final Block block;
  final FakeBlockHost host;

  @override
  Widget build(BuildContext context) => MaterialApp(
    home: Scaffold(
      body: Column(
        children: [
          ValueListenableBuilder(
            valueListenable: block.entries(null),
            builder: (context, entries, _) => Wrap(
              children: [
                for (final entry in entries)
                  TextButton(
                    key: ValueKey('entry ${entry.id}'),
                    onPressed: () => host.go(BlockPlace(place: entry.place)),
                    child: Text(entry.count == null ? entry.label : '${entry.label} ${entry.count}'),
                  ),
              ],
            ),
          ),
          Expanded(
            child: ListenableBuilder(
              listenable: host,
              builder: (context, _) => block.page(
                host.place ?? const BlockPlace(place: ''),
                const BlockPageFrame(note: SizedBox(), help: SizedBox()),
              ),
            ),
          ),
        ],
      ),
    ),
  );
}

/// A provider that keeps what is reported to it.
class _Reporting extends FakePlanningSource {
  _Reporting(super.board);

  final told = <(String, PlanningTaskEvent)>[];

  @override
  Future<TaskEventResolution> taskEvent(
    String project,
    String task,
    PlanningTaskEvent event, {
    required String offer,
    required String container,
    required String machine,
    PlanningTaskEnded? ended,
    List<PlanningLanding> landed = const [],
    PlanningStartRefusal? refusal,
  }) async {
    told.add((task, event));
    return TaskEventResolution.from(answerOf(const []));
  }
}

/// A planner that answered a board and is not reached any more, its board still kept.
class _NotReached extends FakePlanningClient implements PlanningReach {
  _NotReached(super.providers);

  @override
  String? notReached;

  @override
  Future<void> reach() async {}

  void gone(String words) {
    notReached = words;
    notifyListeners();
  }
}

/// A provider whose saves wait until a test lets them answer.
class _HeldSource extends FakePlanningSource {
  _HeldSource(super.board);

  final gate = Completer<void>();

  @override
  Future<PlanningMoveResult> saveMoves(
    String project,
    List<PlanningMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
  }) async {
    await gate.future;
    return super.saveMoves(project, moves, seen, digest: digest, confirm: confirm);
  }
}

/// A provider whose save of a move is refused, which leaves the move pending on the board.
class _RefusingSource extends FakePlanningSource {
  _RefusingSource(super.board);

  @override
  Future<PlanningMoveResult> saveMoves(
    String project,
    List<PlanningMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
  }) async => throw mockRefusal('TimedOut');
}

/// A board that says what is open, with as many stories waiting for review as [review].
Map<String, dynamic> _figures({required int review, required int left}) => {
  'revision': 'r1',
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Review', 'kind': 'WAITING'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog', 'Building', 'Review', 'Finished'],
    },
  ],
  'work': [
    {
      'state': 'Building',
      'from': ['Backlog'],
      'done': 'Review',
      'per': 'story',
      'modes': ['UNATTENDED'],
      'order': 'Build {story}',
      'models': {'codex': 'gpt'},
    },
  ],
  'faults': <Object>[],
  'repositories': ['repo'],
  'stories': [
    for (var n = 0; n < review; n++)
      {'id': 'R$n', 'title': 'A story', 'state': 'Review', 'priority': 'High', 'issues': <Object>[]},
  ],
  'open': {
    'states': [
      {'name': 'Backlog', 'issues': left},
    ],
    'blocked': 0,
    'sizes': [
      {'name': 'S', 'issues': left},
    ],
    'unsized': 0,
    'left': left,
    'minutes': null,
    'unestimated': 0,
    'review': review,
  },
};

BlockMachine _machine(
  String id, {
  String kind = 'local',
  bool here = false,
  bool current = false,
  bool watched = true,
  List<BlockProject>? projects,
}) => BlockMachine(
  id: id,
  name: id,
  kind: kind,
  isThisComputer: here,
  current: current,
  watched: watched,
  reached: watched,
  reach: '',
  projects: projects,
);

PlanningBlock _block(FakeBlockHost host, PlanningClient client, {String? planner}) =>
    PlanningBlock(host, client: client, planner: planner);

void main() {
  late FakeBlockHost host;
  late MockPlanningSource source;

  setUp(() {
    host = FakeBlockHost();
    source = MockPlanningSource();
    addTearDown(host.dispose);
  });

  // Harm: the board of another project than the one chosen in the window is worked on.
  test('a block that reaches its planner itself follows the project chosen in the window', () async {
    final block = PlanningBlock(host);
    addTearDown(block.dispose);
    expect(block.client.chosenProject, isNull);
    var told = 0;
    block.client.addListener(() => told++);
    host.chosenProject.value = 'demo';
    expect(block.client.chosenProject, 'demo');
    expect(told, 1, reason: 'a board that is open must follow the choice');
  });

  // Harm: an unknown figure shown as "nothing left to do".
  testWidgets('the count of open work is unknown until a board answers, and never 0 in its place', (tester) async {
    final silentOne = PlanningProvider(name: 'mock', connected: false, projects: const ['demo'], source: source);
    final silent = MockPlanningClient(() => [silentOne], currentProvider: () => 'mock');
    final unknown = _block(host, silent);
    addTearDown(unknown.dispose);
    expect(unknown.entries(null).value.singleWhere((entry) => entry.id == 'openWork').count, isNull);
    expect(unknown.entries(null).value.singleWhere((entry) => entry.id == 'planning').count, isNull);
    expect(unknown.entries(null).value.singleWhere((entry) => entry.id == 'planning').countWords, isNull);

    final answering = FakePlanningSource(_figures(review: 2, left: 3));
    final block = _block(host, FakePlanningClient([provider('local', answering)]));
    addTearDown(block.dispose);
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));
    expect(block.entries(null).value.singleWhere((entry) => entry.id == 'openWork').count, 3);
    final row = block.entries(null).value.singleWhere((entry) => entry.id == 'planning');
    expect((row.count, row.countWords), (2, '2 stories wait for your review'));
    expect(planningPlaceOf(row.place).filter, PlanningFilter.review);
    final board = block.entries(null).value.singleWhere((entry) => entry.id == 'board');
    expect(planningPlaceOf(board.place).filter, isNull, reason: 'the Board row opens the plain board');
    expect(block.entries('a machine').value, isEmpty);
  });

  // Harm: the counts of a planner that is gone stand as what is left to do now.
  testWidgets('a planner not reached any more counts nothing', (tester) async {
    final client = _NotReached([provider('local', FakePlanningSource(_figures(review: 2, left: 3)))]);
    final block = _block(host, client);
    addTearDown(block.dispose);
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));
    int? count() => block.entries(null).value.singleWhere((entry) => entry.id == 'openWork').count;
    BlockEntry planning() => block.entries(null).value.singleWhere((entry) => entry.id == 'planning');
    expect((count(), planning().count), (3, 2));

    client.gone('gone');
    expect((count(), planning().count, planning().countWords), (null, null, null));
    expect(planningPlaceOf(planning().place).filter, isNull);
  });

  // Harm: a place of another version breaks the start of the window.
  test('a place of another version, and one that is no place, opens the board', () {
    for (final text in [
      '',
      '2?story=ST1',
      'board',
      '1?story=%E0%A4%A',
      '1?story=%zz',
      '1?view=gone&filter=gone',
      '?',
    ]) {
      final place = planningPlaceOf(text);
      expect((place.story, place.view, place.filter), (null, PlanningView.board, null), reason: text);
    }
    expect(planningPlaceOf(null), const PlanningPlace());
  });

  test('a place is read back as it was written', () {
    for (final place in const [
      PlanningPlace(),
      PlanningPlace(project: 'a&b=c d', source: 'mü?', story: 'r#1', issue: 'r#2', view: PlanningView.openWork),
      PlanningPlace(project: 'p', filter: PlanningFilter.review),
    ]) {
      expect(planningPlaceOf(planningPlaceWritten(place)), place);
    }
  });

  testWidgets('a window of the contract alone opens the board, a story and an issue, 390 wide', (tester) async {
    tester.view.physicalSize = const Size(390, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final block = _block(host, MockPlanningClient.of(source));
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, host));
    await tester.pump(const Duration(seconds: 1));
    expect(tester.takeException(), isNull);

    final board = block.boards.sources.single;
    final story = board.stories.firstWhere((each) => each.issues.isNotEmpty);
    final issue = story.issues.first;
    final open = block.commands(null).where((command) => command.unavailable == null);
    await open.firstWhere((command) => command.label.contains(issue.id)).run();
    await tester.pump(const Duration(seconds: 1));
    expect(planningPlaceOf(host.place!.place).issue, issue.id);
    expect(find.textContaining(issue.id), findsWidgets);

    host.go(block.above(host.place!)!);
    await tester.pump(const Duration(seconds: 1));
    final at = planningPlaceOf(host.place!.place);
    expect((at.story, at.issue), (story.id, null));
    expect(block.entries(null).value.map((entry) => entry.id), contains('story'));

    host.go(block.above(host.place!)!);
    await tester.pump(const Duration(seconds: 1));
    expect(block.above(host.place!), isNull);
    expect(block.entries(null).value.map((entry) => entry.id), isNot(contains('story')));
    expect(tester.takeException(), isNull);

    // Harm: the list of the review count stands under no row, so the window selects and unfolds none.
    final filtered = BlockPlace(
      place: planningPlaceWritten(const PlanningPlace(project: 'demo', filter: PlanningFilter.review)),
    );
    final under = planningPlaceOf(block.above(filtered)!.place);
    expect((under.project, under.filter, under.view), ('demo', null, PlanningView.board));
    expect(block.above(block.above(filtered)!), isNull);
  });

  // Harm: a saved place, or the count of reviews, shows another project's board than the one it names.
  testWidgets('a place shows the project it names, and a project chosen on the board stands', (tester) async {
    final client = FakePlanningClient([
      provider('one', FakePlanningSource(_figures(review: 0, left: 1), label: 'one'), project: 'first'),
      provider('two', FakePlanningSource(_figures(review: 1, left: 1), label: 'two'), project: 'second'),
    ]);
    final block = _block(host, client);
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, host));
    await tester.pump(const Duration(seconds: 1));
    expect(block.boards.selected!.project, 'first');

    host.go(BlockPlace(place: block.entries(null).value.singleWhere((entry) => entry.id == 'planning').place));
    await tester.pump(const Duration(seconds: 1));
    expect(block.boards.selected!.project, 'second');

    block.boards.select('first');
    await tester.pump(const Duration(seconds: 1));
    expect(block.boards.selected!.project, 'first', reason: 'one place is applied once');
    host.go(BlockPlace(place: planningPlaceWritten(const PlanningPlace(project: 'first'))));
    await tester.pump(const Duration(seconds: 1));
    expect(block.boards.selected!.project, 'first');
  });

  // Harm: the Planning row opens the reviews of a project other than the one shown while that one has some too.
  testWidgets('the Planning row opens the reviews of the shown project first, and follows the shown one', (
    tester,
  ) async {
    final client = FakePlanningClient([
      provider('one', FakePlanningSource(_figures(review: 1, left: 1), label: 'one'), project: 'first'),
      provider('two', FakePlanningSource(_figures(review: 1, left: 1), label: 'two'), project: 'second'),
    ]);
    final block = _block(host, client);
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, host));
    await tester.pump(const Duration(seconds: 1));
    PlanningPlace row() =>
        planningPlaceOf(block.entries(null).value.singleWhere((entry) => entry.id == 'planning').place);
    expect(block.boards.selected!.project, 'first');
    expect((row().project, row().filter), ('first', PlanningFilter.review));

    block.boards.select('second');
    await tester.pump(const Duration(seconds: 1));
    expect((row().project, row().filter), ('second', PlanningFilter.review));
  });

  // Harm: a shortcut or the finder runs a move on another provider's board than the one it was chosen for.
  testWidgets('two providers of one project give commands of their own', (tester) async {
    final board = _figures(review: 0, left: 1);
    (board['stories'] as List).add({
      'id': 'ST1',
      'title': 'A story',
      'state': 'Building',
      'priority': 'High',
      'issues': [
        {'id': 'PI1', 'title': 'An issue', 'state': 'Building', 'size': 'S'},
      ],
    });
    final client = FakePlanningClient([
      provider('one', FakePlanningSource(board, label: 'one')),
      provider('two', FakePlanningSource(board, label: 'two')),
    ]);
    final block = _block(host, client);
    addTearDown(block.dispose);
    await tester.pump(const Duration(seconds: 1));

    final ids = block.commands(null).map((command) => command.id).toList();
    expect(ids.toSet(), hasLength(ids.length));
    expect(ids.where((id) => id.startsWith('planning.open/')), hasLength(4));
    final moves = ids.where((id) => id.startsWith('planning.moveIssue/'));
    expect(moves.where((id) => id.contains('/one/')), isNotEmpty);
    expect(moves.where((id) => id.contains('/two/')), hasLength(moves.length ~/ 2));
  });

  // Harm: the planner never learns that a task it ordered ended, since nothing looks at the machine's list.
  test('an end a machine lists is reported to the provider that ordered the task', () async {
    final planned = PlannedWindow();
    addTearDown(planned.dispose);
    final reporting = _Reporting(_figures(review: 0, left: 1));
    final block = _block(planned, FakePlanningClient([provider('planner', reporting)]));
    addTearDown(block.dispose);
    final order = (await plannedOrders()).first;
    final started = await block.work.starts(reporting, 'demo', 'ST291', order);
    await block.work.reports.idle;

    planned.end(started.container, {'at': 'the end', 'finished': true}, declared: {'outcome': 'DONE', 'at': 'the end'});
    await block.work.reports.idle;

    expect(reporting.told, [(started.task, PlanningTaskEvent.started), (started.task, PlanningTaskEvent.ended)]);
  });

  // Harm: the person is told a task can be opened that the window cannot open, or another machine's task is opened.
  test('a task is opened on the machine it was started on, and not where the window does not list it', () async {
    final planned = PlannedWindow();
    addTearDown(planned.dispose);
    final reporting = _Reporting(_figures(review: 0, left: 1));
    final block = _block(planned, FakePlanningClient([provider('planner', reporting)]));
    addTearDown(block.dispose);
    final board = block.boards.sources.single;
    expect(block.work.unavailable(board, 'porelo'), contains('does not know task porelo on laptop'));

    final started = await block.work.starts(reporting, 'demo', 'ST291', (await plannedOrders()).first);
    planned.machines.value = [machineOf('server', kind: 'host'), ...planned.machines.value];
    expect(block.work.unavailable(board, started.task), isNull);
    block.work.open(board, started.task);
    expect(
      planned.openedTasks.single,
      BlockTask(machine: PlannedWindow.laptop, project: 'demo', name: started.container),
    );
    planned.notOpen[planned.openedTasks.single] = 'It is being removed.';
    expect(block.work.unavailable(board, started.task), 'It is being removed.');
  });

  // Harm: a task gone from the machine it ran on is said missing on another machine, or looked for there.
  test('a task gone from the machine it was started on still names that machine', () async {
    final planned = PlannedWindow();
    addTearDown(planned.dispose);
    final reporting = _Reporting(_figures(review: 0, left: 1));
    final block = _block(planned, FakePlanningClient([provider('planner', reporting)]));
    addTearDown(block.dispose);
    final board = block.boards.sources.single;
    final started = await block.work.starts(reporting, 'demo', 'ST291', (await plannedOrders()).first);
    await block.work.reports.idle;
    // A host now stands for the board's planning, so the window can name the task's machine only by its kept record.
    planned.machines.value = [machineOf('server', kind: 'host'), ...planned.machines.value];
    block.work.reports.sweep();
    await block.work.reports.idle;

    planned.listed = const [];
    await block.work.reports.idle;

    expect(block.work.unavailable(board, started.task), 'This window does not know task ${started.task} on laptop.');
  });

  // Harm: a start on a machine that does not carry the project, or with another machine's agents.
  test('the agents are those of the machine that carries the project, its host first', () async {
    host.machines.value = [
      _machine('shown', current: true),
      _machine('laptop', projects: const [BlockProject('demo')]),
      _machine('server', kind: 'host', projects: const [BlockProject('demo')]),
      _machine('asleep', kind: 'host', watched: false, projects: const [BlockProject('demo')]),
    ];
    final asked = <String>[];
    host.listing = (machine) async {
      asked.add(machine);
      return const BlockAgents([]);
    };
    final client = MockPlanningClient.of(source, name: 'planner');
    await BlockPlanningAgents(host, client, project: () => 'demo').on(source);
    expect(asked, ['server']);

    host.machines.value = [_machine('shown', current: true), _machine('planner', watched: false)];
    await BlockPlanningAgents(host, client, project: () => null).on(source);
    expect(asked.last, 'planner', reason: 'a provider named as a machine stands for it');

    // Harm: with no project chosen, the agents of a machine that plans nothing of this planner are offered.
    host.machines.value = [
      _machine('shown', current: true),
      _machine('laptop', projects: [BlockProject(client.providers.single.projects.first)]),
    ];
    final unnamed = MockPlanningClient.of(source, name: 'planner on the path');
    await BlockPlanningAgents(host, unnamed, project: () => null).on(source);
    expect(asked.last, 'laptop', reason: 'it carries a project the provider lists');
  });

  test('a window that lists no agents is said as not offering them, its refusal with its name', () async {
    host.machines.value = [_machine('mock')];
    final agents = BlockPlanningAgents(host, MockPlanningClient.of(source), project: () => 'demo');
    await expectLater(agents.on(source), throwsA(isA<PlanningUnsupported>()));
    host.listing = (_) => throw const BlockRefusal('Gone', 'It is gone.', parameters: {'why': 'x'});
    await expectLater(
      agents.on(source),
      throwsA(
        isA<PlanningRefusal>().having((refusal) => (refusal.name, refusal.parameters['why']), 'it', ('Gone', 'x')),
      ),
    );
    await expectLater(agents.on(MockPlanningSource('other')), throwsStateError);
  });

  // Harm: a start that fails with no word of why, where the window cannot tell which project a planner starts on.
  test('agents asked where no project is known are refused naming that the project is not known', () async {
    host.machines.value = [_machine('shown', current: true)];
    final client = MockPlanningClient.of(source, name: 'planner on the path');
    final listing = MockPlanningClient.of(source, name: 'planner on the path', projects: const []);
    await expectLater(
      BlockPlanningAgents(host, listing, project: () => null).on(source),
      throwsA(isA<StateError>().having((error) => error.message, 'message', contains('does not know which project'))),
    );
    host.machines.value = const [];
    await expectLater(
      BlockPlanningAgents(host, client, project: () => 'demo').on(source),
      throwsA(isA<StateError>().having((error) => error.message, 'message', contains('no longer knows the machine'))),
    );
  });

  // Harm: the person's token or vault offered to a planner that is not this computer's.
  test('a token and an unlock are asked only for this computer\'s planner and an https origin alone', () async {
    final handed = <(String, String)>[];
    final unlocked = <String>[];
    host
      ..machines.value = [_machine('away', current: true), _machine('here', here: true)]
      ..handingOn = (machine, origin) async {
        handed.add((machine, origin));
        return true;
      }
      ..unlocking = (machine) async {
        unlocked.add(machine);
        return true;
      };
    final window = BlockPlanningHost(host, planner: 'planner');

    expect(await window.handOnForgeToken(provider: 'other', address: 'https://forge.example'), isFalse);
    expect(await window.unlockVault(provider: 'other'), isFalse);
    for (final address in [
      'http://forge.example',
      'https://u@forge.example',
      'https://forge.example:443',
      'https://forge.example/x',
      'https://forge.example?x',
      'https://',
    ]) {
      expect(
        await window.handOnForgeToken(provider: 'planner', address: address),
        isFalse,
        reason: address,
      );
    }
    expect([...handed, ...unlocked], isEmpty);

    expect(await window.handOnForgeToken(provider: 'planner', address: 'https://forge.example/'), isTrue);
    expect(await window.unlockVault(provider: 'planner'), isTrue);
    expect((handed.single, unlocked.single), (('here', 'https://forge.example'), 'here'));

    final waits = Completer<bool>();
    var asked = 0;
    host.unlocking = (_) {
      asked++;
      return waits.future;
    };
    final first = window.unlockVault(provider: 'planner');
    final second = window.unlockVault(provider: 'planner');
    expect(await window.unlockVault(provider: 'other'), isFalse);
    waits.complete(false);
    expect((await first, await second, asked), (false, false, 1));

    host.handingOn = (_, _) => throw const BlockRefusal('Refused', 'secret words');
    expect(await window.handOnForgeToken(provider: 'planner', address: 'https://forge.example'), isFalse);
    expect(host.logged.map((entry) => entry.$2).join(), isNot(contains('secret words')));
  });

  // Harm: a project planned from a repository only one machine can reach, or from none.
  test('a project is planned from the first remote upstream of its own repository', () {
    const local = BlockProject('p', ownRepository: 'r', upstream: 'file:///srv/r.git');
    const remote = BlockProject('p', ownRepository: 'r', upstream: ' https://forge.example/r.git ');
    final machines = [
      _machine('a', projects: const [remote]),
      _machine('b', current: true, projects: const [local]),
    ];
    expect(plannerProjectOf(machines, 'p').repository, 'https://forge.example/r.git');
    expect(plannerProjectOf([machines[1]], 'p').repository, 'file:///srv/r.git');
    const another = BlockProject('p', upstream: 'https://forge.example/another.git');
    const other = BlockProject('q', ownRepository: 'q', upstream: 'https://forge.example/q.git');
    const scp = BlockProject('p', ownRepository: 'r', upstream: 'git@forge.example:r.git');
    expect(
      plannerProjectOf([
        _machine('a', projects: const [another, other, local]),
      ], 'p').repository,
      'file:///srv/r.git',
      reason: 'neither a repository it only uses nor another project\'s',
    );
    expect(
      plannerProjectOf([
        _machine('a', projects: const [remote]),
        _machine('b', current: true, projects: const [scp]),
      ], 'p').repository,
      'git@forge.example:r.git',
      reason: 'the machine shown first',
    );
    expect(
      () => plannerProjectOf([
        _machine('a', projects: const [another]),
      ], 'p'),
      throwsA(isA<PlanningRefusal>().having((each) => each.description, 'words', contains('repository'))),
    );
    expect(
      () => plannerProjectOf([
        _machine('c', watched: false, projects: const [remote]),
      ], 'p'),
      throwsA(isA<PlanningRefusal>()),
    );
    expect(
      plannedProjects([
        _machine('a', projects: const [BlockProject('own', isDefault: true), remote]),
        _machine('b', projects: const [remote]),
        _machine('c', watched: false, projects: const [BlockProject('q')]),
      ]),
      ['p'],
    );
  });

  // Harm: a start the window's wizard never confirmed.
  testWidgets('the wizard is the window\'s, and its start is asked only through it', (tester) async {
    await tester.pumpWidget(const MaterialApp(home: SizedBox()));
    var ran = 0;
    Future<bool> show({String? problem}) => BlockPlanningWizards(host).show(
      tester.element(find.byType(SizedBox)),
      title: 'Start work',
      steps: [
        BlockWizardStep(title: 'One', panel: (_) => const SizedBox(), check: () => problem, summary: () => const []),
      ],
      changes: host,
      startLabel: () => 'Start',
      start: () async => ++ran > 0,
      canCancel: () => true,
    );
    expect(await show(problem: 'Choose one.'), isFalse);
    expect(ran, 0);
    expect(await show(), isTrue);
    expect(ran, 1);
    expect(host.wizards, ['Start work', 'Start work']);
  });

  // Harm: an unsaved move lost by leaving unasked.
  testWidgets('leaving is asked while a move is unsaved, and not otherwise', (tester) async {
    final held = _HeldSource(smallBoard());
    final block = _block(host, FakePlanningClient([provider('local', held)]));
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, host));
    await tester.pump(const Duration(seconds: 1));
    final context = tester.element(find.byType(Scaffold));
    expect(block.asksToLeave, isFalse);
    expect(await block.mayLeave(context), isTrue);

    final moving = block.boards.selected!.move('S1', 'Finished');
    await tester.pump();
    expect(block.asksToLeave, isTrue);
    final leaving = block.mayLeave(context);
    await tester.pump(const Duration(seconds: 1));
    expect(find.byKey(const Key('planning-leave')), findsNothing, reason: 'a save is out: it is waited for');
    await tester.tap(find.byKey(const Key('planning-stay')));
    await tester.pump(const Duration(seconds: 1));
    expect(await leaving, isFalse);
    held.gate.complete();
    await moving;
    await tester.pump();
    expect(block.asksToLeave, isFalse);
  });

  // Harm: one story's count reads as a plural, or a count shows where nothing waits.
  testWidgets('the Planning row says one story waits in the singular and nothing where none waits', (tester) async {
    final block = _block(
      host,
      FakePlanningClient([provider('local', FakePlanningSource(_figures(review: 1, left: 1)))]),
    );
    addTearDown(block.dispose);
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));
    final row = block.entries(null).value.singleWhere((entry) => entry.id == 'planning');
    expect((row.count, row.countWords), (1, '1 story waits for your review'));

    final none = _block(
      host,
      FakePlanningClient([provider('local', FakePlanningSource(_figures(review: 0, left: 1)))]),
    );
    addTearDown(none.dispose);
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));
    final plain = none.entries(null).value.singleWhere((entry) => entry.id == 'planning');
    expect((plain.count, plain.countWords), (null, null));
    expect(planningPlaceOf(plain.place).filter, isNull);
  });

  // Harm: the window's closing is asked as a move to another page.
  testWidgets('closing the window is passed on as quitting, and leaving to another page is not', (tester) async {
    final block = _block(host, FakePlanningClient([provider('local', _RefusingSource(smallBoard()))]));
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, host));
    await tester.pump(const Duration(seconds: 1));
    final context = tester.element(find.byType(Scaffold));
    await block.boards.selected!.move('S1', 'Finished');
    await tester.pump();
    expect(block.asksToLeave, isTrue);

    final closing = block.mayLeave(context, closing: true);
    await tester.pump(const Duration(seconds: 1));
    expect(find.textContaining('Close anyway?'), findsOneWidget);
    await tester.tap(find.byKey(const Key('planning-stay')));
    await tester.pump(const Duration(seconds: 1));
    expect(await closing, isFalse);

    final leaving = block.mayLeave(context);
    await tester.pump(const Duration(seconds: 1));
    expect(find.textContaining('Leave anyway?'), findsOneWidget);
    await tester.tap(find.byKey(const Key('planning-stay')));
    await tester.pump(const Duration(seconds: 1));
    expect(await leaving, isFalse);
    await tester.pumpWidget(const SizedBox());
    block.dispose();
    await tester.pump(const Duration(minutes: 5));
  });
}

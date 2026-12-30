import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/own_planner.dart';

import 'package:porelo_planning/src/plans.dart';

import 'support/both_blocks.dart';

BlockMachine _machine(String id, String name, {bool here = false}) => BlockMachine(
  id: id,
  name: name,
  kind: 'host',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
  projects: const [BlockProject('demo')],
);

const _offer = '00000000-0000-4000-8000-000000000001';

Map<String, Object?> _assistant() => {
  'task': {
    'offer': _offer,
    'kind': 'assistant',
    'opensTerminal': true,
    'issues': <String>[],
    'agent': 'claude',
    'model': 'm',
    'mode': 'AGENT',
    'allRepositories': true,
    'rights': <String>[],
    'readLanded': <String>[],
    'projectServices': true,
    'screenGiven': true,
    'prompt': 'Work.',
  },
  'start': {'offer': _offer, 'key': _offer, 'state': 'waiting', 'waitsOn': 'noCertifiedKey'},
};

void main() {
  late FakeBlockHost host;
  late OwnPlanner remote;
  late FakeKeyStock stock;

  setUp(() async {
    // The widget binding answers every HTTP request 400; the planner of this test is real.
    HttpOverrides.global = null;
    host = FakeBlockHost()..limitsAsked = Future.value();
    stock = FakeKeyStock();
    host.certifying = stock.certify;
    host.listing = (machine) async => BlockAgents([BlockAgent('agent-of-$machine', choice: Text(machine))]);
    host.machines.value = [_machine('a-id', 'Laptop', here: true), _machine('b-id', 'Build box')];
    host.runningOn = (machine, argv) async => const BlockRun(1, '', 'no');
    remote = await OwnPlanner.start((method, path, _) {
      if (path == '/projects') {
        return (
          HttpStatus.ok,
          jsonEncode([
            {'name': 'demo', 'state': 'open', 'needsYou': 0},
          ]),
        );
      }
      if (path.endsWith('/assistant')) return (HttpStatus.ok, jsonEncode(_assistant()));
      return (
        HttpStatus.ok,
        jsonEncode(
          path.endsWith('/workflow')
              ? {
                  'revision': 'r1',
                  'states': <Object>[],
                  'phases': <Object>[],
                  'tracker': {'kind': 'adapter', 'adapter': 'github', 'displayName': 'GitHub'},
                }
              : {'revision': 'r1', 'stories': <Object>[]},
        ),
      );
    });
    host.connecting = (machine, service) async {
      if (machine == 'b-id') return PlannerWay(remote);
      throw const BlockConnectRefused(BlockConnectFailure.refused, 'refused', 'The laptop says no.');
    };
  });
  tearDown(() async {
    await remote.server.close(force: true);
    host.dispose();
  });

  Future<(BothBlocks, ProjectBoard)> opened(WidgetTester tester) async {
    tester.view.physicalSize = const Size(900, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final block = BothBlocks(host);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: block.page(
            const BlockPlace(machine: 'b-id', place: 'planning?view=board'),
            const BlockPageFrame(note: SizedBox(), help: SizedBox()),
          ),
        ),
      ),
    );
    ProjectBoard? board;
    for (var turn = 0; turn < 40 && board == null; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(seconds: 1));
      board = block.boardsOfMachine('b-id')?.sources.firstOrNull;
    }
    expect(board, isNotNull, reason: 'the other machine\'s board opened');
    return (block, board!);
  }

  Future<void> closed(WidgetTester tester, BothBlocks block) async {
    // The requests the open page still has in flight end before the page goes.
    for (var turn = 0; turn < 5; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(milliseconds: 100));
    }
    await tester.pumpWidget(const SizedBox());
    block.dispose();
    await tester.pump(const Duration(seconds: 1));
  }

  // Harm: a task of another machine's board is looked for among this computer's tasks, so the person is told the
  // window does not know it, or its terminal opens on the wrong machine.
  testWidgets('a task of another machine\'s board is opened on that machine', (tester) async {
    final (block, board) = await opened(tester);
    host.tasks('b-id').value = [
      BlockTaskRow(
        task: const BlockTask(machine: '/run/b.sock', project: 'demo', name: 'demo-1'),
        name: 'porelo',
        running: true,
      ),
    ];

    expect(board.runs.taskChanges?.unavailable(board, 'demo-1'), isNull, reason: 'the task is listed on that machine');
    board.runs.taskChanges?.open(board, 'demo-1');

    expect(host.openedTasks.map((task) => task.machine), ['/run/b.sock'], reason: 'opened on that machine');
    await closed(tester, block);
  });

  // Harm: a task is opened by its own name, which a later task of the same name shares, so the person's click opens
  // another run's terminal.
  testWidgets('a task is opened by its container and never by a name a later task shares', (tester) async {
    final (block, board) = await opened(tester);
    host.tasks('b-id').value = [
      BlockTaskRow(
        task: const BlockTask(machine: '/run/b.sock', project: 'demo', name: 'porelo-old_porelo'),
        name: 'porelo',
        running: false,
      ),
      BlockTaskRow(
        task: const BlockTask(machine: '/run/b.sock', project: 'demo', name: 'porelo-new_porelo'),
        name: 'porelo',
        running: true,
      ),
    ];

    expect(board.runs.taskChanges?.unavailable(board, 'porelo'), isNotNull, reason: 'a name is no task of the window');
    board.runs.taskChanges?.open(board, 'porelo-new_porelo');

    expect(host.openedTasks.map((task) => task.name), ['porelo-new_porelo'], reason: 'the run asked for opens');
    await closed(tester, block);
  });

  // Harm: a terminal opens over what the person does on the board meanwhile.
  testWidgets('an assistant opens no terminal by itself', (tester) async {
    final (block, board) = await opened(tester);
    final started = await tester.runAsync(
      () =>
          board.runs.startAssistant('Words', press: board.runs.startHooks!.press).timeout(const Duration(seconds: 10)),
    );
    expect(started?.waitsForKey, isTrue, reason: 'the start waited for the key the window certified');

    const task = BlockTask(machine: 'Build box', project: 'demo', name: 'porelo-demo-assistant');
    host.tasks('b-id').value = const [BlockTaskRow(task: task, name: 'assistant', running: true, callerKey: _offer)];

    expect(host.openedTerminals, isEmpty);
    await closed(tester, block);
  });

  // Harm: the start of an assistant is looked for on this computer, or its Stop and its terminal reach the wrong one.
  testWidgets('an assistant is followed, stopped and opened on the machine of its board', (tester) async {
    final (block, board) = await opened(tester);
    final started = await tester.runAsync(
      () =>
          board.runs.startAssistant('Words', press: board.runs.startHooks!.press).timeout(const Duration(seconds: 10)),
    );
    host.tasks('b-id').value = const [];
    host.starts('a-id').value = const [BlockStart(id: 'here', project: 'demo', callerKey: _offer, progress: 0.9)];
    host.starts('b-id').value = const [BlockStart(id: 'there', project: 'demo', callerKey: _offer, progress: 0.4)];
    const typed = (words: 'Words', agent: null, agentWords: '', model: '');
    board.runs.assistant.take(
      started!,
      window: board.runs.startHooks!.starts!(board.runs.planner, 'demo'),
      typed: typed,
    );
    final assistant = board.runs.assistant;
    expect(assistant.progress, 0.4);

    host.stopping = (_, _) async => throw const BlockRefusal('NotNow', 'Not now.');
    await assistant.stop();
    expect(
      [host.stoppedStarts, assistant.problem],
      [
        [('b-id', 'there')],
        'Not now.',
      ],
    );

    const task = BlockTask(machine: '/run/b.sock', project: 'demo', name: 'c');
    host.tasks('b-id').value = const [BlockTaskRow(task: task, name: 'assistant', running: true, callerKey: _offer)];
    assistant.openTerminal();
    expect(host.openedTerminals.map((opened) => opened.$1), [task]);
    await closed(tester, block);
  });

  // Harm: the button that puts a failure right opens the sign-in or the vault of another machine.
  testWidgets('the sign-in, the vault and the words of a refusal are asked of the board\'s machine', (tester) async {
    final (block, board) = await opened(tester);
    final starts = board.runs.startHooks!.starts!(board.runs.planner, 'demo')!;
    await starts.signIn('claude', label: 'Claude Code');
    expect(host.openedSignIns, [('b-id', 'claude', 'Claude Code')]);
    expect(
      starts.refusedWords('SignInNeeded', parameters: const {'agent': 'claude'}, agentLabel: 'Claude Code'),
      host.refusedStartWords('b-id', 'SignInNeeded', parameters: const {'agent': 'claude'}, agentLabel: 'Claude Code'),
    );
    expect(starts, board.runs.startHooks!.starts!(board.runs.planner, 'demo'), reason: 'the same machine');
    await closed(tester, block);
  });

  // Harm: the agents offered for another machine's board are those of a machine that carries the same project, which
  // this computer's client picks.
  testWidgets('the agents offered for another machine\'s board are that machine\'s', (tester) async {
    final (block, board) = await opened(tester);

    final offered = await tester.runAsync(() => board.runs.startHooks!.agents.on(board.runs.planner));

    expect(offered?.agents.map((agent) => agent.name), ['agent-of-b-id'], reason: 'the agents of that machine');
    await closed(tester, block);
  });
}

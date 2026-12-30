import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart' show StartedTaskState;
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/own_planner.dart';
import 'support/both_blocks.dart';

BlockMachine _machine(String id, String name, {bool here = false}) => BlockMachine(
  id: id,
  name: name,
  kind: here ? 'local' : 'host',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
  projects: const [BlockProject('demo')],
);

const _offer = '00000000-0000-4000-8000-000000000001';

Map<String, Object?> _discussion() => {
  'task': {
    'offer': _offer,
    'kind': 'discussion',
    'opensTerminal': true,
    'issues': <String>[],
    'agent': 'claude',
    'model': 'm',
    'mode': 'AGENT',
    'allRepositories': true,
    'rights': ['report'],
    'readLanded': <String>[],
    'projectServices': true,
    'screenGiven': true,
    'prompt': 'Discuss.',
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
    host.listing = (machine) async => const BlockAgents([BlockAgent('claude', choice: Text('claude'))]);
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
      if (path.endsWith('/ideas/discussion')) return (HttpStatus.ok, jsonEncode(_discussion()));
      if (path == '/projects/demo/events') {
        final board = jsonEncode(jsonDecode(File('test/served/mock/board-event.json').readAsStringSync()));
        return (
          HttpStatus.ok,
          'event: board\ndata: $board\n\n'
              'event: work\ndata: {"frame":0,"revision":"mock@1","stories":[],"issues":[]}\n\n',
        );
      }
      if (path == '/projects/demo/work') {
        return (
          HttpStatus.ok,
          jsonEncode({
            'runs': [
              {
                'story': 'ST1',
                'run': 'r9',
                'since': '2026-12-07T19:00:00Z',
                'tasks': <Object>[],
                'keysWanted': 2,
                'keysLeft': 0,
              },
            ],
            'needsYou': <Object>[],
          }),
        );
      }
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
    // The board's events are the stream its running work is read again on.
    remote.streamed.add('/projects/demo/events');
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
    await tester.pumpWidget(const SizedBox());
    block.dispose();
    await tester.pump(const Duration(seconds: 1));
  }

  // Harm: a discussion on another machine's board is refused as no machine, or asks the form of this computer, or
  // certifies its key on this computer, so the planner of that machine waits for it for ever.
  testWidgets('a discussion on another machine\'s board asks the form and certifies the key on that machine', (
    tester,
  ) async {
    final (block, board) = await opened(tester);

    final hooks = board.runs.startHooks!;
    final started = board.runs.discussIdea('An idea', choose: hooks.chooseDiscussion, press: hooks.press);
    for (var turn = 0; turn < 5; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(milliseconds: 100));
    }
    expect(find.textContaining('On Build box'), findsOneWidget, reason: 'the form names the machine of this board');
    await tester.tap(find.byKey(const Key('discussion-start')));
    for (var turn = 0; turn < 5; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(milliseconds: 100));
    }
    final answer = await tester.runAsync(() => started.timeout(const Duration(seconds: 10)));

    expect(answer?.state, StartedTaskState.waiting, reason: 'the planner of that machine took the discussion');
    expect(board.actionProblem, isNull, reason: 'nothing was refused');
    expect(stock.held('b-id', 'demo', 'planner/press/$_offer'), 1, reason: 'the key is certified on that machine');
    expect(stock.held('a-id', 'demo', 'planner/press/$_offer'), 0, reason: 'and not on this computer');
    await closed(tester, block);
  });

  // Harm: the keys of a plan released on another machine's board are certified on this computer.
  testWidgets('the keys of a plan released on another machine\'s board are certified on that machine', (tester) async {
    final (block, board) = await opened(tester);

    block.keys.released(
      source: board.runs.planner,
      project: 'demo',
      story: 'ST1',
      release: PlanRelease(
        work: 'story “A story”',
        repositories: ['repo'],
        wholeProject: false,
        tasks: 2,
        until: DateTime.now().add(const Duration(days: 1)),
      ),
      replaces: null,
    );
    block.keys.workSeen(board.runs.planner, 'demo', 'ST1', 'r9');
    block.keys.keysRead(board.runs.planner, 'demo', const PlanRunKeys(run: 'r9', keysWanted: 2, keysLeft: 0));
    for (var turn = 0; turn < 5; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(milliseconds: 100));
    }

    expect(stock.held('b-id', 'demo', 'planner/r9'), 2, reason: 'certified on the machine of the board');
    expect(block.keys.planOf(board.runs.planner, 'demo', 'r9')?.refusal, isNull, reason: 'the window was not refused');
    await closed(tester, block);
  });

  // Harm: a plan released on another machine's board never has the keys its run wants read from that machine's
  // planner, so none is certified and the planner waits for a key for ever.
  testWidgets('the keys a run on another machine\'s board wants are read from that machine\'s planner', (tester) async {
    final (block, board) = await opened(tester);
    for (var turn = 0; turn < 5; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(milliseconds: 100));
    }

    expect(
      remote.calls.where((call) => call.$1 == 'GET' && call.$2 == '/projects/demo/work'),
      isNotEmpty,
      reason: 'that machine\'s planner was asked for the project\'s work',
    );
    expect(
      block.keys.keysOf(board.runs.planner, 'demo', 'r9')?.keysWanted,
      2,
      reason: 'the keys its run wants are known, so a released plan is certified to them',
    );
    await closed(tester, block);
  });

  // Harm: a machine leaving the window's list while its boards notify disposes those boards inside their own
  // notification, which throws and leaves the planning screen broken.
  testWidgets('another machine leaving the list while its boards notify is let go after the notification', (
    tester,
  ) async {
    final (block, _) = await opened(tester);
    final boards = block.boardsOfMachine('b-id')!;
    // The machine's page is closed, as a machine that leaves the list has none open.
    await tester.pumpWidget(const SizedBox());
    // The list changes without telling anyone yet, as a host whose list and boards change in one turn does.
    final listed = [...host.machines.value];
    host.machines.value = listed;
    listed.removeWhere((machine) => machine.id == 'b-id');

    boards.select('demo');
    await tester.pump();

    expect(tester.takeException(), isNull, reason: 'the machine\'s boards are not disposed while they notify');
    expect(block.boardsOfMachine('b-id'), isNull, reason: 'the machine that left is let go');
    // The calls that machine's planner had under way end before the test does.
    for (var turn = 0; turn < 5; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(seconds: 1));
    }
    await closed(tester, block);
  });
}

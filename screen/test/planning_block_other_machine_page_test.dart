import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/block/block_window.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/own_planner.dart';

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

/// What the planner answers of a project's running work: no runs, and starts held by an emergency the person lifts.
final _held = jsonEncode({
  'runs': <Object>[],
  'needsYou': <Object>[],
  'planHeld': [
    {
      'code': 'STARTS_HELD',
      'text': 'The account\'s unattended starts are held.',
      'holds': [
        {'kind': 'emergency', 'id': 'e1', 'by': 'person:cli', 'liftable': true},
      ],
    },
  ],
});

const _open = Key('plan-held-open-machine');

void main() {
  late FakeBlockHost host;
  late OwnPlanner remote;

  setUp(() async {
    // The widget binding answers every HTTP request 400; the planner of this test is real.
    HttpOverrides.global = null;
    host = FakeBlockHost()..limitsAsked = Future.value();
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
      if (path == '/projects/demo/events') {
        final board = jsonEncode(jsonDecode(File('test/served/mock/board-event.json').readAsStringSync()));
        return (
          HttpStatus.ok,
          'event: board\ndata: $board\n\n'
              'event: work\ndata: {"frame":0,"revision":"mock@1","stories":[],"issues":[]}\n\n',
        );
      }
      if (path == '/projects/demo/work') return (HttpStatus.ok, _held);
      return (
        HttpStatus.ok,
        jsonEncode(
          path.endsWith('/workflow')
              ? {
                  'revision': 'r1',
                  'states': <Object>[],
                  'phases': <Object>[],
                  'tracker': {'kind': 'github'},
                }
              : {'revision': 'r1', 'stories': <Object>[]},
        ),
      );
    });
    // The board's events are the stream its running work is read on.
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

  Future<PlanningBlock> opened(WidgetTester tester) async {
    tester.view.physicalSize = const Size(900, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final block = PlanningBlock(host);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: block.page(
            const BlockPlace(machine: 'b-id', place: '1?project=demo&view=board'),
            const BlockPageFrame(note: SizedBox(), help: SizedBox()),
          ),
        ),
      ),
    );
    for (var turn = 0; turn < 40 && find.byKey(_open).evaluate().isEmpty; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(seconds: 1));
    }
    expect(find.byKey(_open), findsOne, reason: 'the other machine\'s board says its plan is held');
    return block;
  }

  Future<void> closed(WidgetTester tester, PlanningBlock block) async {
    // The requests the open page still has in flight end before the page goes.
    for (var turn = 0; turn < 5; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump(const Duration(milliseconds: 100));
    }
    await tester.pumpWidget(const SizedBox());
    block.dispose();
    await tester.pump(const Duration(seconds: 1));
  }

  // Harm: the person sent nowhere, or to another machine's page, when a hold on another machine must be lifted.
  testWidgets('the held line of another machine\'s board opens that machine\'s page', (tester) async {
    final block = await opened(tester);
    expect(
      find.text('Lift on Build box\'s page'),
      findsOne,
      reason: 'the board\'s machine by its name in the window, never the planner\'s service name',
    );

    await tester.tap(find.byKey(_open));
    await tester.pump();

    expect(host.openedMachines, ['b-id'], reason: 'the page of the machine whose plan is held');
    expect(find.byKey(const Key('plan-held-not-opened')), findsNothing, reason: 'nothing is said to be missing');
    await closed(tester, block);
  });

  // Harm: this computer's hold sent to another machine's page.
  test('this computer\'s planner opens this computer\'s page', () {
    final planning = BlockPlanningHost(host, planner: 'planner-here');

    expect(planning.openMachinePage(provider: 'planner-here'), isTrue, reason: 'this computer is listed');
    expect(host.openedMachines, ['a-id'], reason: 'this computer\'s page');
  });

  // Harm: the plan view's way to the installation opens the machine's page but not its Installation entry, or
  // a hold's page opens at that entry.
  test('the installation\'s section reaches the window, a plain page opens without one', () {
    final planning = BlockPlanningHost(host, planner: 'planner-here');

    expect(
      planning.openMachinePage(provider: 'planner-here', section: PlanningMachinePage.installation),
      isTrue,
      reason: 'this computer is listed',
    );
    expect(planning.openMachinePage(provider: 'planner-here'), isTrue, reason: 'this computer is listed');
    expect(host.openedMachines, ['a-id', 'a-id'], reason: 'this computer\'s page, both times');
    expect(host.openedSections, ['installation', null], reason: 'the section is passed on as asked');
  });

  // Harm: a machine the window no longer lists opened as nothing while the line says nothing, so the person thinks
  // the hold was lifted; or the page of another machine opened in its stead.
  test('a machine the window no longer lists opens nothing and says so', () {
    final planning = BlockPlanningHost(host, planner: null, machineId: 'gone-id');

    expect(planning.openMachinePage(provider: 'Build box'), isFalse, reason: 'its machine is not listed');
    expect(host.openedMachines, isEmpty, reason: 'no other machine\'s page opens in its stead');
  });
}

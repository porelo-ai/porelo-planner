import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/planning.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_service.dart';

import 'support/fake_planning.dart';
import 'support/own_planner.dart';

/// A window that counts what its terminal and status line were given.
class _Host extends FakeBlockHost {
  Object? terminalRefused;

  @override
  Future<void> terminalHere({String? typedLine, String? title, String? explanation}) async {
    if (terminalRefused case final refused?) throw refused;
    await super.terminalHere(typedLine: typedLine, title: title, explanation: explanation);
  }
}

void main() {
  late _Host host;

  setUp(() {
    host = _Host()..running = (argv) async => fail('the page itself runs nothing: $argv');
    // This computer, on which no planner listens until a test says so.
    host.machines.value = const [
      BlockMachine(
        id: 'here',
        name: 'here',
        kind: 'local',
        isThisComputer: true,
        current: true,
        watched: true,
        reached: true,
        reach: '',
        projects: [],
      ),
    ];
    host.connecting = (_, _) async =>
        throw const BlockConnectRefused(BlockConnectFailure.absent, 'absent', 'No planner listens on this computer.');
  });
  tearDown(() => host.dispose());

  Future<_Service> opened(WidgetTester tester, _Service service, {double width = 800}) async {
    tester.view.physicalSize = Size(width, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    addTearDown(service.dispose);
    final block = PlanningBlock(host, client: service);
    addTearDown(block.dispose);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: block.page(const BlockPlace(place: ''), const BlockPageFrame(note: SizedBox(), help: SizedBox())),
        ),
      ),
    );
    await tester.pump(const Duration(seconds: 1));
    return service;
  }

  Future<void> tap(WidgetTester tester, String key) async {
    await tester.tap(find.byKey(Key(key)));
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));
  }

  // Harm: the service started for good, the account lingering and a vault left open while nobody is signed in,
  // without the person having been told so before.
  for (final width in [390.0, 560.0]) {
    testWidgets('a stopped service is started only after a confirmation that says what stays open, $width wide', (
      tester,
    ) async {
      final service = await opened(
        tester,
        _Service(const PlannerServiceStopped(), plannerServiceStopped),
        width: width,
      );

      expect(find.text(plannerServiceStopped), findsOneWidget);
      await tap(tester, 'planning-start-service');

      final words = tester.widget<Text>(find.byKey(const Key('planning-service-words'))).data!;
      expect(
        words,
        allOf([
          contains('linger'),
          contains('every sign-in'),
          contains('--for'),
          contains('porelo vault lock'),
          contains('while nobody is signed in'),
          contains('systemctl --user disable --now porelo-planner'),
          contains('loginctl disable-linger'),
        ]),
      );

      await tap(tester, 'planning-service-no');
      expect(service.starts, 0, reason: 'no answer starts nothing');

      await tap(tester, 'planning-start-service');
      await tap(tester, 'planning-service-yes');
      expect(service.starts, 1);
      expect(tester.takeException(), isNull);
    });
  }

  // Harm: a confirmation answered after the service was started meanwhile, from this place or outside it, enables and
  // starts the unit once more.
  testWidgets('a confirmation given once the service no longer stands stopped starts nothing', (tester) async {
    final service = await opened(tester, _Service(const PlannerServiceStopped(), plannerServiceStopped));
    await tap(tester, 'planning-start-service');

    service.stands(const PlannerServiceRunning(mainPid: 7));
    await tester.pump();
    await tap(tester, 'planning-service-yes');

    expect(service.starts, 0);
  });

  // Harm: the same, where a planner run by hand answers meanwhile and the unit still stands stopped: its board would be
  // closed and the account left lingering.
  testWidgets('a confirmation given once a planner answers starts nothing', (tester) async {
    final service = await opened(tester, _Service(const PlannerServiceStopped(), plannerServiceStopped));
    await tap(tester, 'planning-start-service');

    service.notReached = null;
    service.stands(const PlannerServiceStopped());
    await tester.pump();
    await tap(tester, 'planning-service-yes');

    expect(service.starts, 0);
  });

  // Harm: a person who started the service outside the window, or whose start failed, has no way to look again but a
  // restart of the window.
  testWidgets('a stopped service offers to look again beside its start, and a refresh looks too', (tester) async {
    final service = await opened(tester, _Service(const PlannerServiceStopped(), plannerServiceStopped));

    expect(find.byKey(const Key('planning-start-service')), findsOneWidget);
    await tap(tester, 'planning-look-again');
    expect(service.reaches, 1);
    final block = PlanningBlock(host, client: service);
    addTearDown(block.dispose);
    await block.refresh();
    expect(service.reaches, 2);
  });

  // Harm: an install run on the person's behalf, or with the wrong package manager; a planner installed stays unseen.
  testWidgets('a missing service opens a terminal with the install line typed in and not run, then looks again', (
    tester,
  ) async {
    final service = await opened(
      tester,
      _Service(const PlannerServiceMissing(), plannerNotInstalled, installLine: 'sudo apt install porelo-planner'),
    );

    expect(find.text(plannerNotInstalled), findsOneWidget);
    expect(find.byKey(const Key('planning-start-service')), findsNothing);
    await tap(tester, 'planning-install-planner');

    expect(host.terminals, ['sudo apt install porelo-planner'], reason: 'typed once, without a line end');
    expect(service.reaches, 1);
  });

  // Harm: a window that opens no terminal leaves a button that does nothing.
  testWidgets('a terminal the window does not open is said', (tester) async {
    host.terminalRefused = const BlockRefusal('NotOffered', 'This window opens no terminal.', notOffered: true);
    final service = await opened(
      tester,
      _Service(const PlannerServiceMissing(), plannerNotInstalled, installLine: 'sudo apt install porelo-planner'),
    );
    await tap(tester, 'planning-install-planner');

    expect(host.said.single.$1, 'This window opens no terminal.');
    expect(service.reaches, 0);
  });

  // Harm: a terminal that fails for another reason than a refusal leaves a button that does nothing and no word why.
  testWidgets('a terminal that fails for another reason is said with its reason', (tester) async {
    host.terminalRefused = StateError('no display');
    final service = await opened(
      tester,
      _Service(const PlannerServiceMissing(), plannerNotInstalled, installLine: 'sudo apt install porelo-planner'),
    );
    await tap(tester, 'planning-install-planner');

    expect(host.said.single.$1, allOf(contains('terminal'), contains('no display')));
    expect(service.reaches, 0);
    expect(tester.takeException(), isNull);
  });

  testWidgets('a missing service on a distribution the package is not built for offers no terminal', (tester) async {
    await opened(tester, _Service(const PlannerServiceMissing(), plannerNotInstalled));

    expect(find.byKey(const Key('planning-install-planner')), findsNothing);
    expect(find.byKey(const Key('planning-look-again')), findsOneWidget, reason: 'installed by hand, it is found');
  });

  // Harm: an answer systemctl gave that is none of the three known is taken for one of them.
  testWidgets('an unclear service answer is said, with no start and no install offered', (tester) async {
    await opened(tester, _Service(const PlannerServiceUnclear('masked'), 'porelo-planner cannot be reached: masked'));

    expect(find.text('porelo-planner cannot be reached: masked'), findsOneWidget);
    expect(find.byKey(const Key('planning-start-service')), findsNothing);
    expect(find.byKey(const Key('planning-install-planner')), findsNothing);
    expect(find.byKey(const Key('planning-look-again')), findsOneWidget);
  });

  // Harm: a second start offered while the first is under way.
  testWidgets('a start under way offers nothing', (tester) async {
    await opened(tester, _Service(const PlannerServiceStopped(), plannerServiceComing, busy: true));
    expect(find.byKey(const Key('planning-service-busy')), findsOneWidget);
    expect(find.byKey(const Key('planning-start-service')), findsNothing);
  });

  const older = (running: '0.4.0~snapshot.9', installed: '0.4.0~snapshot.12');

  // Harm: an upgraded package that never reaches the planner that runs, or a refused restart nobody hears of.
  testWidgets('an older planner than the package is offered a restart above the board, a refusal said', (tester) async {
    final service = await opened(
      tester,
      _Service(const PlannerServiceRunning(mainPid: 7), null, restart: older)..refused = 'Access denied',
    );

    expect(find.textContaining(older.running), findsOneWidget);
    expect(find.textContaining(older.installed), findsOneWidget);
    await tap(tester, 'planning-restart-service');
    await tap(tester, 'planning-restart-yes');
    expect(service.restarts, 1);
    expect(host.said.single.$1, 'Access denied');
    expect(find.byType(PlanningScreen), findsOneWidget);
  });

  // Harm: a restart that cuts off the board and a save under way, asked by one stray tap.
  testWidgets('a restart is asked first and made only on a yes', (tester) async {
    final service = await opened(tester, _Service(const PlannerServiceRunning(mainPid: 7), null, restart: older));

    await tap(tester, 'planning-restart-service');
    expect(find.byKey(const Key('planning-restart-confirm')), findsOneWidget);
    expect(service.restarts, 0, reason: 'nothing is restarted before the answer');

    await tap(tester, 'planning-restart-no');
    expect(find.byKey(const Key('planning-restart-confirm')), findsNothing);
    expect(service.restarts, 0, reason: 'no answer restarts nothing');

    await tap(tester, 'planning-restart-service');
    await tap(tester, 'planning-restart-yes');
    expect(service.restarts, 1);
  });

  // Harm: a restart that did not bring the installed build is offered again and again, each one in vain.
  testWidgets('a restart that left the same build answering is said, and not offered again', (tester) async {
    await opened(tester, _Service(const PlannerServiceRunning(mainPid: 7), null, restart: older, unchanged: true));

    expect(find.textContaining('did not change'), findsOneWidget);
    expect(find.byKey(const Key('planning-restart-service')), findsNothing);
  });

  testWidgets('a planner of the installed build is offered no restart', (tester) async {
    await opened(tester, _Service(const PlannerServiceRunning(mainPid: 7), null));
    expect(find.byKey(const Key('planning-restart-offer')), findsNothing);
    expect(find.byType(PlanningScreen), findsOneWidget);
  });

  group('the block\'s own planner', () {
    /// The block over its own planner, its window asked for its factors within the test's own time.
    PlanningBlock own() {
      host.limitsAsked = Future.value();
      return PlanningBlock(host);
    }

    Future<void> pumped(WidgetTester tester, PlanningBlock block) async {
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: block.page(const BlockPlace(place: ''), const BlockPageFrame(note: SizedBox(), help: SizedBox())),
          ),
        ),
      );
      await tester.pump(const Duration(seconds: 1));
    }

    /// Lets the block look for its planner through the window's connection.
    Future<void> looked(WidgetTester tester) async {
      for (var turn = 0; turn < 30; turn++) {
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
        await tester.pump(const Duration(milliseconds: 20));
      }
    }

    // Harm: a person whose planner is installed but does not run is told to install it, and not offered its start.
    testWidgets('of a unit that does not run is said to be stopped, not missing', (tester) async {
      final service = UserService(UserService.stopped);
      host.running = service.run;
      final block = own();
      await pumped(tester, block);
      await looked(tester);

      expect(find.text(plannerServiceStopped), findsOneWidget);
      expect(find.text(plannerNotInstalled), findsNothing);
      expect(find.byKey(const Key('planning-start-service')), findsOneWidget);
      expect(find.byType(PlanningScreen), findsNothing);
      expect(block.entries(null).value.map((entry) => entry.count), everyElement(isNull));
      expect(block.entries(null).value.singleWhere((entry) => entry.id == 'planning').countWords, isNull);
      expect(service.changes, isEmpty, reason: 'nothing is started by itself');
      expect(block.about.value, ['planner: not reached']);
      expect(block.logFiles, isEmpty);
      expect((await block.level(BlockLogLevel.debug)).whyNot, plannerServiceStopped);
      block.dispose();
    });

    // Harm: the planner's commands run beside the window, where nobody sees or bounds them.
    testWidgets('is started through the window alone, once the person said yes', (tester) async {
      final service = UserService(UserService.stopped, answer: (program, _) => const BlockRun(1, '', 'Access denied'));
      host.running = service.run;
      final block = own();
      await pumped(tester, block);
      await looked(tester);
      await tap(tester, 'planning-start-service');
      expect(service.changes, isEmpty);
      await tap(tester, 'planning-service-yes');

      expect(service.changes, ['loginctl enable-linger']);
      expect(find.textContaining('Access denied'), findsOneWidget);
      block.dispose();
    });

    // Harm: a board waits on a planner looked for with other limits than the person set, or never says it waits.
    testWidgets('is looked for once the window was asked for its factors', (tester) async {
      final service = UserService(UserService.stopped);
      host.running = service.run;
      final asked = Future<void>.delayed(const Duration(seconds: 5));
      host.limitsAsked = asked;
      final block = PlanningBlock(host);
      await pumped(tester, block);
      expect(find.text(plannerWaitsForLimits), findsOneWidget);
      expect(service.ran, isEmpty);
      await tester.pump(const Duration(seconds: 5));
      await looked(tester);
      expect(find.text(plannerServiceStopped), findsOneWidget);
      block.dispose();
    });

    // Harm: a look goes on after the window let go of the block, or a planner that is another's is ended with it.
    testWidgets('is let go of with the block, and a planner given is not', (tester) async {
      host.running = UserService(UserService.stopped).run;
      final block = own();
      await tester.pump(const Duration(seconds: 1));
      await looked(tester);
      final made = block.client as LocalPlanner;
      block.dispose();
      expect(() => made.addListener(() {}), throwsFlutterError);

      final given = LocalPlanner(
        projects: () => const [],
        repositories: (project) => throw StateError('no project is read'),
        service: PlannerService(run: UserService(UserService.missing).run),
        connect: () async => throw StateError('no planner is reached'),
      );
      PlanningBlock(host, client: given).dispose();
      given.addListener(() {});
      given.dispose();
    });

    // Harm: a task the screen reports through the block's own planner is reported past the offers the block keeps.
    testWidgets('reports a task through the block\'s kept offers alone', (tester) async {
      host.running = UserService(UserService.stopped).run;
      final block = own();
      await tester.pump(const Duration(seconds: 1));
      await looked(tester);
      await expectLater(
        block.client.taskEvent(
          'demo',
          'porelo',
          PlanningTaskEvent.started,
          offer: 'o-1',
          container: 'porelo-demo',
          machine: 'laptop',
        ),
        throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'TaskEventConflict')),
      );
      block.dispose();
    });

    // Harm: a project removed on one machine leaves the planning of another, or is planned on though none lists it.
    testWidgets('keeps a project another machine lists, and says where it may still keep one', (tester) async {
      BlockMachine machine(String id, {bool watched = true}) => BlockMachine(
        id: id,
        name: id,
        kind: 'local',
        isThisComputer: false,
        current: false,
        watched: watched,
        reached: watched,
        reach: '',
        projects: const [BlockProject('demo')],
      );
      host.running = UserService(UserService.stopped).run;
      final block = own();
      await tester.pump(const Duration(seconds: 1));
      await looked(tester);

      host.machines.value = [machine('one'), machine('two')];
      expect(await block.forgetProject('one', 'demo'), isNull);
      host.machines.value = [machine('one'), machine('two', watched: false)];
      expect(await block.forgetProject('one', 'demo'), contains('may still keep the planning of demo'));
      block.dispose();
    });
  });
}

/// A planner whose user service stands as [serviceState], saying [notReached], counting the starts and restarts asked.
class _Service extends FakePlanningClient implements OffersThePlannerService {
  _Service(
    this.serviceState,
    this.notReached, {
    this.installLine,
    this.restart,
    this.unchanged = false,
    this.busy = false,
  }) : super([]);

  @override
  PlannerServiceState serviceState;

  /// Stands as [state] from now on, as the service read anew says.
  void stands(PlannerServiceState state) {
    serviceState = state;
    notifyListeners();
  }

  @override
  String? notReached;

  @override
  final String? installLine;

  final ({String running, String installed})? restart;
  final bool unchanged, busy;

  /// What a restart answers.
  String? refused;

  int starts = 0;
  int restarts = 0;
  int reaches = 0;

  @override
  bool get restartUnchanged => unchanged;

  @override
  ({String running, String installed})? get restartOffered => restart;

  @override
  bool get serviceBusy => busy;

  @override
  Future<String?> startService() async {
    starts++;
    return null;
  }

  @override
  Future<String?> restartService() async {
    restarts++;
    return refused;
  }

  @override
  Future<void> reach() async => reaches++;
}

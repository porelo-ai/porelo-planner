import 'dart:async';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show Health;
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_build.dart';
import 'package:porelo_planning/src/block/planner_service.dart';

import 'support/own_planner.dart';

const _stopped = UserService.stopped;
const _missing = UserService.missing;
String _running(int mainPid) => UserService.running(mainPid);

void main() {
  late PlannerPlace here;
  late OwnPlanner own;
  final planners = <LocalPlanner>[];

  setUp(() async {
    here = PlannerPlace();
    own = await OwnPlanner.start((_, _, _) => (HttpStatus.notFound, '{}'));
  });

  tearDown(() async {
    for (final planner in planners) {
      planner.dispose();
    }
    planners.clear();
    await own.server.close(force: true);
  });

  /// Lets the planner listen on its socket, as the service's planner does once it started.
  void announce() => here.serve(own);

  LocalPlanner planner(
    UserService service, {
    String osRelease = 'ID=ubuntu\n',
    String? Function()? runningVersion,
    OpenPlanner? open,
    ConnectPlanner? connect,
    Duration follow = const Duration(seconds: 30),
    Future<DateTime?> Function()? packagesChangedAt,
    Future<void> Function()? limitsAsked,
  }) => LocalPlanner(
    limitsAsked: limitsAsked,
    connect: connect ?? here.connect,
    service: PlannerService(run: service.run, osRelease: () async => osRelease, user: 'person'),
    packagesChangedAt: packagesChangedAt ?? () async => null,
    open: open ?? ({required open}) => PlannerConnection(open),
    ask: () async =>
        PlannerBuild(Health(status: 'UP', version: runningVersion?.call() ?? '', commit: null, poreloAnswers: true)),
    wait: const Duration(milliseconds: 400),
    poll: const Duration(milliseconds: 20),
    follow: follow,
  )..let(planners.add);

  // Harm: the person is offered nothing, or the wrong thing, where the planner's service does not run.
  test('a stopped service is said, offered to start, and nothing is started by itself', () async {
    final service = UserService(_stopped);
    final planning = planner(service);

    await planning.reach();

    expect(planning.notReached, plannerServiceStopped);
    expect(planning.serviceState, isA<PlannerServiceStopped>());
    expect(planning.installLine, isNull);
    expect(service.changes, isEmpty);
  });

  test('a missing service is said, with the install line of this distribution', () async {
    final service = UserService(_missing);
    final planning = planner(service, osRelease: 'ID=fedora\n');

    await planning.reach();

    expect(planning.notReached, plannerNotInstalled('this computer'));
    expect(planning.serviceState, isA<PlannerServiceMissing>());
    expect(planning.installLine, 'sudo dnf install porelo-planner');
    expect(service.changes, isEmpty);
  });

  test('a running service whose planner does not answer yet is waited for, never started', () async {
    final service = UserService(_running(4242));
    final planning = planner(service);

    await planning.reach();

    expect(planning.notReached, plannerServiceComing);
    expect(service.changes, isEmpty);
  });

  // Harm: a planner that answers is restarted, stopped or replaced by one the window starts, though the person asked
  // for nothing.
  test('a planner that answers is used as it is: nothing is changed and nothing started', () async {
    announce();
    final service = UserService(_stopped);
    final planning = planner(service);

    await planning.reach();

    expect(planning.notReached, isNull);
    expect(planning.providers.single.name, LocalPlanner.name);
    expect(service.changes, isEmpty);
  });

  // Harm: on a machine whose Porelo gives no limits, the planning place waits for them for good, and the service's
  // planner, which takes its limits from Porelo itself, is never used.
  test(
    'a running service is reached once this computer\'s Porelo was asked for its limits, though it gave none',
    () async {
      announce();
      final asked = Completer<void>();
      final planning = planner(UserService(_running(pid)), limitsAsked: () => asked.future);

      final reaching = planning.reach();
      await Future<void>.delayed(const Duration(milliseconds: 50));
      expect(planning.notReached, plannerWaitsForLimits, reason: 'nothing is looked for before Porelo was asked');
      expect(planning.providers, isEmpty);

      // As the machines model completes it once the local daemon answered the ask, a refusal ("no Limits") included.
      asked.complete();
      await reaching;

      expect(planning.notReached, isNull);
      expect(planning.providers.single.name, LocalPlanner.name);
    },
  );

  // Harm: a start the person confirmed leaves the planning place waiting without end, or says nothing of a refusal.
  test('a start the person asked for lingers, enables the unit, and finds the planner it starts', () async {
    final service = UserService(
      _stopped,
      answer: (program, _) => BlockRun(0, program == 'id' ? 'person\n' : 'Linger=no\n', ''),
    );
    service.afterwards = (arguments) {
      if (arguments.contains('--now')) {
        service.shown = _running(pid);
        announce();
      }
    };
    final planning = planner(service);
    await planning.reach();

    expect(await planning.startService(), isNull);

    expect(service.changes, ['loginctl enable-linger person', 'systemctl --user enable --now porelo-planner']);
    expect(planning.notReached, isNull);
    expect(planning.providers, hasLength(1));
  });

  test('a refused start is said in its words, and the start stays offered', () async {
    final service = UserService(
      _stopped,
      answer: (program, arguments) => program == 'systemctl'
          ? BlockRun(1, '', 'Failed to enable unit: Unit file porelo-planner.service is masked.')
          : BlockRun(0, 'Linger=yes\n', ''),
    );
    final planning = planner(service);
    await planning.reach();

    final refused = await planning.startService();

    expect(refused, contains('is masked'));
    expect(planning.notReachedDetails, contains('is masked'));
    expect(planning.serviceState, isA<PlannerServiceStopped>());
    expect(planning.serviceBusy, isFalse);
  });

  test('a start whose planner never answers is said with what systemctl says, and its journal', () async {
    final service = UserService(_stopped, answer: (_, _) => BlockRun(0, 'Linger=no\n', ''));
    service.afterwards = (arguments) {
      if (arguments.contains('--now')) {
        service.shown = 'LoadState=loaded\nActiveState=failed\nUnitFileState=enabled\nMainPID=0\n';
      }
    };
    final planning = planner(service);
    await planning.reach();

    final said = await planning.startService();

    expect(said, allOf(contains('failed'), contains('journalctl --user -u porelo-planner')));
    expect(planning.notReachedDetails, said);
    expect(planning.serviceState, isA<PlannerServiceStopped>());
  });

  // Harm: the person reads that the last run failed, and neither which folder stops the planner nor what to do.
  test('a planner that did not start for a folder is said with the folder and what to do', () async {
    const refusal = "/home/person/state is a directory its group or others can write. To mend it: chmod go-w '/x'";
    const failed = 'LoadState=loaded\nActiveState=failed\nUnitFileState=enabled\nMainPID=0\nExecMainStatus=';
    BlockRun answer(String program, List<String> _) => program == 'journalctl'
        ? BlockRun(0, 'porelo-planner: not started: an older one\nporelo-planner: not started: $refusal\nFailed.\n', '')
        : BlockRun(0, 'Linger=yes\n', '');
    final service = UserService('${failed}78\n', answer: answer);
    final planning = planner(service);

    await planning.reach();
    expect(planning.notReached, plannerServiceRefused(refusal));
    expect(planning.serviceState, isA<PlannerServiceStopped>(), reason: 'the start stays offered');
    expect(await planning.startService(), plannerServiceRefused(refusal));
    expect(planning.notReached, plannerServiceRefused(refusal));

    // Another failure is not told by a line an earlier run left.
    final other = planner(UserService('${failed}1\n', answer: answer));
    await other.reach();
    expect(other.notReached, plannerServiceFailed);
  });

  // Harm: a second confirmation while the first start waits for its planner enables and starts the unit twice, or
  // the place offers the start again as if nothing were under way.
  test('a second start asked while the first waits for its planner runs nothing more', () async {
    final accepted = Completer<void>();
    final service = UserService(_stopped, answer: (_, _) => BlockRun(0, 'Linger=no\n', ''));
    service.afterwards = (arguments) {
      if (arguments.contains('--now') && !accepted.isCompleted) accepted.complete();
    };
    final planning = planner(service);
    await planning.reach();

    final first = planning.startService();
    await accepted.future;
    // systemctl has answered; the window now waits for the planner to answer.
    await Future<void>.delayed(const Duration(milliseconds: 60));
    expect(planning.serviceBusy, isTrue, reason: 'the start is under way until its planner answers or the wait ends');
    expect(planning.serviceState, isNot(isA<PlannerServiceStopped>()), reason: 'systemctl took the start');
    final second = planning.startService();
    await Future.wait([first, second]);

    expect(service.ran.where((line) => line.contains('enable --now')), hasLength(1));
    expect(planning.serviceBusy, isFalse);
  });

  // Harm: a look that never ends holds a start the person asked for for ever, the place waiting without end.
  test('a start while a look hangs waits for that look no longer than the start\'s bound', () async {
    final hanging = Completer<BlockConnection>();
    var connects = 0;
    final service = UserService(_stopped, answer: (_, _) => BlockRun(0, 'Linger=no\n', ''));
    final planning = planner(
      service,
      connect: () async {
        if (++connects == 1) return hanging.future;
        throw const BlockConnectRefused(BlockConnectFailure.absent, 'absent', 'No planner.');
      },
    );
    unawaited(planning.reach());
    await Future<void>.delayed(const Duration(milliseconds: 50));

    final said = await planning.startService().timeout(
      const Duration(seconds: 10),
      onTimeout: () => fail('the start waited for the look that hangs'),
    );

    expect(said, contains('did not answer within'));
  });

  group('the restart offer', () {
    // Harm: a planner run by hand, or one newer than the package, restarted to an older build; an upgrade never
    // reaching the planner that runs.
    late String runs;
    late String installedNow;
    late UserService service;

    Future<LocalPlanner> reached({
      required String running,
      required String installed,
      required int mainPid,
      BlockRun restarted = const BlockRun(0, '', ''),
      bool restartChangesTheBuild = true,
      Duration follow = const Duration(seconds: 30),
      Future<DateTime?> Function()? packagesChangedAt,
    }) async {
      runs = running;
      installedNow = installed;
      announce();
      service = UserService(
        _running(mainPid),
        answer: (program, arguments) => switch (program) {
          'dpkg-query' => BlockRun(0, 'ii $installedNow-1', ''),
          // The restarted service runs the installed build, unless the test says it does not.
          'systemctl' when arguments.contains('restart') => restarted.also(() {
            if (restarted.exit == 0 && restartChangesTheBuild) runs = installedNow;
          }),
          _ => BlockRun(1, '', ''),
        },
      );
      final planning = planner(
        service,
        runningVersion: () => runs,
        follow: follow,
        packagesChangedAt: packagesChangedAt,
      );
      await planning.reach();
      await until(planning, () => planning.serviceState != null);
      return planning;
    }

    test('is made where the service\'s own planner is older than the package installed', () async {
      final planning = await reached(running: '0.4.0~snapshot.9', installed: '0.4.0~snapshot.12', mainPid: pid);
      expect(planning.restartOffered, (running: '0.4.0~snapshot.9', installed: '0.4.0~snapshot.12'));
      expect(planning.restartUnchanged, isFalse);
    });

    test('is not made where the planner is the same build or newer', () async {
      expect((await reached(running: '0.4.0', installed: '0.4.0', mainPid: pid)).restartOffered, isNull);
      expect((await reached(running: '0.5.0', installed: '0.4.0', mainPid: pid)).restartOffered, isNull);
    });

    test('a restart runs systemctl restart and takes the offer away', () async {
      final planning = await reached(running: '0.4.0~snapshot.9', installed: '0.4.0~snapshot.12', mainPid: pid);
      expect(await planning.restartService(), isNull);
      // The versions are read again once the restarted planner is found.
      await until(planning, () => service.ran.lastIndexWhere((line) => line.contains(' show')) > _restartAt(service));
      expect(planning.restartOffered, isNull);
      expect(planning.notReached, isNull);
    });

    // Harm: a refused restart replaces the board with a line for good, though the planner still answers.
    test('a refused restart is answered to the person who asked, and the board and the offer stay', () async {
      final planning = await reached(
        running: '0.4.0~snapshot.9',
        installed: '0.4.0~snapshot.12',
        mainPid: pid,
        restarted: BlockRun(1, '', 'Failed to restart porelo-planner.service: Access denied'),
      );

      final refused = await planning.restartService();

      expect(refused, contains('Access denied'));
      expect(planning.notReached, isNull);
      expect(planning.providers, hasLength(1));
      expect(planning.restartOffered, (running: '0.4.0~snapshot.9', installed: '0.4.0~snapshot.12'));
      expect(planning.serviceBusy, isFalse);
    });

    // Harm: a restart that cannot bring the installed build offers itself again and again, each one in vain.
    test('a restart that leaves the same build answering says so, in place of the same offer', () async {
      final planning = await reached(
        running: '0.4.0~snapshot.9',
        installed: '0.4.0~snapshot.12',
        mainPid: pid,
        restartChangesTheBuild: false,
      );

      expect(await planning.restartService(), isNull);
      await until(planning, () => planning.restartUnchanged);

      expect(planning.restartOffered, (running: '0.4.0~snapshot.9', installed: '0.4.0~snapshot.12'));
    });

    // Harm: an upgrade while the window runs, which the package does not restart the service for, is never offered.
    test('an upgrade while the same planner answers is offered once the package database changed', () async {
      var changedAt = DateTime.utc(2026, 1, 1);
      final planning = await reached(
        running: '0.4.0',
        installed: '0.4.0',
        mainPid: pid,
        follow: const Duration(milliseconds: 20),
        packagesChangedAt: () async => changedAt,
      );
      expect(planning.restartOffered, isNull);

      installedNow = '0.4.1';
      changedAt = DateTime.utc(2026, 1, 2);
      await until(planning, () => planning.restartOffered != null);

      expect(planning.restartOffered, (running: '0.4.0', installed: '0.4.1'));
    });

    // Harm: the follow every few seconds runs dpkg each time, though nothing was installed.
    test('several follows of one planner read the installed version once while the package database stands', () async {
      await reached(
        running: '0.4.0',
        installed: '0.4.0',
        mainPid: pid,
        follow: const Duration(milliseconds: 20),
        packagesChangedAt: () async => DateTime.utc(2026, 1, 1),
      );
      await Future<void>.delayed(const Duration(milliseconds: 300));

      expect(service.ran.where((line) => line.startsWith('dpkg-query')), hasLength(1));
    });
  });
}

/// Where in [service]'s commands the last restart stands; -1 before any.
int _restartAt(UserService service) => service.ran.lastIndexWhere((line) => line.contains(' restart '));

/// Waits until [done] holds, checked whenever [planning] tells of a change, as its reads of the service and the
/// versions answer a moment after its look; fails after five seconds.
Future<void> until(LocalPlanner planning, bool Function() done) async {
  if (done()) return;
  final held = Completer<void>();
  void check() {
    if (!held.isCompleted && done()) held.complete();
  }

  planning.addListener(check);
  try {
    await held.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('it did not happen'));
  } finally {
    planning.removeListener(check);
  }
}

extension<T> on T {
  T let(void Function(T) use) {
    use(this);
    return this;
  }

  T also(void Function() then) {
    then();
    return this;
  }
}

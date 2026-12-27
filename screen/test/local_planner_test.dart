import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_log_level.dart';
import 'package:porelo_planning/src/block/planner_service.dart';

import 'support/own_planner.dart';
import 'support/both_blocks.dart';

void main() {
  late PlannerPlace here;
  late List<String> logged;

  final planners = <OwnPlanner>[];
  final clients = <LocalPlanner>[];
  final services = <UserService>[];

  setUp(() async {
    logged = [];
    here = PlannerPlace();
  });

  tearDown(() async {
    for (final client in clients) {
      client.dispose();
    }
    clients.clear();
    for (final planner in planners) {
      await planner.server.close(force: true);
    }
    planners.clear();
    final changes = [for (final service in services) ...service.changes];
    services.clear();
    expect(changes, isEmpty, reason: 'no planner may be started');
  });

  /// A planner that answers an empty board.
  Future<OwnPlanner> planner() async {
    final made = await OwnPlanner.start((method, path, _) {
      // The planner names where it keeps the project's items: a workflow without that is not one it serves.
      return (
        HttpStatus.ok,
        jsonEncode(
          path == '/projects'
              ? [
                  {'name': 'demo', 'state': 'open', 'needsYou': 0},
                ]
              : path.endsWith('/workflow')
              ? {
                  'revision': 'r1',
                  'states': <Object>[],
                  'phases': <Object>[],
                  'faults': <String>[],
                  'reasons': false,
                  'confirmedAt': null,
                  'tracker': {'kind': 'adapter', 'adapter': 'github', 'displayName': 'GitHub'},
                }
              : {'revision': 'r1', 'stories': <Object>[]},
        ),
      );
    });
    planners.add(made);
    return made;
  }

  LocalPlanner client({
    OpenPlanner? open,
    Duration follow = const Duration(seconds: 2),
    Duration listPeriod = const Duration(seconds: 20),
    String shown = UserService.missing,
    PlanningLimits limits = PlanningLimits.ones,
    String machine = 'this computer',
    TellPlannerLevel? tell,
    ValueListenable<BlockLogLevel>? logLevel,
    ValueNotifier<bool>? reached,
  }) {
    final service = UserService(shown);
    services.add(service);
    final made = LocalPlanner(
      service: PlannerService(run: service.run, osRelease: () async => null),
      packagesChangedAt: () async => null,
      changes: reached,
      reached: reached == null ? null : () => reached.value,
      connect: here.connect,
      open: open,
      limits: () => limits,
      log: (_, words) => logged.add(words),
      wait: const Duration(seconds: 5),
      poll: const Duration(milliseconds: 20),
      follow: follow,
      listPeriod: listPeriod,
      machineName: () => machine,
      tell: tell,
      logLevel: logLevel,
    );
    clients.add(made);
    return made;
  }

  /// Waits until [done] holds, checked whenever [local] tells of a change, as the follow does when it finds a planner
  /// anew; fails only after a bound a loaded machine still keeps, never after a count of polls.
  Future<void> until(LocalPlanner local, bool Function() done) async {
    if (done()) return;
    final held = Completer<void>();
    void check() {
      if (!held.isCompleted && done()) held.complete();
    }

    local.addListener(check);
    try {
      await held.future.timeout(const Duration(seconds: 20), onTimeout: () => fail('it did not happen'));
    } finally {
      local.removeListener(check);
    }
  }

  // Harm: the window reads a board from somewhere other than the planner that runs, or gives that planner a project
  // it lists itself.
  test('a running planner is reached through the window and its board read with no project given', () async {
    final running = await planner();
    here.serve(running);
    final local = client();

    await local.reach();

    expect(local.notReached, isNull);
    await until(local, () => local.projectList.value != null);
    final provider = local.providers.single;
    expect(provider.connected, isTrue);
    expect(provider.projects, ['demo'], reason: 'the projects are the ones its own list says it plans');
    await provider.tracker.planningWorkflow('demo');
    // The window asks the planner's build and its list of projects by itself once it found it: those read no board,
    // and may come at any point.
    final project = running.calls.where((call) => call.$2 != '/health' && call.$2 != '/projects');
    expect(project.map((call) => (call.$1, call.$2)), [
      ('GET', '/projects/demo/workflow'),
    ], reason: 'no project is given first');
    expect(running.hosts, everyElement('localhost'), reason: 'the planner takes the host localhost alone');
    expect(here.connects, 1, reason: 'one way to the planner, each call a socket of its own on it');
  });

  // Harm: a window without a planner shows an empty board as if planning had nothing, starts one of its own, or never
  // finds the planner once its service runs.
  test('where no planner runs and its service is not installed, nothing is started, the place says so, and a planner '
      'that comes is found', () async {
    final local = client(shown: UserService.missing, follow: const Duration(milliseconds: 50));

    await local.reach();

    expect(local.notReached, plannerNotInstalled('this computer'));
    expect(local.providers, isEmpty);

    final running = await planner();
    here.serve(running);
    await until(local, () => local.providers.isNotEmpty);

    expect(local.notReached, isNull);
    expect(local.providers.single.connected, isTrue);
  });

  // Harm: a planner the window refuses to connect to has the block offer a start of the service beside it, or loses the
  // window's words.
  test(
    'a connect the window refuses is said in its words, takes back the offer read before, and starts none',
    () async {
      final local = client(shown: UserService.stopped);
      await local.reach();
      expect(local.serviceState, isA<PlannerServiceStopped>());

      here.refusing = const BlockConnectRefused(
        BlockConnectFailure.notProven,
        'notProven',
        'The socket is not the planner\'s.',
      );
      await local.reach();

      expect(local.notReachedDetails, contains('The socket is not the planner\'s.'));
      expect(local.serviceState, isNull);
      expect(local.providers, isEmpty);
    },
  );

  // Harm: an unexpected failure while connecting escapes unseen and leaves the place looking forever.
  test('a failure other than a refusal while looking is said in words, and no planner is started', () async {
    here.refusing = StateError('the way could not be taken');
    final local = client();

    await local.reach();

    expect(local.notReachedDetails, contains('the way could not be taken'));
  });

  // Harm: a machine's Planning page opened before the window reached the machine says not connected for minutes
  // after it is reached, and the person takes the planner for broken.
  test('a planner not found is looked for at once when the window reaches its machine', () async {
    final reached = ValueNotifier(false);
    addTearDown(reached.dispose);
    final local = client(
      follow: const Duration(milliseconds: 20),
      listPeriod: const Duration(minutes: 1),
      reached: reached,
    );
    await local.reach();
    expect(local.notReached, isNotNull, reason: 'no planner answers yet');
    // Each look that finds none waits twice as long as the one before: the reach and the follows near 0.02, 0.06,
    // 0.14, 0.3, 0.62 and 1.26 s make seven connects; the next look waits about 1.3 s more.
    while (here.connects < 7) {
      await Future<void>.delayed(const Duration(milliseconds: 10));
    }

    here.serve(await planner());
    reached.value = true;
    await Future<void>.delayed(const Duration(milliseconds: 250));

    expect(local.notReached, isNull, reason: 'the look came with the machine reached, not with the grown wait');
  });

  // Harm: a planner installed or answering after the first try is never reached until the window is restarted.
  test('a failed reach is tried again, and finds a planner whose service runs since', () async {
    final started = await planner();
    final local = client(shown: UserService.missing);
    await local.reach();
    expect(local.notReached, plannerNotInstalled('this computer'));

    here.serve(started);
    await local.reach();

    expect(local.notReached, isNull);
  });

  // Harm: a project the window drops is taken from a planner that lists projects itself, or reported as kept.
  test('forgetting a project asks nothing of the planner and has nothing to say', () async {
    final running = await planner();
    here.serve(running);
    final local = client();
    await local.reach();
    final host = FakeBlockHost();
    addTearDown(host.dispose);
    final block = BothBlocks(host, client: local);
    addTearDown(block.dispose);
    final before = running.calls.length;

    expect(await block.forgetProject('a', 'demo'), isNull, reason: 'the planner lists its projects itself');
    expect(running.calls, hasLength(before), reason: 'no call of the planner');
  });

  // Harm: after the window lets its way to the planner go, as when the planner restarted, planning stays out of reach
  // until the window is restarted.
  test('after the window lets the way go, the planner is reached anew on a new way', () async {
    final first = await planner();
    here.serve(first);
    final local = client(follow: const Duration(milliseconds: 20));
    await local.reach();
    final before = local.providers.single.tracker;
    final second = await planner();

    here.drop();
    here.serve(second);
    await until(local, () => local.providers.isNotEmpty && !identical(local.providers.single.tracker, before));
    await local.providers.single.tracker.planningWorkflow('demo');

    expect(local.notReached, isNull);
    expect(second.calls.map((call) => call.$2), contains('/projects/demo/workflow'));
    expect(here.ways.first.done, completes, reason: 'the old way is let go');
  });

  // Harm: a guessed path is opened as the planner's log, or the one the planner names is not the one opened.
  test('the planner\'s log is the path its health answer names, and none where it names none', () async {
    var log = <String, Object?>{};
    final running = await OwnPlanner.start(
      (method, path, _) => path == '/health'
          ? (
              HttpStatus.ok,
              jsonEncode({'status': 'UP', 'version': '0.1.0', 'commit': null, 'poreloAnswers': true, ...log}),
            )
          : (HttpStatus.noContent, ''),
    );
    planners.add(running);
    here.serve(running);
    final local = client();
    await local.reach();
    await until(local, () => !local.about.contains('asking'));
    expect(local.log, isNull, reason: 'the planner names no log');

    log = {'log': '/run/p/planner.log'};
    await local.refresh();
    expect(local.log, '/run/p/planner.log');
  });

  // Harm: a planner that ended for good leaves planning out of reach until the window is restarted, or the window
  // starts one of its own in its place.
  test('where the planner found is gone, none is started, the place says where its service stands, and the next one '
      'is reached', () async {
    final first = await planner();
    here.serve(first);
    final second = await planner();
    final local = client(follow: const Duration(milliseconds: 20), shown: UserService.stopped);
    await local.reach();
    final before = local.providers.single.tracker;

    here.drop();
    await until(local, () => local.notReached == plannerServiceStopped);
    expect(local.providers, isEmpty);

    here.serve(second);
    await until(local, () => local.providers.isNotEmpty && !identical(local.providers.single.tracker, before));
    await local.providers.single.tracker.planningWorkflow('demo');

    expect(second.calls, isNotEmpty, reason: 'the planner that came was read');
  });

  // Harm: a block the window let go of runs commands on the computer.
  test('a planner let go of while it looks asks nothing of the service', () async {
    final local = client(shown: UserService.stopped);
    final looking = local.reach();
    clients.remove(local);
    local.dispose();
    await looking;
    expect(services.single.ran, isEmpty);
  });

  // Harm: a service that keeps leaving has the window ask it again in a loop that never rests.
  test('a connection the window ends at once is reached again after longer and longer waits', () async {
    here.serve(await planner());
    here.flapping = true;
    final local = client(follow: const Duration(minutes: 1));

    await local.reach();
    await Future<void>.delayed(const Duration(milliseconds: 600));

    expect(here.connects, lessThan(10), reason: 'each wait is longer than the one before');
    expect(here.connects, greaterThan(1), reason: 'the planner is asked for again');
  });

  // Harm: a machine that has no planner is connected to every follow for as long as the window runs, a load a remote
  // machine's tunnel pays for each time.
  test(
    'where no planner answers, the follow looks again after longer and longer waits up to the list\'s period',
    () async {
      final local = client(follow: const Duration(milliseconds: 20), listPeriod: const Duration(milliseconds: 320));

      await local.reach();
      await Future<void>.delayed(const Duration(milliseconds: 900));

      expect(here.connects, lessThan(15), reason: 'each look waits longer than the one before, not one per follow');
      expect(here.connects, greaterThan(2), reason: 'the planner is still looked for');
    },
  );

  // Harm: a way the window ends with an error is never noticed, so the board stays on a dead connection and the error
  // is thrown where nothing catches it.
  test('a connection whose end is an error counts as lost, and the planner is reached anew', () async {
    here.serve(await planner());
    final local = client(follow: const Duration(minutes: 1));
    await local.reach();

    here.ways.single.loseWith(StateError('the window failed'));
    await until(local, () => here.ways.length == 2);

    expect(local.notReached, isNull, reason: 'the new way reached the planner');
  });

  // Harm: a window that refuses for good is asked again every few seconds for as long as it runs, and the person sees
  // nothing of it.
  for (final (what, refusal) in <(String, Object)>[
    ('refused', const BlockConnectRefused(BlockConnectFailure.refused, 'refused', 'This computer does not let it.')),
    ('not proven', const BlockConnectRefused(BlockConnectFailure.notProven, 'notProven', 'Not the planner\'s.')),
    ('wrongly used', const BlockConnectRefused(BlockConnectFailure.wrongUse, 'wrongUse', 'The service is wrong.')),
    ('not offered', const BlockRefusal('NotOffered', 'This window cannot connect.', notOffered: true)),
  ]) {
    test('a connect $what after a planner was found is said and asked for no more', () async {
      here.serve(await planner());
      final local = client(follow: const Duration(milliseconds: 20));
      await local.reach();

      here.refusing = refusal;
      here.drop();
      await until(local, () => local.notReachedDetails?.contains((refusal as BlockRefusal).words) ?? false);
      final connects = here.connects;
      await Future<void>.delayed(const Duration(milliseconds: 300));

      expect(here.connects, connects, reason: 'a refusal for good is not asked again by the follow');
      expect(local.providers, isEmpty);
    });
  }

  // Harm: the quiet follow hides a refusal that replaced a planner that was only absent, and the place keeps saying
  // the service is stopped.
  test('a refusal that follows an absent planner is said, not hidden by the quiet look', () async {
    final local = client(shown: UserService.stopped, follow: const Duration(milliseconds: 20));
    await local.reach();
    expect(local.notReached, plannerServiceStopped);

    here.refusing = const BlockConnectRefused(BlockConnectFailure.notProven, 'notProven', 'Not the planner\'s.');
    await until(local, () => local.notReachedDetails?.contains('Not the planner\'s.') ?? false);
  });

  // Harm: the person is told about a computer this window never names, or the same words twice over.
  test('a computer out of reach is said once, by its own name', () async {
    here.refusing = const BlockConnectRefused(BlockConnectFailure.unreachable, 'unreachable', 'no route');
    final local = client(machine: 'Build box');

    await local.reach();

    expect(local.notReached, 'The planner on Build box cannot be reached.');
    expect(local.notReachedDetails, 'Build box cannot be reached: no route');
  });

  test('another failure is said by the machine\'s name too', () async {
    here.refusing = const BlockRefusal('Failed', 'it broke');
    final local = client(machine: 'Build box');

    await local.reach();

    expect(local.notReachedDetails, 'the planner on Build box cannot be reached: it broke');
  });

  // Harm: a level that cannot be told for a reason that is no Exception escapes where nothing catches it.
  test('a level the planner could not be told for any failure is said, never thrown', () async {
    here.serve(await planner());
    final choice = ValueNotifier(BlockLogLevel.debug);
    final local = client(tell: (_) async => throw StateError('no way'), logLevel: choice);

    await local.reach();
    for (var wait = 0; wait < 200 && !logged.any((words) => words.contains('no way')); wait++) {
      await Future<void>.delayed(const Duration(milliseconds: 25));
    }
    expect(logged.any((words) => words.contains('no way')), isTrue, reason: 'the failure is in the window\'s log');
    final answer = await local.level(BlockLogLevel.info);

    expect(answer.whyNot, contains('no way'), reason: 'the choice is answered with the failure');
  });

  // Harm: the planning screen's waits on the planner follow other limits than this computer's Porelo sets.
  test('the planner found is read with this computer\'s factors', () async {
    here.serve(await planner());
    final local = client(limits: PlanningLimits(services: 2, retries: 3));
    await local.reach();
    final limits = (local.providers.single.tracker as PlanningLimited).limits;
    expect((limits.services, limits.retries), (2, 3));
  });
}

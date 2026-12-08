import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/planning.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_service.dart';
import 'package:porelo_planning/src/block/report_at_planner.dart';

import 'support/own_planner.dart';
import 'support/planned_orders.dart';

void main() {
  late Directory runtime;
  late PlannerPlace here;
  late List<String> logged;

  /// What the planner answers a removal of a project: removed, unless a test sets a refusal.
  late (int, String) deleted;
  final planners = <OwnPlanner>[];
  final clients = <LocalPlanner>[];
  final services = <UserService>[];

  setUp(() async {
    logged = [];
    deleted = (HttpStatus.noContent, '');
    here = PlannerPlace();
    runtime = await Directory.systemTemp.createTemp('planner-runtime-');
    // Closed to others, as /run/user is: the planner's package refuses a runtime directory others may write.
    await Process.run('chmod', ['700', runtime.path]);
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
    await runtime.delete(recursive: true);
    final changes = [for (final service in services) ...service.changes];
    services.clear();
    expect(changes, isEmpty, reason: 'no planner may be started');
  });

  /// A planner that answers an empty board.
  Future<OwnPlanner> planner() async {
    final made = await OwnPlanner.start((method, path, _) {
      if (method == 'PUT') return (HttpStatus.noContent, '');
      if (method == 'DELETE') return deleted;
      // The planner names where it keeps the project's items: a workflow without that is not one it serves.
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
    planners.add(made);
    return made;
  }

  LocalPlanner client({
    OpenPlanner? open,
    Duration follow = const Duration(seconds: 2),
    String shown = UserService.missing,
    PlanningLimits limits = PlanningLimits.ones,
  }) {
    final service = UserService(shown);
    services.add(service);
    final made = LocalPlanner(
      service: PlannerService(run: service.run, osRelease: () async => null),
      packagesChangedAt: () async => null,
      projects: () => ['demo'],
      repositories: (project) => PlannerProject('https://example.org/$project.git'),
      connect: here.connect,
      open: open,
      limits: () => limits,
      log: (_, words) => logged.add(words),
      wait: const Duration(seconds: 5),
      poll: const Duration(milliseconds: 20),
      follow: follow,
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

  // Harm: the window reads a board from somewhere other than the planner that runs, or before the planner knows where
  // the project's planning is kept.
  test('a running planner is reached through the window and told the repository before the board is read', () async {
    final running = await planner();
    here.serve(running);
    final local = client();

    await local.reach();

    expect(local.notReached, isNull);
    final provider = local.providers.single;
    expect(provider.connected, isTrue);
    expect(provider.projects, ['demo']);
    await provider.source.stories('demo');
    // The window asks the planner's build by itself once it found it, to compare it with the package installed: that
    // ask reads no board, and may come at any point.
    final project = running.calls.where((call) => call.$2 != '/health');
    expect(project.first, ('PUT', '/projects/demo', jsonEncode({'repository': 'https://example.org/demo.git'})));
    expect(running.hosts, everyElement('localhost'), reason: 'the planner takes the host localhost alone');
    expect(project.skip(1).map((call) => (call.$1, call.$2)), [
      ('GET', '/projects/demo/workflow'),
      ('GET', '/projects/demo/stories'),
    ]);
    expect(here.connects, 1, reason: 'one way to the planner, each call a socket of its own on it');
  });

  // Harm: a window without a planner shows an empty board as if planning had nothing, starts one of its own, or never
  // finds the planner once its service runs.
  test('where no planner runs and its service is not installed, nothing is started, the place says so, and a planner '
      'that comes is found', () async {
    final local = client(shown: UserService.missing, follow: const Duration(milliseconds: 50));

    await local.reach();

    expect(local.notReached, plannerNotInstalled);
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

      expect(local.notReached, contains('The socket is not the planner\'s.'));
      expect(local.serviceState, isNull);
      expect(local.providers, isEmpty);
    },
  );

  // Harm: an unexpected failure while connecting escapes unseen and leaves the place looking forever.
  test('a failure other than a refusal while looking is said in words, and no planner is started', () async {
    here.refusing = StateError('the way could not be taken');
    final local = client();

    await local.reach();

    expect(local.notReached, contains('the way could not be taken'));
  });

  // Harm: a planner installed or answering after the first try is never reached until the window is restarted.
  test('a failed reach is tried again, and finds a planner whose service runs since', () async {
    final started = await planner();
    final local = client(shown: UserService.missing);
    await local.reach();
    expect(local.notReached, plannerNotInstalled);

    here.serve(started);
    await local.reach();

    expect(local.notReached, isNull);
  });

  // Harm: a project the person removed is polled on, and opened again at the planner's next start.
  test('a project the window forgets is removed from the planner, and a save going on alone is said', () async {
    final running = await planner();
    here.serve(running);
    final local = client();
    await local.reach();

    expect(await local.forgetProject('demo'), isNull);
    expect(running.calls.where((call) => call.$1 == 'DELETE').map((call) => call.$2), ['/projects/demo']);

    deleted = (
      HttpStatus.serviceUnavailable,
      jsonEncode({
        'type': 'urn:porelo-planner:WorkRecordUnavailable',
        'title': 'WorkRecordUnavailable',
        'status': HttpStatus.serviceUnavailable,
        'detail': 'A save of demo did not end in time.',
        'parameters': {'project': 'demo'},
      }),
    );
    expect(
      await local.forgetProject('demo'),
      'The planner no longer plans demo; a save of its planning had not ended and goes on alone.',
    );
  });

  // Harm: the planning of a project another machine of the window still lists is removed from the planner.
  test('a project another watched machine still lists is kept at the planner, and removed once none does', () async {
    final running = await planner();
    here.serve(running);
    final local = client();
    await local.reach();
    BlockMachine carrier(String id, {bool watched = true}) => BlockMachine(
      id: id,
      name: id,
      kind: 'vm',
      isThisComputer: false,
      current: false,
      watched: watched,
      reached: true,
      reach: '',
      projects: const [BlockProject('demo')],
    );
    final host = FakeBlockHost()..machines.value = [carrier('a'), carrier('b')];
    addTearDown(host.dispose);
    final block = PlanningBlock(host, client: local);
    addTearDown(block.dispose);
    Iterable<String> removed() => running.calls.where((call) => call.$1 == 'DELETE').map((call) => call.$2);

    expect(await block.forgetProject('a', 'demo'), isNull);
    expect(removed(), isEmpty);
    host.machines.value = [carrier('a'), carrier('b', watched: false)];
    expect(await block.forgetProject('a', 'demo'), isNull);
    expect(removed(), ['/projects/demo']);
  });

  // Harm: a removal is taken for done where no planner heard it, and the planner opens the project again at its start.
  test(
    'where no planner is reached, forgetting a project says it is still kept, unless no planner is installed',
    () async {
      final idle = client(shown: UserService.stopped);
      await idle.reach();
      expect(
        await idle.forgetProject('demo'),
        'The planner was not reached, so it may still keep the planning of demo and open it again when it starts.',
      );

      final none = client(shown: UserService.missing);
      await none.reach();
      expect(await none.forgetProject('demo'), isNull);
    },
  );

  // Harm: after the window lets its way to the planner go, as when the planner restarted, planning stays out of reach
  // until the window is restarted.
  test('after the window lets the way go, the planner is reached anew on a new way', () async {
    final first = await planner();
    here.serve(first);
    final local = client(follow: const Duration(milliseconds: 20));
    await local.reach();
    final before = local.providers.single.source;
    final second = await planner();

    here.drop();
    here.serve(second);
    await until(local, () => local.providers.isNotEmpty && !identical(local.providers.single.source, before));
    await local.providers.single.source.stories('demo');

    expect(local.notReached, isNull);
    expect(second.calls.map((call) => call.$2), contains('/projects/demo/stories'));
    expect(here.ways.first.done, completes, reason: 'the old way is let go');
  });

  // Harm: a guessed path is opened as the planner's log, or the one the planner names is not the one opened.
  test('the planner\'s log is the path its health answer names, and none where it names none', () async {
    var log = <String, Object?>{};
    final running = await OwnPlanner.start(
      (method, path, _) => path == '/health'
          ? (HttpStatus.ok, jsonEncode({'status': 'UP', 'version': '0.1.0', 'commit': null, ...log}))
          : (HttpStatus.noContent, ''),
    );
    planners.add(running);
    here.serve(running);
    final local = client();
    await local.reach();
    await until(local, () => !local.about.contains('asking'));
    expect(local.log, isNull, reason: 'the planner names no log');

    log = {'log': '${runtime.path}/planner.log'};
    await local.refresh();
    expect(local.log, '${runtime.path}/planner.log');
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
    final before = local.providers.single.source;

    here.drop();
    await until(local, () => local.notReached == plannerServiceStopped);
    expect(local.providers, isEmpty);

    here.serve(second);
    await until(local, () => local.providers.isNotEmpty && !identical(local.providers.single.source, before));
    await local.providers.single.source.stories('demo');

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

  // Harm: the planning screen's waits on the planner follow other limits than this computer's Porelo sets.
  test('the planner found is read with this computer\'s factors', () async {
    here.serve(await planner());
    final local = client(limits: PlanningLimits(services: 2, retries: 3));
    await local.reach();
    final limits = (local.providers.single.source as PlanningLimited).limits;
    expect((limits.services, limits.retries), (2, 3));
  });

  // Harm: a refused start sent through the screen's own run is reported twice, or as the screen's, not the window's.
  test('a refused start is never reported through the screen\'s run', () async {
    await expectLater(
      client().taskEvent(
        'demo',
        'porelo',
        PlanningTaskEvent.refused,
        offer: 'o-1',
        container: '',
        machine: 'laptop',
        refusal: const PlanningStartRefusal(name: 'UnknownForge'),
      ),
      throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'TaskEventConflict')),
    );
  });

  // Harm: a run's own acknowledgements stay open, or a report the planner took is sent it once more, since the block
  // does not learn what became of a report sent through the planner's source.
  test('a report sent through the planner\'s source is told asked and, once the planner took it, answered', () async {
    var events = (HttpStatus.serviceUnavailable, jsonEncode({'title': 'StoreUnavailable', 'detail': 'not now'}));
    final running = await OwnPlanner.start((method, path, _) => method == 'POST' ? events : (HttpStatus.noContent, ''));
    planners.add(running);
    here.serve(running);
    final local = client();
    await local.reach();
    final source = local.providers.single.source;
    expect(source, isA<TellsTaskReports>());
    Future<TaskEventResolution> send() => source.taskEvent(
      'demo',
      'porelo',
      PlanningTaskEvent.started,
      offer: 'o-1',
      container: 'porelo-demo-main',
      machine: 'laptop',
    );

    final refused = ReportAtPlanner('o-1');
    await expectLater(refused.watch(send), throwsA(isA<PlanningRefusal>()));
    expect((refused.asked, refused.answered), (true, false));

    events = (HttpStatus.ok, jsonEncode(answerOf(const [])));
    final taken = ReportAtPlanner('o-1');
    final other = ReportAtPlanner('o-2');
    await taken.watch(send);
    await other.watch(send);
    expect((taken.asked, taken.answered), (true, true));
    expect((other.asked, other.answered), (false, false), reason: 'another offer\'s report is not its own');
  });
}

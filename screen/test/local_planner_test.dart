import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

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
  late List<String> logged;

  /// What the planner answers a removal of a project: removed, unless a test sets a refusal.
  late (int, String) deleted;
  final planners = <OwnPlanner>[];
  final clients = <LocalPlanner>[];
  final services = <UserService>[];

  setUp(() async {
    logged = [];
    deleted = (HttpStatus.noContent, '');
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
    String? Function()? runtimeDirectory,
    OpenPlanner? open,
    Duration follow = const Duration(seconds: 2),
    String shown = UserService.missing,
    PlanningLimits limits = PlanningLimits.ones,
    Future<List<({int owner, int mode})>?> Function(List<String> paths)? addressStat,
  }) {
    final service = UserService(shown);
    services.add(service);
    final made = LocalPlanner(
      service: PlannerService(run: service.run, osRelease: () async => null),
      packagesChangedAt: () async => null,
      projects: () => ['demo'],
      repositories: (project) => PlannerProject('https://example.org/$project.git'),
      runtimeDirectory: runtimeDirectory == null ? runtime.path : runtimeDirectory(),
      open: open,
      limits: () => limits,
      log: (_, words) => logged.add(words),
      wait: const Duration(seconds: 5),
      poll: const Duration(milliseconds: 20),
      follow: follow,
      addressStat: addressStat,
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
  test('a running planner is found by its address file and told the repository before the board is read', () async {
    final running = await planner();
    await running.announce(runtime.path);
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
    expect(running.requests.map((call) => call.$3), everyElement(isNull), reason: 'the token is never sent');
    expect(project.skip(1).map((call) => (call.$1, call.$2)), [
      ('GET', '/projects/demo/workflow'),
      ('GET', '/projects/demo/stories'),
    ]);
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
    await running.announce(runtime.path);
    await until(local, () => local.providers.isNotEmpty);

    expect(local.notReached, isNull);
    expect(local.providers.single.connected, isTrue);
  });

  // Harm: the window trusts a token others could read, or starts a second planner beside one that runs and then
  // loses the refusal's words to a timeout.
  test('an address file other accounts may read is refused in words, and no planner is started', () async {
    final running = await planner();
    await running.announce(runtime.path, mode: 420);
    final local = client();

    await local.reach();

    expect(local.notReached, contains('other accounts'));
    expect(local.providers, isEmpty);
    expect(running.calls, isEmpty);
  });

  // Harm: an address file the planner did not write has the window start a second planner, and its words are lost.
  test('an address file that is not the planner\'s is refused in words, and no planner is started', () async {
    final directory = await Directory('${runtime.path}/porelo-planner').create();
    await Process.run('chmod', ['700', directory.path]);
    final file = File('${directory.path}/planner.json');
    await file.writeAsString('not the planner\'s address');
    await Process.run('chmod', ['600', file.path]);
    final local = client();

    await local.reach();

    expect(local.notReached, contains('not JSON'));
  });

  // Harm: the place says the planner cannot be reached and offers a start, with lingering, for a unit that runs.
  test('a look that is refused takes back the offer of the state read before', () async {
    final local = client(shown: UserService.stopped);
    await local.reach();
    expect(local.serviceState, isA<PlannerServiceStopped>());

    final directory = await Directory('${runtime.path}/porelo-planner').create();
    await Process.run('chmod', ['700', directory.path]);
    final file = File('${directory.path}/planner.json');
    await file.writeAsString('not the planner\'s address');
    await Process.run('chmod', ['600', file.path]);
    await local.reach();

    expect(local.notReached, contains('not JSON'));
    expect(local.serviceState, isNull);
  });

  // Harm: a planner is started into a runtime directory relative to wherever the window was started, which the read
  // refuses, so the started planner is never found and the refusal is lost to a timeout.
  test('a relative runtime directory is refused in words, and no planner is started', () async {
    final local = client(runtimeDirectory: () => 'relative/run');

    await local.reach();

    expect(local.notReached, contains('relative/run'));
  });

  // Harm: an unexpected failure while reading the address escapes unseen and leaves the place looking forever.
  test('a failure other than a refusal while looking is said in words, and no planner is started', () async {
    final local = client(
      open: (_, {required runtimeDirectory}) async => throw StateError('the address could not be taken'),
    );

    await local.reach();

    expect(local.notReached, contains('the address could not be taken'));
  });

  // Harm: a planner installed or answering after the first try is never reached until the window is restarted.
  test('a failed reach is tried again, and finds a planner whose service runs since', () async {
    final started = await planner();
    final local = client(shown: UserService.missing);
    await local.reach();
    expect(local.notReached, plannerNotInstalled);

    await started.announce(runtime.path);
    await local.reach();

    expect(local.notReached, isNull);
  });

  // Harm: a project the person removed is polled on, and opened again at the planner's next start.
  test('a project the window forgets is removed from the planner, and a save going on alone is said', () async {
    final running = await planner();
    await running.announce(runtime.path);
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
    await running.announce(runtime.path);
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

  // Harm: after the planner restarts on another port, planning stays out of reach until the window is restarted; also
  // when the follow took the ended one's file away before the new one wrote its own.
  for (final (named, gap) in [
    ('at once', Duration.zero),
    ('after its file was taken away', const Duration(milliseconds: 200)),
  ]) {
    test('after the planner restarts on another port $named, the window follows it there', () async {
      final first = await planner();
      await first.announce(runtime.path);
      final local = client(follow: const Duration(milliseconds: 20));
      await local.reach();
      final before = local.providers.single.source;
      await first.server.close(force: true);
      await Future<void>.delayed(gap);
      final second = await planner();
      await second.announce(runtime.path, token: 'token-after-the-restart');

      // A follow between the two may take the first one's file away, which leaves no planner for a moment.
      await until(local, () => local.providers.isNotEmpty && !identical(local.providers.single.source, before));
      await local.providers.single.source.stories('demo');

      expect(local.notReached, isNull);
      expect(second.calls, hasLength(second.requests.length), reason: 'each signed under the new token');
      expect(second.calls.map((call) => call.$2), contains('/projects/demo/stories'));
    });
  }

  // Harm: a guessed path is opened as the planner's log, or the one the planner names is not the one opened.
  test('the planner\'s log is the path its address file names, and none where it names none', () async {
    final running = await planner();
    await running.announce(runtime.path);
    final local = client(follow: const Duration(milliseconds: 20));
    await local.reach();
    expect(local.log, isNull, reason: 'the planner names no log yet');

    await running.announce(runtime.path, log: '${runtime.path}/planner.log');
    await until(local, () => local.log != null);
    expect(local.log, '${runtime.path}/planner.log');
  });

  // Harm: a planner that ended for good leaves planning out of reach until the window is restarted, or the window
  // starts one of its own in its place.
  test('where the planner found is gone, none is started, the place says where its service stands, and the next one '
      'is reached', () async {
    final first = await planner();
    await first.announce(runtime.path);
    final second = await planner();
    final local = client(follow: const Duration(milliseconds: 20), shown: UserService.stopped);
    await local.reach();
    final before = local.providers.single.source;
    await first.server.close(force: true);
    await File('${runtime.path}/porelo-planner/planner.json').delete();

    await until(local, () => local.notReached == plannerServiceStopped);
    expect(local.providers, isEmpty);

    await second.announce(runtime.path, token: 'token-of-the-new-one');
    await until(local, () => local.providers.isNotEmpty && !identical(local.providers.single.source, before));
    await local.providers.single.source.stories('demo');

    expect(second.calls, isNotEmpty, reason: 'the planner that came was read');
    expect(second.calls, hasLength(second.requests.length), reason: 'each signed under its token');
  });

  /// A process id that names no process here: past the kernel's largest.
  const noProcess = 4194304 + 1;

  // Harm: an address file left by a planner that ended keeps planning out of reach, with only a reload that fails.
  for (final (named, withPid) in [('by a process that is gone', true), ('by a port nothing listens on', false)]) {
    test('an address file of a planner gone, told $named, is taken away, none is started, and the place says '
        'where its service stands', () async {
      final ended = await planner();
      await ended.announce(runtime.path, pid: withPid ? noProcess : null);
      await ended.server.close(force: true);
      final local = client(shown: UserService.stopped);

      await local.reach();

      expect(File('${runtime.path}/porelo-planner/planner.json').existsSync(), isFalse);
      expect(local.notReached, plannerServiceStopped);
      expect(local.providers, isEmpty);
    });
  }

  // Harm: a planner that ends while the window probes its port resets the connection after it was made, and that
  // error escapes the probe as one nobody handles.
  test('a port that resets each connection it takes is not taken for gone, and its reset escapes nowhere', () async {
    final resetting = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(resetting.close);
    resetting.listen((socket) {
      // SO_LINGER on, for no time: the close is sent as a reset.
      socket.setRawOption(
        RawSocketOption(RawSocketOption.levelSocket, 13, Uint8List.fromList([1, 0, 0, 0, 0, 0, 0, 0])),
      );
      socket.destroy();
    });
    final directory = await Directory('${runtime.path}/porelo-planner').create(recursive: true);
    await Process.run('chmod', ['700', directory.path]);
    final file = File('${directory.path}/planner.json');
    await file.writeAsString(jsonEncode({'port': resetting.port, 'token': 'token-of-the-test'}));
    await Process.run('chmod', ['600', file.path]);
    final local = client(follow: const Duration(milliseconds: 20));

    await local.reach();
    await Future<void>.delayed(const Duration(milliseconds: 300));

    expect(file.existsSync(), isTrue, reason: 'a port that took the connection is no proof the planner is gone');
  });

  // Harm: a planner that answers is taken for gone, and a second one is started beside it.
  test('an address file whose process runs is kept, and no planner is started', () async {
    final running = await planner();
    await running.announce(runtime.path, pid: pid);
    final local = client();

    await local.reach();

    expect(local.notReached, isNull);
    expect(File('${runtime.path}/porelo-planner/planner.json').existsSync(), isTrue);
  });

  // Harm: an address file another account could have written or read, here one open to others, is trusted, or taken
  // away as a gone planner's, before its owner and mode are checked.
  test('an address file open to others is neither read nor taken away, though it names a gone planner', () async {
    final gone = await planner();
    await gone.announce(runtime.path, mode: 420, pid: 999999999);
    await gone.server.close(force: true);
    final local = client();

    await local.reach();

    expect(File('${runtime.path}/porelo-planner/planner.json').existsSync(), isTrue, reason: 'not taken away');
    expect(local.providers, isEmpty, reason: 'not trusted');
  });

  /// What stat(1) says of [paths], with the owner of the last one, the address file, made [owner] more than this
  /// account's: another account's file where a test cannot make one.
  Future<List<({int owner, int mode})>?> Function(List<String>) statOwnedByAnother(int owner) => (paths) async {
    final result = await Process.run('/usr/bin/stat', ['--format=%u %f', '--', ...paths], environment: {'LC_ALL': 'C'});
    final entries = [
      for (final line in (result.stdout as String).trim().split('\n'))
        (owner: int.parse(line.split(' ')[0]), mode: int.parse(line.split(' ')[1], radix: 16)),
    ];
    entries.last = (owner: entries.last.owner + owner, mode: entries.last.mode);
    return entries;
  };

  // Harm: an address file of another account, which names a gone planner, is trusted or taken away by the block.
  test('an address file of another account is neither read nor taken away', () async {
    final gone = await planner();
    await gone.announce(runtime.path, pid: 999999999);
    await gone.server.close(force: true);
    final local = client(addressStat: statOwnedByAnother(1));

    await local.reach();

    expect(File('${runtime.path}/porelo-planner/planner.json').existsSync(), isTrue, reason: 'not taken away');
    expect(local.providers, isEmpty, reason: 'not trusted');
    expect(local.notReached, allOf(contains('planner.json'), contains('belongs to another account')));
  });

  // Harm: a symbolic link in the planner's place, which names a gone planner, is trusted or taken away by the block.
  test('an address file that is a symbolic link is neither read nor taken away', () async {
    final gone = await planner();
    await gone.announce(runtime.path, pid: 999999999);
    await gone.server.close(force: true);
    final file = File('${runtime.path}/porelo-planner/planner.json');
    await file.rename('${runtime.path}/porelo-planner/real.json');
    await Link(file.path).create('${runtime.path}/porelo-planner/real.json');
    final local = client();

    await local.reach();
    final said = local.notReached;
    await local.reach();

    expect(said, contains('is not a file'), reason: 'refused in words');
    expect(local.notReached, said, reason: 'the same words, not another refusal');
    expect(
      logged.where((words) => words.contains('planner.json')),
      isEmpty,
      reason: 'no warning repeats: with no planner held the block logs none, and says it in the place',
    );
    expect(FileSystemEntity.isLinkSync(file.path), isTrue, reason: 'the link stays');
    expect(File('${runtime.path}/porelo-planner/real.json').existsSync(), isTrue);
    expect(local.providers, isEmpty, reason: 'not trusted');
  });

  // Harm: an address file that turns untrustworthy while a planner is held breaks every follow with an error nobody
  // catches, or floods the log, or is taken away.
  test('an address file that opens to others under a held planner is said once and kept', () async {
    final running = await planner();
    await running.announce(runtime.path);
    final local = client(follow: const Duration(milliseconds: 20));
    await local.reach();
    final file = File('${runtime.path}/porelo-planner/planner.json');

    await Process.run('chmod', ['644', file.path]);
    await Future<void>.delayed(const Duration(milliseconds: 300));

    expect(logged.where((words) => words.contains('does not trust')), hasLength(1));
    expect(file.existsSync(), isTrue);
    expect(local.providers, isNotEmpty, reason: 'the planner held stays');
  });

  // Harm: a planner that dies while the window runs leaves its file, and the board stays dead behind it; or the window
  // starts one of its own in its place.
  test('a planner found that dies while the window runs has its file taken away at the next follow, and none is '
      'started in its place', () async {
    final first = await planner();
    await first.announce(runtime.path);
    final local = client(follow: const Duration(milliseconds: 20), shown: UserService.stopped);
    await local.reach();

    await first.server.close(force: true);
    await until(local, () => local.notReached == plannerServiceStopped);

    expect(local.providers, isEmpty);
    expect(File('${runtime.path}/porelo-planner/planner.json').existsSync(), isFalse);
  });

  // Harm: a listener that took the port of a planner gone is sent the person's work and its answers are shown as the
  // planner's.
  test(
    'a planner that does not prove the token is signed and sent nothing, and its project list is not read',
    () async {
      final stranger = await planner();
      stranger.signing.stranger = true;
      await stranger.announce(runtime.path);
      final local = client();
      await local.reach();
      final source = local.providers.single.source;

      for (final ask in <Future<Object?> Function()>[
        () => source.stories('demo'),
        () => source.taskEvent(
          'demo',
          'porelo',
          PlanningTaskEvent.started,
          offer: 'o-1',
          container: 'porelo-demo',
          machine: 'laptop',
        ),
      ]) {
        await expectLater(ask(), throwsA(isA<PlannerNotProven>()));
      }
      await until(local, () => local.about != 'planner: asking…');
      final level = await local.level(BlockLogLevel.debug);
      final forgotten = await local.forgetProject('demo');

      expect(stranger.signing.proofs, greaterThan(0), reason: 'it was asked to prove the token');
      expect(stranger.requests, isEmpty, reason: 'nothing but the proof reached it');
      expect(local.about, 'planner: not reached');
      expect(level.taken, isNull);
      expect(level.whyNot, isNotNull);
      expect(forgotten, contains('did not let go of demo'));
      expect(logged.join('\n'), allOf(contains('not trusted'), isNot(contains('token-of-the-test'))));
    },
  );

  // Harm: a window that names no runtime directory, as a test's, reaches the account's real planner.
  for (final none in [null, ' ']) {
    test('where the runtime directory is ${none == null ? 'none' : 'blank'} no address is read', () async {
      final local = client(
        runtimeDirectory: () => none,
        shown: UserService.stopped,
        open: (_, {required runtimeDirectory}) async => fail('$runtimeDirectory was read'),
      );
      await local.reach();
      expect(local.notReached, contains('names no runtime directory'));
      expect(local.serviceState, isNull, reason: 'nothing is offered to start that could never be reached');
      expect(local.providers, isEmpty);
    });
  }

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
    await (await planner()).announce(runtime.path);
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
    await running.announce(runtime.path);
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

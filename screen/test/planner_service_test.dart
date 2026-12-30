import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_planning/src/block/planner_service.dart';

/// A stand-in for this computer's commands: answers each by [answer], records every one it was asked to run.
class _Commands {
  _Commands(this.answer);

  final BlockRun Function(String program, List<String> arguments) answer;
  final ran = <String>[];

  Future<BlockRun> call(List<String> argv) async {
    ran.add(argv.join(' '));
    return answer(argv.first, argv.sublist(1));
  }
}

BlockRun _ok([String out = '']) => BlockRun(0, out, '');

void main() {
  group('the service is read', () {
    // Harm: a state taken for another starts or offers what the person did not ask for, or hides why planning is away.
    for (final (shown, expected) in <(String, Matcher)>[
      ('LoadState=not-found\nActiveState=inactive\nUnitFileState=\nMainPID=0\n', isA<PlannerServiceMissing>()),
      (
        'LoadState=loaded\nActiveState=inactive\nUnitFileState=disabled\nMainPID=0\n',
        isA<PlannerServiceStopped>().having((state) => state.failed, 'failed', false),
      ),
      (
        'LoadState=loaded\nActiveState=failed\nUnitFileState=enabled\nMainPID=0\n',
        isA<PlannerServiceStopped>().having((state) => state.failed, 'failed', true),
      ),
      (
        'LoadState=loaded\nActiveState=active\nUnitFileState=enabled\nMainPID=4242\n',
        isA<PlannerServiceRunning>().having((state) => state.mainPid, 'mainPid', 4242),
      ),
      (
        'LoadState=loaded\nActiveState=active\nUnitFileState=enabled\nMainPID=0\n',
        isA<PlannerServiceRunning>().having((state) => state.mainPid, 'mainPid', isNull),
      ),
      (
        'LoadState=loaded\nActiveState=activating\nUnitFileState=enabled\n',
        isA<PlannerServiceUnclear>().having((state) => state.words, 'words', contains('activating')),
      ),
      (
        'LoadState=masked\nActiveState=inactive\nUnitFileState=masked\n',
        isA<PlannerServiceUnclear>().having((state) => state.words, 'words', contains('masked')),
      ),
      ('', isA<PlannerServiceUnclear>()),
    ]) {
      test('as systemctl shows ${shown.split('\n').take(2).join(', ')}', () async {
        final commands = _Commands((_, _) => _ok(shown));
        expect(await PlannerService(run: commands.call).read(), expected);
        expect(commands.ran, [
          'systemctl --user show porelo-planner -p LoadState,UnitFileState,ActiveState,MainPID,ExecMainStatus',
        ]);
      });
    }

    test('a refused systemctl is said in its words, never taken for a state', () async {
      final service = PlannerService(
        run: _Commands((_, _) => BlockRun(1, '', 'Failed to connect to bus: No medium found')).call,
      );
      expect(
        await service.read(),
        isA<PlannerServiceUnclear>().having((state) => state.words, 'words', contains('No medium found')),
      );
    });

    test('a systemctl that cannot be run is said in its words', () async {
      final service = PlannerService(
        run: _Commands((program, arguments) => throw const BlockRefusal('NotRun', 'No such file')).call,
      );
      expect(
        await service.read(),
        isA<PlannerServiceUnclear>().having((state) => state.words, 'words', contains('No such file')),
      );
    });
  });

  group('the service is started', () {
    // Harm: a service started without the account lingering stops at sign-out; a refusal hidden leaves the person
    // waiting for a planner that never comes.
    test('the account lingers first, then the unit is enabled and started', () async {
      final commands = _Commands((_, arguments) => _ok(arguments.contains('Linger') ? 'Linger=no\n' : ''));
      expect(await PlannerService(run: commands.call, user: 'person').start(), isNull);
      expect(commands.ran, [
        'loginctl show-user person -p Linger',
        'loginctl enable-linger person',
        'systemctl --user enable --now porelo-planner',
      ]);
    });

    // Harm: in WSL the service never starts, since loginctl finds no login session there to take the account from.
    test('where no login session names the account, it is read and given along', () async {
      final commands = _Commands(
        (program, arguments) => switch ((program, arguments)) {
          ('id', _) => _ok('person\n'),
          ('loginctl', ['enable-linger']) => BlockRun(1, '', 'Could not get session properties: No such file'),
          ('loginctl', ['show-user', ...]) => _ok('Linger=no\n'),
          _ => _ok(),
        },
      );
      expect(await PlannerService(run: commands.call).start(), isNull);
      expect(commands.ran.last, 'systemctl --user enable --now porelo-planner');
    });

    test('a refused linger starts nothing and says why', () async {
      final commands = _Commands(
        (program, arguments) => switch (arguments.first) {
          'enable-linger' => BlockRun(1, '', 'Access denied'),
          _ => _ok('Linger=no\n'),
        },
      );
      final refused = await PlannerService(run: commands.call, user: 'person').start();
      expect(refused, allOf(contains('loginctl enable-linger'), contains('Access denied')));
      expect(commands.ran.where((line) => line.startsWith('systemctl')), isEmpty);
    });

    test('a refused start takes back the linger it turned on', () async {
      final commands = _Commands(
        (program, arguments) => switch ((program, arguments.first)) {
          ('systemctl', _) => BlockRun(1, '', 'Unit porelo-planner.service has a bad setting.'),
          (_, 'show-user') => _ok('Linger=no\n'),
          _ => _ok(),
        },
      );
      final refused = await PlannerService(run: commands.call, user: 'person').start();
      expect(refused, contains('bad setting'));
      expect(refused, isNot(contains('now lingers')));
      expect(commands.ran.last, 'loginctl disable-linger person');
    });

    test('a refused start leaves a linger that was on before', () async {
      final commands = _Commands(
        (program, arguments) => switch ((program, arguments.first)) {
          ('systemctl', _) => BlockRun(1, '', 'refused'),
          (_, 'show-user') => _ok('Linger=yes\n'),
          _ => _ok(),
        },
      );
      await PlannerService(run: commands.call, user: 'person').start();
      expect(commands.ran, isNot(contains('loginctl disable-linger person')));
    });

    test('a refused start says that the account lingers where the linger cannot be taken back', () async {
      final commands = _Commands(
        (program, arguments) => switch ((program, arguments.first)) {
          ('systemctl', _) => BlockRun(1, '', 'refused'),
          (_, 'show-user') => BlockRun(1, '', 'no such user'),
          _ => _ok(),
        },
      );
      final refused = await PlannerService(run: commands.call, user: 'person').start();
      expect(refused, contains('loginctl disable-linger person'));
    });

    test('a restart is one systemctl restart, its refusal said', () async {
      final commands = _Commands((_, _) => BlockRun(5, '', 'Unit not loaded'));
      expect(await PlannerService(run: commands.call).restart(), contains('Unit not loaded'));
      expect(commands.ran, ['systemctl --user restart porelo-planner']);
    });
  });

  group('the installed version', () {
    // Harm: a restart offered on a version that is not installed, or on a guess, restarts the planner for nothing.
    test('is dpkg\'s where it holds the package installed, its revision dropped', () async {
      final commands = _Commands((program, _) => _ok(program == 'dpkg-query' ? 'ii 0.4.0~snapshot.212-1' : ''));
      expect(await PlannerService(run: commands.call).installedVersion(), '0.4.0~snapshot.212');
    });

    test('is read from dpkg\'s answer as it prints it, its status padded to three characters', () async {
      // As dpkg-query on Ubuntu 26.04 prints `${db:Status-Abbrev} ${Version}`: "ii " and then the space between.
      final commands = _Commands((program, _) => _ok(program == 'dpkg-query' ? 'ii  0.5.1~snapshot.579' : ''));
      expect(await PlannerService(run: commands.call).installedVersion(), '0.5.1~snapshot.579');
    });

    test('is none where dpkg holds the package removed with its configuration kept', () async {
      final commands = _Commands((program, _) => _ok(program == 'dpkg-query' ? 'rc 0.4.0' : ''));
      expect(await PlannerService(run: commands.call).installedVersion(), isNull);
    });

    test('is rpm\'s where dpkg does not know the package', () async {
      final commands = _Commands(
        (program, _) => program == 'dpkg-query' ? BlockRun(1, '', 'no packages found') : _ok('0.4.1\n'),
      );
      expect(await PlannerService(run: commands.call).installedVersion(), '0.4.1');
    });

    test('is rpm\'s snapshot version as its package names it, the release apart', () async {
      // As the planner's rpm porelo-planner-0.1.0~snapshot.0-1 answers: %{VERSION} 0.1.0~snapshot.0, %{RELEASE} 1.
      final commands = _Commands(
        (program, arguments) => program == 'dpkg-query'
            ? BlockRun(1, '', 'no packages found')
            : _ok(arguments.contains('%{VERSION}\n') ? '0.1.0~snapshot.0\n' : ''),
      );
      expect(await PlannerService(run: commands.call).installedVersion(), '0.1.0~snapshot.0');
    });

    test('is none where neither names one of the planner\'s form', () async {
      final commands = _Commands(
        (program, _) => program == 'dpkg-query' ? BlockRun(1, '', '') : _ok('package is not installed'),
      );
      expect(await PlannerService(run: commands.call).installedVersion(), isNull);
    });

    test('orders a snapshot before its release, and compares nothing of another form', () {
      expect(plannerVersionOlder('0.4.0~snapshot.9', '0.4.0~snapshot.10'), isTrue);
      expect(plannerVersionOlder('0.4.0~snapshot.212', '0.4.0'), isTrue);
      expect(plannerVersionOlder('0.4.0', '0.4.0~snapshot.212'), isFalse);
      expect(plannerVersionOlder('0.3.9', '0.4.0'), isTrue);
      expect(plannerVersionOlder('0.4.0', '0.4.0'), isFalse);
      expect(plannerVersionOlder('0.5.0', '0.4.0'), isFalse);
      expect(plannerVersionOlder('dev', '0.4.0'), isNull);
    });
  });

  group('the install line', () {
    // Harm: a line for another distribution's package manager fails, or installs from somewhere else.
    test('is apt for Ubuntu and Debian', () {
      expect(plannerInstallLine('NAME="Ubuntu"\nID=ubuntu\nID_LIKE=debian\n'), 'sudo apt install porelo-planner');
      expect(plannerInstallLine('ID=debian\n'), 'sudo apt install porelo-planner');
      expect(plannerInstallLine('ID=linuxmint\nID_LIKE="ubuntu debian"\n'), 'sudo apt install porelo-planner');
    });

    test('is dnf for Fedora', () {
      expect(plannerInstallLine('NAME="Fedora Linux"\nID=fedora\n'), 'sudo dnf install porelo-planner');
    });

    test('is none for any other distribution, or where none is named', () {
      expect(plannerInstallLine('ID=arch\n'), isNull);
      expect(plannerInstallLine(null), isNull);
    });
  });

  group('on the machine its commands run on', () {
    // Harm: the person is offered this computer's package manager for another machine's missing service.
    test('the install line is that of the distribution the commands run on, read through them', () async {
      final commands = _Commands(
        (program, arguments) => program == 'cat' ? _ok('NAME="Fedora Linux"\nID=fedora\n') : _ok(),
      );

      expect(await PlannerService(run: commands.call).installLine(), 'sudo dnf install porelo-planner');
      expect(commands.ran, ['cat /etc/os-release'], reason: 'read on the machine, never from this computer\'s files');
    });

    // Harm: a distribution file this machine lacks hides the other place the distribution names itself in.
    test('the other place is read where the first one is not there', () async {
      final commands = _Commands(
        (program, arguments) =>
            arguments.contains('/usr/lib/os-release') ? _ok('ID=debian\n') : BlockRun(1, '', 'none'),
      );

      expect(await PlannerService(run: commands.call).installLine(), 'sudo apt install porelo-planner');
    });

    // Harm: the account asked about its lingering is this computer's user, so the other machine's account is never
    // asked, or one that does not exist there.
    test('the account lingering is asked of the user the commands run as', () async {
      final commands = _Commands(
        (program, arguments) => switch (program) {
          'id' => _ok('remote\n'),
          'loginctl' when arguments.contains('Linger') => _ok('Linger=yes\n'),
          _ => _ok(),
        },
      );

      expect(await PlannerService(run: commands.call).start(), isNull);
      expect(commands.ran, contains('loginctl show-user remote -p Linger'));
      expect(commands.ran, contains('id -un'), reason: 'the user is read on the machine');
    });
  });
}

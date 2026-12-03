import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/porelo_planning.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_build.dart';
import 'package:porelo_planning/src/block/planner_service.dart';

import 'support/own_planner.dart';

const _commit = '0123456789abcdef0123456789abcdef01234567';

void main() {
  late Directory runtime;
  late OwnPlanner planner;

  /// The status and body `/health` answers.
  late (int, String) answer;

  setUp(() async {
    answer = (200, jsonEncode({'status': 'UP'}));
    runtime = await Directory.systemTemp.createTemp('planner-build-');
    await Process.run('chmod', ['700', runtime.path]);
    planner = await OwnPlanner.start((_, path, _) => path == '/health' ? answer : (HttpStatus.notFound, '{}'));
    await planner.announce(runtime.path);
  });

  tearDown(() async {
    await planner.server.close(force: true);
    await runtime.delete(recursive: true);
  });

  Future<PlannerBuild?> ask() => askPlannerBuild(runtimeDirectory: runtime.path);

  // Harm: nothing in the window tells which planner build answers the planning, or About hands the planner's token to
  // whatever listens on the port its address file names.
  group('the planner\'s health names its build', () {
    test('its version and commit, asked as GET /health signed, the token never sent', () async {
      answer = (200, jsonEncode({'status': 'UP', 'version': '0.2.0~snapshot.41', 'commit': _commit}));

      expect(await ask(), const PlannerBuild(version: '0.2.0~snapshot.41', commit: _commit));
      expect(planner.requests.single, ('GET', '/health', null), reason: 'no Authorization header');
    });

    test('its version alone where its commit is no full commit', () async {
      answer = (200, jsonEncode({'status': 'UP', 'version': '0.2.0', 'commit': 'abc'}));

      expect(await ask(), const PlannerBuild(version: '0.2.0'));
    });

    test('its version alone where its build had no checkout', () async {
      answer = (200, jsonEncode({'status': 'UP', 'version': '0.2.0', 'commit': null}));

      expect(await ask(), const PlannerBuild(version: '0.2.0'));
    });
  });

  // Harm: an older planner, or one answering something else, reads as a planner not reached, or shows text it sent.
  group('a planner reached that names no build reads as one naming no version', () {
    for (final (what, body) in [
      ('an older answer, status alone', jsonEncode({'status': 'UP'})),
      ('a version of the wrong type', jsonEncode({'status': 'UP', 'version': 2, 'commit': _commit})),
      ('a version that is no version', jsonEncode({'status': 'UP', 'version': '0.2.0\n\u001b[2J', 'commit': null})),
      ('a version ending in a line break', jsonEncode({'status': 'UP', 'version': '0.2.0\n', 'commit': null})),
      ('a version of endless digits', jsonEncode({'status': 'UP', 'version': '0.2.${'9' * 40}', 'commit': null})),
      ('no JSON', 'UP'),
    ]) {
      test(what, () async {
        answer = (200, body);

        expect(await ask(), const PlannerBuild());
      });
    }

    test('an answer other than 200', () async {
      answer = (503, jsonEncode({'title': 'Service Unavailable'}));

      expect(await ask(), const PlannerBuild());
    });
  });

  // Harm: an answer without end is read whole into the window.
  test('an answer past 64 KiB names no version', () async {
    answer = (200, jsonEncode({'status': 'UP', 'version': '0.2.0', 'padding': 'x' * (64 * 1024)}));

    expect(await ask(), const PlannerBuild());
  });

  // Harm: a window with no planner's address reads as one whose planner names no version.
  test('no address file answers none', () async {
    await File('${runtime.path}/porelo-planner/planner.json').delete();

    expect(await ask(), isNull);
  });

  // Harm: a planner that is not there reads as one that names no version.
  test('no planner reached answers none', () async {
    await planner.server.close(force: true);

    expect(await ask(), isNull);
  });

  // Harm: a listener that cannot prove the planner's token is taken for the planner, and its words shown in About.
  test('a listener that cannot prove the token is no planner reached, and is never asked', () async {
    planner.signing.stranger = true;
    answer = (200, jsonEncode({'status': 'UP', 'version': '9.9.9', 'commit': _commit}));

    expect(await ask(), isNull);
    expect(planner.requests, isEmpty, reason: 'nothing is sent to a listener that failed the proof');
  });

  // Harm: About says a planner answers while the window has reached none, or names a build it never asked.
  group('the window\'s planner', () {
    final logged = <String>[];

    LocalPlanner local({required AskPlannerBuild askBuild}) {
      final made = LocalPlanner(
        projects: () => ['demo'],
        repositories: (project) => PlannerProject('https://example.org/$project.git'),
        runtimeDirectory: runtime.path,
        service: PlannerService(run: UserService(UserService.missing).run, osRelease: () async => null),
        packagesChangedAt: () async => null,
        log: (_, words) => logged.add(words),
        ask: askBuild,
      );
      addTearDown(made.dispose);
      return made;
    }

    test('answers none before it reached a planner, without asking', () async {
      final planner = local(askBuild: ({runtimeDirectory}) async => fail('no planner may be asked'));

      expect(await planner.build(), isNull);
    });

    // Harm: a fault in reading the planner's build reads as a planner not reached, and nothing says why.
    test('a failed ask answers none and says why in the window\'s log', () async {
      final planner = local(askBuild: ({runtimeDirectory}) async => throw StateError('a fault of the reader'));
      await planner.reach();

      expect(await planner.build(), isNull);
      expect(logged.join('\n'), contains('a fault of the reader'));
    });

    test('asks the planner it reached, under its own runtime directory', () async {
      final asked = <String?>[];
      final planner = local(
        askBuild: ({runtimeDirectory}) async {
          asked.add(runtimeDirectory);
          return const PlannerBuild(version: '0.2.0');
        },
      );
      await planner.reach();

      expect(await planner.build(), const PlannerBuild(version: '0.2.0'));
      // The window asks once more by itself, at the find, to compare the running build with the package installed.
      expect(asked, isNotEmpty);
      expect(asked.toSet(), {runtime.path});
    });
  });
}

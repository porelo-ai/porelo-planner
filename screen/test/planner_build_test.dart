import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_planning/src/planning.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_build.dart';
import 'package:porelo_planning/src/block/planner_service.dart';

import 'support/own_planner.dart';

const _commit = '0123456789abcdef0123456789abcdef01234567';

void main() {
  late OwnPlanner planner;

  /// The status and body `/health` answers.
  late (int, String) answer;

  setUp(() async {
    answer = (200, jsonEncode({'status': 'UP'}));
    planner = await OwnPlanner.start((_, path, _) => path == '/health' ? answer : (HttpStatus.notFound, '{}'));
  });

  tearDown(() async {
    await planner.server.close(force: true);
  });

  Future<PlannerBuild?> ask() => askPlannerBuild(open: planner.open);

  // Harm: nothing in the window tells which planner build answers the planning, or which log the planner keeps.
  group('the planner\'s health names its build', () {
    test('its version, commit and log, asked as GET /health', () async {
      answer = (
        200,
        jsonEncode({'status': 'UP', 'version': '0.2.0~snapshot.41', 'commit': _commit, 'log': '/run/p/planner.log'}),
      );

      expect(await ask(), const PlannerBuild(version: '0.2.0~snapshot.41', commit: _commit, log: '/run/p/planner.log'));
      expect(planner.calls.single, ('GET', '/health', ''));
    });

    test('no log where it names none, or one that is no absolute path or holds a control character', () async {
      for (final log in [null, 'planner.log', '/run/p/\u001b[2J.log']) {
        answer = (200, jsonEncode({'status': 'UP', 'version': '0.2.0', 'commit': null, 'log': ?log}));

        expect((await ask())?.log, isNull, reason: '$log');
      }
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

  // Harm: a window that cannot connect reads as one whose planner names no version.
  test('a connect the window refuses answers none', () async {
    expect(
      await askPlannerBuild(
        open: () async => throw const BlockConnectRefused(BlockConnectFailure.absent, 'absent', 'No planner.'),
      ),
      isNull,
    );
  });

  // Harm: a planner that is not there reads as one that names no version.
  test('no planner reached answers none', () async {
    await planner.server.close(force: true);

    expect(await ask(), isNull);
  });

  // Harm: About says a planner answers while the window has reached none, or names a build it never asked.
  group('the window\'s planner', () {
    final logged = <String>[];

    LocalPlanner local({required AskPlannerBuild askBuild}) {
      final made = LocalPlanner(
        projects: () => ['demo'],
        repositories: (project) => PlannerProject('https://example.org/$project.git'),
        connect: () async => PlannerWay(planner),
        service: PlannerService(run: UserService(UserService.missing).run, osRelease: () async => null),
        packagesChangedAt: () async => null,
        log: (_, words) => logged.add(words),
        ask: askBuild,
      );
      addTearDown(made.dispose);
      return made;
    }

    test('answers none before it reached a planner, without asking', () async {
      final planner = local(askBuild: () async => fail('no planner may be asked'));

      expect(await planner.build(), isNull);
    });

    // Harm: a fault in reading the planner's build reads as a planner not reached, and nothing says why.
    test('a failed ask answers none and says why in the window\'s log', () async {
      final planner = local(askBuild: () async => throw StateError('a fault of the reader'));
      await planner.reach();

      expect(await planner.build(), isNull);
      expect(logged.join('\n'), contains('a fault of the reader'));
    });

    test('asks the planner it reached', () async {
      var asked = 0;
      final planner = local(
        askBuild: () async {
          asked++;
          return const PlannerBuild(version: '0.2.0');
        },
      );
      await planner.reach();

      expect(await planner.build(), const PlannerBuild(version: '0.2.0'));
      // The window asks once more by itself, at the find, to compare the running build with the package installed.
      expect(asked, greaterThan(0));
    });
  });
}

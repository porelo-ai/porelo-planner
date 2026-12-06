import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_planning/src/planning.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_log_level.dart';
import 'package:porelo_planning/src/block/planner_service.dart';

import 'support/own_planner.dart';

/// The token the stand-in planner writes into its address file.
const _token = 'token-of-the-test';

void main() {
  late Directory runtime;
  late OwnPlanner planner;
  late List<String> logged;

  /// A level the planner keeps whatever it is told, and a status and body it answers instead, where set.
  String? keeps;
  (int, String)? answer;

  setUp(() async {
    logged = [];
    keeps = answer = null;
    runtime = await Directory.systemTemp.createTemp('planner-level-');
    await Process.run('chmod', ['700', runtime.path]);
    planner = await OwnPlanner.start((method, path, body) {
      if (path != '/log/level') return (HttpStatus.noContent, '');
      return answer ?? (HttpStatus.ok, jsonEncode({'level': keeps ?? (jsonDecode(body) as Map)['level']}));
    });
    await planner.announce(runtime.path);
  });

  tearDown(() async {
    await planner.server.close(force: true);
    await runtime.delete(recursive: true);
  });

  /// Each level it was told, as its body.
  List<String> told() => [
    for (final (_, path, body) in planner.calls)
      if (path == '/log/level') body,
  ];

  group('the planner is told a level', () {
    // Harm: the planner's log stays at its own level whatever the person chose, as a planner that takes only signed
    // calls refuses a bearer token, or the token travels in a header.
    test('as a signed PUT /log/level, never with the token, and the level in force comes back', () async {
      final answered = await tellPlannerLevel(BlockLogLevel.debug, runtimeDirectory: runtime.path);

      expect(answered, BlockLogLevel.debug);
      expect(planner.requests, [('PUT', '/log/level', null)], reason: 'no Authorization header');
      expect(planner.calls.single, ('PUT', '/log/level', jsonEncode({'level': 'DEBUG'})), reason: 'its signature held');
    });

    // Harm: a listener of another account on the planner's port is told the level and its answer is shown as the
    // planner's, or it is not said why the planner's log did not follow.
    test('a listener that does not prove the token is not told the level, and the window\'s log names it', () async {
      planner.signing.stranger = true;

      await expectLater(
        tellPlannerLevel(BlockLogLevel.warn, runtimeDirectory: runtime.path, onNotProven: logged.add),
        throwsA(isA<PlannerLevelRefused>()),
      );

      expect(planner.signing.proofs, 1, reason: 'it was asked to prove the token');
      expect(planner.requests, isEmpty, reason: 'nothing but the proof reached it');
      final port = planner.server.port;
      expect(
        logged.join('\n'),
        allOf(
          contains('proofFailed'),
          contains('port $port'),
          contains(PlannerNotProven(PlannerProofFailure.proofFailed, port).logLine),
          isNot(contains(_token)),
        ),
      );
    });

    // Harm: a planner older than the level's setting reads as a failure nobody can explain.
    test('a planner without it is said to need a newer planner', () async {
      answer = (404, '');

      await expectLater(
        tellPlannerLevel(BlockLogLevel.warn, runtimeDirectory: runtime.path),
        throwsA(isA<PlannerLevelRefused>().having((refusal) => refusal.words, 'words', contains('newer planner'))),
      );
    });

    // Harm: the planner's refusal is lost, and the person cannot tell why its log did not follow.
    test('a refusal is said in the planner\'s own words', () async {
      answer = (400, jsonEncode({'title': 'InvalidLevel', 'detail': 'The level is none of the four.'}));

      await expectLater(
        tellPlannerLevel(BlockLogLevel.warn, runtimeDirectory: runtime.path),
        throwsA(
          isA<PlannerLevelRefused>().having((refusal) => refusal.words, 'words', 'The level is none of the four.'),
        ),
      );
    });
  });

  group('the block\'s planner', () {
    late ValueNotifier<BlockLogLevel> level;

    LocalPlanner local({TellPlannerLevel? tell}) {
      level = ValueNotifier(BlockLogLevel.warn);
      final made = LocalPlanner(
        projects: () => ['demo'],
        repositories: (project) => PlannerProject('https://example.org/$project.git'),
        service: PlannerService(run: UserService(UserService.missing).run, osRelease: () async => null),
        packagesChangedAt: () async => null,
        runtimeDirectory: runtime.path,
        logLevel: level,
        log: (_, words) => logged.add(words),
        tell: tell,
      );
      addTearDown(() {
        made.dispose();
        level.dispose();
      });
      return made;
    }

    Future<void> until(bool Function() done) async {
      for (var i = 0; i < 1000 && !done(); i++) {
        await Future<void>.delayed(const Duration(milliseconds: 10));
      }
      expect(done(), isTrue, reason: 'it did not happen');
    }

    // Harm: a planner found after the window started logs at its own level, not the one the person chose.
    test('a planner found is told the window\'s level, and a level chosen is answered as taken', () async {
      final planning = local();
      await planning.reach();
      await until(() => told().isNotEmpty);
      expect(told(), [
        jsonEncode({'level': 'WARN'}),
      ]);

      final answered = await planning.level(BlockLogLevel.debug);
      expect((answered.taken, answered.whyNot), (BlockLogLevel.debug, null));
      expect(told().last, jsonEncode({'level': 'DEBUG'}));
    });

    // Harm: the person believes both logs follow the choice while the planner's does not.
    test('a planner that keeps another level, refuses or is not reached is said as such', () async {
      final planning = local();
      final unreached = await planning.level(BlockLogLevel.info);
      expect((unreached.taken, unreached.whyNot), (null, plannerLookedFor));
      expect(told(), isEmpty);

      await planning.reach();
      await until(() => told().isNotEmpty);
      keeps = 'ERROR';
      final kept = await planning.level(BlockLogLevel.info);
      expect(kept.taken, BlockLogLevel.error);
      expect(kept.whyNot, contains('ERROR'));

      answer = (404, '');
      final refused = await planning.level(BlockLogLevel.info);
      expect(refused.taken, isNull);
      expect(refused.whyNot, contains('newer planner'));
    });

    // Harm: the planner's log stays at its own level after a find, and nothing says why.
    test('a planner found that does not take the level is said in the log', () async {
      answer = (404, '');
      await local().reach();
      await until(() => logged.any((words) => words.contains('newer planner')));
    });

    // Harm: two levels sent at once reach the planner in either order, and it keeps the earlier one.
    test('a level chosen while another is on its way is sent after that one is answered', () async {
      final sent = <BlockLogLevel>[];
      final answers = <Completer<BlockLogLevel>>[];
      final planning = local(
        tell: (wanted, {runtimeDirectory}) {
          sent.add(wanted);
          if (wanted == BlockLogLevel.warn) return Future.value(wanted);
          return (answers..add(Completer<BlockLogLevel>())).last.future;
        },
      );
      await planning.reach();
      await until(() => sent.isNotEmpty);
      sent.clear();

      final first = planning.level(BlockLogLevel.info);
      final second = planning.level(BlockLogLevel.debug);
      await pumpEventQueue();
      expect(sent, [BlockLogLevel.info], reason: 'the second level waits for the first to be answered');

      answers.first.complete(BlockLogLevel.info);
      await until(() => sent.length == 2);
      expect(sent.last, BlockLogLevel.debug);
      answers.last.complete(BlockLogLevel.debug);

      expect((await second).taken, BlockLogLevel.debug);
      expect((await first).taken, isNull);
    });

    // Harm: a level call that fails leaves the chain closed, and no level chosen after it ever reaches the planner.
    test('a level call that throws does not hold back the level chosen after it', () async {
      final sent = <BlockLogLevel>[];
      final planning = local(
        tell: (wanted, {runtimeDirectory}) {
          sent.add(wanted);
          if (wanted == BlockLogLevel.info) throw StateError('the call broke');
          return Future.value(wanted);
        },
      );
      await planning.reach();
      await until(() => sent.isNotEmpty);
      sent.clear();

      final first = planning.level(BlockLogLevel.info);
      final second = planning.level(BlockLogLevel.debug);
      await expectLater(first, throwsStateError);

      expect((await second).taken, BlockLogLevel.debug);
      expect(sent, [BlockLogLevel.info, BlockLogLevel.debug]);
    });

    // Harm: a level that waited while the planner was lost is answered as overtaken, with no reason, and the person is
    // never told the planner is not reached.
    test('a level that waits while the planner is lost says the planner is not reached', () async {
      final answers = <Completer<BlockLogLevel>>[];
      final planning = local(
        tell: (wanted, {runtimeDirectory}) {
          if (wanted == BlockLogLevel.warn) return Future.value(wanted);
          return (answers..add(Completer<BlockLogLevel>())).last.future;
        },
      );
      await planning.reach();
      await pumpEventQueue();

      final first = planning.level(BlockLogLevel.info);
      final second = planning.level(BlockLogLevel.debug);
      await pumpEventQueue();
      planning.dispose();
      answers.first.complete(BlockLogLevel.info);

      await first;
      final lost = await second;
      expect(lost.taken, isNull);
      expect(lost.whyNot, isNotNull, reason: 'the person is told why no level was taken');
    });

    // Harm: three levels chosen at once send each one in turn, and the planner ends at the middle one.
    test('of levels chosen while one is on its way, only the newest is sent after it', () async {
      final sent = <BlockLogLevel>[];
      final answers = <Completer<BlockLogLevel>>[];
      final planning = local(
        tell: (wanted, {runtimeDirectory}) {
          sent.add(wanted);
          if (wanted == BlockLogLevel.warn) return Future.value(wanted);
          return (answers..add(Completer<BlockLogLevel>())).last.future;
        },
      );
      await planning.reach();
      await until(() => sent.isNotEmpty);
      sent.clear();

      final first = planning.level(BlockLogLevel.info);
      final second = planning.level(BlockLogLevel.error);
      final third = planning.level(BlockLogLevel.debug);
      await until(() => answers.isNotEmpty);
      answers.first.complete(BlockLogLevel.info);
      await until(() => sent.length == 2);
      answers.last.complete(BlockLogLevel.debug);

      expect(sent, [BlockLogLevel.info, BlockLogLevel.debug]);
      expect((await third).taken, BlockLogLevel.debug);
      expect((await first).taken, isNull);
      expect((await second).taken, isNull);
    });

    // Harm: a slow answer to an earlier level arrives last, and the planner is said to be at a level no longer chosen.
    test('an answer overtaken by a later level says no level', () async {
      final answers = <BlockLogLevel, Completer<BlockLogLevel>>{};
      var found = false;
      final planning = local(
        tell: (wanted, {runtimeDirectory}) {
          if (wanted != BlockLogLevel.warn) return (answers[wanted] = Completer<BlockLogLevel>()).future;
          found = true;
          return Future.value(wanted);
        },
      );
      await planning.reach();
      await until(() => found);
      final first = planning.level(BlockLogLevel.info);
      final second = planning.level(BlockLogLevel.debug);
      await until(() => answers.containsKey(BlockLogLevel.info));
      answers[BlockLogLevel.info]!.complete(BlockLogLevel.info);
      await until(() => answers.containsKey(BlockLogLevel.debug));
      answers[BlockLogLevel.debug]!.complete(BlockLogLevel.debug);

      expect((await second).taken, BlockLogLevel.debug);
      final overtaken = await first;
      expect(overtaken.taken, isNull);
      expect(overtaken.whyNot, isNull, reason: 'the window would show the planner as kept at its own level');
    });
  });
}

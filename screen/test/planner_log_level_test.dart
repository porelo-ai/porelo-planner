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

void main() {
  late OwnPlanner planner;
  late List<String> logged;

  /// A level the planner keeps whatever it is told, and a status and body it answers instead, where set.
  String? keeps;
  (int, String)? answer;

  setUp(() async {
    logged = [];
    keeps = answer = null;
    planner = await OwnPlanner.start((method, path, body) {
      if (path != '/log/level') return (HttpStatus.noContent, '');
      return answer ?? (HttpStatus.ok, jsonEncode({'level': keeps ?? (jsonDecode(body) as Map)['level']}));
    });
  });

  tearDown(() async {
    await planner.server.close(force: true);
  });

  /// Each level it was told, as its body.
  List<String> told() => [
    for (final (_, path, body) in planner.calls)
      if (path == '/log/level') body,
  ];

  group('the planner is told a level', () {
    // Harm: the planner's log stays at its own level whatever the person chose.
    test('as PUT /log/level, and the level in force comes back', () async {
      final answered = await tellPlannerLevel(BlockLogLevel.debug, open: planner.open);

      expect(answered, BlockLogLevel.debug);
      expect(planner.calls.single, ('PUT', '/log/level', jsonEncode({'level': 'DEBUG'})));
    });

    // Harm: a planner the window cannot connect to is told nothing, and it is not said why its log did not follow.
    test('a connect the window refuses is said in the window\'s words', () async {
      await expectLater(
        tellPlannerLevel(
          BlockLogLevel.warn,
          open: () async => throw const BlockConnectRefused(BlockConnectFailure.notProven, 'notProven', 'Not it.'),
        ),
        throwsA(isA<PlannerLevelRefused>().having((refusal) => refusal.words, 'words', contains('Not it.'))),
      );
      expect(planner.calls, isEmpty);
    });

    // Harm: a planner older than the level's setting reads as a failure nobody can explain.
    test('a planner without it is said to need a newer planner', () async {
      answer = (404, '');

      await expectLater(
        tellPlannerLevel(BlockLogLevel.warn, open: planner.open),
        throwsA(isA<PlannerLevelRefused>().having((refusal) => refusal.words, 'words', contains('newer planner'))),
      );
    });

    // Harm: the planner's refusal is lost, and the person cannot tell why its log did not follow.
    test('a refusal is said in the planner\'s own words', () async {
      answer = (400, jsonEncode({'title': 'InvalidLevel', 'detail': 'The level is none of the four.'}));

      await expectLater(
        tellPlannerLevel(BlockLogLevel.warn, open: planner.open),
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
        connect: () async => PlannerWay(planner),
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
        tell: (wanted) {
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
        tell: (wanted) {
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
        tell: (wanted) {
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
        tell: (wanted) {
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
        tell: (wanted) {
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

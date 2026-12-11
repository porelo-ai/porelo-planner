import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_service.dart';
import 'package:porelo_planning/src/planning.dart';

import 'support/own_planner.dart';

BlockMachine _laptop() => const BlockMachine(
  id: 'laptop',
  name: 'Laptop',
  kind: 'local',
  isThisComputer: true,
  current: true,
  watched: true,
  reached: true,
  reach: '',
  host: 'laptop-host',
);

/// The planner's answer while Porelo has not listed the projects to it yet, as right after its start.
String _notListed() => jsonEncode({
  'type': 'urn:porelo-planner:ProjectsNotAnswered',
  'title': 'ProjectsNotAnswered',
  'status': 503,
  'detail': 'Porelo has not listed the projects yet; ask again.',
  'parameters': <String, Object?>{},
});

/// The stream's word of the planner's first read of a large board, which goes on for half a minute; a long comment
/// line goes first, since the test's server sends a short answer only once its connection closes.
String _reading() =>
    ': ${'x' * 20000}\n'
    'event: load\ndata: ${jsonEncode({'state': 'reading', 'since': '2026-11-30T08:54:00Z', 'read': 400, 'total': 2322, 'from': 'GitHub'})}\n\n';

void main() {
  late PlannerPlace here;
  late FakeBlockHost host;
  late OwnPlanner planner;
  final disposables = <FutureOr<void> Function()>[];

  setUp(() async {
    HttpOverrides.global = null;
    here = PlannerPlace();
    host = FakeBlockHost()..limitsAsked = Future.value();
    host.machines.value = [_laptop()];
    var lists = 0;
    planner = await OwnPlanner.start((method, path, _) {
      // Porelo lists the projects right after the planner's first answer, and the planner begins to read the board.
      if (method == 'GET' && path == '/projects') {
        return ++lists == 1
            ? (HttpStatus.serviceUnavailable, _notListed())
            : (
                HttpStatus.ok,
                jsonEncode([
                  {'name': 'demo', 'state': 'opening'},
                ]),
              );
      }
      if (path == '/projects/demo/events') return (HttpStatus.ok, _reading());
      return (HttpStatus.notFound, '{}');
    });
    planner.streamed.add('/projects/demo/events');
    here.serve(planner);
    disposables.add(() => planner.server.close(force: true));
  });

  tearDown(() async {
    for (final dispose in disposables) {
      await dispose();
    }
    disposables.clear();
    host.dispose();
  });

  /// Waits for [done] at most [turns] times 50 ms of the test's time and 30 ms of the clock's.
  Future<void> until(WidgetTester tester, bool Function() done, String what, {int turns = 100}) async {
    for (var wait = 0; wait < turns; wait++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 30)));
      await tester.pump(const Duration(milliseconds: 50));
      if (done()) return;
    }
    fail('$what did not come');
  }

  // Harm: after a planner's start, the page says nothing was read while the planner reads a large board, and the
  // person waits half a minute without a word of how far the read is.
  testWidgets('a board the planner still reads shows how far its read is, not an empty page', (tester) async {
    tester.view
      ..physicalSize = const Size(1000, 900)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final local = LocalPlanner(
      service: PlannerService(run: UserService(UserService.missing).run, osRelease: () async => null),
      packagesChangedAt: () async => null,
      connect: here.connect,
      // The window's own period, which the wait below stays far within.
      listPeriod: const Duration(seconds: 20),
      listUnlisted: const Duration(milliseconds: 100),
      wait: const Duration(seconds: 5),
      poll: const Duration(milliseconds: 20),
      follow: const Duration(milliseconds: 40),
      machineName: () => 'Laptop',
    );
    final block = PlanningBlock(host, client: local);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: block.page(
            const BlockPlace(place: 'planning?view=board'),
            const BlockPageFrame(note: SizedBox(), help: SizedBox()),
          ),
        ),
      ),
    );
    unawaited(local.reach());
    disposables.add(() async {
      block.dispose();
      local.dispose();
    });

    final progress = find.textContaining('400 of 2,322 entries');
    await until(tester, () => planner.calls.any((call) => call.$2 == '/projects'), 'the first read of the list');
    expect(find.text('No project planning has been read from the planner.'), findsOneWidget, reason: 'not listed yet');
    await until(tester, () => progress.evaluate().isNotEmpty, 'the read\'s progress', turns: 60);

    expect(progress, findsWidgets, reason: 'the read the planner tells');
    expect(find.text('No project planning has been read from the planner.'), findsNothing, reason: 'it is read');
    expect(find.byKey(const Key('planning-load-bar')), findsOneWidget, reason: 'its bar');

    await tester.pumpWidget(const SizedBox());
    for (final dispose in disposables.toList().reversed) {
      await tester.runAsync(() async => dispose());
    }
    disposables.clear();
    await tester.pump(const Duration(minutes: 2));
  });
}

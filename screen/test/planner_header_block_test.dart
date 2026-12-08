import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_service.dart';
import 'package:porelo_planning/src/planning.dart';

import 'support/fake_planning.dart';
import 'support/own_planner.dart';

BlockMachine _laptop({bool here = true}) => BlockMachine(
  id: 'laptop',
  name: 'Laptop',
  kind: 'local',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
  host: 'laptop-host',
);

/// The planner's answers to GET /projects and the board of `demo`, as the contract describes them.
class _Answers {
  Object? rows = <Object>[];
  int status = HttpStatus.ok;

  /// The status of every other read, `ok` until a test says otherwise.
  int boardStatus = HttpStatus.ok;
  Completer<void>? held;
  int reads = 0;

  Future<(int, String)> call(String method, String path) async {
    if (method == 'GET' && path == '/projects') {
      reads++;
      await held?.future;
      return (status, status == HttpStatus.ok ? jsonEncode(rows) : '{"type":"x"}');
    }
    if (boardStatus != HttpStatus.ok) return (boardStatus, '{"type":"x"}');
    if (path.endsWith('/workflow')) {
      return (
        HttpStatus.ok,
        jsonEncode({
          'revision': 'r1',
          'states': <Object>[],
          'phases': <Object>[],
          'tracker': {'kind': 'github'},
        }),
      );
    }
    return (HttpStatus.ok, jsonEncode({'revision': 'r1', 'stories': <Object>[]}));
  }
}

void main() {
  late PlannerPlace here;
  late FakeBlockHost host;
  late _Answers answers;
  final disposables = <FutureOr<void> Function()>[];

  setUp(() async {
    HttpOverrides.global = null;
    here = PlannerPlace();
    host = FakeBlockHost()..limitsAsked = Future.value();
    host.machines.value = [_laptop()];
    answers = _Answers();
    final served = await OwnPlanner.start((method, path, _) => answers.call(method, path));
    here.serve(served);
    disposables.add(() => served.server.close(force: true));
  });

  tearDown(() async {
    for (final dispose in disposables) {
      await dispose();
    }
    disposables.clear();
    host.dispose();
  });

  Future<void> until(WidgetTester tester, bool Function() done, [String what = 'the condition']) async {
    for (var wait = 0; wait < 100; wait++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 30)));
      await tester.pump(const Duration(milliseconds: 50));
      if (done()) return;
    }
    fail('$what did not come');
  }

  Future<PlanningBlock> opened(WidgetTester tester, {String view = 'board'}) async {
    tester.view
      ..physicalSize = const Size(1000, 900)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final local = LocalPlanner(
      service: PlannerService(run: UserService(UserService.missing).run, osRelease: () async => null),
      packagesChangedAt: () async => null,
      connect: here.connect,
      listPeriod: const Duration(milliseconds: 60),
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
            BlockPlace(place: 'planning?view=$view'),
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
    return block;
  }

  Future<void> closed(WidgetTester tester) async {
    await tester.pumpWidget(const SizedBox());
    for (final dispose in disposables.toList().reversed) {
      await tester.runAsync(() async => dispose());
    }
    disposables.clear();
    await tester.pump(const Duration(minutes: 2));
  }

  Finder menuItem(String name) => find.byKey(Key('planning-project-item $name'));

  // Harm: the header, wired through the block, says something the planner did not.
  testWidgets('names the machine and lists exactly the projects the planner answers, with their counts', (
    tester,
  ) async {
    answers.rows = [
      {'name': 'demo', 'state': 'open', 'needsYou': 2},
      {'name': 'other', 'state': 'open', 'needsYou': 0},
      {'name': 'far', 'state': 'elsewhere', 'host': 'buildbox'},
    ];
    await opened(tester);
    await until(tester, () => find.byKey(const Key('planning-project')).evaluate().isNotEmpty, 'the switcher');

    expect(tester.widget<Text>(find.byKey(const Key('planning-machine'))).data, 'Laptop', reason: 'named');
    await tester.tap(find.byKey(const Key('planning-project')));
    await tester.pump(const Duration(seconds: 1));
    expect(menuItem('demo'), findsOneWidget, reason: 'listed');
    expect(menuItem('other'), findsOneWidget, reason: 'listed');
    expect(menuItem('far'), findsOneWidget, reason: 'listed with its host');
    expect(find.text('Needs you: 2'), findsOneWidget, reason: 'its count');
    await closed(tester);
  });

  // Harm: the rows the contract allows without a count make the planner read as one that does not answer.
  testWidgets('an opening, a locked and an unread project do not make the planner unknown', (tester) async {
    answers.rows = [
      {'name': 'demo', 'state': 'opening'},
      {'name': 'other', 'state': 'vaultLocked'},
      {'name': 'third', 'state': 'unreadable'},
      {'name': 'fourth', 'state': 'open'},
    ];
    await opened(tester);
    await until(tester, () => answers.reads > 0, 'the list read');
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 100)));
    await tester.pump(const Duration(milliseconds: 100));

    expect(find.byKey(const Key('planning-planner-unknown')), findsNothing, reason: 'the planner answered');
    expect(find.byKey(const Key('planning-project')), findsOneWidget, reason: 'its projects are offered');
    await closed(tester);
  });

  // Harm: with no board, a planner out of reach shows no header, so it is never said to be unknown.
  testWidgets('a planner that answers no list and no board is named and unknown above the empty page', (tester) async {
    answers
      ..status = HttpStatus.badGateway
      ..boardStatus = HttpStatus.badGateway;
    await opened(tester);
    await until(tester, () => find.byKey(const Key('planning-planner-unknown')).evaluate().isNotEmpty, 'unknown');

    expect(find.byKey(const Key('planning-planner-unknown')), findsOneWidget, reason: 'unknown');
    expect(tester.widget<Text>(find.byKey(const Key('planning-machine'))).data, 'Laptop', reason: 'named');
    await closed(tester);
  });

  // Harm: the open work page carries no word of which planner it is from.
  testWidgets('the header stands over the open work page', (tester) async {
    answers.rows = [
      {'name': 'demo', 'state': 'open', 'needsYou': 2},
    ];
    await opened(tester, view: 'openWork');
    await until(tester, () => find.byKey(const Key('planning-header')).evaluate().isNotEmpty, 'the header');

    expect(find.byKey(const Key('planning-machine')), findsOneWidget, reason: 'named over the open work');
    await closed(tester);
  });

  // Harm: a project Porelo adds or a count that changes shows only when a board of the window moves.
  testWidgets('the list follows the planner without a board moving, and a failed read is tried again', (tester) async {
    answers.rows = [
      {'name': 'demo', 'state': 'open', 'needsYou': 1},
    ];
    await opened(tester);
    await until(tester, () => find.byKey(const Key('planning-project-count')).evaluate().isNotEmpty, 'the count');

    answers.rows = [
      {'name': 'demo', 'state': 'open', 'needsYou': 6},
    ];
    await until(
      tester,
      () =>
          find.byKey(const Key('planning-project-count')).evaluate().isNotEmpty &&
          tester.widget<Text>(find.byKey(const Key('planning-project-count'))).data == '6',
      'the new count',
    );

    answers.status = HttpStatus.badGateway;
    final reads = answers.reads;
    await until(tester, () => answers.reads > reads, 'the failed read');
    expect(
      find.byKey(const Key('planning-project-count')),
      findsOneWidget,
      reason: 'a failed read leaves the last list in the header',
    );
    expect(find.byKey(const Key('planning-planner-unknown')), findsNothing, reason: 'the planner did answer before');
    answers.status = HttpStatus.ok;
    answers.rows = [
      {'name': 'demo', 'state': 'open', 'needsYou': 7},
    ];
    await until(
      tester,
      () =>
          find.byKey(const Key('planning-project-count')).evaluate().isNotEmpty &&
          tester.widget<Text>(find.byKey(const Key('planning-project-count'))).data == '7',
      'recovered with the new count',
    );
    await closed(tester);
  });

  // Harm: a list still being read, or one the screen cannot read, is said to be a planner that does not answer.
  testWidgets('says the list is being read, or cannot be read, in place of a planner that does not answer', (
    tester,
  ) async {
    answers.held = Completer<void>();
    await opened(tester);
    await until(tester, () => answers.reads > 0, 'the list asked');

    expect(find.byKey(const Key('planning-projects-reading')), findsOneWidget, reason: 'in flight is not silence');
    expect(find.byKey(const Key('planning-planner-unknown')), findsNothing, reason: 'it does not fail to answer');

    answers.rows = [
      {'name': 'demo', 'state': 'a-new-state'},
    ];
    answers.held!.complete();
    await until(
      tester,
      () => find.byKey(const Key('planning-projects-unreadable')).evaluate().isNotEmpty,
      'unreadable',
    );

    expect(find.byKey(const Key('planning-planner-unknown')), findsNothing, reason: 'it answered');
    await closed(tester);
  });

  // Harm: a client that lists no projects is shown as a planner that does not answer, with no way to switch.
  testWidgets('a block over a client that is not this account\'s planner shows no false unknown', (tester) async {
    tester.view
      ..physicalSize = const Size(1000, 900)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final source = MockPlanningSource()
      ..boards['demo'] = smallBoard()
      ..boards['other'] = smallBoard();
    final client = FakePlanningClient([
      PlanningProvider(name: 'Laptop', connected: true, projects: ['demo', 'other'], source: source),
    ]);
    final block = PlanningBlock(host, client: client);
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
    await tester.pump(const Duration(seconds: 1));

    expect(find.byKey(const Key('planning-planner-unknown')), findsNothing, reason: 'the client answers fine');
    expect(find.byKey(const Key('planning-project')), findsOneWidget, reason: 'the projects can be switched');
    await tester.pumpWidget(const SizedBox());
    block.dispose();
    await tester.runAsync(source.end);
    await closed(tester);
  });
}

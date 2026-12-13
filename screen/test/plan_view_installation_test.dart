import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/client.dart';
import 'package:porelo_planning/src/hooks.dart';
import 'package:porelo_planning/src/http/planning_json.dart';
import 'package:porelo_planning/src/models.dart';
import 'package:porelo_planning/src/plan/plan_gantt.dart';
import 'package:porelo_planning/src/plan/plan_read.dart';
import 'package:porelo_planning/src/plan/plan_view.dart';
import 'package:porelo_planning/src/plan/plans_need_full.dart';
import 'package:porelo_planning/src/planning_board.dart';

import 'support/story_work_support.dart';

/// The planner's mock plan, over the mock board's own made-up stories and issues.
Map<String, dynamic> _plan() =>
    jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>;

/// A step and a command as Porelo would name them; the command is harmless, since the screen only shows it.
const _step = 'Change this computer to the full installation from the console.';
const _command = 'echo marker';

const _minimal = {'kind': 'MINIMAL', 'step': _step, 'command': _command};

/// A board of the mock's stories whose source serves the mock plan, under [installation] where one is given.
Future<(MockPlanningSource, PlanningBoard)> _board(WidgetTester tester, {Map<String, dynamic>? installation}) async {
  final source = MockPlanningSource();
  source.boards['demo'] = {...mockPlanningBoard(), 'installation': ?installation};
  source.plans['demo'] = _plan();
  final board = PlanningBoard(source, 'demo');
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  return (source, board);
}

/// A window that opens a machine's page, recording each provider and section it was asked for.
class _Window extends Fake implements PlanningHost, PlanningMachinePage {
  final opened = <(String, String?)>[];

  /// Whether the window lists the machine.
  bool lists = true;

  @override
  bool openMachinePage({required String provider, String? section}) {
    opened.add((provider, section));
    return lists;
  }
}

/// A window that opens no machine's page.
class _PlainWindow extends Fake implements PlanningHost {}

const _openInstallation = Key('plan-needs-full open');
const _notOpened = Key('plan-needs-full not-opened');

/// The plan view of [board] at [width], at 90 minutes into the mock plan, counting each press of Start work; the
/// same view is given another board by showing it again. [host] and [provider] are the window and the board's machine.
Future<List<int>> _show(
  WidgetTester tester,
  PlanningBoard board, {
  double width = 1600,
  PlanningHost? host,
  String provider = '',
}) async {
  tester.view
    ..physicalSize = Size(width, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final started = [0];
  final start = PlanRead.from(_plan()).placements.first.start!;
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningPlanView(
          board: board,
          now: () => start.add(const Duration(minutes: 90)),
          onStartWork: () => started[0]++,
          host: host,
          provider: provider,
        ),
      ),
    ),
  );
  await _wait(tester);
  return started;
}

/// The planner's refusal of a plan route under the minimal installation, with [_step] and [_command].
const _refusal = PlanningRefusal('PlansNeedFullInstallation', {
  'project': 'demo',
  'step': _step,
  'command': _command,
}, 'Plans need the full installation.');

/// Opens the first bar of the chart, the mock plan's first step, in the panel beside it.
Future<void> _openFirstBar(WidgetTester tester) async {
  final chart = tester.getTopLeft(find.byKey(const Key('plan-gantt')));
  await tester.tapAt(chart + const Offset(30, PlanGantt.axisHeight + 18));
  await _wait(tester);
  expect(find.byKey(const Key('plan-panel')), findsOneWidget, reason: 'the bar opens its step');
}

Future<void> _wait(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
  await settle(tester);
}

/// The view says plans need the full installation with [step] and [command], and shows no plan and no way to start
/// one.
void _expectNeedsFull({String step = _step, String command = _command}) {
  expect(find.text(PlansNeedFullInstallation.sentence), findsOneWidget);
  expect(_text(find.byKey(const Key('plan-needs-full step'))).data, step, reason: "the step in Porelo's words");
  final shown = find.byKey(const Key('plan-needs-full command'));
  expect(shown.evaluate().single.widget, isA<SelectableText>(), reason: 'the command can be copied');
  expect((shown.evaluate().single.widget as SelectableText).data, command, reason: "the command in Porelo's words");
  expect(find.byKey(const Key('plan-gantt')), findsNothing);
  expect(find.byKey(const Key('plan-list')), findsNothing);
  expect(find.byKey(const Key('plan-none')), findsNothing);
  expect(find.byKey(const Key('plan-start-work')), findsNothing);
}

Text _text(Finder finder) => finder.evaluate().single.widget as Text;

void main() {
  // Harm: on the minimal installation the person sees an empty plan or an offer to start one that the planner
  // refuses, and is never told which step makes plans possible.
  for (final width in [1600.0, 390.0]) {
    testWidgets('the minimal installation shows why no plan is drawn and the step, at width $width', (t) async {
      final (source, board) = await _board(t, installation: _minimal);
      await _show(t, board, width: width);
      _expectNeedsFull();
      expect(find.byKey(const Key('plan-read-again')), findsNothing, reason: 'the board names the installation');
      expect(source.planReads, 0, reason: 'the board names the installation, so no plan route is asked');
      expect(source.planExtrasReads, 0);
    });
  }

  // Harm: the person on the minimal installation is left to find the window's Installation entry alone, or the
  // button opens another machine's page or the page without its Installation entry.
  for (final width in [1600.0, 390.0]) {
    testWidgets('a window with machine pages offers the Installation entry of the board\'s machine, at width $width', (
      t,
    ) async {
      final (_, board) = await _board(t, installation: _minimal);
      final window = _Window();
      await _show(t, board, width: width, host: window, provider: 'workstation');
      _expectNeedsFull();
      final button = find.byKey(_openInstallation);
      expect(button, findsOneWidget);
      expect(find.descendant(of: button, matching: find.text('Open the installation')), findsOneWidget);
      final step = t.getTopLeft(find.byKey(const Key('plan-needs-full step'))).dy;
      final command = t.getTopLeft(find.byKey(const Key('plan-needs-full command'))).dy;
      expect(t.getTopLeft(button).dy, inExclusiveRange(step, command), reason: 'the button stands between the two');
      expect(window.opened, isEmpty);
      await t.tap(button);
      await _wait(t);
      expect(window.opened, [('workstation', PlanningMachinePage.installation)]);
      expect(PlanningMachinePage.installation, 'installation');
      expect(find.byKey(_notOpened), findsNothing, reason: 'the window opened the page');
    });
  }

  // Harm: a button that opens nothing, where the window has no machine pages or the board names no machine.
  testWidgets('no button without a window that opens machine pages or without the board\'s machine', (t) async {
    final (_, board) = await _board(t, installation: _minimal);
    final hosts = <(PlanningHost?, String)>[(null, 'workstation'), (_PlainWindow(), 'workstation'), (_Window(), '')];
    for (final (host, provider) in hosts) {
      await _show(t, board, host: host, provider: provider);
      _expectNeedsFull();
      expect(find.byKey(_openInstallation), findsNothing, reason: '$host for "$provider"');
    }
  });

  // Harm: a window that no longer lists the machine leaves the button's press without an answer.
  testWidgets('a window that does not open the page is said so in one line', (t) async {
    final (_, board) = await _board(t, installation: _minimal);
    final window = _Window()..lists = false;
    await _show(t, board, host: window, provider: 'workstation');
    await t.tap(find.byKey(_openInstallation));
    await _wait(t);
    expect(window.opened, [('workstation', PlanningMachinePage.installation)]);
    expect(
      (find.byKey(_notOpened).evaluate().single.widget as Text).data,
      'The window no longer lists this board\'s machine, so its installation was not opened.',
    );
    _expectNeedsFull();
  });

  // Harm: a planner that names the installation only in its refusal of the plan leaves the person with the refusal's
  // bare name, or with Start work.
  testWidgets('a plan read refused as needing the full installation shows the same state', (t) async {
    final (source, board) = await _board(t);
    source.planReadError = const PlanningRefusal('PlansNeedFullInstallation', {
      'project': 'demo',
      'step': 'Another step.',
      'command': 'echo other marker',
    }, 'Plans need the full installation.');
    await _show(t, board);
    _expectNeedsFull(step: 'Another step.', command: 'echo other marker');
  });

  // Harm: an installation changed while the view is open leaves the old view, so the plan stays hidden after the
  // step was taken, or a plan the planner no longer keeps stays drawn.
  testWidgets('a board that names another installation changes the view both ways', (t) async {
    final (source, board) = await _board(t, installation: const {'kind': 'FULL'});
    await _show(t, board);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget, reason: 'the full installation draws the plan');
    expect(find.byKey(const Key('plan-needs-full')), findsNothing);
    final reads = source.planReads;
    source.install('demo', _minimal);
    await _wait(t);
    _expectNeedsFull();
    expect(source.planReads, reads, reason: 'no plan route is asked under the minimal installation');
    source.install('demo', const {'kind': 'FULL'});
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    expect(find.byKey(const Key('plan-needs-full')), findsNothing);
    expect(source.planReads, greaterThan(reads), reason: 'the plan is read anew');
  });

  // Harm: a refusal read while the board still named the full installation leaves the notice for good, so the plan
  // never shows again after the step was taken.
  testWidgets('a refusal the board does not back can be read again, and the plan then shows', (t) async {
    final (source, board) = await _board(t, installation: const {'kind': 'FULL'});
    source.planReadError = _refusal;
    await _show(t, board);
    _expectNeedsFull();
    source.planReadError = null;
    await t.tap(find.byKey(const Key('plan-read-again')));
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    expect(find.byKey(const Key('plan-needs-full')), findsNothing);
  });

  // Harm: an old refusal keeps the notice after the board names the full installation again, while the plan is read.
  testWidgets('a refusal is dropped once the board names the minimal installation and then the full one', (t) async {
    final (source, board) = await _board(t, installation: const {'kind': 'FULL'});
    source.planReadError = _refusal;
    await _show(t, board);
    _expectNeedsFull();
    source.install('demo', _minimal);
    await _wait(t);
    _expectNeedsFull();
    expect(find.byKey(const Key('plan-read-again')), findsNothing, reason: 'the board names the installation now');
    source
      ..planReadError = null
      ..planGate = Completer<void>();
    source.install('demo', const {'kind': 'FULL'});
    await _wait(t);
    expect(find.byKey(const Key('plan-needs-full')), findsNothing, reason: 'the refusal is not shown while it reads');
    source.planGate!.complete();
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
  });

  // Harm: a plan and its open step from before the minimal installation flash back when the full one returns.
  testWidgets('a plan and its open step are dropped under the minimal installation, not shown again', (t) async {
    final (source, board) = await _board(t, installation: const {'kind': 'FULL'});
    await _show(t, board);
    await _openFirstBar(t);
    source.install('demo', _minimal);
    await _wait(t);
    _expectNeedsFull();
    expect(find.byKey(const Key('plan-panel')), findsNothing);
    source.planGate = Completer<void>();
    source.install('demo', const {'kind': 'FULL'});
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsNothing, reason: 'the old plan is not shown while it reads');
    expect(find.byKey(const Key('plan-panel')), findsNothing, reason: 'the old step is not shown while it reads');
    expect(find.byKey(const Key('plan-needs-full')), findsNothing);
    source.planGate!.complete();
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget, reason: 'the plan read anew is drawn');
    expect(find.byKey(const Key('plan-panel')), findsNothing, reason: 'no step was opened since');
  });

  // Harm: a view given another board keeps the first board's installation, so that board's plan is never read.
  testWidgets('a view given another board reads its plan once that board names the full installation', (t) async {
    final (_, first) = await _board(t, installation: const {'kind': 'FULL'});
    await _show(t, first);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    final (other, second) = await _board(t, installation: _minimal);
    await _show(t, second);
    _expectNeedsFull();
    expect(other.planReads, 0);
    other.install('demo', const {'kind': 'FULL'});
    await _wait(t);
    expect(other.planReads, 1, reason: 'the other board at the same revision names another installation');
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
  });

  // Harm: a view opened before the board's first answer asks the planner a plan route it refuses.
  testWidgets('a view opened before the board answers waits for the installation it names', (t) async {
    final source = MockPlanningSource()..boardGate = Completer<void>();
    source.boards['demo'] = {...mockPlanningBoard(), 'installation': _minimal};
    source.plans['demo'] = _plan();
    final board = PlanningBoard(source, 'demo');
    addTearDown(() async {
      board.dispose();
      await t.runAsync(source.end);
    });
    await _show(t, board);
    expect(board.snapshot, isNull, reason: 'the view opens before the board answers');
    expect(source.planReads, 0);
    source.boardGate!.complete();
    await _wait(t);
    expect(board.snapshot?.plansNeedFull, isTrue, reason: 'the board answered');
    _expectNeedsFull();
    expect(source.planReads, 0);
  });

  // Harm: a board that cannot be read leaves the view waiting for good instead of reading the plan.
  testWidgets('a view whose board cannot be read reads the plan all the same', (t) async {
    final source = MockPlanningSource()
      ..failure = const PlanningRefusal('PlannerUnreachable', {}, 'The planner cannot be reached.');
    source.plans['demo'] = _plan();
    final board = PlanningBoard(source, 'demo');
    addTearDown(() async {
      board.dispose();
      await t.runAsync(source.end);
    });
    await _show(t, board);
    expect(board.snapshot, isNull);
    expect(source.planReads, 1);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
  });

  // Harm: a plan answered just before the minimal installation asks the planner for its events and durations.
  testWidgets('a plan answered after the board named the minimal installation is dropped, its extras not asked', (
    t,
  ) async {
    final (source, board) = await _board(t, installation: const {'kind': 'FULL'});
    source.planGate = Completer<void>();
    await _show(t, board);
    expect(source.planReads, 1);
    source.install('demo', _minimal);
    await _wait(t);
    source.planGate!.complete();
    await _wait(t);
    _expectNeedsFull();
    expect(source.planExtrasReads, 0, reason: 'neither events nor durations are asked under the minimal installation');
  });

  group('the planner\'s installation as the screen reads it', () {
    // Harm: the planner's own answer is misread, so the full installation hides the plan.
    test('the served workflow and board name the full installation', () {
      for (final name in ['workflow.json', 'board-event.json']) {
        final json = jsonDecode(File('test/served/mock/$name').readAsStringSync()) as Map<String, dynamic>;
        final snapshot = PlanningSnapshot.from(json);
        expect(snapshot.installation, const PlanInstallation.full(), reason: name);
        expect(snapshot.plansNeedFull, isFalse, reason: name);
      }
    });

    // Harm: an older planner that names no installation hides every plan.
    test('a board that names no installation or an unknown kind is read as the full one', () {
      expect(PlanningSnapshot.from(const {'revision': 'r1'}).plansNeedFull, isFalse);
      expect(
        PlanningSnapshot.from(const {
          'revision': 'r1',
          'installation': {'kind': 'OTHER'},
        }).plansNeedFull,
        isFalse,
      );
    });

    // Harm: a change of installation the stream sends as a delta is dropped, so the view keeps the old one.
    test('a delta that names the minimal installation carries it into the board', () {
      final board = {
        ...mockPlanningBoard(),
        'revision': 'r1',
        'installation': const {'kind': 'FULL'},
      };
      final merged = PlanningJson.merged(board, 0, {
        'frame': 1,
        'after': 0,
        'before': 'r1',
        'revision': 'r2',
        'stories': const <Object?>[],
        'removedStories': const <Object?>[],
        'noStory': const <Object?>[],
        'removedIssues': const <Object?>[],
        'installation': _minimal,
      });
      expect(
        PlanningSnapshot.from(merged!).installation,
        const PlanInstallation.minimal(step: _step, command: _command),
      );
    });

    // Harm: a kind the screen does not know keeps an earlier minimal installation, so the plan stays hidden; or a read
    // that names none drops the minimal one, so the plan is asked for and refused.
    test('a later read with an unknown kind names the full installation, and one without it keeps the earlier', () {
      final minimal = PlanningSnapshot.from(const {'revision': 'r1', 'installation': _minimal});
      final unknown = PlanningSnapshot.from(const {
        'revision': 'r2',
        'installation': {'kind': 'OTHER'},
      });
      final absent = PlanningSnapshot.from(const {'revision': 'r2'});
      expect(PlanningSnapshot.keeping(unknown, minimal).installation, const PlanInstallation.full());
      expect(PlanningSnapshot.fromParts(minimal, unknown).installation, const PlanInstallation.full());
      expect(PlanningSnapshot.keeping(absent, minimal).installation, minimal.installation);
      expect(PlanningSnapshot.fromParts(minimal, absent).installation, minimal.installation);
    });

    // Harm: a delta that leaves the installation out drops the minimal one, so the plan is asked for and refused.
    test('a delta that names no installation keeps the minimal one', () {
      final board = {...mockPlanningBoard(), 'revision': 'r1', 'installation': _minimal};
      final merged = PlanningJson.merged(board, 0, {
        'frame': 1,
        'after': 0,
        'before': 'r1',
        'revision': 'r2',
        'stories': const <Object?>[],
        'removedStories': const <Object?>[],
        'noStory': const <Object?>[],
        'removedIssues': const <Object?>[],
      });
      expect(
        PlanningSnapshot.from(merged!).installation,
        const PlanInstallation.minimal(step: _step, command: _command),
      );
    });

    // Harm: a refusal of another name is taken for the installation, or the installation's refusal loses its step.
    test('only a PlansNeedFullInstallation refusal names the minimal installation', () {
      expect(
        const PlanningRefusal('PlansNeedFullInstallation', {'step': _step, 'command': _command}).installation,
        const PlanInstallation.minimal(step: _step, command: _command),
      );
      expect(const PlanningRefusal('NoPlan').installation, isNull);
    });
  });
}

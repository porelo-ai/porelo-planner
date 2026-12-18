import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/shared/client.dart';
import 'package:porelo_planning/src/shared/hooks.dart';
import 'package:porelo_planning/src/shared/http/planning_json.dart';
import 'package:porelo_planning/src/board/board_models.dart';
import 'package:porelo_planning/src/plans/plan_gantt.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';
import 'package:porelo_planning/src/plans/plan_view.dart';
import 'package:porelo_planning/src/plans/plans_need_homeserver.dart';
import 'package:porelo_planning/src/board/planning_board.dart';

import 'support/story_work_support.dart';

/// The planner's mock plan, over the mock board's own made-up stories and issues.
Map<String, dynamic> _plan() =>
    jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>;

const _missing = {'kind': 'HOMESERVER_MISSING'};

/// A board of the mock's stories whose source serves the mock plan, under [installation] where one is given.
Future<(MockPlanningSource, ProjectBoard)> _board(WidgetTester tester, {Map<String, dynamic>? installation}) async {
  final source = MockPlanningSource();
  source.boards['demo'] = {...mockPlanningBoard(), 'installation': ?installation};
  source.plans['demo'] = _plan();
  final board = ProjectBoard(source, 'demo', planner: source);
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

const _openInstallation = Key('plans-need-homeserver open');
const _notOpened = Key('plans-need-homeserver not-opened');

/// The plan view of [board] at [width], at 90 minutes into the mock plan; the same view is given another board by
/// showing it again. [host] and [provider] are the window and the board's machine.
Future<void> _show(
  WidgetTester tester,
  ProjectBoard board, {
  double width = 1600,
  PlanningHost? host,
  String provider = '',
  String? plan,
}) async {
  tester.view
    ..physicalSize = Size(width, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final start = PlanRead.from(_plan()).placements.first.start!;
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningPlanView(
          board: board,
          now: () => start.add(const Duration(minutes: 90)),
          host: host,
          provider: provider,
          plan: plan,
        ),
      ),
    ),
  );
  await _wait(tester);
}

/// The planner's refusal of a plan route without the homeserver.
const _refusal = PlanningRefusal('PlansNeedHomeserver', {'project': 'demo'}, 'Plans need the Matrix homeserver.');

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

/// The view says plans need the homeserver, names no kind of installation, no command and no package, and shows no
/// plan and no way to start one.
void _expectNeedsHomeserver() {
  expect(find.text(PlansNeedHomeserver.sentence), findsOneWidget);
  expect(find.textContaining(RegExp('minimal|full|sudo|porelo-host-collection', caseSensitive: false)), findsNothing);
  expect(find.byKey(const Key('plan-gantt')), findsNothing);
  expect(find.byKey(const Key('plan-list')), findsNothing);
  expect(find.byKey(const Key('plan-none')), findsNothing);
  expect(find.text('Start work'), findsNothing);
}

void main() {
  // Harm: without the homeserver the person sees an empty plan or an offer to start one that the planner refuses,
  // and is never told what makes plans possible.
  for (final width in [1600.0, 390.0]) {
    testWidgets('a missing homeserver is said in place of the plan, at width $width', (t) async {
      final (source, board) = await _board(t, installation: _missing);
      await _show(t, board, width: width);
      _expectNeedsHomeserver();
      expect(source.planReads, 1, reason: 'the board may be older than the installation, so the opening asks once');
      source.push('demo', source.boards['demo']!);
      await _wait(t);
      expect(source.planReads, 1, reason: 'no change of the board asks again while it says missing');
      expect(source.planExtrasReads, 0);
    });
  }

  // Harm: the person without the homeserver is left to find the window's Installation entry alone, or the
  // button opens another machine's page or the page without its Installation entry.
  for (final width in [1600.0, 390.0]) {
    testWidgets('a window with machine pages offers the Installation entry of the board\'s machine, at width $width', (
      t,
    ) async {
      final (_, board) = await _board(t, installation: _missing);
      final window = _Window();
      await _show(t, board, width: width, host: window, provider: 'workstation');
      _expectNeedsHomeserver();
      final button = find.byKey(_openInstallation);
      expect(button, findsOneWidget);
      expect(find.descendant(of: button, matching: find.text('Open the installation')), findsOneWidget);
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
    final (_, board) = await _board(t, installation: _missing);
    final hosts = <(PlanningHost?, String)>[(null, 'workstation'), (_PlainWindow(), 'workstation'), (_Window(), '')];
    for (final (host, provider) in hosts) {
      await _show(t, board, host: host, provider: provider);
      _expectNeedsHomeserver();
      expect(find.byKey(_openInstallation), findsNothing, reason: '$host for "$provider"');
    }
  });

  // Harm: a window that no longer lists the machine leaves the button's press without an answer.
  testWidgets('a window that does not open the page is said so in one line', (t) async {
    final (_, board) = await _board(t, installation: _missing);
    final window = _Window()..lists = false;
    await _show(t, board, host: window, provider: 'workstation');
    await t.tap(find.byKey(_openInstallation));
    await _wait(t);
    expect(window.opened, [('workstation', PlanningMachinePage.installation)]);
    expect(
      (find.byKey(_notOpened).evaluate().single.widget as Text).data,
      'The window no longer lists this machine, so its installation was not opened.',
    );
    _expectNeedsHomeserver();
  });

  // Harm: a planner that names the installation only in its refusal of the plan leaves the person with the refusal's
  // bare name, or with Start work.
  testWidgets('a plan read refused as needing the homeserver shows the same state', (t) async {
    final (source, board) = await _board(t);
    source.planReadError = _refusal;
    await _show(t, board);
    _expectNeedsHomeserver();
  });

  // Harm: an installation changed while the view is open leaves the old view, so the plan stays hidden after the
  // step was taken, or a plan the planner no longer keeps stays drawn.
  testWidgets('a board that names another installation changes the view both ways', (t) async {
    final (source, board) = await _board(t, installation: const {'kind': 'READY'});
    await _show(t, board);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget, reason: 'the installed homeserver draws the plan');
    expect(find.byKey(const Key('plans-need-homeserver')), findsNothing);
    final reads = source.planReads;
    source.install('demo', _missing);
    await _wait(t);
    _expectNeedsHomeserver();
    expect(source.planReads, reads, reason: 'no plan route is asked without the homeserver');
    source.install('demo', const {'kind': 'READY'});
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    expect(find.byKey(const Key('plans-need-homeserver')), findsNothing);
    expect(source.planReads, greaterThan(reads), reason: 'the plan is read anew');
  });

  // Harm: a refusal read while the board still named the homeserver installed leaves the notice for good, so the plan
  // never shows again after the step was taken.
  testWidgets('a refusal the board does not back can be read again, and the plan then shows', (t) async {
    final (source, board) = await _board(t, installation: const {'kind': 'READY'});
    source.planReadError = _refusal;
    await _show(t, board);
    _expectNeedsHomeserver();
    source.planReadError = null;
    await t.tap(find.byKey(const Key('plan-read-again')));
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    expect(find.byKey(const Key('plans-need-homeserver')), findsNothing);
  });

  // Harm: the board tells the installation only with its next change, so the person who installed the homeserver and
  // comes back is told it is missing until something else changes on the board.
  testWidgets('a board that still says missing is overruled by the person\'s own read', (t) async {
    final (source, board) = await _board(t, installation: _missing);
    source.planReadError = _refusal;
    await _show(t, board);
    await t.tap(find.byKey(const Key('plan-read-again')));
    await _wait(t);
    expect(source.planReads, 2, reason: 'the person\'s read asks the planner, after the opening\'s');
    _expectNeedsHomeserver();
    // The planner has the homeserver now; no change of the board tells the view.
    source.planReadError = null;
    source.boards['demo'] = {
      ...source.boards['demo']!,
      'installation': const {'kind': 'READY'},
    };
    await t.tap(find.byKey(const Key('plan-read-again')));
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    expect(find.byKey(const Key('plans-need-homeserver')), findsNothing);
  });

  // Harm: the homeserver was installed since the board was read, and a new draft, or the project's plan, opens as
  // if it were still missing until the person reads again.
  testWidgets('a draft or plan opened on a board from before the installation is shown without reading again', (
    t,
  ) async {
    final (source, board) = await _board(t, installation: _missing);
    // The planner has the homeserver now; no change of the board tells the window.
    source.boards['demo'] = {
      ...source.boards['demo']!,
      'installation': const {'kind': 'READY'},
    };
    final draft = (await t.runAsync(() => source.createDraft('demo', const [])))!;
    expect(board.snapshot!.plansNeedHomeserver, isTrue, reason: 'the board is the one from before');
    await _show(t, board);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget, reason: 'the project\'s plan is drawn');
    await _show(t, board, plan: draft.id);
    expect(find.byKey(const Key('plans-need-homeserver')), findsNothing);
    expect(find.byKey(const Key('plan-draft-view')), findsOneWidget);
    expect(find.byKey(const Key('plan-draft-add')), findsOneWidget, reason: 'the draft can be worked on');
  });

  // Harm: the homeserver was taken out while a draft is open, and the draft stays drawn as if it could be worked on,
  // or its refusal is never said.
  testWidgets('a draft open when the homeserver is taken out says so at its next read', (t) async {
    final (source, board) = await _board(t, installation: const {'kind': 'READY'});
    final draft = (await t.runAsync(() => source.createDraft('demo', const [])))!;
    await _show(t, board, plan: draft.id);
    expect(find.byKey(const Key('plan-draft-view')), findsOneWidget);
    final reads = source.planReads;
    source.boards['demo'] = {...source.boards['demo']!, 'installation': _missing};
    await t.tap(find.byKey(const Key('plan-draft-delete')));
    await settle(t);
    await t.tap(find.byKey(const Key('plan-draft-delete-sure')));
    await _wait(t);
    _expectNeedsHomeserver();
    expect(source.planReads, reads, reason: 'the draft\'s own answer says it');
    source.boards['demo'] = {
      ...source.boards['demo']!,
      'installation': const {'kind': 'READY'},
    };
    await t.tap(find.byKey(const Key('plan-read-again')));
    await _wait(t);
    expect(find.byKey(const Key('plan-draft-view')), findsOneWidget, reason: 'the draft is shown again');
  });

  // Harm: a second press while the first read is still under way is lost, so the notice stays though the homeserver
  // is there.
  testWidgets('the person\'s read asked while one runs still asks the planner after it', (t) async {
    final (source, board) = await _board(t, installation: _missing);
    final gate = Completer<void>();
    source
      ..planReadError = _refusal
      ..planGate = gate;
    await _show(t, board);
    await t.tap(find.byKey(const Key('plan-read-again')));
    await _wait(t);
    await t.tap(find.byKey(const Key('plan-read-again')));
    await _wait(t);
    expect(source.planReads, 1, reason: 'one read at a time');
    source
      ..planReadError = null
      ..planGate = null
      ..boards['demo'] = {
        ...source.boards['demo']!,
        'installation': const {'kind': 'READY'},
      };
    gate.complete();
    await _wait(t);
    expect(source.planReads, 2);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
  });

  // Harm: a plan from before the homeserver was taken away is drawn again as if it stood, once a later read fails for
  // another reason.
  testWidgets('a plan refused for the homeserver is not shown again when the planner is out of reach', (t) async {
    final (source, board) = await _board(t, installation: const {'kind': 'READY'});
    await _show(t, board);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    source.planReadError = _refusal;
    source.install('demo', const {'kind': 'UNREADABLE', 'reason': 'porelod did not answer'});
    await _wait(t);
    _expectNeedsHomeserver();
    source
      ..planReadError = null
      ..planUnreachable = true;
    await t.tap(find.byKey(const Key('plan-read-again')));
    await _wait(t);
    expect(find.byKey(const Key('plans-need-homeserver')), findsNothing);
    expect(find.byKey(const Key('plan-gantt')), findsNothing, reason: 'the plan from before is not drawn');
  });

  // Harm: an old refusal keeps the notice after the board names the homeserver again, while the plan is read.
  testWidgets('a refusal is dropped once the board names the homeserver missing and then there', (t) async {
    final (source, board) = await _board(t, installation: const {'kind': 'READY'});
    source.planReadError = _refusal;
    await _show(t, board);
    _expectNeedsHomeserver();
    source.install('demo', _missing);
    await _wait(t);
    _expectNeedsHomeserver();
    source
      ..planReadError = null
      ..planGate = Completer<void>();
    source.install('demo', const {'kind': 'READY'});
    await _wait(t);
    expect(
      find.byKey(const Key('plans-need-homeserver')),
      findsNothing,
      reason: 'the refusal is not shown while it reads',
    );
    source.planGate!.complete();
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
  });

  // Harm: a plan and its open step from before the homeserver was missing flash back when it returns.
  testWidgets('a plan and its open step are dropped without the homeserver, not shown again', (t) async {
    final (source, board) = await _board(t, installation: const {'kind': 'READY'});
    await _show(t, board);
    await _openFirstBar(t);
    source.install('demo', _missing);
    await _wait(t);
    _expectNeedsHomeserver();
    expect(find.byKey(const Key('plan-panel')), findsNothing);
    source.planGate = Completer<void>();
    source.install('demo', const {'kind': 'READY'});
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsNothing, reason: 'the old plan is not shown while it reads');
    expect(find.byKey(const Key('plan-panel')), findsNothing, reason: 'the old step is not shown while it reads');
    expect(find.byKey(const Key('plans-need-homeserver')), findsNothing);
    source.planGate!.complete();
    await _wait(t);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget, reason: 'the plan read anew is drawn');
    expect(find.byKey(const Key('plan-panel')), findsNothing, reason: 'no step was opened since');
  });

  // Harm: a view given another board keeps the first board's installation, so that board's plan is never read.
  testWidgets('a view given another board reads its plan once that board names the homeserver installed', (t) async {
    final (_, first) = await _board(t, installation: const {'kind': 'READY'});
    await _show(t, first);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    final (other, second) = await _board(t, installation: _missing);
    await _show(t, second);
    _expectNeedsHomeserver();
    expect(other.planReads, 1, reason: 'the opening asks once');
    other.install('demo', const {'kind': 'READY'});
    await _wait(t);
    expect(other.planReads, 2, reason: 'the other board at the same revision names another installation');
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
  });

  // Harm: a view opened before the board's first answer asks the planner a plan route it refuses.
  testWidgets('a view opened before the board answers waits for the installation it names', (t) async {
    final source = MockPlanningSource()..boardGate = Completer<void>();
    source.boards['demo'] = {...mockPlanningBoard(), 'installation': _missing};
    source.plans['demo'] = _plan();
    final board = ProjectBoard(source, 'demo', planner: source);
    addTearDown(() async {
      board.dispose();
      await t.runAsync(source.end);
    });
    await _show(t, board);
    expect(board.snapshot, isNull, reason: 'the view opens before the board answers');
    expect(source.planReads, 0);
    source.boardGate!.complete();
    await _wait(t);
    expect(board.snapshot?.plansNeedHomeserver, isTrue, reason: 'the board answered');
    _expectNeedsHomeserver();
    expect(source.planReads, 0);
  });

  // Harm: a board that cannot be read leaves the view waiting for good instead of reading the plan.
  testWidgets('a view whose board cannot be read reads the plan all the same', (t) async {
    final source = MockPlanningSource()
      ..failure = const PlanningRefusal('PlannerUnreachable', {}, 'The planner cannot be reached.');
    source.plans['demo'] = _plan();
    final board = ProjectBoard(source, 'demo', planner: source);
    addTearDown(() async {
      board.dispose();
      await t.runAsync(source.end);
    });
    await _show(t, board);
    expect(board.snapshot, isNull);
    expect(source.planReads, 1);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
  });

  // Harm: a plan answered just before the homeserver is missing asks the planner for its events and durations.
  testWidgets('a plan answered after the board named the homeserver missing is dropped, its extras not asked', (
    t,
  ) async {
    final (source, board) = await _board(t, installation: const {'kind': 'READY'});
    source.planGate = Completer<void>();
    await _show(t, board);
    expect(source.planReads, 1);
    source.install('demo', _missing);
    await _wait(t);
    source.planGate!.complete();
    await _wait(t);
    _expectNeedsHomeserver();
    expect(source.planExtrasReads, 0, reason: 'neither events nor durations are asked without the homeserver');
  });

  group('the planner\'s installation as the screen reads it', () {
    // Harm: the planner's own answer is misread, so an installed homeserver hides the plan.
    test('the served workflow and board name the homeserver installed', () {
      for (final name in ['workflow.json', 'board-event.json']) {
        final json = jsonDecode(File('test/served/mock/$name').readAsStringSync()) as Map<String, dynamic>;
        final snapshot = BoardSnapshot.from(json);
        expect(snapshot.installation, const MachineInstallation.ready(), reason: name);
        expect(snapshot.plansNeedHomeserver, isFalse, reason: name);
      }
    });

    // Harm: an older planner that names no installation hides every plan.
    test('a board that names no installation or an unknown kind hides no plan', () {
      expect(BoardSnapshot.from(const {'revision': 'r1'}).plansNeedHomeserver, isFalse);
      expect(
        BoardSnapshot.from(const {
          'revision': 'r1',
          'installation': {'kind': 'OTHER'},
        }).plansNeedHomeserver,
        isFalse,
      );
    });

    // Harm: a change of installation the stream sends as a delta is dropped, so the view keeps the old one.
    test('a delta that names the homeserver missing carries it into the board', () {
      final board = {
        ...mockPlanningBoard(),
        'revision': 'r1',
        'installation': const {'kind': 'READY'},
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
        'installation': _missing,
      });
      expect(BoardSnapshot.from(merged!).installation, const MachineInstallation.homeserverMissing());
    });

    // Harm: a kind the screen does not know keeps an earlier missing homeserver, so the plan stays hidden; or a read
    // that names none drops the missing one, so the plan is asked for and refused.
    test('a later read with an unknown kind names the homeserver installed, and one without it keeps the earlier', () {
      final missing = BoardSnapshot.from(const {'revision': 'r1', 'installation': _missing});
      final unknown = BoardSnapshot.from(const {
        'revision': 'r2',
        'installation': {'kind': 'OTHER'},
      });
      final absent = BoardSnapshot.from(const {'revision': 'r2'});
      expect(BoardSnapshot.keeping(unknown, missing).installation, const MachineInstallation.ready());
      expect(BoardSnapshot.fromParts(missing, unknown).installation, const MachineInstallation.ready());
      expect(BoardSnapshot.keeping(absent, missing).installation, missing.installation);
      expect(BoardSnapshot.fromParts(missing, absent).installation, missing.installation);
    });

    // Harm: a delta that leaves the installation out drops the missing one, so the plan is asked for and refused.
    test('a delta that names no installation keeps the missing one', () {
      final board = {...mockPlanningBoard(), 'revision': 'r1', 'installation': _missing};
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
      expect(BoardSnapshot.from(merged!).installation, const MachineInstallation.homeserverMissing());
    });

    // Harm: a refusal of another name hides the plans behind the homeserver's notice.
    test('only a PlansNeedHomeserver refusal says the homeserver is missing', () {
      expect(_refusal.plansNeedHomeserver, isTrue);
      expect(const PlanningRefusal('NoPlan').plansNeedHomeserver, isFalse);
    });
  });
}

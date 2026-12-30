import 'package:flutter/foundation.dart' show ValueListenable;

import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/whole_answers.dart';

/// A source whose every watch the test holds and feeds.
class _Source extends Fake implements TrackerSource, PlannerSource {
  @override
  ValueListenable<WorkRead?> watchWork(String project) => noRuns;

  @override
  ValueListenable<WorkRulesRead?> watchRules(String project) => noRules;

  final watches = <StreamController<BoardSnapshot>>[];
  int refreshes = 0;

  @override
  Future<String?> refreshProject(String project) {
    refreshes++;
    return Completer<String>().future;
  }

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    final watch = StreamController<BoardSnapshot>(sync: true);
    watches.add(watch);
    return watch.stream;
  }

  @override
  Future<BoardSnapshot> planningWorkflow(String project) async => _board(locked: false);
}

/// A window that opens the vault when the test answers.
class _Window extends Fake implements PlanningHost, PlanningVaultUnlock {
  final calls = <String>[];
  final answers = <Completer<bool>>[];

  @override
  Future<bool> unlockVault({required String provider}) {
    calls.add(provider);
    final answer = Completer<bool>();
    answers.add(answer);
    return answer.future;
  }
}

/// A window that cannot open a vault.
class _PlainWindow extends Fake implements PlanningHost {}

BoardSnapshot _board({required bool locked}) => boardRead({
  'revision': 'r1',
  'states': [
    {'name': 'Ready', 'kind': 'WAITING'},
  ],
  'phases': [
    {
      'name': 'Work',
      'states': ['Ready'],
    },
  ],
  'faults': <String>[],
  // A whole board names its workflow and stories, and says the vault locked only while it is.
  if (locked) 'vaultLocked': true,
  'stories': [
    {'id': 'S1', 'state': 'Ready', 'title': 'A story', 'priority': 'High'},
  ],
});

const _offer = Key('vault-unlock-offer');

(_Source, ProjectBoard) _watched({required bool locked}) {
  final source = _Source();
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  addTearDown(board.dispose);
  source.watches.single.add(_board(locked: locked));
  return (source, board);
}

Future<void> _show(WidgetTester tester, ProjectBoard board, PlanningHost host) => tester.pumpWidget(
  MaterialApp(
    home: Scaffold(
      body: VaultUnlockOffer(board: board, host: host, provider: 'workstation'),
    ),
  ),
);

void main() {
  // Harm: a board read while the vault is locked shown as current, with no way to open the vault from it.
  testWidgets('a locked vault is said, naming the machine, and the window is asked to open it', (tester) async {
    final (source, board) = _watched(locked: true);
    final window = _Window();
    await _show(tester, board, window);

    expect(board.snapshot?.vaultLocked, isTrue, reason: 'the board keeps what the planner said');
    expect(find.textContaining('The Porelo-Vault on workstation is locked'), findsOne);
    await tester.tap(find.byKey(_offer));
    await tester.pump();
    expect(window.calls, ['workstation'], reason: 'the window is asked for that machine');

    window.answers.single.complete(true);
    await tester.pump();
    expect(find.byKey(const Key('vault-unlock-opened')), findsOne);
    expect(source.refreshes, 0, reason: 'the planner reads again by itself; the screen asks it nothing');
  });

  // Harm: a vault locked again after an unlock told as open, with no way to open it again.
  testWidgets('a vault locked again after an unlock is offered the unlock anew', (tester) async {
    final (source, board) = _watched(locked: true);
    final window = _Window();
    await _show(tester, board, window);
    await tester.tap(find.byKey(_offer));
    await tester.pump();
    window.answers.single.complete(true);
    await tester.pump();
    expect(find.byKey(const Key('vault-unlock-opened')), findsOne);

    source.watches.single.add(_board(locked: false));
    await tester.pump();
    expect(find.byKey(_offer), findsNothing, reason: 'the vault is open');
    source.watches.single.add(_board(locked: true));
    await tester.pump();
    expect(find.byKey(_offer), findsOne, reason: 'locked again, the unlock is offered again');
    expect(find.byKey(const Key('vault-unlock-opened')), findsNothing);
  });

  // Harm: an offer the window cannot keep, or one shown while the vault is open.
  testWidgets('an open vault, or a window without the hook, is offered nothing', (tester) async {
    final (_, open) = _watched(locked: false);
    await _show(tester, open, _Window());
    expect(find.byKey(_offer), findsNothing, reason: 'the vault is open');

    final (_, locked) = _watched(locked: true);
    await _show(tester, locked, _PlainWindow());
    expect(find.byKey(_offer), findsNothing, reason: 'the window cannot open a vault');
  });

  // Harm: a refused save while the vault is locked told as a broken store, with nothing to do.
  testWidgets('a VaultLocked refusal is offered the unlock too', (tester) async {
    final source = _Source();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(board.dispose);
    source.watches.single.addError(
      const PlanningRefusal('VaultLocked', {'project': 'demo', 'retryAfter': 30}, 'The Porelo-Vault is locked'),
    );
    await _show(tester, board, _Window());
    expect(find.byKey(_offer), findsOne);
  });
}

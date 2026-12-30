import 'package:flutter/foundation.dart' show ValueListenable;

import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectWorkReply;
import 'package:porelo_planning/src/plans/plan_held_line.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/fake_planning.dart';

/// A source the board reads nothing from.
class _Source extends Fake implements TrackerSource, PlannerSource {
  @override
  ValueListenable<WorkRead?> watchWork(String project) => noRuns;

  @override
  ValueListenable<WorkRulesRead?> watchRules(String project) => noRules;

  @override
  Stream<BoardSnapshot> watchStories(String project) => StreamController<BoardSnapshot>().stream;
}

/// A window that opens a machine's page.
class _Window extends Fake implements PlanningHost, PlanningMachinePage {
  final opened = <String>[];

  /// Whether the window lists the machine.
  bool lists = true;

  @override
  bool openMachinePage({required String provider, String? section}) {
    expect(section, isNull, reason: 'a hold is lifted on the machine\'s page as it opens');
    if (lists) opened.add(provider);
    return lists;
  }
}

/// A window that opens no machine's page.
class _PlainWindow extends Fake implements PlanningHost {}

ProjectWorkReply _read(List<Map<String, dynamic>> held, {String? placedAt}) =>
    ProjectWorkReply.fromJson({'runs': <Object>[], 'needsYou': <Object>[], 'planHeld': held, 'placedAt': ?placedAt});

Map<String, dynamic> _startsHeld(List<Map<String, dynamic>> holds) => {
  'code': 'STARTS_HELD',
  'text': 'The account\'s unattended starts are held.',
  'holds': holds,
};

const _emergency = {
  'kind': 'emergency',
  'id': 'e1',
  'since': '2026-12-01T08:00:00Z',
  'by': 'person:cli',
  'liftable': true,
};

const _host = {
  'kind': 'host',
  'id': 'h1',
  'by': 'host:porelo-host',
  'reasons': ['lock', 'down'],
  'liftable': false,
};

const _restart = {'kind': 'restart', 'id': 'r1', 'since': '2026-12-01T08:00:00Z', 'liftable': true};

const _open = Key('plan-held-open-machine');

Future<ValueNotifier<ProjectWorkState>> _show(
  WidgetTester tester,
  PlanningHost host,
  ProjectWorkReply read, {
  void Function(String agent)? signIn,
}) async {
  final board = ProjectBoard(_Source(), 'demo');
  addTearDown(board.dispose);
  final work = ValueNotifier<ProjectWorkState>(ProjectWorkKnown(read));
  addTearDown(work.dispose);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanHeldLine(board: board, host: host, provider: 'workstation', work: work, signIn: signIn),
      ),
    ),
  );
  return work;
}

void main() {
  // Harm: a plan held by an emergency stop shows nothing, so the person waits for work that never starts.
  testWidgets('an emergency hold is said with who set it and opens the machine\'s page to lift it', (tester) async {
    final window = _Window();
    final work = await _show(
      tester,
      window,
      _read([
        _startsHeld([_emergency]),
      ]),
    );

    expect(find.byKey(const Key('plan-held-STARTS_HELD')), findsOne, reason: 'the reason is said');
    expect(find.textContaining('emergency since'), findsOne, reason: 'the hold by its kind and since');
    expect(find.textContaining('by person:cli'), findsOne, reason: 'and who set it');
    await tester.tap(find.byKey(_open));
    await tester.pump();
    expect(window.opened, ['workstation'], reason: 'the machine\'s page is opened, where the hold is lifted');

    work.value = ProjectWorkKnown(_read(const []));
    await tester.pump();
    expect(find.byKey(const Key('plan-held-line')), findsNothing, reason: 'after the lift the line is gone');
  });

  // Harm: a host's hold offered as one the person lifts, so the person is sent to a lift that cannot work.
  testWidgets('a host hold is said as the host\'s with its reasons and offers no lift', (tester) async {
    await _show(
      tester,
      _Window(),
      _read([
        _startsHeld([_host]),
      ]),
    );

    expect(find.textContaining('(lock, down)'), findsOne, reason: 'the host\'s reasons');
    expect(find.textContaining('only the host lifts it'), findsOne, reason: 'said to be the host\'s');
    expect(find.byKey(_open), findsNothing, reason: 'no way to a lift that cannot work');
  });

  // Harm: after a restart of the machine the plan stands still and nothing says why or how it goes on.
  testWidgets('Porelo\'s restart hold is said with the way to lift it and opens the machine\'s page', (tester) async {
    final window = _Window();
    await _show(
      tester,
      window,
      _read([
        _startsHeld([_restart, _emergency]),
      ]),
    );

    expect(find.textContaining('restart since'), findsOne, reason: 'the hold by its kind and since');
    expect(find.textContaining('porelo lift restart'), findsOne, reason: 'and how it is lifted');
    expect(find.textContaining('emergency since'), findsOne, reason: 'beside the person\'s own stop');
    await tester.tap(find.byKey(_open));
    expect(window.opened, ['workstation'], reason: 'the machine\'s page is opened, where the hold is lifted');
  });

  // Harm: a chat out of reach is told as a plan that stands still, though its other tasks start.
  testWidgets('a chat out of reach is said in Porelo\'s words and not as a plan that starts nothing', (tester) async {
    const words = 'The chat plan-a1 cannot be reached, so the plan\'s new tasks wait: no answer.';
    await _show(
      tester,
      _PlainWindow(),
      _read([
        {'code': 'CONVERSATION_UNREACHABLE', 'text': words, 'holds': <Object>[]},
      ]),
    );

    expect(find.text(words), findsOne);
    expect(find.textContaining('starts nothing'), findsNothing);
  });

  // Harm: a plan whose standing tasks go on is told as one that starts nothing, where only its chat is missing.
  testWidgets('a function not offered is said in the planner\'s words alone', (tester) async {
    const words = 'This machine\'s Porelo does not offer what the work needs: Messaging.';
    await _show(
      tester,
      _PlainWindow(),
      _read([
        {'code': 'FUNCTION_NOT_OFFERED', 'text': words, 'holds': <Object>[]},
      ]),
    );

    expect(find.text(words), findsOne);
    expect(find.textContaining('starts nothing'), findsNothing);
  });

  // Harm: a plan whose tasks work on is told as one that stands still, for a shortage that passes.
  testWidgets('a wait for memory is said in Porelo\'s words alone', (tester) async {
    const words = 'You may use 32 GB, 30 GB are in use, 2 GB are free.';
    await _show(
      tester,
      _PlainWindow(),
      _read([
        {'code': 'MEMORY_SHORT', 'text': words, 'holds': <Object>[]},
      ]),
    );

    expect(find.text(words), findsOne);
    expect(find.textContaining('starts nothing'), findsNothing);
  });

  // Harm: starts wait for a sign-in and the person finds no way to it, or signs in the wrong agent.
  testWidgets('each agent some starts wait for has its own sign-in', (tester) async {
    final asked = <String>[];
    await _show(
      tester,
      _PlainWindow(),
      _read([
        for (final agent in ['claude', 'codex'])
          {
            'code': 'SIGN_IN_NEEDED',
            'text': 'The agent $agent has no sign-in here.',
            'holds': <Object>[],
            'agent': agent,
          },
      ]),
      signIn: asked.add,
    );
    expect(tester.takeException(), isNull, reason: 'two reasons of one code stand side by side');
    expect(find.textContaining('starts nothing'), findsNothing, reason: 'other agents go on');
    await tester.tap(find.text('Sign in to codex'));
    expect(asked, ['codex']);
  });

  // Harm: a reason why nothing starts left out, so the person looks for the wrong one.
  testWidgets('every reason is shown, a locked vault with the time of the placements it rests on', (tester) async {
    await _show(
      tester,
      _PlainWindow(),
      _read([
        _startsHeld([_emergency]),
        {'code': 'VAULT_LOCKED', 'text': 'The Porelo-Vault is locked.', 'holds': <Object>[]},
        {'code': 'USAGE_REACHED', 'text': 'The agents\' usage limit is reached.', 'holds': <Object>[]},
        {'code': 'NO_DEPUTY', 'text': 'Its deputy is not running.', 'holds': <Object>[]},
        {'code': 'RECORDS_UNREAD', 'text': 'Porelo\'s task records are not read yet.', 'holds': <Object>[]},
      ], placedAt: '2026-12-01T08:30:00Z'),
    );

    for (final code in ['STARTS_HELD', 'VAULT_LOCKED', 'USAGE_REACHED', 'NO_DEPUTY', 'RECORDS_UNREAD']) {
      expect(find.byKey(Key('plan-held-$code')), findsOne, reason: '$code is shown');
    }
    expect(find.byKey(const Key('plan-held-placed-at')), findsOne, reason: 'the placements\' time is said');
    expect(find.byKey(_open), findsNothing, reason: 'a window without the machine\'s page offers no way there');
  });

  // Harm: a machine the window no longer lists opened silently as nothing, so the person thinks the hold was lifted.
  testWidgets('a machine the window does not list is said, not opened', (tester) async {
    final window = _Window()..lists = false;
    await _show(
      tester,
      window,
      _read([
        _startsHeld([_emergency]),
      ]),
    );

    await tester.tap(find.byKey(_open));
    await tester.pump();
    expect(find.byKey(const Key('plan-held-not-opened')), findsOne, reason: 'said that nothing was opened');
    expect(
      find.text('The window no longer lists this board\'s machine, so its page was not opened.'),
      findsOne,
      reason: 'said as the board\'s machine, never by the planner\'s service name',
    );
    expect(
      find.textContaining('lists no machine workstation'),
      findsNothing,
      reason: 'no machine named by its provider',
    );
  });
}

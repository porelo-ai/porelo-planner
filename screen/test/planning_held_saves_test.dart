import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show HeldSave;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart' show mockVersionedStories;
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';
import 'support/whole_answers.dart';

const _window = '11111111-1111-4111-8111-111111111111';
const _halted = '22222222-2222-4222-8222-222222222222';
const _elsewhere = '33333333-3333-4333-8333-333333333333';

Map<String, dynamic> _command(String save, int at, String target, String state, String reason, String subject) => {
  'id': '$save/$at',
  'kind': 'WRITE',
  'target': target,
  'state': state,
  'reason': reason,
  'subject': subject,
};

/// A window's refused save, a halted run's and one kept from another branch.
List<Map<String, dynamic>> _held() => [
  {
    'id': _window,
    'saves': [_window],
    'reason': 'I2 was changed elsewhere since it was read.',
    'changes': [
      {'target': 'I2', 'field': 'state', 'now': 'Ready', 'nowAt': '2026-05-06T07:08:09Z', 'saved': 'Building'},
    ],
    'tries': [
      {'at': '2026-05-06T07:10:00Z', 'result': 'REFUSED', 'reason': 'I2 was changed elsewhere since it was read.'},
    ],
    'settledByMaker': false,
    'earlier': false,
    'resendable': true,
    'commands': [
      _command(_window, 0, 'I1', 'DONE', 'NONE', ''),
      _command(_window, 1, 'I2', 'REFUSED', 'Changed', 'I2'),
    ],
  },
  {
    'id': _halted,
    'saves': [_halted],
    'reason': 'Only part of the save may have been written to S1.',
    'changes': [
      {'target': 'S1', 'field': 'state', 'saved': 'Done'},
    ],
    'tries': [
      {
        'at': '2026-05-06T07:10:00Z',
        'result': 'REFUSED',
        'reason': 'Only part of the save may have been written to S1.',
      },
    ],
    'settledByMaker': true,
    'earlier': false,
    'resendable': false,
    'commands': [_command(_halted, 0, 'S1', 'HELD', 'PartlySaved', 'S1')],
  },
  {
    'id': _elsewhere,
    'saves': [_elsewhere],
    'reason': 'S2 was changed elsewhere since it was read.',
    'changes': [
      {'target': 'S2', 'field': 'state', 'saved': 'Done'},
    ],
    'tries': [
      {'at': '2026-05-06T07:10:00Z', 'result': 'REFUSED', 'reason': 'S2 was changed elsewhere since it was read.'},
    ],
    'settledByMaker': false,
    'earlier': true,
    'resendable': false,
    'repository': 'git@example.org:a/old.git',
    'branch': 'planning',
    'commands': [_command(_elsewhere, 0, 'S2', 'HELD', 'Changed', 'S2')],
  },
];

/// A source whose watch tells the whole board, its held saves among them, as the planner's stream does, and that
/// resends and drops a held save by taking it off the board.
class _Source extends FakePlanningSource {
  _Source(super.board);

  final resent = <String>[];
  final dropped = <String>[];
  final _whole = StreamController<BoardSnapshot>.broadcast();

  BoardSnapshot _snapshot() => boardRead({...board, 'stories': mockVersionedStories(board)});

  /// The planner's board with [held] as its held saves, as its stream tells a new one.
  void hold(List<Map<String, dynamic>> held) {
    board = {...board, 'heldSaves': held};
    _whole.add(_snapshot());
  }

  void _without(String save, String revision) {
    board = {
      ...board,
      'revision': revision,
      'heldSaves': [
        for (final held in (board['heldSaves'] as List).cast<Map<String, dynamic>>())
          if (held['id'] != save) held,
      ],
    };
    _whole.add(_snapshot());
  }

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    late final StreamController<BoardSnapshot> replies;
    StreamSubscription<BoardSnapshot>? changes;
    replies = StreamController<BoardSnapshot>(
      onListen: () {
        replies.add(_snapshot());
        changes = _whole.stream.listen(replies.add);
      },
      onCancel: () => changes?.cancel(),
    );
    return replies.stream;
  }

  @override
  Future<String> resendSave(String project, String save) async {
    resent.add(save);
    _without(save, 'r2');
    return 'r2';
  }

  @override
  Future<void> dropSave(String project, String save) async {
    dropped.add(save);
    _without(save, board['revision'] as String);
  }

  @override
  Future<void> close() async {
    await _whole.close();
    await super.close();
  }
}

void main() {
  // Harm: the person cannot see a save the planner keeps for them, cannot act on it, or is offered to resend a save
  // the planner never writes here, a halted run's or one kept from another branch.
  testWidgets('held saves show with Resend and Drop', (tester) async {
    _desktop(tester);
    final source = _Source({...smallBoard(), 'heldSaves': _held()});
    final client = FakePlanningClient([provider('local', source)]);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await source.close();
    });
    final board = plans.boards.sources.single;
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: BoardHeldSavesView(board: board)),
      ),
    );
    await settle(tester);

    expect(
      find.textContaining(RegExp(r'^Held saves \(\d+\) · demo$')),
      findsOneWidget,
      reason: 'the section of Needs you',
    );
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-command $_window/1'))).data,
      'I2 · refused · Changed: I2',
      reason: 'each target with its state and reason',
    );
    expect(
      find.byKey(const Key('held-save-command $_window/0')),
      findsNothing,
      reason: 'a command written already is not still to be saved',
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-written $_window'))).data,
      '1 of its 2 parts is saved already.',
    );
    expect(
      find.text('Kept from git@example.org:a/old.git on planning; it is never written here.'),
      findsOneWidget,
      reason: 'where a save from elsewhere was to be written',
    );
    expect(find.byKey(const Key('held-save-resend $_window')), findsOneWidget, reason: 'a window\'s save is resent');
    expect(find.byKey(const Key('held-save-resend $_halted')), findsNothing, reason: 'a halted run\'s is not');
    expect(find.byKey(const Key('held-save-resend $_elsewhere')), findsNothing, reason: 'one from elsewhere is not');
    for (final save in [_window, _halted, _elsewhere]) {
      expect(find.byKey(Key('held-save-drop $save')), findsOneWidget, reason: 'every save can be dropped');
    }

    await tester.tap(find.byKey(const Key('held-save-resend $_window')));
    await settle(tester);
    expect(source.resent, [_window], reason: 'resent once');
    expect(find.byKey(const Key('held-save $_window')), findsNothing, reason: 'gone once the board no longer holds it');

    await tester.tap(find.byKey(const Key('held-save-drop $_halted')));
    await settle(tester);
    expect(source.dropped, [_halted], reason: 'dropped');
    expect(find.byKey(const Key('held-save $_halted')), findsNothing, reason: 'gone once dropped');
    expect(find.byKey(const Key('held-save $_elsewhere')), findsOneWidget, reason: 'the other stays');
  });

  // Harm: two machines hold the same project, and the person resends or drops a save without seeing which machine's
  // planner it reaches.
  testWidgets('held saves of a machine name it in their title', (tester) async {
    final source = _Source({...smallBoard(), 'heldSaves': _held()});
    final client = FakePlanningClient([provider('local', source)]);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await source.close();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: BoardHeldSavesView(board: plans.boards.sources.single, machine: 'laptop'),
        ),
      ),
    );
    await settle(tester);

    expect(
      find.textContaining(RegExp(r'^Held saves \(\d+\) · demo on laptop$')),
      findsOneWidget,
      reason: 'the machine whose planner acts',
    );
  });

  // Harm: a save kept from another repository or branch is offered for a resend the planner never writes here.
  test('a save kept from elsewhere is never resendable, whatever the board says', () {
    final save = HeldSave.fromJson({..._held().last, 'resendable': true});

    expect(save.mayResend, isFalse, reason: 'only this source\'s saves are resent');
  });

  // Harm: a save the person opens shows neither what it would change from the value last read, nor GitHub's own answer
  // and request id, nor its tries, so the person cannot judge it or quote it to GitHub; or Copy gives less than shown.
  testWidgets('a held save opens in place with its change, answer, request id and tries, and copies them', (
    tester,
  ) async {
    final copied = _copies(tester);
    final held = {
      ..._held().first,
      'changes': [
        {'target': 'I2', 'field': 'state', 'now': 'Ready', 'nowAt': '2026-05-06T07:08:09Z', 'saved': 'Building'},
        {'target': 'I2', 'field': 'plan', 'saved': 'The plan.'},
      ],
      'answer': {'status': 502, 'text': 'Server Error', 'requestId': 'C0DE:1234'},
      'tries': [
        {'at': '2026-05-06T07:00:00Z', 'result': 'REFUSED', 'reason': 'The server could not be reached.'},
        {
          'at': '2026-05-06T07:10:00Z',
          'result': 'HELD',
          'reason': 'The server could not be reached.',
          'answer': {'status': 502, 'text': 'Server Error', 'requestId': 'C0DE:1234'},
        },
      ],
    };
    final source = await _shown(tester, [held]);

    expect(find.byKey(const Key('held-save-details $_window')), findsNothing, reason: 'closed at first');
    expect(find.text('Changed on GitHub'), findsOneWidget, reason: 'why, on the card');
    expect(find.text('2 tries'), findsOneWidget, reason: 'how often, on the card');
    expect(find.byKey(const Key('held-save-resend $_window')), findsOneWidget, reason: 'Resend on the closed line');
    expect(find.byKey(const Key('held-save-drop $_window')), findsOneWidget, reason: 'Drop on the closed line');

    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);

    String text(String key) => tester.widget<Text>(find.byKey(Key(key))).data!;
    expect(
      [text('held-save-field $_window 0'), text('held-save-before $_window 0'), text('held-save-after $_window 0')],
      ['Status', 'Ready', 'Building'],
      reason: 'from the value last read',
    );
    expect(text('held-save-read $_window 0'), startsWith('Status of I2 last read on GitHub '));
    expect(
      [text('held-save-field $_window 1'), text('held-save-before $_window 1'), text('held-save-after $_window 1')],
      ['Plan', 'not read', 'The plan.'],
    );
    expect(
      find.byKey(const Key('held-save-read $_window 1')),
      findsNothing,
      reason: 'a value never read names no time',
    );
    expect(text('held-save-why $_window'), 'I2 was changed elsewhere since it was read.');
    expect(
      tester.widget<SelectableText>(find.byKey(const Key('held-save-answer $_window'))).data,
      'HTTP 502 · Server Error',
      reason: 'GitHub\'s answer word for word',
    );
    expect(tester.widget<SelectableText>(find.byKey(const Key('held-save-request $_window'))).data, 'C0DE:1234');
    expect(
      tester.widget<SelectableText>(find.byKey(const Key('held-save-try $_window 0'))).data,
      endsWith(' · saved on the board · refused'),
      reason: 'every try',
    );
    expect(
      tester.widget<SelectableText>(find.byKey(const Key('held-save-try $_window 1'))).data,
      endsWith(' · resent · held'),
      reason: 'a try past the line\'s saves is a resend',
    );

    await tester.tap(find.byKey(const Key('held-save-copy-request $_window')));
    await tester.tap(find.byKey(const Key('held-save-copy $_window')));
    await settle(tester);
    expect(copied.first, 'C0DE:1234', reason: 'the request id alone');
    expect(
      copied.last.split('\n'),
      containsAll([
        'Held saves · demo',
        'A save made on the board.',
        'Why: I2 was changed elsewhere since it was read.',
        'Saves: $_window',
        'Change: I2 state: Ready to Building (last read on GitHub 2026-05-06T07:08:09.000Z)',
        'Change: I2 plan: not read to The plan.',
        'Answer: HTTP 502 · Server Error',
        'Request id: C0DE:1234',
        'Try: 2026-05-06T07:00:00.000Z · REFUSED · The server could not be reached.',
        'Try: 2026-05-06T07:10:00.000Z · HELD · The server could not be reached. · HTTP 502 · Server Error',
        'Command: I2 · refused · Changed: I2',
      ]),
      reason: 'the whole record',
    );

    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);
    expect(find.byKey(const Key('held-save-details $_window')), findsNothing, reason: 'closed again');
    expect(source.resent, isEmpty);
  });

  // Harm: the person waits for GitHub to answer and resends a save that is refused each time, since the item changed.
  testWidgets('a save refused for a changed item says that resending it is refused again', (tester) async {
    await _shown(tester, [
      {..._held().first, 'ending': 'REFUSED'},
    ]);
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);

    final help = tester.widget<Text>(find.byKey(const Key('held-save-help $_window'))).data!;
    expect(help, contains('so it is refused again while that change stands'));
    expect(help, contains('make the change anew on the item as it stands now'));
    expect(help, isNot(contains('once GitHub answers again')));
  });

  // Harm: on a tracker of another name the person is told to resend a save that is refused each time, since the advice
  // hung on the words a person reads; or reads the name of a forge the project does not use.
  for (final (tracker, name) in [
    ({'kind': 'adapter', 'adapter': 'acme', 'displayName': 'Acme Forge'}, 'Acme Forge'),
    ({'kind': 'adapter', 'adapter': 'acme'}, 'acme'),
  ]) {
    for (final reason in ['Changed', 'StaleRevision']) {
      testWidgets('a save refused as $reason on $name says that resending it is refused again', (tester) async {
        final held = _held().first;
        await _shown(tester, [
          {
            ...held,
            'ending': 'REFUSED',
            'commands': [
              for (final command in (held['commands'] as List).cast<Map<String, dynamic>>())
                command['state'] == 'REFUSED' ? {...command, 'reason': reason} : command,
            ],
          },
        ], tracker: tracker);
        await tester.tap(find.byKey(const Key('held-save-open $_window')));
        await settle(tester);

        expect(find.text('Changed on $name'), findsOneWidget, reason: 'the tracker by its own name');
        final help = tester.widget<Text>(find.byKey(const Key('held-save-help $_window'))).data!;
        expect(help, startsWith('The item was changed on $name after you made this save.'));
        expect(help, contains('so it is refused again while that change stands'));
        expect(find.textContaining('GitHub'), findsNothing, reason: 'no forge the project does not use');
      });
    }
  }

  // Harm: the person is told to check the issue and try again, for a save that can never pass.
  testWidgets('a save refused for what it would write says that sending it again cannot pass', (tester) async {
    final held = _held().first;
    await _shown(tester, [
      {
        ...held,
        'ending': 'REFUSED',
        'resendable': false,
        'commands': [
          for (final command in (held['commands'] as List).cast<Map<String, dynamic>>())
            command['state'] == 'REFUSED' ? {...command, 'reason': 'NotSavable'} : command,
        ],
      },
    ]);
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);

    final help = tester.widget<Text>(find.byKey(const Key('held-save-help $_window'))).data!;
    expect(help, contains('sending it again cannot pass'));
  });

  // Harm: the person cannot tell which of two items is the save's, so it is made a third time or the wrong one is kept.
  testWidgets('a save two items read like names both and says what to do', (tester) async {
    final held = {
      ..._held().first,
      'ending': 'HELD',
      'matches': ['example-lib#31', 'example-lib#32'],
    };
    final copied = _copies(tester);
    await _shown(tester, [held]);
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);

    String text(String key) => tester.widget<Text>(find.byKey(Key(key))).data!;
    expect(text('held-save-matches $_window'), 'These read like it on GitHub: example-lib#31, example-lib#32');
    expect(text('held-save-help $_window'), contains('drop the save'));
    await tester.tap(find.byKey(const Key('held-save-copy $_window')));
    await settle(tester);
    expect(copied.last, contains('example-lib#31, example-lib#32'));
  });

  // Harm: one broken call over several items reads as if every one of them failed, or as several tries.
  testWidgets('one try over several commands names how each ended', (tester) async {
    final held = {
      ..._held().first,
      'ending': 'UNKNOWN',
      'tries': [
        {
          'at': '2026-05-06T07:00:00Z',
          'result': 'HELD',
          'reason': 'The server could not be reached.',
          'outcomes': [
            {'command': '$_window/0', 'target': 'I1', 'ending': 'SAVED'},
            {'command': '$_window/1', 'target': 'I2', 'ending': 'UNKNOWN'},
            {'command': '$_window/2', 'target': 'I3', 'ending': 'UNKNOWN'},
          ],
        },
      ],
    };
    await _shown(tester, [held]);
    expect(find.text('1 try'), findsOneWidget);
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);
    expect(
      tester.widget<SelectableText>(find.byKey(const Key('held-save-try $_window 0'))).data,
      endsWith(' · held · saved: I1 · may be written: I2, I3'),
    );
  });

  // Harm: a fault of the planner's own reads as a rule that forbids the change, so nobody looks into it.
  testWidgets('a save that failed unexpectedly shows the kind of the failure on its card', (tester) async {
    final held = {
      ..._held().first,
      'ending': 'HELD',
      'commands': [
        {
          'id': '$_window/0',
          'kind': 'WRITE',
          'target': 'I2',
          'state': 'HELD',
          'reason': 'NotOffered',
          'ending': 'HELD',
          'failure': 'IllegalStateException',
          'subject': '',
        },
      ],
    };
    await _shown(tester, [held]);
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-chip $_window reason'))).data,
      'Failed: IllegalStateException',
    );
  });

  // Harm: a folded line that hides how many saves and tries it holds, resends each save, or closes under the person
  // when a newer save folds in.
  testWidgets('a folded line names its saves and tries, stays open as a save folds in, and resends once', (
    tester,
  ) async {
    const older = '44444444-4444-4444-8444-444444444444';
    const newest = '55555555-5555-4555-8555-555555555555';
    Map<String, dynamic> line(String id, List<String> saves, int tries) => {
      ..._held().first,
      'id': id,
      'saves': saves,
      'tries': [
        for (var at = 0; at < tries; at++)
          {'at': '2026-05-06T07:0$at:00Z', 'result': 'REFUSED', 'reason': 'The server could not be reached.'},
      ],
    };
    final source = await _shown(tester, [
      line(_window, [older, _window], 3),
    ]);

    expect(find.text('3 tries, same change'), findsOneWidget);
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);
    expect(tester.widget<Text>(find.byKey(const Key('held-save-fold $_window'))).data, startsWith('Two saves'));
    expect(find.text('Resend all (1)'), findsOneWidget, reason: 'one line, sent once');
    source.hold([
      line(newest, [older, _window, newest], 4),
    ]);
    await settle(tester);
    expect(find.byKey(const Key('held-save-details $newest')), findsOneWidget, reason: 'still open');
    expect(find.text('4 tries, same change'), findsOneWidget);

    await tester.tap(find.byKey(const Key('held-save-resend $newest')));
    await settle(tester);
    expect(source.resent, [newest], reason: 'the newest, once');
  });

  // Harm: a line whose folded saves are not known is dropped or resent, leaving older saves held unseen; or a line
  // tried more often than the planner sends tries for claims an exact count.
  testWidgets('a line with an unreadable list of saves offers no Resend or Drop, and a long one no exact count', (
    tester,
  ) async {
    await _shown(tester, [
      {..._held().first, 'saves': <dynamic>[]},
      {
        ..._held()[1],
        'tries': [
          for (var at = 0; at < 1000; at++) {'at': '2026-05-06T07:00:00Z', 'result': 'REFUSED', 'reason': 'x'},
        ],
      },
    ]);

    expect(find.byKey(const Key('held-save-unreadable $_window')), findsOneWidget, reason: 'it says so');
    expect(find.byKey(const Key('held-save-resend $_window')), findsNothing);
    expect(find.byKey(const Key('held-save-drop $_window')), findsNothing);
    expect(find.text('1000 or more tries'), findsOneWidget);
  });

  // Harm: a line tried hundreds of times builds a widget per try when opened, so the window stalls, and shows the
  // oldest tries first, where the person looks for the newest.
  testWidgets('a line tried hundreds of times opens on its newest tries, shows all on request, and copies all', (
    tester,
  ) async {
    _desktop(tester);
    final copied = _copies(tester);
    Finder tried(int at) => find.byKey(Key('held-save-try $_window $at'));
    await _shown(tester, [
      {
        ..._held().first,
        'tries': [
          for (var at = 0; at < 300; at++) {'at': '2026-05-06T07:00:00Z', 'result': 'REFUSED', 'reason': 'try $at'},
        ],
      },
    ]);
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);

    expect(tried(299), findsOneWidget, reason: 'the newest first');
    expect(tried(280), findsOneWidget, reason: 'the newest twenty');
    expect(tried(279), findsNothing, reason: 'no more at first');
    expect(tried(0), findsNothing);
    expect(tester.getTopLeft(tried(299)).dy, lessThan(tester.getTopLeft(tried(298)).dy), reason: 'newest above older');

    await tester.tap(find.byKey(const Key('held-save-tries-all $_window')));
    await settle(tester);
    expect(find.text('Show all 300 tries'), findsNothing, reason: 'the button is spent');
    expect(tried(299), findsOneWidget, reason: 'the newest still first');
    expect(tried(0), findsNothing, reason: 'built lazily, not one widget per try');
    expect(find.byType(SelectableText).evaluate().length, lessThan(100));

    await tester.tap(find.byKey(const Key('held-save-copy $_window')));
    await settle(tester);
    expect(
      copied.last.split('\n').where((line) => line.startsWith('Try: ')).length,
      300,
      reason: 'Copy all details carries every try',
    );
  });

  // Harm: a line that comes back held after it left shows every try at once, or one line's Show all opens another.
  testWidgets('Show all is forgotten with its line, and one line\'s Show all leaves another at its newest twenty', (
    tester,
  ) async {
    List<Map<String, dynamic>> tried(Map<String, dynamic> line) => [
      {
        ...line,
        'tries': [
          for (var at = 0; at < 300; at++) {'at': '2026-05-06T07:00:00Z', 'result': 'REFUSED', 'reason': 'try $at'},
        ],
      },
    ];
    final long = tried(_held().first).single;
    final other = tried(_held()[1]).single;
    final source = await _shown(tester, [long, other]);
    Finder at(String save, int n) => find.byKey(Key('held-save-try $save $n'));
    for (final save in [_window, _halted]) {
      await tester.tap(find.byKey(Key('held-save-open $save')));
      await settle(tester);
    }

    await tester.tap(find.byKey(const Key('held-save-tries-all $_window')));
    await settle(tester);
    expect(find.byKey(const Key('held-save-tries $_window')), findsOneWidget);
    expect(at(_halted, 280), findsOneWidget);
    expect(at(_halted, 279), findsNothing, reason: 'the other line stays at its newest twenty');
    expect(find.byKey(const Key('held-save-tries-all $_halted')), findsOneWidget);

    source.hold([other]);
    await settle(tester);
    source.hold([long, other]);
    await settle(tester);
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);
    expect(at(_window, 280), findsOneWidget);
    expect(at(_window, 279), findsNothing, reason: 'back at its newest twenty');
    expect(find.byKey(const Key('held-save-tries-all $_window')), findsOneWidget, reason: 'with its button again');
    expect(find.byKey(const Key('held-save-tries $_window')), findsNothing);
  });

  // Harm: the list of every try is taller than a small window, or its scroll hands over to the page, so the person
  // cannot reach the tries below it.
  testWidgets('the list of every try fits a small window and keeps its own scroll', (tester) async {
    await _shown(tester, [
      {
        ..._held().first,
        'tries': [
          for (var at = 0; at < 300; at++) {'at': '2026-05-06T07:00:00Z', 'result': 'REFUSED', 'reason': 'try $at'},
        ],
      },
    ]);
    tester.view.physicalSize = const Size(1400, 300);
    await settle(tester);
    for (final key in [const Key('held-save-open $_window'), const Key('held-save-tries-all $_window')]) {
      await tester.ensureVisible(find.byKey(key));
      await tester.tap(find.byKey(key));
      await settle(tester);
    }

    final list = find.byKey(const Key('held-save-tries $_window'));
    expect(tester.getSize(list).height, lessThanOrEqualTo(150), reason: 'half the window at most');
    expect(
      tester.widget<ListView>(find.descendant(of: list, matching: find.byType(ListView))).physics,
      isA<ClampingScrollPhysics>(),
    );
  });

  // Harm: after Show all the list shows fewer tries than before the press, and nothing tells that more lie in it.
  testWidgets('the list of every try shows at least the twenty tries shown before, with its scrollbar shown', (
    tester,
  ) async {
    await _shown(tester, [
      {
        ..._held().first,
        'tries': [
          for (var at = 0; at < 300; at++) {'at': '2026-05-06T07:00:00Z', 'result': 'REFUSED', 'reason': 'try $at'},
        ],
      },
    ]);
    tester.view.physicalSize = const Size(1280, 800);
    await settle(tester);
    for (final key in [const Key('held-save-open $_window'), const Key('held-save-tries-all $_window')]) {
      await tester.ensureVisible(find.byKey(key));
      await tester.tap(find.byKey(key));
      await settle(tester);
    }

    final list = find.byKey(const Key('held-save-tries $_window'));
    final box = tester.getRect(list);
    final inside = [
      for (var at = 299; at >= 0; at--)
        if (find.byKey(Key('held-save-try $_window $at')).evaluate().isNotEmpty)
          if (tester.getRect(find.byKey(Key('held-save-try $_window $at'))) case final row
              when row.top >= box.top - 0.5 && row.bottom <= box.bottom + 0.5)
            at,
    ];
    expect(inside.length, greaterThanOrEqualTo(20), reason: 'the twenty tries shown before the press fit the box');
    final scrollbar = find.descendant(of: list, matching: find.byType(Scrollbar));
    expect(scrollbar, findsOneWidget, reason: 'the list has a scrollbar');
    expect(tester.widget<Scrollbar>(scrollbar).thumbVisibility, isTrue, reason: 'its thumb shows more tries lie below');
  });

  // Harm: a person at the keyboard presses Show all and the focus falls to nothing, and a screen reader does not say
  // that all the tries follow.
  testWidgets('Show all by keyboard moves focus to the first try and names the list', (tester) async {
    final semantics = tester.ensureSemantics();
    await _shown(tester, [
      {
        ..._held().first,
        'tries': [
          for (var at = 0; at < 300; at++) {'at': '2026-05-06T07:00:00Z', 'result': 'REFUSED', 'reason': 'try $at'},
        ],
      },
    ]);
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);

    Focus.of(tester.element(find.text('Show all 300 tries'))).requestFocus();
    await tester.pump();
    await tester.sendKeyEvent(LogicalKeyboardKey.enter);
    await settle(tester);

    expect(find.text('Show all 300 tries'), findsNothing, reason: 'the button was pressed');
    final first = find.descendant(
      of: find.byKey(const Key('held-save-try $_window 299')),
      matching: find.byType(EditableText),
    );
    expect(tester.widget<EditableText>(first).focusNode.hasPrimaryFocus, isTrue, reason: 'on the newest try');
    expect(find.bySemanticsLabel(RegExp('^All 300 tries')), findsOneWidget);
    semantics.dispose();
  });

  // Harm: a short list of tries hides behind a button, or a button names tries that are all shown.
  testWidgets('a line with few tries shows them all with no Show all', (tester) async {
    _desktop(tester);
    await _shown(tester, [
      {
        ..._held().first,
        'tries': [
          for (var at = 0; at < 20; at++) {'at': '2026-05-06T07:00:00Z', 'result': 'REFUSED', 'reason': 'x'},
        ],
      },
    ]);
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);

    expect(find.byKey(Key('held-save-try $_window 0')), findsOneWidget);
    expect(find.byKey(const Key('held-save-tries-all $_window')), findsNothing);
  });

  // Harm: the window's kept row shows held saves with other words than the live view, without their details or Copy,
  // or offers a Resend or Drop that reaches no planner.
  testWidgets('kept held saves show the same lines, details and Copy, without Resend or Drop', (tester) async {
    _desktop(tester);
    final copied = _copies(tester);
    final saves = [
      for (final held in _held())
        HeldSave.fromJson({
          ...held,
          'answer': {'status': 409, 'text': 'Conflict', 'requestId': 'C0DE:9'},
        }),
    ];
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: BoardKeptHeldSavesView(saves: saves, project: 'demo', tracker: 'GitHub', machine: 'laptop'),
          ),
        ),
      ),
    );

    expect(find.byKey(const Key('held-saves-kept demo')), findsOneWidget);
    expect(
      find.textContaining(RegExp(r'^Held saves \(\d+\) · demo on laptop$')),
      findsOneWidget,
      reason: 'the same title',
    );
    for (final save in saves) {
      expect(find.byKey(Key('held-save ${save.id}')), findsOneWidget, reason: 'every line');
      expect(find.byKey(Key('held-save-resend ${save.id}')), findsNothing, reason: 'no Resend');
      expect(find.byKey(Key('held-save-drop ${save.id}')), findsNothing, reason: 'no Drop');
    }
    expect(find.text('Status to Building'), findsOneWidget, reason: 'the live view\'s words');

    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await tester.pump();
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-command $_window/1'))).data,
      'I2 · refused · Changed: I2',
      reason: 'the same details',
    );
    expect(
      tester.widget<SelectableText>(find.byKey(const Key('held-save-answer $_window'))).data,
      'HTTP 409 · Conflict',
    );
    await tester.tap(find.byKey(const Key('held-save-copy-request $_window')));
    await tester.tap(find.byKey(const Key('held-save-copy $_window')));
    await tester.pump();
    expect(copied, [
      'C0DE:9',
      planningHeldSaveDetails(saves.first, project: 'demo', tracker: 'GitHub', machine: 'laptop'),
    ], reason: 'Copy as in the live view');
    expect(copied.last, startsWith('Held saves · demo on laptop\nA save made on the board.\n'));
  });

  // Harm: an empty kept row takes room in the window.
  testWidgets('no kept held saves show nothing', (tester) async {
    await tester.pumpWidget(
      const MaterialApp(
        home: Scaffold(
          body: BoardKeptHeldSavesView(saves: [], project: 'demo', tracker: 'GitHub'),
        ),
      ),
    );

    expect(find.byKey(const Key('held-saves-kept demo')), findsNothing);
  });

  // Harm: GitHub's words run together where it broke its lines, or a direction or control character hides or reorders
  // what the person reads, or Copy gives other characters than the screen shows.
  testWidgets('GitHub\'s words keep their breaks apart, and nothing hidden is shown or copied', (tester) async {
    final copied = _copies(tester);
    const answer = {'status': 404, 'text': 'Not Found\nSee\u202e docs\tnow', 'requestId': 'C0DE\u202e:1\n2'};
    await _shown(tester, [
      {
        ..._held().first,
        'changes': [
          {
            'target': 'I2',
            'field': 'state',
            'now': 'Re\u202eady',
            'nowAt': '2026-05-06T07:08:09Z',
            'saved': 'Bu\u0007ilding',
          },
        ],
        'answer': answer,
        'tries': [
          {'at': '2026-05-06T07:10:00Z', 'result': 'HELD', 'reason': 'Un\u202ereachable.', 'answer': answer},
        ],
      },
    ]);
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);

    expect(
      tester.widget<SelectableText>(find.byKey(const Key('held-save-answer $_window'))).data,
      'HTTP 404 · Not Found See docs now',
    );
    expect(tester.widget<SelectableText>(find.byKey(const Key('held-save-request $_window'))).data, 'C0DE:1 2');
    expect(tester.widget<Text>(find.byKey(const Key('held-save-before $_window 0'))).data, 'Ready');
    expect(tester.widget<Text>(find.byKey(const Key('held-save-after $_window 0'))).data, 'Building');

    await tester.tap(find.byKey(const Key('held-save-copy-request $_window')));
    await tester.tap(find.byKey(const Key('held-save-copy $_window')));
    await settle(tester);
    expect(copied.first, 'C0DE:1 2', reason: 'what is shown');
    expect(
      copied.last.split('\n'),
      containsAll([
        'Answer: HTTP 404 · Not Found See docs now',
        'Request id: C0DE:1 2',
        'Change: I2 state: Ready to Building (last read on GitHub 2026-05-06T07:08:09.000Z)',
      ]),
    );
    expect(copied.join(), isNot(matches(RegExp('[\u202e\u0007\t]'))), reason: 'nothing hidden copied');
  });

  // Harm: a line resent or dropped and held again later opens by itself, as if the person had opened it.
  testWidgets('a line gone from the board opens closed when it is held again', (tester) async {
    final source = await _shown(tester, _held());
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);

    source.hold(_held().skip(1).toList());
    await settle(tester);
    source.hold(_held());
    await settle(tester);

    expect(find.byKey(const Key('held-save $_window')), findsOneWidget);
    expect(find.byKey(const Key('held-save-details $_window')), findsNothing, reason: 'closed');
  });

  // Harm: a screen reader names neither which save the Details control opens, nor whether it is open.
  testWidgets('the Details control names its targets and whether it is open', (tester) async {
    final semantics = tester.ensureSemantics();
    await _shown(tester, _held());
    final details = find.bySemanticsLabel(RegExp('^Details of I2'));

    expect(tester.getSemantics(details), isSemantics(hasExpandedState: true, isExpanded: false));
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);
    expect(tester.getSemantics(details), isSemantics(hasExpandedState: true, isExpanded: true));
    semantics.dispose();
  });

  // Harm: a caller other than the view resends or drops a line whose folded saves are not known, leaving older saves
  // held unseen.
  testWidgets('the board neither resends nor drops a line whose saves cannot be read', (tester) async {
    final source = _Source({
      ...smallBoard(),
      'heldSaves': [
        {..._held().first, 'saves': <dynamic>[]},
      ],
    });
    final client = FakePlanningClient([provider('local', source)]);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await source.close();
    });
    final board = plans.boards.sources.single;
    await settle(tester);

    expect(await board.resendSave(_window), isFalse);
    expect(await board.dropSave(_window), isFalse);
    expect(source.resent, isEmpty);
    expect(source.dropped, isEmpty);
    expect(board.actionProblem, contains('cannot be read'));
  });

  // Harm: the read-only view tells the person Resend and Drop are withheld for one line, as if the others had them.
  testWidgets('a kept line whose saves cannot be read says only that', (tester) async {
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: BoardKeptHeldSavesView(
            saves: [
              HeldSave.fromJson({..._held().first, 'saves': <dynamic>[]}),
            ],
            project: 'demo',
            tracker: 'GitHub',
          ),
        ),
      ),
    );

    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-unreadable $_window'))).data,
      'The planner\'s list of the saves in this line cannot be read.',
    );
  });

  // Harm: the person resends a save the work has carried on past and sets the issue back, or Resend all does so.
  testWidgets('a save that would move an issue back says so, offers Drop first and is left out of Resend all', (
    tester,
  ) async {
    final back = {
      ..._held().first,
      'changes': [
        {
          'target': 'I2',
          'field': 'state',
          'now': 'Review',
          'nowAt': '2026-05-06T07:08:09Z',
          'saved': 'Building',
          'movesBack': true,
        },
        {'target': 'S1', 'field': 'priority', 'now': 'High', 'nowAt': '2026-05-06T07:08:09Z', 'saved': 'Low'},
      ],
    };
    const plain = '44444444-4444-4444-8444-444444444444';
    final ahead = {
      ..._held().first,
      'id': plain,
      'saves': [plain],
      'commands': [_command(plain, 0, 'I3', 'REFUSED', 'Changed', 'I3')],
      'changes': [
        {'target': 'I3', 'field': 'state', 'now': 'Ready', 'nowAt': '2026-05-06T07:08:09Z', 'saved': 'Building'},
      ],
    };
    final source = await _shown(tester, [back, ahead]);

    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-moves-back $_window I2'))).data,
      'Resending would move I2 back from Review to Building.',
      reason: 'the move back in words',
    );
    expect(find.byKey(const Key('held-save-moves-back $plain I3')), findsNothing, reason: 'a save still ahead says no');
    expect(
      find.descendant(of: find.byKey(const Key('held-save-resend $_window')), matching: find.text('Resend anyway')),
      findsOne,
      reason: 'Resend stays, quiet',
    );
    expect(
      tester.widget(find.byKey(const Key('held-save-drop $_window'))),
      isA<FilledButton>(),
      reason: 'Drop is its step',
    );
    expect(tester.widget(find.byKey(const Key('held-save-drop $plain'))), isA<TextButton>(), reason: 'as before');
    expect(
      find.descendant(of: find.byKey(const Key('held-save-resend $plain')), matching: find.text('Resend')),
      findsOne,
    );
    expect(find.text('Resend all (1)'), findsOne, reason: 'Resend all leaves the move back out');
    await tester.tap(find.byKey(const Key('held-save-open $_window')));
    await settle(tester);
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-help $_window'))).data,
      startsWith('The issue stands past this save, '),
      reason: 'said of where the issue stands, whoever moved it there',
    );

    await tester.tap(find.byKey(const Key('held-saves-resend-all demo')));
    await settle(tester);
    expect(source.resent, [plain], reason: 'only the save still ahead is resent');
  });

  // Harm: a held new issue whose write GitHub did not confirm reads 'It changes no field the board names', and the
  // person resends it at once, or by Resend all, and the issue stands twice.
  testWidgets('a held create names what it makes and asks before it is sent again', (tester) async {
    const create = '55555555-5555-4555-8555-555555555555';
    const story = '66666666-6666-4666-8666-666666666666';
    final made = {
      'id': create,
      'saves': [create],
      'reason': 'The tracker did not say whether example-lib got the new item; sending it again may make a second one.',
      'changes': <dynamic>[],
      'tries': [
        {'at': '2026-05-06T07:10:00Z', 'result': 'HELD', 'reason': 'Only part of the save may have been written.'},
      ],
      'settledByMaker': false,
      'earlier': false,
      'resendable': true,
      'commands': [
        {
          ..._command(create, 0, 'example-lib', 'HELD', 'PartlySaved', 'example-lib'),
          'kind': 'CREATE_ISSUE',
          'creates': {
            'title': 'Read the board in parallel',
            'outcomeKnown': false,
            'standing': {
              'id': 'example-lib#12',
              'title': 'Read the board in parallel',
              'link': 'https://github.com/example/example-lib/issues/12',
            },
          },
        },
      ],
    };
    final idea = {
      ...made,
      'id': story,
      'saves': [story],
      'tries': [
        {'at': '2026-05-06T07:10:00Z', 'result': 'REFUSED', 'reason': 'The tracker could not be reached.'},
      ],
      'commands': [
        {
          ..._command(story, 0, 'demo', 'REFUSED', 'Unreachable', ''),
          'kind': 'CREATE_IDEA',
          'creates': {
            'title': 'A faster board',
            'issues': ['Read in parallel', 'Cache the pages'],
            'outcomeKnown': true,
          },
        },
      ],
    };
    final source = await _shown(tester, [made, idea]);

    expect(find.text('New issue: Read the board in parallel'), findsOne, reason: 'titled by what it makes');
    expect(find.text('New story: A faster board'), findsOne);
    expect(find.text('Resend all (1)'), findsOne, reason: 'Resend all leaves the create that may stand out');
    await tester.tap(find.byKey(const Key('held-save-open $create')));
    await tester.tap(find.byKey(const Key('held-save-open $story')));
    await settle(tester);
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-creates $create/0'))).data,
      'Creates the issue "Read the board in parallel" in example-lib.',
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-creates-unknown $create/0'))).data,
      'Whether the last try created it is not known.',
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-creates-standing $create/0'))).data,
      'Already standing under this title: example-lib#12 Read the board in parallel',
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-creates $story/0'))).data,
      'Creates the story "A faster board" in demo.',
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-creates-issues $story/0'))).data,
      'With the issues: Read in parallel; Cache the pages.',
    );
    expect(find.byKey(const Key('held-save-creates-unknown $story/0')), findsNothing, reason: 'its outcome is known');
    expect(find.text('It changes no field the board names.'), findsNothing);
    expect(find.text('On GitHub now'), findsNothing, reason: 'no field table without a field');
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-help $create'))).data,
      'Look on GitHub first whether the new item stands. If it does, drop the save; if it does not, resend it.',
    );

    await tester.tap(find.byKey(const Key('held-save-resend $create')));
    await settle(tester);
    expect(find.text('Send the new item again?'), findsOne, reason: 'asked first');
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-resend-warning'))).data,
      'The tracker did not say whether the last try made it, so it may already stand; sending it again may make a '
      'second one.',
    );
    expect(find.byKey(const Key('held-save-resend-standing example-lib#12')), findsOne, reason: 'the item named');
    await tester.tap(find.byKey(const Key('held-save-resend-cancel $create')));
    await settle(tester);
    expect(source.resent, isEmpty, reason: 'Cancel sends nothing');
    expect(find.byKey(const Key('held-save $create')), findsOne, reason: 'and keeps the save');

    await tester.tap(find.byKey(const Key('held-save-resend $create')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('held-save-resend-confirm $create')));
    await settle(tester);
    expect(source.resent, [create], reason: 'Send again resends once');

    await tester.tap(find.byKey(const Key('held-save-resend $story')));
    await settle(tester);
    expect(find.text('Send the new item again?'), findsNothing, reason: 'a create whose outcome is known is not asked');
    expect(source.resent, [create, story]);
  });

  // Harm: a held removal's card names no file, so the person drops or resends it without knowing which one it takes out.
  testWidgets('a held removal of a file names the file in its title', (tester) async {
    const removal = '88888888-8888-4888-8888-888888888888';
    const unread = '99999999-9999-4999-8999-999999999999';
    Map<String, dynamic> held(String id, Map<String, dynamic> read) => {
      'id': id,
      'saves': [id],
      'reason': 'I2 was changed elsewhere since it was read.',
      'changes': [
        {'target': 'I2', 'field': 'attachment', ...read},
      ],
      'tries': <dynamic>[],
      'settledByMaker': false,
      'earlier': false,
      'resendable': true,
      'commands': [_command(id, 0, 'I2', 'REFUSED', 'Changed', 'I2')],
    };
    await _shown(tester, [
      held(removal, {'now': 'plan.png', 'nowAt': '2026-05-06T07:08:09Z'}),
      held(unread, {}),
    ]);

    String title(String id) => tester.widget<Text>(find.byKey(Key('held-save-title $id'))).data!;
    expect(title(removal), 'Attachment plan.png removed');
    expect(title(unread), 'Attachment removed', reason: 'where no board was read, no file is known');
  });

  // Harm: a held labels correction reads 'A save made on the board' and 'It changes no field the board names', so the
  // person cannot tell what it would write, where it came from or whether the planner still tries it.
  testWidgets('a held labels correction says what it changes, where it came from and when it was last tried', (
    tester,
  ) async {
    const labels = '77777777-7777-4777-8777-777777777777';
    final held = {
      'id': labels,
      'saves': [labels],
      'reason': 'Only part of the save may have been written to porelo-project.',
      'changes': <dynamic>[],
      'tries': [
        {'at': '2026-05-06T07:10:00Z', 'result': 'HELD', 'reason': 'Only part of the save may have been written.'},
        {'at': '2026-05-06T08:20:00Z', 'result': 'HELD', 'reason': 'Only part of the save may have been written.'},
      ],
      'settledByMaker': false,
      'earlier': false,
      'resendable': true,
      'commands': [
        {..._command(labels, 0, 'porelo-project', 'HELD', 'PartlySaved', 'porelo-project'), 'kind': 'CORRECT_LABELS'},
      ],
    };
    await _shown(tester, [held]);

    expect(tester.widget<Text>(find.byKey(const Key('held-save-title $labels'))).data, 'Labels of porelo-project');
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-source $labels'))).data,
      'A correction of the labels of porelo-project, asked from its warning on the board.',
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-last-tried $labels'))).data,
      'Last tried ${planningLocalTime('2026-05-06T08:20:00.000Z')}.',
      reason: 'its newest try',
    );
    expect(find.text('A save made on the board.'), findsNothing);
    await tester.tap(find.byKey(const Key('held-save-open $labels')));
    await settle(tester);
    expect(
      tester.widget<Text>(find.byKey(const Key('held-save-labels $labels/0'))).data,
      'Corrects the labels of porelo-project to the planner\'s labels.',
    );
    expect(find.text('It changes no field the board names.'), findsNothing);
  });
}

/// A desktop window's room, so that every card's details lie on the test's screen.
void _desktop(WidgetTester tester) {
  tester.view.physicalSize = const Size(1400, 2400);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
}

Future<_Source> _shown(
  WidgetTester tester,
  List<Map<String, dynamic>> held, {
  Map<String, dynamic> tracker = gitHubTracker,
}) async {
  _desktop(tester);
  final source = _Source({...smallBoard(), 'tracker': tracker, 'heldSaves': held});
  final client = FakePlanningClient([provider('local', source)]);
  final plans = MachinePlans(client);
  addTearDown(() async {
    plans.dispose();
    client.dispose();
    await source.close();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(child: BoardHeldSavesView(board: plans.boards.sources.single)),
      ),
    ),
  );
  await settle(tester);
  return source;
}

List<String> _copies(WidgetTester tester) {
  final copied = <String>[];
  tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
    if (call.method == 'Clipboard.setData') copied.add((call.arguments as Map)['text'] as String);
    return null;
  });
  addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, null));
  return copied;
}

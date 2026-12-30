import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectWorkReply;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/held_starts.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/served_story_work.dart';
import 'support/whole_answers.dart';

/// The first task of a served order for [issues], by the offer [offer].
Map<String, dynamic> _task(String offer, List<String> issues) => {
  ...(servedOrder()['tasks'] as List).first as Map<String, dynamic>,
  'offer': offer,
  'issues': issues,
  'agent': 'claude',
};

/// A project's work with one start held back for [reason], or for what holds the plan where null.
Map<String, dynamic> _held({String? reason, String issue = 'acme/billing#21'}) => {
  'runs': [
    {
      'story': 'ST1',
      'run': 'r1',
      'since': '2030-01-15T08:00:00Z',
      'tasks': <Object>[],
      'keysWanted': 1,
      'held': [
        {
          'group': 'g',
          'lane': 'l',
          'task': _task('o1', [issue]),
          if (reason != null) ...{'reason': 'LANE_BUSY', 'reasonText': reason},
        },
      ],
    },
  ],
  'needsYou': <Object>[],
  'planHeld': [
    {'code': 'VAULT_LOCKED', 'text': 'The Porelo-Vault is locked.', 'holds': <Object>[]},
  ],
};

String _named(String issue) => 'the issue $issue';

List<(String, String, String, String, String?)> _said(Iterable<BlockHeldStart> starts) => [
  for (final start in starts) (start.project, start.title, start.agent, start.callerKey, start.waitsFor),
];

void main() {
  // Harm: a start that waits stands nowhere among the machine's tasks, or without what it waits for.
  for (final (name, reason, words) in [
    ('its own reason', 'Waits for its agent\'s lane.', 'waits for its agent\'s lane.'),
    ('another sentence', 'The plan does not place it.', 'waits: The plan does not place it.'),
    ('what holds the plan', null, 'waits: The Porelo-Vault is locked.'),
  ]) {
    test('a start held back is told with $name', () {
      final held = heldStartsOf('demo', ProjectWorkReply.fromJson(_held(reason: reason)), issueNamed: _named);
      expect(_said(held), [('demo', 'the issue acme/billing#21', 'claude', 'o1', words)]);
      expect(held.single.refusal, isNull);
    });
  }

  // Harm: a start that waits for a sign-in stands nowhere on Tasks, or without the way to sign in.
  test('an agent whose starts wait for its sign-in is told once, to be signed in', () {
    final held = heldStartsOf(
      'demo',
      ProjectWorkReply.fromJson({
        'runs': <Object>[],
        'needsYou': <Object>[],
        'planHeld': [
          {'code': 'SIGN_IN_NEEDED', 'text': 'Not signed in.', 'holds': <Object>[], 'agent': 'claude'},
          {'code': 'VAULT_LOCKED', 'text': 'The Porelo-Vault is locked.', 'holds': <Object>[]},
        ],
      }),
      issueNamed: _named,
    );
    expect(_said(held), [('demo', 'Starts of this agent', 'claude', '', 'waits for the sign-in')]);
    expect(held.single.signInNeeded, isTrue);
  });

  // Harm: a refused start reads as one that waits, or a stop that was refused as a start.
  test('a refused start is told with its refusal, and nothing else that was refused', () {
    Map<String, dynamic> issue(String id, String reason, String refusal) => wholeIssue({
      'issue': id,
      'reason': reason,
      'startRefusal': {
        'name': refusal,
        'parameters': {'agent': 'claude'},
        'detail': '',
      },
    });
    final held = heldStartsOf(
      'demo',
      ProjectWorkReply.fromJson({
        'runs': <Object>[],
        'needsYou': <Object>[],
        'stories': [
          {
            'story': 'ST1',
            'resavable': <String>[],
            'work': wholeRun({
              ...servedWork(),
              'starts': [
                _task('o1', ['acme/billing#21']),
              ],
              'issues': [
                issue('acme/billing#21', 'START_REFUSED', 'SignInNeeded'),
                issue('acme/billing#22', 'STOP_HELD', 'HoldsWork'),
              ],
            }),
          },
        ],
      }),
      issueNamed: _named,
    );
    expect(_said(held), [('demo', 'the issue acme/billing#21', 'claude', 'o1', null)]);
    expect(
      [held.single.refusal, held.single.parameters],
      [
        'SignInNeeded',
        {'agent': 'claude'},
      ],
    );
  });

  // Harm: the window is told the same again on every change, or keeps starts of a planner that is gone.
  test('the window is told on a change alone, and of none at the end', () async {
    final source = MockPlanningSource();
    final issue = [
      for (final story in (source.board('demo')['stories'] as List).cast<Map<String, dynamic>>())
        ...(story['issues'] as List).cast<Map<String, dynamic>>(),
    ].first;
    final client = MockPlanningClient.of(source);
    final plans = MachinePlans(client);
    final window = _Window();
    await pumpEventQueue();
    final told = HeldStarts(window, client, plans, machine: () => 'm');
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      window.dispose();
      await source.end();
    });
    expect(window.told, isEmpty, reason: 'nothing is held, as the window knows without a word');
    source.projectWork['demo'] = _held(issue: issue['id'] as String);
    final work = plans.workOf(plans.boards.sources.firstWhere((board) => board.project == 'demo'))!;
    for (var read = 0; read < 2; read++) {
      work.renew();
      await pumpEventQueue();
    }
    expect([for (final starts in window.told) starts.length], [1], reason: 'the second read said the same');
    final named = plans.boards.following!.stories
        .expand((story) => story.issues)
        .firstWhere((each) => each.id == issue['id']);
    expect(window.told.single.single.title, '${named.repository} ${named.shortName}');
    told.dispose();
    expect([for (final starts in window.told) starts.length], [1, 0]);
    work.renew();
    await pumpEventQueue();
    expect(window.told, hasLength(2), reason: 'nobody follows any more');
  });
}

class _Window extends FakeBlockHost {
  final told = <List<BlockHeldStart>>[];

  @override
  void holdStarts(String machine, List<BlockHeldStart> starts) {
    told.add(starts);
    super.holdStarts(machine, starts);
  }
}

/// The block's rows in Needs you: their marks, what keeps them, what their buttons do, and what a task carries.
library;

import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectWorkReply, StoryWorkReply;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/http_sources.dart';

import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/block/kept_preferences.dart';
import 'package:porelo_planning/src/block/seen_marks.dart';

import 'support/planned_orders.dart';
import 'support/planned_window.dart';
import 'support/own_planner.dart';
import 'support/both_blocks.dart';
import 'support/whole_answers.dart';
import 'support/read_work.dart';

Map<String, dynamic> _snapshot(
  String revision, {
  bool stopped = false,
  bool working = false,
  String state = 'Building',
}) => {
  'states': [
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Backlog', 'kind': 'WAITING'},
  ],
  'phases': <Map<String, dynamic>>[],
  'revision': revision,
  'stories': [
    {
      'id': 'story',
      'state': working ? 'Building' : 'Backlog',
      'issues': [
        {'id': 'item', 'repository': 'repo', 'state': state, 'readingStopped': stopped, 'rounds': 3},
      ],
    },
  ],
};
Future<void> _turn() async {
  for (var n = 0; n < 5; n++) {
    await Future<void>.delayed(Duration.zero);
  }
}

/// One save the planner holds: a window's move of `item`, refused while the forge did not answer.
const _heldSaves = [
  {
    'id': 'group-1',
    'settledByMaker': false,
    'earlier': false,
    'resendable': true,
    'commands': [
      {
        'id': 'c1',
        'kind': 'SET_FIELDS',
        'target': 'item',
        'state': 'REFUSED',
        'reason': 'Unreachable',
        'subject': 'the forge did not answer',
      },
    ],
    'reason': 'The forge did not answer the save.',
    'changes': [
      {'target': 'item', 'field': 'status', 'now': 'Backlog', 'nowAt': '2026-11-26T07:00:00Z', 'saved': 'In analysis'},
    ],
    'tries': [
      {
        'at': '2026-11-26T07:01:00Z',
        'result': 'REFUSED',
        'reason': 'Unreachable',
        'answer': {'status': 502, 'text': 'Bad gateway', 'requestId': 'req-7f3a'},
      },
    ],
    'answer': {'status': 502, 'text': 'Bad gateway', 'requestId': 'req-7f3a'},
    'saves': ['group-1'],
  },
];

class _Planning extends MockPlanningSource {
  _Planning(Map<String, dynamic> snapshot) {
    boards['demo'] = snapshot;
  }
  StoryWorkReply status = readRunReply({});
  Object? workError;

  /// How many reads of the running work were made.
  int reads = 0;

  @override
  Future<ProjectWorkReply> readProjectWork(String project) {
    reads++;
    return super.readProjectWork(project);
  }

  /// The runs beside [board]: [status] for each working story, none while [workError] stands.
  @override
  WorkRead workTold(String project, Map<String, dynamic> board) {
    final told = mockWorkOf(board);
    if (workError case final error?) return WorkRead(revision: told.revision, unavailable: planningFailureWords(error));
    return WorkRead(
      revision: told.revision,
      stories: {
        ...told.stories,
        for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
          if (status.work case final work? when story['state'] == 'Building') '${story['id']}': work,
      },
      issues: told.issues,
    );
  }
}

/// Two working stories, `story` and `other`.
class _TwoStories extends _Planning {
  _TwoStories(String at)
    : super({
        ..._snapshot('initial', working: true),
        'stories': [
          for (final id in ['story', 'other']) {'id': id, 'state': 'Building', 'issues': <Object>[]},
        ],
      }) {
    status = readRunReply({
      'work': {
        'atWork': false,
        'tasks': [
          {
            'task': 'main',
            'role': authorRole,
            'readLanded': <String>[],
            'ended': {'at': at, 'outcome': 'BLOCKED', 'why': 'Needs a repository key.', 'answer': ''},
          },
        ],
      },
    });
  }
}

class _HeldWatch extends _Planning {
  _HeldWatch(super.snapshot);
  final waiting = StreamController<BoardSnapshot>.broadcast();
  BoardSnapshot? _sent;

  // A watch that opens later is told the board sent last, so reopening retains the same board.
  @override
  Stream<BoardSnapshot> watchStories(String project) async* {
    if (_sent case final sent?) yield sent;
    yield* waiting.stream;
  }

  /// Sends [snapshot] as the board the planner now holds, so its other reads answer the same revision.
  void send(Map<String, dynamic> snapshot) {
    boards['demo'] = snapshot;
    waiting.add(_sent = boardRead(snapshot));
    pushWork('demo', {'frame': 0, 'revision': snapshot['revision'], 'issues': _issueWork(snapshot)});
  }
}

/// The work of each issue of [board] that has any, as the planner's frame lists it.
List<Map<String, dynamic>> _issueWork(Map<String, dynamic> board) => [
  for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
    for (final issue in (story['issues'] as List).cast<Map<String, dynamic>>()) ?mockIssueWork(issue),
];

StoryWorkReply _endedAt(String at, {String outcome = 'BLOCKED'}) => readRunReply({
  'work': {
    'atWork': false,
    'tasks': [
      {
        'task': 'main',
        'role': authorRole,
        'readLanded': <String>[],
        'ended': {'at': at, 'outcome': outcome, 'why': 'Needs a repository key.', 'answer': ''},
      },
    ],
  },
});

/// The block in a window with the machine `builder`, whose planning is [planning].
class _Environment {
  _Environment(this.planning, {this.provider = 'builder', this.tracker, this.planner}) {
    window.machines.value = [machineOf('builder')];
    open();
  }

  final String provider;
  _Planning planning;
  final TrackerSource? tracker;
  final PlannerSource? planner;
  final window = PlannedWindow();
  late final client = MockPlanningClient(
    () => [
      if (provided)
        PlanningProvider(
          name: provider,
          connected: true,
          projects: projects,
          tracker: tracker ?? planning,
          planner: planner ?? planning,
        ),
    ],
    currentProvider: () => provider,
  );
  bool provided = true;

  /// The projects the provider plans.
  List<String> projects = const ['demo'];
  late BothBlocks block;

  void open() => block = BothBlocks(window, client: client);

  /// The window is closed and opened again over the same store.
  Future<void> restart() async {
    await _turn();
    block.dispose();
    open();
    await _turn();
  }

  Future<void> replace(_Planning next) async {
    final before = planning;
    planning = next;
    client.notifyListeners();
    await _turn();
    await before.end();
  }

  List<String> get rows => [for (final panel in block.panels.value) panel.id];

  SeenMarks get kept => SeenMarks(window.store);

  Future<void> close() async {
    block.dispose();
    if (planning case final _HeldWatch held) await held.waiting.close();
    await planning.end();
    client.dispose();
    window.dispose();
  }
}

/// Draws the one row of [env], as Needs you would.
Widget _drawn(_Environment env) => MaterialApp(
  home: Scaffold(
    body: SingleChildScrollView(
      child: ValueListenableBuilder(
        valueListenable: env.block.panels,
        builder: (context, panels, _) => Column(children: [for (final each in panels) each.build(context)]),
      ),
    ),
  ),
);

Future<void> _seen(WidgetTester tester, _Environment env, String id) async {
  await tester.pumpWidget(_drawn(env));
  await tester.pump();
  await tester.ensureVisible(find.byKey(ValueKey('story-seen $id')));
  await tester.tap(find.byKey(ValueKey('story-seen $id')));
  await tester.pump();
  await tester.runAsync(_turn);
  await tester.pump();
}

Future<_Environment> _open(WidgetTester tester, _Planning planning) async {
  late _Environment env;
  await tester.runAsync(() async {
    env = _Environment(planning);
    await _turn();
  });
  addTearDown(() => tester.runAsync(env.close));
  return env;
}

void main() {
  // Harm: a held save never reaches Needs you after it leaves the streamed board.
  testWidgets('a saves event reads held saves into Needs you without paging the board', (tester) async {
    HttpOverrides.global = null;
    late OwnPlanner planner;
    late HttpSources source;
    late _Environment env;
    await tester.runAsync(() async {
      planner = await OwnPlanner.start((method, path, _) {
        if (path == '/projects/demo/events') {
          return (
            200,
            ': ${'x' * 20000}\n'
                'event: board\ndata: ${jsonEncode(wholeBoard({
                  ..._snapshot('first'),
                  'tracker': {'kind': 'adapter', 'adapter': 'github', 'displayName': 'GitHub'},
                  // A whole board names its repositories; the stream refuses one without them.
                  'repositories': ['repo'],
                  'pendingSaves': <Object>[],
                  'noStory': <Object>[],
                }))}\n\n'
                'event: saves\ndata: {"count":1}\n\n',
          );
        }
        if (path == '/projects/demo/saves') return (200, jsonEncode({'saves': _heldSaves}));
        return (404, '{}');
      });
      planner.streamed.add('/projects/demo/events');
      source = HttpSources(planner.open);
      env = _Environment(_Planning(_snapshot('first')), tracker: source.tracker, planner: source.planner);
      for (var n = 0; n < 100 && env.rows.isEmpty; n++) {
        await Future<void>.delayed(const Duration(milliseconds: 10));
      }
    });
    addTearDown(
      () => tester.runAsync(() async {
        await env.close();
        source.close();
        await planner.server.close(force: true);
      }),
    );
    await tester.pumpWidget(_drawn(env));
    expect(env.rows, ['held saves builder/demo']);
    expect(find.byKey(const Key('held-save-resend group-1')), findsOneWidget);
    expect(planner.calls.where((call) => call.$2.endsWith('/saves')), hasLength(1));
    expect(planner.calls.where((call) => call.$2.endsWith('/workflow') || call.$2.endsWith('/stories')), isEmpty);
  });

  // Harm: saves the planner still holds leave Needs you while their board is replaced and not read yet, or stay once a
  // whole board holds none.
  test('held saves stay while their board is not read whole, and end on a whole board holding none', () async {
    final held = _HeldWatch(_snapshot('first'));
    final env = _Environment(held);
    addTearDown(env.close);
    await _turn();
    expect(env.rows, isEmpty, reason: 'a board not read holds no saves to show');
    held.send({..._snapshot('held'), 'heldSaves': _heldSaves});
    await _turn();
    expect(env.rows, ['held saves builder/demo']);
    expect(env.block.panels.value.single.machine, '/run/builder.sock');
    expect(env.block.panels.value.single.urgency, BlockUrgency.waiting);

    final replacement = _HeldWatch(_snapshot('second'));
    await env.replace(replacement);
    expect(env.block.boards.sources.single.live, isFalse);
    expect(env.rows, ['held saves builder/demo'], reason: 'a board not read yet says nothing of its saves');

    env.provided = false;
    env.client.notifyListeners();
    await _turn();
    expect(env.rows, ['held saves builder/demo'], reason: 'nor does one that is gone for a while');
    env.provided = true;
    // A watch is followed once: the provider that comes back is a new one.
    final back = _HeldWatch(_snapshot('third'));
    env.planning = back;
    env.client.notifyListeners();
    await _turn();
    await replacement.waiting.close();
    expect(env.rows, ['held saves builder/demo'], reason: 'back, and not read yet');

    back.send(_snapshot('third'));
    await _turn();
    expect(env.rows, isEmpty, reason: 'a whole board holding none ends them');
  });

  // Harm: a row kept from a board that is gone resends or drops through it, or the read board offers neither.
  testWidgets('a kept row of held saves acts on nothing; read whole again it resends at the planner', (tester) async {
    final held = _HeldWatch(_snapshot('first'));
    final env = await _open(tester, held);
    final replacement = _HeldWatch(_snapshot('second'));
    await tester.runAsync(() async {
      held.send({..._snapshot('held'), 'heldSaves': _heldSaves});
      await _turn();
      await env.replace(replacement);
    });
    await tester.pumpWidget(_drawn(env));
    expect(find.byKey(const Key('held-saves-kept demo')), findsOneWidget);
    expect(find.byKey(const Key('held-saves-kept-why demo')), findsOneWidget);
    expect(find.byKey(const Key('held-save-resend group-1')), findsNothing);
    expect(find.byKey(const Key('held-save-drop group-1')), findsNothing);

    await tester.runAsync(() async {
      replacement.send({..._snapshot('third'), 'heldSaves': _heldSaves});
      await _turn();
    });
    await tester.pump();
    expect(find.byKey(const Key('held-saves-kept demo')), findsNothing);
    final resend = find.byKey(const Key('held-save-resend group-1'));
    expect(resend, findsOneWidget);
    expect(tester.widget<ButtonStyleButton>(resend).enabled, isTrue);
  });

  // Harm: a panel higher than the window gives it hides what it asks, its buttons too.
  for (final width in [390.0, 975.0]) {
    testWidgets('a panel higher than it is given scrolls to its last button, $width wide', (tester) async {
      final env = await _open(tester, _Planning({..._snapshot('held'), 'heldSaves': _heldSaves}));
      await tester.runAsync(_turn);
      final panel = env.block.panels.value.single;
      Widget given(Widget drawn) => MaterialApp(
        home: Scaffold(
          body: Center(
            child: SizedBox(width: width, height: 120, child: drawn),
          ),
        ),
      );
      await tester.pumpWidget(given(Builder(builder: panel.build)));
      await tester.ensureVisible(find.byKey(const Key('held-save-drop group-1')));
      await tester.pumpWidget(given(Builder(builder: (context) => panel.resolved(context)!)));
      expect(tester.takeException(), isNull);
    });
  }

  // Harm: failed work reads silently end an outcome that still needs the person.
  test('an ended story stays while its work cannot be read, and ends once the story waits again', () async {
    final planning = _Planning(_snapshot('initial', working: true))..status = _endedAt('instant');
    final env = _Environment(planning);
    addTearDown(env.close);
    await _turn();
    expect(env.rows, ['story ended builder/demo/story']);
    for (final error in <Object>[
      mockRefusal('org.fuin.porelo.Tasks1.Refused', {'detail': 'Work cannot be read.'}),
      const PlanningUnsupported('this backend has no story work'),
    ]) {
      planning.workError = error;
      planning.push('demo', _snapshot('failed-$error', working: true));
      await _turn();
      expect(env.block.boards.sources.single.runs.endedOf(env.block.boards.sources.single.stories.single), isNull);
      expect(env.rows, ['story ended builder/demo/story']);
      planning.workError = null;
      planning.push('demo', _snapshot('recovered-$error', working: true));
      await _turn();
      expect(env.rows, ['story ended builder/demo/story']);
    }
    planning.push('demo', _snapshot('waiting'));
    await _turn();
    expect(env.rows, isEmpty);
  });

  // Harm: a reading that stopped leaves Needs you unanswered because its story's work could not be read.
  test('a stopped reading stays while the work of its story cannot be read', () async {
    final planning = _Planning(_snapshot('initial', stopped: true, working: true));
    final env = _Environment(planning);
    addTearDown(env.close);
    await _turn();
    expect(env.rows, ['reading builder/demo/item']);
    planning.workError = mockRefusal('org.fuin.porelo.Tasks1.Refused', {'detail': 'Work cannot be read.'});
    planning.push('demo', _snapshot('unread', working: true));
    await _turn();
    expect(env.rows, ['reading builder/demo/item']);
    planning.workError = null;
    planning.push('demo', _snapshot('read', working: true));
    await _turn();
    expect(env.rows, isEmpty);
  });

  // Harm: a planner that restarts takes its rows out of Needs you, though nobody read that they are over.
  test('a row of a planner named as no machine stays while that planner is gone', () async {
    final held = _HeldWatch(_snapshot('first'));
    final env = _Environment(held, provider: 'porelo-planner');
    addTearDown(env.close);
    await _turn();
    held.send({..._snapshot('held'), 'heldSaves': _heldSaves});
    await _turn();
    expect(env.rows, ['held saves porelo-planner/demo']);
    env.provided = false;
    env.client.notifyListeners();
    await _turn();
    expect(env.rows, ['held saves porelo-planner/demo']);
    env.window.machines.value = [machineOf('laptop')];
    await _turn();
    expect(env.rows, isEmpty, reason: 'its machine is gone');
  });

  // Harm: an end that needs the person notifies as one that went well, or as new at every start.
  test('an end declared blocked is told as finished badly, with its own time', () async {
    final planning = _Planning(_snapshot('initial', working: true))..status = _endedAt('2026-11-10T09:00:00Z');
    final env = _Environment(planning);
    addTearDown(env.close);
    await _turn();
    expect(env.block.panels.value.single.urgency, BlockUrgency.finishedBadly);
    expect(env.block.panels.value.single.since, DateTime.utc(2026, 11, 10, 9));
  });

  // Harm: an ended work that only informs can never be put away, comes back at every start, or once seen hides a later
  // end of the same story.
  testWidgets("a story's ended work is seen until its work ends again, past a restart", (tester) async {
    final planning = _Planning(_snapshot('initial', working: true))..status = _endedAt('2026-11-10T09:00:00Z');
    final env = await _open(tester, planning);
    await _seen(tester, env, 'story ended builder/demo/story');
    expect(env.rows, isEmpty, reason: 'seen');
    expect(env.block.boards.sources.single.runs.attentionSeen(env.block.boards.sources.single.stories.single), isTrue);

    await tester.pumpWidget(const SizedBox());
    await tester.runAsync(env.restart);
    expect(env.rows, isEmpty, reason: 'seen stays seen past a restart');

    await tester.runAsync(() async {
      planning.status = _endedAt('2026-11-10T10:00:00Z');
      planning.push('demo', _snapshot('ended-again', working: true));
      await _turn();
    });
    expect(env.rows, ['story ended builder/demo/story'], reason: 'its work ended again');
  });

  // Harm: an end seen once comes back, because another story was seen while its work could not be read.
  testWidgets("a story's seen end is kept while its work cannot be read", (tester) async {
    final planning = _TwoStories('2026-11-10T09:00:00Z');
    final env = await _open(tester, planning);
    await _seen(tester, env, 'story ended builder/demo/story');
    await tester.runAsync(() async {
      planning.workError = mockRefusal('org.fuin.porelo.Tasks1.Refused', {'detail': 'Work cannot be read.'});
      planning.push('demo', {...planning.boards['demo']!, 'revision': 'unreadable'});
      await _turn();
    });
    await _seen(tester, env, 'story ended builder/demo/other');
    await tester.runAsync(() async {
      planning.workError = null;
      planning.push('demo', {...planning.boards['demo']!, 'revision': 'read again'});
      await _turn();
    });
    expect(env.rows, isEmpty, reason: 'both were seen');
  });

  // Harm: a mark of an end without a time hides the story's next end after a restart.
  testWidgets('an end with no time is seen for this window alone', (tester) async {
    final planning = _Planning(_snapshot('initial', working: true))..status = _endedAt('');
    final env = await _open(tester, planning);
    await _seen(tester, env, 'story ended builder/demo/story');
    expect(env.rows, isEmpty);
    await tester.pumpWidget(const SizedBox());
    await tester.runAsync(env.restart);
    expect(env.rows, ['story ended builder/demo/story']);
  });

  // Harm: a stopped reading cannot be put away, comes back at every start, or hides its next stop.
  testWidgets('a stopped reading put away stays away past a restart until its state changes', (tester) async {
    final planning = _Planning(_snapshot('initial', stopped: true));
    final env = await _open(tester, planning);
    expect(env.rows, ['reading builder/demo/item']);
    expect(env.block.panels.value.single.urgency, BlockUrgency.waiting);
    await _seen(tester, env, 'reading builder/demo/item');
    expect(env.rows, isEmpty);

    await tester.pumpWidget(const SizedBox());
    await tester.runAsync(env.restart);
    expect(env.rows, isEmpty, reason: 'put away stays put away past a restart');
    await tester.runAsync(() async {
      planning.push('demo', _snapshot('moved', stopped: true, state: 'Review'));
      await _turn();
    });
    expect(env.rows, ['reading builder/demo/item'], reason: "the issue's state changed");
  });

  // Harm: the issue's next stop with the same reason and state stays hidden; or a board that cannot be read forgets
  // what was put away.
  testWidgets('a reading put away is said again once its board stops saying it and says it again', (tester) async {
    final env = await _open(tester, _Planning(_snapshot('initial', stopped: true)));
    await _seen(tester, env, 'reading builder/demo/item');
    expect(env.kept.readings, hasLength(1));

    final held = _HeldWatch(_snapshot('replaced'));
    await tester.runAsync(() => env.replace(held));
    expect(env.block.boards.sources.single.live, isFalse);
    expect(env.kept.readings, hasLength(1), reason: 'a board not read yet forgets nothing');
    await tester.runAsync(() async {
      held.send(_snapshot('resumed'));
      await _turn();
    });
    await tester.pump();
    expect(env.kept.readings, isEmpty, reason: 'the board, read whole, no longer says it');
    await tester.runAsync(() async {
      held.send(_snapshot('stopped again', stopped: true));
      await _turn();
    });
    expect(env.rows, ['reading builder/demo/item'], reason: 'its next stop is said');
  });

  // Harm: work that cannot be read taken as a board that no longer says the issue, so what was put away came back.
  testWidgets("a reading put away stays away while its board's work cannot be read", (tester) async {
    final planning = _Planning(_snapshot('initial', stopped: true, working: true));
    final env = await _open(tester, planning);
    await _seen(tester, env, 'reading builder/demo/item');
    await tester.runAsync(() async {
      planning.workError = mockRefusal('org.fuin.porelo.Tasks1.Refused', {'detail': 'Work cannot be read.'});
      planning.push('demo', _snapshot('unread work', working: true));
      await _turn();
    });
    expect(env.kept.readings, hasLength(1));
    await tester.runAsync(() async {
      planning.workError = null;
      planning.push('demo', _snapshot('stopped again', stopped: true, working: true));
      await _turn();
    });
    expect(env.rows, isEmpty, reason: 'the same stop stays put away');
  });

  // Harm: marks of machines and projects that are gone kept for good, or a list not read taken as one without them.
  testWidgets('a mark is forgotten once its machine or project is gone, and kept while a list is not read', (
    tester,
  ) async {
    final env = await _open(tester, _Planning(_snapshot('initial', stopped: true)));
    await _seen(tester, env, 'reading builder/demo/item');
    final mine = env.kept.readings.single;
    PlanningPutAway on(String machine, String project) =>
        PlanningPutAway(machine: machine, project: project, issue: 'item', reason: mine.reason, state: mine.state);
    await tester.runAsync(() async {
      env.window.machines.value = const [];
      env.block.seen
        ..markReading(on('elsewhere', 'demo'))
        ..markReading(on('builder', 'retired'))
        ..markEnd(const PlanningStoryEnd(machine: 'elsewhere', project: 'demo', story: 'story', at: 'then'));
      await _turn();
    });
    expect(env.kept.readings, hasLength(3), reason: 'no machine is listed yet');
    await tester.runAsync(() async {
      env.window.machines.value = [machineOf('builder')];
      await _turn();
    });
    await tester.pump();
    expect(env.kept.readings, {mine});
    expect(env.kept.ends, isEmpty);
  });

  // Harm: a store that refuses or holds nonsense takes the rows down, or a row marked seen stays.
  testWidgets('a store that keeps no mark holds it for this window, and an unreadable one starts empty', (
    tester,
  ) async {
    final env = await _open(tester, _Planning(_snapshot('initial', stopped: true)));
    await tester.runAsync(() async {
      env.block.dispose();
      env.window.store.values[SeenMarks.key] = '{"readings": 7';
      env.window.store.values[KeptPreferences.key] = '[]';
      env.open();
      await _turn();
    });
    expect(env.rows, ['reading builder/demo/item']);
    expect(env.window.logged.where((each) => each.$1 == BlockLogLevel.warn), hasLength(2));
  });

  // Harm: a task the planner names shows no story, issue or role, or another task's: one of another machine, another
  // project, another key, or one the planner's work does not name.
  test('a task shows what the planner\'s running work says of its key, and none where the work is unknown', () async {
    final env = _Environment(_Planning(_snapshot('initial')));
    addTearDown(env.close);
    env.window.machines.value = [machineOf('builder', here: true), machineOf('laptop', here: false)];
    env.planning.projectWork['demo'] = {
      'runs': [
        {
          'story': 'story',
          'run': 'run-1',
          'since': '2026-12-07T19:00:00Z',
          'keysWanted': 0,
          'tasks': [
            {
              'key': 'k1',
              'task': 'repo',
              'issues': ['item'],
              'role': 'Reader',
              'state': 'In analysis',
              'since': '2026-12-07T19:10:00Z',
              'atWork': true,
            },
          ],
        },
      ],
      'needsYou': <dynamic>[],
    };
    BlockTask on(String machine, {String project = 'demo', String name = 'porelo-demo-repo'}) =>
        BlockTask(machine: '/run/$machine.sock', project: project, name: name);
    BlockTaskRow row(String machine, String key, {String project = 'demo', String name = 'porelo-demo-repo'}) => rowOf({
      'name': name,
      'task': 'repo',
      'project': project,
      'running': true,
      'callerKey': key,
    }, on: '/run/$machine.sock');
    env.window.tasks('/run/builder.sock').value = [
      row('builder', 'k1'),
      row('builder', 'k2', name: 'porelo-demo-x'),
      row('builder', 'k1', project: 'other'),
    ];
    env.window.tasks('/run/laptop.sock').value = [row('laptop', 'k1')];
    var told = 0;
    env.block.tasks.addListener(() => told++);

    env.block.decorate(on('builder'));
    await _turn();
    expect(told, greaterThan(0), reason: 'the window asks again once the work is read');
    expect(env.block.decorate(on('builder')).keys, {BlockSlot.rowLine, BlockSlot.detailFields});
    for (final other in [on('laptop'), on('builder', project: 'other'), on('builder', name: 'porelo-demo-x')]) {
      expect(env.block.decorate(other), isEmpty, reason: '$other');
    }

    // The run's work changed on the board, so the work is read again, and the planner serves none.
    env.planning.projectWork.remove('demo');
    final later = _snapshot('later');
    env.planning.push('demo', {
      ...later,
      'stories': [
        for (final story in (later['stories'] as List).cast<Map<String, dynamic>>())
          {
            ...story,
            'work': {'atWork': false, 'comment': 'The run ended.'},
          },
      ],
    });
    await _turn();
    expect(env.block.decorate(on('builder')), isEmpty, reason: 'unknown work names no task');
  });

  // Harm: the limit and folds a person chose are gone at every start.
  test("a board's view choices stay past a restart, its search does not", () async {
    final env = _Environment(_Planning(_snapshot('initial')));
    addTearDown(env.close);
    await _turn();
    env.block.boards.sources.single
      ..filter(PriorityLimit.high)
      ..foldPhase('Build')
      ..foldAttachments('item')
      ..preferences.search = 'text';
    await env.restart();
    final again = env.block.boards.sources.single.preferences;
    expect(again.priority, PriorityLimit.high);
    expect(again.foldedPhases, contains('Build'));
    expect(again.foldedAttachments, {'item'});
    expect(again.search, isEmpty);
  });

  Map<String, dynamic> workOf(String key) => {
    'runs': [
      {
        'story': 'story',
        'run': 'run-1',
        'since': '2026-12-07T19:00:00Z',
        'keysWanted': 3,
        'keysLeft': 1,
        'tasks': [
          {
            'key': key,
            'task': 'repo',
            'issues': ['item'],
            'role': 'Reader',
            'state': 'In analysis',
            'since': '2026-12-07T19:10:00Z',
            'atWork': true,
          },
        ],
      },
    ],
    'needsYou': <dynamic>[],
  };

  BlockTaskRow builderRow(String key, String project) => rowOf({
    'name': 'porelo-$project-repo',
    'task': 'repo',
    'project': project,
    'running': true,
    'callerKey': key,
  }, on: '/run/builder.sock');

  // Harm: a project the planner does not plan is asked for its work again and again for the life of the window.
  test('a project the planner does not plan has its work asked for never', () async {
    final env = _Environment(_Planning(_snapshot('initial')));
    addTearDown(env.close);
    env.window.tasks('/run/builder.sock').value = [builderRow('k1', 'other')];
    await _turn();
    final before = env.planning.watchers;

    env.block.decorate(BlockTask(machine: '/run/builder.sock', project: 'other', name: 'porelo-other-repo'));
    await _turn();

    expect(env.planning.watchers, before, reason: 'no watch of a project the provider does not list');
  });

  // Harm: a project that goes keeps a watch of its work, and a request on every retry.
  test('a project\'s work is closed when its project goes from the planner', () async {
    final env = _Environment(_Planning(_snapshot('initial')));
    addTearDown(env.close);
    env.planning.projectWork['demo'] = workOf('k1');
    env.window.tasks('/run/builder.sock').value = [builderRow('k1', 'demo')];
    final task = BlockTask(machine: '/run/builder.sock', project: 'demo', name: 'porelo-demo-repo');
    env.block.decorate(task);
    await _turn();
    final following = env.planning.watchers;

    env.projects = const [];
    env.client.notifyListeners();
    await _turn();

    expect(env.planning.watchers, lessThan(following), reason: 'its watch of the work is cancelled');
    expect(env.block.decorate(task), isEmpty, reason: 'a project that is gone names no task');
  });

  // Harm: the work of a window that is closed keeps its watch of the planner.
  test('the work of every project is closed with the block', () async {
    final env = _Environment(_Planning(_snapshot('initial')));
    addTearDown(env.close);
    env.planning.projectWork['demo'] = workOf('k1');
    env.window.tasks('/run/builder.sock').value = [builderRow('k1', 'demo')];
    env.block.decorate(BlockTask(machine: '/run/builder.sock', project: 'demo', name: 'porelo-demo-repo'));
    await _turn();
    expect(env.planning.watchers, 1, reason: 'the board and the work share the selected project\'s watch');

    env.block.dispose();
    await _turn();

    expect(env.planning.watchers, 0, reason: 'nothing of the block watches the planner');
  });

  // Harm: the keys a run wants come from a read of their own beside the class that reads the work.
  test('the keys of a run are told from the same read of the running work', () async {
    final env = _Environment(_Planning(_snapshot('initial')));
    addTearDown(env.close);
    env.planning.projectWork['demo'] = workOf('k1');
    await _turn();

    expect(env.block.keys.keysOf(env.planning, 'demo', 'run-1')?.keysWanted, 3, reason: 'wanted, as the planner says');
    expect(env.block.keys.keysOf(env.planning, 'demo', 'run-1')?.keysLeft, 1, reason: 'left, as the planner says');
  });

  // Harm: the one-off read of the keys is a second path to an answer the class reads.
  test('a board makes no read of the running work of its own', () async {
    final env = _Environment(_Planning(_snapshot('initial')));
    addTearDown(env.close);
    env.planning.projectWork['demo'] = workOf('k1');
    env.window.tasks('/run/builder.sock').value = [builderRow('k1', 'demo')];
    env.block.decorate(BlockTask(machine: '/run/builder.sock', project: 'demo', name: 'porelo-demo-repo'));
    await _turn();
    env.planning.reads = 0;

    // A frame whose story work changed, the only kind the shown project reads its work again for.
    final later = _snapshot('later');
    env.planning.push('demo', {
      ...later,
      'stories': [
        for (final story in (later['stories'] as List).cast<Map<String, dynamic>>())
          {
            ...story,
            'work': {'atWork': true, 'comment': 'Changed by the run.'},
          },
      ],
    });
    await _turn();

    expect(env.planning.reads, 1, reason: 'one read for the change, by the class alone');
  });
}

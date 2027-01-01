import 'package:flutter/foundation.dart' show ValueListenable;
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show Move, RunAtWork, StoryWorkOrder, StoryWorkProposal, StoryWorkRequest;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/fake_planning.dart';
import 'support/read_work.dart';
import 'support/served_story_work.dart';
import 'support/story_work_support.dart';

/// A right-to-left override and an escape, as a hostile agent or repository would write them.
const _bad = '\u202e\x1b';

/// What a hostile machine may put in a container's name: the planner refuses a control character there.
const _badName = '\u202e';

/// Control characters but line breaks and tabs, and bidirectional marks, overrides and isolates.
final _unsafe = RegExp(r'[\x00-\x08\x0b-\x1f\x7f-\x9f\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]');

/// Fields the screen reads as names of its own choices, never shows as written; a hostile value would only be refused.
const _choices = {'kind', 'worker', 'revision', 'reason', 'role', 'mode', 'modes', 'choice', 'coordinator', 'per'};

/// [value] with every text an agent or a repository wrote carrying [_bad].
Object? _hostile(Object? value, {Set<String> keep = const {}}) => switch (value) {
  final String text => '$text$_bad',
  final List<Object?> list => [for (final item in list) _hostile(item, keep: keep)],
  final Map<String, dynamic> map => <String, dynamic>{
    for (final entry in map.entries)
      entry.key: _choices.contains(entry.key) || keep.contains(entry.key)
          ? entry.value
          : _hostile(entry.value, keep: keep),
  },
  _ => value,
};

/// Every text on screen: plain and selectable texts and the tooltips' messages.
List<String> _shown(WidgetTester tester) => [
  for (final text in tester.widgetList<Text>(find.byType(Text, skipOffstage: false)))
    text.data ?? text.textSpan?.toPlainText() ?? '',
  for (final text in tester.widgetList<SelectableText>(find.byType(SelectableText, skipOffstage: false)))
    text.data ?? text.textSpan?.toPlainText() ?? '',
  for (final tip in tester.widgetList<Tooltip>(find.byType(Tooltip, skipOffstage: false))) tip.message ?? '',
];

void _expectClean(WidgetTester tester, String where) {
  final shown = _shown(tester);
  expect(shown.where((text) => text.contains('First story')), isNotEmpty, reason: '$where shows the story');
  expect(shown.where(_unsafe.hasMatch), isEmpty, reason: '$where shows no control or bidirectional character');
}

/// A proposal whose names, agents, models and briefs carry [_bad]; repositories, issues and the role are
/// refused otherwise, so they stay as the planner must send them.
Map<String, dynamic> _proposal() =>
    _hostile(servedProposal(), keep: {'repository', 'issues', 'issue', 'id', 'role'}) as Map<String, dynamic>;

/// A provider whose runs cannot be read, with a reason that carries [_bad].
class _WorkUnread extends FakePlanningSource {
  _WorkUnread(super.board);

  @override
  ValueListenable<WorkRead?> watchWork(String project) => _unread;

  static final _unread = ValueNotifier<WorkRead?>(
    const WorkRead(revision: 'initial', unavailable: 'The work cannot be read.$_bad'),
  );
}

/// The board view over [source], at a size that shows every card.
Future<MachinePlans> _showBoard(WidgetTester tester, FakePlanningSource source) async {
  tester.view
    ..physicalSize = const Size(1600, 1200)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final client = FakePlanningClient([provider('local', source)]);
  final plans = MachinePlans(client);
  addTearDown(() async {
    plans.dispose();
    client.dispose();
    await source.close();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(body: planningView(plans: plans)),
    ),
  );
  await settle(tester);
  return plans;
}

class _Source extends MockPlanningSource {
  _Source(Map<String, dynamic> board) {
    boards['demo'] = board;
  }

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async =>
      readProposal(_proposal());

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    final order = servedOrder();
    for (final task in (order['tasks'] as List).cast<Map<String, dynamic>>()) {
      task['agent'] = '${task['agent']}$_bad';
      task['model'] = '${task['model']}$_bad';
      task['prompt'] = '${task['prompt']}$_bad';
    }
    // The planner names each task it started by its container, here with what a hostile machine could put in it.
    for (final start in (order['starts'] as List).cast<Map<String, dynamic>>()) {
      start['container'] = 'task-${start['offer'] == servedOffer(1) ? 'PR1-PR1.1' : 'TO1'}$_badName';
    }
    return readOrder(order, request: request, proposal: readProposal(_proposal()));
  }
}

/// A planner whose runs over any move carry names that read as harmless and are not.
class _RunsOver extends FakePlanningSource {
  _RunsOver(super.board);

  @override
  Future<List<RunAtWork>> movesOverWork(String project, List<Move> moves) async => [
    const RunAtWork(story: 'S1$_bad', from: '', to: '', run: 'run$_bad', tasks: ['task$_bad'], offers: ['offer$_bad']),
  ];
}

void main() {
  // Harm: an invisible character splits or joins what the person reads, so an id or a title that looks like another
  // is taken for it.
  test('a shown text drops zero-width and invisible format characters', () {
    const hidden = 'a\u200b\u200c\u200db\u2060\u2061\u2062\u2063\u2064c\u206a\u206b\u206c\u206d\u206e\u206fd\ufeff';
    expect(planningShown(hidden), 'abcd');
    expect(planningShown(hidden, multiline: false), 'abcd');
  });

  // Harm: a text that reorders what the person reads, such as a title that reads as harmless and is not.
  testWidgets('the board shows its cards, issues and tooltips without control or bidirectional characters', (
    tester,
  ) async {
    tester.view
      ..physicalSize = const Size(1600, 1200)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final source = FakePlanningSource(_hostile(smallBoard()) as Map<String, dynamic>);
    final client = FakePlanningClient([provider('local', source)]);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await source.close();
    });
    final board = plans.boards.selected!;
    board.preferences.expandedStories.add('S1$_bad');
    // A narrowed column shows its stories as marks with a tooltip.
    board.preferences.foldedPhases.add('Build$_bad');
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(plans: plans)),
      ),
    );
    await settle(tester);
    expect(find.byKey(const Key('planning-card S1$_bad')), findsOneWidget, reason: 'the story stands on the board');
    expect(find.byKey(const Key('planning-card S2$_bad')), findsOneWidget, reason: 'the folded story stands too');
    _expectClean(tester, 'the board');
  });

  // Harm: a brief or a task name that reads as harmless and is not, where the person decides what starts.
  testWidgets('the Start dialog shows the proposal and the started tasks without control characters', (tester) async {
    tester.view
      ..physicalSize = const Size(1600, 4000)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final board = smallBoard()..['stories'] = [(smallBoard()['stories'] as List).first];
    final source = _Source(_hostile(board) as Map<String, dynamic>);
    final planning = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(pumpEventQueue);
    final work = planningStoryWork(planning, planning.stories.single, 'Building$_bad');
    addTearDown(() async {
      work.dispose();
      planning.dispose();
      await source.end();
    });
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await settle(tester);
    expect(work.proposal, isNotNull, reason: 'the proposal was read: ${work.problem}');
    await nextUntil(tester, find.byKey(const Key('story-work-coordinator')));
    for (final repository in ['repo', 'tools']) {
      await tester.tap(find.byKey(Key('story-work-open $repository')));
      await settle(tester);
    }
    for (final tile in find.byType(ExpansionTile).evaluate().toList()) {
      await tester.tap(find.byWidget(tile.widget));
      await settle(tester);
    }
    expect(_shown(tester).where((text) => text.contains('Build the tools.')), isNotEmpty, reason: 'the brief');
    _expectClean(tester, 'the Who step');
    work.chooseMode('AGENT');
    await tester.runAsync(work.start);
    await settle(tester);
    expect(work.tasks.map((task) => task.started?.task), ['task-PR1-PR1.1$_badName', 'task-TO1$_badName']);
    for (final tile in find.byType(ExpansionTile).evaluate().toList()) {
      await tester.tap(find.byWidget(tile.widget));
      await settle(tester);
    }
    final shown = _shown(tester);
    expect(shown.where((text) => text.contains('task-PR1-PR1.1')), isNotEmpty, reason: 'the started task is named');
    _expectClean(tester, 'the Start dialog');
  });

  // Harm: a story's title or state that reads as harmless and is not, where the person decides about a run.
  testWidgets('an attention row and its story dialog show the story without control characters', (tester) async {
    tester.view
      ..physicalSize = const Size(1600, 2000)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final board = smallBoard();
    final story = (board['stories'] as List).first as Map<String, dynamic>;
    board['states'] = [
      ...board['states'] as List,
      {'name': 'Reading', 'kind': 'WORKING'},
    ];
    story
      ..['state'] = 'Building'
      ..['issues'] = [
        {'id': 'I1', 'repository': 'repo', 'title': 'First issue', 'state': 'Building', 'needsYou': true},
      ]
      ..['work'] = {
        'atWork': false,
        'tasks': [
          {
            'task': 'build',
            'containerId': 'box-build',
            'machine': 'local',
            'repository': 'repo',
            'issues': ['I1'],
            'state': 'Building',
            'done': 'Reading',
            'mode': 'AGENT',
            'agent': 'codex',
            'model': 'model',
            'role': mockRole('author'),
            'readLanded': <String>[],
            'since': '2026-01-01T00:00:00Z',
            'atWork': false,
            'ended': {'at': '2026-01-01T00:00:00Z', 'finished': false, 'why': 'It broke', 'answer': 'An answer'},
          },
        ],
        'issues': [
          {'issue': 'I1', 'reason': 'FAILED', 'needsYou': true},
        ],
      };
    final source = _Source(_hostile(board) as Map<String, dynamic>);
    final planning = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(pumpEventQueue);
    addTearDown(() async {
      planning.dispose();
      await source.end();
    });
    final rows = planning.runs.storyAttention(planning.stories.first);
    expect(rows, hasLength(2), reason: 'the run\'s end and the failed issue need the person');
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: Column(
              children: [
                for (final row in rows)
                  StoryWorkAttentionView(row: row, resolved: false, machine: 'local', taskChanges: const NoTasks()),
              ],
            ),
          ),
        ),
      ),
    );
    await settle(tester);
    _expectClean(tester, 'the attention rows');
    await tester.tap(find.text('Open story').first);
    await settle(tester);
    expect(
      _shown(tester).where((text) => text.startsWith('Building\n')),
      isNotEmpty,
      reason: 'the story dialog shows the story\'s state and why its run ended',
    );
    _expectClean(tester, 'the story dialog');
  });

  // Harm: a story, issue, repository or state name that reads as harmless and is not, where the person confirms a
  // move over its warnings.
  testWidgets('the warnings of a move asked about show no control characters', (tester) async {
    final source = _RunsOver(_hostile(smallBoard()) as Map<String, dynamic>);
    source.warnings = [
      for (final kind in ['ISSUES_ALONG', 'SKIPS_STATES'])
        {
          'kind': kind,
          'item': 'S1$_bad',
          'from': 'Ready$_bad',
          'to': 'Finished$_bad',
          'issues': [
            {'id': 'I1$_bad', 'repository': 'repo$_bad', 'from': 'Ready$_bad', 'to': 'Finished$_bad'},
          ],
          'skipped': ['Waiting$_bad'],
        },
    ];
    final board = (await _showBoard(tester, source)).boards.selected!;
    await tester.runAsync(() => board.move('S1$_bad', 'Finished$_bad'));
    await settle(tester);
    expect(find.byKey(const Key('planning-move-warning')), findsOneWidget, reason: 'the move is asked about');
    expect(_shown(tester).where((text) => text.contains('repo')), isNotEmpty, reason: 'the issue carried is named');
    expect(_shown(tester).where((text) => text.contains('stopped first')), isNotEmpty, reason: 'the run is named');
    _expectClean(tester, 'the move warnings');
  });

  // Harm: a machine's agent name or failure that reads as harmless and is not, where the person decides what starts.
  testWidgets('the Start dialog shows the agents that could not be read without control characters', (tester) async {
    final board = smallBoard()..['stories'] = [(smallBoard()['stories'] as List).first];
    final source = _Source(_hostile(board) as Map<String, dynamic>);
    final planning = ProjectBoard(source, 'demo')..runs.planner = source;
    await tester.runAsync(pumpEventQueue);
    final agents = FakeAgents(const [])..failures = {'agent$_bad': 'The manifest cannot be read.$_bad'};
    final work = planningStoryWork(planning, planning.stories.single, 'Building$_bad', agents: agents);
    addTearDown(() async {
      work.dispose();
      planning.dispose();
      await source.end();
    });
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await settle(tester);
    final shown = _shown(tester);
    expect(shown.where((text) => text.contains('manifest cannot be read')), isNotEmpty, reason: 'the failure shows');
    _expectClean(tester, 'the Start dialog');
  });

  // Harm: a reason that reads as harmless and is not, in the line that says the runs cannot be read.
  testWidgets('the board says why its runs cannot be read without control characters', (tester) async {
    final board = smallBoard();
    for (final story in (board['stories'] as List).cast<Map<String, dynamic>>()) {
      story['state'] = 'Building';
    }
    await _showBoard(tester, _WorkUnread(_hostile(board) as Map<String, dynamic>));
    final shown = _shown(tester);
    expect(shown.where((text) => text.contains('The work cannot be read.')), isNotEmpty, reason: 'the refusal shows');
    _expectClean(tester, 'the work problems');
  });
}

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/story_work_support.dart';

const _revision = 'a62040bff77614f3b4c6a5d6d5bdfd33abcfc215';

Map<String, dynamic> _issue(String id, {List<String> blockedBy = const [], Map<String, dynamic> more = const {}}) => {
  'id': id,
  'repository': 'repo',
  'title': 'Issue $id',
  'state': 'Backlog',
  'size': 'S',
  'blockedBy': blockedBy,
  'parent': null,
  'link': 'https://example.org/issues/$id',
  'worker': 'AGENT',
  'atWork': false,
  'needsYou': false,
  'readingStopped': false,
  'findings': <Map<String, dynamic>>[],
  ...more,
};

Map<String, dynamic> _board({
  String revision = _revision,
  List<Map<String, dynamic>> first = const [],
  List<Map<String, dynamic>>? second,
}) => {
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog'],
    },
  ],
  'work': <dynamic>[],
  'faults': <dynamic>[],
  'stories': [
    {
      'id': 'ST1',
      'title': 'A story',
      'state': 'Backlog',
      'priority': 'High',
      'link': 'https://example.org/stories/ST1',
      'issues': first.isEmpty ? [_issue('PL1')] : first,
    },
    if (second != null)
      {
        'id': 'ST2',
        'title': 'Another story',
        'state': 'Backlog',
        'priority': 'High',
        'link': 'https://example.org/stories/ST2',
        'issues': second,
      },
  ],
  'revision': revision,
  'repositories': ['repo'],
};

/// The issue page of [issue] under the story [story], and each issue it opened, with the story it named.
Future<List<(String?, String)>> _page(
  WidgetTester tester,
  Map<String, dynamic> data, {
  String story = 'ST1',
  String issue = 'PL1',
  List<String>? tasksOpened,
  String? Function(String)? taskUnavailable,
}) async {
  final opened = <(String?, String)>[];
  final source = MockPlanningSource()..boards['demo'] = data;
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  final detail = ItemDetail(board, story, issue);
  addTearDown(() async {
    detail.dispose();
    board.dispose();
    await tester.runAsync(source.end);
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(
          child: ListenableBuilder(
            listenable: detail,
            builder: (_, _) => BoardIssueView(
              detail: detail,
              onStory: (_) {},
              onIssue: (id) => opened.add((null, id)),
              onIssueOf: (story, id) => opened.add((story, id)),
              places: runPlaces(
                detail.board,
                onTask: (task) => tasksOpened?.add(task),
                unavailable: taskUnavailable ?? (task) => 'This window does not know task $task on this machine',
              ),
              openLink: (_) async {},
            ),
          ),
        ),
      ),
    ),
  );
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  await settle(tester);
  return opened;
}

/// A task of PL1 at a pull request, started with [role] and reading [readLanded] besides.
Map<String, dynamic> _roleTask(String task, Map<String, dynamic> role, {List<String> readLanded = const []}) => {
  'task': task,
  'containerId': 'c-$task',
  'machine': 'local',
  'repository': 'repo',
  'issues': ['PL1'],
  'state': 'Reading',
  'done': 'Review',
  'mode': 'AGENT',
  'agent': 'agent',
  'model': 'model',
  'role': role,
  'readLanded': readLanded,
  'since': '2026-01-02T03:04:05Z',
  'atWork': true,
  'ended': null,
  'place': {'pullRequest': 'https://github.com/owner/shop/pull/7'},
  'held': 0,
};

/// The run's record of [issue], with [more] over a step that stands under no reason.
Map<String, dynamic> _workIssue(String issue, Map<String, dynamic> more) => {
  'issue': issue,
  'rounds': 0,
  'roundsMost': 2,
  'atWork': false,
  'needsYou': false,
  'readingStopped': false,
  'findings': <Map<String, dynamic>>[],
  'reason': 'NONE',
  ...more,
};

List<String> _copies(WidgetTester tester) {
  final copied = <String>[];
  tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
    if (call.method == 'Clipboard.setData') copied.add((call.arguments as Map)['text'] as String);
    return null;
  });
  addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, null));
  return copied;
}

void main() {
  // Harm: the person takes an issue for read clean whose findings the screen only could not read.
  testWidgets('a findings list the screen cannot read is never shown as no findings', (tester) async {
    Future<void> shows(Object? findings, {required bool complete}) async {
      await _page(
        tester,
        _board(
          first: [
            _issue('PL1', more: {'atWork': true, 'findings': findings}),
          ],
        ),
      );
      expect(
        find.text('No findings in the last reading.'),
        complete ? findsOneWidget : findsNothing,
        reason: 'no findings, for $findings',
      );
      expect(
        find.text('Findings not reported completely'),
        complete ? findsNothing : findsOneWidget,
        reason: 'not reported completely, for $findings',
      );
    }

    await shows(<Object>[], complete: true);
    await shows([false], complete: false);
    await shows('none', complete: false);
    // What could be read still stands beside the words that it is not all.
    await shows([
      false,
      {'number': 7, 'severity': 'BLOCKING', 'text': 'The key leaks.'},
    ], complete: false);
    expect(find.byKey(const Key('planning-finding 7')), findsOneWidget, reason: 'the finding that could be read');
  });

  // Harm: the person copies a shortened revision, which can name another commit, and checks out the wrong work.
  testWidgets('the copy button puts the whole revision on the clipboard', (tester) async {
    final copied = _copies(tester);
    await _page(tester, _board());
    expect(tester.widget<Text>(find.byKey(const Key('planning-revision'))).data, _revision.substring(0, 7));
    await tester.tap(find.byKey(const Key('planning-revision-copy')));
    await tester.pump();
    expect(copied, [_revision], reason: 'the whole revision, not the seven characters shown');
  });

  // Harm: a revision carrying a line break or a direction character acts where the person pastes it.
  testWidgets('the copied revision carries no control or direction character', (tester) async {
    final copied = _copies(tester);
    await _page(tester, _board(revision: 'a62040bff7\u202e\necho marker\x1b'));
    await tester.tap(find.byKey(const Key('planning-revision-copy')));
    await tester.pump();
    expect(copied, hasLength(1));
    expect(copied.single, isNot(matches(RegExp('[\u202e\n\x1b]'))), reason: 'cleaned before it is copied');
    expect(copied.single, startsWith('a62040bff7'));
  });

  // Harm: a code block in what must be true loses its lines, so its commands are not shown.
  testWidgets('a code block in what must be true keeps its lines while a paragraph flows', (tester) async {
    await _page(
      tester,
      _board(
        first: [
          _issue('PL1', more: {'whatMustBeTrue': 'It holds,\nin two lines.\n\n```\ngit status\ngit diff\n```'}),
        ],
      ),
    );
    final shown = [for (final text in tester.widgetList<RichText>(find.byType(RichText))) text.text.toPlainText()]
        .join('\n');
    expect(shown, contains('It holds, in two lines.'), reason: 'the wrapped paragraph flows');
    expect(shown, contains('git status\ngit diff'), reason: 'the code keeps its lines');
  });

  // Harm: a waited-on issue of another story opens under this page's story, where it is not.
  testWidgets('a waited-on issue opens under the story the board holds it in', (tester) async {
    final opened = await _page(
      tester,
      _board(
        first: [_issue('PL3')],
        second: [
          _issue('PL1', blockedBy: ['PL2']),
          _issue('PL2'),
        ],
      ),
    );
    await tester.ensureVisible(find.byKey(const Key('planning-blocked-by PL2')));
    await tester.tap(find.byKey(const Key('planning-blocked-by PL2')));
    expect(opened, [('ST2', 'PL2')], reason: 'opened under ST2, which holds it');
  });

  // Harm: a sub-issue's page hides the way to its parent and offers a Sub-issues row that can never hold one.
  testWidgets('a sub-issue names its parent as a link and has no sub-issues row', (tester) async {
    final data = _board(
      first: [
        _issue('PL1'),
        _issue('PL1.1', more: {'parent': 'PL1'}),
      ],
    );
    final opened = await _page(tester, data, issue: 'PL1.1');
    expect(find.text('Sub-issues'), findsNothing, reason: 'a sub-issue has none');
    await tester.ensureVisible(find.byKey(const Key('planning-parent PL1')));
    await tester.tap(find.byKey(const Key('planning-parent PL1')));
    expect(opened, [('ST1', 'PL1')], reason: 'the parent opens under its story');
    await _page(tester, data);
    expect(find.text('Sub-issues'), findsOneWidget, reason: 'a top-level issue keeps its row');
    expect(find.text('Parent'), findsNothing, reason: 'and names no parent');
  });

  // Harm: a description loses its first line when that line is not the heading the page's header repeats.
  test('only a first Markdown heading opening with the issue is left out of its description', () {
    expect(planningWithoutHeading('# AB1 — A title\n\nThe text.', 'AB1', 'MARKDOWN'), '\nThe text.');
    const longer = '# AB12 — Another\n\nText.'; // not-a-citation
    for (final text in [
      longer,
      '# Why\n\nText.',
      'Text first.\n# AB1 — Later',
      '## AB1x',
      '# AB1.1 — Sub',
      '# Why AB1',
    ]) {
      expect(planningWithoutHeading(text, 'AB1', 'MARKDOWN'), text, reason: 'kept: $text');
    }
    expect(planningWithoutHeading('# Context — x\n\nText.', '', 'MARKDOWN'), '# Context — x\n\nText.');
    expect(planningWithoutHeading('# AB1 note\nBody.', 'AB1', 'JIRA_WIKI'), '# AB1 note\nBody.');
  });

  // Prevents a person's own text being dropped while the issue's JSON head and What must be true are left out.
  test('a Markdown description leaves out the head and the What must be true shown above, and keeps the rest', () {
    const text =
        '# AB1 — A title\n\n```json\n{ "id": "AB1",\n  "state": "New" }\n```\n\n**Why this size.** XS - one file.\n\n'
        '**What must be true.** It holds,\nin two lines.\n\n## Plan\n\n- A step.\n\n```json\n{"kept": true}\n```\n';
    const rest = '**Why this size.** XS - one file.\n\n## Plan\n\n- A step.\n\n```json\n{"kept": true}\n```\n';
    expect(
      planningWithoutHeading(text, 'AB1', 'MARKDOWN', whatMustBeTrueShown: true).trim(),
      rest.trim(),
      reason: 'neither the head nor What must be true is shown twice, and everything else stays',
    );
    expect(
      planningWithoutHeading(text, 'AB1', 'MARKDOWN').trim(),
      '**Why this size.** XS - one file.\n\n**What must be true.** It holds,\nin two lines.\n\n'
      '## Plan\n\n- A step.\n\n```json\n{"kept": true}\n```',
      reason: 'What must be true stays when the page does not show it above',
    );
    const unheaded = 'Text first.\n\n```json\n{"id": "AB1"}\n```\n';
    expect(
      planningWithoutHeading(unheaded, 'AB1', 'MARKDOWN', whatMustBeTrueShown: true),
      unheaded,
      reason: 'a JSON block not right below the heading is the person\'s own',
    );
  });

  // Prevents the Description showing the issue's JSON head and What must be true a second time.
  testWidgets('the issue page shows its head and What must be true nowhere in the description', (tester) async {
    await _page(
      tester,
      _board(
        first: [
          _issue(
            'PL1',
            more: {
              'whatMustBeTrue': 'It holds.',
              'textFormat': 'MARKDOWN',
              'text':
                  '# PL1 — Issue PL1\n\n```json\n{ "id": "PL1" }\n```\n\n**What must be true.** It holds.\n\n'
                  '## Plan\n\n- The plan step.\n',
            },
          ),
        ],
      ),
    );
    final description = [
      for (final text in tester.widgetList<RichText>(
        find.descendant(of: find.byKey(const Key('planning-issue-text')), matching: find.byType(RichText)),
      ))
        text.text.toPlainText(),
    ].join('\n');
    expect(description, contains('The plan step.'), reason: 'the plan stays');
    expect(description, isNot(contains('"id"')), reason: 'the JSON head is left out');
    expect(description, isNot(contains('What must be true')), reason: 'shown once, above');
  });

  // Prevents a person sent to look for a task on the wrong machine, or for a task that already ended.
  testWidgets('a task of the issue says where it ran and that it ended, and opens nothing', (tester) async {
    final data = _board();
    ((data['stories'] as List).first as Map<String, dynamic>)['work'] = {
      'atWork': false,
      'tasks': [
        {
          'task': 'pi-2',
          'containerId': 'c1',
          'machine': 'host-2',
          'repository': 'repo',
          'issues': ['PL1'],
          'state': 'Implementing',
          'done': 'Review',
          'mode': 'AGENT',
          'agent': 'agent',
          'model': 'model',
          'role': mockRole('author'),
          'readLanded': <String>[],
          'since': '2026-01-02T03:04:05Z',
          'atWork': false,
          'ended': {'at': '2026-01-02T04:05:06Z', 'finished': true, 'why': '', 'answer': ''},
        },
      ],
    };
    final tasksOpened = <String>[];
    await _page(tester, data, tasksOpened: tasksOpened);
    final details = [
      for (final text in tester.widgetList<RichText>(
        find.descendant(of: find.byKey(const Key('planning-issue-details')), matching: find.byType(RichText)),
      ))
        text.text.toPlainText(),
    ].join('\n');
    expect(details, contains('pi-2'), reason: 'the task is named');
    expect(details, contains('on host-2'), reason: 'the machine it ran on, as reported');
    expect(details, contains('ended'), reason: 'an ended task says so');
    expect(details, isNot(contains('does not know task')), reason: 'no window words for a task that ended');
    await tester.ensureVisible(find.byKey(const Key('planning-task pi-2')));
    await tester.tap(find.byKey(const Key('planning-task pi-2')), warnIfMissed: false);
    await tester.pump();
    expect(tasksOpened, isEmpty, reason: 'an ended task opens nothing');
  });

  // Prevents a person who cannot reach a running task from its issue.
  testWidgets('a task of the issue at work on this machine says where it runs and opens', (tester) async {
    final data = _board();
    ((data['stories'] as List).first as Map<String, dynamic>)['work'] = {
      'atWork': true,
      'tasks': [
        {
          'task': 'pi-3',
          'containerId': 'c1',
          'machine': 'local',
          'repository': 'repo',
          'issues': ['PL1'],
          'state': 'Implementing',
          'done': 'Review',
          'mode': 'AGENT',
          'agent': 'agent',
          'model': 'model',
          'role': mockRole('author'),
          'readLanded': <String>[],
          'since': '2026-01-02T03:04:05Z',
          'atWork': true,
        },
      ],
    };
    final tasksOpened = <String>[];
    await _page(tester, data, tasksOpened: tasksOpened, taskUnavailable: (_) => null);
    final details = [
      for (final text in tester.widgetList<RichText>(
        find.descendant(of: find.byKey(const Key('planning-issue-details')), matching: find.byType(RichText)),
      ))
        text.text.toPlainText(),
    ].join('\n');
    expect(details, contains('on local'), reason: 'the machine it runs on, as reported');
    await tester.ensureVisible(find.byKey(const Key('planning-task pi-3')));
    await tester.tap(find.byKey(const Key('planning-task pi-3')));
    await tester.pump();
    expect(tasksOpened, ['pi-3'], reason: 'a task at work opens in the window');
  });

  // Harm: the person cannot tell a reviewer's run from an author's, nor where it works or what it holds, and a place
  // from outside is opened by the screen on its own.
  testWidgets('a task of the issue shows its role, place and held items as plain text', (tester) async {
    final data = _board();
    ((data['stories'] as List).first as Map<String, dynamic>)['work'] = {
      'atWork': true,
      'tasks': [
        {
          'task': 'pi-4',
          'containerId': 'c1',
          'machine': 'local',
          'repository': 'repo',
          'issues': ['PL1'],
          'state': 'Implementing',
          'done': 'Review',
          'mode': 'AGENT',
          'agent': 'agent',
          'model': 'model',
          'role': mockRole('reviewer'),
          'readLanded': <String>[],
          'since': '2026-01-02T03:04:05Z',
          'atWork': true,
          'place': {'pullRequest': 'https://github.com/owner/shop/pull/7'},
          'held': 2,
        },
      ],
    };
    await _page(tester, data, taskUnavailable: (_) => null);

    final facts = tester.widget<Text>(find.byKey(const Key('planning-task-run pi-4')));
    expect(facts.data, startsWith('role reviewer · gives points'));
    expect(facts.data, contains('at pull request https://github.com/owner/shop/pull/7'));
    expect(facts.data, endsWith('held 2'));
    expect(
      find.descendant(of: find.byKey(const Key('planning-task-run pi-4')), matching: find.byType(TextButton)),
      findsNothing,
      reason: 'the place is text, never a link the screen opens',
    );
  });

  // Harm: a role the project's work rules add is shown as unknown, so the person cannot tell what the task may do
  // nor that it reads another task's work.
  testWidgets('a task of a role the project names shows its name, what it reads besides and its rights', (
    tester,
  ) async {
    final data = _board();
    ((data['stories'] as List).first as Map<String, dynamic>)['work'] = {
      'atWork': true,
      'tasks': [
        _roleTask(
          'pi-5',
          {
            'name': 'tester',
            'endKind': 'REPORTS_FINDINGS',
            'workspace': 'foreign',
            'readLanded': true,
            'projectServices': false,
            'rights': ['openThreads', 'report'],
          },
          readLanded: ['build-cart'],
        ),
      ],
    };
    await _page(tester, data, taskUnavailable: (_) => null);

    final facts = tester.widget<Text>(find.byKey(const Key('planning-task-run pi-5'))).data!;
    expect(facts, contains('tester'), reason: 'the role by the name the work rules give it');
    expect(facts, contains("in another task's work"), reason: 'its workspace');
    expect(facts, contains('also reads the work of build-cart'), reason: 'what it reads besides');
    expect(facts, contains('rights: openThreads, report'), reason: 'what it may do');
    expect(facts, isNot(contains('writes as')), reason: 'a task writes under its person\'s account, named nowhere');
    expect(facts, contains("without the project's services"));
  });

  // Harm: a role that may reject the work is shown like one that only gives points, so the person does not know a
  // task can turn the work down.
  testWidgets('a task whose role may reject shows the judgment apart from its rights', (tester) async {
    final data = _board();
    ((data['stories'] as List).first as Map<String, dynamic>)['work'] = {
      'atWork': true,
      'tasks': [
        _roleTask('pi-6', {
          'name': 'screener',
          'endKind': 'GIVES_POINTS',
          'workspace': 'foreign',
          'readLanded': false,
          'projectServices': false,
          'rights': ['reply', 'openThreads', 'reject'],
        }),
      ],
    };
    await _page(tester, data, taskUnavailable: (_) => null);

    final facts = tester.widget<Text>(find.byKey(const Key('planning-task-run pi-6'))).data!;
    expect(facts, contains('screener'));
    expect(facts, contains('rights: reply, openThreads ·'));
    expect(facts, contains('judgment: reject'));
    expect(facts, isNot(contains('also reads')), reason: 'the role reads nothing besides');
  });

  // Harm: Porelo refused a start for a rule the role breaks, and the person is not told which rule nor by what,
  // so they cannot set the role right.
  testWidgets('a start refused for a broken rule shows the rule and what breaks it', (tester) async {
    final data = _board();
    ((data['stories'] as List).first as Map<String, dynamic>)['work'] = {
      'atWork': false,
      'tasks': <Map<String, dynamic>>[],
      'issues': [
        _workIssue('PL1', {
          'needsYou': true,
          'reason': 'START_REFUSED',
          'startRefusal': {
            'name': 'StartRuleBroken',
            'parameters': {'rule': 'pushWithoutOwnWork', 'detail': 'readOnly'},
            'detail': '',
          },
        }),
      ],
    };
    await _page(tester, data);

    final said = tester.widget<Text>(find.byKey(const Key('planning-start-refused PL1'))).data!;
    expect(said, contains('the rule pushWithoutOwnWork'));
    expect(said, contains('readOnly'));
  });

  // Harm: an issue a person works by hand is shown as an agent's task with a role, so the person reads rights nobody
  // held.
  testWidgets("an issue worked by hand is shown as the person's, with no role", (tester) async {
    final data = _board();
    ((data['stories'] as List).first as Map<String, dynamic>)['work'] = {
      'atWork': false,
      'tasks': <Map<String, dynamic>>[],
      'issues': [
        _workIssue('PL1', {'reason': 'MANUAL'}),
      ],
    };
    await _page(tester, data);

    final said = tester.widget<Text>(find.byKey(const Key('planning-by-hand PL1'))).data!;
    expect(said, contains('by hand'));
    expect(said, contains("a person's"));
    expect(find.textContaining('rights:'), findsNothing, reason: 'no role, so no rights');
  });

  // Harm: a direction override in an id or a task's name reorders what a tooltip or a link says.
  testWidgets('a task link shows no control or direction character', (tester) async {
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Column(
            children: [BoardTaskLink(name: 'build\u202e\x1b', onOpen: () {}, unavailable: 'gone\u202e')],
          ),
        ),
      ),
    );
    final said = [
      for (final tip in tester.widgetList<Tooltip>(find.byType(Tooltip))) tip.message ?? '',
      for (final text in tester.widgetList<Text>(find.byType(Text))) text.data ?? '',
    ];
    expect(said.where((text) => RegExp('[\u202e\x1b]').hasMatch(text)), isEmpty);
  });
}

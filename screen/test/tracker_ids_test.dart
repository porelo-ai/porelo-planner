import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_gantt.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';
import 'package:porelo_planning/src/shared/shown_names.dart';

import 'support/fake_planning.dart';
import 'support/plan_support.dart';
import 'support/story_work_support.dart';
import 'support/whole_answers.dart';

/// The sort key a tracker with keys gives: its number filled up.
Map<String, dynamic> _named(String id, [String? shortName]) => {
  'id': id,
  'sortKey': 'NOMBA-${id.split('-').last.padLeft(10, '0')}',
  'shortName': shortName ?? id,
};

Map<String, dynamic> _issue(String id) => {
  ..._named(id),
  'repository': 'alpha',
  'title': 'Issue $id',
  'state': 'Backlog',
};

/// A board of a tracker whose ids name no repository: four open stories of one priority.
Map<String, dynamic> _board({String? first = 'one', String? second = 'two'}) => {
  'revision': 'r1',
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'Work',
      'states': ['Backlog'],
    },
    {
      'name': 'Done',
      'states': ['Finished'],
    },
  ],
  'work': <dynamic>[],
  'faults': <dynamic>[],
  'repositories': ['alpha'],
  'stories': [
    for (final (id, state, shortName) in [
      ('NOMBA-502', 'Backlog', null),
      ('NOMBA-99', 'Backlog', null),
      ('NOMBA-123456', 'Backlog', first),
      ('NOMBA-7', 'Backlog', second),
    ])
      {
        ..._named(id),
        'shortName': shortName ?? id,
        'title': 'Story $id',
        'state': state,
        'priority': 'High',
        'link': 'https://example.org/browse/$id',
        'work': null,
        'issues': [
          if (id == 'NOMBA-502') ...[_issue('NOMBA-612'), _issue('NOMBA-98')],
        ],
      },
  ],
};

Future<ProjectBoard> _show(WidgetTester tester, Map<String, dynamic> board) async {
  tester.view
    ..physicalSize = const Size(1280, 1400)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final source = FakePlanningSource(board);
  final client = FakePlanningClient([provider('local', source)]);
  final plans = MachinePlans(client);
  final host = TestHost();
  addTearDown(() async {
    plans.dispose();
    client.dispose();
    host.dispose();
    await source.close();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: planningView(plans: plans, host: host),
      ),
    ),
  );
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  await settle(tester);
  return plans.boards.selected!;
}

void main() {
  // Harm: the person looks for a story where its number would stand, and finds another one there.
  testWidgets('cards of one priority and issues by their ids stand in the order the tracker gives', (tester) async {
    final shown = await _show(tester, _board());
    double top(String key) => tester.getTopLeft(find.byKey(Key(key))).dy;
    expect(top('planning-story NOMBA-99'), lessThan(top('planning-story NOMBA-502')));
    final issues = [...shown.snapshot!.stories.firstWhere((story) => story.id == 'NOMBA-502').issues]
      ..sort(BoardIssueFilter.byIdentifier);
    expect([for (final issue in issues) issue.id], ['NOMBA-98', 'NOMBA-612']);
  });

  // Harm: a folded column names a story by a part of its id no person knows it by, or two by one name; and a
  // person with a screen reader never hears its labels.
  testWidgets('a folded column names a story by its short name, unchanged, else by its whole id', (tester) async {
    Future<void> shows(Map<String, dynamic> board, List<String> names) async {
      (board['stories'] as List)[2]['labels'] = ['build', 'security', 'macos'];
      final shown = await _show(tester, board);
      shown.foldPhase('Work');
      await settle(tester);
      for (final (id, name) in [('NOMBA-123456', names.first), ('NOMBA-7', names.last)]) {
        final tile = find.byKey(Key('planning-story $id'));
        expect(
          find.descendant(of: tile, matching: find.text(name)),
          findsOneWidget,
          reason: '$id as $name',
        );
      }
      await tester.pumpWidget(const SizedBox.shrink());
    }

    final semantics = tester.ensureSemantics();
    await shows(_board(first: '~any/form', second: 'two'), ['~any/form', 'two']);
    await shows(_board(first: null, second: null), ['NOMBA-123456', 'NOMBA-7']);
    await shows(_board(first: 'same', second: 'same'), ['NOMBA-123456', 'NOMBA-7']);
    final shown = await _show(tester, _board()..['stories'][2]['labels'] = ['build', 'security', 'macos']);
    shown.foldPhase('Work');
    await settle(tester);
    expect(
      find.byTooltip('NOMBA-123456 — Story NOMBA-123456 (High)\nLabels: macos, security, build'),
      findsOneWidget,
      reason: 'the tooltip, which a screen reader reads, names every label',
    );
    semantics.dispose();
  });

  // Harm: a plan names a story or an issue by a piece of its id, or two of them alike.
  test('a plan names its stories and issues by their short names, else by their whole ids', () {
    PlanRead plan({String? story, String? issue, String? alone}) {
      final json = smallPlanJson();
      final (stories, placements) = (json['stories'] as List, json['placements'] as List);
      if (story != null) stories[0]['shortName'] = story;
      if (alone != null) stories[1]['shortName'] = placements[0]['shortName'] = alone;
      if (issue != null) placements[1]['shortName'] = issue;
      return planRead(json);
    }

    List<String> names(PlanRead plan) => [
      for (final story in plan.stories) story.short,
      for (final placed in plan.placements) placed.title,
    ];
    expect(names(plan(story: '~s', issue: 'i/1', alone: '#900')), ['~s', '#900', '#900', 'i/1']);
    expect(names(plan()), ['ST9', 'B900', 'B900', 'A1'], reason: 'the whole ids'); // not-a-citation
    expect(names(plan(story: '#7', issue: '#7', alone: '#900')), [
      'ST9',
      '#900',
      '#900',
      'A1',
    ], reason: 'one name twice');
  });

  // Harm: a plan of a project of a tracker with keys cannot be read, or loses which story an issue belongs to.
  test('a plan with ids of a tracker with keys is read with each issue under its story', () {
    final text = jsonEncode(smallPlanJson())
        .replaceAll('ST9', 'NOMBA-502')
        .replaceAll('B900', 'NOMBA-99') // not-a-citation
        .replaceAll('A1', 'NOMBA-98');
    final plan = planRead(jsonDecode(text) as Map<String, dynamic>);
    expect(
      [for (final placed in plan.placements) (placed.story, placed.answer.issue)],
      [('NOMBA-99', 'NOMBA-99'), ('NOMBA-502', 'NOMBA-98')],
    );
  });

  // Harm: the card at the pointer names a story by a piece of its id.
  testWidgets('the card at the pointer in a plan\'s chart names the story by its short name', (tester) async {
    final json = smallPlanJson();
    json['stories'][0]['shortName'] = '~s';
    final plan = planRead(json);
    await tester.pumpWidget(MaterialApp(home: PlanPlacedFacts(plan.placements.last, story: plan.stories.first)));
    expect(find.text('Story ~s A story of the plan'), findsOneWidget);
  });

  // Harm: two items share a short name and the person opens the wrong one.
  test('items shown together are named by a short name only where it is theirs alone', () {
    expect(shownNames([('a', '#1'), ('b', '#1'), ('c', '#2'), ('d', null)]), {'a': 'a', 'b': 'b', 'c': '#2', 'd': 'd'});
  });

  // Harm: the screen again takes an id apart by the form of one tracker, so another tracker's project cannot be used.
  test('the screen\'s code holds the form of no tracker\'s id', () {
    final forms = {
      'a number after a #': RegExp(r'#\)?\(?\[[01]-9\]|#\)?\(?\\d'),
      'letters, then a number': RegExp(r'\[A-Z\](\{[0-9,]+\}|\+|\*)?\)?-?\(?(\[[01]-9\]|\\d)'),
      'a # searched or cut at': RegExp(r'''(split|indexOf|lastIndexOf|contains|startsWith|endsWith)\(\s*r?['"]#'''),
      'a number an id ends in': RegExp(
        r'''(\[0-9\]|\\d)[+*]?\)?\$['"]\)\.(firstMatch|stringMatch)\(\w*\.?(id|issue|story)\b''',
      ),
      'a repository before a #': RegExp(r'''(repository|project)\}?#'''),
    };
    expect(forms['a number after a #']!.hasMatch(r"RegExp(r'^[a-z]+#[1-9][0-9]{0,8}$')"), isTrue);
    expect(forms['letters, then a number']!.hasMatch(r"RegExp(r'^[A-Z]{1,4}[0-9]{1,6}$')"), isTrue);
    expect(forms['a # searched or cut at']!.hasMatch("id.split('#').last"), isTrue);
    expect(forms['a repository before a #']!.hasMatch(r"id.startsWith('${issue.repository}#')"), isTrue);
    final files = [
      for (final file in Directory('lib').listSync(recursive: true).whereType<File>())
        // The mock keeps a tracker of its own, which makes its ids.
        if (file.path.endsWith('.dart') && !file.path.startsWith('lib/src/fake/')) file,
    ];
    expect(files, hasLength(greaterThan(100)));
    expect([
      for (final file in files)
        for (final MapEntry(key: form, value: pattern) in forms.entries)
          if (pattern.hasMatch(file.readAsStringSync())) '${file.path}: $form',
    ], isEmpty);
  });
}

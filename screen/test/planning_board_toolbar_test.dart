import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectRow, ProjectRowState;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/machine_host.dart';
import 'support/story_work_support.dart';
import 'support/whole_work.dart';

const _workflow = [
  {'name': 'Backlog', 'kind': 'WAITING'},
  {'name': 'Implementing', 'kind': 'WORKING'},
  {'name': 'Review', 'kind': 'REVIEW'},
  {'name': 'Finished', 'kind': 'CLOSED'},
];

Map<String, dynamic> _story(String id, String state, String priority) => {
  'id': id,
  'title': 'Story $id',
  'state': state,
  'priority': priority,
  'issues': [
    {'id': '$id-1', 'repository': 'repo', 'title': 'An issue of $id', 'state': state, 'blockedBy': <String>[]},
  ],
};

/// A board that offers its figures and filters, with one planning note.
Map<String, dynamic> _board({int notes = 1}) => {
  'revision': 'r1',
  'states': _workflow,
  'phases': [
    for (final state in _workflow)
      {
        'name': state['name'],
        'states': [state['name']],
      },
  ],
  'work': [
    wholeWorkRule({
      'state': 'Implementing',
      'from': ['Backlog'],
      'done': 'Review',
      'per': 'ISSUE',
      'modes': <String>[],
      'order': '',
    }),
  ],
  'faults': <Object>[],
  'repositories': ['repo'],
  'stories': [_story('SA', 'Backlog', 'Low'), _story('SB', 'Implementing', 'High'), _story('SC', 'Review', 'High')],
  'rules': [
    for (var at = 0; at < notes; at++)
      {'item': 'SA', 'rule': 'StoryPriorityBelowIssue', 'words': 'SA has a lower priority than its open issue SA-$at.'},
  ],
};

Future<MachinePlans> _show(
  WidgetTester tester, {
  Size size = const Size(1600, 1000),
  int notes = 1,
  Widget? pageButton,
  FocusNode? frame,
}) async {
  tester.view
    ..physicalSize = size
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final source = MockPlanningSource()..boards['demo'] = _board(notes: notes);
  final plans = MachinePlans(FakePlanningClient([provider('local', source)]));
  addTearDown(() async {
    plans.dispose();
    await source.end();
  });
  final page = Scaffold(
    body: planningView(plans: plans, host: TestHost(), pageButton: pageButton),
  );
  await tester.pumpWidget(
    MaterialApp(
      home: frame == null ? page : Focus(focusNode: frame, autofocus: true, child: page),
    ),
  );
  await tester.pumpAndSettle();
  for (var tries = 0; tries < 50 && plans.boards.selected?.rules.isEmpty != false; tries++) {
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 10)));
    await tester.pumpAndSettle();
  }
  return plans;
}

/// The words of the text widget keyed [key].
String? _text(WidgetTester tester, String key) => tester.widget<Text>(find.byKey(Key(key))).data;

/// The vertical middle of a widget, to tell whether two stand in one row.
double _middle(WidgetTester tester, Finder finder) => tester.getCenter(finder.first).dy;

void main() {
  // Harm: the board repeats the app bar's title and its description above the lanes, taking their room.
  testWidgets('the board shows no heading and keeps its description and source in its info button', (tester) async {
    await _show(tester);

    expect(find.text('Board'), findsNothing, reason: 'the app bar names the page');
    expect(find.textContaining('by state, the most important first'), findsNothing, reason: 'no description line');
    expect(find.text('From mock'), findsNothing, reason: 'no source line');
    final info = tester.widget<Tooltip>(find.byKey(const Key('planning-board-info')));
    expect(
      info.message,
      'The stories of project demo by state, the most important first.\nFrom mock',
      reason: 'the description and the source in the info button',
    );
  });

  // Harm: the controls above the board take several rows, so the lanes start far down.
  testWidgets('filters, priority, search, reload and the menu stand in one toolbar row', (tester) async {
    await _show(tester);

    final row = _middle(tester, find.byKey(const Key('planning-board-info')));
    for (final key in [
      'planning-stories',
      'planning-segment review',
      'planning-segment blocked',
      'planning-priority',
      'planning-search-open',
      'planning-reload',
      'planning-board-menu',
    ]) {
      expect(_middle(tester, find.byKey(Key(key))), closeTo(row, 4), reason: '$key stands in the toolbar row');
    }
    expect(find.text('Show stories with'), findsNothing, reason: 'the chips need no label line');
    expect(find.byKey(const Key('planning-search')), findsNothing, reason: 'search is a button until opened');
    expect(find.byType(IconButton).hitTestable(), findsWidgets);
    expect(
      tester.widget<IconButton>(find.byKey(const Key('planning-reload'))).tooltip,
      'Reload planning',
      reason: 'reload is an icon that names itself',
    );
  });

  // Harm: the search can no longer be reached, or stays filtering after it was closed.
  testWidgets('the search button opens its field, Escape clears it and the close button closes it', (tester) async {
    final plans = await _show(tester);
    final board = plans.boards.selected!;

    await tester.tap(find.byKey(const Key('planning-search-open')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('planning-search')), findsOneWidget, reason: 'the field opened');
    await tester.enterText(find.byKey(const Key('planning-search')), 'SB');
    await tester.pumpAndSettle();
    expect(board.preferences.search, 'SB', reason: 'the field searches');

    await tester.sendKeyEvent(LogicalKeyboardKey.escape);
    await tester.pumpAndSettle();
    expect(board.preferences.search, '', reason: 'Escape clears the search');
    expect(find.byKey(const Key('planning-search')), findsOneWidget, reason: 'Escape keeps the field open');

    await tester.enterText(find.byKey(const Key('planning-search')), 'SC');
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('planning-search-close')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('planning-search')), findsNothing, reason: 'the field closed');
    expect(board.preferences.search, '', reason: 'closing ends the search');
    expect(find.byKey(const Key('planning-search-open')), findsOneWidget, reason: 'the button is back');
  });

  // Harm: in the window, whose frame around every page holds the focus, the search opens without the cursor, so what the
  // person types goes nowhere until a second click.
  testWidgets('the search takes the cursor from the window\'s frame at each opening', (tester) async {
    final frame = FocusNode(debugLabel: 'frame');
    addTearDown(frame.dispose);
    final plans = await _show(tester, frame: frame);
    final board = plans.boards.selected!;

    for (final word in ['SB', 'SC']) {
      frame.requestFocus();
      await tester.pumpAndSettle();
      expect(frame.hasPrimaryFocus, isTrue, reason: 'the frame holds the focus before the search opens');

      await tester.tap(find.byKey(const Key('planning-search-open')));
      await tester.pumpAndSettle();
      expect(tester.testTextInput.hasAnyClients, isTrue, reason: 'the open field takes what is typed');
      tester.testTextInput.enterText(word);
      await tester.pumpAndSettle();
      expect(board.preferences.search, word, reason: 'typing searches without a second click');

      await tester.tap(find.byKey(const Key('planning-search-close')));
      await tester.pumpAndSettle();
    }
  });

  // Harm: the person comes back to a board whose search still stands open, and has to click into it to type on.
  testWidgets('a kept search has the cursor when the board is shown again and nothing else holds the focus', (
    tester,
  ) async {
    await _show(tester);
    await tester.tap(find.byKey(const Key('planning-search-open')));
    await tester.pumpAndSettle();
    await tester.enterText(find.byKey(const Key('planning-search')), 'SB');
    await tester.pumpAndSettle();

    final page = tester.widget<MaterialApp>(find.byType(MaterialApp));
    await tester.pumpWidget(const SizedBox());
    await tester.pumpWidget(page);
    await tester.pumpAndSettle();

    expect(find.byKey(const Key('planning-search')), findsOneWidget, reason: 'the kept search stands open');
    expect(tester.testTextInput.hasAnyClients, isTrue, reason: 'the field takes what is typed');
  });

  // Harm: the figures fill a boxed band of their own, or a note stands as a line above the lanes.
  testWidgets('the figures are one plain line and a planning note opens from its marker', (tester) async {
    // Wide enough for the test font, whose every letter is as wide as it is high.
    await _show(tester, size: const Size(2800, 1000));

    final summary = find.byKey(const Key('planning-summary'));
    expect(
      find
          .ancestor(of: summary, matching: find.byWidgetPredicate((widget) => widget is Container))
          .evaluate()
          .where((element) => (element.widget as Container).decoration != null),
      isEmpty,
      reason: 'no box around the figures',
    );
    final line = _middle(tester, find.byKey(const Key('planning-summary stories')));
    expect(find.text('SA has a lower priority than its open issue SA-0.'), findsNothing, reason: 'the note waits');
    final marker = find.byKey(const Key('planning-rules'));
    expect(
      find.descendant(of: marker, matching: find.text('1 note')),
      findsOneWidget,
      reason: 'the marker counts',
    );
    expect(_middle(tester, marker), closeTo(line, 6), reason: 'the marker stands in the figures line');

    await tester.tap(marker);
    await tester.pumpAndSettle();
    expect(find.text('SA has a lower priority than its open issue SA-0.'), findsOneWidget, reason: 'the note opens');
  });

  // Harm: at phone width the toolbar overflows or a control falls out of reach.
  testWidgets('at phone width every control stays reachable', (tester) async {
    await _show(tester, size: const Size(360, 740), notes: 3);

    expect(tester.takeException(), isNull, reason: 'nothing overflows');
    for (final key in [
      'planning-board-info',
      'planning-priority',
      'planning-search-open',
      'planning-reload',
      'planning-board-menu',
      'planning-stories',
      'planning-segment review',
      'planning-segment blocked',
      'planning-rules',
    ]) {
      expect(find.byKey(Key(key)).hitTestable(), findsOneWidget, reason: '$key can be reached');
    }
    expect(find.text('3 notes'), findsOneWidget, reason: 'several notes behind one marker');
  });

  // Harm: at phone width the choices crowd the buttons, so an open search or a second project overflows the row.
  testWidgets('at phone width two projects and the open search share a row of their own without overflow', (
    tester,
  ) async {
    tester.view
      ..physicalSize = const Size(360, 740)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final source = MockPlanningSource()..boards['demo'] = _board();
    final plans = MachinePlans(
      FakePlanningClient([
        PlanningProvider(
          name: 'local',
          connected: true,
          projects: ['demo', 'a-project-with-a-long-name'],
          tracker: source,
          planner: source,
        ),
      ]),
    );
    addTearDown(() async {
      plans.dispose();
      await source.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: planningView(
            plans: plans,
            host: MachineHost(
              machine: machineOf('m1', 'Laptop of the person', host: 'laptop'),
              machines: [machineOf('m1', 'Laptop of the person', host: 'laptop')],
              projects: [
                ProjectRow(name: 'demo', state: ProjectRowState.open, needsYou: 2),
                ProjectRow(name: 'a-project-with-a-long-name', state: ProjectRowState.open, needsYou: 0),
              ],
            ),
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const Key('planning-search-open')));
    await tester.pumpAndSettle();

    expect(tester.takeException(), isNull, reason: 'nothing overflows');
    for (final key in [
      'planning-project',
      'planning-priority',
      'planning-search',
      'planning-search-close',
      'planning-reload',
      'planning-board-menu',
    ]) {
      expect(find.byKey(Key(key)).hitTestable(), findsWidgets, reason: '$key can be reached');
    }
    final choices = _middle(tester, find.byKey(const Key('planning-priority')));
    expect(
      _middle(tester, find.byKey(const Key('planning-search'))),
      closeTo(choices, 4),
      reason: 'one row of choices',
    );
    expect(
      _middle(tester, find.byKey(const Key('planning-reload'))),
      lessThan(choices),
      reason: 'the buttons stand in the row above',
    );
  });

  // Harm: the window's page button and the board's own info stand side by side as two equal info icons.
  testWidgets('beside the window\'s page button the board draws no info icon of its own', (tester) async {
    await _show(
      tester,
      pageButton: IconButton(
        key: const Key('window-page-button'),
        tooltip: 'What this page is',
        onPressed: () {},
        icon: const Icon(Icons.info_outline),
      ),
    );

    final toolbar = find.byKey(const Key('planning-toolbar'));
    expect(
      find.descendant(of: toolbar, matching: find.byIcon(Icons.info_outline)),
      findsOneWidget,
      reason: 'one info icon, the window\'s',
    );
    expect(find.byKey(const Key('window-page-button')), findsOneWidget, reason: 'the window\'s button stays');
    final info = find.byKey(const Key('planning-board-info'));
    expect(
      tester.widget<Tooltip>(info).message,
      'The stories of project demo by state, the most important first.\nFrom mock',
      reason: 'the description and the source stay with the board',
    );
    expect(
      find.descendant(of: info, matching: find.byKey(const Key('planning-summary stories'))),
      findsOneWidget,
      reason: 'they are told on the board\'s first figure',
    );
  });

  // Harm: nine filter chips push into the priority choice, so neither a filter nor the priority can be read whole.
  testWidgets('the story filter is one dropdown naming the picked filter, with each filter and its count in its menu', (
    tester,
  ) async {
    final semantics = tester.ensureSemantics();
    await _show(tester);

    final toolbar = find.byKey(const Key('planning-toolbar'));
    expect(
      find.descendant(of: toolbar, matching: find.byType(FilterChip)),
      findsNothing,
      reason: 'no chips',
    );
    expect(_text(tester, 'planning-stories-picked'), 'All', reason: 'the button names the picked filter');
    expect(_text(tester, 'planning-stories-count'), '3', reason: 'and its count');
    expect(find.byKey(const Key('planning-filter implementing')), findsNothing, reason: 'the menu is shut');

    await tester.tap(find.byKey(const Key('planning-stories')));
    await tester.pumpAndSettle();
    expect(
      tester.getSemantics(find.byKey(const Key('planning-filter all'))),
      isSemantics(isChecked: true),
      reason: 'the picked filter is marked',
    );
    expect(
      tester.getSemantics(find.byKey(const Key('planning-filter implementing'))),
      isSemantics(isChecked: false),
      reason: 'another is not',
    );
    expect(_text(tester, 'planning-filter-count implementing'), '1', reason: 'each filter tells its count');

    await tester.tap(find.byKey(const Key('planning-filter implementing')));
    await tester.pumpAndSettle();
    expect(_text(tester, 'planning-stories-picked'), 'Implementing', reason: 'the pick is named');
    expect(_text(tester, 'planning-stories-count'), '1', reason: 'with its count');
    expect(find.byKey(const Key('planning-card SA')), findsNothing, reason: 'the filter keeps SB alone');
    expect(find.byKey(const Key('planning-card SB')), findsOneWidget, reason: 'SB is implemented');
    semantics.dispose();
  });

  // Harm: the stories that need the person lose their one-press filter and their counts in the dropdown's menu.
  testWidgets('a narrow segment filters to Needs your review or Blocked, and a second press goes back to All', (
    tester,
  ) async {
    final semantics = tester.ensureSemantics();
    await _show(tester);

    final row = _middle(tester, find.byKey(const Key('planning-stories')));
    for (final key in ['review', 'blocked']) {
      expect(_middle(tester, find.byKey(Key('planning-segment $key'))), closeTo(row, 4), reason: '$key beside it');
    }
    expect(_text(tester, 'planning-segment-count review'), '1', reason: 'SC waits for review');
    expect(_text(tester, 'planning-segment-count blocked'), '0', reason: 'nothing is blocked');
    expect(
      tester.getSemantics(find.byKey(const Key('planning-segment review'))),
      isSemantics(label: 'Needs your review, 1', isButton: true),
      reason: 'a screen reader says what the icon means',
    );
    expect(
      tester
          .widget<Tooltip>(
            find.ancestor(of: find.byKey(const Key('planning-segment blocked')), matching: find.byType(Tooltip)).first,
          )
          .message,
      startsWith('Blocked'),
      reason: 'a tooltip says it too',
    );

    await tester.tap(find.byKey(const Key('planning-segment review')));
    await tester.pumpAndSettle();
    expect(_text(tester, 'planning-stories-picked'), 'Needs your review', reason: 'the press filters');
    expect(find.byKey(const Key('planning-card SB')), findsNothing, reason: 'SB needs no review');
    await tester.tap(find.byKey(const Key('planning-segment review')));
    await tester.pumpAndSettle();
    expect(_text(tester, 'planning-stories-picked'), 'All', reason: 'a second press goes back to All');

    await tester.tap(find.byKey(const Key('planning-segment blocked')));
    await tester.pumpAndSettle();
    expect(_text(tester, 'planning-stories-picked'), 'Blocked', reason: 'Blocked filters');
    await tester.tap(find.byKey(const Key('planning-segment blocked')));
    await tester.pumpAndSettle();
    expect(_text(tester, 'planning-stories-picked'), 'All', reason: 'and goes back');
    semantics.dispose();
  });

  // Harm: the figures say twice what the segment already counts.
  testWidgets('the figures leave the stories in review and the blocked ones to the segment', (tester) async {
    await _show(tester);

    expect(find.byKey(const Key('planning-summary review')), findsNothing, reason: 'the segment counts them');
    expect(find.byKey(const Key('planning-summary blocked')), findsNothing, reason: 'the segment counts them');
    expect(find.byKey(const Key('planning-summary stories')), findsOneWidget, reason: 'the other figures stay');
  });

  // Harm: the priority choice cuts its own label, so the person reads the priority only in the open menu.
  testWidgets('the priority choice reads its whole label at the desktop width', (tester) async {
    await _show(tester);

    final label = find.descendant(
      of: find.byKey(const Key('planning-priority')),
      matching: find.text('Priority: All priorities'),
    );
    final paragraph = tester.renderObject<RenderParagraph>(find.descendant(of: label, matching: find.byType(RichText)));
    expect(paragraph.didExceedMaxLines, isFalse, reason: 'the label is not cut');
  });
}

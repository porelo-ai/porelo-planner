import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue, Story;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/http_sources.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';
import 'support/whole_answers.dart';

Map<String, dynamic> _issue(String id, List<String> labels) => {
  'id': id,
  'repository': 'repo',
  'title': 'Issue $id',
  'state': 'Backlog',
  'size': 'S',
  'blockedBy': <String>[],
  'parent': null,
  'link': 'https://example.org/issues/$id',
  'worker': 'AGENT',
  'atWork': false,
  'needsYou': false,
  'readingStopped': false,
  'findings': <Map<String, dynamic>>[],
  'labels': labels,
};

/// One story carrying a topic label, its issue PL1 [labels]: by default a topic label and a label of the person's own.
Map<String, dynamic> _board({List<String> labels = const ['documentation', 'needs-design']}) => {
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Implementing', 'kind': 'WORKING'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog', 'Implementing', 'Finished'],
    },
  ],
  'work': <dynamic>[],
  'faults': <dynamic>[],
  'stories': [
    {
      'id': 'ST1',
      'title': 'Labelled story',
      'state': 'Backlog',
      'priority': 'High',
      'link': 'https://example.org/stories/ST1',
      'labels': ['usability'],
      'issues': [_issue('PL1', labels)],
      'work': null,
    },
  ],
  'revision': 'r1',
  'repositories': ['repo'],
};

Future<(MockPlanningSource, ProjectBoard)> _open(WidgetTester tester, {Map<String, dynamic>? data}) async {
  final source = MockPlanningSource()..boards['demo'] = data ?? _board();
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  return (source, board);
}

Future<ItemDetail> _show(WidgetTester tester, ProjectBoard board, {String? issue, double width = 1280}) async {
  tester.view
    ..physicalSize = Size(width, 2000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final detail = ItemDetail(board, 'ST1', issue);
  addTearDown(detail.dispose);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(
          child: ListenableBuilder(
            listenable: detail,
            builder: (_, _) => issue == null
                ? BoardStoryView(
                    detail: detail,
                    onIssue: (_) {},
                    places: runPlaces(detail.board),
                    openLink: (_) async {},
                  )
                : BoardIssueView(
                    detail: detail,
                    onStory: (_) {},
                    onIssue: (_) {},
                    places: runPlaces(detail.board),
                    openLink: (_) async {},
                  ),
          ),
        ),
      ),
    ),
  );
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  await settle(tester);
  return detail;
}

/// Opens the labels of [item], turns each of [toggled] over and saves.
Future<void> _choose(WidgetTester tester, String item, List<String> toggled) async {
  await tester.tap(find.byKey(Key('planning-labels-edit $item')));
  await settle(tester);
  for (final label in toggled) {
    await tester.tap(find.byKey(Key('planning-label-choice $label')));
    await settle(tester);
  }
  await tester.tap(find.byKey(const Key('planning-labels-save')));
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 10)));
  await settle(tester);
}

/// A labels line of PL5 carrying [labels], alone in [room] px.
Future<void> _line(WidgetTester tester, List<String> labels, double room) => tester.pumpWidget(
  MaterialApp(
    home: Scaffold(
      body: Center(
        child: SizedBox(width: room, child: planningLabelsLine('PL5', labels)),
      ),
    ),
  ),
);

List<String> _labelsOf(Map<String, dynamic>? item) => (item!['labels'] as List).cast<String>();

void main() {
  // Harm: labels stretch an issue's row or push its columns aside, or hide how many there are and which, so the person
  // reads a ragged list or misses a label the issue carries.
  for (final width in [600.0, 1280.0]) {
    testWidgets('issue labels stand in one column of their own, one line high, at $width px', (tester) async {
      const five = ['usability', 'tests', 'security', 'documentation', 'needs-design'];
      final long = List.filled(40, 'x').join();
      final data = _board();
      data['stories'][0]['issues'] = [
        _issue('PL0', []),
        _issue('PL2', ['a', 'b']),
        _issue('PL5', five),
        _issue('PLL', [long]),
      ];
      final (_, board) = await _open(tester, data: data);
      await _show(tester, board, width: width);

      final table = find.byType(DataTable);
      final rows = tester.widget<Table>(find.descendant(of: table, matching: find.byType(Table))).children.skip(1);
      double height(TableRow row) =>
          row.children.map((cell) => tester.getSize(find.byWidget(cell)).height).reduce((a, b) => a > b ? a : b);
      expect({for (final row in rows) height(row)}, hasLength(1), reason: 'labels never add a line to a row');
      final heading = tester.getRect(find.descendant(of: table, matching: find.text('Labels')));
      for (final id in ['PL2', 'PL5', 'PLL']) {
        final line = tester.getRect(find.byKey(Key('planning-labels-line $id')));
        expect(line.left, heading.left, reason: '$id\'s labels stand under the Labels heading');
        expect(line.width, 140, reason: 'the Labels column has its own fixed width');
        expect(line.right, lessThan(tester.getRect(find.text('Issue $id')).left), reason: 'before the title');
      }
      expect(find.byKey(const Key('planning-labels-more PL2')), findsNothing, reason: 'two short labels both fit');

      final shown = [
        for (final label in five)
          if (tester.any(find.byKey(Key('planning-label PL5 $label')))) label,
      ];
      expect(shown, isNotEmpty, reason: 'at least the first label is shown');
      expect(shown, five.take(shown.length), reason: 'the first ones, in the planner\'s order');
      final more = find.byKey(const Key('planning-labels-more PL5'));
      expect(
        find.descendant(of: more, matching: find.text('+${five.length - shown.length}')),
        findsOneWidget,
        reason: 'the labels left out are counted',
      );
      final line = find.byKey(const Key('planning-labels-line PL5'));
      final room = tester.getRect(line);
      for (final chip in [for (final label in shown) find.byKey(Key('planning-label PL5 $label')), more]) {
        final rect = tester.getRect(chip);
        expect((rect.left >= room.left, rect.right <= room.right), (true, true), reason: 'no chip leaves the line');
      }
      await tester.ensureVisible(line);
      await tester.longPress(line);
      await tester.pump(const Duration(milliseconds: 800));
      expect(find.text(five.join('\n')), findsOneWidget, reason: 'the tooltip names even the labels left out');

      final longChip = tester.getRect(find.byKey(Key('planning-label PLL $long')));
      expect(longChip.width, lessThanOrEqualTo(140), reason: 'a long label is cut inside its column');
      expect(longChip.height, tester.getSize(find.byKey(const Key('planning-label PL2 a'))).height);
      expect(tester.takeException(), isNull, reason: 'nothing overflows; the table scrolls at narrow widths');
    });
  }

  // Harm: the labels behind `+n` are told only to a pointer that hovers, so a person with a screen reader never
  // learns which labels the item carries.
  testWidgets('a labels line names every label to a screen reader, and its +n how many it leaves out', (tester) async {
    const five = ['usability', 'tests', 'security', 'documentation', 'needs-design'];
    final semantics = tester.ensureSemantics();
    await _line(tester, five, 140);

    final more = find.byKey(const Key('planning-labels-more PL5'));
    final hidden = int.parse(tester.widget<Text>(find.descendant(of: more, matching: find.byType(Text))).data!);
    expect(hidden, greaterThan(0), reason: 'some labels are left out at this width');
    expect(find.bySemanticsLabel('Labels: ${five.join(', ')}'), findsWidgets, reason: 'one node names every label');
    expect(find.bySemanticsLabel('$hidden more labels'), findsWidgets, reason: 'the +n says what it counts');
    expect(find.bySemanticsLabel(five.first), findsNothing, reason: 'no chip is read a second time');
    semantics.dispose();
  });

  // Harm: the labels behind `+n` open only on hover or a long press, so a person at the keyboard cannot read them.
  testWidgets('the keyboard reaches +n and opens the names of every label', (tester) async {
    const five = ['usability', 'tests', 'security', 'documentation', 'needs-design'];
    await _line(tester, five, 140);

    const more = Key('planning-labels-more PL5');
    bool onMore() {
      var found = false;
      primaryFocus?.context?.visitAncestorElements((element) {
        found = element.widget.key == more;
        return !found;
      });
      return found;
    }

    for (var step = 0; step < 5 && !onMore(); step++) {
      await tester.sendKeyEvent(LogicalKeyboardKey.tab);
      await tester.pump();
    }
    expect(onMore(), isTrue, reason: 'Tab reaches the +n chip');
    expect(find.text(five.join('\n')), findsNothing, reason: 'the names are not open yet');
    await tester.sendKeyEvent(LogicalKeyboardKey.enter);
    await tester.pump(const Duration(milliseconds: 800));
    expect(find.text(five.join('\n')), findsOneWidget, reason: 'Enter opens the names of every label');
  });

  // Harm: a labels line in less room than a chip needs draws a `+n` squeezed to nothing, a mark nobody can read.
  for (final room in [6.0, 20.0]) {
    testWidgets('a labels line in $room px, too little for its +n, shows no chip', (tester) async {
      const five = ['usability', 'tests', 'security', 'documentation', 'needs-design'];
      await _line(tester, five, room);

      expect(find.byKey(const Key('planning-labels-more PL5')), findsNothing, reason: 'no squeezed +n');
      expect(find.byType(Chip), findsNothing, reason: 'no chip at all');
      expect(tester.takeException(), isNull, reason: 'nothing overflows');
    });
  }

  // Harm: a card's labels push its marks onto a second line or overflow the card, so cards with labels stand taller
  // than the others and the board reads ragged.
  testWidgets('a card with priority, a warning, a size and five labels keeps its header one line', (tester) async {
    tester.view
      ..physicalSize = const Size(1280, 1400)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final data = _board();
    final story = {
      ...(data['stories'] as List).first as Map<String, dynamic>,
      'size': 'XL',
      'warnings': [
        {
          'kind': 'StateOutsideWorkflow',
          'text': 'Its state is none of the workflow\'s states.',
          'holds': false,
          'holdsChange': false,
        },
      ],
    };
    data['stories'] = [
      {
        ...story,
        'labels': const ['usability', 'tests', 'security', 'documentation', 'needs-design'],
      },
      {...story, 'id': 'ST2', 'labels': const <String>[], 'issues': const <Map<String, dynamic>>[]},
    ];
    final source = FakePlanningSource(data);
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

    Rect header(String id) =>
        tester.getRect(find.ancestor(of: find.byKey(Key('planning-menu $id')), matching: find.byType(Row)).first);
    final with5 = header('ST1');
    expect(with5.width, lessThan(260), reason: 'the card is narrow: its header has ${with5.width} px');
    expect(find.byKey(const Key('planning-warned ST1')), findsOneWidget, reason: 'the warning is marked');
    expect(with5.height, header('ST2').height, reason: 'labels add no line to the header');
    // Where a mark stands in its card's header.
    Offset place(String mark, String id) => tester.getRect(find.byKey(Key('$mark $id'))).topLeft - header(id).topLeft;
    for (final mark in ['planning-warned', 'planning-size']) {
      final (labelled, plain) = (place(mark, 'ST1'), place(mark, 'ST2'));
      expect(labelled.dx, plain.dx, reason: 'labels move no mark sideways: $mark');
      expect(labelled.dy, closeTo(plain.dy, 2), reason: 'labels move no mark to another line: $mark');
    }
    if (tester.any(find.byKey(const Key('planning-labels-more ST1')))) {
      final more = tester.getRect(find.byKey(const Key('planning-labels-more ST1')));
      expect(more.width, greaterThan(0), reason: 'a +n shown is one to read');
      expect(with5.expandToInclude(more), with5, reason: 'the +n stays inside the header');
    }
    expect(tester.takeException(), isNull, reason: 'nothing overflows');
  });

  // Harm: a greyed Labels button whose reason only a hover shows, so a person on touch or keyboard never learns why.
  testWidgets('a greyed Labels button says why in text beside it, and nothing overflows at 390 px', (tester) async {
    tester.view
      ..physicalSize = const Size(390, 800)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    const why = 'A warning holds this issue back, so its labels cannot be changed now.';
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: BoardLabelsEdit(item: 'PL1', labels: const ['tests'], unavailable: why, onSave: (_) {}),
        ),
      ),
    );
    expect(find.text(why), findsOneWidget, reason: 'the reason stands as text, not on hover alone');
    expect(
      tester.widget<TextButton>(find.byKey(const Key('planning-labels-edit PL1'))).onPressed,
      isNull,
      reason: 'the button is greyed',
    );
    expect(tester.takeException(), isNull, reason: 'nothing overflows');

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: BoardLabelsEdit(item: 'PL1', labels: const ['tests'], unavailable: null, onSave: (_) {}),
        ),
      ),
    );
    expect(find.text(why), findsNothing, reason: 'an open button needs no reason');
  });

  // Harm: the labels the person reads differ from those the planner reported, a label of the person's own lost on the
  // way, so a choice of topic labels is made over labels the item does not carry.
  test('an issue and a story read the labels the planner reports, and none when it reports none', () {
    final issue = Issue.fromJson(wholeIssue(_issue('PL1', ['documentation', 'needs-design'])));
    expect(issue.labels, ['documentation', 'needs-design'], reason: 'every label, the person\'s own among them');
    expect(issue.withState('Finished').labels, issue.labels, reason: 'a move keeps them');
    final story = Story.fromJson(wholeStory(_board()['stories'][0] as Map<String, dynamic>));
    expect(story.labels, ['usability']);
    expect(story.issues.single.labels, ['documentation', 'needs-design'], reason: 'its issues\' own');
    expect(story.withMoves(const {}, 'Finished').labels, ['usability'], reason: 'a move keeps them');
    expect(Issue.fromJson(wholeIssue({'id': 'PL2'})).labels, isEmpty, reason: 'none reported reads as none');
    expect(Story.fromJson(wholeStory({'id': 'ST2'})).labels, isEmpty, reason: 'none reported reads as none');
  });

  // Harm: a label of the person's own hidden on the board or the page, so the person sets topic labels without seeing
  // what the item carries.
  testWidgets('a card, an issue row and both pages show every label, the person\'s own among them', (tester) async {
    tester.view
      ..physicalSize = const Size(1280, 1400)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    const storyLabels = ['usability', 'tests', 'security', 'documentation', 'needs-design'];
    final data = _board();
    data['stories'][0]['labels'] = storyLabels;
    final source = FakePlanningSource(data);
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
    final line = find.byKey(const Key('planning-labels-line ST1'));
    expect(line, findsOneWidget, reason: 'the card keeps labels on one line');
    final id = find.descendant(of: find.byKey(const Key('planning-story ST1')), matching: find.text('ST1'));
    final header = tester.getRect(id);
    final labels = tester.getRect(line);
    expect(labels.center.dy, closeTo(header.center.dy, 1), reason: 'labels share the card\'s header line');
    expect(find.byKey(const Key('planning-labels-more ST1')), findsOneWidget);
    await tester.longPress(line);
    await tester.pump(const Duration(milliseconds: 800));
    expect(find.text(storyLabels.join('\n')), findsOneWidget, reason: 'the card\'s tooltip names every label');
    await tester.tapAt(const Offset(1, 1));
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-expand ST1')));
    await settle(tester);
    for (final label in ['documentation', 'needs-design']) {
      expect(find.byKey(Key('planning-label PL1 $label')), findsOneWidget, reason: '$label on the issue\'s row');
    }

    final (_, board) = await _open(tester);
    await _show(tester, board);
    expect(find.byKey(const Key('planning-label ST1 usability')), findsOneWidget, reason: 'on the story\'s page');
    final issueLabels = find.byKey(const Key('planning-labels-line PL1'));
    await tester.ensureVisible(issueLabels);
    await tester.longPress(issueLabels);
    await tester.pump(const Duration(milliseconds: 800));
    expect(find.text('documentation\nneeds-design'), findsOneWidget, reason: 'the issue list names every label');
    await tester.pumpWidget(const SizedBox.shrink());
    await _show(tester, board, issue: 'PL1');
    for (final label in ['documentation', 'needs-design']) {
      expect(find.byKey(Key('planning-label PL1 $label')), findsOneWidget, reason: '$label on the issue\'s page');
    }
  });

  // Harm: a labels edit sent for another item, without the version shown, with a label of the person's own the
  // planner would refuse, or one that takes the person's own label off the item.
  testWidgets('the issue page saves the topic labels chosen against the version shown, the person\'s own kept', (
    tester,
  ) async {
    final (source, board) = await _open(tester);
    await _show(tester, board, issue: 'PL1');
    expect(
      find.byKey(const Key('planning-label-choice needs-design')),
      findsNothing,
      reason: 'the edit is not open yet',
    );
    await tester.tap(find.byKey(const Key('planning-labels-edit PL1')));
    await settle(tester);
    for (final label in planningTopicLabels) {
      expect(find.byKey(Key('planning-label-choice $label')), findsOneWidget, reason: '$label is offered');
    }
    expect(
      find.byKey(const Key('planning-label-choice needs-design')),
      findsNothing,
      reason: 'the person\'s own label is not the planner\'s to set',
    );
    expect(find.byKey(const Key('planning-labels-kept')), findsOneWidget, reason: 'it is shown as kept');
    await tester.tap(find.byKey(const Key('planning-labels-cancel')));
    await settle(tester);

    await _choose(tester, 'PL1', ['documentation', 'tests']);
    expect(source.labelsCalls, [
      {
        'project': 'demo',
        'item': 'PL1',
        'story': false,
        'labels': ['tests'],
        'seen': {'PL1': isA<String>()},
      },
    ], reason: 'one call naming the topic labels after the save, against the version of PL1 shown');
    expect(
      _labelsOf(mockPlanningIssue(source.boards['demo']!, 'PL1')),
      unorderedEquals(['needs-design', 'tests']),
      reason: 'the planner saved them and kept the person\'s own',
    );
    expect(find.byKey(const Key('planning-labels-problem')), findsNothing, reason: 'nothing was refused');
  });

  // Harm: a topic label GitHub holds as Tests cannot be taken off, or is sent beside tests, since the screen took it
  // for a label of the person's own.
  testWidgets('a label carried as Tests is the topic label tests: shown chosen, and taken off when left out', (
    tester,
  ) async {
    final (source, board) = await _open(tester, data: _board(labels: ['Tests', 'needs-design']));
    await _show(tester, board, issue: 'PL1');
    expect(find.byKey(const Key('planning-label PL1 Tests')), findsOneWidget, reason: 'shown as the item carries it');
    await tester.tap(find.byKey(const Key('planning-labels-edit PL1')));
    await settle(tester);
    expect(
      tester.widget<FilterChip>(find.byKey(const Key('planning-label-choice tests'))).selected,
      isTrue,
      reason: 'the topic label it carries is chosen',
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-labels-kept'))).data,
      isNot(contains('Tests')),
      reason: 'it is not kept as a label of the person\'s own',
    );
    await tester.tap(find.byKey(const Key('planning-labels-cancel')));
    await settle(tester);

    await _choose(tester, 'PL1', ['tests']);
    expect(source.labelsCalls.single['labels'], isEmpty, reason: 'the topic label left out');
    expect(_labelsOf(mockPlanningIssue(source.boards['demo']!, 'PL1')), [
      'needs-design',
    ], reason: 'taken off, the person\'s own kept');
  });

  // Harm: the mock saves a new revision where the planner saves nothing, so the window's tests pass on a change the
  // planner never makes.
  test('the mock board takes a topic label carried in another case as carried', () async {
    final source = MockPlanningSource()..boards['demo'] = _board(labels: ['Tests', 'needs-design']);
    addTearDown(source.end);
    final versions = mockItemVersions(source.boards['demo']!);
    expect(
      await source.setLabels('demo', 'PL1', ['tests'], {'PL1': versions['PL1']!}, story: false),
      'r1',
      reason: 'the topic labels it carries save nothing',
    );
  });

  // Harm: a label name that hides or turns text is shown or named back as another label than the one it is.
  test('a label name holds no character that hides or turns text, a tag character among them', () async {
    for (final hidden in [
      0x00,
      0x1f,
      0x7f,
      0x85,
      0x9f,
      0xad,
      0x034f,
      0x061c,
      0x180e,
      0x200b,
      0x200f,
      0x202a,
      0x202e,
      0x2060, //
      0x2064,
      0x2066,
      0x206f,
      0xfeff,
      0x2028,
      0x2029,
      0xe0000,
      0xe0001,
      0xe0041,
      0xe007f,
    ]) {
      expect(planningLabelName('a${String.fromCharCode(hidden)}b'), isFalse, reason: 'U+${hidden.toRadixString(16)}');
    }
    for (final name in ['needs-design', 'Größe 🙂', 'a${String.fromCharCode(0xe0080)}b']) {
      expect(planningLabelName(name), isTrue, reason: name);
    }
    final source = HttpSources(() async => fail('no planner may be called'));
    addTearDown(source.close);
    try {
      await source.tracker.setLabels('demo', 'repo#7', ['a${String.fromCharCode(0xe0041)}b'], const {}, story: false);
      fail('the label was not refused');
    } on PlanningRefusal catch (refused) {
      expect((refused.name, refused.parameters['label']), ('LabelNotAllowed', ''), reason: 'never named back');
    }
  });

  // Harm: a story's labels written to an issue of the same reference, or not at all.
  testWidgets('the story page saves the story\'s topic labels as a story\'s', (tester) async {
    final (source, board) = await _open(tester);
    await _show(tester, board);
    await _choose(tester, 'ST1', ['security']);
    expect(source.labelsCalls, [
      {
        'project': 'demo',
        'item': 'ST1',
        'story': true,
        'labels': ['security', 'usability'],
        'seen': {'ST1': isA<String>()},
      },
    ], reason: 'one call for the story, against its version shown');
    expect(
      _labelsOf(mockPlanningStory(source.boards['demo']!, 'ST1')),
      unorderedEquals(['security', 'usability']),
      reason: 'the planner saved them',
    );
  });

  // Harm: labels GitHub dropped are taken as saved, or the planner's refusal is lost, so the person believes the item
  // carries labels it does not.
  testWidgets('labels the tracker did not keep, or a label the planner does not set, stand in the screen\'s words', (
    tester,
  ) async {
    final (source, board) = await _open(tester);
    source.labelsFailure = mockRefusal('LabelsNotKept', {'repository': 'repo', 'item': 'PL1'});
    await _show(tester, board, issue: 'PL1');
    await _choose(tester, 'PL1', ['tests']);
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-labels-problem'))).data,
      allOf(contains('repo'), contains('PL1'), contains('did not keep')),
      reason: 'the screen says the labels were not kept, and where',
    );
    expect(_labelsOf(mockPlanningIssue(source.boards['demo']!, 'PL1')), [
      'documentation',
      'needs-design',
    ], reason: 'nothing saved');

    source.labelsFailure = mockRefusal('LabelNotAllowed', {'item': 'PL1', 'label': 'bug'});
    await _choose(tester, 'PL1', ['tests']);
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-labels-problem'))).data,
      allOf(contains('bug'), contains('topic and platform labels'), contains('macos')),
      reason: 'the screen names the label refused',
    );
  });

  // Harm: the mock board takes a label the planner refuses, takes the person's own label off, or saves over a change
  // made meanwhile, so the window's tests pass on what the planner never does.
  test('the mock board sets only topic labels, keeps the person\'s own, and checks the version seen', () async {
    final source = MockPlanningSource()..boards['demo'] = _board();
    addTearDown(source.end);
    final versions = mockItemVersions(source.boards['demo']!);
    Future<PlanningRefusal> refusal(Future<Object?> call) async {
      try {
        await call;
      } on PlanningRefusal catch (refused) {
        return refused;
      }
      fail('the call was not refused');
    }

    final refused = await refusal(source.setLabels('demo', 'PL1', ['bug'], {'PL1': versions['PL1']!}, story: false));
    expect((refused.name, refused.parameters['label']), ('LabelNotAllowed', 'bug'), reason: 'outside the topics');
    expect(
      (await refusal(source.setLabels('demo', 'PL1', ['tests'], {'PL1': 'stale'}, story: false))).name,
      'ItemChanged',
      reason: 'a version other than the one it stands at',
    );
    expect(_labelsOf(mockPlanningIssue(source.boards['demo']!, 'PL1')), ['documentation', 'needs-design']);

    final revision = await source.setLabels('demo', 'PL1', ['tests'], {'PL1': versions['PL1']!}, story: false);
    expect(revision, isNot('r1'), reason: 'a change is a new revision');
    expect(_labelsOf(mockPlanningIssue(source.boards['demo']!, 'PL1')), unorderedEquals(['needs-design', 'tests']));
    final again = mockItemVersions(source.boards['demo']!)['PL1']!;
    expect(
      await source.setLabels('demo', 'PL1', ['tests'], {'PL1': again}, story: false),
      revision,
      reason: 'the same labels save nothing',
    );
  });

  // Harm: a platform label hidden among the topics, or one carried as Windows sent beside windows or kept when left
  // out, since the screen took it for a label of the person's own.
  testWidgets('the platform labels are a group of their own, saved as the topics are', (tester) async {
    final (source, board) = await _open(tester, data: _board(labels: ['tests', 'Windows', 'needs-design']));
    await _show(tester, board, issue: 'PL1');
    await tester.tap(find.byKey(const Key('planning-labels-edit PL1')));
    await settle(tester);
    expect(find.byKey(const Key('planning-labels-platforms')), findsOneWidget, reason: 'the platforms are named');
    final heading = tester.getTopLeft(find.byKey(const Key('planning-labels-platforms'))).dy;
    for (final label in planningPlatformLabels) {
      expect(
        tester.getTopLeft(find.byKey(Key('planning-label-choice $label'))).dy,
        greaterThan(heading),
        reason: '$label stands under the platforms\' heading',
      );
    }
    expect(
      tester.getTopLeft(find.byKey(const Key('planning-label-choice usability'))).dy,
      lessThan(heading),
      reason: 'the topics stand above it',
    );
    expect(
      tester.widget<FilterChip>(find.byKey(const Key('planning-label-choice windows'))).selected,
      isTrue,
      reason: 'Windows carried is the platform label windows',
    );
    await tester.tap(find.byKey(const Key('planning-labels-cancel')));
    await settle(tester);

    await _choose(tester, 'PL1', ['windows', 'macos']);
    expect(source.labelsCalls.single['labels'], [
      'tests',
      'macos',
    ], reason: 'windows taken off, macos put on, in the planner\'s order');
    expect(
      _labelsOf(mockPlanningIssue(source.boards['demo']!, 'PL1')),
      unorderedEquals(['needs-design', 'tests', 'macos']),
      reason: 'the person\'s own label kept',
    );
  });
}

import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';
import 'support/whole_answers.dart' show boardRead;

/// A source whose watch shows a board only when the test sends it, so the time between a save's answer and the
/// board that carries it can be seen.
class _Source extends FakePlanningSource {
  _Source(super.board, {this.apart = false});

  /// Whether the board is joined of a workflow and a story list, which say nothing of the tracker's priorities.
  final bool apart;

  final watches = <String, StreamController<BoardSnapshot>>{};

  void send(String project) => watches[project]!.add(_shown);

  BoardSnapshot get _shown => apart
      ? BoardSnapshot.fromParts(
          boardRead({...board}..remove('stories')),
          boardRead({'revision': board['revision'], 'stories': mockVersionedStories(board)}),
        )
      : versioned(board);

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    final watch = StreamController<BoardSnapshot>();
    // A stream opened anew brings the board first, as the planner's does; the first one the test feeds.
    if (watches.containsKey(project)) watch.add(_shown);
    watches[project] = watch;
    return watch.stream;
  }

  @override
  Future<void> close() async {
    for (final watch in watches.values) {
      if (!watch.isClosed) await watch.close();
    }
    await super.close();
  }
}

/// The small board with both stories waiting in Backlog, the first at High and the second at Medium.
Map<String, dynamic> _oneColumn() {
  final board = smallBoard();
  return {
    ...board,
    'stories': [
      for (final story in (board['stories'] as List).cast<Map<String, dynamic>>()) {...story, 'state': 'Backlog'},
    ],
  };
}

/// [_oneColumn] with no priority on S2, of a tracker that has the priorities [offered].
Map<String, dynamic> _withoutPriority(List<String> offered) {
  final board = _oneColumn();
  return {
    ...board,
    'priorities': offered,
    'stories': [
      for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
        story['id'] == 'S2' ? {...story, 'priority': ''} : story,
    ],
  };
}

Future<MachinePlans> _show(WidgetTester tester, _Source source) async {
  tester.view
    ..physicalSize = const Size(1280, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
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
  source.send('demo');
  await settle(tester);
  return plans;
}

List<String> _ids(List<Story> stories) => [for (final story in stories) story.id];

void main() {
  // Harm: a priority chosen on the card that never reaches the planner, or one shown as saved before the board
  // carries it, sorts the person's stories by a priority the store does not hold.
  testWidgets('a priority chosen in the card menu is sent and stays pending until the board carries it', (
    tester,
  ) async {
    final source = _Source(_oneColumn());
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;
    expect(_ids(board.cards('Backlog')), ['S1', 'S2'], reason: 'High sorts before Medium');

    await tester.tap(find.byKey(const Key('planning-menu S2')));
    await settle(tester);
    await tester.tap(find.widgetWithText(SubmenuButton, 'Priority'));
    await settle(tester);
    await tester.tap(find.byKey(const ValueKey<String>('planning-priority S2 Highest')));
    await settle(tester);

    expect(source.priorities, [('demo', 'S2', 'Highest', 'r1')], reason: 'the choice is sent at the shown revision');
    expect(board.pendingPriorities, {'S2': 'Highest'}, reason: 'pending until the board carries it');
    expect(find.byKey(const Key('planning-priority-pending S2')), findsOneWidget, reason: 'the card shows it pending');
    expect(_ids(board.cards('Backlog')), ['S1', 'S2'], reason: 'the board sorts by what it carries');

    source.send('demo');
    await settle(tester);

    expect(board.pendingPriorities, isEmpty, reason: 'the board carries the priority now');
    expect(find.byKey(const Key('planning-priority-pending S2')), findsNothing, reason: 'nothing is pending');
    expect(_ids(board.cards('Backlog')), ['S2', 'S1'], reason: 'the board sorts the story by its new priority');
  });

  // Harm: the card's menu runs past the window with a line for each priority, or its own priority can be chosen.
  testWidgets('a card menu holds the five priorities in one Priority group beside starting and stopping work', (
    tester,
  ) async {
    final source = _Source(_oneColumn());
    await _show(tester, source);

    await tester.tap(find.byKey(const Key('planning-menu S2')));
    await settle(tester);
    expect(find.byKey(const ValueKey<String>('planning-start S2')), findsOneWidget, reason: 'Start work… stands alone');
    expect(find.byKey(const ValueKey<String>('planning-stop S2')), findsOneWidget, reason: 'Stop work stands alone');
    expect(find.widgetWithText(SubmenuButton, 'Priority'), findsOneWidget, reason: 'one entry holds the priorities');
    expect(
      find.byKey(const ValueKey<String>('planning-priority S2 Highest')),
      findsNothing,
      reason: 'the priorities wait in their group',
    );

    await tester.tap(find.widgetWithText(SubmenuButton, 'Priority'));
    await settle(tester);
    for (final priority in planningPriorities) {
      expect(
        find.byKey(ValueKey<String>('planning-priority S2 $priority')),
        findsOneWidget,
        reason: 'the group lists $priority',
      );
    }
    expect(
      tester.widget<MenuItemButton>(find.byKey(const ValueKey<String>('planning-priority S2 Medium'))).enabled,
      isFalse,
      reason: 'the story\'s own priority cannot be chosen',
    );
    expect(find.text('Unavailable: it is the story\'s priority'), findsOneWidget, reason: 'its reason is said');

    await tester.tap(find.byKey(const ValueKey<String>('planning-priority S2 Medium')), warnIfMissed: false);
    await settle(tester);
    expect(source.priorities, isEmpty, reason: 'nothing is sent for the priority it has');
  });

  // Harm: a priority the tracker has no option for is offered, chosen and refused, or taken for one that was saved.
  testWidgets('a card menu offers only the priorities the tracker has, and none where it has none', (tester) async {
    final source = _Source({
      ..._oneColumn(),
      'priorities': ['Highest', 'High', 'Medium', 'Low'],
    });
    final plans = await _show(tester, source);

    await tester.tap(find.byKey(const Key('planning-menu S2')));
    await settle(tester);
    await tester.tap(find.widgetWithText(SubmenuButton, 'Priority'));
    await settle(tester);
    expect(
      find.byKey(const ValueKey<String>('planning-priority S2 Low')),
      findsOneWidget,
      reason: 'the tracker has it',
    );
    expect(find.byKey(const ValueKey<String>('planning-priority S2 Lowest')), findsNothing, reason: 'it has no Lowest');
    await tester.sendKeyEvent(LogicalKeyboardKey.escape);
    await settle(tester);
    await tester.sendKeyEvent(LogicalKeyboardKey.escape);
    await settle(tester);

    expect(await plans.boards.selected!.setPriority('S2', 'Lowest'), isFalse, reason: 'the board refuses it itself');
    expect(source.priorities, isEmpty, reason: 'nothing reached the planner');

    source
      ..board = {...source.board, 'revision': 'r2', 'priorities': <String>[]}
      ..send('demo');
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-menu S2')));
    await settle(tester);
    expect(find.byKey(const ValueKey<String>('planning-start S2')), findsOneWidget, reason: 'the menu is open');
    expect(find.widgetWithText(SubmenuButton, 'Priority'), findsNothing, reason: 'a tracker without priorities');
  });

  // Harm: a filter kept from another project hides a story, and nothing on the board says so or takes it back.
  testWidgets('a tracker without priorities has no badge and no filter, and a kept filter hides nothing', (
    tester,
  ) async {
    final source = _Source(_withoutPriority(const []));
    final plans = await _show(tester, source);
    plans.boards.selected!.filter(PriorityLimit.highest);
    await settle(tester);

    expect(find.byKey(const Key('planning-story S2')), findsOneWidget, reason: 'the kept filter hides nothing');
    expect(find.text('Priority not reported'), findsNothing, reason: 'nothing is missing');
    expect(find.byKey(const Key('planning-priority')), findsNothing, reason: 'there is nothing to filter by');
  });

  // Harm: a priority that got lost looks like a tracker without priorities.
  testWidgets('a story without a priority says so where the tracker has priorities', (tester) async {
    await _show(tester, _Source(_withoutPriority(const ['High', 'Medium'])));

    expect(find.text('Priority not reported'), findsWidgets);
    expect(find.byKey(const Key('planning-priority')), findsOneWidget);
  });

  // Harm: a tracker whose priorities could not be read looks like one that has none.
  testWidgets('a story without a priority says so where the priorities were not reported', (tester) async {
    await _show(tester, _Source(_withoutPriority(const []), apart: true));

    expect(find.text('Priority not reported'), findsWidgets);
    expect(find.byKey(const Key('planning-priority')), findsOneWidget);
  });

  // Harm: the story's page offers a priority the tracker lacks, or a menu of priorities where it has none.
  testWidgets('the story page offers only the priorities the tracker has, and no choice where it has none', (
    tester,
  ) async {
    final backend = MockPlanningSource();
    backend.boards['demo'] = {
      ...backend.board('demo'),
      'priorities': ['Highest', 'High', 'Medium', 'Low'],
    };
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    final detail = ItemDetail(board, 'ST291', null);
    addTearDown(() async {
      detail.dispose();
      board.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: ListenableBuilder(
              listenable: detail,
              builder: (_, _) => BoardStoryView(
                detail: detail,
                onIssue: (_) {},
                places: runPlaces(detail.board),
                openLink: (_) async {},
              ),
            ),
          ),
        ),
      ),
    );
    await settle(tester);

    await tester.tap(find.byKey(const Key('planning-priority ST291')));
    await settle(tester);
    expect(find.byKey(const Key('planning-priority-to ST291 Low')), findsOneWidget, reason: 'the tracker has it');
    expect(find.byKey(const Key('planning-priority-to ST291 Lowest')), findsNothing, reason: 'it has no Lowest');
    await tester.sendKeyEvent(LogicalKeyboardKey.escape);
    await settle(tester);

    backend.push('demo', {...backend.board('demo'), 'revision': 'r-none', 'priorities': <String>[]});
    await settle(tester);
    expect(find.byKey(const Key('planning-story-head ST291')), findsOneWidget, reason: 'the page still shows');
    expect(find.byKey(const Key('planning-priority ST291')), findsNothing, reason: 'a tracker without priorities');
  });

  // Harm: a refused priority left pending shows a priority the store refused as if it were coming.
  testWidgets('a refused priority is dropped and its refusal shown', (tester) async {
    final source = _Source(_oneColumn())
      ..priorityFailure = const PlanningRefusal('ItemChanged', {
        'changed': ['S2'],
      });
    final plans = await _show(tester, source);
    final board = plans.boards.selected!;

    expect(await board.setPriority('S2', 'Low'), isFalse, reason: 'the planner refused it');

    expect(source.priorities, hasLength(1), reason: 'the choice was sent once');
    expect(board.pendingPriorities, isEmpty, reason: 'nothing stays pending after a refusal');
    expect(board.actionProblem, isNotNull, reason: 'the refusal is shown');
  });

  // Harm: a priority below the story's open issues offered as a choice, which the planner refuses after the person
  // picked it, or the reason it cannot be chosen left unsaid.
  testWidgets('a card menu offers no priority below the story\'s open issues and says why', (tester) async {
    final board = _oneColumn();
    final source = _Source({
      ...board,
      'stories': [
        for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
          story['id'] == 'S2' ? {...story, 'leastPriority': 'Medium'} : story,
      ],
    });
    final plans = await _show(tester, source);

    await tester.tap(find.byKey(const Key('planning-menu S2')));
    await settle(tester);
    await tester.tap(find.widgetWithText(SubmenuButton, 'Priority'));
    await settle(tester);
    for (final (priority, enabled) in [('Highest', true), ('High', true), ('Low', false), ('Lowest', false)]) {
      expect(
        tester.widget<MenuItemButton>(find.byKey(ValueKey<String>('planning-priority S2 $priority'))).enabled,
        enabled,
        reason: '$priority against the least priority Medium',
      );
    }
    expect(
      find.text('Unavailable: its open issues ask for Medium or higher'),
      findsNWidgets(2),
      reason: 'Low and Lowest say why',
    );

    expect(await plans.boards.selected!.setPriority('S2', 'Low'), isFalse, reason: 'the board refuses it itself');
    expect(source.priorities, isEmpty, reason: 'nothing reached the planner');
    expect(plans.boards.selected!.actionProblem, 'No priority: its open issues ask for Medium or higher.');
  });

  // Harm: the story page offering a priority the planner refuses.
  testWidgets('the story page offers no priority below the story\'s open issues', (tester) async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    final detail = ItemDetail(board, 'ST291', null);
    addTearDown(() async {
      detail.dispose();
      board.dispose();
      await backend.end();
    });
    backend.leastPriorityOf('demo', 'ST291', 'High');
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: ListenableBuilder(
              listenable: detail,
              builder: (_, _) => BoardStoryView(
                detail: detail,
                onIssue: (_) {},
                places: runPlaces(detail.board),
                openLink: (_) async {},
              ),
            ),
          ),
        ),
      ),
    );
    await settle(tester);

    await tester.tap(find.byKey(const Key('planning-priority ST291')));
    await settle(tester);
    expect(
      tester.widget<PopupMenuItem<String>>(find.byKey(const Key('planning-priority-to ST291 Highest'))).enabled,
      isTrue,
    );
    expect(
      tester.widget<PopupMenuItem<String>>(find.byKey(const Key('planning-priority-to ST291 High'))).enabled,
      isTrue,
    );
    expect(
      tester.widget<PopupMenuItem<String>>(find.byKey(const Key('planning-priority-to ST291 Medium'))).enabled,
      isFalse,
      reason: 'below High',
    );
    expect(find.text('Medium (its open issues ask for High or higher)'), findsOneWidget, reason: 'the reason is said');
    await tester.tap(find.byKey(const Key('planning-priority-to ST291 Lowest')), warnIfMissed: false);
    await settle(tester);
    expect(backend.priorityCalls, isEmpty, reason: 'a disabled choice sends nothing');
  });

  // Harm: the mock board saving a priority the planner refuses, so the window's tests pass against a wrong board.
  test('the mock board refuses a priority below the story\'s open issues as the planner does', () async {
    final backend = MockPlanningSource();
    addTearDown(backend.end);
    backend.leastPriorityOf('demo', 'ST291', 'High');
    final versions = mockItemVersions(backend.board('demo'));
    await expectLater(
      backend.setPriority('demo', 'ST291', 'Lowest', {'ST291': versions['ST291']!}),
      throwsA(isA<PlanningRefusal>().having((r) => r.name, 'name', 'MoveNotAllowed')),
    );
  });

  // Harm: a priority sent against no board, or while a save runs, would be refused as stale or race the save.
  test('no priority is sent while the board is not live', () async {
    final source = _Source(_oneColumn());
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(() async {
      board.dispose();
      await source.close();
    });

    expect(board.priorityUnavailable('S2'), isNotNull, reason: 'no board was shown yet');
    expect(await board.setPriority('S2', 'Low'), isFalse, reason: 'nothing is sent');
    expect(source.priorities, isEmpty, reason: 'the source was never asked');
  });

  // Harm: a priority chosen on the story's page that never reaches the planner, or one shown as saved before it is.
  testWidgets('a priority chosen on the story page is sent and stays pending until the board carries it', (
    tester,
  ) async {
    final backend = MockPlanningSource()..moveGate = Completer<void>();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    final detail = ItemDetail(board, 'ST291', null);
    addTearDown(() async {
      detail.dispose();
      board.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: ListenableBuilder(
              listenable: detail,
              builder: (_, _) => BoardStoryView(
                detail: detail,
                onIssue: (_) {},
                places: runPlaces(detail.board),
                openLink: (_) async {},
              ),
            ),
          ),
        ),
      ),
    );
    await settle(tester);

    await tester.tap(find.byKey(const Key('planning-priority ST291')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-priority-to ST291 Lowest')));
    await settle(tester);

    expect(backend.priorityCalls.single['priority'], 'Lowest', reason: 'the choice is sent');
    expect(find.byKey(const Key('planning-priority-pending ST291')), findsOneWidget, reason: 'shown pending');

    backend.moveGate!.complete();
    await settle(tester);

    expect(board.pendingPriorities, isEmpty, reason: 'the board carries the priority now');
    expect(find.byKey(const Key('planning-priority-pending ST291')), findsNothing, reason: 'nothing is pending');
    expect(
      board.stories.firstWhere((story) => story.id == 'ST291').priority,
      'Lowest',
      reason: 'the board shows the saved priority',
    );
  });
}

import 'dart:convert';
import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show Issue, Move, MovePreview, MoveWarningKind, Moves, ProjectRow, ProjectRowState, RunAtWork, StoryWorkReply;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/machine_host.dart';
import 'support/read_work.dart';
import 'support/story_work_support.dart';
import 'support/whole_answers.dart';
import 'support/whole_work.dart';

Future<(MockPlanningSource, MachinePlans)> _showBoard(
  WidgetTester tester, {
  bool twoProjects = false,
  MockPlanningSource? otherProvider,
  MockPlanningSource? source,
  double above = 0,
  ScrollController? primary,
  PlanningWizards? wizards,
}) async {
  tester.view
    ..physicalSize = const Size(1280, 800)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final backend = source ?? MockPlanningSource();
  backend.boards['checkout'] = {
    'states': [
      {'name': 'Ready', 'kind': 'WAITING'},
      {'name': 'Building', 'kind': 'WORKING'},
      {'name': 'Done', 'kind': 'CLOSED', 'box': 'Prepare done'},
      {'name': 'Review', 'kind': 'REVIEW'},
    ],
    'phases': [
      {
        'name': 'Work',
        'states': ['Ready', 'Building', 'Done', 'Review'],
      },
    ],
    'stories': [
      {'id': 'StoryOne', 'title': 'A story', 'state': 'Ready', 'issues': <Map<String, dynamic>>[]},
    ],
    'revision': 'initial',
  };
  if (twoProjects) {
    backend.boards['other'] = {
      ...backend.boards['checkout']!,
      'stories': [
        {'id': 'StoryOne', 'title': 'Second project story', 'state': 'Ready', 'issues': <Map<String, dynamic>>[]},
      ],
    };
  }
  final client = _Providers([
    PlanningProvider(
      name: 'local',
      connected: true,
      projects: ['checkout', if (twoProjects) 'other'],
      tracker: backend,
      planner: backend,
    ),
  ]);
  final plans = MachinePlans(client);
  final host = MachineHost(
    machine: machineOf('m1', 'Laptop', host: 'laptop'),
    machines: [machineOf('m1', 'Laptop', host: 'laptop')],
    projects: [
      for (final name in ['checkout', if (twoProjects) 'other'])
        ProjectRow(name: name, state: ProjectRowState.open, needsYou: 0),
    ],
  );
  addTearDown(() async {
    plans.dispose();
    client.dispose();
    await backend.end();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            SizedBox(height: above),
            Expanded(
              child: primary == null
                  ? planningView(wizards: wizards, plans: plans, host: host)
                  : PrimaryScrollController(
                      controller: primary,
                      child: planningView(plans: plans, host: host),
                    ),
            ),
          ],
        ),
      ),
    ),
  );
  await settle(tester);
  return (backend, plans);
}

/// What works every issue of a board.
class _Worked extends NoBoardWork {
  const _Worked();

  @override
  bool holds(Issue issue) => true;
}

/// Providers a test adds and chooses among, as the window's machines are.
class _Providers extends MockPlanningClient {
  _Providers(List<PlanningProvider> listed) : this._(listed, _Choice());
  _Providers._(this.listed, this.choice) : super(() => listed, currentProvider: () => choice.name);
  final List<PlanningProvider> listed;
  final _Choice choice;

  /// Chooses the provider named [name].
  void choose(String name) {
    choice.name = name;
    changed();
  }
}

class _Choice {
  String name = 'local';
}

/// Drags [id]'s card onto the column of [state] and lets it go.
Future<void> _drop(WidgetTester tester, String id, String state) async {
  final source = find.byKey(Key('planning-card $id'));
  final target = find.byKey(Key('planning-state $state'));
  final drag = await tester.startGesture(tester.getTopLeft(source) + const Offset(20, 20));
  await drag.moveBy(const Offset(0, -20));
  await tester.pump();
  await drag.moveTo(tester.getCenter(find.descendant(of: target, matching: find.text(state))));
  await tester.pump();
  await drag.up();
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
  await settle(tester);
}

/// Drags [id]'s card onto the box [box] at the top of its column: a state's name, or `reopen`.
Future<void> _dropOnBox(WidgetTester tester, String id, String box) async {
  final source = find.byKey(Key('planning-card $id'));
  final drag = await tester.startGesture(tester.getTopLeft(source) + const Offset(20, 20));
  await drag.moveBy(const Offset(0, -20));
  await tester.pump();
  await drag.moveTo(tester.getCenter(find.byKey(Key('planning-box $box'))));
  await tester.pump();
  await drag.up();
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
  await settle(tester);
}

/// Confirms the move's warning when the planner's preview asked one.
Future<void> _confirmIfAsked(WidgetTester tester) async {
  if (find.byKey(const Key('planning-move-confirm')).evaluate().isEmpty) return;
  await tester.tap(find.byKey(const Key('planning-move-confirm')));
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
  await settle(tester);
}

/// Gives StoryOne an issue of [repository], waiting in Ready, on a board whose own repository is `own`.
void _withIssueOf(MockPlanningSource backend, String repository) {
  final data = backend.boards['checkout']!;
  data['repositories'] = ['own'];
  // Its work done and waiting in Review, so the story's close finishes it along.
  data['work'] = [
    wholeWorkRule({
      'state': 'Building',
      'from': ['Ready'],
      'done': 'Review',
    }),
  ];
  (data['stories'] as List<dynamic>).first['issues'] = [
    {'id': 'OT1', 'repository': repository, 'title': 'An issue', 'state': 'Review'},
  ];
  backend.push('checkout', data);
}

/// A source where a run works over any move, and whose preview warns of issues carried along and a story that will not
/// fit them, two issues each, under the digest the save checks.
class _ThreeWarnings extends MockPlanningSource {
  @override
  Future<List<RunAtWork>> movesOverWork(String project, List<Move> moves) async => const [
    RunAtWork(story: 'StoryOne', from: '', to: '', offers: [], run: 'run-1', tasks: ['reader-1', 'worker-2']),
  ];

  @override
  Future<StoryWorkReply> stopStoryWork(
    String project,
    String story, {
    String? run,
    List<String>? tasks,
    List<String>? offers,
    Moves? move,
  }) async => readRunReply(const {'work': null});

  @override
  Future<MovePreview> previewMoves(String project, List<Move> moves) async {
    final preview = previewPlanningMove(board(project), {'moves': moves.map((move) => move.toJson()).toList()});
    Map<String, dynamic> issue(String id) => {'id': id, 'repository': 'other', 'from': 'Ready', 'to': 'Review'};
    Map<String, dynamic> warning(String kind) => {
      'kind': kind,
      'item': 'StoryOne',
      'from': 'Ready',
      'to': 'Review',
      'issues': [issue('OT1'), issue('OT2')],
    };
    return MovePreview.fromJson(
      wholeMovePreview({
        ...preview,
        'warnings': [warning(MoveWarningKind.issuesAlong), warning(MoveWarningKind.skipsStates)],
      }),
    );
  }
}

/// The height the window's own panes take above the screen, which leaves the board less than the view.
const double _windowPanes = 300;

/// The last row of the warnings, below every other.
final _lastWarning = find.byKey(const Key('planning-move-warning-issue SKIPS_STATES OT2'));

/// Closes StoryOne in Done as a drop on the board does, since a short board shows its states only after a scroll.
Future<void> _move(WidgetTester tester, MachinePlans plans) async {
  unawaited(plans.boards.selected!.move('StoryOne', 'Done'));
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
  await settle(tester);
}

/// Fails unless [key]'s widget lies wholly inside the test view.
void _expectInView(WidgetTester tester, String key) {
  final view = Offset.zero & tester.view.physicalSize / tester.view.devicePixelRatio;
  final rect = tester.getRect(find.byKey(Key(key)));
  expect(view.intersect(rect), rect, reason: '$key lies inside the view');
}

/// Shows the three warnings below [above] of the window's panes and [problems] lines of waiting starts above the board, and fails
/// unless Cancel and then Confirm lie in the view and do what they say.
Future<void> _confirmAndCancelInView(WidgetTester tester, {required double above, int problems = 0}) async {
  final (backend, plans) = await _showBoard(tester, source: _ThreeWarnings(), above: above);
  for (var line = 1; line <= problems; line++) {
    plans.boards.selected!.runs.startWaits['Story$line'] = 'Story$line: the planner waits for a key in Porelo';
  }

  await _move(tester, plans);

  expect(tester.takeException(), isNull, reason: 'nothing overflows');
  expect(find.textContaining('Story$problems: the planner'), problems == 0 ? findsNothing : findsOneWidget);
  expect(_lastWarning, findsOneWidget);
  final scrollable = find.ancestor(of: _lastWarning, matching: find.byType(Scrollable)).first;
  final viewport = tester.getRect(scrollable);
  final first = tester.getRect(find.byKey(const Key('planning-move-stops StoryOne')));
  expect(viewport.intersect(first), first, reason: 'the first warning is in view once the move is asked about');
  expect(
    tester.getSize(find.byKey(const Key('planning-board-sideways'))).height,
    greaterThan(0),
    reason: 'the board keeps room',
  );
  _expectInView(tester, 'planning-move-cancel');
  _expectInView(tester, 'planning-move-confirm');
  await tester.tap(find.byKey(const Key('planning-move-cancel')));
  await settle(tester);
  expect(find.byKey(const Key('planning-move-warning')), findsNothing, reason: 'Cancel closes the question');
  expect(backend.moveCalls, isEmpty, reason: 'Cancel sends nothing');

  await _move(tester, plans);
  expect(tester.takeException(), isNull, reason: 'nothing overflows');
  _expectInView(tester, 'planning-move-confirm');
  await tester.tap(find.byKey(const Key('planning-move-confirm')));
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
  await settle(tester);
  expect(backend.moveCalls, hasLength(1), reason: 'Confirm saves the move once');
  expect(find.byKey(const Key('planning-move-warning')), findsNothing);
}

/// Types into the board's search, opening its field from the search button first.
Future<void> _search(WidgetTester tester, String text) async {
  if (find.byKey(const Key('planning-search')).evaluate().isEmpty) {
    await tester.tap(find.byKey(const Key('planning-search-open')));
    await tester.pump();
  }
  await tester.enterText(find.byKey(const Key('planning-search')), text);
}

void main() {
  // Harm: a card reads as if nobody worked its story while nobody can tell, or every card stays empty without a word.
  testWidgets('while the planner cannot read its runs the board says so and no card reads as idle', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    final board = plans.boards.selected!;
    expect(find.text('Its run is not known'), findsNothing);
    backend.pushWork(board.project, {'frame': 0, 'unavailable': 'The work record is closed.'});
    await settle(tester);
    expect(find.byKey(const Key('planning-runs-unavailable')), findsOneWidget);
    expect(find.text('Its run is not known'), findsWidgets);
    backend.push(board.project, backend.boards[board.project]!);
    await tester.runAsync(pumpEventQueue);
    await settle(tester);
    expect(find.text('Its run is not known'), findsNothing);
    expect(find.byKey(const Key('planning-runs-unavailable')), findsNothing);
  });

  // Harm: an unanswered issue save can be submitted again from an enabled row menu.
  testWidgets('an unanswered standalone issue move disables its row menu', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    // The boxes above the cards push the opened row to the usual window's foot.
    tester.view.physicalSize = const Size(1280, 1000);
    backend.push('checkout', {
      ...backend.board('checkout'),
      'revision': 'loose',
      'issues': [
        {'id': 'B900', 'title': 'Standalone work', 'repository': 'porelo', 'state': 'Ready', 'worker': 'AGENT'},
      ],
    });
    await settle(tester);
    plans.boards.selected!.expandNoStory('Ready');
    // The row stands where its move takes it while the move is not ended.
    plans.boards.selected!.expandNoStory('Done');
    backend.moveFailure = const PlanningRefusal('TimedOut');
    backend.saveReadFailure = const PlanningUnsupported('no read of a save');
    await plans.boards.selected!.moveIssue('B900', 'Done');
    await settle(tester);
    PopupMenuButton<(String, String, int)> menu() =>
        tester.widget<PopupMenuButton<(String, String, int)>>(find.byKey(const Key('planning-no-story-menu B900')));
    expect(plans.boards.selected!.waitsOnItsSave('issue B900'), isTrue, reason: 'its save went unanswered');
    expect(menu().enabled, isFalse);
    await tester.pump(const Duration(minutes: 5));
    expect(menu().enabled, isTrue, reason: 'the menu returns once the unanswered save is given up');
  });

  // Harm: standalone rows overflow a folded phase and make its count or neighboring states inaccessible.
  testWidgets('a folded phase shows only a compact standalone tile even when its rows were expanded', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    backend.push('checkout', {
      ...backend.board('checkout'),
      'revision': 'loose',
      'issues': [
        {'id': 'B900', 'title': 'Standalone work', 'repository': 'porelo', 'state': 'Ready', 'worker': 'AGENT'},
      ],
    });
    await settle(tester);
    plans.boards.selected!.expandNoStory('Ready');
    plans.boards.selected!.showAllNoStory('Ready');
    plans.boards.selected!.foldPhase('Work');
    await settle(tester);
    final card = find.byKey(const Key('planning-no-story Ready'));
    expect(card, findsOneWidget);
    expect(find.descendant(of: card, matching: find.text('No story')), findsOneWidget);
    expect(find.descendant(of: card, matching: find.text('1')), findsOneWidget);
    expect(find.byKey(const Key('planning-issue-row B900')), findsNothing);
    expect(tester.getSize(card).width, lessThanOrEqualTo(PlanningStyle.foldedColumn));
    expect(tester.takeException(), isNull, reason: 'the narrow tile must not overflow');
  });

  // Harm: a visible issue cannot be opened or assigned to a story through the board's row actions.
  testWidgets('a row can hang its issue into a story found by title or reference', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    backend.push('checkout', {
      ...backend.board('checkout'),
      'revision': 'loose',
      'stories': [
        {
          'id': 'StoryOne',
          'title': 'A story',
          'state': 'Ready',
          'issues': [
            {'id': 'I1', 'title': 'Existing issue', 'repository': 'porelo', 'state': 'Ready'},
          ],
        },
      ],
      'issues': [
        {'id': 'B900', 'title': 'Planning work in no story', 'repository': 'porelo', 'state': 'Ready'},
      ],
    });
    await settle(tester);
    // Two story cards push the card of issues in no story below the view.
    Future<void> tapShown(String key) async {
      await tester.ensureVisible(find.byKey(Key(key), skipOffstage: false));
      await tester.pump();
      await tester.tap(find.byKey(Key(key)));
      await settle(tester);
    }

    await tapShown('planning-no-story-expand Ready');
    await tapShown('planning-issue B900');
    expect(find.byKey(const Key('planning-issue-state')), findsOneWidget);
    expect(find.byKey(const Key('planning-crumb 1')), findsNothing, reason: 'there is no parent story to open');
    await tester.tap(find.byKey(const Key('planning-crumb 0')).hitTestable());
    await settle(tester);
    await tapShown('planning-no-story-menu B900');
    await tester.tap(find.text('Hang into a story…'));
    await settle(tester);
    await tester.enterText(find.byKey(const Key('planning-hang-search')), 'missing');
    await settle(tester);
    expect(find.byKey(const Key('planning-hang-story StoryOne')), findsNothing);
    await tester.enterText(find.byKey(const Key('planning-hang-search')), 'A story');
    await settle(tester);
    expect(find.byKey(const Key('planning-hang-story StoryOne')), findsOneWidget);
    await tester.enterText(find.byKey(const Key('planning-hang-search')), 'StoryOne');
    await settle(tester);
    backend.push('checkout', {...backend.board('checkout'), 'revision': 'while-choosing'});
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-hang-story StoryOne')));
    await settle(tester);
    expect(
      plans.boards.selected!.stories.firstWhere((story) => story.id == 'StoryOne').issues.map((issue) => issue.id),
      ['I1', 'B900'],
    );
    plans.boards.selected!.expand('StoryOne');
    await settle(tester);
    final rows = find.descendant(
      of: find.byKey(const Key('planning-card StoryOne')),
      matching: find.byWidgetPredicate(
        (widget) =>
            widget.key == const Key('planning-issue-row I1') || widget.key == const Key('planning-issue-row B900'),
      ),
    );
    expect(tester.widgetList<Column>(rows).map((row) => row.key), [
      const Key('planning-issue-row I1'),
      const Key('planning-issue-row B900'),
    ]);
    expect(find.byKey(const Key('planning-no-story Ready')), findsNothing);
  });

  // Harm: an issue in no story cannot be moved from its row, or work begun on it elsewhere cannot be shown.
  testWidgets('a row offers the permitted states and moves its issue through the board save', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    // The boxes above the cards push the opened row to the usual window's foot.
    tester.view.physicalSize = const Size(1280, 1000);
    backend.push('checkout', {
      ...backend.board('checkout'),
      'revision': 'loose',
      'issues': [
        {
          'id': 'B900',
          'title': 'Planning work in no story',
          'repository': 'porelo',
          'state': 'Ready',
          'worker': 'AGENT',
        },
      ],
    });
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-no-story-expand Ready')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-no-story-menu B900')));
    await settle(tester);
    await tester.tap(find.text('Move to…'));
    await settle(tester);
    expect(
      find.byKey(const Key('planning-move-to B900 Building')),
      findsOneWidget,
      reason: 'no run holds an issue in no story',
    );
    await tester.tap(find.byKey(const Key('planning-move-to B900 Done')));
    await settle(tester);
    expect(backend.moveCalls.single['moves'], [
      {'issue': 'B900', 'to': 'Done'},
    ]);
    expect(plans.boards.selected!.noStory.single.state, 'Done');
    expect(find.byKey(const Key('planning-no-story Done')), findsOneWidget);
    expect(find.byKey(const Key('planning-no-story Ready')), findsNothing);
  });

  // Harm: Move to… of an issue in no story opens with nothing to choose and no word why, or an issue left open under an
  // archived story is offered no state and can never be closed.
  testWidgets('Move to… offers the states an issue in no story may enter, and says why when it may enter none', (
    tester,
  ) async {
    const archived = 'Its parent repo#1 is archived and is not shown.';
    const outside = 'Its parent is outside the project and is not shown.';
    final (backend, plans) = await _showBoard(tester);
    tester.view.physicalSize = const Size(1280, 1000);
    final whole = backend.board('checkout');
    Future<List<String?>> opened(
      String revision, {
      List<Map<String, dynamic>> warnings = const [],
      List<Map<String, dynamic>>? states,
      BoardWork work = const NoBoardWork(),
    }) async {
      backend.push('checkout', {
        ...whole,
        'states': ?states,
        'phases': [
          {
            'name': 'Work',
            'states': [for (final state in states ?? whole['states'] as List) (state as Map)['name']],
          },
        ],
        'revision': revision,
        'issues': [
          {
            'id': 'B900',
            'title': 'Planning work in no story',
            'repository': 'porelo',
            'state': 'Ready',
            'worker': 'AGENT',
            'warnings': warnings,
          },
        ],
      });
      await settle(tester);
      plans.boards.selected!.work = work;
      if (find.byKey(const Key('planning-no-story-menu B900')).evaluate().isEmpty) {
        await tester.tap(find.byKey(const Key('planning-no-story-expand Ready')));
        await settle(tester);
      }
      await tester.tap(find.byKey(const Key('planning-no-story-menu B900')));
      await settle(tester);
      await tester.tap(find.text('Move to…'));
      await settle(tester);
      final shown = [
        for (final text in tester.widgetList<Text>(
          find.descendant(of: find.byType(SimpleDialog), matching: find.byType(Text)),
        ))
          text.data,
      ];
      await tester.tapAt(const Offset(5, 5));
      await settle(tester);
      expect(find.byType(SimpleDialog), findsNothing);
      return shown;
    }

    Map<String, dynamic> warning(String kind, String text, {required bool holdsChange}) => {
      'kind': kind,
      'text': text,
      'holds': true,
      'holdsChange': holdsChange,
    };

    expect(await opened('archived', warnings: [warning('ParentArchived', archived, holdsChange: false)]), [
      'Move to…',
      'Building',
      'Done',
      'Review',
    ], reason: 'an archived parent holds no move');
    expect(await opened('outside', warnings: [warning('ParentOutsideProject', outside, holdsChange: true)]), [
      'Move to…',
      'B900 cannot be moved: $outside',
    ]);
    expect(await opened('wordless', warnings: [warning('', '', holdsChange: true)]), [
      'Move to…',
      'B900 cannot be moved: the planner holds it and gives no reason.',
    ]);
    const working = [
      {'name': 'Ready', 'kind': 'WAITING'},
      {'name': 'Building', 'kind': 'WORKING'},
    ];
    expect(await opened('free', states: working), ['Move to…', 'Building'], reason: 'nothing works it');
    expect(await opened('worked', states: working, work: const _Worked()), [
      'Move to…',
      'B900 cannot be moved: it is being worked, or the planner cannot tell, and the workflow has no other state for '
          'it.',
    ]);
    expect(await opened('alone', states: [working.first]), [
      'Move to…',
      'B900 cannot be moved: the workflow has no other state for it.',
    ]);
  });

  // Harm: an issue in no story is offered a priority the tracker has no option for, or a choice of none at all.
  testWidgets('an issue in no story is offered only the priorities the tracker has', (tester) async {
    final (backend, _) = await _showBoard(tester);
    // The boxes above the cards push the opened row to the usual window's foot.
    tester.view.physicalSize = const Size(1280, 1000);
    void offer(List<String> priorities) => backend.push('checkout', {
      ...backend.board('checkout'),
      'revision': 'offers ${priorities.length}',
      'priorities': priorities,
      'issues': [
        {
          'id': 'B900',
          'title': 'Planning work in no story',
          'repository': 'porelo',
          'state': 'Ready',
          'worker': 'AGENT',
        },
      ],
    });
    offer(const ['Highest', 'High', 'Medium', 'Low']);
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-no-story-expand Ready')));
    await settle(tester);

    await tester.tap(find.byKey(const Key('planning-no-story-menu B900')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-issue-priority B900')));
    await settle(tester);
    expect(find.byKey(const Key('planning-issue-priority-to B900 Low')), findsOneWidget, reason: 'the tracker has it');
    expect(find.byKey(const Key('planning-issue-priority-to B900 Lowest')), findsNothing, reason: 'it has no Lowest');
    await tester.tapAt(const Offset(5, 5));
    await settle(tester);

    offer(const []);
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-no-story-menu B900')));
    await settle(tester);
    expect(find.byKey(const Key('planning-read-anew B900')), findsOneWidget, reason: 'the menu is open');
    expect(find.byKey(const Key('planning-issue-priority B900')), findsNothing, reason: 'a tracker without priorities');
  });

  // Harm: issues in no story cannot be seen, especially beyond the first page of rows.
  testWidgets('only states with issues in no story have a folded card that opens twenty rows and then all', (
    tester,
  ) async {
    final (backend, plans) = await _showBoard(tester);
    final data = backend.boards['checkout']!;
    backend.push('checkout', {
      ...data,
      'revision': 'loose',
      'issues': [
        for (var i = 1; i <= 21; i++)
          {'id': 'B$i', 'title': 'Loose issue $i', 'repository': 'own', 'state': 'Ready', 'worker': 'AGENT'},
      ],
    });
    await settle(tester);
    final card = find.byKey(const Key('planning-no-story Ready'));
    expect(card, findsOneWidget);
    expect(find.byKey(const Key('planning-no-story Building')), findsNothing);
    expect(find.byKey(const Key('planning-no-story Review')), findsNothing);
    expect(find.byKey(const Key('planning-no-story Done')), findsNothing);
    expect(find.descendant(of: card, matching: find.text('21 issues')), findsOneWidget);
    expect(find.byKey(const Key('planning-issue-row B1')), findsNothing);
    await tester.tap(find.byKey(const Key('planning-no-story-expand Ready')));
    await settle(tester);
    expect(
      find.byWidgetPredicate((widget) => widget.key is Key && widget.key.toString().contains('planning-issue-row B')),
      findsNWidgets(20),
    );
    expect(find.byKey(const Key('planning-issue-row B21')), findsNothing);
    final all = find.byKey(const Key('planning-no-story-all Ready'));
    await tester.ensureVisible(all);
    await tester.pump();
    await tester.tap(all);
    await settle(tester);
    expect(find.byKey(const Key('planning-issue-row B21')), findsOneWidget);
    expect(plans.boards.selected!.noStory.length, 21);
  });

  // Harm: a person cannot confirm or cancel a move over running work, since the warning pushes its buttons out of
  // the window.
  testWidgets('a move warning with every list shown keeps Confirm and Cancel in a 1280x800 window', (tester) async {
    await _confirmAndCancelInView(tester, above: _windowPanes);
  });

  // Harm: on a short board with problem lines above it, a person cannot confirm or cancel a move over running work.
  testWidgets('a move warning under five problem lines keeps Confirm and Cancel in a short window', (tester) async {
    await _confirmAndCancelInView(tester, above: 400, problems: 5);
  });

  // Harm: a person confirms a move over running work without being able to read the warnings the cap holds back.
  testWidgets('warnings taller than their room scroll, with a scrollbar, to the last one', (tester) async {
    final (_, plans) = await _showBoard(tester, source: _ThreeWarnings(), above: _windowPanes);
    await _move(tester, plans);

    final scrollable = find.ancestor(of: _lastWarning, matching: find.byType(Scrollable)).first;
    final position = tester.state<ScrollableState>(scrollable).position;
    expect(position.maxScrollExtent, greaterThan(0), reason: 'the warnings are capped below their height');
    expect(
      find.ancestor(
        of: scrollable,
        matching: find.byWidgetPredicate((w) => w is Scrollbar && w.thumbVisibility == true),
      ),
      findsOneWidget,
      reason: 'a scrollbar shows that more lies below',
    );
    await tester.scrollUntilVisible(_lastWarning, 40, scrollable: scrollable);
    final viewport = tester.getRect(scrollable);
    final last = tester.getRect(_lastWarning);
    expect(viewport.intersect(last), last, reason: 'scrolling brings the last warning into view');
  });

  // Harm: the warnings take the window's primary scroll controller, so the window's own scrolling moves them or fails.
  testWidgets('the warnings do not take the window\'s primary scroll controller', (tester) async {
    final primary = ScrollController();
    addTearDown(primary.dispose);
    final (_, plans) = await _showBoard(tester, source: _ThreeWarnings(), above: _windowPanes, primary: primary);
    await _move(tester, plans);

    expect(_lastWarning, findsOneWidget);
    expect(primary.hasClients, isFalse, reason: "the window's controller drives none of the screen's scrolling");
  });

  // Harm: a drop that carries an issue of another repository along is saved unasked, or Cancel still saves it.
  testWidgets('a drop that carries another repository\'s issue along asks first and Cancel saves nothing', (
    tester,
  ) async {
    final (backend, plans) = await _showBoard(tester);
    _withIssueOf(backend, 'other');
    await settle(tester);

    await _dropOnBox(tester, 'StoryOne', 'Done');

    expect(find.byKey(const Key('planning-move-warning')), findsOneWidget, reason: 'the move is asked about');
    expect(
      find.byKey(const Key('planning-move-warning-issue ISSUES_ALONG OT1')),
      findsOneWidget,
      reason: 'the issue carried along is named',
    );
    expect(backend.moveCalls, isEmpty, reason: 'nothing is saved before Confirm');
    await tester.tap(find.byKey(const Key('planning-move-cancel')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
    await settle(tester);
    expect(find.byKey(const Key('planning-move-warning')), findsNothing);
    expect(backend.moveCalls, isEmpty, reason: 'Cancel sends nothing');
    expect(plans.boards.selected!.pending, isEmpty);
    expect(
      find.descendant(
        of: find.byKey(const Key('planning-state Ready')),
        matching: find.byKey(const Key('planning-card StoryOne')),
      ),
      findsOneWidget,
      reason: 'the card stands where it stood',
    );
  });

  // Harm: a story whose only issue is Rejected says "no issues yet", as if nothing existed.
  testWidgets('a story card counts its rejected issues and says no issues yet only without any', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    final data = backend.boards['checkout']!;
    data['stories'] = [
      {
        'id': 'StoryOne',
        'title': 'A story',
        'state': 'Ready',
        'issues': [
          {'id': 'OT1', 'repository': 'own', 'title': 'Dropped', 'state': 'Rejected'},
        ],
      },
      {'id': 'StoryTwo', 'title': 'Another story', 'state': 'Ready', 'issues': <Map<String, dynamic>>[]},
    ];
    backend.push('checkout', data);
    await settle(tester);

    expect(
      find.descendant(
        of: find.byKey(const Key('planning-issues StoryOne')),
        matching: find.text('1 issue · 1 Rejected'),
      ),
      findsOneWidget,
      reason: 'the card counts the rejected issue',
    );
    expect(
      find.descendant(of: find.byKey(const Key('planning-issues StoryTwo')), matching: find.text('no issues yet')),
      findsOneWidget,
      reason: 'a story without any issue still says so',
    );
    expect(plans.boards.selected, isNotNull);
  });

  test('a refusal busy until a time says the time in the person\'s zone and not to send it again', () {
    const stamp = '2026-12-10T09:31:00Z';
    expect(
      planningFailureWords(const PlanningRefusal('Busy', {'repository': 'porelo-store', 'until': stamp})),
      'The tracker limited the save; the planner sends it itself after ${planningLocalTime(stamp)}. '
      'Do not send it again.',
    );
    expect(planningSentLater(const PlanningRefusal('Busy', {'repository': 'porelo-store'})), isNull);
  });

  // Harm: one card's save that went unanswered keeps every column from taking another card, so the board is stuck.
  testWidgets('while one card\'s save is unanswered, another card dropped on a column is moved', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    final data = backend.boards['checkout']!;
    data['stories'] = [
      for (final id in ['StoryOne', 'StoryTwo'])
        {'id': id, 'title': 'A story', 'state': 'Building', 'issues': <Map<String, dynamic>>[]},
    ];
    backend.push('checkout', data);
    tester.view.physicalSize = const Size(1280, 2400);
    await settle(tester);
    backend.moveFailure = const PlanningRefusal('TimedOut', {}, 'the planner did not answer within 120 s');
    backend.saveReadFailure = const PlanningUnsupported('no read of a save');
    await _dropOnBox(tester, 'StoryOne', 'Done');
    expect(plans.boards.selected!.waitsOnItsSave('StoryOne'), isTrue, reason: 'its save went unanswered');
    backend.moveFailure = null;

    await _dropOnBox(tester, 'StoryTwo', 'Done');

    expect(backend.moveCalls.map((call) => (call['moves'] as List<dynamic>).single['story']), [
      'StoryOne',
      'StoryTwo',
    ], reason: 'the second card was sent at once, beside the save that may still land');
    expect(plans.boards.selected!.stories.firstWhere((story) => story.id == 'StoryTwo').state, 'Done');
    await tester.pump(const Duration(minutes: 5));
    await settle(tester);
    expect(
      plans.boards.selected!.waitsOnItsSave('StoryOne'),
      isFalse,
      reason: 'the unanswered save is given up after its wait',
    );
  });

  // Harm: a confirmed move is saved twice, or under another preview than the one the person confirmed.
  testWidgets('a drop confirmed over its warning is saved once with the digest of what was shown', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    _withIssueOf(backend, 'other');
    await settle(tester);
    await _dropOnBox(tester, 'StoryOne', 'Done');
    final shown = plans.boards.selected!.question!.preview;

    await tester.tap(find.byKey(const Key('planning-move-confirm')));
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
    await settle(tester);

    expect(backend.moveCalls, hasLength(1), reason: 'saved once');
    expect(backend.moveCalls.single['moves'], [
      {'story': 'StoryOne', 'to': 'Done'},
    ], reason: 'the move the person was shown');
    expect(backend.moveCalls.single['digest'], shown.digest, reason: 'under the digest of the preview shown');
    expect(find.byKey(const Key('planning-move-warning')), findsNothing);
  });

  // Harm: a card dragged while another window finished its story reopens the finished work, previewed against the
  // board that arrived during the drag and saved without a question.
  testWidgets('a drop after the board changed during the drag moves nothing', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    _withIssueOf(backend, 'own');
    await settle(tester);
    final source = find.byKey(const Key('planning-card StoryOne'));
    final drag = await tester.startGesture(tester.getTopLeft(source) + const Offset(20, 20));
    await drag.moveBy(const Offset(0, -20));
    await tester.pump();
    final data = jsonDecode(jsonEncode(backend.boards['checkout'])) as Map<String, dynamic>;
    data['revision'] = 'elsewhere';
    final story = (data['stories'] as List<dynamic>).first as Map<String, dynamic>;
    story['state'] = 'Done';
    ((story['issues'] as List<dynamic>).first as Map<String, dynamic>)['state'] = 'Done';
    backend.push('checkout', data);
    await tester.pump();
    expect(plans.boards.selected!.snapshot!.revision, 'elsewhere', reason: 'the board changed during the drag');

    await drag.moveTo(tester.getCenter(find.byKey(const Key('planning-box reopen'))));
    await tester.pump();
    await drag.up();
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
    await settle(tester);

    expect(backend.moveCalls, isEmpty, reason: 'nothing was moved');
    expect(plans.boards.selected!.moveProblem, contains('nothing was moved'));
  });

  // Harm: a move that can do no harm still waits for a Save or a question, and is lost when the person leaves.
  testWidgets('a drop that asks nothing is saved at once, once', (tester) async {
    final (backend, plans) = await _showBoard(tester);

    // A story without issues carries none along, so its close asks nothing.
    await _dropOnBox(tester, 'StoryOne', 'Done');

    expect(find.byKey(const Key('planning-move-warning')), findsNothing, reason: 'nothing to ask');
    expect(backend.moveCalls, hasLength(1), reason: 'saved on the drop');
    expect(backend.moveCalls.single['moves'], [
      {'story': 'StoryOne', 'to': 'Done'},
    ]);
    expect(plans.boards.selected!.pending, isEmpty, reason: 'the save was answered');
  });

  // Harm: a card let go over a closed state's heading or over a card closes the story the person only moved past.
  testWidgets('a drop on a closed or waiting state\'s heading or on a card saves nothing', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    tester.view.physicalSize = const Size(1280, 2400);
    final data = backend.boards['checkout']!;
    data['stories'] = [
      ...data['stories'] as List<dynamic>,
      {'id': 'StoryTwo', 'title': 'Another story', 'state': 'Done', 'issues': <Map<String, dynamic>>[]},
    ];
    backend.push('checkout', data);
    await settle(tester);

    await _drop(tester, 'StoryOne', 'Done');
    await _drop(tester, 'StoryOne', 'Review');
    await _drop(tester, 'StoryOne', 'Building');
    expect(find.byKey(const Key('story-work-dialog')), findsNothing, reason: 'nor does a working state\'s heading');
    final source = find.byKey(const Key('planning-card StoryOne'));
    final drag = await tester.startGesture(tester.getTopLeft(source) + const Offset(20, 20));
    await drag.moveBy(const Offset(0, -20));
    await tester.pump();
    await drag.moveTo(tester.getCenter(find.byKey(const Key('planning-card StoryTwo'))));
    await tester.pump();
    await drag.up();
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
    await settle(tester);

    expect(backend.moveCalls, isEmpty, reason: 'neither the heading nor a card takes the drop');
    expect(plans.boards.selected!.pending, isEmpty);
  });

  // Harm: a closed story reopened into a later state than the first, or an open one taken by Reopen.
  testWidgets('Reopen takes a closed story back to the first state and no open one', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    await _dropOnBox(tester, 'StoryOne', 'reopen');
    expect(backend.moveCalls, isEmpty, reason: 'an open story is not taken');

    final data = backend.boards['checkout']!;
    data['revision'] = 'closed';
    data['stories'] = [
      {'id': 'StoryOne', 'title': 'A story', 'state': 'Done', 'issues': <Map<String, dynamic>>[]},
    ];
    backend.push('checkout', data);
    await settle(tester);
    await _dropOnBox(tester, 'StoryOne', 'reopen');

    expect(backend.moveCalls.single['moves'], [
      {'story': 'StoryOne', 'to': 'Ready'},
    ], reason: 'saved into the first state');
    expect(plans.boards.selected!.pending, isEmpty);
  });

  // Harm: Accept moves no idea, moves a story from another phase or one a warning holds, or leaves its issues behind.
  testWidgets('Accept takes a New story with its issues and no story from another phase or held', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    // Each card shows its open work, so the board needs the room to hold the cards and boxes this test reaches.
    tester.view.physicalSize = const Size(1280, 1600);
    Map<String, dynamic> story(
      String id,
      String state, {
      List<Map<String, dynamic>> issues = const [],
      bool held = false,
    }) => {
      'id': id,
      'title': 'A story',
      'state': state,
      'issues': issues,
      if (held)
        'warnings': [
          {'kind': 'StateOutsideWorkflow', 'text': 'Held.', 'holds': true, 'holdsChange': true},
        ],
    };
    backend.push('checkout', {
      ...backend.boards['checkout']!,
      'revision': 'ideas',
      'states': [
        {'name': 'New', 'kind': 'WAITING'},
        {'name': 'Accepted', 'kind': 'WAITING', 'box': 'Accept'},
        {'name': 'Analyzed', 'kind': 'WAITING'},
        {'name': 'Backlog', 'kind': 'WAITING', 'box': 'Straight to Backlog'},
        {'name': 'Done', 'kind': 'CLOSED', 'box': 'Prepare done'},
      ],
      'phases': [
        {
          'name': 'Ideas',
          'states': ['New', 'Accepted'],
        },
        {
          'name': 'Analysis',
          'states': ['Analyzed'],
        },
        {
          'name': 'Backlog',
          'states': ['Backlog'],
        },
        {
          'name': 'Done',
          'states': ['Done'],
        },
      ],
      'stories': [
        story(
          'S1',
          'New',
          issues: [
            {'id': 'I1', 'repository': 'own', 'title': 'An issue', 'state': 'New'},
          ],
        ),
        story('S2', 'Analyzed'),
        story('S3', 'New', held: true),
      ],
    });
    await settle(tester);

    await _dropOnBox(tester, 'S2', 'Accepted');
    await _dropOnBox(tester, 'S3', 'Accepted');
    expect(backend.moveCalls, isEmpty, reason: 'neither a story of another phase nor a held one is taken');

    await _dropOnBox(tester, 'S1', 'Accepted');
    await _confirmIfAsked(tester);
    expect(backend.moveCalls.single['moves'], [
      {'story': 'S1', 'to': 'Accepted'},
    ], reason: 'the New story saved into Accepted');
    expect(plans.boards.selected!.moveProblem, isNull, reason: 'the planner took it');
    final saved = plans.boards.selected!.stories.singleWhere((each) => each.id == 'S1');
    expect(saved.state, 'Accepted');
    expect(saved.issues.single.state, 'Accepted', reason: 'its issue carried along');

    // Straight to Backlog takes a story from any earlier state, across phases, without the readiness check.
    await _dropOnBox(tester, 'S2', 'Backlog');
    await _confirmIfAsked(tester);
    expect(backend.moveCalls.last['moves'], [
      {'story': 'S2', 'to': 'Backlog'},
    ], reason: 'the Analyzed story saved into Backlog');
    expect(find.byKey(const Key('story-work-dialog')), findsNothing, reason: 'no work is started');
  });

  // Harm: Reopen among the closed states' boxes reads as one more way to close, away from where the story lands.
  testWidgets('Reopen stands among the boxes of the first state\'s column, whichever that state is', (tester) async {
    final (backend, _) = await _showBoard(tester);
    Future<void> show(String first, String second) async {
      backend.push('checkout', {
        ...backend.boards['checkout']!,
        'revision': 'first $first',
        'states': [
          {'name': first, 'kind': 'WAITING'},
          {'name': second, 'kind': 'WAITING'},
          {'name': 'Done', 'kind': 'CLOSED', 'box': 'Prepare done'},
        ],
        'phases': [
          {
            'name': 'Ideas',
            'states': ['New'],
          },
          {
            'name': 'Backlog',
            'states': ['Ready'],
          },
          {
            'name': 'End',
            'states': ['Done'],
          },
        ],
        'stories': [
          {'id': 'StoryOne', 'title': 'A story', 'state': 'Done', 'issues': <Map<String, dynamic>>[]},
        ],
      });
      await settle(tester);
    }

    Finder reopenIn(String phase) => find.descendant(
      of: find.byKey(Key('planning-boxes $phase')),
      matching: find.byKey(const Key('planning-box reopen')),
    );

    await show('New', 'Ready');
    expect(find.byKey(const Key('planning-box reopen')), findsOneWidget);
    expect(reopenIn('Ideas'), findsOneWidget, reason: 'where the reopened story lands');
    expect(reopenIn('End'), findsNothing, reason: 'not where it leaves');

    await show('Ready', 'New');
    expect(find.byKey(const Key('planning-box reopen')), findsOneWidget);
    expect(reopenIn('Backlog'), findsOneWidget, reason: 'it follows the first state');

    await _dropOnBox(tester, 'StoryOne', 'reopen');
    expect(backend.moveCalls.single['moves'], [
      {'story': 'StoryOne', 'to': 'Ready'},
    ], reason: 'saved into the first state, across columns');
  });

  // Harm: a workflow whose first state is a working one turns Reopen into a start, or lets an open story in.
  testWidgets('Reopen saves a closed story into a working first state and takes no open one', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    backend.push('checkout', {
      ...backend.boards['checkout']!,
      'revision': 'working-first',
      'states': [
        {'name': 'Start', 'kind': 'WORKING'},
        {'name': 'Done', 'kind': 'CLOSED', 'box': 'Prepare done'},
      ],
      'phases': [
        {
          'name': 'Work',
          'states': ['Start', 'Done'],
        },
      ],
      'stories': [
        {'id': 'S1', 'title': 'Closed', 'state': 'Done', 'issues': <Map<String, dynamic>>[]},
        {'id': 'S2', 'title': 'Open', 'state': 'Start', 'issues': <Map<String, dynamic>>[]},
      ],
    });
    await settle(tester);

    await _dropOnBox(tester, 'S2', 'reopen');
    expect(backend.moveCalls, isEmpty, reason: 'an open story is not taken');
    expect(find.byKey(const Key('story-work-dialog')), findsNothing, reason: 'no start is asked');

    await _dropOnBox(tester, 'S1', 'reopen');
    expect(find.byKey(const Key('story-work-dialog')), findsNothing, reason: 'no start is asked');
    expect(backend.moveCalls.single['moves'], [
      {'story': 'S1', 'to': 'Start'},
    ], reason: 'saved into the first state');
    expect(plans.boards.selected!.moveProblem, isNull);
  });

  // Harm: the assistant's button lost, or offered as a place a card is dropped on.
  testWidgets('the assistant starts from the toolbar and never from a column', (tester) async {
    final (backend, plans) = await _showBoard(tester, wizards: MockWizards());
    final button = find.byKey(const Key('planning-start-assistant'));
    expect(button, findsOneWidget);
    expect(
      find.ancestor(of: button, matching: find.byWidgetPredicate((widget) => widget is DragTarget)),
      findsNothing,
      reason: 'no drop target',
    );
    expect(
      tester.getBottomLeft(button).dy,
      lessThan(tester.getTopLeft(find.byKey(const Key('planning-box Building'))).dy),
      reason: 'above the columns',
    );
    expect(tester.widget<IconButton>(button).onPressed, isNotNull, reason: 'offered while nothing holds it');
    plans.boards.selected!.unavailableActions['StartAssistant'] = 'The planner refused the assistant.';
    backend.push('checkout', {...backend.boards['checkout']!, 'revision': 'refused'});
    await settle(tester);
    expect(tester.widget<IconButton>(button).onPressed, isNull, reason: 'not offered then');
    expect(tester.getSemantics(button).label, contains('Start Assistant'), reason: 'still named to a screen reader');
    expect(
      find.byWidgetPredicate((widget) => widget is Tooltip && widget.message == 'The planner refused the assistant.'),
      findsOneWidget,
      reason: 'and says why',
    );
  });

  // Harm: a column scrolled down hides a box, so a card that stands low in it cannot be dropped where its work starts,
  // or hides the head, so the person drops it in a column taken for another.
  testWidgets('the head and every box stay at the top of their column while it scrolls', (tester) async {
    final (backend, _) = await _showBoard(tester);
    final data = backend.boards['checkout']!;
    data['stories'] = [
      for (var at = 0; at < 40; at++)
        {'id': 'Story$at', 'title': 'A story', 'state': 'Ready', 'issues': <Map<String, dynamic>>[]},
    ];
    backend.push('checkout', data);
    await settle(tester);
    final column = find.byKey(const Key('planning-phase-scroll Work'));
    final pinned = {
      'the name': find.descendant(of: column, matching: find.text('WORK')),
      'the count': find.descendant(of: column, matching: find.text('40')).first,
      'the fold button': find.byKey(const Key('planning-fold-phase Work')),
      'the working state\'s box': find.byKey(const Key('planning-box Building')),
      'the closed state\'s box': find.byKey(const Key('planning-box Done')),
      'Reopen': find.byKey(const Key('planning-box reopen')),
    };
    final before = {for (final each in pinned.entries) each.key: tester.getRect(each.value)};

    // Scrolled by its position: a drag on the column would pick up a card.
    final position = tester
        .state<ScrollableState>(find.descendant(of: column, matching: find.byType(Scrollable)).first)
        .position;
    position.jumpTo(position.maxScrollExtent);
    await settle(tester);
    expect(position.pixels, greaterThan(200), reason: 'the column scrolled');

    for (final each in pinned.entries) {
      expect(tester.getRect(each.value), before[each.key], reason: '${each.key} stands where it stood');
      expect(each.value.hitTestable(), findsOneWidget, reason: 'and no card lies over ${each.key}');
    }

    // The card lowest in the column reaches the box, which starts its work.
    final low = find.byKey(const Key('planning-card Story39'));
    final drag = await tester.startGesture(tester.getTopLeft(low) + const Offset(20, 20));
    await drag.moveBy(const Offset(0, -20));
    await tester.pump();
    await drag.moveTo(tester.getCenter(pinned['the working state\'s box']!));
    await tester.pump();
    await drag.up();
    await settle(tester);
    expect(find.byKey(const Key('story-work-dialog')), findsOneWidget, reason: 'its start is asked');
  });

  // Harm: the drop hint pushes the boxes and cards under the pointer, so the card lands elsewhere or nowhere.
  testWidgets('the drop hint moves nothing under the pointer', (tester) async {
    await _showBoard(tester);
    final box = find.byKey(const Key('planning-box Building'));
    final before = tester.getRect(box);
    final next = tester.getRect(find.byKey(const Key('planning-box Done')));
    final drag = await tester.startGesture(
      tester.getTopLeft(find.byKey(const Key('planning-card StoryOne'))) + const Offset(20, 20),
    );
    await drag.moveBy(const Offset(0, -20));
    await tester.pump();
    await drag.moveTo(tester.getCenter(box));
    await tester.pump();
    expect(find.text('Drop here for Building'), findsOneWidget, reason: 'the hint is shown');
    expect(tester.getRect(box), before, reason: 'the box neither grew nor moved');
    expect(tester.getRect(find.byKey(const Key('planning-box Done'))), next, reason: 'nor did the box below it');
    await drag.cancel();
    await settle(tester);
  });

  // Harm: a box that says what a drop starts stands for another state, so the drop starts other work than it says.
  testWidgets('each working state\'s box says the work a drop there starts', (tester) async {
    const words = {
      'In analysis': 'Start analysis',
      'Under estimation': 'Start estimation',
      'Backlog check': 'Check for backlog',
      'Implementing': 'Start implementing',
      'Reading': 'Start reading',
      'Reworking': 'Start rework',
      'Finishing': 'Finishing',
    };
    final (backend, _) = await _showBoard(tester);
    // High enough that a card shows below seven boxes.
    tester.view.physicalSize = const Size(1280, 1600);
    backend.push('checkout', {
      ...backend.boards['checkout']!,
      'revision': 'named',
      'states': [
        {'name': 'Ready', 'kind': 'WAITING'},
        for (final state in words.keys) {'name': state, 'kind': 'WORKING'},
      ],
      'phases': [
        {
          'name': 'Work',
          'states': ['Ready', ...words.keys],
        },
      ],
    });
    await settle(tester);
    for (final MapEntry(key: state, value: says) in words.entries) {
      final box = find.byKey(Key('planning-box $state'));
      expect(
        find.descendant(of: box, matching: find.text(says)),
        findsOneWidget,
        reason: state,
      );
    }
    final drag = await tester.startGesture(
      tester.getTopLeft(find.byKey(const Key('planning-card StoryOne'))) + const Offset(20, 20),
    );
    await drag.moveBy(const Offset(0, -20));
    await tester.pump();
    await drag.moveTo(tester.getCenter(find.byKey(const Key('planning-box Implementing'))));
    await tester.pump();
    expect(find.text('Drop here to start implementing'), findsOneWidget);
    await drag.up();
    await settle(tester);
    expect(find.byKey(const Key('story-work-dialog')), findsOneWidget, reason: 'a drop still starts the work');
    expect(
      tester.widget<Text>(find.byKey(const Key('story-work-head'))).data,
      contains('Implementing'),
      reason: 'of the state whose box took it',
    );
  });

  // Harm: a WORKING drop starts without the shell's request or silently does nothing.
  testWidgets('a drop on a working state\'s box opens the shipped start dialog', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    final source = find.byKey(const Key('planning-card StoryOne'));
    final drag = await tester.startGesture(tester.getTopLeft(source) + const Offset(20, 20));
    await drag.moveBy(const Offset(0, -20));
    await tester.pump();
    await drag.moveTo(tester.getCenter(find.byKey(const Key('planning-box Building'))));
    await tester.pump();
    await drag.up();
    await settle(tester);
    expect(find.byKey(const Key('story-work-dialog')), findsOneWidget);
    await tester.tap(find.byKey(const Key('story-work-cancel')));
    await settle(tester);
    expect(find.descendant(of: find.byKey(const Key('planning-state Ready')), matching: source), findsOneWidget);
    expect(find.byKey(const Key('planning-move-error')), findsNothing);
    expect(backend.moveCalls, isEmpty);
    expect(plans.boards.selected!.pending, isEmpty);
  });

  // Harm: Reload planning shows the board the planner last polled, which the repositories may no longer hold, and
  // the person moves stories on it.
  testWidgets('Reload planning has the planner fetch the repositories and says when it cannot', (tester) async {
    final (backend, _) = await _showBoard(tester);
    expect(backend.refreshes, isEmpty, reason: 'nothing asked for a fetch yet');
    await tester.tap(find.byKey(const Key('planning-reload')));
    await settle(tester);
    expect(backend.refreshes, ['checkout'], reason: 'Reload planning asks the planner to fetch the project');
    backend.failure = mockRefusal('org.fuin.porelo.Planner.Unreachable', {'detail': 'The remote cannot be reached.'});
    await tester.tap(find.byKey(const Key('planning-reload')));
    await settle(tester);
    expect(backend.refreshes, ['checkout'], reason: 'the refused fetch is not counted as done');
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-move-error'))).data,
      'The remote cannot be reached.',
      reason: 'a refused fetch is said, not taken for a fresh board',
    );
  });

  // Harm: with the planner's stream down, the one button the person sees leaves planning down and the board stale.
  testWidgets('Reload planning re-opens a stream that is down and fetches the repositories', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    backend.fail(mockRefusal('org.fuin.porelo.Planner.Unreachable', {'detail': 'The planner stopped answering.'}));
    await settle(tester);
    expect(plans.boards.selected!.live, isFalse, reason: 'the stream is down');
    expect(find.byKey(const Key('planning-reload')), findsOneWidget, reason: 'one button offered');
    await tester.tap(find.byKey(const Key('planning-reload')));
    await settle(tester);
    expect(backend.refreshes, ['checkout'], reason: 'the repositories were fetched');
    expect(plans.boards.selected!.live, isTrue, reason: 'the same press re-opened the stream');
    expect(plans.boards.selected!.problem, isNull, reason: 'the board read anew has no problem');
    expect(find.byKey(const Key('planning-retry')), findsNothing, reason: 'no second button beside it');
  });

  // Harm: dropping a card back on its own state requests another start or offers a misleading drop.
  testWidgets('a card over its current waiting or working state has no hint or start request', (tester) async {
    final (backend, _) = await _showBoard(tester);
    for (final state in ['Ready', 'Building']) {
      final data = backend.boards['checkout']!;
      (data['stories'] as List<dynamic>).first['state'] = state;
      backend.push('checkout', data);
      await settle(tester);
      final source = find.byKey(const Key('planning-card StoryOne'));
      final target = find.byKey(Key('planning-state $state'));
      final drag = await tester.startGesture(tester.getTopLeft(source) + const Offset(20, 20));
      await drag.moveBy(const Offset(0, -20));
      await tester.pump();
      // A working state's drop place is its box; a waiting one without a box has its heading alone.
      final box = find.byKey(Key('planning-box $state'));
      expect(box, state == 'Building' ? findsOneWidget : findsNothing);
      final heading = find.descendant(of: target, matching: find.text(state));
      await drag.moveTo(tester.getCenter(state == 'Building' ? box : heading));
      await tester.pump();
      expect(find.text('Drop here for $state'), findsNothing);
      await drag.up();
      await settle(tester);
      expect(find.byKey(const Key('story-work-dialog')), findsNothing);
      expect(find.descendant(of: target, matching: source), findsOneWidget);
      expect(backend.moveCalls, isEmpty, reason: 'nothing was moved');
    }
  });

  // Harm: a project switch while a move is being sent leaves without asking, or Stay leaves the selector showing
  // another project; or a move the planner queued holds the switch.
  testWidgets('a project is switched over a move being sent only once answered, and Stay restores the selector', (
    tester,
  ) async {
    final (backend, plans) = await _showBoard(tester, twoProjects: true);
    backend.moveGate = Completer<void>();
    final moving = plans.boards.selected!.move('StoryOne', 'Done');
    await settle(tester);
    expect(plans.boards.selected!.sendsMoves, isTrue, reason: 'the planner has not answered the move');
    final selector = find.byKey(const Key('planning-project'));
    Future<void> select(String name) async {
      await tester.tap(selector);
      await settle(tester);
      await tester.tap(find.byKey(Key('planning-project-item $name')));
      await settle(tester);
    }

    await select('other');
    expect(find.byType(AlertDialog), findsOneWidget);
    expect(find.byKey(const Key('planning-leave')), findsNothing, reason: 'the answer is waited for');
    await tester.tap(find.byKey(const Key('planning-stay')));
    await settle(tester);
    expect(find.descendant(of: selector, matching: find.text('checkout')), findsOneWidget);
    expect(find.descendant(of: selector, matching: find.text('other')), findsNothing);
    backend.moveGate!.complete();
    await moving;
    await settle(tester);
    await select('other');
    expect(find.byType(AlertDialog), findsNothing, reason: 'a queued move asks nothing');
    expect(find.text('Second project story'), findsOneWidget);
    expect(find.descendant(of: selector, matching: find.text('other')), findsOneWidget);
    expect(backend.moveCalls, hasLength(1), reason: 'the move was sent once and not again');
  });

  // Harm: switching machines hides a save still out, or chooses another provider with one over the preferred one.
  testWidgets('a provider with a save out stays shown, and the current one wins when both have one', (tester) async {
    final other = MockPlanningSource();
    addTearDown(other.end);
    final (backend, plans) = await _showBoard(tester, otherProvider: other);
    other.boards['checkout'] = {
      ...backend.boards['checkout']!,
      'stories': [
        {'id': 'StoryOne', 'title': 'Other provider story', 'state': 'Ready', 'issues': <Map<String, dynamic>>[]},
      ],
    };
    final client = plans.client as _Providers;
    final localBoard = plans.boards.selected!;
    client.listed.add(
      PlanningProvider(name: 'other-provider', connected: true, projects: ['checkout'], tracker: other, planner: other),
    );
    client.choose('other-provider');
    await settle(tester);
    final otherBoard = plans.boards.selected!;
    expect(find.text('Other provider story'), findsOneWidget);
    backend.moveGate = Completer<void>();
    other.moveGate = Completer<void>();
    client.choose('local');
    await settle(tester);
    unawaited(localBoard.move('StoryOne', 'Done'));
    client.choose('other-provider');
    await settle(tester);
    expect(find.text('A story'), findsOneWidget);
    expect(find.text('Other provider story'), findsNothing);
    expect(localBoard.pending.keys, ['StoryOne']);
    plans.boards.select('checkout', source: 'other-provider');
    await settle(tester);
    unawaited(otherBoard.move('StoryOne', 'Done'));
    plans.boards.select('checkout');
    await settle(tester);
    expect(find.text('Other provider story'), findsOneWidget);
    expect(find.text('A story'), findsNothing);
    expect(otherBoard.pending.keys, ['StoryOne']);
    client.choose('local');
    await settle(tester);
    expect(find.text('A story'), findsOneWidget);
    expect(find.text('Other provider story'), findsNothing);
    backend.moveGate!.complete();
    other.moveGate!.complete();
    await settle(tester);
  });

  // Harm: a leave question opened during a save stays blocked after the machine answers.
  testWidgets('a leave question updates when its in-flight save finishes', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    final board = plans.boards.selected!;
    backend.moveGate = Completer<void>();
    final saved = board.move('StoryOne', 'Done');
    await tester.pump();
    final leaving = confirmPlanningLeave(tester.element(find.byType(PlanningScreen)), [board]);
    await settle(tester);
    expect(find.text('Planning is saving'), findsOneWidget);
    expect(find.byKey(const Key('planning-leave')), findsNothing);
    backend.moveGate!.complete();
    await saved;
    await settle(tester);
    expect(find.text('Planning saved'), findsOneWidget);
    expect(find.byKey(const Key('planning-leave')), findsOneWidget);
    await tester.tap(find.byKey(const Key('planning-leave')));
    await settle(tester);
    expect(await leaving, isTrue);
    expect(find.byType(AlertDialog), findsNothing);
  });

  // Harm: simultaneous leave requests stack duplicate questions and resume two actions.
  testWidgets('a second leave request keeps exactly one question open', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    final board = plans.boards.selected!;
    backend.moveGate = Completer<void>();
    final moving = board.move('StoryOne', 'Done');
    await settle(tester);
    final context = tester.element(find.byType(PlanningScreen));
    final first = confirmPlanningLeave(context, [board]);
    await settle(tester);
    final second = await confirmPlanningLeave(context, [board], quitting: true);
    expect(second, isFalse);
    expect(find.byType(AlertDialog), findsOneWidget);
    expect(find.byKey(const Key('planning-stay')), findsOneWidget);
    await tester.tap(find.byKey(const Key('planning-stay')));
    await settle(tester);
    expect(await first, isFalse);
    backend.moveGate!.complete();
    await moving;
    await settle(tester);
  });

  // Harm: two phases of one name, or a nameless phase beside the stories outside the workflow, share one scroll and
  // crash the board.
  testWidgets('phases of one name and a nameless phase show without a crash', (tester) async {
    final (backend, _) = await _showBoard(tester);
    final data = backend.boards['checkout']!;
    data['phases'] = [
      {
        'name': 'Work',
        'states': ['Ready'],
      },
      {
        'name': 'Work',
        'states': ['Building'],
      },
      {
        'name': '',
        'states': ['Review'],
      },
    ];
    data['stories'] = [
      {'id': 'StoryOne', 'title': 'A story', 'state': 'Ready', 'issues': <Map<String, dynamic>>[]},
      {'id': 'StoryTwo', 'title': 'Outside', 'state': 'Elsewhere', 'issues': <Map<String, dynamic>>[]},
    ];
    backend.push('checkout', data);
    await settle(tester);
    expect(tester.takeException(), isNull, reason: 'no scroll is shared and no key repeats');
    expect(find.byKey(const Key('planning-card StoryTwo')), findsOneWidget, reason: 'the board stands');
  });

  // Harm: a found issue in the first card of a state far down its phase, or one the person narrowed the search to
  // while the board still scrolled, stays out of view and is taken for missing.
  testWidgets('a search brings the first card of a far state into view, and a narrowed search its own card', (
    tester,
  ) async {
    // Room above the board, as warnings and faults take it, must not turn the search's steps around.
    final (backend, _) = await _showBoard(tester, above: 250);
    final data = backend.boards['checkout']!;
    data['stories'] = [
      for (var number = 1; number <= 40; number++)
        {
          'id': 'Story$number',
          'title': 'Story number $number',
          'state': number == 40 ? 'Review' : 'Ready',
          'priority': 'High',
          'issues': [
            {'id': 'AB$number', 'repository': 'planner', 'title': 'Issue $number', 'state': 'Ready'},
          ],
        },
    ];
    backend.push('checkout', data);
    await settle(tester);
    final column = tester.getRect(find.byKey(const Key('planning-phase-scroll Work')));
    // What stands pinned at the column's top covers the cards under it.
    final head = tester.getRect(find.byKey(const Key('planning-boxes Work')));
    final view = Rect.fromLTRB(column.left, head.bottom, column.right, column.bottom);
    bool inView(String id) {
      final card = find.byKey(Key('planning-card $id'));
      if (card.evaluate().isEmpty) return false;
      final shown = tester.getRect(card);
      // A card taller than the view stands in it once its top does.
      return shown.top >= view.top && (shown.bottom <= view.bottom || shown.top <= view.top + 16);
    }

    await _search(tester, 'ab40');
    await settle(tester);
    expect(inView('Story40'), isTrue, reason: 'the first card of Review, far below, is in view');
    await _search(tester, '');
    await settle(tester);
    // Scrolled below the card it finds, the search must step up to it.
    tester
        .state<ScrollableState>(
          find
              .descendant(of: find.byKey(const Key('planning-phase-scroll Work')), matching: find.byType(Scrollable))
              .first,
        )
        .position
        .jumpTo(4000);
    await settle(tester);
    await _search(tester, 'ab12');
    await settle(tester);
    expect(inView('Story12'), isTrue, reason: 'a card above the view is brought into it');
    await _search(tester, '');
    await settle(tester);
    await _search(tester, 'ab3');
    await tester.pump();
    await _search(tester, 'ab39');
    await settle(tester);
    expect(inView('Story39'), isTrue, reason: 'the narrowed search shows its own card');
  });

  // Harm: an issue in a story outside the reported workflow lies far down that column, unseen, and is taken for missing.
  testWidgets('a search brings a far card outside the workflow into view', (tester) async {
    final (backend, _) = await _showBoard(tester);
    final data = backend.boards['checkout']!;
    data['stories'] = [
      for (var number = 1; number <= 30; number++)
        {
          'id': 'Story$number',
          'title': 'Story number $number after ab42',
          'state': 'Elsewhere',
          'priority': 'High',
          'issues': [
            if (number == 30) {'id': 'AB42', 'repository': 'planner', 'title': 'The far issue', 'state': 'Elsewhere'},
          ],
        },
    ];
    backend.push('checkout', data);
    await settle(tester);
    final card = find.byKey(const Key('planning-card Story30'));
    expect(card, findsNothing, reason: 'the card starts far below the visible column');
    await _search(tester, 'ab42');
    await settle(tester);
    expect(find.byKey(const Key('planning-issue-found AB42')), findsOneWidget, reason: 'the found issue is shown');
    final view = tester.getRect(find.byKey(const Key('planning-board-scroll')));
    final shown = tester.getRect(card);
    expect(shown.top >= view.top && shown.bottom <= view.bottom, isTrue, reason: 'the card $shown is inside $view');
  });

  // Harm: an old id an older planner still sends is shown or found as if it named the item, though no call takes it.
  testWidgets('a card, its issue rows and its narrowed tile show the reference alone', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    // Each card shows its open work, so the board needs the room to hold the cards and boxes this test reaches.
    tester.view.physicalSize = const Size(1280, 1600);
    final data = backend.boards['checkout']!;
    data['stories'] = [
      {
        'id': 'planner#7',
        'shortName': '#7',
        'title': 'A carried story',
        'state': 'Ready',
        'priority': 'High',
        'issues': [
          {'id': 'planner#9', 'alias': 'PL9', 'repository': 'planner', 'title': 'A carried issue', 'state': 'Ready'},
        ],
      },
    ];
    backend.push('checkout', data);
    await settle(tester);
    expect(find.text('planner#7'), findsOneWidget, reason: 'the card shows the reference alone');
    await _search(tester, 'pl9');
    await settle(tester);
    expect(find.byKey(const Key('planning-card planner#7')), findsNothing, reason: 'an old id finds nothing');
    await _search(tester, 'planner#9');
    await settle(tester);
    expect(find.text('planner#9 · planner'), findsOneWidget, reason: 'the issue row shows the reference alone');
    await _search(tester, '');
    await settle(tester);
    tester.widget<IconButton>(find.byKey(const Key('planning-fold-phase Work'))).onPressed!();
    await settle(tester);
    expect(find.text('#7'), findsOneWidget, reason: 'the narrowed tile shows the short name its tracker gives');
  });

  // Harm: an issue searched for by its number lies in a story far down its column, unseen, and is taken for missing.
  testWidgets('a search for an issue opens its story, marks the issue and brings the card into view', (tester) async {
    final (backend, plans) = await _showBoard(tester);
    final data = backend.boards['checkout']!;
    data['stories'] = [
      for (var number = 1; number <= 30; number++)
        {
          'id': 'Story$number',
          // Every story matches the search by its own words, so the search alone does not move the card up.
          'title': 'Story number $number after ab42',
          'state': 'Ready',
          'priority': 'High',
          'issues': [
            if (number == 30) {'id': 'AB42', 'repository': 'planner', 'title': 'The far issue', 'state': 'Ready'},
          ],
        },
    ];
    backend.push('checkout', data);
    await settle(tester);
    final phase = find.byKey(const Key('planning-phase-scroll Work'));
    final view = tester.getRect(phase);
    final card = find.byKey(const Key('planning-card Story30'));
    // A phase builds only the cards near its view, so the far card is not built yet.
    expect(card, findsNothing, reason: 'the card starts far below the visible phase');
    await _search(tester, 'ab42');
    await settle(tester);
    expect(find.byKey(const Key('planning-issue-found AB42')), findsOneWidget, reason: 'the found issue is marked');
    final shown = tester.getRect(card);
    expect(
      shown.top >= view.top && shown.bottom <= view.bottom,
      isTrue,
      reason: 'the card $shown is brought inside the visible board $view',
    );
    expect(plans.boards.selected!.preferences.expandedStories, isEmpty, reason: 'the person opened no issue list');

    // Harm: a person who scrolled away while typing is pulled back on every key.
    tester
        .state<ScrollableState>(find.descendant(of: phase, matching: find.byType(Scrollable)).first)
        .position
        .jumpTo(0);
    await settle(tester);
    expect(card, findsNothing, reason: 'the person scrolled the card out of view again');
    await _search(tester, 'ab42 ');
    await settle(tester);
    expect(card, findsNothing, reason: 'a search that finds the same first card does not scroll again');
  });
}

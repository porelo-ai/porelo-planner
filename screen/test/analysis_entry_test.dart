import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        Analysis,
        AnalysisMade,
        AnalysisPoint,
        AnalysisPointKind,
        AnalysisPointStanding,
        AnalysisRelease,
        AnalysisState,
        AnalysisTask,
        HeldSave,
        IssueList,
        IssueReply,
        ReleaseRepository,
        StoryReply;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans/analysis_entry.dart';
import 'package:porelo_planning/src/plans/analysis_source.dart';
import 'package:porelo_planning/src/plans/board_runs.dart';
import 'package:porelo_planning/src/plans/open_analyses.dart';

import 'support/analysis_support.dart';
import 'support/fake_planning.dart';
import 'support/hidden_focus.dart';
import 'support/story_work_support.dart';

/// Serves one board.
class _Tracker extends Fake implements TrackerSource {
  _Tracker(Map<String, dynamic> board) : _pages = MockPlanningSource()..boards['demo'] = board;

  final boards = StreamController<BoardSnapshot>();
  final MockPlanningSource _pages;

  @override
  String get label => 'tracker';

  @override
  Stream<BoardSnapshot> watchStories(String project) => boards.stream;

  @override
  Future<BoardSnapshot> planningWorkflow(String project) async => versioned(smallBoard());

  @override
  Future<List<HeldSave>> listHeldSaves(String project) async => const [];

  @override
  Future<StoryReply> getStory(String project, String story) => _pages.getStory(project, story);

  @override
  Future<IssueList> listStoryIssues(String project, String story) => _pages.listStoryIssues(project, story);

  @override
  Future<IssueReply> getIssue(String project, String issue) => _pages.getIssue(project, issue);
}

/// The planner's analyses: each make is kept and answers the analysis `a1`, which a test tells as made.
class _Source implements AnalysisSource {
  final made = <(List<String>, Map<String, String>)>[];
  final live = ValueNotifier<Analysis?>(null);

  @override
  Future<AnalysisMade> makeAnalysis(String project, List<String> stories, Map<String, String> seen) async {
    made.add((stories, seen));
    final read = _analysis(stories);
    live.value = read;
    return AnalysisMade(analysis: read.analysis, chat: read.chat, agents: read.agents, release: read.release);
  }

  @override
  Future<Analysis> readAnalysis(String project, String analysis) async => live.value ?? (throw StateError('none'));

  @override
  ValueListenable<Analysis?> watchAnalysis(String project, String analysis) => live;

  @override
  final open = OpenAnalyses();

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

Analysis _analysis(List<String> stories, {String state = AnalysisState.made, List<AnalysisPoint> points = const []}) =>
    analysisOf(
      analysis: 'a1',
      points: points,
      stories: stories,
      chat: 'analysis-a1',
      state: state,
      bound: 40000000,
      release: const AnalysisRelease(
        stock: 'planner/analysis/a1',
        tasksWanted: 1,
        releaseRepositories: [ReleaseRepository(repository: 'repo', wanted: 1)],
        wholeProject: false,
        until: '2026-12-21T23:00:00Z',
      ),
    );

/// The places of a board with its analyses alone.
class _Places extends NoPlaces {
  _Places(this.source, this.host);

  final _Source source;
  final TestHost host;
  AnalysisEntry? entry;

  ProjectBoard? board;

  @override
  BoardAnalyses? get analyses => entry ??= AnalysisEntry(board!, source, host: host, keys: null, provider: 'local');
}

/// The client of one provider's boards.
class _Client extends ChangeNotifier implements BoardClient {
  _Client(this.providers);

  @override
  final List<BoardProvider> providers;

  @override
  String? get currentProvider => null;

  @override
  String? get chosenProject => null;

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

Future<(TestHost, _Source)> _shown(
  WidgetTester tester, {
  String? story,
  Map<String, dynamic>? board,
  double width = 1280,
  BoardPlace? place,
}) async {
  tester.view.physicalSize = Size(width, 900);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final tracker = _Tracker(board ?? smallBoard());
  final boards = MachineBoards(
    _Client([
      BoardProvider(name: 'local', connected: true, projects: const ['demo'], tracker: tracker),
    ]),
  );
  addTearDown(boards.dispose);
  tracker.boards.add(versioned(board ?? smallBoard()));
  final host = TestHost()..go(place ?? BoardPlace(project: 'demo', source: 'local', story: story));
  final source = _Source();
  final places = _Places(source, host);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: ListenableBuilder(
          listenable: Listenable.merge([boards, host]),
          builder: (_, _) => BoardPages(
            boards: boards,
            host: host,
            place: host.place as BoardPlace,
            placesOf: (board) => places..board = board,
          ),
        ),
      ),
    ),
  );
  await tester.pumpAndSettle();
  return (host, source);
}

void main() {
  testWidgets("a story's Analyze makes its analysis at the versions shown and opens it over the story", (tester) async {
    final (host, source) = await _shown(tester, story: 'S1');

    await tester.tap(find.byKey(const Key('planning-story-analyze S1')));
    await tester.pumpAndSettle();

    final (stories, seen) = source.made.single;
    expect(stories, ['S1']);
    expect(seen.keys, containsAll(['S1', 'I1']));
    expect(host.place, const BoardPlace(project: 'demo', source: 'local', story: 'S1', analysis: 'a1'));
    expect(find.byKey(const Key('analysis-start')), findsOneWidget);

    await tester.tap(find.byKey(const Key('planning-crumb 1')));
    await tester.pumpAndSettle();
    expect(host.place, const BoardPlace(project: 'demo', source: 'local', story: 'S1'));
  });

  testWidgets('a story with an analysis not yet accepted offers Open analysis in place of Analyze', (tester) async {
    final (host, source) = await _shown(tester, story: 'S1');

    source.open.told('demo', _analysis(['S1'], state: AnalysisState.running));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('planning-story-analyze S1')), findsNothing);
    await tester.tap(find.byKey(const Key('planning-story-open-analysis S1')));
    await tester.pumpAndSettle();
    expect(host.place, const BoardPlace(project: 'demo', source: 'local', story: 'S1', analysis: 'a1'));

    source.open.told('demo', _analysis(['S1'], state: AnalysisState.accepted));
    host.go(const BoardPlace(project: 'demo', source: 'local', story: 'S1'));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('planning-story-analyze S1')), findsOneWidget);

    // Harm: a story whose analysis ended leads to it for good and is never analyzed again.
    source.open.told('demo', _analysis(['S1'], state: AnalysisState.ended));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('planning-story-analyze S1')), findsOneWidget);
  });

  // Harm: a person at the keyboard loses the focus and opens or moves something unseen.
  for (final width in [1280.0, 390.0]) {
    testWidgets('Tab never reaches the page behind an opened one, $width wide', (tester) async {
      // The test's font is far wider than the window's, whose text fits at 390.
      if (width < 600) tester.platformDispatcher.textScaleFactorTestValue = 0.6;
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final (host, source) = await _shown(tester, width: width);
      expect(await hiddenByTab(tester), 0, reason: 'the board alone');
      expect(FocusManager.instance.primaryFocus?.context, isNotNull, reason: 'Tab reaches the board shown');
      source.live.value = _analysis(['S1']);

      for (final place in const [
        BoardPlace(project: 'demo', source: 'local', analysis: 'a1'),
        BoardPlace(project: 'demo', source: 'local', story: 'S1'),
        BoardPlace(project: 'demo', source: 'local', story: 'S1', analysis: 'a1'),
      ]) {
        host.go(const BoardPlace(project: 'demo', source: 'local'));
        await tester.pumpAndSettle();
        await hiddenByTab(tester, times: 8);
        host.go(place);
        await tester.pumpAndSettle();
        expect(focusHidden(), isFalse, reason: 'the focus left the hidden page: $place');
        expect(await hiddenByTab(tester), 0, reason: 'Tab: $place');
        expect(await hiddenByTab(tester, back: true), 0, reason: 'Shift+Tab: $place');
      }
    });
  }

  // Harm: a person at the keyboard starts from the top of the board after each page.
  testWidgets('back on the board the focus is where it was', (tester) async {
    final (host, source) = await _shown(tester);
    source.live.value = _analysis(['S1']);
    await hiddenByTab(tester, times: 8);
    final before = FocusManager.instance.primaryFocus;

    host.go(const BoardPlace(project: 'demo', source: 'local', analysis: 'a1'));
    await tester.pumpAndSettle();
    await hiddenByTab(tester, times: 3);
    expect(FocusManager.instance.primaryFocus, isNot(same(before)));
    host.go(const BoardPlace(project: 'demo', source: 'local'));
    await tester.pumpAndSettle();

    expect(FocusManager.instance.primaryFocus, same(before));
  });

  testWidgets('the board analyzes the stories checked, in its order, and opens the analysis over itself', (
    tester,
  ) async {
    final (host, source) = await _shown(tester);

    await tester.tap(find.byKey(const Key('planning-board-menu')));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Analyze stories'));
    await tester.pumpAndSettle();
    expect(tester.widget<FilledButton>(find.byKey(const Key('planning-analyze-chosen'))).onPressed, isNull);

    await tester.tap(find.byKey(const Key('planning-analyze-check S2')));
    await tester.pump();
    await tester.tap(find.byKey(const Key('planning-analyze-check S1')));
    await tester.pump();
    expect(find.text('Analyze 2 stories'), findsOneWidget);
    await tester.tap(find.byKey(const Key('planning-analyze-chosen')));
    await tester.pumpAndSettle();

    expect(source.made.single.$1, ['S1', 'S2']);
    expect(host.place, const BoardPlace(project: 'demo', source: 'local', analysis: 'a1'));
    expect(find.text('Analysis of 2 stories'), findsOneWidget);

    await tester.tap(find.byKey(const Key('planning-crumb 0')));
    await tester.pumpAndSettle();
    expect(host.place, const BoardPlace(project: 'demo', source: 'local'));
    expect(find.byKey(const Key('planning-analyze-choice')), findsNothing);
  });

  // Harm: the window's menu opens the board without naming its project, and an analysis made there takes the board away:
  // the person thinks the planner is gone.
  testWidgets("an analysis made on the board the window's menu opened shows its page", (tester) async {
    final (host, source) = await _shown(tester, place: const BoardPlace());

    await tester.tap(find.byKey(const Key('planning-board-menu')));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Analyze stories'));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('planning-analyze-check S1')));
    await tester.pump();
    await tester.tap(find.byKey(const Key('planning-analyze-chosen')));
    await tester.pumpAndSettle();

    expect(source.made, hasLength(1));
    expect(host.place, const BoardPlace(project: 'demo', source: 'local', analysis: 'a1'));
    expect(find.byKey(const Key('analysis-start')), findsOneWidget);
  });

  // Harm: a point names its story by a piece of the id, which is another story's name or none.
  testWidgets('a point names its story by its short name, unchanged, else by its whole id', (tester) async {
    for (final (names, shown) in [
      (['~one', 'two'], '~one'),
      (['same', 'same'], 'S1'),
    ]) {
      final board = smallBoard();
      for (final (index, name) in names.indexed) {
        ((board['stories'] as List)[index] as Map<String, dynamic>)['shortName'] = name;
      }
      final (host, source) = await _shown(tester, board: board);
      source.live.value = _analysis(
        ['S1', 'S2'],
        state: AnalysisState.running,
        points: [
          analysisPoint(
            key: 'p1',
            agent: 'Agent Planner',
            task: const AnalysisTask(machine: 'here', project: 'demo', name: 'analysis-a1-a'),
            kind: AnalysisPointKind.issue,
            standing: AnalysisPointStanding.open,
            issue: 'I1',
            plan: 'Its plan.',
            size: 'S',
            estimate: 60,
          ),
        ],
      );
      host.go(const BoardPlace(project: 'demo', source: 'local', analysis: 'a1'));
      await tester.pumpAndSettle();
      expect(find.textContaining('   story $shown', findRichText: true), findsOneWidget);
      await tester.pumpWidget(const SizedBox.shrink());
    }
  });

  // Harm: the person accepts for a move that does not come, or is not told of one that does.
  testWidgets('the page names the state the planner says the acceptance moves to, whatever run the story has', (
    tester,
  ) async {
    final small = smallBoard();
    final [first as Map<String, dynamic>, ...others] = small['stories'] as List;
    final backend = FakePlanningSource({
      ...small,
      'work': [
        {
          'state': 'Building',
          'from': ['Backlog'],
          'done': 'Review',
          'then': null,
          'blocked': null,
          'per': 'STORY',
          'modes': ['UNATTENDED'],
          'order': '',
          'models': <String, String>{},
        },
      ],
      'stories': [
        {
          ...first,
          'issues': [
            {...(first['issues'] as List).single as Map<String, dynamic>, 'state': 'Building'},
          ],
          'work': {
            'atWork': false,
            'tasks': <Object>[],
            'issues': [
              {'issue': 'I1', 'reason': 'NONE'},
            ],
          },
        },
        ...others,
      ],
    });
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    final source = _Source()..live.value = _analysis(['S1'], state: AnalysisState.running);
    final entry = AnalysisEntry(board, source, host: TestHost(), keys: null, provider: 'local');
    addTearDown(() async {
      entry.dispose();
      board.dispose();
      await backend.close();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: ListenableBuilder(listenable: board, builder: (context, _) => entry.page(context, 'a1')),
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(board.runs.workOf(board.stories.first), isNotNull);
    Analysis moving(String state) => Analysis.fromJson({
      ..._analysis(['S1'], state: state).toJson(),
      'movesTo': 'Estimated',
    });
    String said(String start) => tester.widget<Text>(find.textContaining(start)).data!;
    expect(said('Ready. '), isNot(contains('moves the issues')));

    source.live.value = moving(AnalysisState.running);
    await tester.pumpAndSettle();
    expect(said('Ready. '), contains('moves the issues to Estimated'));

    source.live.value = moving(AnalysisState.accepted);
    await tester.pumpAndSettle();
    expect(said('Accepted. '), contains('the issues stand in Estimated'));

    source.live.value = _analysis(['S1'], state: AnalysisState.accepted);
    await tester.pumpAndSettle();
    expect(said('Accepted. '), isNot(contains('the issues stand in')));
  });
}

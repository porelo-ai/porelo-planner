import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show HeldSave, Issue, IssueList, IssueReply, Story, StoryReply;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';

/// Serves one board and nothing of a run or a plan.
class _Tracker extends Fake implements TrackerSource {
  _Tracker(Map<String, dynamic> board) : _pages = MockPlanningSource()..boards['demo'] = board;

  final _boards = StreamController<BoardSnapshot>();

  /// Answers a story's and an issue's page from the same board.
  final MockPlanningSource _pages;

  @override
  String get label => 'tracker';

  @override
  Stream<BoardSnapshot> watchStories(String project) => _boards.stream;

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

/// Fills each place with one line of its own and counts what is started.
class _Places extends NoPlaces {
  final started = <String>[];

  @override
  bool get starts => true;

  @override
  List<Widget> head(BuildContext context, BoardHead at) => [Text('head ${at.name}')];

  @override
  List<BoardLine> lines(Story story) => [
    BoardLine(['line of ${story.id}']),
  ];

  @override
  List<BoardAction> actions(BuildContext Function() context, Story story, {required VoidCallback open}) => [
    BoardAction(id: 'filled ${story.id}', label: 'Filled action', run: () => started.add(story.id)),
  ];

  @override
  List<Widget> storySections(BuildContext context, ItemDetail detail, Story story) => const [Text('filled section')];

  @override
  String? worker(Story story, Issue issue) => 'worker of ${issue.id}';

  @override
  List<Widget> issueSections(BuildContext context, ItemDetail detail, Issue issue) => [Text('section of ${issue.id}')];

  @override
  List<Widget>? issueWork(BuildContext context, ItemDetail detail, Issue issue, {required String? story}) => [
    Text('work of ${issue.id}'),
  ];
}

Future<ProjectBoard> _shown(WidgetTester tester, {BoardPlaces? places, String? story, String? issue}) async {
  final working = smallBoard();
  ((working['stories'] as List).first as Map<String, dynamic>)['state'] = 'Building';
  final tracker = _Tracker(working);
  final boards = MachineBoards(
    _Client([
      BoardProvider(name: 'local', connected: true, projects: const ['demo'], tracker: tracker),
    ]),
  );
  addTearDown(boards.dispose);
  tracker._boards.add(versioned(working));
  final host = TestHost();
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: ListenableBuilder(
          listenable: boards,
          builder: (_, _) => BoardPages(
            boards: boards,
            host: host,
            place: BoardPlace(project: 'demo', source: 'local', story: story, issue: issue),
            placesOf: places == null ? null : (_) => places,
          ),
        ),
      ),
    ),
  );
  await tester.pumpAndSettle();
  return boards.selected!;
}

/// The providers of the boards alone.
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

void main() {
  // Harm: the board of a project nothing works is not shown, or offers a start nobody can take.
  testWidgets('with its places empty the board shows every part of its own and no word of a run', (tester) async {
    final board = await _shown(tester);
    expect(board.stories, isNotEmpty);
    final story = board.stories.first;
    expect(find.text(story.title), findsOneWidget);
    expect(board.problem, isNull);
    for (final words in ['run is not known', 'nobody at work', 'Work not reported']) {
      expect(find.textContaining(words), findsNothing, reason: words);
    }
    expect(find.byKey(const Key('planning-start-assistant')), findsNothing, reason: 'no assistant to start');
    await tester.tap(find.byKey(Key('planning-menu ${story.id}')));
    await tester.pumpAndSettle();
    expect(find.text('Start work…'), findsNothing);
    expect(find.text('Stop work'), findsNothing);
    expect(find.text('Read anew'), findsOneWidget, reason: 'the board keeps its own actions');
  });

  // Harm: what works the stories has no way onto the board, so a run needs a page of its own.
  testWidgets('what fills the places stands on the board beside its own parts', (tester) async {
    final places = _Places();
    final board = await _shown(tester, places: places);
    final story = board.stories.first;
    for (final at in BoardHead.values) {
      expect(find.text('head ${at.name}'), findsOneWidget);
    }
    expect(find.text('line of ${story.id}'), findsOneWidget);
    await tester.tap(find.byKey(Key('planning-menu ${story.id}')));
    await tester.pumpAndSettle();
    expect(find.text('Read anew'), findsOneWidget, reason: 'the board keeps its own actions');
    await tester.tap(find.text('Filled action'));
    await tester.pumpAndSettle();
    expect(places.started, [story.id]);
  });

  // Harm: a story's or an issue's page shows no work though a run works it, or cannot be opened where nothing does.
  for (final places in [null, _Places()]) {
    final filled = places == null ? findsNothing : findsOneWidget;
    final how = places == null ? 'empty' : 'filled';
    testWidgets("a story's page stands whole with its places $how", (tester) async {
      await _shown(tester, places: places, story: 'S1');
      expect(find.text('First story'), findsOneWidget);
      expect(find.text('First issue'), findsOneWidget);
      expect(find.text('filled section'), filled);
      expect(find.textContaining('worker of I1', findRichText: true), filled);
    });

    testWidgets("an issue's page stands whole with its places $how", (tester) async {
      await _shown(tester, places: places, story: 'S1', issue: 'I1');
      expect(find.text('First issue'), findsOneWidget);
      expect(find.text('section of I1'), filled);
      expect(find.text('work of I1'), filled);
    });
  }
}

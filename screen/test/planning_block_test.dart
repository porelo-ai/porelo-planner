import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show IdeaDiscussionStarted, Move, PlanDraftIssue, ProjectRow, ProjectRowState, SaveQueued, StartedTaskState;
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/block/block_window.dart';

import 'support/answering_source.dart';
import 'support/fake_planning.dart';
import 'support/planned_window.dart';
import 'support/read_work.dart';
import 'support/story_work_support.dart';
import 'support/both_blocks.dart';
import 'support/whole_work.dart';

/// A window that knows the block by the contract alone.
class _Window extends StatelessWidget {
  const _Window(this.block, this.host);

  final Block block;
  final FakeBlockHost host;

  @override
  Widget build(BuildContext context) => MaterialApp(
    home: Scaffold(
      body: Column(
        children: [
          ValueListenableBuilder(
            valueListenable: block.entries('here'),
            builder: (context, entries, _) => Wrap(
              children: [
                for (final entry in entries)
                  TextButton(
                    key: ValueKey('entry ${entry.id}'),
                    onPressed: () => host.go(BlockPlace(place: entry.place)),
                    child: Text(entry.count == null ? entry.label : '${entry.label} ${entry.count}'),
                  ),
              ],
            ),
          ),
          Expanded(
            child: ListenableBuilder(
              listenable: host,
              builder: (context, _) => block.page(
                host.place ?? const BlockPlace(place: ''),
                const BlockPageFrame(note: SizedBox(), help: SizedBox()),
              ),
            ),
          ),
        ],
      ),
    ),
  );
}

/// A provider whose saves wait until a test lets them answer.
class _HeldSource extends FakePlanningSource {
  _HeldSource(super.board);

  final gate = Completer<void>();

  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<Move> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    await gate.future;
    return super.saveMoves(project, moves, seen, digest: digest, confirm: confirm, requestKey: requestKey);
  }
}

/// A planner whose discussions are offered with a start that waits for the person's key.
class _WaitingDiscussion extends MockPlanningSource {
  @override
  Future<IdeaDiscussionStarted> discussIdea(
    String project,
    String idea, {
    String? agent,
    String? model,
    String? requestKey,
  }) async {
    final offered = await super.discussIdea(project, idea, agent: agent, model: model, requestKey: requestKey);
    final offer = offered.task.offer;
    return IdeaDiscussionStarted(
      task: offered.task,
      start: readStart({'offer': offer, 'key': offer, ...waitsForKey(offer, 0)}),
    );
  }
}

/// A board with as many stories waiting for review as [review].
Map<String, dynamic> _figures({required int review}) => {
  'revision': 'r1',
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Review', 'kind': 'REVIEW'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog', 'Building', 'Review', 'Finished'],
    },
  ],
  'work': [
    wholeWorkRule({
      'state': 'Building',
      'from': ['Backlog'],
      'done': 'Review',
      'per': 'story',
      'modes': ['UNATTENDED'],
      'order': 'Build {story}',
      'models': {'codex': 'gpt'},
    }),
  ],
  'faults': <Object>[],
  'repositories': ['repo'],
  'stories': [
    for (var n = 0; n < review; n++)
      {'id': 'R$n', 'title': 'A story', 'state': 'Review', 'priority': 'High', 'issues': <Object>[]},
  ],
};

BlockMachine _machine(
  String id, {
  String kind = 'local',
  bool here = false,
  bool current = false,
  bool watched = true,
  List<BlockProject>? projects,
}) => BlockMachine(
  id: id,
  name: id,
  kind: kind,
  isThisComputer: here,
  current: current,
  watched: watched,
  reached: watched,
  reach: '',
  projects: projects,
);

BothBlocks _block(FakeBlockHost host, PlanningClient client, {String? planner}) =>
    BothBlocks(host, client: client, planner: planner);

/// The agents of [client]'s machines, as the block resolves a source of this computer's client.
BlockPlanningAgents _agentsOf(BlockHost host, PlanningClient client, String? Function() project) => BlockPlanningAgents(
  host,
  client,
  project: project,
  machineOf: (source, project) => planningMachineOf(host.machines.value, client, source, project: project),
);

void main() {
  late FakeBlockHost host;
  late MockPlanningSource source;

  setUp(() {
    host = FakeBlockHost();
    host.machines.value = [_machine('here', here: true)];
    source = MockPlanningSource();
    addTearDown(host.dispose);
  });

  // Harm: a place restored without a machine, or gone to before this computer was listed, selects no rail row.
  testWidgets('a place without a machine stands under this computer, one step up and once it is listed', (
    tester,
  ) async {
    host.machines.value = [_machine('here', here: true), _machine('box', kind: 'host')];
    final block = _block(host, MockPlanningClient.of(source));
    addTearDown(block.dispose);
    final story = const BoardPlace(project: 'demo', story: 'ST1').written;
    expect(block.above(BlockPlace(place: story))!.machine, 'here', reason: 'no machine is this computer');
    expect(
      block.above(BlockPlace(place: story, machine: 'box'))!.machine,
      'box',
      reason: 'a named one stays',
    );

    host.machines.value = const [];
    expect(block.above(BlockPlace(place: story))!.machine, isNull, reason: 'nothing listed names nothing');
    host.go(BlockPlace(place: story));
    host.machines.value = [_machine('here', here: true)];
    await tester.pump(const Duration(seconds: 1));
    expect(host.place!.machine, 'here', reason: 'the place takes this computer once the window lists it');
    expect(placeOf(host.place!.place).story, 'ST1', reason: 'the place itself stays');
  });

  // Harm: the board of another project than the one chosen in the window is worked on.
  test('a block that reaches its planner itself follows the project chosen in the window', () async {
    final block = BothBlocks(host);
    addTearDown(block.dispose);
    expect(block.client.chosenProject, isNull);
    var told = 0;
    block.client.addListener(() => told++);
    host.chosenProject.value = 'demo';
    expect(block.client.chosenProject, 'demo');
    expect(told, 1, reason: 'a board that is open must follow the choice');
  });

  // Harm: an unknown figure shown as "nothing needs you".
  testWidgets('the rows of this computer carry no count where no planner lists its projects', (tester) async {
    final answering = FakePlanningSource(_figures(review: 2));
    final block = _block(host, FakePlanningClient([provider('local', answering)]));
    addTearDown(block.dispose);
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));

    final rows = block.entries('here').value;
    expect(rows.map((entry) => entry.id), ['board', 'plans'], reason: 'the two rows');
    expect(rows.map((entry) => (entry.count, entry.countWords)), everyElement((null, null)), reason: 'never 0');
    expect((placeOf(rows.first.place) as BoardPlace).filter, isNull, reason: 'the row opens every story');
    host.go(
      BlockPlace(
        machine: 'here',
        place: const BoardPlace(project: 'demo').written,
      ),
    );
    await tester.pump(const Duration(seconds: 1));
    expect(
      block.entries('here').value.first.place,
      host.place!.place,
      reason: 'while the board is shown its row stands at that place, so the window selects it',
    );
    expect(block.entries(null).value, isEmpty, reason: 'nothing of planning stands at the top');
    expect(block.entries('a machine').value, isEmpty, reason: 'a machine the window does not list has none');
  });

  // Harm: a place of another version breaks the start of the window.
  test('a place of another version, and one that is no place, opens the board', () {
    for (final text in [
      '',
      '2?story=ST1',
      'board',
      '1?story=%E0%A4%A',
      '1?story=%zz',
      '1?view=gone&filter=gone',
      '?',
    ]) {
      final place = placeOf(text);
      expect(
        place,
        isA<BoardPlace>().having((each) => (each.story, each.filter), 'what it opens', (null, null)),
        reason: text,
      );
    }
    expect(placeOf(null), const BoardPlace());
  });

  test('a place is read back as it was written', () {
    for (final place in const [
      BoardPlace(),
      PlansPlace(project: 'a&b=c d', source: 'mü?', story: 'r#1', issue: 'r#2'),
      BoardPlace(project: 'p', filter: PlanningFilter.review),
    ]) {
      expect(placeOf(place.written), place);
    }
  });

  testWidgets('a window of the contract alone opens the board, a story and an issue, 390 wide', (tester) async {
    tester.view.physicalSize = const Size(390, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final block = _block(host, MockPlanningClient.of(source));
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, host));
    await tester.pump(const Duration(seconds: 1));
    expect(tester.takeException(), isNull);

    final board = block.boards.sources.single;
    final story = board.stories.firstWhere((each) => each.issues.isNotEmpty);
    final issue = story.issues.first;
    final open = block.commands(null).where((command) => command.unavailable == null);
    await open.firstWhere((command) => command.label.contains(issue.id)).run();
    await tester.pump(const Duration(seconds: 1));
    expect(placeOf(host.place!.place).issue, issue.id);
    expect(find.textContaining(issue.id), findsWidgets);

    host.go(block.above(host.place!)!);
    await tester.pump(const Duration(seconds: 1));
    final at = placeOf(host.place!.place);
    expect((at.story, at.issue), (story.id, null));
    expect(block.entries('here').value.map((entry) => entry.id), contains('story'));

    host.go(block.above(host.place!)!);
    await tester.pump(const Duration(seconds: 1));
    expect(block.above(host.place!), isNull);
    expect(block.entries('here').value.map((entry) => entry.id), isNot(contains('story')));
    expect(tester.takeException(), isNull);

    // Harm: an issue of no story goes up to an empty story's page instead of the board it was opened from.
    final alone = BlockPlace(
      place: const BoardPlace(project: 'demo', story: '', issue: 'B900').written,
    );
    final up = placeOf(block.above(alone)!.place);
    expect(up, const BoardPlace(project: 'demo'));

    // Harm: the list of the review count stands under no row, so the window selects and unfolds none.
    final filtered = BlockPlace(
      place: const BoardPlace(project: 'demo', filter: PlanningFilter.review).written,
    );
    final under = placeOf(block.above(filtered)!.place);
    expect(under, const BoardPlace(project: 'demo'));
    expect(block.above(block.above(filtered)!), isNull);
  });

  /// Waits for [done], the source's answers arriving by the clock.
  Future<void> until(WidgetTester tester, bool Function() done, String what) async {
    for (var wait = 0; wait < 100; wait++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 30)));
      await tester.pump(const Duration(milliseconds: 50));
      if (done()) return;
    }
    fail('$what did not come');
  }

  // Harm: a draft deleted on its own page stays in the number beside Plans until the Plans page is opened.
  testWidgets('the number beside Plans drops as a draft is deleted on its own page', (tester) async {
    source.boards['demo'] = mockPlanningBoard();
    source.machinePlans = [];
    final draft = (await tester.runAsync(() => source.createDraft('demo', const [])))!;
    final client = FakePlanningClient([provider('here', source)]);
    final block = _block(host, client);
    addTearDown(block.dispose);
    host.go(
      BlockPlace(
        place: PlansPlace(project: 'demo', plan: draft.id, view: PlansView.plan).written,
      ),
    );
    await tester.pumpWidget(_Window(block, host));
    int? count() => block.entries('here').value.singleWhere((entry) => entry.id == 'plans').count;
    await until(tester, () => find.byKey(const Key('plan-draft-delete')).evaluate().isNotEmpty, 'the draft');
    await until(tester, () => count() == 1, 'the draft counted');

    await tester.tap(find.byKey(const Key('plan-draft-delete')));
    await until(tester, () => find.byKey(const Key('plan-draft-delete-sure')).evaluate().isNotEmpty, 'the question');
    await tester.tap(find.byKey(const Key('plan-draft-delete-sure')));
    await until(tester, () => source.deletedDrafts.isNotEmpty, 'the deletion');

    await until(tester, () => (count() ?? 0) == 0, 'the draft gone from the count');
  });

  // Harm: a draft whose analysis is not accepted is offered for release in the window, or its page cannot open that
  // analysis, since the window's pages were given no way to read the draft's analysis.
  testWidgets('a draft waiting for its analysis offers Open analysis on its page in the window, and no Release', (
    tester,
  ) async {
    source.boards['demo'] = mockPlanningBoard();
    source.machinePlans = [];
    final draft = (await tester.runAsync(
      () => source.createDraft('demo', const [PlanDraftIssue(issue: 'F444', story: 'ST292')]),
    ))!;
    source.draftAnalyses['demo/${draft.id}'] = 'a1';
    final client = FakePlanningClient([provider('here', source)]);
    final block = _block(host, client);
    addTearDown(block.dispose);
    host.go(
      BlockPlace(
        place: PlansPlace(project: 'demo', plan: draft.id, view: PlansView.plan).written,
      ),
    );
    await tester.pumpWidget(_Window(block, host));
    await until(tester, () => find.byKey(const Key('plan-draft-delete')).evaluate().isNotEmpty, 'the draft');

    expect(
      tester.widget<FilledButton>(find.byKey(const Key('plan-draft-release'))).onPressed,
      isNull,
      reason: 'no Release',
    );
    expect(find.text("The plan's analysis is not accepted yet."), findsOneWidget, reason: 'why it waits');
    expect(find.byKey(const Key('plan-draft-open-analysis')), findsOneWidget, reason: 'the analysis opens from here');
  });

  // Harm: the person is offered an analysis that does not exist, or sees a count of issues and a code where the page
  // has to say that the analysis could not be made and why.
  testWidgets('a draft whose analysis could not be made says why on its page, with no button and no Release', (
    tester,
  ) async {
    source.boards['demo'] = mockPlanningBoard();
    source.machinePlans = [];
    final draft = (await tester.runAsync(
      () => source.createDraft('demo', const [PlanDraftIssue(issue: 'F444', story: 'ST292')]),
    ))!;
    source.analysesNotMade['demo/${draft.id}'] = "The project's board could not be read";
    final client = FakePlanningClient([provider('here', source)]);
    final block = _block(host, client);
    addTearDown(block.dispose);
    host.go(
      BlockPlace(
        place: PlansPlace(project: 'demo', plan: draft.id, view: PlansView.plan).written,
      ),
    );
    await tester.pumpWidget(_Window(block, host));
    await until(tester, () => find.byKey(const Key('plan-draft-delete')).evaluate().isNotEmpty, 'the draft');

    final box = find.byKey(const Key('plan-draft-checks ANALYSIS_NOT_MADE'));
    expect(
      find.descendant(of: box, matching: find.textContaining("The project's board could not be read")),
      findsOneWidget,
      reason: 'why there is none',
    );
    expect(
      find.descendant(of: box, matching: find.byWidgetPredicate((widget) => widget is ButtonStyleButton)),
      findsNothing,
      reason: 'the next read tries again by itself',
    );
    expect(find.byKey(const Key('plan-draft-checks-fold ANALYSIS_NOT_MADE')), findsNothing, reason: 'of no issue');
    expect(
      tester.widget<FilledButton>(find.byKey(const Key('plan-draft-release'))).onPressed,
      isNull,
      reason: 'no Release',
    );
  });

  // Harm: a saved place shows another project's board than the one it names, or a click on the Board row changes the
  // project because a story waits for a review in another one.
  testWidgets('a place shows the project it names, and the Board row stays at the project shown', (tester) async {
    final client = FakePlanningClient([
      provider('one', FakePlanningSource(_figures(review: 0), label: 'one'), project: 'first'),
      PlanningProvider(
        name: 'two',
        connected: true,
        projects: ['second'],
        tracker: FakePlanningSource(_figures(review: 1), label: 'two'),
        projectEntries: [ProjectRow(name: 'second', state: ProjectRowState.open, needsYou: 1)],
      ),
    ]);
    final block = _block(host, client);
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, host));
    await tester.pump(const Duration(seconds: 1));
    expect(block.boards.selected!.project, 'first');

    host.go(BlockPlace(place: block.entries('here').value.singleWhere((entry) => entry.id == 'board').place));
    await tester.pump(const Duration(seconds: 1));
    expect(block.boards.selected!.project, 'first', reason: 'a story waits in the second project alone');

    host.go(BlockPlace(place: const BoardPlace(project: 'second').written));
    await tester.pump(const Duration(seconds: 1));
    expect(block.boards.selected!.project, 'second');

    block.boards.select('first');
    await tester.pump(const Duration(seconds: 1));
    expect(block.boards.selected!.project, 'first', reason: 'one place is applied once');
    host.go(BlockPlace(place: const BoardPlace(project: 'first').written));
    await tester.pump(const Duration(seconds: 1));
    expect(block.boards.selected!.project, 'first');
  });

  // Harm: the Board row opens another project than the one shown last.
  testWidgets('the Board row follows the project shown, with every story', (tester) async {
    final client = FakePlanningClient([
      provider('one', FakePlanningSource(_figures(review: 1), label: 'one'), project: 'first'),
      provider('two', FakePlanningSource(_figures(review: 1), label: 'two'), project: 'second'),
    ]);
    final block = _block(host, client);
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, host));
    await tester.pump(const Duration(seconds: 1));
    Future<void> opensEveryStoryOf(String project) async {
      host.go(BlockPlace(place: block.entries('here').value.singleWhere((entry) => entry.id == 'board').place));
      await tester.pump(const Duration(seconds: 1));
      expect(block.boards.selected!.project, project);
      expect((placeOf(host.place!.place) as BoardPlace).filter, isNull, reason: 'every story of $project');
    }

    await opensEveryStoryOf('first');
    block.boards.select('second');
    await tester.pump(const Duration(seconds: 1));
    await opensEveryStoryOf('second');
  });

  // Harm: a shortcut or the finder runs a move on another provider's board than the one it was chosen for.
  testWidgets('two providers of one project give commands of their own', (tester) async {
    final board = _figures(review: 0);
    (board['stories'] as List).add({
      'id': 'ST1',
      'title': 'A story',
      'state': 'Building',
      'priority': 'High',
      'issues': [
        {'id': 'PI1', 'title': 'An issue', 'state': 'Building', 'size': 'S'},
      ],
    });
    final client = FakePlanningClient([
      provider('one', FakePlanningSource(board, label: 'one')),
      provider('two', FakePlanningSource(board, label: 'two')),
    ]);
    final block = _block(host, client);
    addTearDown(block.dispose);
    await tester.pump(const Duration(seconds: 1));

    final ids = block.commands(null).map((command) => command.id).toList();
    expect(ids.toSet(), hasLength(ids.length));
    expect(ids.where((id) => id.startsWith('planning.open/')), hasLength(2));
    final moves = ids.where((id) => id.startsWith('planning.moveIssue/'));
    expect(moves.where((id) => id.contains('/one/')), isNotEmpty);
    expect(moves.where((id) => id.contains('/two/')), isEmpty, reason: 'the hidden board has never been read');
    block.boards.select('demo', source: 'two');
    await tester.pump(const Duration(seconds: 1));
    final otherIds = block.commands(null).map((command) => command.id).toList();
    expect(otherIds.toSet(), hasLength(otherIds.length));
    expect(otherIds.where((id) => id.startsWith('planning.moveIssue/') && id.contains('/two/')), isNotEmpty);
  });

  // Harm: an order the planner took reads as failed, so the person starts the story's work a second time.
  test('an order through the block reads as started with each task the planner started', () async {
    final planned = PlannedWindow();
    addTearDown(planned.dispose);
    final source = MockPlanningSource();
    addTearDown(source.end);
    final block = _block(planned, FakePlanningClient([provider('laptop', source)]));
    addTearDown(block.dispose);
    await pumpEventQueue();
    final board = block.boards.sources.single;
    final story = board.stories.firstWhere((each) => each.issues.isNotEmpty && board.runs.workOf(each) == null);
    final working = board.states.firstWhere((state) => state.kind == 'WORKING');
    final work = planningStoryWork(board, story, working.name, press: board.runs.startHooks?.press);
    addTearDown(work.dispose);
    await work.load();
    work.chooseMode('AGENT');

    expect(await work.start(), isTrue, reason: 'the order reads as started once the planner took it');

    expect(work.tasks, isNotEmpty);
    expect(work.tasks.every((task) => task.started != null), isTrue, reason: 'each task the planner started');
  });

  // Harm: a pressed start is certified under the provider's label, which names no machine of the window, so the person's
  // key is refused and the planner waits for it for ever.
  for (final provided in ['laptop', 'planner on the path']) {
    test(
      'a start worked With you is certified on the machine that carries the project, for provider $provided',
      () async {
        final stock = FakeKeyStock();
        final planned = PlannedWindow()..certifying = stock.certify;
        addTearDown(planned.dispose);
        final source = AnsweringSource();
        addTearDown(source.end);
        final block = _block(planned, FakePlanningClient([provider(provided, source)]));
        addTearDown(block.dispose);
        await pumpEventQueue();
        final board = block.boards.sources.single;
        final story = board.stories.firstWhere((each) => each.issues.isNotEmpty && board.runs.workOf(each) == null);
        final working = board.states.firstWhere((state) => state.kind == 'WORKING');
        final work = planningStoryWork(board, story, working.name, press: board.runs.startHooks?.press);
        addTearDown(work.dispose);
        await work.load();
        work.chooseMode('AGENT');

        expect(await work.start(), isTrue, reason: 'the planner took the order');

        expect(source.label, 'mock', reason: 'the source\'s label is no machine of the window');
        expect(work.tasks, isNotEmpty);
        for (final task in work.tasks) {
          expect(
            stock.held(PlannedWindow.laptop, 'demo', 'planner/press/${task.order.offer}'),
            1,
            reason: 'one key certified on laptop for each start that waits for it',
          );
        }
        expect(board.actionProblem, isNull, reason: 'nothing was refused');
      },
    );
  }

  // Harm: the keys of a plan are certified on a machine the window does not know, so every plan waits for ever.
  for (final provided in ['laptop', 'planner on the path']) {
    test(
      'the keys of a plan taken are certified on the machine that carries the project, for provider $provided',
      () async {
        final stock = FakeKeyStock();
        final planned = PlannedWindow()..certifying = stock.certify;
        addTearDown(planned.dispose);
        final source = AnsweringSource();
        addTearDown(source.end);
        final block = _block(planned, FakePlanningClient([provider(provided, source)]));
        addTearDown(block.dispose);
        await pumpEventQueue();
        final board = block.boards.sources.single;
        final story = board.stories.firstWhere((each) => each.issues.isNotEmpty && board.runs.workOf(each) == null);
        final working = board.states.firstWhere((state) => state.kind == 'WORKING');
        final work = planningStoryWork(board, story, working.name, keys: block.keys);
        addTearDown(work.dispose);
        await work.load();
        work.chooseMode('UNATTENDED');
        work.setUntil(planEndWords(DateTime.now().add(const Duration(days: 1))));
        work.setTasks('2');

        expect(await work.start(), isTrue, reason: 'the planner took the order');
        block.keys.workSeen(source, 'demo', story.id, 'r9');
        block.keys.keysRead(source, 'demo', const PlanRunKeys(run: 'r9', keysWanted: 2, keysLeft: 0));
        await pumpEventQueue();

        expect(stock.held(PlannedWindow.laptop, 'demo', 'planner/r9'), 2, reason: 'certified on laptop for the plan');
        expect(block.keys.planOf(source, 'demo', 'r9')?.refusal, isNull, reason: 'the window was not refused');
      },
    );
  }

  // Harm: a discussion waiting for the person's key is certified on a machine the window does not know.
  test('a discussion that waits for a key is certified on the machine that carries the project', () async {
    final stock = FakeKeyStock();
    final planned = PlannedWindow()..certifying = stock.certify;
    addTearDown(planned.dispose);
    final source = _WaitingDiscussion();
    addTearDown(source.end);
    final block = _block(planned, FakePlanningClient([provider('planner on the path', source)]));
    addTearDown(block.dispose);
    await pumpEventQueue();
    final board = block.boards.sources.single;

    final started = await board.runs.discussIdea('An idea', press: board.runs.startHooks?.press);

    expect(started?.state, StartedTaskState.waiting, reason: 'the planner waits for the key');
    expect(stock.held(PlannedWindow.laptop, 'demo', 'planner/press/${started?.offer}'), 1, reason: 'on laptop');
    expect(board.actionProblem, isNull, reason: 'nothing was refused');
  });

  // Harm: the person presses Discuss an idea where no machine carries the project, and nothing happens, nothing is
  // said.
  test('a discussion for a project no machine carries is refused on the board', () async {
    final planned = PlannedWindow();
    addTearDown(planned.dispose);
    final source = MockPlanningSource();
    addTearDown(source.end);
    final block = _block(planned, FakePlanningClient([provider('planner on the path', source)]));
    addTearDown(block.dispose);
    await pumpEventQueue();
    planned.machines.value = const [];
    final board = block.boards.sources.single;

    final started = await board.runs.discussIdea('An idea', choose: board.runs.startHooks?.chooseDiscussion);

    expect(started, isNull, reason: 'nothing was ordered');
    expect(source.ideas, isEmpty, reason: 'the planner was asked nothing');
    expect(board.actionProblem, contains('no machine'), reason: 'the board says why');
  });

  // Harm: the form for a discussion names another machine than the one the discussion runs on, or loses the choice.
  testWidgets('the form for a discussion names the machine of the project and answers the person\'s choice', (
    tester,
  ) async {
    final planned = PlannedWindow()
      ..listing = (machine) async => const BlockAgents([BlockAgent('claude', choice: Text('claude'))]);
    addTearDown(planned.dispose);
    final source = MockPlanningSource();
    addTearDown(source.end);
    final block = _block(planned, FakePlanningClient([provider('planner on the path', source)]));
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, planned));
    await tester.pump(const Duration(seconds: 1));

    final chosen = block.boards.sources.single.runs.startHooks!.chooseDiscussion!(source, 'demo');
    await settle(tester);
    expect(find.textContaining('On laptop'), findsOneWidget, reason: 'the machine that carries the project');
    expect(find.textContaining('Discuss an idea in demo'), findsOneWidget, reason: 'the project');
    await tester.tap(find.byKey(const Key('discussion-start')));
    await settle(tester);

    expect(await chosen, (agent: 'claude', model: null), reason: 'the first agent, and the work rule\'s model');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  group('the machine a planned task runs on', () {
    BlockMachine machine(
      String name, {
      String kind = 'local',
      bool current = false,
      bool watched = true,
      List<String> projects = const ['demo'],
    }) => BlockMachine(
      id: name,
      name: name,
      kind: kind,
      isThisComputer: false,
      current: current,
      watched: watched,
      reached: watched,
      reach: '',
      projects: [for (final project in projects) BlockProject(project)],
    );
    bool carries(BlockMachine each) => (each.projects ?? const []).any((project) => project.name == 'demo');

    // Harm: a task opens on a machine that does not carry its project, or on a far one where the shown one has it.
    test('it is the host that carries the project, else the shown machine that does, else another that does', () {
      final shown = machine('shown', current: true);
      final other = machine('other');
      final host = machine('host', kind: 'host');
      expect(plannedTaskMachine([shown, other, host], carries)?.name, 'host', reason: 'a host that carries it first');
      expect(plannedTaskMachine([other, shown], carries)?.name, 'shown', reason: 'the shown machine before another');
      expect(plannedTaskMachine([machine('other')], carries)?.name, 'other', reason: 'the only one that carries it');
    });

    // Harm: the shown machine is passed over, or a machine nobody watches is taken, where none carries the project.
    test('it falls back to the shown machine where none carries the project, and to none where it is not watched', () {
      final shown = machine('shown', current: true, projects: const ['else']);
      final other = machine('other', projects: const ['else']);
      expect(plannedTaskMachine([other, shown], carries)?.name, 'shown', reason: 'the shown machine, watched');
      expect(
        plannedTaskMachine([machine('shown', current: true, watched: false, projects: const []), other], carries),
        isNull,
        reason: 'the shown machine is not watched and no machine carries the project',
      );
    });
  });

  // Harm: the person is told a task can be opened that the window cannot open, or another machine's task is opened.
  test('a task is opened on the machine that carries the project, and not where the window does not list it', () async {
    final planned = PlannedWindow();
    addTearDown(planned.dispose);
    final reporting = FakePlanningSource(_figures(review: 0));
    final block = _block(planned, FakePlanningClient([provider('planner', reporting)]));
    addTearDown(block.dispose);
    final board = block.boards.sources.single;
    expect(block.work.unavailable(board, 'porelo-demo-1'), contains('does not know task porelo-demo-1 on laptop'));

    planned.list({'project': 'demo', 'name': 'porelo-demo-1', 'task': 'porelo', 'running': true});
    expect(block.work.unavailable(board, 'porelo-demo-1'), isNull);
    block.work.open(board, 'porelo-demo-1');
    expect(
      planned.openedTasks.single,
      BlockTask(machine: PlannedWindow.laptop, project: 'demo', name: 'porelo-demo-1'),
    );
    planned.notOpen[planned.openedTasks.single] = 'It is being removed.';
    expect(block.work.unavailable(board, 'porelo-demo-1'), 'It is being removed.');
  });

  // Harm: a start on a machine that does not carry the project, or with another machine's agents.
  test('the agents are those of the machine that carries the project, its host first', () async {
    host.machines.value = [
      _machine('shown', current: true),
      _machine('laptop', projects: const [BlockProject('demo')]),
      _machine('server', kind: 'host', projects: const [BlockProject('demo')]),
      _machine('asleep', kind: 'host', watched: false, projects: const [BlockProject('demo')]),
    ];
    final asked = <String>[];
    host.listing = (machine) async {
      asked.add(machine);
      return const BlockAgents([]);
    };
    final client = MockPlanningClient.of(source, name: 'planner');
    await _agentsOf(host, client, () => 'demo').on(source);
    expect(asked, ['server']);

    host.machines.value = [_machine('shown', current: true), _machine('planner', watched: false)];
    await _agentsOf(host, client, () => null).on(source);
    expect(asked.last, 'planner', reason: 'a provider named as a machine stands for it');

    // Harm: with no project chosen, the agents of a machine that plans nothing of this planner are offered.
    host.machines.value = [
      _machine('shown', current: true),
      _machine('laptop', projects: [BlockProject(client.providers.single.projects.first)]),
    ];
    final unnamed = MockPlanningClient.of(source, name: 'planner on the path');
    await _agentsOf(host, unnamed, () => null).on(source);
    expect(asked.last, 'laptop', reason: 'it carries a project the provider lists');
  });

  test('a window that lists no agents is said as not offering them, its refusal with its name', () async {
    host.machines.value = [_machine('mock')];
    final agents = _agentsOf(host, MockPlanningClient.of(source), () => 'demo');
    await expectLater(agents.on(source), throwsA(isA<PlanningUnsupported>()));
    host.listing = (_) => throw const BlockRefusal('Gone', 'It is gone.', parameters: {'why': 'x'});
    await expectLater(
      agents.on(source),
      throwsA(
        isA<PlanningRefusal>().having((refusal) => (refusal.name, refusal.parameters['why']), 'it', ('Gone', 'x')),
      ),
    );
    await expectLater(agents.on(MockPlanningSource('other')), throwsStateError);
  });

  // Harm: a start that fails with no word of why, where the window cannot tell which project a planner starts on.
  test('agents asked where no project is known are refused naming that the project is not known', () async {
    host.machines.value = [_machine('shown', current: true)];
    final client = MockPlanningClient.of(source, name: 'planner on the path');
    final listing = MockPlanningClient.of(source, name: 'planner on the path', projects: const []);
    await expectLater(
      _agentsOf(host, listing, () => null).on(source),
      throwsA(isA<StateError>().having((error) => error.message, 'message', contains('does not know which project'))),
    );
    host.machines.value = const [];
    await expectLater(
      _agentsOf(host, client, () => 'demo').on(source),
      throwsA(isA<StateError>().having((error) => error.message, 'message', contains('no longer knows the machine'))),
    );
  });

  // Harm: a card on this computer opens a place of no machine, so the window selects no row under this computer.
  test('a place this computer\'s planning goes to names this computer, as listed when it goes', () {
    final window = boardWindow(host, planner: 'planner');
    host.machines.value = [_machine('away', current: true), _machine('here', here: true)];

    window.go(const BoardPlace(project: 'checkout', story: 'ST291'));

    expect(host.place?.machine, 'here');
    expect(placeOf(host.place?.place).story, 'ST291');
  });

  // Harm: the person's token or vault offered to a planner that is not this computer's.
  test('a token and an unlock are asked only for this computer\'s planner and an https origin alone', () async {
    final handed = <(String, String)>[];
    final unlocked = <String>[];
    host
      ..machines.value = [_machine('away', current: true), _machine('here', here: true)]
      ..handingOn = (machine, origin) async {
        handed.add((machine, origin));
        return true;
      }
      ..unlocking = (machine) async {
        unlocked.add(machine);
        return true;
      };
    final window = boardWindow(host, planner: 'planner');

    expect(await window.handOnForgeToken(provider: 'other', address: 'https://forge.example'), isFalse);
    expect(await window.unlockVault(provider: 'other'), isFalse);
    for (final address in [
      'http://forge.example',
      'https://u@forge.example',
      'https://forge.example:443',
      'https://forge.example/x',
      'https://forge.example?x',
      'https://',
    ]) {
      expect(
        await window.handOnForgeToken(provider: 'planner', address: address),
        isFalse,
        reason: address,
      );
    }
    expect([...handed, ...unlocked], isEmpty);

    expect(await window.handOnForgeToken(provider: 'planner', address: 'https://forge.example/'), isTrue);
    expect(await window.unlockVault(provider: 'planner'), isTrue);
    expect((handed.single, unlocked.single), (('here', 'https://forge.example'), 'here'));

    final waits = Completer<bool>();
    var asked = 0;
    host.unlocking = (_) {
      asked++;
      return waits.future;
    };
    final first = window.unlockVault(provider: 'planner');
    final second = window.unlockVault(provider: 'planner');
    expect(await window.unlockVault(provider: 'other'), isFalse);
    waits.complete(false);
    expect((await first, await second, asked), (false, false, 1));

    host.handingOn = (_, _) => throw const BlockRefusal('Refused', 'secret words');
    expect(await window.handOnForgeToken(provider: 'planner', address: 'https://forge.example'), isFalse);
    expect(host.logged.map((entry) => entry.$2).join(), isNot(contains('secret words')));
  });

  // Harm: a start the window's wizard never confirmed.
  testWidgets('the wizard is the window\'s, and its start is asked only through it', (tester) async {
    await tester.pumpWidget(const MaterialApp(home: SizedBox()));
    var ran = 0;
    Future<bool> show({String? problem}) => BlockPlanningWizards(host).show(
      tester.element(find.byType(SizedBox)),
      title: 'Start work',
      steps: [
        BlockWizardStep(title: 'One', panel: (_) => const SizedBox(), check: () => problem, summary: () => const []),
      ],
      changes: host,
      startLabel: () => 'Start',
      start: () async => ++ran > 0,
      canCancel: () => true,
    );
    expect(await show(problem: 'Choose one.'), isFalse);
    expect(ran, 0);
    expect(await show(), isTrue);
    expect(ran, 1);
    expect(host.wizards, ['Start work', 'Start work']);
  });

  // Harm: an unsaved move lost by leaving unasked.
  testWidgets('leaving is asked while a move is unsaved, and not otherwise', (tester) async {
    final held = _HeldSource(smallBoard());
    final block = _block(host, FakePlanningClient([provider('local', held)]));
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, host));
    await tester.pump(const Duration(seconds: 1));
    final context = tester.element(find.byType(Scaffold));
    expect(block.asksToLeave, isFalse);
    expect(await block.mayLeave(context), isTrue);

    final moving = block.boards.selected!.move('S1', 'Finished');
    await tester.pump();
    expect(block.asksToLeave, isTrue);
    final leaving = block.mayLeave(context);
    await tester.pump(const Duration(seconds: 1));
    expect(find.byKey(const Key('planning-leave')), findsNothing, reason: 'a save is out: it is waited for');
    await tester.tap(find.byKey(const Key('planning-stay')));
    await tester.pump(const Duration(seconds: 1));
    expect(await leaving, isFalse);
    held.gate.complete();
    await moving;
    await tester.pump();
    expect(block.asksToLeave, isFalse);
  });

  // Harm: stories are missing from the board the row opens, hidden by a filter the person did not choose.
  testWidgets('the Board row opens every story, whether or not one waits for a review', (tester) async {
    for (final waiting in [1, 0]) {
      final source = FakePlanningSource(_figures(review: waiting));
      final block = _block(host, FakePlanningClient([provider('local', source)]));
      addTearDown(block.dispose);
      await tester.pump();
      await tester.pump(const Duration(seconds: 1));
      final place = placeOf(block.entries('here').value.first.place) as BoardPlace;
      expect(place.filter, isNull, reason: '$waiting waiting for a review');
    }
  });

  // Harm: the window's closing is asked as a move to another page.
  testWidgets('closing the window is passed on as quitting, and leaving to another page is not', (tester) async {
    final source = _HeldSource(smallBoard());
    final block = _block(host, FakePlanningClient([provider('local', source)]));
    addTearDown(block.dispose);
    await tester.pumpWidget(_Window(block, host));
    await tester.pump(const Duration(seconds: 1));
    final context = tester.element(find.byType(Scaffold));
    unawaited(block.boards.selected!.move('S1', 'Finished'));
    await tester.pump();
    expect(block.asksToLeave, isTrue, reason: 'the move is being sent');

    final closing = block.mayLeave(context, closing: true);
    await tester.pump(const Duration(seconds: 1));
    expect(find.text('Wait for the planner’s answer before leaving.'), findsOneWidget);
    source.gate.complete();
    await tester.pump(const Duration(seconds: 1));
    expect(block.asksToLeave, isFalse, reason: 'the planner took the move into its queue');
    expect(find.text('Close'), findsOneWidget, reason: 'closing the window is told as quitting');
    await tester.tap(find.byKey(const Key('planning-leave')));
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));
    expect(find.text('Close'), findsNothing);
    expect(await closing, isTrue, reason: 'the window closes once the planner answered');

    final leaving = block.mayLeave(context);
    await tester.pump(const Duration(seconds: 1));
    expect(find.byType(AlertDialog), findsNothing, reason: 'nothing is asked while nothing waits');
    expect(await leaving, isTrue);
    await tester.pumpWidget(const SizedBox());
    block.dispose();
    await tester.pump(const Duration(minutes: 5));
  });
}

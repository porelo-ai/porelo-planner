import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show StoryReply;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/story_work_support.dart';
import 'support/whole_answers.dart';

class _SilentPlanning extends MockPlanningSource {
  final waiting = StreamController<BoardSnapshot>();
  @override
  Stream<BoardSnapshot> watchStories(String project) => waiting.stream;
}

/// A planning whose watch tells its first read through [load], as the planner's event stream does.
class _ReadingPlanning extends _SilentPlanning {
  final load = ValueNotifier<PlanningLoad?>(null);
  @override
  Stream<BoardSnapshot> watchStories(String project) =>
      PlanningWatch(waiting.stream, ValueNotifier(false), loading: load);
}

/// A planning whose Reload is answered when the test lets it, and whose watch tells the read behind it through [load].
class _HeldReload extends MockPlanningSource {
  final read = Completer<void>();
  final load = ValueNotifier<PlanningLoad?>(null);
  final failed = ValueNotifier<PlanningRefusal?>(null);
  @override
  Future<String?> refreshProject(String project) async {
    await read.future;
    return super.refreshProject(project);
  }

  @override
  Stream<BoardSnapshot> watchStories(String project) => PlanningWatch(
    super.watchStories(project),
    ValueNotifier(false),
    loading: load,
    tellsReads: true,
    readFailed: failed,
  );
}

/// A planning whose Reload is refused with [refusal], and whose watch tells reads through [load].
class _RefusedReload extends MockPlanningSource {
  _RefusedReload(this.refusal);
  final PlanningRefusal refusal;
  final load = ValueNotifier<PlanningLoad?>(null);
  @override
  Future<String> refreshProject(String project) async => throw refusal;

  @override
  Stream<BoardSnapshot> watchStories(String project) =>
      PlanningWatch(super.watchStories(project), ValueNotifier(false), loading: load, tellsReads: true);
}

/// A planning whose watch tells reads and is opened anew on each call, and whose story read the test can hold, as a
/// planner's stays held behind its first whole read.
class _ReadingFirst extends MockPlanningSource {
  final load = ValueNotifier<PlanningLoad?>(null);
  final watches = <StreamController<BoardSnapshot>>[];

  /// The whole board of [project] as the planner's stream sends it.
  Future<BoardSnapshot> whole(String project) async => boardRead(planningSummary(board(project)));

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    final watch = StreamController<BoardSnapshot>();
    watches.add(watch);
    return PlanningWatch(watch.stream, ValueNotifier(false), loading: load, tellsReads: true);
  }
}

/// A planning whose Reload is answered when the test completes [answer], and whose watch tells reads through [load].
class _LateReload extends MockPlanningSource {
  final answer = Completer<String?>();
  final load = ValueNotifier<PlanningLoad?>(null);
  @override
  Future<String?> refreshProject(String project) => answer.future;

  @override
  Stream<BoardSnapshot> watchStories(String project) =>
      PlanningWatch(super.watchStories(project), ValueNotifier(false), loading: load, tellsReads: true);
}

/// A window that can offer forge access without opening a credential prompt.
class _ForgeWindow extends TestHost implements PlanningForgeAccess {
  @override
  Future<bool> handOnForgeToken({required String provider, required String address}) async => false;
}

void main() {
  // Harm: an old read hides a refusal, or renewed access still looks refused during the next long read.
  testWidgets('only a new read replaces a kept read refusal and its forge access offer', (tester) async {
    final backend = _ReadingFirst();
    final client = MockPlanningClient.of(backend);
    final plans = MachinePlans(client);
    final host = _ForgeWindow();
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      host.dispose();
      for (final watch in backend.watches) {
        await watch.close();
      }
      backend.load.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: planningView(plans: plans, host: host),
        ),
      ),
    );
    await settle(tester);
    final board = plans.boards.sources.single;
    final since = DateTime.fromMillisecondsSinceEpoch(1000, isUtc: true);
    final oldRead = PlanningLoad(since: since, place: 'GitHub', read: 1, total: 4);
    const missing = PlanningRefusal('NoForgeAccess', {'address': 'https://github.com'}, 'Forge access refused.');
    const offer = Key('forge-access-offer');
    backend.load.value = oldRead;
    backend.load.value = null;
    backend.watches.single.addError(missing);
    await tester.pump();
    expect(board.refusal, same(missing), reason: 'the refused read is kept');
    expect(board.problem, isNotNull, reason: 'the refusal is shown');
    expect(find.byKey(offer), findsOneWidget, reason: 'forge access can be handed on');

    await board.readAgain();
    expect(backend.watches, hasLength(2), reason: 'a read after refusal opens the stream again');
    expect(board.refusal, same(missing), reason: 'reopening alone does not begin a new read');
    backend.load.value = oldRead;
    await tester.pump();
    expect(board.refusal, same(missing), reason: 'replayed progress of the refused read cannot clear it');
    expect(find.byKey(offer), findsOneWidget, reason: 'old progress cannot withdraw the offer');

    backend.load.value = PlanningLoad(since: since.add(const Duration(seconds: 1)), place: 'GitHub', read: 2, total: 4);
    await tester.pump();
    expect(board.refusal, isNull, reason: 'a new read replaces the old read refusal');
    expect(board.problem, isNull, reason: 'no old failure beside the read');
    expect(find.byKey(offer), findsNothing, reason: 'the offer goes with the refusal');
    expect(find.byKey(const Key('planning-load-bar')), findsOneWidget, reason: 'the new read shows progress');
    expect(tester.widget<LinearProgressIndicator>(find.byKey(const Key('planning-load-bar'))).value, 0.5);

    backend.load.value = null;
    backend.watches.last.addError(missing);
    await tester.pump();
    expect(board.refusal, same(missing), reason: 'the new read was refused too');
    expect(board.problem, isNotNull, reason: 'the new refusal is shown');
    expect(find.byKey(offer), findsOneWidget, reason: 'access is offered again');
  });

  // Harm: progress hides an action that was refused, so the person believes their change was saved.
  test('a new read preserves an action refusal', () async {
    final backend = _ReadingFirst();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    addTearDown(() async {
      board.dispose();
      for (final watch in backend.watches) {
        await watch.close();
      }
      backend.load.dispose();
      await backend.end();
    });
    const missing = PlanningRefusal('NoForgeAccess', {'address': 'https://github.com'}, 'The change was refused.');
    board.reportActionProblem(missing);
    final words = board.actionProblem;

    backend.load.value = PlanningLoad(since: DateTime.fromMillisecondsSinceEpoch(2000, isUtc: true));

    expect(board.refusal, same(missing), reason: 'a board read cannot undo a refused action');
    expect(board.actionProblem, words, reason: 'the action failure stays visible');
  });

  // Harm: a busy planner leaves an empty story page even though its board already contains the story and issues.
  testWidgets('a story shows its board row until its latest details arrive during a save', (tester) async {
    tester.view
      ..physicalSize = const Size(1280, 2000)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final backend = MockPlanningSource();
    final client = MockPlanningClient.of(backend, projects: ['demo']);
    final plans = MachinePlans(client);
    final host = TestHost();
    final pending = Completer<StoryReply>();
    final saved = Completer<void>();
    addTearDown(() async {
      if (!saved.isCompleted) saved.complete();
      plans.dispose();
      client.dispose();
      host.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: planningView(plans: plans, host: host),
        ),
      ),
    );
    await settle(tester);
    final board = plans.boards.selected!;
    final row = board.stories.firstWhere((story) => story.issues.isNotEmpty);
    final moved = row.issues.first.id;
    backend.readStory = (_, _) => pending.future;
    host.go(BoardPlace(project: board.project, source: plans.boards.sourceOf(board), story: row.id));
    await settle(tester);

    final page = find.byType(BoardStoryView);
    expect(
      find.descendant(of: page, matching: find.text(row.title)),
      findsOneWidget,
      reason: 'the story title is readable before the planner answers',
    );
    expect(
      find.descendant(of: page, matching: find.text(row.state)),
      findsWidgets,
      reason: 'the story state is already known from the board',
    );
    for (final issue in row.issues) {
      expect(
        find.byKey(Key('planning-issue ${issue.id}')),
        findsOneWidget,
        reason: 'every issue in the board row is readable while details wait',
      );
    }
    final stateMenu = tester.widget<InkWell>(find.byKey(Key('planning-move $moved')));
    expect(stateMenu.onTap, isNull, reason: 'a board row alone cannot authorize a detail-page issue move');

    backend.moveHeld = saved;
    final saving = board.moveIssue(moved, 'Review');
    await settle(tester);
    expect(board.pending, isNotEmpty, reason: 'the window still has a save in progress');
    expect(
      find.text('A change from this window is still being saved.'),
      findsOneWidget,
      reason: 'the story explains why the local change is still pending',
    );
    expect(
      find.descendant(of: page, matching: find.text(row.title)),
      findsOneWidget,
      reason: 'starting a save must not erase the readable fallback',
    );

    pending.complete(
      StoryReply.fromJson(
        wholeStoryReply({
          'story': {...mockPlanningStory(backend.boards['demo']!, row.id)!, 'title': 'Latest standalone title'},
        }),
      ),
    );
    await settle(tester);
    expect(
      find.descendant(of: page, matching: find.text('Latest standalone title')),
      findsOneWidget,
      reason: 'the standalone read replaces the board row when it arrives',
    );
    expect(
      find.descendant(of: page, matching: find.text(row.title)),
      findsNothing,
      reason: 'the fallback cannot mask newer details',
    );
    saved.complete();
    await tester.runAsync(() => saving);
    await settle(tester);
  });

  // Harm: a silent watch leaves an endless animation, preventing a waiting page or its test from settling.
  testWidgets('a planning page waiting for its first answer has no endless animation', (tester) async {
    final backend = _SilentPlanning();
    final client = MockPlanningClient.of(backend, projects: ['checkout']);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await backend.waiting.close();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(plans: plans)),
      ),
    );
    await settle(tester);
    final waiting = tester.widget<Text>(find.byKey(const Key('planning-waiting'))).data!.toLowerCase();
    expect(waiting, contains('planner'));
    expect(waiting, isNot(contains('machine')));
    expect(find.byType(LinearProgressIndicator), findsNothing);
    expect(find.byType(CircularProgressIndicator), findsNothing);
    expect(tester.binding.transientCallbackCount, 0);
  });

  // Harm: a long first read looks like an odd message or a hang, with nothing to tell how far it is.
  testWidgets('a first read the planner tells is a bar with its share done and one plain sentence', (tester) async {
    final backend = _ReadingPlanning();
    final client = MockPlanningClient.of(backend, projects: ['checkout']);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await backend.waiting.close();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(plans: plans)),
      ),
    );
    await settle(tester);
    final since = DateTime.utc(2026, 11, 21, 15);

    backend.load.value = PlanningLoad(since: since, place: 'GitHub', lastRead: 'porelo-project#200');
    await tester.pump();
    expect(tester.widget<Text>(find.byKey(const Key('planning-waiting'))).data, 'Loading the planning from GitHub…');
    expect(
      tester.widget<LinearProgressIndicator>(find.byKey(const Key('planning-load-bar'))).value,
      isNull,
      reason: 'a bar that moves until the planner knows how many entries there are',
    );

    backend.load.value = PlanningLoad(
      since: since,
      place: 'GitHub',
      read: 600,
      total: 1384,
      lastRead: 'porelo-project#200',
    );
    await tester.pump();
    final words = tester.widget<Text>(find.byKey(const Key('planning-waiting'))).data!;
    expect(words, 'Loading the planning from GitHub: 600 of 1,384 entries');
    expect(words, isNot(contains('#')), reason: 'no internal reference');
    expect(
      tester.widget<LinearProgressIndicator>(find.byKey(const Key('planning-load-bar'))).value,
      closeTo(600 / 1384, 1e-9),
    );
    expect(find.byKey(const Key('planning-loading')), findsNothing, reason: 'the bar takes the still mark\'s place');
  });

  // Harm: a Reload's long read only greys its button, so the page looks stuck, or it holds the person's changes.
  testWidgets('a Reload shows the read over the board, and its button comes back when the read ends', (tester) async {
    final backend = _HeldReload();
    final client = MockPlanningClient.of(backend, projects: ['checkout']);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(plans: plans)),
      ),
    );
    await settle(tester);
    expect(find.byKey(const Key('planning-load-bar')), findsNothing);

    await tester.tap(find.byKey(const Key('planning-reload')));
    await tester.pump();
    expect(find.byKey(const Key('planning-load-bar')), findsNothing, reason: 'a read of a moment shows nothing');
    await tester.pump(const Duration(seconds: 1));

    expect(find.byKey(const Key('planning-load-bar')), findsOneWidget, reason: 'a longer read shows over the board');
    expect(tester.widget<Text>(find.byKey(const Key('planning-waiting'))).data, 'Loading the planning…');
    final board = plans.boards.sources.single;
    expect(board.fetching, isTrue);
    expect(board.saving, isFalse, reason: 'a change made during the read is saved at once');
    expect(tester.widget<IconButton>(find.byKey(const Key('planning-reload'))).onPressed, isNull);

    // The planner answers at once and reads behind its answer, telling the read on the watch a moment later.
    backend.read.complete();
    await tester.pump();
    await tester.pump();
    expect(find.byKey(const Key('planning-load-bar')), findsOneWidget, reason: 'the bar stands until the watch tells');

    backend.load.value = PlanningLoad(since: DateTime.utc(2026, 11, 21, 15), place: 'GitHub', read: 300, total: 1384);
    await tester.pump();
    expect(board.fetching, isFalse, reason: 'the watch tells the read from here');
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-waiting'))).data,
      'Loading the planning from GitHub: 300 of 1,384 entries',
    );
    expect(tester.widget<IconButton>(find.byKey(const Key('planning-reload'))).onPressed, isNull);

    // The read changed nothing: the planner says it is done, without a board.
    backend.load.value = null;
    await settle(tester);

    expect(find.byKey(const Key('planning-load-bar')), findsNothing);
    expect(tester.widget<IconButton>(find.byKey(const Key('planning-reload'))).onPressed, isNotNull);
  });

  // Harm: a planner that tells nothing behind its answer leaves the bar running for good.
  testWidgets('a Reload whose read the watch never tells ends its bar after a while', (tester) async {
    final backend = _HeldReload();
    final client = MockPlanningClient.of(backend, projects: ['checkout']);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(plans: plans)),
      ),
    );
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-reload')));
    backend.read.complete();
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));
    expect(find.byKey(const Key('planning-load-bar')), findsOneWidget);

    await tester.pump(ProjectBoard.fetchTold);
    await settle(tester);

    expect(find.byKey(const Key('planning-load-bar')), findsNothing);
    expect(tester.widget<IconButton>(find.byKey(const Key('planning-reload'))).onPressed, isNotNull);
  });

  // Harm: a background read that failed is not said, so the person trusts a board the planner could not refresh.
  testWidgets('a read that failed over a shown board is said above it, and the board stays', (tester) async {
    final backend = _HeldReload();
    final client = MockPlanningClient.of(backend, projects: ['checkout']);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(plans: plans)),
      ),
    );
    await settle(tester);

    backend.failed.value = const PlanningRefusal('Unreachable', {}, 'GitHub answered 502.');
    await settle(tester);

    final words = tester.widget<Text>(find.byKey(const Key('planning-read-error'))).data!;
    expect(words, contains('could not read the board again'));
    expect(words, contains('GitHub answered 502.'));
    expect(find.byKey(const Key('planning-reload')), findsOneWidget, reason: 'the board stands, with its Reload');

    backend.failed.value = null;
    await settle(tester);
    expect(find.byKey(const Key('planning-read-error')), findsNothing);
  });

  // Harm: a Reload that timed out while its read goes on stays as a failure beside that read's progress, and the
  // person takes a board that is loading for one that cannot be read.
  for (final name in ['TimedOut', 'NoForgeAccess']) {
    testWidgets('a $name Reload is taken back at the read\'s next progress', (tester) async {
      final backend = _RefusedReload(PlanningRefusal(name, const {}, 'the planner did not answer within 30 s'));
      final client = MockPlanningClient.of(backend, projects: ['checkout']);
      final plans = MachinePlans(client);
      addTearDown(() async {
        plans.dispose();
        client.dispose();
        await backend.end();
      });
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(body: planningView(plans: plans)),
        ),
      );
      await settle(tester);
      final board = plans.boards.sources.single;
      await tester.tap(find.byKey(const Key('planning-reload')));
      await settle(tester);
      expect(board.refusal?.name, name, reason: 'the Reload\'s refusal is said first');
      expect(board.moveProblem, isNotNull);

      backend.load.value = PlanningLoad(since: DateTime.utc(2026, 11, 23, 5), place: 'GitHub', read: 750, total: 1548);
      await tester.pump();

      expect(board.refusal, isNull, reason: 'a read that progresses proves the planner answers and reads GitHub');
      expect(board.moveProblem, isNull, reason: 'no failure line beside the progress');
    });
  }

  // Harm: a refusal the progress of a read does not undo, such as a project the planner no longer names, is hidden.
  testWidgets('a Reload refused for another cause stays through the read\'s progress', (tester) async {
    final backend = _RefusedReload(const PlanningRefusal('NoSuchProject', {}, 'No project checkout.'));
    final client = MockPlanningClient.of(backend, projects: ['checkout']);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(plans: plans)),
      ),
    );
    await settle(tester);
    final board = plans.boards.sources.single;
    await tester.tap(find.byKey(const Key('planning-reload')));
    await settle(tester);

    backend.load.value = PlanningLoad(since: DateTime.utc(2026, 11, 23, 5), place: 'GitHub', read: 750, total: 1548);
    await tester.pump();

    expect(board.refusal?.name, 'NoSuchProject');
    expect(board.moveProblem, isNotNull);
  });

  // Harm: a Reload pressed while the planner still reads a large project's first board fails as "the planner did
  // not answer", though the read goes on and its board would come over the watch.
  testWidgets('a Reload before the first board opens the watch anew and shows the board it brings', (tester) async {
    final backend = _ReadingFirst();
    final client = MockPlanningClient.of(backend, projects: ['demo']);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(plans: plans)),
      ),
    );
    await tester.pump();
    final board = plans.boards.sources.single;
    backend.watches.single.addError(const PlanningRefusal('TimedOut', {}, 'the planner sent no board within 30 s'));
    await tester.pump();
    expect(board.snapshot, isNull, reason: 'no board yet');

    unawaited(board.reload(fetch: true));
    await tester.pump();
    expect(backend.watches, hasLength(2), reason: 'the watch opened anew');
    backend.watches.last.add(await backend.whole('demo'));
    await tester.pump();
    await tester.pump(const Duration(seconds: 31));

    expect(board.snapshot, isNotNull, reason: 'the board the watch brought');
    expect(board.problem, isNull, reason: 'no failure shown for a read that went on');
    expect(board.moveProblem, isNull, reason: 'no failure shown for a read that went on');
  });

  // Harm: a Reload on a planner that reads behind its answer waits for a second read of the board it held, and shows
  // "the planner did not answer" when that read is held behind the whole read.
  testWidgets('a Reload after the first board leaves the board to the watch and reads it no second time', (
    tester,
  ) async {
    final backend = _ReadingFirst();
    final client = MockPlanningClient.of(backend, projects: ['demo']);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(plans: plans)),
      ),
    );
    await tester.pump();
    backend.watches.single.add(await backend.whole('demo'));
    await settle(tester);
    final board = plans.boards.sources.single;
    expect(board.snapshot, isNotNull, reason: 'the first board');
    final opened = backend.watches.length;
    final refreshed = backend.refreshes.length;

    unawaited(board.reload(fetch: true));
    await tester.pump();
    await tester.pump(const Duration(seconds: 31));

    expect(backend.refreshes.length, refreshed + 1, reason: 'the planner asked to read the board anew');
    expect(backend.watches, hasLength(opened), reason: 'no second read of the board held before the read');
    expect(board.moveProblem, isNull, reason: 'no failure shown for a read that goes on');
  });

  // Harm: a Reload whose fetch only timed out keeps saying "the planner did not answer" beside the read it began,
  // which goes on and brings the board.
  testWidgets('a Reload that timed out is taken back by its own read\'s progress, an action refusal held or not', (
    tester,
  ) async {
    final backend = _LateReload();
    final client = MockPlanningClient.of(backend, projects: ['checkout']);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      backend.load.dispose();
      await backend.end();
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: planningView(plans: plans)),
      ),
    );
    await settle(tester);
    final board = plans.boards.sources.single;
    final since = DateTime.utc(2026, 11, 23, 5);
    unawaited(board.reloadPlanning());
    await tester.pump();
    backend.load.value = PlanningLoad(since: since, place: 'GitHub', read: 10, total: 1548);
    await tester.pump();
    backend.answer.completeError(const PlanningRefusal('TimedOut', {}, 'the planner did not answer within 30 s'));
    await tester.pump();
    expect(board.refusal?.name, 'TimedOut', reason: 'the Reload\'s refusal is said first');
    expect(board.moveProblem, isNotNull);
    const refused = PlanningRefusal('Conflict', {}, 'The change was refused.');
    board.reportActionProblem(refused);

    backend.load.value = PlanningLoad(since: since, place: 'GitHub', read: 750, total: 1548);
    await tester.pump();

    expect(board.moveProblem, isNull, reason: 'the read the Reload began goes on, so it did answer');
    expect(board.refusal, same(refused), reason: 'the refused action stays');
    expect(board.actionProblem, isNotNull, reason: 'the refused action is still said');
  });

  // Harm: a retry shows the old read's failure beside the new read's progress, as if the new read failed too.
  test('a retry clears the shown failure of a refusal that progress does not disprove', () async {
    final backend = _ReadingFirst();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    addTearDown(() async {
      board.dispose();
      for (final watch in backend.watches) {
        await watch.close();
      }
      backend.load.dispose();
      await backend.end();
    });
    final since = DateTime.utc(2026, 11, 23, 5);
    backend.load.value = PlanningLoad(since: since, place: 'GitHub', read: 1, total: 4);
    await pumpEventQueue();
    backend.watches.single.addError(const PlanningRefusal('Forbidden', {}, 'Access refused.'));
    await pumpEventQueue();
    expect(board.problem, isNotNull, reason: 'the refusal is shown');

    await board.retry();
    backend.load.value = PlanningLoad(since: since.add(const Duration(seconds: 1)), place: 'GitHub', read: 1, total: 4);
    await pumpEventQueue();

    expect(board.problem, isNull, reason: 'the retry took the old failure away');
  });

  // Harm: a read that began after the refusal was kept, told with the same start as the refused read, stays refused.
  test('a read that began no earlier than the refusal replaces it, at the refused read\'s start too', () async {
    final backend = _ReadingFirst();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    addTearDown(() async {
      board.dispose();
      for (final watch in backend.watches) {
        await watch.close();
      }
      backend.load.dispose();
      await backend.end();
    });
    // A start the window's clock has not reached when it keeps the refusal: no read refused before it began there.
    final since = DateTime.now().toUtc().add(const Duration(hours: 1));
    backend.load.value = PlanningLoad(since: since, place: 'GitHub', read: 3, total: 4);
    await pumpEventQueue();
    backend.load.value = null;
    backend.watches.single.addError(const PlanningRefusal('NoForgeAccess', {}, 'Forge access refused.'));
    await pumpEventQueue();
    expect(board.refusal?.name, 'NoForgeAccess');

    await board.retry();
    backend.load.value = PlanningLoad(since: since, place: 'GitHub', read: 1, total: 4);
    await pumpEventQueue();

    expect(board.refusal, isNull, reason: 'a load that follows the refusal in time is a new read');
  });
}

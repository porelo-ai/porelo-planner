import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show IssueReply, WorkRules;
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';
import 'support/whole_answers.dart';

import 'package:porelo_planning/src/plans.dart';

class _Changes extends ChangeNotifier {
  bool get listening => hasListeners;
  void changed() => notifyListeners();
}

class _Source extends FakePlanningSource implements PlanningReconnect {
  _Source() : super(smallBoard());

  final changes = _Changes();
  final watches = <String, StreamController<BoardSnapshot>>{};
  final opened = <StreamController<BoardSnapshot>>[];
  final reconnecting = <String>{};
  final issueReads = <(String, String)>[];
  List<String> subIssues = ['I1.1', 'I1.2'];
  String? whatMustBeTrue;

  void reconnect(String project, bool value) {
    value ? reconnecting.add(project) : reconnecting.remove(project);
    changes.changed();
  }

  void send(String project) => watches[project]!.add(versioned(board));

  /// Shows a change on every watch that is listened to, as the planner shows a save.
  @override
  void replace(Map<String, dynamic> next) {
    super.replace(next);
    for (final watch in watches.values) {
      if (watch.hasListener && !watch.isClosed) watch.add(versioned(next));
    }
  }

  @override
  bool isReconnecting(String project) => reconnecting.contains(project);

  @override
  void addListener(VoidCallback listener) => changes.addListener(listener);

  @override
  void removeListener(VoidCallback listener) => changes.removeListener(listener);

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    final watch = StreamController<BoardSnapshot>();
    watches[project] = watch;
    opened.add(watch);
    return watch.stream;
  }

  @override
  Future<IssueReply> getIssue(String project, String issue) async {
    issueReads.add((project, issue));
    return IssueReply.fromJson(
      wholeIssueReply({
        'revision': 'r1',
        'issue': {
          'id': issue,
          'title': 'An issue',
          'state': 'Backlog',
          'repository': 'repo',
          'blockedBy': <String>[],
          'text': 'The issue text',
          'subIssues': issue == 'I1' ? subIssues : <String>[],
          if (whatMustBeTrue != null) 'whatMustBeTrue': whatMustBeTrue,
        },
      }),
    );
  }

  @override
  Future<void> close() async {
    for (final watch in watches.values) {
      // A closed watch's future belongs to the widget's fake clock, which teardown no longer pumps.
      if (!watch.isClosed) await watch.close();
    }
    changes.dispose();
    await super.close();
  }
}

Future<(MachinePlans, TestHost)> _show(
  WidgetTester tester,
  _Source source, {
  bool answer = true,
  Widget? pageButton,
  Widget? pageNote,
}) async {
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
        body: planningView(plans: plans, host: host, pageButton: pageButton, pageNote: pageNote),
      ),
    ),
  );
  if (answer) source.send('demo');
  await settle(tester);
  return (plans, host);
}

void main() {
  // Harm: reconnecting planning continues to authorize moves and work against an obsolete board.
  testWidgets('catching up lasts until a replacement board and belongs to its project', (tester) async {
    final source = _Source();
    final (plans, _) = await _show(tester, source);
    final board = plans.boards.selected!;
    expect(board.live, isTrue);
    source.reconnect('other', true);
    await settle(tester);
    expect(find.byKey(const Key('planning-catching-up')), findsNothing);
    expect(board.live, isTrue);

    source.reconnect('demo', true);
    await settle(tester);
    expect(find.byKey(const Key('planning-catching-up')), findsOneWidget);
    expect(board.live, isFalse);
    board.move('S1', 'Finished');
    expect(board.pending, isEmpty);
    expect(board.runs.startUnavailable(board.stories.first), isNotNull);
    source.reconnect('demo', false);
    await settle(tester);
    expect(find.byKey(const Key('planning-catching-up')), findsOneWidget);
    expect(board.live, isFalse);

    source.send('demo');
    await settle(tester);
    expect(find.byKey(const Key('planning-catching-up')), findsNothing);
    expect(board.live, isTrue);
    expect(board.runs.startUnavailable(board.stories.first), isNull);
    board.move('S1', 'Finished');
    expect(board.pending.keys, ['S1']);
    // The planner's board after the save ends its wait.
    await settle(tester);
    source.replace({...source.board, 'revision': 'r3'});
    await settle(tester);
  });

  // Harm: work is started by rules the planner has not answered, or the board is withheld for want of them.
  testWidgets('no work is offered for a start while the work rules are not known, and the board stands', (
    tester,
  ) async {
    final source = _Source();
    final (plans, _) = await _show(tester, source);
    final board = plans.boards.selected!;
    expect(board.runs.startUnavailable(board.stories.first), isNull);

    final rules = source.rules.value;
    source.rules.value = null;
    await settle(tester);
    expect(board.live, isTrue, reason: 'the board itself is whole');
    expect(find.byKey(const Key('planning-card S1')), findsOneWidget);
    expect(board.runs.startUnavailable(board.stories.first), 'the work rules are not known yet');

    source.rules.value = rules;
    await settle(tester);
    expect(board.runs.startUnavailable(board.stories.first), isNull);
  });

  // Harm: a rule left out for a fault starts no work and nobody is told why.
  testWidgets('the faults of the work rules are shown beside the board until they are mended', (tester) async {
    final source = _Source();
    await _show(tester, source);
    const line = Key('planning-rules-faults');
    expect(find.byKey(line), findsNothing);

    source.rules.value = const WorkRulesRead(
      WorkRules(rules: [], faults: ['stories/work.yml: Reading: no such role', 'A second\u202e one']),
    );
    await settle(tester);
    expect(tester.widget<Text>(find.byKey(line)).data, 'stories/work.yml: Reading: no such role\nA second one');
    expect(find.byKey(const Key('planning-card S1')), findsOneWidget, reason: 'the board stands');

    source.rules.value = const WorkRulesRead(WorkRules(rules: [], faults: []));
    await settle(tester);
    expect(find.byKey(line), findsNothing);
  });

  // Harm: a closed watch looks current and hides how to bring planning back to the planner's current state.
  testWidgets('an ended watch retains its board and its reload opens the watch anew', (tester) async {
    final source = _Source();
    final (plans, _) = await _show(tester, source);
    source.reconnect('demo', true);
    await settle(tester);
    await source.watches['demo']!.close();
    await settle(tester);
    expect(source.watches['demo']!.hasListener, isFalse);
    expect(source.changes.listening, isFalse);
    expect(find.byKey(const Key('planning-catching-up')), findsNothing);
    expect(plans.boards.selected!.live, isFalse);
    plans.boards.selected!.move('S1', 'Finished');
    expect(plans.boards.selected!.pending, isEmpty);
    expect(plans.boards.selected!.runs.startUnavailable(plans.boards.selected!.stories.first), isNotNull);
    expect(find.byKey(const Key('planning-card S1')), findsOneWidget);
    final stale = tester.widget<Text>(find.byKey(const Key('planning-not-live'))).data!.toLowerCase();
    expect(stale, contains('reload'));
    expect(stale, contains('current'));
    expect(find.byKey(const Key('planning-reload')), findsOneWidget);
    source.board = smallBoard(revision: 'r2');
    final ended = source.watches['demo'];
    await tester.tap(find.byKey(const Key('planning-reload')));
    await settle(tester);
    expect(source.watches['demo'], isNot(same(ended)), reason: 'the reload opened a watch anew');
    source.reconnect('demo', false);
    source.send('demo');
    await settle(tester);
    expect(plans.boards.selected!.snapshot!.revision, 'r2', reason: 'the new watch answers the current board');
    expect(plans.boards.selected!.live, isTrue, reason: 'planning is live again');
  });

  for (final answered in [false, true]) {
    // Harm: a refusal conceals the board's recovery action or displays control characters from the source.
    testWidgets('reload guidance stays beside the cleaned refusal, prior board: $answered', (tester) async {
      final source = _Source();
      await _show(tester, source, answer: answered);
      source.watches['demo']!.addError(const PlanningRefusal('Unreadable', {}, 'store\x07 unavailable\u202e'));
      await settle(tester);
      expect(find.byKey(const Key('planning-not-live')), findsOneWidget);
      final error = tester.widget<Text>(find.byKey(const Key('planning-error'))).data!;
      expect(error, contains('store'));
      expect(error, contains('unavailable'));
      expect(error, isNot(contains('\x07')));
      expect(error, isNot(contains('\u202e')));
      expect(find.byKey(const Key('planning-reload')), findsOneWidget);
    });
  }

  // Harm: an ended watch's delayed workflow answer makes stale planning authorize actions again.
  test('a workflow read finishing after stream completion cannot restore live state', () async {
    final workflow = Completer<BoardSnapshot>();
    final source = _DelayedWorkflow(workflow.future);
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(() async {
      board.dispose();
      await source.close();
    });
    source.watches['demo']!.add(boardRead({'stories': smallBoard()['stories'], 'revision': 'r1'}));
    await pumpEventQueue();
    await source.watches['demo']!.close();
    workflow.complete(boardRead(smallBoard()));
    await pumpEventQueue();
    expect(board.snapshot, isNotNull);
    expect(board.live, isFalse);
  });

  // Harm: old sources keep listeners and change another project's live state after navigation or disposal.
  test('reconnect listeners follow source replacement and are released', () async {
    final first = _Source();
    final next = _Source();
    final board = ProjectBoard(first, 'first')..runs.planner = first;
    expect(first.changes.listening, isTrue);
    await board.changeProject(next, 'second', bound: () => board.runs.planner = next);
    expect(first.changes.listening, isFalse);
    expect(first.watches['first']!.hasListener, isFalse);
    expect(next.changes.listening, isTrue);
    first.reconnect('first', true);
    expect(board.catchingUp, isFalse);
    next.reconnect('second', true);
    expect(board.catchingUp, isTrue);
    board.dispose();
    expect(next.changes.listening, isFalse);
    expect(next.watches['second']!.hasListener, isFalse);
    next.reconnect('second', false);
    await first.close();
    await next.close();
  });

  // Harm: a move or a Start offered on a board that is not the one shown.
  test('a reload during a reconnect waits for the stream\'s next board and offers no move until it is shown', () async {
    final source = _Source();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    source.send('demo');
    await pumpEventQueue();
    expect(board.live, isTrue, reason: 'the first board makes the watch live');
    source.reconnect('demo', true);
    expect(board.catchingUp, isTrue, reason: 'a lost connection makes the board catch up');

    final reloading = board.reload();
    await pumpEventQueue();
    expect(board.saving, isTrue, reason: 'the reload waits for the stream\'s next board');
    expect(board.live, isFalse, reason: 'the board shown is not the stream\'s newest');
    board.move('S1', 'Finished');
    expect(board.pending, isEmpty, reason: 'no move is offered on a board that is not shown');

    source.board = smallBoard(revision: 'r2');
    source.reconnect('demo', false);
    source.send('demo');
    await reloading;
    expect(board.snapshot!.revision, 'r2', reason: 'the reload shows the stream\'s next board');
    expect(board.catchingUp, isFalse, reason: 'the shown board ends catching up');
    expect(board.live, isTrue, reason: 'the watch is live once its board is shown');
    board.dispose();
    await source.close();
  });

  // Harm: a board held stale, its moves and Starts refused, with nothing wrong on its own watch.
  test('a board follows its own watch while another watch of the project reconnects', () async {
    final source = _OwnWatches();
    final first = ProjectBoard(source, 'demo')..runs.planner = source;
    final second = ProjectBoard(source, 'demo')..runs.planner = source;
    for (final watch in source.opened) {
      watch.$1.add(boardRead(source.board));
    }
    await pumpEventQueue();
    expect([first.live, second.live], [isTrue, isTrue], reason: 'both watches brought a board');

    source.reconnect(0, true);
    expect(first.catchingUp, isTrue, reason: 'the first board\'s own watch reconnects');
    source.opened[1].$1.add(boardRead(smallBoard(revision: 'r2')));
    await pumpEventQueue();
    expect(second.catchingUp, isFalse, reason: 'the second board\'s own watch did not reconnect');
    expect(second.live, isTrue, reason: 'the second board stays live on its own board');
    expect(first.live, isFalse, reason: 'the first board waits for its own watch\'s board');

    source.reconnect(0, false);
    source.opened[0].$1.add(boardRead(smallBoard(revision: 'r2')));
    await pumpEventQueue();
    expect(first.live, isTrue, reason: 'the first board turns live on its own watch\'s board');
    first.dispose();
    second.dispose();
    await source.close();
  });

  // Harm: a stream connection and its reconnect loop left running for a board nobody shows any more.
  test('a board closed on its first notification leaves its source with no open watch', () async {
    final source = _Source();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    source.reconnect('demo', true);
    final reported = <FlutterErrorDetails>[];
    final onError = FlutterError.onError;
    // Closing a notifier inside its own notification is asserted in debug builds only; release builds go on.
    FlutterError.onError = reported.add;
    addTearDown(() => FlutterError.onError = onError);
    board.addListener(board.dispose);
    await board.retry();
    FlutterError.onError = onError;
    expect(board.disposed, isTrue, reason: 'the listener closed the board');
    expect(reported.map((error) => '${error.exception}'), everyElement(contains('notifyListeners')));
    expect(source.opened.where((watch) => watch.hasListener), isEmpty, reason: 'a closed board keeps no watch open');
    await source.close();
  });

  // Harm: a watch nobody cancels keeps its connection after the board moved on to another project.
  test('a board rebound on its first notification keeps only the newer watch', () async {
    final source = _Source();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    source.reconnect('demo', true);
    var rebound = false;
    board.addListener(() {
      if (rebound) return;
      rebound = true;
      unawaited(board.changeProject(source, 'other', bound: () => board.runs.planner = source));
    });
    await board.retry();
    await pumpEventQueue();
    expect(
      source.opened.where((watch) => watch.hasListener),
      hasLength(1),
      reason: 'one watch, the newer one, is open',
    );
    expect(source.watches['other']!.hasListener, isTrue, reason: 'the newer generation watches its project');
    board.dispose();
    expect(source.opened.where((watch) => watch.hasListener), isEmpty, reason: 'closing the board cancels its watch');
    await source.close();
  });

  // Harm: control or directional characters disguise a sub-issue link's identity before it is opened.
  testWidgets('sub-issue labels are cleaned without changing the navigation identifier', (tester) async {
    const id = 'I1.1\x07\u202e';
    final source = _Source()..subIssues = [id];
    final (_, host) = await _show(tester, source);
    host.go(const BoardPlace(project: 'demo', source: 'local', story: 'S1', issue: 'I1'));
    await settle(tester);
    final link = find.byKey(const Key('planning-sub-issue $id'));
    final label = tester.widget<Text>(find.descendant(of: link, matching: find.byType(Text))).data!;
    expect(label, isNot(contains('\x07')));
    expect(label, isNot(contains('\u202e')));
    await tester.ensureVisible(link);
    await tester.tap(link);
    await settle(tester);
    expect(host.place.issue, id);
    expect(source.issueReads.last, ('demo', id));
  });

  // Harm: source control characters disguise issue identities, acceptance criteria and workflow faults on screen.
  // Harm: the window's own button for the page, its help, is lost on the board or on a story's or an issue's page.
  testWidgets('the window\'s page button stands on the board and beside the breadcrumb', (tester) async {
    final (_, host) = await _show(tester, _Source(), pageButton: const Icon(Icons.info_outline, key: Key('help')));
    expect(find.byKey(const Key('help')), findsOneWidget, reason: 'on the board');
    for (final place in const [
      BoardPlace(project: 'demo', source: 'local', story: 'S1'),
      BoardPlace(project: 'demo', source: 'local', story: 'S1', issue: 'I1'),
    ]) {
      host.go(place);
      await settle(tester);
      expect(
        find.descendant(of: find.byKey(const Key('planning-detail')), matching: find.byKey(const Key('help'))),
        findsOneWidget,
        reason: 'beside the breadcrumb of $place',
      );
    }
  });

  // Harm: the window's help and its first-time words are missing on a planning page, so the person meets it unexplained.
  testWidgets('the window\'s button and note stand on every planning page', (tester) async {
    final (_, host) = await _show(
      tester,
      _Source(),
      pageButton: const Icon(Icons.info_outline, key: Key('help')),
      pageNote: const Text('First time here', key: Key('note')),
    );
    expect(find.byKey(const Key('note')), findsOneWidget, reason: 'on the board');
    for (final place in const [
      BoardPlace(project: 'demo', source: 'local', story: 'S1'),
      BoardPlace(project: 'demo', source: 'local', story: 'S1', issue: 'I1'),
    ]) {
      host.go(place);
      await settle(tester);
      expect(
        find.descendant(of: find.byKey(const Key('planning-detail')), matching: find.byKey(const Key('note'))),
        findsOneWidget,
        reason: 'under the breadcrumb of $place',
      );
    }
    host.go(const BoardPlace(project: 'gone', source: 'nowhere', story: 'S1'));
    await settle(tester);
    expect(find.text('The planner supplying this planning item is no longer available.'), findsOneWidget);
    expect(find.byKey(const Key('help')), findsOneWidget, reason: 'beside the crumb of the page without planning');
    expect(find.byKey(const Key('note')), findsOneWidget, reason: 'under the crumb of the page without planning');
  });

  // Harm: a window's button or note that carries a global key crashes the screen once a detail page opens.
  testWidgets('a button and note with a global key are built once on a detail page', (tester) async {
    final (_, host) = await _show(
      tester,
      _Source(),
      pageButton: Icon(Icons.info_outline, key: GlobalKey()),
      pageNote: Text('First time here', key: GlobalKey()),
    );
    host.go(const BoardPlace(project: 'demo', source: 'local', story: 'S1'));
    await settle(tester);
    expect(tester.takeException(), isNull, reason: 'no key built twice');
    expect(find.text('First time here'), findsOneWidget, reason: 'the note stands once');
  });

  testWidgets('shown issue details and workflow faults are cleaned while navigation keeps raw ids', (tester) async {
    const story = 'S1\x07\u202e';
    const child = 'I1.1\x07\u202e';
    final source = _Source()
      ..subIssues = [child]
      ..whatMustBeTrue = 'First criterion\x07\u202e\nSecond criterion';
    source.board['faults'] = ['Workflow fault\x07\u202e'];
    final (_, host) = await _show(tester, source);
    List<String> shownText() => [
      for (final text in tester.widgetList<Text>(find.byType(Text))) text.data ?? text.textSpan?.toPlainText() ?? '',
      for (final text in tester.widgetList<SelectableText>(find.byType(SelectableText)))
        text.data ?? text.textSpan?.toPlainText() ?? '',
    ];

    expect(find.byKey(const Key('planning-error')), findsOneWidget);
    final shown = shownText();
    expect(shown.any((text) => text.contains('Workflow fault')), isTrue);
    host.go(const BoardPlace(project: 'demo', source: 'local', story: story, issue: 'I1'));
    await settle(tester);
    shown.addAll(shownText());
    final link = find.byKey(const Key('planning-sub-issue $child'));
    await tester.ensureVisible(link);
    await tester.tap(link);
    await settle(tester);
    expect(host.place.story, story);
    expect(host.place.issue, child);
    expect(source.issueReads.last, ('demo', child));
    expect(find.byKey(const Key('planning-crumb 1')), findsOneWidget);
    expect(find.byKey(const Key('planning-crumb 2')), findsOneWidget);
    final details = shownText();
    expect(details.where((text) => text.contains('I1.1')).length, 2);
    expect(
      details.any((text) => text.contains('First criterion') && text.contains('Second criterion')),
      isTrue,
      reason: 'the criteria flow as one text',
    );
    shown.addAll(details);
    final unsafe = RegExp(r'[\u202e\x00-\x09\x0b-\x1f]');
    expect(shown.where(unsafe.hasMatch), isEmpty);
  });

  // Harm: sub-issues absent from story summaries cannot be discovered or opened from their parent issue.
  testWidgets('standalone issue sub-issues each open on the original source and project', (tester) async {
    final source = _Source();
    final (_, host) = await _show(tester, source);
    for (final child in ['I1.1', 'I1.2']) {
      host.go(const BoardPlace(project: 'demo', source: 'local', story: 'S1', issue: 'I1'));
      await settle(tester);
      final link = find.byKey(Key('planning-sub-issue $child'));
      expect(link, findsOneWidget);
      await tester.ensureVisible(link);
      await tester.tap(link);
      await settle(tester);
      expect(host.place, BoardPlace(project: 'demo', source: 'local', story: 'S1', issue: child));
      expect(source.issueReads.last, ('demo', child));
    }
  });
}

/// Like the HTTP source: each watch tells its own reconnect, and the source tells whether any watch of a project does.
class _OwnWatches extends FakePlanningSource implements PlanningReconnect {
  _OwnWatches() : super(smallBoard());

  final changes = _Changes();
  final opened = <(StreamController<BoardSnapshot>, ValueNotifier<bool>)>[];

  void reconnect(int watch, bool value) {
    opened[watch].$2.value = value;
    changes.changed();
  }

  @override
  bool isReconnecting(String project) => opened.any((watch) => watch.$2.value);

  @override
  void addListener(VoidCallback listener) => changes.addListener(listener);

  @override
  void removeListener(VoidCallback listener) => changes.removeListener(listener);

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    final watch = (StreamController<BoardSnapshot>(), ValueNotifier(false));
    opened.add(watch);
    return PlanningWatch(watch.$1.stream, watch.$2);
  }

  @override
  Future<void> close() async {
    for (final watch in opened) {
      if (!watch.$1.isClosed) await watch.$1.close();
    }
    changes.dispose();
    await super.close();
  }
}

class _DelayedWorkflow extends _Source {
  _DelayedWorkflow(this.workflow);
  final Future<BoardSnapshot> workflow;

  @override
  Future<BoardSnapshot> planningWorkflow(String project) => workflow;
}

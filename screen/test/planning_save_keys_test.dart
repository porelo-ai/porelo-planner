import 'dart:async';

import 'package:fake_async/fake_async.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue, IssueAdded, IssueWorker, SaveState;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/fake_time.dart';

const _lost = PlanningRefusal('TimedOut', {}, 'the planner did not answer within 120 s');

Map<String, dynamic> _issue(String id) => {
  'id': id,
  'repository': 'checkout',
  'title': 'Issue $id',
  'state': 'Ready',
  'size': 'S',
  'priority': 'Low',
  'worker': 'AGENT',
  'blockedBy': <String>[],
};

Map<String, dynamic> _board() => {
  'states': [
    {'name': 'Ready', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Done', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'Work',
      'states': ['Ready', 'Building', 'Done'],
    },
  ],
  'stories': [
    {
      'id': 'S1',
      'title': 'A story',
      'state': 'Ready',
      'priority': 'High',
      'issues': [_issue('AB1')],
    },
    {
      'id': 'S2',
      'title': 'A story without a priority',
      'state': 'Ready',
      'issues': <Object>[],
      'warnings': [
        {
          'kind': 'NoPriority',
          'text': 'It has no priority, so it is sorted as Medium.',
          'holds': false,
          'holdsChange': false,
          'correction': {
            'kind': 'Priority',
            'choices': ['Highest', 'High', 'Medium', 'Low'],
          },
        },
      ],
    },
  ],
  'issues': [_issue('AB2')],
  'unlisted': [
    {
      'id': 'checkout#9',
      'repository': 'checkout',
      'title': 'Made by hand',
      'kind': 'issue',
      'link': 'https://example.org/issues/9',
    },
  ],
  'repositories': ['checkout'],
  'revision': 'r1',
};

/// The stand-in planner, which counts each save it makes and may refuse the next ones, also one it already took.
class _Source extends MockPlanningSource {
  _Source() {
    boards['demo'] = _board();
  }

  /// The names [createIssue] answers with instead, in order, each once.
  final answers = <PlanningRefusal>[];

  /// The states [readSave] tells instead of its own, in order, each once.
  final states = <Map<String, dynamic>>[];

  /// The streams of the board opened, the first one too.
  int streams = 0;

  /// What every stream of the board opened from now on fails with.
  Object? watchFailure;

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    streams++;
    if (watchFailure case final failure?) return Stream.error(failure);
    return super.watchStories(project);
  }

  /// How often a save was looked up by its key.
  int lookUps = 0;

  @override
  Future<SaveState> readSave(String project, String save) async {
    lookUps++;
    if (states.isNotEmpty) return SaveState.fromJson({'id': save, 'items': <Object>[], ...states.removeAt(0)});
    return super.readSave(project, save);
  }

  @override
  Future<IssueAdded> createIssue(
    String project,
    String repository,
    String title,
    String mustBeTrue,
    String? size,
    Map<String, String> seen, {
    String worker = IssueWorker.agent,
    String? proposedBy,
    bool confirm = false,
    String? requestKey,
  }) async {
    if (answers.isNotEmpty) {
      savesAsked.add(('createIssue', requestKey));
      throw answers.removeAt(0);
    }
    return super.createIssue(
      project,
      repository,
      title,
      mustBeTrue,
      size,
      seen,
      worker: worker,
      proposedBy: proposedBy,
      confirm: confirm,
      requestKey: requestKey,
    );
  }
}

typedef _Save = ({String method, Future<void> Function(ProjectBoard board) press, Object? Function(_Source) made});

Map<String, dynamic> _story(_Source source, String id) =>
    (source.board('demo')['stories'] as List).cast<Map<String, dynamic>>().firstWhere((story) => story['id'] == id);

Issue _loose(ProjectBoard board, String id) => board.noStory.firstWhere((issue) => issue.id == id);

Future<String?> _create(ProjectBoard board, [String title = 'New idea']) =>
    board.createIssue('checkout', title, 'It works.', 'M');

/// Every save the screen offers: the method that sends it, the person's press and how many saves it made.
final _saves = <_Save>[
  (method: 'saveMoves', press: (board) => board.move('S2', 'Done'), made: (source) => source.moveCalls.length),
  (method: 'createIssue', press: _create, made: (source) => source.issueCalls.length),
  (
    method: 'setPriority',
    press: (board) => board.setPriority('S1', 'Highest'),
    made: (source) => source.priorityCalls.length,
  ),
  (
    method: 'setIssuePriority',
    press: (board) => board.setIssuePriority(_loose(board, 'AB2'), 'High'),
    made: (source) => source.issuePriorityCalls.length,
  ),
  (
    method: 'setLabels',
    press: (board) => board.setLabels('AB2', ['security'], story: false),
    made: (source) => source.labelsCalls.length,
  ),
  (
    method: 'setWorker',
    press: (board) => board.setWorker(_loose(board, 'AB2'), IssueWorker.manual),
    made: (source) => source.workerCalls.length,
  ),
  (
    method: 'saveCorrection',
    press: (board) async {
      await board.correctStory('S2', 'NoPriority', 'Medium');
      await board.confirmCorrection();
    },
    made: (source) => source.correctionCalls.length,
  ),
  (
    method: 'setStoryIssues',
    press: (board) => board.hangIssue('AB2', 'S1'),
    made: (source) => [
      for (final issue in (_story(source, 'S1')['issues'] as List).cast<Map<String, dynamic>>())
        if (issue['id'] == 'AB2') issue,
    ].length,
  ),
  (
    method: 'addUnlistedIssue',
    press: (board) => board.addUnlistedIssue('checkout#9'),
    made: (source) => source.listCalls.length,
  ),
  (
    method: 'startAssistant',
    press: (board) async {
      try {
        await board.runs.startAssistant('A board that remembers.');
      } on PlanningRefusal {
        // The form says it; the board's own words are what these tests read.
      }
    },
    made: (source) => source.assistants.length,
  ),
];

void main() {
  late _Source source;
  late ProjectBoard board;

  void open({PlanningLimits limits = PlanningLimits.ones}) {
    source = _Source();
    board = ProjectBoard(source, 'demo', limits: limits)..runs.planner = source;
  }

  Future<void> shown({PlanningLimits limits = PlanningLimits.ones}) async {
    open(limits: limits);
    final (opened, served) = (board, source);
    addTearDown(() async {
      opened.dispose();
      await served.end();
    });
    await pumpEventQueue();
    expect(board.live, isTrue, reason: 'the board every press needs');
  }

  List<String?> keysOf(String method) => [
    for (final (asked, key) in source.savesAsked)
      if (asked == method) key,
  ];

  // Harm: told that a new issue failed, the person presses again and the tracker holds the issue twice.
  test('a new issue whose answer was lost is made once, pressed again too', () async {
    await shown();
    source
      ..losesNextAnswer = true
      ..saveReadFailure = const PlanningUnsupported('no read of a save');
    expect(await _create(board), isNull, reason: 'the planner cannot tell of it yet');
    expect(board.saveUntold, isNotNull);

    expect(await _create(board), isNotNull, reason: 'the same press again');
    expect(source.issueCalls, hasLength(1), reason: 'the issues made');
  });

  // Harm: one kind of save goes without a key, so it is written twice after a lost answer.
  test('every save of the screen carries a key of its own', () async {
    final keys = <String?>{};
    for (final save in _saves) {
      await shown();
      await save.press(board);
      await pumpEventQueue();

      expect(source.savesAsked.map((asked) => asked.$1), [save.method], reason: '${board.actionProblem}');
      final key = keysOf(save.method).single;
      expect(key, matches(RegExp(r'^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$')));
      expect(keys.add(key), isTrue, reason: '${save.method} drew a key of its own');
    }
  });

  for (final save in _saves) {
    // Harm: a change that stands is shown as failed, and the person makes it again or leaves it as lost.
    test('${save.method} whose answer was lost shows as saved without a second press', () async {
      await shown();
      source.losesNextAnswer = true;

      await save.press(board);
      await pumpEventQueue();

      expect(save.made(source), 1, reason: 'made once');
      expect(board.actionProblem, isNull);
      expect(board.moveProblem, isNull);
      expect(board.actionBusy, isFalse);
      expect(board.pending, isEmpty);
      // A move that landed is told by the board's stream, and is asked for no more.
      expect(keysOf(save.method), hasLength(save.method == 'saveMoves' ? 1 : 2));
      expect(keysOf(save.method).toSet(), hasLength(1), reason: 'under one key');
    });

    // Harm: a change that never reached the planner is taken as made.
    test('${save.method} that never came is sent again', () async {
      await shown();
      source.losesNextCall = true;

      await save.press(board);
      await pumpEventQueue();

      expect(save.made(source), 1);
      expect(board.actionProblem, isNull);
      expect(board.moveProblem, isNull);
      expect(board.pending, isEmpty);
    });
  }

  // Harm: the planner refused the save, and the person reads that nothing answered.
  test('a save refused after its answer was lost shows the planner\'s reason', () async {
    await shown();
    source.answers.addAll(const [_lost, PlanningRefusal('IssueNotAllowed', {}, 'The title is taken.')]);

    expect(await _create(board), isNull);

    expect(board.actionProblem, contains('The title is taken.'));
    expect(board.actionProblem, isNot(contains('did not answer')));
  });

  // Harm: a refused move stays on the card as still saving.
  test('a move refused after its answer was lost goes back and says why', () async {
    await shown();
    source
      ..losesNextCall = true
      ..moveFailure = const PlanningRefusal('WorkNotAllowed', {}, 'A run holds it.');

    await board.move('S2', 'Done');
    await pumpEventQueue();

    expect(board.pending, isEmpty);
    expect(board.moveProblem, contains('A run holds it.'));
    expect(board.waitsOnItsSave('S2'), isFalse);
  });

  // Harm: the person makes the same issue twice on purpose and gets the first one back, or a changed one is refused
  // as another save's key.
  test('an identical save after an answer, and a changed one, carry keys of their own', () async {
    await shown();
    expect(await _create(board), isNotNull);
    await pumpEventQueue();
    expect(await _create(board), isNotNull);
    expect(source.issueCalls, hasLength(2), reason: 'two issues were asked for');
    expect(keysOf('createIssue').toSet(), hasLength(2));

    source
      ..losesNextAnswer = true
      ..saveReadFailure = const PlanningUnsupported('no read of a save');
    expect(await _create(board), isNull);
    await pumpEventQueue();
    expect(await _create(board, 'Another idea'), isNotNull);
    expect(source.issueCalls, hasLength(4));
  });

  // Harm: an issue that stands is told as failed because the planner started anew before it kept its answer.
  test('a saved issue whose answer the planner no longer knows is told from its state', () async {
    await shown();
    source
      ..answers.addAll(const [_lost, PlanningRefusal('Busy', {}, 'its answer is not known')])
      ..states.add({
        'state': 'SAVED',
        'revision': 'r2',
        'items': ['AB7'],
      });

    expect(await _create(board), 'AB7');
    expect(board.actionProblem, isNull);
  });

  // Harm: the tracker's answer was lost on the planner's side, the save stands, and the person makes it again.
  test('a save refused because the tracker did not answer is looked up too', () async {
    await shown();
    const away = PlanningRefusal('Unreachable', {}, 'The tracker cannot be reached.');
    source
      ..answers.add(away)
      ..states.add({
        'state': 'SAVED',
        'revision': 'r2',
        'items': ['AB7'],
      });
    expect(await _create(board), 'AB7');
    await pumpEventQueue();

    source.answers.add(away);
    expect(await _create(board, 'Another idea'), isNull);
    expect(board.actionProblem, contains('The tracker cannot be reached.'));
    expect(source.issueCalls, isEmpty, reason: 'nothing is sent again against a tracker that is away');
  });

  // Harm: a save still being written is sent a second time, or the board says nothing while it looks.
  test('a save still being written is waited for, and the board says so', () {
    fakeAsync((async) {
      open();
      turns(async);
      source
        ..losesNextAnswer = true
        ..states.addAll([
          {'state': 'SAVING'},
          {'state': 'SAVING'},
        ]);
      String? added;
      unawaited(_create(board).then((id) => added = id));
      turns(async);
      expect(board.looksUpSave('createIssue'), isTrue);
      expect(board.looksUpSave('setWorker'), isFalse);
      expect(board.newIssueUnavailable, 'looking up the save');
      expect(keysOf('createIssue'), hasLength(1));

      async.elapse(const Duration(seconds: 1));
      expect(source.lookUps, 2);
      expect(added, isNull);
      async.elapse(const Duration(seconds: 1));
      expect(source.lookUps, 2, reason: 'each pause is longer than the one before');
      async.elapse(const Duration(seconds: 1));
      turns(async);

      expect(added, isNotNull);
      expect(source.issueCalls, hasLength(1));
      expect(board.looksUpSave(), isFalse);
      board.dispose();
      unawaited(source.end());
      turns(async);
      expect(async.pendingTimers, isEmpty);
    });
  });

  // Harm: while the planner is away the form stays busy for good, or the press after it makes a second issue.
  test('a look-up ends after the time a save may take, and the key stays', () {
    fakeAsync((async) {
      open();
      turns(async);
      source.answers.addAll(List.filled(40, _lost));
      var ended = false;
      unawaited(_create(board).then((_) => ended = true));
      async.elapse(const Duration(seconds: 119));
      expect(ended, isFalse);
      async.elapse(const Duration(seconds: 2));
      expect(ended, isTrue);
      expect(board.actionBusy, isFalse);
      expect(board.actionProblem, isNull, reason: 'it may stand, so it is told as no failure');
      expect(board.saveUntold, contains('cannot tell whether the issue was written'));
      final tries = source.savesAsked.length;
      expect(tries, lessThan(12), reason: 'the planner is not asked without pause');

      source.answers.clear();
      unawaited(_create(board));
      turns(async);
      expect(keysOf('createIssue'), hasLength(tries + 1));
      expect(keysOf('createIssue').toSet(), hasLength(1));
      board.dispose();
      unawaited(source.end());
      turns(async);
      expect(async.pendingTimers, isEmpty);
    });
  });

  // Harm: a look-up goes on for a project no longer shown and tells its end on another one's board.
  test('a look-up ends with its project', () async {
    await shown(limits: PlanningLimits(retries: 0.1));
    source
      ..losesNextAnswer = true
      ..states.add({'state': 'SAVING'});
    final created = _create(board);
    await pumpEventQueue();
    expect(board.looksUpSave(), isTrue);

    await board.changeProject(source, 'other');
    expect(board.looksUpSave(), isFalse, reason: 'the other project has no save out');
    expect(await created, isNull);

    expect(keysOf('createIssue'), hasLength(1), reason: 'nothing more is sent');
    expect(board.actionProblem, isNull);
  });

  // Harm: one move whose answer was lost holds every other card, or its card says nothing of the look-up.
  test('a move being looked up says so and holds its own card alone', () {
    fakeAsync((async) {
      open();
      turns(async);
      source
        ..losesNextAnswer = true
        ..states.add({'state': 'SAVING'})
        ..queueMoves = true;
      unawaited(board.move('S2', 'Done'));
      turns(async);
      expect(board.movingWords('S2'), 'Looking up the save…');
      expect(board.waitsOnItsSave('S2'), isTrue);
      expect(board.holdsMoves, isFalse);

      async.elapse(const Duration(seconds: 2));
      expect(board.movingWords('S2'), 'Saving…', reason: 'the queue holds it, as the repeat told');
      source.endSaveWritten(source.queuedSaves.single);
      turns(async);
      expect(board.pending, isEmpty);
      expect(board.moveProblem, isNull);
      board.dispose();
      unawaited(source.end());
      turns(async);
    });
  });

  // Harm: the board shows the move saved and says beside it that its answer is still looked for.
  test('a move the board shows as landed is looked up no longer', () {
    fakeAsync((async) {
      open();
      turns(async);
      source
        ..losesNextAnswer = true
        ..states.addAll(List.filled(40, {'state': 'SAVING'}));
      unawaited(board.move('S2', 'Done'));
      turns(async);
      expect(board.pending, isEmpty, reason: 'the stream brought the move');
      expect(board.looksUpSave(), isFalse);
      final looks = source.lookUps;
      async.elapse(const Duration(minutes: 3));
      expect(source.lookUps, looks);
      expect(board.moveProblem, isNull);
      board.dispose();
      unawaited(source.end());
      turns(async);
      expect(async.pendingTimers, isEmpty);
    });
  });

  for (final gone in ['NoLongerKept', 'SaveNotTold']) {
    // Harm: the next press carries a key the planner forgot, so the issue is made twice, and the person was told it
    // failed, so they do press.
    test('a save answered $gone is told as unknown over the board read again, and its key is let go', () async {
      await shown();
      source
        ..losesNextAnswer = true
        ..saveReadFailure = PlanningRefusal(gone);

      expect(await _create(board), isNull);

      expect(source.streams, 2, reason: 'the board was read again at once');
      expect(board.snapshot!.revision, source.board('demo')['revision'], reason: 'and is the one shown');
      expect(board.saveUntold, contains('cannot tell whether the issue was written'));
      expect(board.saveUntold, contains('read again'));
      expect(board.actionProblem, isNull, reason: 'no failure');

      expect(await _create(board), isNotNull);
      expect(keysOf('createIssue').toSet(), hasLength(2), reason: 'the next press is another save');
      expect(board.saveUntold, isNull, reason: 'the words go with the next action');
    });
  }

  for (final save in _saves.where((each) => each.method != 'createIssue')) {
    // Harm: a change that may stand is told as not made.
    test('${save.method} nobody can tell of is told as no failure', () async {
      await shown();
      source
        ..losesNextCall = true
        ..tellsNoSave = true;

      await save.press(board);
      await pumpEventQueue();

      expect(board.saveUntold, contains('cannot tell whether'));
      expect(board.actionProblem, isNull);
      expect(board.moveProblem, isNull);
      expect(board.actionBusy, isFalse);
      expect(board.saving, isFalse);
      expect(board.pending, isEmpty);
      expect(source.streams, 2, reason: 'the board was read again');
    });
  }

  // Harm: the planner took the key before and lost its answer, and the person reads that nothing was written.
  test('a key the planner no longer answers for is told as unknown and let go', () async {
    await shown();
    source.answers.add(const PlanningRefusal('RequestKeyReused', {}, 'its answer is no longer kept'));
    expect(await _create(board), isNull);
    expect(board.saveUntold, contains('cannot tell'));
    expect(board.actionProblem, isNull);
    expect(await _create(board), isNotNull);
    expect(keysOf('createIssue').toSet(), hasLength(2));
  });

  // Harm: the words say the board was read again where the planner could not be reached for it.
  test('a board that could not be read again is said so', () async {
    await shown();
    source
      ..losesNextCall = true
      ..tellsNoSave = true
      ..watchFailure = const PlanningRefusal('PlannerUnreachable', {}, 'the planner is away');
    expect(await _create(board), isNull);
    expect(board.saveUntold, contains('could not be read again: the planner is away.'));
  });

  // Harm: the tracker may hold the move whose answer the planner lost, and its card goes back as not moved.
  test('a move the planner lost at its tracker is never told as not made', () async {
    await shown();
    const away = PlanningRefusal('Unreachable', {}, 'The tracker cannot be reached.');
    source
      ..moveFailure = away
      ..saveReadFailure = const PlanningUnsupported('no read of a save');

    await board.move('S2', 'Done');
    await pumpEventQueue();

    expect(board.moveProblem, isNull);
    expect(board.waitsOnItsSave('S2'), isTrue, reason: 'it may still land');
    expect(board.moveNotice, contains('cannot tell yet whether S2 was moved'));
  });

  // Harm: the planner starts anew while a save is out; the window makes a new board for it, whose press draws a new
  // key, and the issue is made twice.
  test('a save pressed again on the board of a planner reached anew carries its key', () async {
    final first = _Source()
      ..losesNextAnswer = true
      ..saveReadFailure = const PlanningUnsupported('no read of a save');
    final second = _Source();
    var providers = [
      PlanningProvider(name: 'local', connected: true, projects: ['demo'], tracker: first, planner: first),
    ];
    final client = MockPlanningClient(() => providers, currentProvider: () => 'local');
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await first.end();
      await second.end();
    });
    await pumpEventQueue();
    final before = plans.boards.selected!;
    expect(await _create(before), isNull);

    providers = const [];
    client.changed();
    providers = [
      PlanningProvider(name: 'local', connected: true, projects: ['demo'], tracker: second, planner: second),
    ];
    client.changed();
    await pumpEventQueue();
    final after = plans.boards.selected!;
    expect(after, isNot(same(before)), reason: 'the window makes a board of its own for the new source');

    expect(await _create(after), isNotNull);
    expect(second.savesAsked.single.$2, first.savesAsked.single.$2);
  });

  // Harm: the end of one look-up ends the other, or gives it the other's key or answer.
  test('two saves looked up at once each end by their own key', () {
    fakeAsync((async) {
      open();
      turns(async);
      source
        ..queueMoves = true
        ..losesNextAnswer = true
        ..states.addAll(List.filled(2, {'state': 'SAVING'}));
      unawaited(board.move('S2', 'Done'));
      turns(async);
      source.losesNextAnswer = true;
      unawaited(board.moveIssue('AB2', 'Done'));
      turns(async);
      expect(board.movingWords('S2'), 'Looking up the save…');
      expect(board.movingWords('issue AB2'), 'Looking up the save…');

      async.elapse(const Duration(seconds: 1));
      turns(async);
      expect(board.looksUpSave(), isFalse);
      final keys = keysOf('saveMoves');
      expect(keys, hasLength(4), reason: 'each sent once and asked for once more');
      expect({for (final key in keys) keys.where((each) => each == key).length}, {2});
      expect(source.moveCalls, hasLength(2), reason: 'each made once');
      expect(source.queuedSaves, hasLength(2));

      source.queuedSaves.forEach(source.endSaveWritten);
      turns(async);
      expect(board.pending, isEmpty);
      expect(board.moveProblem, isNull);
      board.dispose();
      unawaited(source.end());
      turns(async);
    });
  });

  // Harm: a closed window goes on asking the planner, or a timer tells a board that is gone.
  test('a board disposed in the middle of a look-up leaves no timer and asks nothing more', () {
    fakeAsync((async) {
      open();
      turns(async);
      source
        ..losesNextAnswer = true
        ..states.addAll(List.filled(40, {'state': 'SAVING'}));
      var ended = false;
      unawaited(_create(board).then((_) => ended = true));
      turns(async);
      expect(board.looksUpSave(), isTrue);

      board.dispose();
      unawaited(source.end());
      turns(async);
      expect(ended, isTrue);
      expect(async.pendingTimers, isEmpty);
      final looks = source.lookUps;
      async.elapse(const Duration(minutes: 3));
      expect(source.lookUps, looks);
      expect(keysOf('createIssue'), hasLength(1));
    });
  });
}

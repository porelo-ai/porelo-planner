import 'package:flutter/foundation.dart';

import 'dart:async';

import 'package:fake_async/fake_async.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show HeldSave, Issue, Move, MovePreview, Moves, RunAtWork, SaveQueued, StoryWorkReply;
import 'package:porelo_planning/src/plans.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/fake/story_state.dart';

import 'support/fake_planning.dart';
import 'support/fake_time.dart';
import 'support/whole_answers.dart';
import 'support/read_work.dart';
import 'support/whole_work.dart';

Map<String, dynamic> _fixture() => {
  'states': [
    {'name': 'Ready', 'kind': 'WAITING'},
    // The first closed state completes; Rejected, after it, closes as not planned.
    {'name': 'Done', 'kind': 'CLOSED'},
    {'name': 'Rejected', 'kind': 'CLOSED'},
    {'name': 'Elsewhere', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Future', 'kind': 'UNKNOWN'},
  ],
  'phases': [
    {
      'name': 'Work',
      'states': ['Ready', 'Rejected', 'Elsewhere', 'Building', 'Future'],
    },
  ],
  'stories': [
    {
      'id': 'StoryOne',
      'state': 'Ready',
      'issues': [
        {'id': 'IssueOne', 'state': 'Ready'},
        {'id': 'IssueTwo', 'state': 'Elsewhere'},
      ],
    },
    {'id': 'StoryTwo', 'state': 'Ready', 'issues': <Map<String, dynamic>>[]},
  ],
  'revision': 'initial',
};

/// [data] at [revision] with [story] changed by another writer.
Map<String, dynamic> _retitled(Map<String, dynamic> data, String story, String revision) => {
  ...data,
  'revision': revision,
  'stories': [
    for (final each in (data['stories'] as List).cast<Map<String, dynamic>>())
      each['id'] == story ? {...each, 'title': 'Changed elsewhere'} : each,
  ],
};

/// [data] as the planner serves it: every story and issue with the version it stands at.
BoardSnapshot _versioned(Map<String, dynamic> data) => boardRead({...data, 'stories': mockVersionedStories(data)});

/// A run that works the issue `IssueOne` now.
final _issueOneAtWork = WorkRead(
  revision: 'initial',
  issues: {
    'IssueOne': readIssueWork({'issue': 'IssueOne', 'atWork': true}),
  },
);

class _Backend extends Fake implements TrackerSource, PlannerSource {
  /// The runs the planner tells: none at first.
  final runs = ValueNotifier<WorkRead?>(const WorkRead(revision: 'initial'));

  @override
  ValueListenable<WorkRead?> watchWork(String project) => runs;

  @override
  ValueListenable<WorkRulesRead?> watchRules(String project) => noRules;

  @override
  Future<List<HeldSave>> listHeldSaves(String project) async => const [];

  Map<String, dynamic> data = _fixture();
  final changes = StreamController<BoardSnapshot>.broadcast(sync: true);
  final calls = <Map<String, dynamic>>[];
  final seens = <Map<String, String>>[];

  /// What a save leaves in the store before it answers, as a partly saved one does.
  Map<String, dynamic>? landed;
  String? refusedStory;
  Object? failure;

  /// What a stream opened anew fails with in place of its first board, while set.
  Object? readFailure;

  /// Whether a save is written before it answers; false leaves it queued, written later.
  bool writes = true;
  Completer<void>? gate;

  /// While set, a stream opened anew brings this board as its first, once the test completes it; [listingStarted]
  /// completes when such a stream is opened.
  Completer<BoardSnapshot>? listing;
  Completer<void>? listingStarted;

  /// While set, the workflow read answers only once the test completes it.
  Completer<void>? workflowHeld;
  Map<String, dynamic> Function(Map<String, dynamic>)? reply;
  int workflowReads = 0, watches = 0;

  /// Whether a save is shown on the watch before it answers, as the planner shows it.
  bool shows = true;

  /// The first stream is the one the test feeds through [changes]; a stream opened anew brings the whole board first,
  /// as the planner's does, then what [changes] carries.
  @override
  Stream<BoardSnapshot> watchStories(String project) {
    watches++;
    return watches == 1 ? changes.stream : _anew();
  }

  Stream<BoardSnapshot> _anew() {
    late final StreamController<BoardSnapshot> stream;
    StreamSubscription<BoardSnapshot>? later;
    stream = StreamController<BoardSnapshot>(
      onListen: () async {
        if (listingStarted case final started? when !started.isCompleted) started.complete();
        if (readFailure case final failure?) {
          stream.addError(failure);
          await stream.close();
          return;
        }
        final first = await (listing?.future ?? Future.value(_versioned(data)));
        if (stream.isClosed) return;
        // The boards after the first follow it at once, as on the planner's connection.
        stream.add(first);
        later = changes.stream.listen(stream.add);
      },
      onCancel: () => later?.cancel(),
    );
    return stream.stream;
  }

  @override
  Future<BoardSnapshot> planningWorkflow(String project) async {
    workflowReads++;
    if (workflowHeld case final held?) await held.future;
    return boardRead(data);
  }

  /// What went out to the planner for a confirmed move, in order: each stop with what it named, then the save.
  final sent = <String>[];

  /// The runs at work over any move.
  List<RunAtWork> over = const [];

  /// What the planner answers in place of the runs over a move.
  Object? overFailure;

  /// What each stop fails with, by its story.
  final stopFailures = <String, Object>{};

  /// While set, a stop answers only once the test completes it.
  Completer<void>? stopGate;

  /// The batches the stops were made for.
  final stopsFor = <Moves?>[];

  @override
  Future<List<RunAtWork>> movesOverWork(String project, List<Move> moves) async {
    if (overFailure case final error?) throw error;
    return over;
  }

  @override
  Future<StoryWorkReply> stopStoryWork(
    String project,
    String story, {
    String? run,
    List<String>? tasks,
    List<String>? offers,
    Moves? move,
  }) async {
    stopsFor.add(move);
    if (stopGate case final gate?) await gate.future;
    if (stopFailures[story] case final error?) throw error;
    sent.add('stop $story $run $tasks $offers');
    return readRunReply(const {'work': null});
  }

  final previewed = <Map<String, dynamic>>[];
  final digests = <String>[];
  final confirms = <bool>[];
  List<Map<String, dynamic>> warnings = const [];
  Object? previewFailure;

  /// The warnings of a preview by the moves it holds, in place of [warnings] when set.
  List<Map<String, dynamic>> Function(List<Move>)? warningsOf;

  /// Targets the next previews name beside the moved items, as a planner holding more than the board shows does.
  Map<String, String> moreTargets = const {};

  @override
  Future<MovePreview> previewMoves(String project, List<Move> moves) async {
    previewed.add({'moves': moves.map((move) => move.toJson()).toList(), 'revision': data['revision']});
    if (previewFailure case final error?) throw error;
    final versions = mockItemVersions(data);
    return MovePreview.fromJson(
      wholeMovePreview({
        'revision': data['revision'],
        'targets': [
          for (final move in moves)
            if (versions[move.id] case final version?) {'id': move.id, 'version': version},
          for (final target in moreTargets.entries) {'id': target.key, 'version': target.value},
        ],
        'digest': FakePlanningSource.digestAt(data['revision']),
        'issues': <Object>[],
        'warnings': warningsOf?.call(moves) ?? warnings,
      }),
    );
  }

  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<Move> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    final parameters = {
      'project': project,
      'moves': moves.map((move) => move.toJson()).toList(),
      'revision': data['revision'],
    };
    calls.add(parameters);
    sent.add('save ${moves.map((move) => move.id).join(' ')}');
    seens.add(seen);
    mockCheckSeen(data, seen, seen.keys);
    digests.add(digest);
    confirms.add(confirm);
    if (gate case final waiting?) await waiting.future;
    if (landed case final partly?) data = partly;
    if (failure case final error?) throw error;
    if (moves.any((move) => move.story != null && move.story == refusedStory)) {
      throw mockRefusal('org.fuin.porelo.Tasks1.WorkNotAllowed', {
        'story': refusedStory,
        'detail': 'Work is still running',
      });
    }
    final answer = {
      'save': 'save-${calls.length}',
      'items': [
        for (final move in moves) {'id': move.id, 'state': 'QUEUED'},
      ],
    };
    if (!writes) return SaveQueued.fromJson(wholeSaveQueued(answer));
    // The planner's board names the save until it is written.
    if (shows) {
      changes.add(
        _versioned({
          ...data,
          'pendingSaves': [
            {'id': answer['save'], 'state': 'QUEUED'},
          ],
        }),
      );
    }
    // This stand-in warns only of what a test sets, so it saves as confirmed: a story that would not fit its issues is
    // the stand-in's preview's to warn of, tested on its own.
    data = applyPlanningMove(data, {...parameters, 'confirm': true});
    if (shows) changes.add(_versioned(data));
    return SaveQueued.fromJson(wholeSaveQueued(reply?.call(answer) ?? answer));
  }
}

/// A provider whose first save outlasts the screen's wait: the screen is told `TimedOut`, and the save lands later.
class _SlowSource extends FakePlanningSource {
  _SlowSource() : super(smallBoard());

  bool _timesOut = true;
  (String, List<Move>, Map<String, String>, String)? _late;

  /// Whether a landed save's board is kept from every watch, as one not streamed yet.
  bool holding = false;

  /// How often the store was written.
  int written = 0;

  /// A refusal the next save answers with, once.
  PlanningRefusal? refuseNext;

  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<Move> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    if (_timesOut) {
      _timesOut = false;
      _late = (project, moves, seen, digest);
      throw const PlanningRefusal('TimedOut', {}, 'the planner did not answer within 30 s');
    }
    if (refuseNext case final refusal?) {
      refuseNext = null;
      throw refusal;
    }
    final saved = await super.saveMoves(project, moves, seen, digest: digest, confirm: confirm, requestKey: requestKey);
    written++;
    return saved;
  }

  /// Lands the save the screen stopped waiting for.
  Future<void> land() async {
    final (project, moves, seen, digest) = _late!;
    await saveMoves(project, moves, seen, digest: digest);
  }

  @override
  void replace(Map<String, dynamic> next) {
    if (holding) {
      board = next;
    } else {
      super.replace(next);
    }
  }
}

void main() {
  late _Backend backend;
  late ProjectBoard board;
  var disposed = false;
  setUp(() async {
    disposed = false;
    backend = _Backend();
    board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    backend.changes.add(boardRead({...backend.data, 'stories': mockVersionedStories(backend.data)}));
    await Future<void>.delayed(Duration.zero);
    backend.workflowReads = 0;
  });
  tearDown(() async {
    if (!disposed) board.dispose();
    await backend.changes.close();
  });

  // Harm: told a slow save failed, the person makes a saved move again.
  test('a save answered too late shows as saving and then as saved once the board shows it', () async {
    final source = _SlowSource();
    final slow = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(slow.dispose);
    await pumpEventQueue();

    await slow.move('S1', 'Finished');
    // The planner cannot tell of the save by its key.
    await pumpEventQueue();

    expect(slow.moveProblem, isNull, reason: 'a save the screen stopped waiting for has not failed');
    expect(slow.moveNotice, isNotNull, reason: 'the person is told the save still runs');
    expect(slow.saving, isFalse, reason: 'the stream must be taken to see the save land');
    await source.land();
    await pumpEventQueue();
    expect(slow.pending, isEmpty, reason: 'the streamed board shows the move');
    expect(slow.moveProblem, isNull, reason: 'a landed save is no move made elsewhere');
    expect(slow.moveNotice, 'Planning changes saved.', reason: 'the board shows the save done');
  });

  // Harm: a save that never lands is told as still saving, and the person leaves a lost change behind.
  test('an unanswered move the board never shows turns into a problem after the deadline', () async {
    final source = _SlowSource();
    final slow = ProjectBoard(source, 'demo', unansweredWait: const Duration(milliseconds: 1))..runs.planner = source;
    addTearDown(slow.dispose);
    await pumpEventQueue();

    await slow.move('S1', 'Finished');
    await Future<void>.delayed(const Duration(milliseconds: 20));

    expect(slow.pending, isEmpty, reason: 'the move is no longer awaited, and its card stands where it is reported');
    expect(slow.moveProblem, contains('S1'), reason: 'the person is told to move it again');
    expect(slow.moveNotice, isNull, reason: 'nothing says it is still saving');
    expect(slow.saving, isFalse);
  });

  // Harm: one save answered too late holds the whole board, so no other card moves until it is told as not saved; or
  // its own card is moved and written twice.
  // Every other card's move is sent at once.
  test('while a slow save is unanswered every other card moves at once, and its own waits for it', () async {
    final source = _SlowSource();
    final slow = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(slow.dispose);
    await pumpEventQueue();
    await slow.move('S1', 'Finished');
    expect(slow.holdsMoves, isFalse, reason: 'a late save holds only its own card');

    await slow.move('S2', 'Finished');
    await pumpEventQueue();

    expect(source.written, 1, reason: 'the second move was sent at once, beside the late save');
    expect(slow.displayedState(slow.stories.firstWhere((story) => story.id == 'S2')), 'Finished');
    final previewed = source.previews.length;

    // Shown closed, its card is offered the reopen.
    await slow.move('S1', 'Backlog');

    expect(source.previews, hasLength(previewed), reason: 'the card whose save may still land is not moved again');
    expect(slow.moveProblem, contains('may still land'));
    expect(slow.waitsOnItsSave('S1'), isTrue);
  });

  // Harm: a move refused while another's save is unanswered keeps saying "Still saving", or holds the board after it.
  // The move is refused at once; the late save is told as not seen after its wait.
  test('a move refused while another save is unanswered says its refusal and holds nothing', () async {
    final source = _SlowSource();
    final slow = ProjectBoard(source, 'demo', unansweredWait: const Duration(milliseconds: 20))..runs.planner = source;
    addTearDown(slow.dispose);
    await pumpEventQueue();
    await slow.move('S1', 'Finished');
    source.refuseNext = const PlanningRefusal('Busy', {}, 'The remote cannot be reached.');

    await slow.move('S2', 'Finished');
    expect(slow.moveProblem, contains('The remote cannot be reached.'), reason: 'refused at once');
    await Future<void>.delayed(const Duration(milliseconds: 100));
    expect(slow.moveProblem, contains('was not seen'), reason: 'the late save was given up');

    expect(slow.moveProblem, contains('The remote cannot be reached.'), reason: 'the refusal is said');
    expect(slow.moveNotice, isNull, reason: 'nothing still says a save runs for the refused move');
    expect(slow.waitsOnItsSave('S2'), isFalse, reason: 'its card is free again');
    expect(slow.holdsMoves, isFalse, reason: 'every other card may move');
    expect(slow.stories.firstWhere((story) => story.id == 'S2').state, isNot('Finished'));
  });

  // Harm: a refused move shows as moved, or a feature the planner lacks stays offered.
  test('every refused save puts the card back where it is reported and says why', () async {
    for (final name in ['WorkNotAllowed', 'Busy', 'NotOffered']) {
      backend.failure = PlanningRefusal(name, {'story': 'StoryOne'}, 'Refused.');
      await board.move('StoryOne', 'Rejected');
      expect(board.pending, isEmpty, reason: name);
      expect(board.moveProblem, contains('Refused.'), reason: name);
      expect(board.cards('Rejected'), isEmpty, reason: name);
      expect(board.unavailableActions.keys, name == 'NotOffered' ? ['SaveMoves'] : isEmpty);
      board.unavailableActions.clear();
    }
  });

  // Harm: a move written only in part hides which issues already moved, so the person moves them again or
  // believes nothing changed.
  test('a partly written move names each issue that moved and its state', () {
    expect(
      planningFailureWords(
        const PlanningRefusal(
          'PartlySaved',
          {
            'pushed': 'porelo-lib',
            'failed': 'porelo-lib',
            'issues': 'AA1=Building,porelo-ai/porelo-lib#12=Review,AB2',
          }, // not-a-citation
          'Part of the move was written.',
        ),
      ),
      'Part of the move was written. Pushed: porelo-lib. Not pushed: porelo-lib. '
      'Moved: AA1 to Building, porelo-ai/porelo-lib#12 to Review, AB2.', // not-a-citation
    );
    expect(
      planningFailureWords(
        const PlanningRefusal('PartlySaved', {'pushed': 'repo', 'failed': 'other'}, 'Partly saved.'),
      ),
      'Partly saved. Pushed: repo. Not pushed: other.',
      reason: 'no issues, no Moved',
    );
    expect(
      planningFailureWords(
        const PlanningRefusal('PartlySaved', {
          'pushed': 'engine',
          'issues': 'engine#7', // not-a-citation
        }, 'engine#7 is saved, but could be lost.'), // not-a-citation
      ),
      'engine#7 is saved, but could be lost.', // not-a-citation
      reason: 'a save of which nothing failed is not told as pushed or moved, so nobody makes it again',
    );
  });

  // Harm: refusal text can conceal or reorder the destination and reason shown to the person.
  test('every refusal word shown strips controls and bidirectional formatting', () {
    for (final error in [
      const PlanningRefusal('Busy', {'detail': 'Wait\u202e\u0000\n\t\u0085here'}),
      const PlanningRefusal('Busy', {}, 'Wait\u202e\u0000\n\t\u0085here'),
      const PlanningRefusal('EnteredOnlyByWork', {'to': 'Wait\u202e\u0000\n\t\u0085here'}),
      const PlanningRefusal('NotYetBuilt', {'method': 'Wait\u202e\u0000\n\t\u0085here'}),
      const PlanningRefusal('Busy\u202e', {
        'tasks': ['Wait\u202e\u0000\n\t\u0085here'],
      }),
    ]) {
      expect(planningFailureWords(error), isNot(matches(RegExp(r'[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]'))));
    }
  });

  // Harm: a move with nothing to warn of waits for a Save that no longer exists, or goes out unpreviewed.
  test('a move with no warning is previewed and saved at once with the digest of its preview', () async {
    await board.move('StoryTwo', 'Rejected');

    expect(backend.previewed, [
      {
        'moves': [
          {'story': 'StoryTwo', 'to': 'Rejected'},
        ],
        'revision': 'initial',
      },
    ]);
    expect(backend.calls, hasLength(1), reason: 'saved once, with no wait');
    expect(backend.digests, [FakePlanningSource.digestAt('initial')], reason: 'the save carries what was shown');
    expect(board.question, isNull);
    expect(board.stories.last.state, 'Rejected');
  });

  // Harm: a story's move carries an issue of another repository along unasked.
  test('a move with a warning sends no save until confirmed, and its cancel sends nothing', () async {
    backend.warnings = [
      {
        'kind': 'ISSUES_ALONG',
        'item': 'StoryOne',
        'from': 'Ready',
        'to': 'Rejected',
        'issues': [
          {'id': 'IssueOne', 'repository': 'other', 'from': 'Ready', 'to': 'Rejected'},
        ],
        'skipped': <String>[],
      },
    ];

    final moving = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    expect(board.question?.warnings.single.issues.single.repository, 'other', reason: 'the person sees it first');
    expect(board.cards('Rejected').map((story) => story.id), ['StoryOne'], reason: 'the card keeps its new place');
    expect(backend.calls, isEmpty, reason: 'nothing is saved before a confirmation');
    board.cancelMove();
    await moving;
    expect(backend.calls, isEmpty, reason: 'a cancel sends nothing');
    expect(board.pending, isEmpty);
    expect(board.cards('Ready').map((story) => story.id), contains('StoryOne'), reason: 'the card goes back');

    final again = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    await board.confirmMove();
    await again;
    expect(backend.calls, hasLength(1), reason: 'a confirmation saves once');
    expect(board.pending, isEmpty);
  });

  // Harm: a move confirmed over its warning without the planner knowing it was confirmed.
  test('a confirmed move over a warning is saved with confirm', () async {
    backend.warnings = [
      {'kind': 'ISSUES_ALONG', 'item': 'StoryTwo', 'from': 'Ready', 'to': 'Rejected', 'issues': <Object>[]},
    ];
    final moving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    await board.confirmMove();
    await moving;
    expect(backend.confirms, [true]);
  });

  /// A run at work on [story] with [tasks].
  RunAtWork running(String story, {List<String> tasks = const ['build'], List<String> offers = const []}) =>
      RunAtWork(story: story, run: 'run-$story', from: 'Ready', to: 'Rejected', tasks: tasks, offers: offers);

  // Harm: a move goes over a story whose tasks work on, or its tasks are stopped, without the person being asked.
  test('a move over running work is asked about, and on yes each run is stopped before the save', () async {
    backend.over = [
      running('StoryTwo', offers: ['o-1']),
      running('StoryOne', tasks: ['read', 'test']),
    ];
    final moving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(board.question?.runs.map((run) => run.story), ['StoryTwo', 'StoryOne']);
    expect(board.question?.stops, isTrue);
    expect(backend.sent, isEmpty, reason: 'nothing is stopped or saved before the person said yes');

    await board.confirmMove();
    await moving;

    expect(backend.sent, [
      'stop StoryTwo run-StoryTwo [build] [o-1]',
      'stop StoryOne run-StoryOne [read, test] []',
      'save StoryTwo',
    ]);
    expect(backend.confirms, [true]);
    for (final batch in backend.stopsFor) {
      expect(
        (batch!.moves.single.toJson(), batch.seen, batch.digest, batch.confirm).toString(),
        ({'story': 'StoryTwo', 'to': 'Rejected'}, backend.seens.single, backend.digests.single, true).toString(),
        reason: 'the stop is made for the very batch saved',
      );
    }
    expect(board.moveProblem, isNull);
  });

  test('a move over running work that is cancelled stops nothing and sends nothing', () async {
    backend.over = [running('StoryTwo')];
    final moving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    board.cancelMove();
    await moving;
    expect(backend.stopsFor, isEmpty);
    expect(backend.sent, isEmpty);
    expect(board.pending, isEmpty);
  });

  // Harm: the planner cannot tell what works on a story, and the move goes out as if nothing did.
  test('a move whose running work could not be asked is not sent, and can be made again', () async {
    for (final failure in <Object>[
      const PlanningRefusal('RecordUnavailable', {}, 'The work record is closed.'),
      const PlanningRefusal('Http404', {}, 'the planner answered HTTP 404'),
      const PlanningUnsupported('no plans'),
    ]) {
      backend.overFailure = failure;
      await board.move('StoryTwo', 'Rejected');
      expect(backend.sent, isEmpty, reason: '$failure');
      expect(board.pending, isEmpty);
      expect(board.question, isNull);
      expect(board.moveProblem, contains('the planner could not tell which tasks work on it. Try again.'));
    }
    backend.overFailure = null;
    await board.move('StoryTwo', 'Rejected');
    expect(backend.sent, ['save StoryTwo'], reason: 'the person tried again');
  });

  // Harm: tasks the person was never shown are stopped, or the move goes out beside a run that still works.
  test('a run that changed since is asked about anew with what works now', () async {
    backend.over = [running('StoryTwo')];
    final moving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    backend.stopFailures['StoryTwo'] = const PlanningRefusal('RunChanged', {'story': 'StoryTwo'});
    backend.over = [
      running('StoryTwo', tasks: ['build', 'read']),
    ];
    await board.confirmMove();
    await pumpEventQueue();
    expect(backend.sent, isEmpty, reason: 'nothing was stopped and nothing saved');
    expect(board.question?.again, isTrue);
    expect(board.question?.runs.single.tasks, ['build', 'read']);

    backend.stopFailures.clear();
    await board.confirmMove();
    await moving;
    expect(backend.sent, ['stop StoryTwo run-StoryTwo [build, read] []', 'save StoryTwo']);
  });

  // Harm: a run is stopped for a move the planner refuses, or the move is sent after its refusal.
  test('a move refused at the stop is shown as refused and is never saved', () async {
    backend.over = [running('StoryTwo')];
    backend.stopFailures['StoryTwo'] = const PlanningRefusal('MoveNotAllowed', {}, 'Its issues are not closed.');
    final moving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    await board.confirmMove();
    await moving;
    expect(backend.sent, isEmpty);
    expect(board.moveProblem, 'StoryTwo was not moved: Its issues are not closed.');
    expect(board.pending, isEmpty);
    expect(board.question, isNull);
  });

  // Harm: the person takes a run for working whose tasks the refused move had already stopped, or may have.
  test('a failure after a stop says which tasks were stopped and which may be', () async {
    backend.over = [running('StoryTwo'), running('StoryOne')];
    backend.stopFailures['StoryOne'] = const PlanningRefusal('TimedOut', {}, 'No answer within 30 s.');
    final moving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    await board.confirmMove();
    await moving;
    expect(backend.sent, ['stop StoryTwo run-StoryTwo [build] []'], reason: 'no save after a stop left open');
    expect(board.moveProblem, contains('did not say whether it stopped the tasks of StoryOne'));
    expect(board.moveProblem, contains('The tasks of StoryTwo were stopped.'));
  });

  // Harm: a second move of the card reaches the planner while its run is being stopped, and the first is saved over it.
  test('a card whose run is being stopped takes no other move until its move is sent', () async {
    backend.over = [running('StoryTwo')];
    backend.stopGate = Completer<void>();
    final moving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    final confirming = board.confirmMove();
    await pumpEventQueue();
    await board.move('StoryTwo', 'Ready');
    expect(backend.previewed, hasLength(1));
    expect(board.moveProblem, contains('being stopped'));
    backend.stopGate!.complete();
    await confirming;
    await moving;
    expect(backend.sent.last, 'save StoryTwo');
  });

  // Harm: a saved move's issue states stay stale until a watch arrives.
  test('a saved move shows the confirmed issues and the computed story states with no read', () async {
    await board.move('StoryOne', 'Rejected');
    expect(backend.calls, [
      {
        'project': 'demo',
        'moves': [
          {'story': 'StoryOne', 'to': 'Rejected'},
        ],
        'revision': 'initial',
      },
    ]);
    expect(board.pending, isEmpty);
    expect(board.stories.first.state, 'Rejected', reason: 'a story closed stands in its closed state');
    expect(board.stories.first.issues.map((issue) => issue.state), [
      'Rejected',
      'Rejected',
    ], reason: 'a rejected story closes each of its open issues');
    expect(board.snapshot!.revision, 'initial:moved');
    expect(backend.workflowReads, 0);
    expect(backend.watches, 1, reason: 'the watch brought the saved board; no stream was opened anew');
  });

  // Harm: a refused second story leaves an earlier story committed by an atomic save.
  test('the stand-in publishes none of a refused story batch', () {
    final source = _fixture();
    expect(
      () => applyPlanningMove(source, {
        'revision': 'initial',
        'moves': [
          {'story': 'StoryOne', 'to': 'Rejected'},
          {'story': 'StoryTwo', 'to': 'Building'},
        ],
      }),
      throwsA(isA<PlanningRefusal>().having((error) => error.parameters['item'], 'refused story', 'StoryTwo')),
    );
    expect((source['stories'] as List<dynamic>).map((story) => story['state']), ['Ready', 'Ready']);
    expect((source['stories'] as List<dynamic>).first['issues'][0]['state'], 'Ready');
    expect(source['revision'], 'initial');
  });

  // Harm: a refused issue batch leaves earlier issue changes published.
  test('move batches remain atomic and take no story into a working state', () {
    final source = _fixture();
    // Building measured, the planner's rule reads the workflow: Elsewhere before it, Review marked after it.
    source['states'] = [
      for (final state in (source['states'] as List<dynamic>).cast<Map<String, dynamic>>())
        {...state, 'measured': state['name'] == 'Building'},
      {'name': 'Review', 'kind': 'REVIEW', 'measured': true},
    ];
    expect(
      () => applyPlanningMove(source, {
        'revision': 'initial',
        'moves': [
          {'issue': 'IssueOne', 'to': 'Rejected'},
          {'issue': 'missing', 'to': 'Rejected'},
        ],
      }),
      throwsA(isA<PlanningRefusal>()),
    );
    expect((source['stories'] as List<dynamic>).first['issues'][0]['state'], 'Ready');
    expect(
      () => applyPlanningMove(source, {
        'revision': 'initial',
        'moves': [
          {'story': (source['stories'] as List<dynamic>).first['id'], 'to': 'Building'},
        ],
      }),
      throwsA(isA<PlanningRefusal>()),
    );
    final result = applyPlanningMove(source, {
      'revision': 'initial',
      'moves': [
        {'issue': 'IssueOne', 'to': 'Rejected'},
      ],
    });
    final story = (result['stories'] as List<dynamic>).first;
    // The story's state is computed by the planner's rule: the rejected issue left out, the other in Elsewhere.
    expect(story['state'], 'Elsewhere');
    expect(story['issues'][0]['state'], 'Rejected');
    expect(story['issues'][1]['state'], 'Elsewhere');
    expect(result['revision'], allOf(isA<String>(), isNotEmpty, isNot(source['revision'])));
  });

  // Harm: a move confirmed on one board saved on another the person never saw.
  test('a save refused as stale reads the board again and asks anew before saving', () async {
    backend.warnings = [
      {'kind': 'ISSUES_ALONG', 'item': 'StoryTwo', 'from': 'Ready', 'to': 'Rejected', 'issues': <Object>[]},
    ];
    final shown = mockItemVersions(backend.data)['StoryTwo'];
    final moving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    backend.data = _retitled(backend.data, 'StoryTwo', 'changed');
    final changed = mockItemVersions(backend.data)['StoryTwo'];
    await board.confirmMove();
    await pumpEventQueue();

    expect(backend.seens.single, {'StoryTwo': shown}, reason: 'the confirmed save went against the board shown');
    expect(board.snapshot!.revision, 'changed', reason: 'the board is read again');
    expect(board.question?.again, isTrue, reason: 'the move is asked about anew');
    expect(backend.previewed.last['revision'], 'changed');
    await board.confirmMove();
    await moving;
    expect(backend.seens.last, {'StoryTwo': changed});
    expect(board.stories.last.state, 'Rejected');
  });

  // Harm: a gesture begun on an older board previewed against the new one.
  test('a preview refused as stale moves nothing and shows the first board of the stream opened anew', () async {
    backend.data = _retitled(backend.data, 'StoryTwo', 'changed');
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(backend.calls, isEmpty);
    expect(board.pending, isEmpty);
    expect(board.moveProblem, contains('Move it again'));
    expect(board.snapshot!.revision, 'changed');
  });

  // Harm: an item the person never saw is saved over with the preview's own version sent as the one seen.
  test('a preview naming a target the board did not show saves nothing and opens the stream anew', () async {
    backend.moreTargets = {'IssueUnseen': 'a' * 64};
    final opened = backend.watches;
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(backend.calls, isEmpty, reason: 'nothing saved');
    expect(board.pending, isEmpty);
    expect(board.moveProblem, contains('Move it again'));
    expect(backend.watches, greaterThan(opened), reason: 'the stream is opened anew for the board');
    expect(board.stories.last.state, 'Ready');
  });

  // Harm: a planner without the preview answered as if the move were made.
  test('a preview the planner does not know moves nothing', () async {
    backend.previewFailure = const PlanningRefusal('Http404', {}, 'the planner answered HTTP 404');
    await board.move('StoryTwo', 'Rejected');
    expect(backend.calls, isEmpty);
    expect(board.pending, isEmpty);
    expect(board.moveProblem, contains('404'));
    expect(board.stories.last.state, 'Ready');
  });

  // Harm: unrecognized or unnamed daemon refusals leave rejected cards marked as moved.
  test('all named and unnamed refusal kinds return the card to its reported column', () async {
    for (final name in ['WorkNotAllowed', 'NoSuchStory', 'AnotherRefusal']) {
      for (final named in [true, false]) {
        backend.failure = mockRefusal('org.fuin.porelo.Tasks1.$name', {
          'detail': 'The daemon refused this save',
          if (named) 'story': 'StoryOne',
        });
        await board.move('StoryOne', 'Rejected');
        expect(board.pending, isEmpty);
        expect(board.cards('Ready').map((story) => story.id), ['StoryOne', 'StoryTwo']);
        expect(board.moveProblem, contains('The daemon refused this save'));
      }
    }
  });

  // Harm: a reload puts a board read beside the stream over the newer one the stream showed, and holds the board on it
  // for good, since the stream tells every revision in order and never an older one again.
  test('a reload takes the board the stream showed last and reads none beside it', () async {
    final streamed = _fixture()..['revision'] = 'streamed';
    (streamed['stories'] as List<dynamic>).first['state'] = 'Elsewhere';
    backend.changes.add(boardRead(streamed));
    await pumpEventQueue();
    await board.reload();
    expect(backend.watches, 1, reason: 'nothing was read beside the stream');
    expect(board.snapshot!.revision, 'streamed');
    expect(board.snapshot!.stories.first.state, 'Elsewhere');
  });

  // Harm: after a stale save, a board of the stream let go of replaces the first board of the stream opened anew, or a
  // board that stream sends after its first is dropped as older, and the board stays behind for good.
  test('a stale save shows the first board of the stream opened anew and each board it streams after', () async {
    backend.listing = Completer<BoardSnapshot>();
    backend.listingStarted = Completer<void>();
    backend.failure = mockRefusal('org.fuin.porelo.Tasks1.ItemChanged', {'detail': 'Board changed'});
    final operation = board.move('StoryOne', 'Rejected');
    await backend.listingStarted!.future;
    backend.changes.add(boardRead(_fixture()..['revision'] = 'let go'));
    backend.listing!.complete(boardRead(_fixture()..['revision'] = 'read'));
    await operation;
    expect(board.snapshot!.revision, 'read', reason: 'the stream let go of shows nothing more');
    final streamed = _fixture()..['revision'] = 'streamed';
    (streamed['stories'] as List<dynamic>).first['state'] = 'Elsewhere';
    backend.changes.add(boardRead(streamed));
    await pumpEventQueue();
    expect(board.snapshot!.revision, 'streamed');
    expect(board.snapshot!.stories.first.state, 'Elsewhere');
  });

  // Harm: a board streamed before the save reached the planner shows the saved move undone.
  for (final shown in [true, false]) {
    test('a board streamed while a save waits loses to the saved board, which the watch '
        '${shown ? 'showed' : 'has yet to show'}', () async {
      backend.shows = shown;
      backend.gate = Completer<void>();
      final operation = board.move('StoryTwo', 'Rejected');
      await pumpEventQueue();
      backend.changes.add(boardRead(_fixture()..['revision'] = 'before the save'));
      backend.gate!.complete();
      await operation;
      if (shown) expect(board.snapshot!.revision, isNot('before the save'));
      expect(
        board.displayedState(board.snapshot!.stories.firstWhere((story) => story.id == 'StoryTwo')),
        'Rejected',
        reason: 'the saved move, shown where it went until the watch shows it',
      );
    });
  }

  // Harm: after a stale save the board shows one streamed before the save over the newer first board of the stream
  // opened anew for it.
  test('a board streamed while a stale save waits loses to the stream opened anew after the refusal', () async {
    backend.failure = mockRefusal('org.fuin.porelo.Tasks1.ItemChanged', {'detail': 'Board changed'});
    backend.gate = Completer<void>();
    final operation = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    backend.changes.add(boardRead(_fixture()..['revision'] = 'before the save'));
    backend.gate!.complete();
    await pumpEventQueue();
    expect(board.snapshot!.revision, 'initial');
    board.cancelMove();
    await operation;
  });

  // Harm: a board streamed earlier but slower to read its workflow replaces a newer one, which the stream never tells
  // again.
  test('a board streamed is not replaced by an earlier one still reading its workflow', () async {
    backend.workflowHeld = Completer<void>();
    (backend.data['states'] as List<dynamic>).add({'name': 'New', 'kind': 'WAITING'});
    final earlier = _fixture()
      ..['revision'] = 'earlier'
      ..['states'] = <Object>[]
      ..['phases'] = <Object>[];
    (earlier['stories'] as List<dynamic>).first['state'] = 'New';
    backend.changes.add(boardRead(earlier));
    await Future<void>.delayed(Duration.zero);
    expect(backend.workflowReads, 1, reason: 'the earlier board reads the workflow it does not know');
    backend.changes.add(boardRead(_fixture()..['revision'] = 'later'));
    await Future<void>.delayed(Duration.zero);
    backend.workflowHeld!.complete();
    await pumpEventQueue();
    expect(board.snapshot!.revision, 'later');
  });

  // Harm: after a stale save the move is asked about anew, or refused in red, although the board now shows it made
  // elsewhere; a board that shows it in neither its source nor its target still refuses it.
  for (final (stands, refused) in [('Rejected', false), ('Elsewhere', true)]) {
    test(
      'a stale save whose board now shows the story in $stands ${refused ? 'refuses' : 'counts'} the move',
      () async {
        backend.failure = mockRefusal('org.fuin.porelo.Tasks1.ItemChanged', {'detail': 'Board changed'});
        backend.listing = Completer<BoardSnapshot>();
        backend.listingStarted = Completer<void>();
        final operation = board.move('StoryOne', 'Rejected');
        await backend.listingStarted!.future;
        final streamed = _fixture()..['revision'] = 'streamed';
        (streamed['stories'] as List<dynamic>).first['state'] = stands;
        // The first board of the stream opened anew after the refusal.
        backend.listing!.complete(boardRead(streamed));
        await operation;
        expect(board.pending, isEmpty, reason: 'the move is settled either way');
        expect(board.question, isNull, reason: 'nothing is asked about a board that moved on');
        if (refused) {
          expect(
            board.moveProblem,
            contains('now stands in Elsewhere'),
            reason: 'a state other than source and target',
          );
        } else {
          expect(board.moveProblem, isNull, reason: 'planning already shows the move made');
          expect(board.moveNotice, contains('Rejected'), reason: 'the quiet notice names where it stands');
        }
        expect(backend.calls, hasLength(1), reason: 'no second save is made');
      },
    );
  }

  // Harm: missing watch fields erase the complete board returned by a successful save.
  test('incomplete and unversioned buffered watches cannot replace a saved reply', () async {
    for (final broken in [
      <String, dynamic>{'revision': 'broken'},
      {..._fixture(), 'revision': ''},
    ]) {
      backend.data = _fixture();
      backend.changes.add(_versioned(backend.data));
      backend.gate = Completer<void>();
      final saved = board.move('StoryOne', 'Rejected');
      await pumpEventQueue();
      backend.changes.add(boardRead(broken));
      backend.gate!.complete();
      await saved;
      expect(board.snapshot!.complete, isTrue);
      expect(board.snapshot!.revision, 'initial:moved');
      expect(board.stories.first.issues.first.state, 'Rejected');
      expect(
        board.stories.first.state,
        'Rejected',
        reason: 'the planner writes the state of a story moved over its issues once confirmed',
      );
    }
  });

  // Harm: discarding every deferred watch loses a real later board after a refusal.
  test('a complete deferred watch newer than the held board is applied', () async {
    backend.gate = Completer<void>();
    backend.failure = mockRefusal('org.fuin.porelo.Tasks1.NoSuchStory', {
      'story': 'StoryOne',
      'detail': 'Story unavailable',
    });
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    final changed = _fixture()..['revision'] = 'changed';
    (changed['stories'] as List<dynamic>).first['state'] = 'Elsewhere';
    backend.changes.add(boardRead(changed));
    backend.gate!.complete();
    await saved;
    expect(board.snapshot!.revision, 'changed');
    expect(board.stories.first.state, 'Elsewhere');
    expect(board.pending, isEmpty);
    expect(board.moveProblem, contains('Story unavailable'));
  });

  // Harm: a move the planner queued and has not written yet is told as saved, or shown where it stood.
  test('a move queued and not written yet shows saving at its destination, and nothing is said saved', () async {
    backend.writes = false;
    await board.move('StoryOne', 'Rejected');
    expect(board.pending.keys, ['StoryOne'], reason: 'its save is out');
    expect(board.movingWords('StoryOne'), 'Saving…');
    expect(board.stories.first.state, 'Ready', reason: 'the board holds what the planner wrote');
    expect(board.cards('Rejected').map((story) => story.id), contains('StoryOne'), reason: 'shown where it goes');
    expect(board.moveProblem, isNull);
    expect(board.moveNotice, isNull);
  });

  // Harm: reconnects during writes lose the only request to restart the watch.
  test('a reconnect while a move is sent restarts its watch at once, and the move still ends', () async {
    backend.gate = Completer<void>();
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    await board.changeProject(backend, 'demo', bound: () => board.runs.planner = backend);
    expect(backend.watches, 2, reason: 'a move holds no reconnect');
    backend.gate!.complete();
    await saved;
    await Future<void>.delayed(Duration.zero);
    backend.changes.add(boardRead(backend.data));
    expect(board.live, isTrue);
    expect(board.stories.first.issues.first.state, 'Rejected');
    expect(
      board.stories.first.state,
      'Rejected',
      reason: 'the planner writes the state of a story moved over its issues once confirmed',
    );
  });

  // Harm: a move of another card waits for the answer to the one before, or the same move again is sent twice.
  test('a move made while another is being sent is sent at once, and the same move again adds nothing', () async {
    backend.gate = Completer<void>();
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    await board.move('StoryOne', 'Rejected');
    expect(backend.calls, hasLength(1), reason: 'the card goes there already');
    final second = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(backend.calls, hasLength(2), reason: 'sent without waiting for the first answer');
    expect(board.pending.keys, ['StoryOne', 'StoryTwo']);
    backend.gate!.complete();
    await saved;
    await second;
    await pumpEventQueue();
    expect(backend.calls, hasLength(2));
  });

  // Harm: two moves that warn at once ask one question over the other, or one of them is lost.
  test('a move whose preview warns while another question stands is asked about in its turn', () async {
    backend.warningsOf = (moves) => [
      for (final move in moves)
        {'kind': 'ISSUES_ALONG', 'item': move.id, 'from': 'Ready', 'to': 'Rejected', 'issues': <Object>[]},
    ];
    await board.move('StoryOne', 'Rejected');
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();

    expect(board.question?.key, 'StoryOne', reason: 'the first question stands');
    expect(board.pending.keys, ['StoryOne', 'StoryTwo'], reason: 'both cards show their moves');
    await board.confirmMove();
    await pumpEventQueue();
    expect(backend.calls, hasLength(1), reason: 'the confirmed move was sent');
    expect(board.question?.key, 'StoryTwo', reason: 'the next one is asked about');
    await board.confirmMove();
    await pumpEventQueue();
    expect(backend.calls, hasLength(2));
    expect(backend.confirms, [true, true], reason: 'each confirmed warning goes with its save');
    expect(board.question, isNull);
  });

  // Harm: planning opened anew keeps a question about a move on a board no longer shown.
  test('planning opened anew drops every question and its move, said', () async {
    backend.warningsOf = (moves) => [
      for (final move in moves)
        {'kind': 'ISSUES_ALONG', 'item': move.id, 'from': 'Ready', 'to': 'Rejected', 'issues': <Object>[]},
    ];
    await board.move('StoryOne', 'Rejected');
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(board.question?.key, 'StoryOne');

    unawaited(board.changeProject(backend, 'demo', bound: () => board.runs.planner = backend));
    await pumpEventQueue();
    expect(board.question, isNull, reason: 'the questions went');
    expect(board.pending, isEmpty, reason: 'their moves went');
    expect(board.moveProblem, contains('opened anew'), reason: 'said');
    expect(backend.calls, isEmpty, reason: 'nothing was saved');
  });

  // Harm: a card moved again while its question stands saves the move the person replaced.
  test('a card moved back while its question stands drops the question and its move', () async {
    backend.warningsOf = (moves) => [
      if (moves.any((move) => move.id == 'StoryTwo'))
        {'kind': 'ISSUES_ALONG', 'item': 'StoryTwo', 'from': 'Ready', 'to': 'Rejected', 'issues': <Object>[]},
    ];
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(board.question?.key, 'StoryTwo');

    await board.move('StoryTwo', 'Ready');
    await pumpEventQueue();
    expect(board.question, isNull, reason: 'the replaced move is not asked about');
    expect(board.pending, isEmpty, reason: 'back where it stands, nothing to save');
    expect(backend.calls, isEmpty);
  });

  // Harm: completing a write after a closed window notifies a disposed model.
  test('late save replies do not notify after disposal', () async {
    backend.gate = Completer<void>();
    var notifications = 0;
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    board.addListener(() {
      notifications++;
    });
    board.dispose();
    disposed = true;
    backend.gate!.complete();
    await saved;
    expect(notifications, 0);
    expect(backend.changes.hasListener, isFalse);
  });

  // Harm: an unfamiliar state kind authorizes an unsupported move.
  test('unknown state kinds and working states are never moved to', () async {
    await board.move('StoryOne', 'Building');
    expect(board.pending, isEmpty);
    expect(board.moveProblem, isNull);
    await board.move('StoryOne', 'Future');
    expect(board.pending, isEmpty);
    expect(backend.previewed, isEmpty);
    expect(backend.calls, isEmpty);
    expect(board.stories.first.state, 'Ready');
  });

  // Harm: the mock shows a story where the daemon never puts it, or without the warning the daemon gives it, so a
  // saved move lands elsewhere than expected.
  test('every open story of the mock board stands where the planner\'s rule puts it, warned as the planner warns', () {
    final board = mockPlanningBoard();
    final states = (board['states'] as List<dynamic>).cast<Map<String, dynamic>>();
    final order = [for (final state in states) state['name'] as String];
    final closed = {
      for (final state in states)
        if (state['kind'] == 'CLOSED') state['name'] as String,
    };
    final rule = PlanningStoryRule.of(states)!;
    final checked = <String>[];
    final breaking = <String>[];
    for (final story in (board['stories'] as List<dynamic>).cast<Map<String, dynamic>>()) {
      final issues = (story['issues'] as List<dynamic>? ?? []).cast<Map<String, dynamic>>();
      final issueStates = [for (final issue in issues) issue['state'] as String];
      // A closed story stays where it was closed, and one with an issue in doubt has no state its issues give.
      if (issues.isEmpty || closed.contains(story['state']) || !issueStates.every(order.contains)) continue;
      final derived = rule.state(issueStates)!;
      checked.add(story['id'] as String);
      if (story['state'] != derived) breaking.add('${story['id']} in ${story['state']}, rule says $derived');
      final behind = rule.behind(derived, [for (final issue in issues) issue['id'] as String], issueStates);
      final warned = [
        for (final warning in (story['warnings'] as List<dynamic>? ?? []).cast<Map<String, dynamic>>())
          if (warning['kind'] == PlanningStoryRule.behindKind) warning['text'],
      ];
      final expected = [if (behind.isNotEmpty) PlanningStoryRule.warning(behind, derived)['text']];
      if (warned.toString() != expected.toString()) breaking.add('${story['id']} warns $warned, rule says $expected');
    }
    expect(checked, [
      'ST72', 'ST14', 'ST15', 'ST291', 'ST292', 'ST23', 'ST27', //
      'ST12', 'ST5', 'ST193', 'ST1', 'ST2', 'ST3', 'ST10', 'ST295',
    ]);
    expect(breaking, isEmpty);
  });

  // Harm: the stand-in closes issues the planner leaves, or leaves open ones the planner closes, so a scenario saves a
  // board the planner never produces.
  test('the stand-in rejects a story with every open issue, whatever state the story reports', () {
    final source = _fixture();
    final story = (source['stories'] as List<dynamic>).first as Map<String, dynamic>;
    story['state'] = 'Elsewhere';
    final result = applyPlanningMove(source, {
      'revision': 'initial',
      'moves': [
        {'story': 'StoryOne', 'to': 'Rejected'},
      ],
      'confirm': true,
    });
    final moved = (result['stories'] as List<dynamic>).first as Map<String, dynamic>;
    expect(result['moved'], ['IssueOne', 'IssueTwo']);
    expect((moved['issues'] as List<dynamic>).map((issue) => issue['state']), ['Rejected', 'Rejected']);
  });

  // Harm: a story's close shown only once the watch brings it, so the person moves it again; or shown closed with its
  // issues the planner has not written.
  test('a story closed stands where it went until the watch shows the save, then as the planner wrote it', () async {
    backend.shows = false;
    await board.move('StoryOne', 'Rejected');
    expect(board.moveProblem, isNull);
    expect(board.pending.keys, ['StoryOne'], reason: 'the watch has not shown the save yet');
    expect(board.displayedState(board.stories.first), 'Rejected');
    backend.changes.add(_versioned(backend.data));
    await pumpEventQueue();
    expect(board.pending, isEmpty, reason: 'the board shows it written');
    expect(board.stories.first.state, 'Rejected', reason: 'the planner holds the close');
    expect(board.stories.first.issues.map((issue) => issue.state), ['Rejected', 'Rejected']);
    expect(backend.watches, 1, reason: 'no stream was opened anew');
  });

  // Harm: a read failing after a made save the watch did not show goes unsaid, or turns off moving for good.
  test(
    'a failed read after a confirmed save the watch did not show says so and leaves moving offered',
    () => fakeAsync((async) {
      final waiting = ProjectBoard(backend, 'demo', readWait: const Duration(milliseconds: 10))..runs.planner = backend;
      addTearDown(waiting.dispose);
      backend.changes.add(_versioned(backend.data));
      turns(async);
      backend.shows = false;
      backend.readFailure = const PlanningRefusal('Unavailable', {}, 'The planner could not read the board.');
      unawaited(waiting.move('StoryTwo', 'Rejected'));
      turns(async);
      expect(waiting.pending.keys, ['StoryTwo'], reason: 'its card waits for the board to show it');
      async.elapse(const Duration(milliseconds: 9));
      expect(waiting.moveProblem, isNull, reason: 'the watch has until the deadline');
      async.elapse(const Duration(milliseconds: 2));
      turns(async);
      expect(waiting.moveProblem, isNotNull);
      expect(waiting.unavailableActions.keys, isNot(contains('SaveMoves')));
    }),
  );

  // Harm: the stand-in closes a story by issues an earlier item of the same batch changed, not by the shown board.
  test('the stand-in closes a story by its open issues on the shown board, before explicit issues', () {
    final result = applyPlanningMove(_fixture(), {
      'revision': 'initial',
      'moves': [
        {'issue': 'IssueOne', 'to': 'Elsewhere'},
        {'story': 'StoryOne', 'to': 'Rejected'},
      ],
      'confirm': true,
    });
    final story = (result['stories'] as List<dynamic>).first as Map<String, dynamic>;
    // IssueOne was open on the shown board, so the close takes it, and its own move of the batch wins.
    expect((story['issues'] as List<dynamic>).map((issue) => issue['state']), ['Elsewhere', 'Rejected']);
  });

  // Harm: the stand-in writes the state of a story that has issues, which the daemon refuses.
  test('the stand-in refuses a story move when an issue stands outside the workflow', () {
    final source = _fixture();
    ((source['stories'] as List<dynamic>).first as Map<String, dynamic>)['issues'] = [
      {'id': 'IssueOne', 'state': 'Gone'},
    ];
    expect(
      () => applyPlanningMove(source, {
        'revision': 'initial',
        'moves': [
          {'story': 'StoryOne', 'to': 'Rejected'},
        ],
      }),
      throwsA(isA<PlanningRefusal>().having((error) => error.name, 'refusal', 'MoveNotAllowed')),
    );
  });

  // Harm: a story reopened moves its closed issues back to work, in the stand-in or on the board.
  test('a story reopened carries none of its closed issues and stands where they hold it', () async {
    Map<String, dynamic> closed() => {
      'states': [
        {'name': 'Ready', 'kind': 'WAITING'},
        {'name': 'Finished', 'kind': 'CLOSED'},
        {'name': 'Rejected', 'kind': 'CLOSED'},
      ],
      'phases': [
        {
          'name': 'Work',
          'states': ['Ready', 'Finished', 'Rejected'],
        },
      ],
      'stories': [
        {
          'id': 'StoryOne',
          'state': 'Finished',
          'issues': [
            {'id': 'IssueOne', 'state': 'Rejected'},
            {'id': 'IssueTwo', 'state': 'Finished'},
          ],
        },
      ],
      'revision': 'closed',
    };
    final result = applyPlanningMove(closed(), {
      'revision': 'closed',
      'moves': [
        {'story': 'StoryOne', 'to': 'Ready'},
      ],
    });
    expect(result['moved'], isEmpty, reason: 'a reopen carries no issue');
    expect(
      ((result['stories'] as List<dynamic>).first as Map<String, dynamic>)['state'],
      'Ready',
      reason: 'all its issues closed, it is held in the last open state',
    );
    backend.data = closed();
    backend.changes.add(_versioned(backend.data));
    await Future<void>.delayed(Duration.zero);
    backend.shows = false;
    await board.move('StoryOne', 'Ready');
    expect(board.pending.keys, ['StoryOne'], reason: 'shown where it goes until the watch shows the save');
    expect(board.stories.first.issues.map((issue) => issue.state), ['Rejected', 'Finished']);
    backend.changes.add(_versioned(backend.data));
    await pumpEventQueue();
    expect(board.stories.first.state, 'Ready', reason: 'the planner\'s board gives where it stands');
  });

  Map<String, dynamic> finishing(String first, {String done = 'Review', String last = 'Review'}) => {
    'states': [
      {'name': 'Ready', 'kind': 'WAITING'},
      {'name': 'Building', 'kind': 'WORKING'},
      {'name': done, 'kind': 'REVIEW'},
      {'name': 'Finished', 'kind': 'CLOSED'},
      {'name': 'Rejected', 'kind': 'CLOSED'},
    ],
    'phases': [
      {
        'name': 'Work',
        'states': ['Ready', 'Building', done, 'Finished', 'Rejected'],
      },
    ],
    'work': [
      wholeWorkRule({
        'state': 'Building',
        'from': ['Ready'],
        'done': done,
      }),
    ],
    'stories': [
      {
        'id': 'StoryOne',
        'state': first,
        'issues': [
          {'id': 'IssueOne', 'state': first},
          {'id': 'IssueTwo', 'state': last},
          {'id': 'IssueThree', 'state': 'Rejected'},
        ],
      },
    ],
    'revision': 'finishing',
  };

  // Harm: the window's tests passing a story closed over open work, which the planner refuses.
  test('the stand-in refuses a story finished while an issue stands before Review, naming it, and moves nothing', () {
    final source = finishing('Ready');
    expect(
      () => applyPlanningMove(source, {
        'revision': 'finishing',
        'moves': [
          {'story': 'StoryOne', 'to': 'Finished'},
        ],
        'confirm': true,
      }),
      throwsA(
        isA<PlanningRefusal>()
            .having((error) => error.name, 'refusal', 'MoveNotAllowed')
            .having((error) => error.parameters['item'], 'the story', 'StoryOne')
            .having((error) => '${error.parameters['reason']}', 'the open issue', contains('IssueOne:Ready'))
            .having((error) => '${error.parameters['reason']}', 'not the one in Review', isNot(contains('IssueTwo'))),
      ),
    );
    final issues = ((source['stories'] as List<dynamic>).first as Map<String, dynamic>)['issues'] as List<dynamic>;
    expect(issues.map((issue) => issue['state']), ['Ready', 'Review', 'Rejected'], reason: 'nothing moves');
  });

  // Prevents a story finished while its issues in the last done state stay open, in the stand-in or on the board.
  for (final done in ['Review', 'Tested']) {
    test(
      'a story finished takes its issues in $done along and the board shows them and the story in Finished',
      () async {
        final result = applyPlanningMove(finishing(done, done: done, last: done), {
          'revision': 'finishing',
          'moves': [
            {'story': 'StoryOne', 'to': 'Finished'},
          ],
        });
        expect(result['moved'], ['IssueOne', 'IssueTwo'], reason: 'the issues in $done finish with the story');
        final story = (result['stories'] as List<dynamic>).first as Map<String, dynamic>;
        expect((story['issues'] as List<dynamic>).map((issue) => issue['state']), ['Finished', 'Finished', 'Rejected']);
        expect(story['state'], 'Finished');

        backend.data = finishing(done, done: done, last: done);
        backend.changes.add(_versioned(backend.data));
        await Future<void>.delayed(Duration.zero);
        backend.shows = false;
        await board.move('StoryOne', 'Finished');
        expect(board.moveProblem, isNull);
        expect(
          board.displayedState(board.stories.first),
          'Finished',
          reason: 'the story stands where it was moved before the watch shows it',
        );
        backend.changes.add(_versioned(backend.data));
        await pumpEventQueue();
        final shown = board.stories.first;
        expect(shown.issues.map((issue) => issue.state), [
          'Finished',
          'Finished',
          'Rejected',
        ], reason: 'the watch shows the issues the planner carried');
        expect(shown.state, 'Finished');
      },
    );
  }

  // Prevents the window's tests finishing an issue that reached Review only through the same batch.
  test('the stand-in judges a story finished on the shown board, so an issue moved to Review beside it is refused', () {
    final source = finishing('Ready');
    expect(
      () => applyPlanningMove(source, {
        'revision': 'finishing',
        'moves': [
          {'issue': 'IssueOne', 'to': 'Review'},
          {'story': 'StoryOne', 'to': 'Finished'},
        ],
        'confirm': true,
      }),
      throwsA(
        isA<PlanningRefusal>()
            .having((error) => error.name, 'refusal', 'MoveNotAllowed')
            .having((error) => '${error.parameters['reason']}', 'the issue as shown', contains('IssueOne:Ready')),
      ),
    );
  });

  /// Two stories that share one issue in Review, as two GitHub stories can hold one sub-issue.
  Map<String, dynamic> sharing() {
    final source = finishing('Review', done: 'Review', last: 'Review');
    source['stories'] = [
      for (final id in ['StoryOne', 'StoryTwo'])
        {
          'id': id,
          'state': 'Review',
          'issues': [
            {'id': 'IssueShared', 'state': 'Review'},
          ],
        },
    ];
    return source;
  }

  // Harm: a window test that sees a shared issue previewed in its old state, or still open under the other story,
  // after a story's finish moved it, which the planner shows moved everywhere.
  test('a story finished over an issue it shares is previewed and saved with the issue finished everywhere', () {
    final moves = {
      'revision': 'finishing',
      'moves': [
        {'story': 'StoryOne', 'to': 'Finished'},
      ],
    };
    final preview = previewPlanningMove(sharing(), moves);
    expect((preview['issues'] as List<dynamic>).map((issue) => (issue['id'], issue['from'], issue['to'])), [
      ('IssueShared', 'Review', 'Finished'),
    ], reason: 'the shared issue previewed as moved');
    final result = applyPlanningMove(sharing(), moves);
    expect(
      (result['stories'] as List<dynamic>).map(
        (story) => ((story['issues'] as List<dynamic>).single as Map<String, dynamic>)['state'],
      ),
      ['Finished', 'Finished'],
      reason: 'the one issue finished under both stories',
    );
  });

  // Harm: a window test that passes a batch the planner refuses: a story finished over a shared issue that the same
  // batch moves back to Ready.
  test('a story finished over a shared issue the batch moves back to Ready is refused as the planner refuses it', () {
    expect(
      () => applyPlanningMove(sharing(), {
        'revision': 'finishing',
        'moves': [
          {'story': 'StoryTwo', 'to': 'Finished'},
          {'issue': 'IssueShared', 'to': 'Ready'},
        ],
        'confirm': true,
      }),
      throwsA(
        isA<PlanningRefusal>()
            .having((error) => error.name, 'refusal', 'MoveNotAllowed')
            .having((error) => error.parameters['item'], 'the story', 'StoryTwo')
            .having((error) => '${error.parameters['reason']}', 'the reopened issue', contains('IssueShared:Ready')),
      ),
    );
  });

  // Prevents the window's tests finishing work under a rejected issue, which the planner refuses.
  for (final rejectedBeside in [false, true]) {
    test('the stand-in refuses a story finished over a Review sub-issue whose parent is rejected'
        '${rejectedBeside ? ' in the same batch' : ''}', () {
      final source = finishing('Review', done: 'Review', last: 'Review');
      final issues = ((source['stories'] as List<dynamic>).first as Map<String, dynamic>)['issues'] as List<dynamic>;
      issues[0]['state'] = rejectedBeside ? 'Review' : 'Rejected';
      issues[1]['parent'] = 'IssueOne';
      expect(
        () => applyPlanningMove(source, {
          'revision': 'finishing',
          'moves': [
            {'story': 'StoryOne', 'to': 'Finished'},
            if (rejectedBeside) {'issue': 'IssueOne', 'to': 'Rejected'},
          ],
          'confirm': true,
        }),
        throwsA(
          isA<PlanningRefusal>()
              .having((error) => error.name, 'refusal', 'MoveNotAllowed')
              .having((error) => error.parameters['item'], 'the story', 'StoryOne')
              .having(
                (error) => '${error.parameters['reason']}',
                'the sub-issue and its parent',
                allOf(contains('IssueTwo'), contains('IssueOne'), contains('Rejected')),
              ),
        ),
      );
    });
  }

  // Harm: a prepared order changes planning state or a reading decision publishes an incorrect story state.
  test('the stand-in leaves an order unstarted and computes a reading decision from issue states', () {
    final board = mockPlanningBoard();
    final published = <String, Map<String, dynamic>>{};
    final work = MockStoryWork((project) => board, (project, changed) => published[project] = changed);
    Map<String, dynamic> story(Map<String, dynamic> board, String id) =>
        (board['stories'] as List<dynamic>).cast<Map<String, dynamic>>().firstWhere((story) => story['id'] == id);
    final order = work('StartStoryWork', {
      'project': 'demo',
      'story': 'ST291',
      'to': 'Reading',
      'mode': 'UNATTENDED',
      'seen': {'ST291': mockItemVersions(board)['ST291']!},
    });
    expect(order['tasks'], isNotEmpty);
    expect(published, isEmpty);
    expect(story(board, 'ST291')['state'], 'Implementing', reason: 'where its issues put it, unchanged by the order');
    final reading = story(board, 'ST1');
    reading['state'] = 'Reading';
    final stopped = (reading['issues'] as List<dynamic>).first as Map<String, dynamic>;
    stopped.addAll({'state': 'Reading', 'readingStopped': true, 'rounds': 2, 'roundsMost': 2});
    work('ResolveIssueReading', {
      'project': 'demo',
      'story': 'ST1',
      'issue': stopped['id'],
      'round': 2,
      'choice': 'REVIEW_ANYWAY',
      'comment': '',
      'seen': {stopped['id'] as String: mockItemVersions(board)[stopped['id']]!},
    });
    expect(story(published['demo']!, 'ST1')['state'], 'Review');
  });

  Issue issueOne() => board.stories.expand((story) => story.issues).firstWhere((issue) => issue.id == 'IssueOne');

  // Harm: a person's move lost without a word, or staged from a state the issue has already left.
  test('a move chosen from a menu built before the issue moved on is refused with its new state', () async {
    final shown = issueOne();
    final moved = _fixture();
    ((moved['stories'] as List).first['issues'] as List).first['state'] = 'Rejected';
    moved['revision'] = 'moved by a task';
    backend.changes.add(boardRead(moved));
    await Future<void>.delayed(Duration.zero);
    await board.moveIssue('IssueOne', 'Elsewhere', reported: shown);
    expect(board.pending, isEmpty, reason: 'nothing is staged from a state the issue has left');
    expect(board.moveProblem, contains('Rejected'), reason: 'the person reads where the issue stands now');
  });

  // Harm: a person's move lost while a save runs.
  test('a move chosen while a save is being sent is sent at once and shown pending', () async {
    backend.gate = Completer<void>();
    final saving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    final moving = board.moveIssue('IssueOne', 'Rejected', reported: issueOne());
    await pumpEventQueue();
    expect(board.pending.keys, contains('issue IssueOne'), reason: 'taken while saving');
    expect(backend.calls, hasLength(2), reason: 'the issue move did not wait for the story\'s answer');
    expect((backend.calls.last['moves'] as List).single['issue'], 'IssueOne');
    backend.gate!.complete();
    await saving;
    await moving;
    await pumpEventQueue();
  });

  // Harm: a person's move lost without a word when its destination is not one the issue may enter.
  test('a move to a state the issue may not enter is refused with words', () async {
    backend.runs.value = _issueOneAtWork;
    await board.moveIssue('IssueOne', 'Building', reported: issueOne());
    expect(board.pending, isEmpty, reason: 'no move goes beside the run that works the issue');
    expect(board.moveProblem, contains('Building'), reason: 'the person reads which destination was refused');
  });

  // Harm: a move asked from a menu that showed an older state staged from the issue's new state.
  test('a move chosen from a menu that showed another state than the board holds now is refused', () async {
    final moved = _fixture();
    ((moved['stories'] as List).first['issues'] as List).first['state'] = 'Rejected';
    moved['revision'] = 'moved by a task';
    backend.changes.add(boardRead(moved));
    await Future<void>.delayed(Duration.zero);
    await board.moveIssue('IssueOne', 'Elsewhere', reported: issueOne(), shown: 'Ready');
    expect(board.pending, isEmpty, reason: 'the menu showed Ready; the issue stands in Rejected');
    expect(board.moveProblem, contains('Rejected'), reason: 'the person reads where the issue stands now');
  });

  // Harm: an issue worked by an agent put into a working state on a stale copy that says it is worked by hand.
  test("whether a move may enter a working state is judged on the board's issue, not the page's copy", () async {
    backend.runs.value = _issueOneAtWork;
    final copy = Issue.fromJson(wholeIssue({'id': 'IssueOne', 'state': 'Ready', 'worker': 'MANUAL'}));
    await board.moveIssue('IssueOne', 'Building', reported: copy);
    expect(board.pending, isEmpty, reason: 'on the board the issue is not worked by hand');
    expect(board.moveProblem, contains('Building'), reason: 'the person reads which destination was refused');
  });

  // Harm: a move staged for an issue that left the board while the menu stood open.
  test('a move for an issue no longer on the board is refused', () async {
    final shown = issueOne();
    final gone = _fixture();
    ((gone['stories'] as List).first['issues'] as List).removeAt(0);
    gone['revision'] = 'issue gone';
    backend.data = gone;
    backend.changes.add(boardRead(gone));
    await Future<void>.delayed(Duration.zero);
    await board.moveIssue('IssueOne', 'Rejected', reported: shown);
    expect(board.pending, isEmpty, reason: 'nothing is staged for an issue the board no longer holds');
    expect(board.moveProblem, isNotNull, reason: 'the person reads why');
  });

  // Harm: the window's tests seeing a story closed by its issues, which only a person's move does on the planner.
  test('the stand-in holds an open story whose issues all close in Review', () {
    final saved = applyPlanningMove(mockPlanningBoard(), {
      'revision': 'design-1',
      'moves': [
        {'issue': 'SL37', 'to': 'Finished'},
        {'issue': 'SL38', 'to': 'Finished'},
      ],
    });
    expect(
      mockPlanningStory(saved, 'ST295')!['state'],
      'Review',
      reason: 'waiting for review until a person closes it',
    );
  });
}

import 'dart:async';

import 'package:fake_async/fake_async.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/porelo_planning.dart';
import 'package:porelo_planning/src/fake/story_state.dart';

import 'support/fake_planning.dart';
import 'support/fake_time.dart';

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
PlanningSnapshot _versioned(Map<String, dynamic> data) =>
    PlanningSnapshot.from({...data, 'stories': mockVersionedStories(data)});

class _Backend extends Fake implements PlanningSource {
  Map<String, dynamic> data = _fixture();
  final changes = StreamController<PlanningSnapshot>.broadcast(sync: true);
  final calls = <Map<String, dynamic>>[];
  final seens = <Map<String, String>>[];

  /// What a save leaves in the store before it answers, as a partly saved one does.
  Map<String, dynamic>? landed;
  String? refusedStory;
  Object? failure;
  Object? readFailure;
  bool confirmed = true;
  Completer<void>? gate;
  Completer<PlanningSnapshot>? listing;
  Completer<void>? listingStarted;
  Map<String, dynamic> Function(Map<String, dynamic>)? reply;
  int workflowReads = 0, storyReads = 0, watches = 0;

  /// Whether a save is shown on the watch before it answers, as the planner shows it.
  bool shows = true;

  /// The revision the last read of the stories answered, at which the issues in no story are read beside it.
  String? _readAt;

  @override
  Future<PlanIssueList> listIssues(String project) async =>
      PlanIssueList.from({'revision': _readAt ?? data['revision'], 'issues': <Object>[]});

  @override
  Stream<PlanningSnapshot> watchStories(String project) {
    watches++;
    return changes.stream;
  }

  @override
  Future<PlanningSnapshot> planningWorkflow(String project) async {
    workflowReads++;
    return PlanningSnapshot.from(data);
  }

  @override
  Future<PlanningSnapshot> stories(String project) async {
    storyReads++;
    if (listing case final waiting?) {
      if (listingStarted case final started? when !started.isCompleted) started.complete();
      final read = await waiting.future;
      _readAt = read.revision;
      return read;
    }
    if (readFailure case final error?) throw error;
    _readAt = data['revision'] as String?;
    return PlanningSnapshot.from({...data, 'stories': mockVersionedStories(data)});
  }

  final previewed = <Map<String, dynamic>>[];
  final digests = <String>[];
  final confirms = <bool>[];
  List<Map<String, dynamic>> warnings = const [];
  Object? previewFailure;

  /// The warnings of a preview by the moves it holds, in place of [warnings] when set.
  List<Map<String, dynamic>> Function(List<PlanningMove>)? warningsOf;

  /// Targets the next previews name beside the moved items, as a planner holding more than the board shows does.
  Map<String, String> moreTargets = const {};

  @override
  Future<PlanningMovePreview> previewMoves(String project, List<PlanningMove> moves) async {
    previewed.add({'moves': moves.map((move) => move.toMap()).toList(), 'revision': data['revision']});
    if (previewFailure case final error?) throw error;
    final versions = mockItemVersions(data);
    return PlanningMovePreview.from({
      'revision': data['revision'],
      'targets': [
        for (final move in moves)
          if (versions[move.id] case final version?) {'id': move.id, 'version': version},
        for (final target in moreTargets.entries) {'id': target.key, 'version': target.value},
      ],
      'digest': FakePlanningSource.digestAt(data['revision']),
      'issues': <Object>[],
      'warnings': warningsOf?.call(moves) ?? warnings,
    });
  }

  @override
  Future<PlanningMoveResult> saveMoves(
    String project,
    List<PlanningMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
  }) async {
    final parameters = {
      'project': project,
      'moves': moves.map((move) => move.toMap()).toList(),
      'revision': data['revision'],
    };
    calls.add(parameters);
    seens.add(seen);
    mockCheckSeen(data, seen, seen.keys);
    digests.add(digest);
    confirms.add(confirm);
    if (gate case final waiting?) await waiting.future;
    if (landed case final partly?) data = partly;
    if (failure case final error?) throw error;
    if (moves.any((move) => move is PlanningStoryMove && move.story == refusedStory)) {
      throw mockRefusal('org.fuin.porelo.Tasks1.WorkNotAllowed', {
        'story': refusedStory,
        'detail': 'Work is still running',
      });
    }
    if (!confirmed) return PlanningMoveResult.from({'revision': data['revision'], 'moved': <String>[]});
    // This stand-in warns only of what a test sets, so it saves as confirmed: a story that would not fit its issues is
    // the stand-in's preview's to warn of, tested on its own.
    data = applyPlanningMove(data, {...parameters, 'confirm': true});
    if (shows) changes.add(_versioned(data));
    final answer = {'revision': data['revision'], 'moved': data['moved']};
    return PlanningMoveResult.from(reply?.call(answer) ?? answer);
  }
}

/// A provider whose first save outlasts the screen's wait: the screen is told `TimedOut`, and the save lands later.
class _SlowSource extends FakePlanningSource {
  _SlowSource() : super(smallBoard());

  bool _timesOut = true;
  (String, List<PlanningMove>, Map<String, String>, String)? _late;

  /// Whether a landed save's board is kept from every watch, as one not streamed yet.
  bool holding = false;

  /// How often the store was written.
  int written = 0;

  /// A refusal the next save answers with, once.
  PlanningRefusal? refuseNext;

  @override
  Future<PlanningMoveResult> saveMoves(
    String project,
    List<PlanningMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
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
    final saved = await super.saveMoves(project, moves, seen, digest: digest, confirm: confirm);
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
  late PlanningBoard board;
  var disposed = false;
  setUp(() async {
    disposed = false;
    backend = _Backend();
    board = PlanningBoard(backend, 'demo');
    backend.changes.add(PlanningSnapshot.from({...backend.data, 'stories': mockVersionedStories(backend.data)}));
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
    final slow = PlanningBoard(source, 'demo');
    addTearDown(slow.dispose);
    await pumpEventQueue();

    await slow.move('S1', 'Finished');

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
    final slow = PlanningBoard(source, 'demo', unansweredWait: const Duration(milliseconds: 1));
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
  // Every other card takes its move, which waits until the late save landed, so it is saved against its board.
  test('while a slow save is unanswered every other card moves, and its own waits for it', () async {
    final source = _SlowSource();
    final slow = PlanningBoard(source, 'demo');
    addTearDown(slow.dispose);
    await pumpEventQueue();
    await slow.move('S1', 'Finished');
    expect(slow.holdsMoves, isFalse, reason: 'a late save holds only its own card');

    await slow.move('S2', 'Finished');
    await pumpEventQueue();

    // It is previewed at once, to be asked about while it waits, and saved only after the late save.
    expect(source.written, 0, reason: 'the second move waits for the late save: nothing of it is saved');
    expect(slow.queuedMoves, ['S2'], reason: 'it was taken');
    expect(slow.displayedState(slow.stories.firstWhere((story) => story.id == 'S2')), 'Finished');
    final previewed = source.previews.length;

    // Shown closed, its card is offered the reopen.
    await slow.move('S1', 'Backlog');

    expect(source.previews, hasLength(previewed), reason: 'the card whose save may still land is not moved again');
    expect(slow.moveProblem, contains('may still land'));
    expect(slow.waitsOnItsSave('S1'), isTrue);
  });

  // Harm: a move refused while another's save is unanswered keeps saying "Still saving", or holds the board after it.
  // The move waits until the late save is told as not seen, then is refused.
  test('a move refused while another save is unanswered says its refusal and holds nothing', () async {
    final source = _SlowSource();
    final slow = PlanningBoard(source, 'demo', unansweredWait: const Duration(milliseconds: 20));
    addTearDown(slow.dispose);
    await pumpEventQueue();
    await slow.move('S1', 'Finished');
    source.refuseNext = const PlanningRefusal('Unreachable', {}, 'The remote cannot be reached.');

    await slow.move('S2', 'Finished');
    expect(slow.queuedMoves, ['S2'], reason: 'it waits for the late save');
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

  // Harm: a partly pushed save hides the store's actual states or loses which repositories failed.
  test('a partly saved move reloads the board and retains its typed refusal', () async {
    backend.landed = applyPlanningMove(backend.data, {
      'revision': 'initial',
      'moves': [
        {'story': 'StoryTwo', 'to': 'Rejected'},
      ],
    })..['revision'] = 'initial';
    backend.failure = const PlanningRefusal('PartlySaved', {'pushed': 'repo', 'failed': 'other'}, 'Partly saved.');
    await board.move('StoryTwo', 'Rejected');
    expect(backend.calls, hasLength(1));
    expect(backend.storyReads, 1);
    expect(board.stories.last.state, 'Rejected');
    expect(board.moveProblem, contains('Partly saved.'));
    expect(board.moveRefusal?.parameters, {'pushed': 'repo', 'failed': 'other'});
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
        'run': null,
        'tasks': <String>[],
        'offers': <String>[],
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

  // Harm: the move's stop ends a task the person was never shown, or a task the save stopped is left running.
  test('a confirmed move over running work stops nothing itself and ends exactly the tasks its save names', () async {
    final ends = _Ends();
    board.taskChanges = ends;
    backend.warnings = [
      {
        'kind': 'RUNNING_WORK',
        'item': 'StoryTwo',
        'from': 'Ready',
        'to': 'Rejected',
        'run': 'run-1',
        'tasks': ['build'],
        'offers': <String>[],
        'issues': <Object>[],
        'skipped': <String>[],
      },
    ];
    backend.reply = (answer) => {
      ...answer,
      'stopped': [
        {
          'story': 'StoryTwo',
          'run': 'run-1',
          'tasks': [
            {'task': 'build', 'containerId': 'box'},
          ],
        },
      ],
    };
    final moving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(board.question, isNotNull, reason: 'the running work is asked about');
    await board.confirmMove();
    await moving;
    expect(backend.calls, hasLength(1), reason: 'the save alone went out; a stop of its own would have failed first');
    expect(backend.confirms, [true], reason: 'the save carries the confirmation that lets it stop the run');
    expect(ends.stopped, ['StoryTwo build@box'], reason: 'exactly the task the save stopped is ended');
    expect(board.moveProblem, isNull);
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
    expect(backend.storyReads, 0, reason: 'the watch brought the saved board');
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
  test('issue batches remain atomic and reject working destinations', () {
    final source = _fixture();
    // Building measured, the planner's rule reads the workflow: Elsewhere before it, Building its review.
    source['states'] = [
      for (final state in (source['states'] as List<dynamic>).cast<Map<String, dynamic>>())
        {...state, 'measured': state['name'] == 'Building'},
    ];
    // A run of its story keeps the working state to the work.
    ((source['stories'] as List<dynamic>).first as Map<String, dynamic>)['work'] = <String, dynamic>{};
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
    for (final parameters in [
      {
        'revision': 'initial',
        'moves': [
          {'issue': 'IssueOne', 'to': 'Building'},
        ],
      },
    ]) {
      expect(() => applyPlanningMove(source, parameters), throwsA(isA<PlanningRefusal>()));
    }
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
  test('a preview refused as stale moves nothing and reads the board again', () async {
    backend.data = _retitled(backend.data, 'StoryTwo', 'changed');
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(backend.calls, isEmpty);
    expect(board.pending, isEmpty);
    expect(board.moveProblem, contains('Move it again'));
    expect(board.snapshot!.revision, 'changed');
  });

  // Harm: an item the person never saw is saved over with the preview's own version sent as the one seen.
  test('a preview naming a target the board did not show saves nothing and reads the board again', () async {
    backend.moreTargets = {'IssueUnseen': 'a' * 64};
    final reads = backend.storyReads;
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(backend.calls, isEmpty, reason: 'nothing saved');
    expect(board.pending, isEmpty);
    expect(board.moveProblem, contains('Move it again'));
    expect(backend.storyReads, greaterThan(reads), reason: 'the board is read again');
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

  // Harm: a read in flight answers a board older than the one streamed meanwhile and holds the board on it for good,
  // since the stream tells every revision in order and never an older one again.
  for (final call in ['reload', 'stale save']) {
    test('a board streamed during a $call wins over the read that was in flight', () async {
      backend.listing = Completer<PlanningSnapshot>();
      backend.listingStarted = Completer<void>();
      if (call == 'stale save') {
        backend.failure = mockRefusal('org.fuin.porelo.Tasks1.ItemChanged', {'detail': 'Board changed'});
      }
      final operation = call == 'reload' ? board.reload() : board.move('StoryOne', 'Rejected');
      await backend.listingStarted!.future;
      final streamed = _fixture()..['revision'] = 'streamed';
      (streamed['stories'] as List<dynamic>).first['state'] = 'Elsewhere';
      backend.changes.add(PlanningSnapshot.from(streamed));
      backend.listing!.complete(PlanningSnapshot.from(_fixture()..['revision'] = 'read'));
      await operation;
      expect(board.snapshot!.revision, 'streamed');
      expect(board.snapshot!.stories.first.state, 'Elsewhere');
    });
  }

  // Harm: a board streamed before the save reached the planner shows the saved move undone.
  for (final shown in [true, false]) {
    test('a board streamed while a save waits loses to the saved board, which the watch '
        '${shown ? 'showed' : 'has yet to show'}', () async {
      backend.shows = shown;
      backend.gate = Completer<void>();
      final operation = board.move('StoryTwo', 'Rejected');
      await pumpEventQueue();
      backend.changes.add(PlanningSnapshot.from(_fixture()..['revision'] = 'before the save'));
      backend.gate!.complete();
      await operation;
      expect(board.snapshot!.revision, isNot('before the save'));
      expect(
        board.snapshot!.stories.firstWhere((story) => story.id == 'StoryTwo').state,
        'Rejected',
        reason: 'the saved move',
      );
    });
  }

  // Harm: after a stale save the board shows one streamed before the save over the newer one read for it.
  test('a board streamed while a stale save waits loses to the read after the refusal', () async {
    backend.failure = mockRefusal('org.fuin.porelo.Tasks1.ItemChanged', {'detail': 'Board changed'});
    backend.gate = Completer<void>();
    final operation = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    backend.changes.add(PlanningSnapshot.from(_fixture()..['revision'] = 'before the save'));
    backend.gate!.complete();
    await pumpEventQueue();
    expect(board.snapshot!.revision, 'initial');
    board.cancelMove();
    await operation;
  });

  // Harm: a board streamed earlier but slower to read its workflow replaces a newer one, which the stream never tells
  // again.
  test('a board streamed during a reload is not replaced by an earlier one still reading its workflow', () async {
    backend.listing = Completer<PlanningSnapshot>();
    backend.listingStarted = Completer<void>();
    final operation = board.reload();
    await backend.listingStarted!.future;
    (backend.data['states'] as List<dynamic>).add({'name': 'New', 'kind': 'WAITING'});
    final earlier = _fixture()
      ..['revision'] = 'earlier'
      ..['states'] = <Object>[]
      ..['phases'] = <Object>[];
    (earlier['stories'] as List<dynamic>).first['state'] = 'New';
    backend.changes.add(PlanningSnapshot.from(earlier));
    backend.changes.add(PlanningSnapshot.from(_fixture()..['revision'] = 'later'));
    await Future<void>.delayed(Duration.zero);
    backend.listing!.complete(PlanningSnapshot.from(_fixture()..['revision'] = 'read'));
    await operation;
    expect(board.snapshot!.revision, 'later');
  });

  // Harm: after a stale save the move is asked about anew, or refused in red, although the board now shows it made
  // elsewhere; a board that shows it in neither its source nor its target still refuses it.
  for (final (stands, refused) in [('Rejected', false), ('Elsewhere', true)]) {
    test(
      'a stale save whose board now shows the story in $stands ${refused ? 'refuses' : 'counts'} the move',
      () async {
        backend.failure = mockRefusal('org.fuin.porelo.Tasks1.ItemChanged', {'detail': 'Board changed'});
        backend.listing = Completer<PlanningSnapshot>();
        backend.listingStarted = Completer<void>();
        final operation = board.move('StoryOne', 'Rejected');
        await backend.listingStarted!.future;
        final streamed = _fixture()..['revision'] = 'streamed';
        (streamed['stories'] as List<dynamic>).first['state'] = stands;
        backend.changes.add(PlanningSnapshot.from(streamed));
        backend.listing!.complete(PlanningSnapshot.from(_fixture()..['revision'] = 'read'));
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
      backend.changes.add(PlanningSnapshot.from(broken));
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
    backend.changes.add(PlanningSnapshot.from(changed));
    backend.gate!.complete();
    await saved;
    expect(board.snapshot!.revision, 'changed');
    expect(board.stories.first.state, 'Elsewhere');
    expect(board.pending, isEmpty);
    expect(board.moveProblem, contains('Story unavailable'));
  });

  // Harm: malformed save answers replace a complete board with missing data.
  test('a move answered incompletely or unversioned keeps the board and says so', () async {
    for (final broken in <Map<String, dynamic> Function(Map<String, dynamic>)>[
      (reply) => {...reply}..remove('moved'),
      (reply) => {...reply, 'revision': ''},
    ]) {
      backend.data = _fixture();
      backend.changes.add(PlanningSnapshot.from(backend.data));
      backend.reply = broken;
      await board.move('StoryOne', 'Rejected');
      expect(board.snapshot!.complete, isTrue);
      expect(board.snapshot!.revision, 'initial');
      expect(board.stories.first.state, 'Ready');
      expect(board.pending, isEmpty);
      expect(board.moveProblem, isNotNull);
    }
  });

  // Harm: a negative confirmation is accepted as a saved board.
  test('a negative move confirmation is told and leaves the card where it is reported', () async {
    backend.confirmed = false;
    await board.move('StoryOne', 'Rejected');
    expect(board.pending, isEmpty);
    expect(board.stories.first.state, 'Ready');
    expect(board.moveProblem, contains('did not confirm'));
    expect(board.cards('Ready').map((story) => story.id), contains('StoryOne'));
  });

  // Harm: reconnects during writes lose the only request to restart the watch.
  test('a reconnect during save restarts its watch after the save finishes', () async {
    backend.gate = Completer<void>();
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    await board.changeProject(backend, 'demo');
    expect(backend.watches, 1);
    backend.gate!.complete();
    await saved;
    await Future<void>.delayed(Duration.zero);
    expect(backend.watches, 2);
    backend.changes.add(PlanningSnapshot.from(backend.data));
    expect(board.live, isTrue);
    expect(board.stories.first.issues.first.state, 'Rejected');
    expect(
      board.stories.first.state,
      'Rejected',
      reason: 'the planner writes the state of a story moved over its issues once confirmed',
    );
  });

  // Harm: a second move of the card being saved goes out beside its save, or a move of another card is lost.
  test('a move made while another is saved is queued, and the same move again adds nothing', () async {
    backend.gate = Completer<void>();
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    await board.move('StoryOne', 'Rejected');
    expect(board.queuedMoves, isEmpty, reason: 'the card goes there already');
    await board.move('StoryTwo', 'Rejected');
    expect(backend.calls, hasLength(1), reason: 'one save is out at a time');
    expect(board.pending.keys, ['StoryOne', 'StoryTwo']);
    expect(board.queuedMoves, ['StoryTwo']);
    backend.gate!.complete();
    await saved;
    await pumpEventQueue();
    expect(backend.calls, hasLength(2), reason: 'the queued move was saved after it');
    expect(board.queuedMoves, isEmpty);
  });

  // Harm: a move made while another saves is asked about only once that save ends, so the person waits on a question
  // the board could ask at once, or answers it about a board that moved on.
  test('a move made while another saves is asked about at once, and saved in its turn without asking again', () async {
    List<Map<String, dynamic>> alongTwo(List<PlanningMove> moves) => [
      if (moves.any((move) => move.id == 'StoryTwo'))
        {'kind': 'ISSUES_ALONG', 'item': 'StoryTwo', 'from': 'Ready', 'to': 'Rejected', 'issues': <Object>[]},
    ];
    backend.warningsOf = alongTwo;
    backend.gate = Completer<void>();
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();

    expect(board.question?.key, 'StoryTwo', reason: 'asked while the first save is out');
    expect(board.question?.queued, isTrue);
    expect(board.question?.warnings.map((warning) => warning.kind), ['ISSUES_ALONG'], reason: 'its own warning');
    expect(
      backend.previewed.any((preview) => (preview['moves'] as List).length == 2),
      isTrue,
      reason: 'previewed with the move out before it',
    );
    await board.confirmMove();
    expect(board.question, isNull);
    expect(backend.calls, hasLength(1), reason: 'nothing of it is saved before the first save ends');

    backend.gate!.complete();
    await saved;
    await pumpEventQueue();
    expect(backend.calls, hasLength(2), reason: 'saved in its turn');
    expect(board.question, isNull, reason: 'without a second question');
    expect(backend.confirms.last, isTrue, reason: 'its confirmed warning goes with the save');
    expect(board.queuedMoves, isEmpty);
  });

  // Harm: a move confirmed while it waited is saved although its save would do harm the person never saw.
  test('a queued move confirmed at once is refused when its save would warn of something new', () async {
    backend.warningsOf = (moves) => const [];
    backend.gate = Completer<void>();
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(board.question, isNull, reason: 'nothing to ask: it warned of nothing');

    backend.warningsOf = (moves) => [
      if (moves.any((move) => move.id == 'StoryTwo'))
        {'kind': 'ISSUES_ALONG', 'item': 'StoryTwo', 'from': 'Ready', 'to': 'Rejected', 'issues': <Object>[]},
    ];
    backend.gate!.complete();
    await saved;
    await pumpEventQueue();

    expect(backend.calls, hasLength(1), reason: 'the queued move is not saved');
    expect(board.refusalOf('StoryTwo'), contains('ISSUES_ALONG'), reason: 'its card says why');
    expect(board.queuedMoves, isEmpty);
  });

  // Harm: a queued move cancelled when asked is saved anyway.
  test('a queued move cancelled when asked at once leaves the queue', () async {
    backend.warningsOf = (moves) => [
      if (moves.any((move) => move.id == 'StoryTwo'))
        {'kind': 'ISSUES_ALONG', 'item': 'StoryTwo', 'from': 'Ready', 'to': 'Rejected', 'issues': <Object>[]},
    ];
    backend.gate = Completer<void>();
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    board.cancelMove();
    expect(board.queuedMoves, isEmpty, reason: 'it left the queue');
    expect(board.pending.keys, ['StoryOne'], reason: 'its card stands where it was');

    backend.gate!.complete();
    await saved;
    await pumpEventQueue();
    expect(backend.calls, hasLength(1), reason: 'only the first move was saved');
  });

  // Harm: planning opened anew while a queued move is asked about early unlocks the board under the save still out,
  // so another move starts beside it.
  test('planning opened anew during an early question drops that move and keeps the save out', () async {
    backend.warningsOf = (moves) => [
      if (moves.any((move) => move.id == 'StoryTwo'))
        {'kind': 'ISSUES_ALONG', 'item': 'StoryTwo', 'from': 'Ready', 'to': 'Rejected', 'issues': <Object>[]},
    ];
    backend.gate = Completer<void>();
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(board.question?.queued, isTrue);

    unawaited(board.changeProject(backend, 'demo'));
    await pumpEventQueue();
    expect(board.question, isNull, reason: 'the question went');
    expect(board.queuedMoves, isEmpty, reason: 'its move left the queue');
    expect(board.saving, isTrue, reason: 'the first save still holds the board');
    expect(board.moveProblem, contains('opened anew'), reason: 'said');

    backend.gate!.complete();
    await saved;
    await pumpEventQueue();
    expect(backend.calls, hasLength(1), reason: 'only the first move was saved');
  });

  // Harm: a card moved again while its early question stands saves the move the person replaced.
  test('a card moved back while its early question stands drops the question and its move', () async {
    backend.warningsOf = (moves) => [
      if (moves.any((move) => move.id == 'StoryTwo'))
        {'kind': 'ISSUES_ALONG', 'item': 'StoryTwo', 'from': 'Ready', 'to': 'Rejected', 'issues': <Object>[]},
    ];
    backend.gate = Completer<void>();
    final saved = board.move('StoryOne', 'Rejected');
    await pumpEventQueue();
    await board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    expect(board.question?.key, 'StoryTwo');

    await board.move('StoryTwo', 'Ready');
    await pumpEventQueue();
    expect(board.question, isNull, reason: 'the replaced move is not asked about');
    expect(board.queuedMoves, isEmpty, reason: 'back where it stands, nothing to save');

    backend.gate!.complete();
    await saved;
    await pumpEventQueue();
    expect(backend.calls, hasLength(1));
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

  // Harm: the board calls a story's close the machine made unconfirmed.
  test('a story\'s close expects every open issue to move with it, and takes them as its confirmation', () async {
    backend.shows = false;
    await board.move('StoryOne', 'Rejected');
    // The watch has not shown the save yet, so the board keeps what the save confirmed.
    expect(board.moveProblem ?? '', isNot(contains('did not confirm')));
    expect(board.pending, isEmpty);
    expect(board.stories.first.state, 'Rejected');
    expect(board.stories.first.issues.map((issue) => issue.state), ['Rejected', 'Rejected']);
  });

  // Harm: a story's close shown only once the watch brings it, so the person moves it again.
  test('a story closed stands in its closed state with its issues closed before the watch shows the save', () async {
    backend.shows = false;
    await board.move('StoryOne', 'Rejected');
    expect(board.pending, isEmpty);
    expect(board.stories.first.issues.map((issue) => issue.state), ['Rejected', 'Rejected']);
    expect(board.stories.first.state, 'Rejected');
    backend.changes.add(_versioned(backend.data));
    await pumpEventQueue();
    expect(board.stories.first.state, 'Rejected', reason: 'the planner holds the close');
    expect(backend.storyReads, 0);
  });

  // Harm: a read failing after a made save the watch did not show goes unsaid, or turns off moving for good.
  test(
    'a failed read after a confirmed save the watch did not show says so and leaves moving offered',
    () => fakeAsync((async) {
      final waiting = PlanningBoard(backend, 'demo', readWait: const Duration(milliseconds: 10));
      addTearDown(waiting.dispose);
      backend.changes.add(_versioned(backend.data));
      turns(async);
      backend.shows = false;
      backend.readFailure = mockRefusal('org.fuin.porelo.Tasks1.NotYetBuilt', {'method': 'ListStories'});
      unawaited(waiting.move('StoryTwo', 'Rejected'));
      turns(async);
      expect(waiting.pending, isEmpty);
      async.elapse(const Duration(milliseconds: 9));
      expect(waiting.moveProblem, isNull, reason: 'the watch has until the deadline');
      async.elapse(const Duration(milliseconds: 2));
      turns(async);
      expect(waiting.moveProblem, isNotNull);
      expect(waiting.unavailableActions.keys, isNot(contains('SaveMoves')));
    }),
  );

  // Harm: a story move the machine did not confirm is told as saved.
  test('an empty answer confirms no move of a story whose issues are unreported or outside the workflow', () async {
    final unreported = _fixture();
    ((unreported['stories'] as List<dynamic>).first as Map<String, dynamic>).remove('issues');
    final unplaced = _fixture();
    ((unplaced['stories'] as List<dynamic>).first as Map<String, dynamic>)['issues'] = [
      {'id': 'IssueOne', 'state': 'Gone'},
    ];
    for (final (index, data) in [unreported, unplaced].indexed) {
      backend.data = {...data, 'revision': 'shown-$index'};
      backend.changes.add(_versioned(backend.data));
      await Future<void>.delayed(Duration.zero);
      backend.confirmed = false;
      await board.move('StoryOne', 'Rejected');
      expect(board.moveProblem, contains('did not confirm'), reason: '$index');
      expect(board.moveNotice, isNull, reason: '$index');
    }
  });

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
    expect(board.pending, isEmpty);
    expect(board.stories.first.issues.map((issue) => issue.state), ['Rejected', 'Finished']);
    backend.changes.add(_versioned(backend.data));
    await pumpEventQueue();
    expect(board.stories.first.state, 'Ready', reason: 'the planner\'s board gives where it stands');
  });

  Map<String, dynamic> finishing(String first, {String done = 'Review', String last = 'Review'}) => {
    'states': [
      {'name': 'Ready', 'kind': 'WAITING'},
      {'name': 'Building', 'kind': 'WORKING'},
      {'name': done, 'kind': 'WAITING'},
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
      {
        'state': 'Building',
        'from': ['Ready'],
        'done': done,
      },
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
        expect(board.moveProblem, isNull, reason: 'the board took the carried issues as the confirmation');
        final shown = board.stories.first;
        expect(shown.issues.map((issue) => issue.state), [
          'Finished',
          'Finished',
          'Rejected',
        ], reason: 'before the watch shows the save');
        expect(shown.state, 'Finished', reason: 'the story stands where it was moved before the watch shows it');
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

  PlanIssue issueOne() => board.stories.expand((story) => story.issues).firstWhere((issue) => issue.id == 'IssueOne');

  // Harm: a person's move lost without a word, or staged from a state the issue has already left.
  test('a move chosen from a menu built before the issue moved on is refused with its new state', () async {
    final shown = issueOne();
    final moved = _fixture();
    ((moved['stories'] as List).first['issues'] as List).first['state'] = 'Rejected';
    moved['revision'] = 'moved by a task';
    backend.changes.add(PlanningSnapshot.from(moved));
    await Future<void>.delayed(Duration.zero);
    await board.moveIssue('IssueOne', 'Elsewhere', reported: shown);
    expect(board.pending, isEmpty, reason: 'nothing is staged from a state the issue has left');
    expect(board.moveProblem, contains('Rejected'), reason: 'the person reads where the issue stands now');
  });

  // Harm: a person's move lost while a save runs.
  test('a move chosen while a save runs is queued and shown pending', () async {
    backend.gate = Completer<void>();
    final saving = board.move('StoryTwo', 'Rejected');
    await pumpEventQueue();
    await board.moveIssue('IssueOne', 'Rejected', reported: issueOne());
    expect(board.pending.keys, contains('issue IssueOne'), reason: 'taken while saving');
    expect(board.queuedMoves, ['issue IssueOne']);
    backend.gate!.complete();
    await saving;
    await pumpEventQueue();
    expect(backend.calls, hasLength(2), reason: 'the issue move was saved after the story\'s save');
    expect((backend.calls.last['moves'] as List).single['issue'], 'IssueOne');
  });

  // Harm: a person's move lost without a word when its destination is not one the issue may enter.
  test('a move to a state the issue may not enter is refused with words', () async {
    await board.moveIssue('IssueOne', 'Building', reported: issueOne());
    expect(board.pending, isEmpty, reason: 'a working state is entered only by an issue worked by hand');
    expect(board.moveProblem, contains('Building'), reason: 'the person reads which destination was refused');
  });

  // Harm: a move asked from a menu that showed an older state staged from the issue's new state.
  test('a move chosen from a menu that showed another state than the board holds now is refused', () async {
    final moved = _fixture();
    ((moved['stories'] as List).first['issues'] as List).first['state'] = 'Rejected';
    moved['revision'] = 'moved by a task';
    backend.changes.add(PlanningSnapshot.from(moved));
    await Future<void>.delayed(Duration.zero);
    await board.moveIssue('IssueOne', 'Elsewhere', reported: issueOne(), shown: 'Ready');
    expect(board.pending, isEmpty, reason: 'the menu showed Ready; the issue stands in Rejected');
    expect(board.moveProblem, contains('Rejected'), reason: 'the person reads where the issue stands now');
  });

  // Harm: an issue worked by an agent put into a working state on a stale copy that says it is worked by hand.
  test("whether a move may enter a working state is judged on the board's issue, not the page's copy", () async {
    final copy = PlanIssue.from({'id': 'IssueOne', 'state': 'Ready', 'worker': 'MANUAL'});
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
    backend.changes.add(PlanningSnapshot.from(gone));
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

/// A window that records which tasks it was asked to end.
class _Ends implements PlanningTaskChanges {
  final stopped = <String>[];

  @override
  String? unavailable(PlanningBoard board, String task) => null;

  @override
  void open(PlanningBoard board, String task) {}

  @override
  Future<void> stop(PlanningSource source, String project, String story, List<PlanningTaskStarted> tasks) async =>
      stopped.addAll([for (final task in tasks) '$story ${task.task}@${task.container}']);

  @override
  Future<void> started(
    PlanningSource source,
    String project,
    String story,
    List<(PlanningTaskOrder, PlanningTaskStarted)> tasks,
  ) async {}
}

import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show IssueList, StoryReply;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/whole_answers.dart';

Future<void> _flush() => Future<void>.delayed(Duration.zero);

class _StrictPlanningBoard extends ProjectBoard {
  _StrictPlanningBoard(super.backend, super.project);

  @override
  void removeListener(void Function() listener) {
    if (disposed) throw StateError('Listener removed from a disposed board');
    super.removeListener(listener);
  }
}

void main() {
  // Harm: the story page stays empty while a busy planner has not answered its detail read.
  test('a story awaiting its first details exposes only its matching board row', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    final pending = Completer<StoryReply>();
    backend.readStory = (_, _) => pending.future;
    final detail = ItemDetail(board, 'ST291', null);
    final missing = ItemDetail(board, 'missing', null);
    addTearDown(() async {
      detail.dispose();
      missing.dispose();
      board.dispose();
      await backend.end();
    });
    final row = board.stories.singleWhere((story) => story.id == 'ST291');

    expect(detail.loading, isTrue, reason: 'the standalone read is held');
    expect(detail.story, isNull, reason: 'no standalone story has been published');
    expect(detail.boardStory, same(row), reason: 'the requested row is already available from the board');
    expect(missing.boardStory, isNull, reason: 'another story must never be substituted for a missing row');

    pending.complete(
      StoryReply.fromJson(
        wholeStoryReply({
          'story': {'id': 'ST291', 'title': 'Latest standalone title'},
        }),
      ),
    );
    await _flush();
    expect(detail.story?.story.title, 'Latest standalone title', reason: 'the completed read replaces the fallback');
    expect(detail.boardStory, isNull, reason: 'the board row is only a fallback during the first read');
  });

  // Harm: completing a request after leaving the screen notifies a disposed model or continues reading.
  test('late replies after disposal cannot publish or start the dependent read', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    final pending = Completer<StoryReply>();
    backend.readStory = (_, _) => pending.future;
    final detail = ItemDetail(board, 'ST291', null);
    final notifications = <String>[];
    detail.addListener(() => notifications.add('changed'));
    detail.dispose();
    pending.complete(
      StoryReply.fromJson(
        wholeStoryReply({
          'story': {'id': 'ST291', 'title': 'Late'},
        }),
      ),
    );
    await _flush();
    expect(notifications, isEmpty);
    expect(detail.story, isNull);
    expect(detail.issues, isNull);
    board.dispose();
    expect(backend.watchers, 0);
    await backend.end();
  });

  // Harm: a slow old snapshot overwrites the newer story after the watch changed.
  test('a newer board replacement invalidates an older detail reply', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    final pending = <Completer<StoryReply>>[];
    backend.readStory = (_, _) {
      final reply = Completer<StoryReply>();
      pending.add(reply);
      return reply.future;
    };
    final detail = ItemDetail(board, 'ST291', null);
    backend.push('demo', mockPlanningBoard());
    await _flush();
    expect(pending, hasLength(2));
    pending.last.complete(
      StoryReply.fromJson(
        wholeStoryReply({
          'story': {'id': 'ST291', 'title': 'New'},
        }),
      ),
    );
    await _flush();
    expect(detail.story!.story.title, 'New');
    pending.first.complete(
      StoryReply.fromJson(
        wholeStoryReply({
          'story': {'id': 'ST291', 'title': 'Old'},
        }),
      ),
    );
    await _flush();
    expect(detail.story!.story.title, 'New');
    expect(detail.problem, isNull);
    expect(detail.issues, isNotNull);
    detail.dispose();
    final afterDispose = <String>[];
    backend.readStory = (_, _) async {
      afterDispose.add('read');
      return StoryReply.fromJson(wholeStoryReply({}));
    };
    backend.push('demo', mockPlanningBoard());
    await _flush();
    expect(afterDispose, isEmpty);
    board.dispose();
    await backend.end();
  });

  // Harm: a reply for another identifier is rendered under the requested breadcrumb.
  test('a mismatched story is refused without publishing it', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    backend.readStory = (_, _) async => StoryReply.fromJson(
      wholeStoryReply({
        'story': {'id': 'other', 'title': 'Wrong'},
      }),
    );
    final detail = ItemDetail(board, 'ST291', null);
    await _flush();
    expect(detail.story, isNull);
    expect(detail.problem, contains('did not return the requested story'));
    expect(detail.loading, isFalse);
    detail.dispose();
    board.dispose();
    await backend.end();
  });
  // Harm: removing a provider leaves detail disposal calling into its released board.
  test('detail disposal does not remove a listener from a disposed board', () async {
    final backend = MockPlanningSource();
    final board = _StrictPlanningBoard(backend, 'demo');
    await _flush();
    final pending = Completer<StoryReply>();
    backend.readStory = (_, _) => pending.future;
    final detail = ItemDetail(board, 'ST291', null);
    final changed = <String>[];
    detail.addListener(() => changed.add('changed'));
    board.dispose();
    expect(detail.dispose, returnsNormally);
    pending.complete(
      StoryReply.fromJson(
        wholeStoryReply({
          'story': {'id': 'ST291'},
        }),
      ),
    );
    await _flush();
    expect(changed, isEmpty);
    expect(backend.watchers, 0);
    await backend.end();
  });

  // Harm: an in-flight issue-list read publishes a new story beside an older list.
  test('a reload publishes its parts together and names a failed issue list', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    final detail = ItemDetail(board, 'ST291', null);
    await _flush();
    final oldTitle = detail.story!.story.title;
    final oldIssues = detail.issues;
    final pending = Completer<IssueList>();
    backend.readIssues = (_, _) => pending.future;
    final replacement = mockPlanningBoard();
    mockPlanningStory(replacement, 'ST291')!['title'] = 'Changed after the watch';
    backend.push('demo', replacement);
    await _flush();
    expect(detail.loading, isTrue);
    expect(detail.story!.story.title, oldTitle);
    expect(detail.issues, same(oldIssues));
    pending.completeError(mockRefusal('WorkNotAllowed', {'detail': 'List locked'}));
    await _flush();
    expect(detail.loading, isFalse);
    expect(detail.story!.story.title, 'Changed after the watch');
    expect(detail.issues, same(oldIssues));
    expect(detail.issuesProblem, 'Issue list: List locked');
    detail.dispose();
    board.dispose();
    await backend.end();
  });

  // Harm: a failed parent hides a successfully read issue or invents an owner.
  test('issue content survives a parent failure and an omitted owner is not inferred', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    backend.partFailures['Story'] = mockRefusal('WorkNotAllowed', {'detail': 'Parent locked'});
    final detail = ItemDetail(board, 'ST291', 'B541');
    await _flush();
    expect(detail.issue!.issue.id, 'B541');
    expect(detail.issue!.issue.link, 'https://example.org/issues/B541');
    expect(detail.story, isNull);
    expect(detail.storyProblem, 'Story: Parent locked');
    mockPlanningStory(backend.boards['demo']!, 'ST291')!['issues'][1]['story'] = null;
    await detail.reload();
    expect(detail.issue!.issue.id, 'B541');
    expect(detail.storyProblem, 'Story: Parent locked');
    expect(detail.story, isNull);
    detail.dispose();
    board.dispose();
    await backend.end();
  });
  // Harm: a failed issue refresh erases the last issue and its owning story.
  test('a failed issue refresh retains the last published issue group', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    final detail = ItemDetail(board, 'ST291', 'B541');
    await _flush();
    final priorIssue = detail.issue, priorStory = detail.story;
    expect(priorIssue, isNotNull);
    expect(priorStory, isNotNull);
    backend.partFailures['Issue'] = mockRefusal('WorkNotAllowed', {'detail': 'Issue locked'});
    await detail.reload();
    expect(detail.issue, same(priorIssue));
    // The story read succeeded, so it replaces its own part; only the failed issue keeps its last answer.
    expect(detail.story!.story.id, priorStory!.story.id);
    expect(detail.storyProblem, isNull);
    expect(detail.issueProblem, 'Issue: Issue locked');
    detail.dispose();
    board.dispose();
    await backend.end();
  });

  // Harm: a story's page stages a move for an issue of another story, which it does not show.
  test('a story page refuses a move for an issue it does not list', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    final detail = ItemDetail(board, 'ST291', null);
    await _flush();
    detail.queueMove('B553', 'Review');
    expect(detail.pendingMoves, isEmpty, reason: 'B553 belongs to ST292, not to the page shown');
    expect(board.pending, isEmpty, reason: 'nothing is staged on the board either');
    expect(detail.moveProblem, contains('B553'), reason: 'the person reads which move was not taken');
    detail.dispose();
    board.dispose();
    await backend.end();
  });

  // Harm: a move on a story's page edits sibling issues, or shows as saved before the planner confirmed it.
  test('one issue moved on its story\'s page is saved at once and shown moved once confirmed', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    final detail = ItemDetail(board, 'ST291', null);
    await _flush();
    final held = Completer<void>();
    backend.moveHeld = held;
    detail.queueMove('B541', 'Review');
    await _flush();
    expect(backend.moveCalls, hasLength(1), reason: 'the move went out without a Save');
    expect(detail.pendingMoves.keys, ['B541']);
    expect(detail.moveUnavailable, isNull, reason: 'a next move waits behind the one out');
    expect(detail.issues!.issues.singleWhere((issue) => issue.id == 'B541').state, 'Implementing');
    held.complete();
    await _flush();
    expect(detail.pendingMoves, isEmpty);
    expect(backend.moveCalls, hasLength(1));
    expect(detail.issues!.issues.singleWhere((issue) => issue.id == 'B541').state, 'Review');
    expect(detail.issues!.issues.singleWhere((issue) => issue.id == 'B540').state, 'Implementing');
    detail.dispose();
    board.dispose();
    await backend.end();
  });

  // Harm: a move made on a board that changed elsewhere overwrites what changed, unseen.
  test('a move on planning that changed elsewhere is not saved and is said so', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    final detail = ItemDetail(board, 'ST291', null);
    await _flush();
    backend.boards['demo']!['revision'] = 'elsewhere';
    final held = [
      for (final story in (backend.boards['demo']!['stories'] as List).cast<Map<String, dynamic>>())
        ...(story['issues'] as List? ?? const []).cast<Map<String, dynamic>>(),
    ].firstWhere((issue) => issue['id'] == 'B541');
    held['title'] = 'Changed elsewhere';
    detail.queueMove('B541', 'Review');
    await _flush();
    expect(backend.moveCalls, isEmpty, reason: 'nothing was saved over the change');
    expect(detail.pendingMoves, isEmpty);
    expect(board.moveProblem, contains('nothing was moved'));
    // The window reads no board beside its stream: the changed board comes as the planner's stream sends it.
    backend.push('demo', backend.boards['demo']!);
    await _flush();
    detail.queueMove('B541', 'Review');
    await _flush();
    expect(backend.moveCalls, hasLength(1), reason: 'moved again on the board the stream brought, it is saved');
    expect(detail.issues!.issues.singleWhere((issue) => issue.id == 'B541').state, 'Review');
    detail.dispose();
    board.dispose();
    await backend.end();
  });

  // Harm: a save finishing after navigation notifies a disposed detail model.
  test('a held save completes without notifying after disposal', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'demo')..runs.planner = backend;
    await _flush();
    final detail = ItemDetail(board, 'ST291', null);
    await _flush();
    final held = Completer<void>();
    backend.moveHeld = held;
    detail.queueMove('B541', 'Review');
    await _flush();
    final changes = <String>[];
    detail.addListener(() => changes.add('changed'));
    detail.dispose();
    held.complete();
    await _flush();
    expect(backend.moveCalls, hasLength(1));
    expect(changes, isEmpty);
    board.dispose();
    await backend.end();
  });
}

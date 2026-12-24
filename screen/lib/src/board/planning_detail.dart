import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue, IssueList, IssueReply, State, Story, StoryReply;

import 'board_attachments.dart';
import 'board_models.dart';
import 'planning_board.dart';

/// Reads one destination from its original board's machine and refreshes on board replacements.
class ItemDetail extends ChangeNotifier {
  /// Begins the reads and observes only this board.
  ItemDetail(this.board, this.storyId, this.issueId) {
    board.addListener(_boardChanged);
    _snapshot = board.snapshot;
    unawaited(reload());
  }

  /// The original provider and project.
  final ProjectBoard board;

  /// The story from which this destination was opened.
  final String storyId;

  /// The issue, or null for a story screen.
  final String? issueId;

  /// The standalone story from the last completed read group.
  StoryReply? story;

  /// The issue list from that same completed read group.
  IssueList? issues;

  /// The standalone issue from that same completed read group.
  IssueReply? issue;

  /// The failure to read the story, with the daemon's words intact.
  String? storyProblem;

  /// The failure to read the issue list.
  String? issuesProblem;

  /// The failure to read the issue.
  String? issueProblem;

  /// All failed parts named explicitly.
  String? get problem {
    final errors = [storyProblem, issuesProblem, issueProblem].whereType<String>().toList();
    return errors.isEmpty ? null : errors.join('\n');
  }

  /// Whether a replacement read group is pending; the last completed group stays readable.
  bool loading = true;

  /// The matching board row while the first standalone story read is pending.
  Story? get boardStory =>
      loading && story == null ? board.stories.where((story) => story.id == storyId).firstOrNull : null;

  /// The issue move in flight on the board.
  Map<String, PendingMove> get pendingMoves => board.pendingIssues;

  /// Why the last move was not made, from the board.
  String? get moveProblem => board.moveProblem;

  /// Confirmation or revision-change feedback.
  String? get moveNotice => board.moveNotice;

  /// Whether the board's move is in flight.
  bool get saving => board.saving;

  /// States that a person may request for [issue], in the configured workflow order.
  List<State> moveStatesOf(Issue issue) =>
      board.states.where((state) => state.name.isNotEmpty && board.issueMayEnter(issue, state)).toList();

  /// Why an issue cannot be moved now.
  ///
  /// A save out holds no move here: a move of an issue whose save is out waits behind it, and the issue's own row says
  /// when its save went unanswered.
  String? get moveUnavailable => loading
      ? 'Waiting for the latest issue details.'
      // A move is saved against the revision shown, also while a Reload opens the watch anew.
      : !board.takesMoves
      ? 'A live planning answer is needed before changing issues.'
      : problem != null
      ? 'The latest planning details could not be read.'
      : issues == null
      ? 'The complete issue list must be read before changing issues.'
      : board.snapshot?.revision.isNotEmpty != true
      ? 'The planning revision was not reported.'
      : null;

  /// Moves one issue at once through the board.
  void queueMove(String id, String to) {
    if (_disposed || board.disposed) return;
    if (moveUnavailable case final why?) return board.refuseMove(id, why);
    final shown = issues?.issues.where((issue) => issue.id == id).firstOrNull;
    if (shown == null) {
      return board.refuseMove(id, "it is not listed on this story's page.");
    }
    unawaited(board.moveIssue(id, to, reported: shown));
  }

  /// The planner's words for the last refused worker change, until the next one is asked.
  String? workerProblem;

  /// Whether a worker change waits for the planner's answer.
  bool workerSaving = false;

  /// Has the planner set who works the issue shown; a refusal stays in [workerProblem].
  Future<void> setWorker(String worker) async {
    final shown = issue?.issue.onBoard;
    if (_disposed || board.disposed || shown == null || workerSaving) return;
    workerSaving = true;
    workerProblem = null;
    notifyListeners();
    final problem = await board.setWorker(shown, worker);
    if (_disposed) return;
    workerSaving = false;
    workerProblem = problem;
    notifyListeners();
  }

  /// The planner's words for the last refused labels change, until the next one is asked.
  String? labelsProblem;

  /// Whether a labels change waits for the planner's answer.
  bool labelsSaving = false;

  /// Has the planner set the topic labels [item] carries, a story's when [story] holds; a refusal stays in
  /// [labelsProblem].
  Future<void> setLabels(String item, List<String> labels, {required bool story}) async {
    if (_disposed || board.disposed || labelsSaving) return;
    labelsSaving = true;
    labelsProblem = null;
    notifyListeners();
    final problem = await board.setLabels(item, labels, story: story);
    if (_disposed) return;
    labelsSaving = false;
    labelsProblem = problem;
    notifyListeners();
  }

  /// The item's attachments with the version they were read with; null before its first read.
  AttachedItem? get attached {
    if (issueId != null) {
      final read = issue?.issue;
      return read == null ? null : (item: read.id, version: read.version, files: read.attachments, story: false);
    }
    final read = story?.story;
    return read == null ? null : (item: read.id, version: read.version, files: read.attachments, story: true);
  }

  BoardSnapshot? _snapshot;
  int _generation = 0;
  bool _disposed = false;

  /// The item's id: the issue's, or the story's on a story's page.
  String get item => issueId ?? storyId;

  /// The writes to the item's attachments the newest read began after.
  int _writes = 0;

  void _boardChanged() {
    if (_disposed) return;
    if (!identical(_snapshot, board.snapshot) || board.attachments.of(item).writes != _writes) {
      _snapshot = board.snapshot;
      unawaited(reload());
    } else {
      notifyListeners();
    }
  }

  Future<void>? _reading;

  /// Waits for the newest read group, including a replacement started by a save's watch update.
  Future<void> reload() async {
    if (_disposed || board.disposed) return;
    var reading = _readParts();
    _reading = reading;
    while (true) {
      await reading;
      if (_disposed || board.disposed) return;
      final latest = _reading;
      if (latest == null || identical(reading, latest)) return;
      reading = latest;
    }
  }

  /// Collects every part before publishing one replacement; a failed reload keeps the last complete publication readable.
  Future<void> _readParts() async {
    if (_disposed || board.disposed) return;
    final generation = ++_generation;
    final attachments = board.attachments.of(item);
    final writes = _writes = attachments.writes;
    bool current() => !_disposed && !board.disposed && generation == _generation;
    loading = true;
    notifyListeners();
    StoryReply? nextStory;
    IssueList? nextIssues;
    IssueReply? nextIssue;
    String? storyError, issuesError, issueError;

    Future<void> readStory(String id) async {
      try {
        if (id.isEmpty) throw const FormatException('The planner did not report a story identifier.');
        final reply = await board.tracker.getStory(board.project, id);
        if (reply.story.id != id) throw const FormatException('The planner did not return the requested story.');
        nextStory = reply;
      } catch (error) {
        storyError = 'Story: ${planningFailureWords(error)}';
      }
    }

    if (issueId case final id?) {
      try {
        if (id.isEmpty) throw const FormatException('The planner did not report an issue identifier.');
        final reply = await board.tracker.getIssue(board.project, id);
        if (reply.issue.id != id) throw const FormatException('The planner did not return the requested issue.');
        nextIssue = reply;
      } catch (error) {
        issueError = 'Issue: ${planningFailureWords(error)}';
      }
      if (!current()) return;
      final owner =
          board.stories.where((story) => story.issues.any((issue) => issue.id == id)).firstOrNull?.id ?? storyId;
      if (owner.isNotEmpty) await readStory(owner);
    } else {
      await readStory(storyId);
      if (!current()) return;
      try {
        nextIssues = await board.tracker.listStoryIssues(board.project, storyId);
      } catch (error) {
        issuesError = 'Issue list: ${planningFailureWords(error)}';
      }
    }
    if (!current()) return;
    if (nextStory != null) story = nextStory;
    if (nextIssues != null) issues = nextIssues;
    if (nextIssue != null) issue = nextIssue;
    if ((issueId == null ? nextStory : nextIssue) != null) attachments.readAfter(writes);
    storyProblem = storyError;
    issuesProblem = issuesError;
    issueProblem = issueError;
    loading = false;
    notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _generation++;
    if (!board.disposed) board.removeListener(_boardChanged);
    super.dispose();
  }
}

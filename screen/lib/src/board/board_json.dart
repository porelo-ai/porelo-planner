import 'package:porelo_contracts_planner/planner.dart'
    show Board, BoardDelta, BrokenAnswer, CorrectionRequest, Issue, NoAnswer;

import '../shared/client.dart';
import '../shared/http/planning_json.dart';
import 'board_models.dart';

/// Reading and checking the board a stream brings, the changes it applies to it and what a correction sends. Everything here
/// is pure, and a failure is a [PlanningRefusal] the screen can show.
abstract final class BoardJson {
  static final _login = RegExp(r'^[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}(?:\[bot\])?$');

  // One word, which a later planner may add to: an unknown one is shown as it came.
  static final _standing = RegExp(r'^[a-zA-Z_-]{1,40}$');

  /// [correction] with each member checked before it leaves the window.
  static CorrectionRequest correction(CorrectionRequest correction) {
    if (correction.story case final story?) PlanningJson.checked('story', story, PlanningJson.storyId);
    if (correction.issue case final issue?) PlanningJson.checked('issue', issue, PlanningJson.issueId);
    if (correction.repository case final repository?) {
      PlanningJson.checked('repository', repository, PlanningJson.projectName);
    }
    PlanningJson.checked('warning', correction.warning, _kindName);
    if (correction.choice case final choice?) PlanningJson.checked('choice', choice, _choiceName);
    return correction;
  }

  /// The answer [call] of the generated client gives; one of another shape is the planner's `BadAnswer` in the words
  /// [said], which tell what the person waits for in vain.
  static Future<T> orSaid<T>(String said, Future<T> call) async {
    try {
      return await call;
    } on BrokenAnswer catch (broken) {
      final place = broken.place ?? '';
      // An answer that is no document at all, or has no revision, is told as every call tells it.
      if (broken.status != null || broken.why != NoAnswer.notTheContract || place.isEmpty || place == 'revision') {
        rethrow;
      }
      throw PlanningRefusal('BadAnswer', const {}, said);
    }
  }

  static final _kindName = RegExp(r'^[A-Z][A-Za-z]{0,63}$');

  static final _choiceName = RegExp(r'^[A-Za-z][A-Za-z0-9 _-]{0,63}$');

  /// Refuses an answer naming an issue's worker other than the description names.
  static void workersNamed(Iterable<Issue> issues) {
    if (issues.any((issue) => !issue.workerKnown)) {
      throw const PlanningRefusal(
        'BadAnswer',
        {},
        'the planner answered an issue\'s worker other than AGENT or MANUAL',
      );
    }
  }

  static final _revision = RegExp(r'^[\x21-\x7e]{1,200}$');

  /// The change a stream's event carries, or null when it cannot be read.
  static BoardDelta? change(Object? json) {
    try {
      return BoardDelta.fromJson(json);
    } on BrokenAnswer {
      return null;
    }
  }

  /// [board] with [delta] applied as the planner's `BoardDelta` says, or null when the delta does not follow the board
  /// at [frame] and its revision. A member the delta leaves out stays, since a change cannot clear one.
  static Board? merged(Board board, int frame, BoardDelta delta) {
    if (delta.frame <= delta.after || delta.after != frame || delta.before != board.revision) return null;
    final stories = _rows(board.stories, delta.stories, delta.removedStories, delta.storyOrder, (story) => story.id);
    final noStory = _rows(board.noStory, delta.noStory, delta.removedIssues, delta.noStoryOrder, (issue) => issue.id);
    if (stories == null || noStory == null) return null;
    return Board(
      revision: delta.revision,
      confirmedAt: delta.confirmedAt ?? board.confirmedAt,
      lookFailure: delta.lookFailure ?? board.lookFailure,
      tracker: delta.tracker ?? board.tracker,
      priorities: delta.priorities ?? board.priorities,
      // No delta carries them: a change of them sends the board whole.
      attachments: board.attachments,
      vaultLocked: delta.vaultLocked ?? board.vaultLocked,
      repositories: delta.repositories ?? board.repositories,
      repositoryWarnings: delta.repositoryWarnings ?? board.repositoryWarnings,
      states: delta.states ?? board.states,
      phases: delta.phases ?? board.phases,
      faults: delta.faults ?? board.faults,
      reasons: delta.reasons ?? board.reasons,
      stories: stories,
      unlisted: delta.unlisted ?? board.unlisted,
      rules: delta.rules ?? board.rules,
      pendingSaves: delta.pendingSaves ?? board.pendingSaves,
      noStory: noStory,
    );
  }

  /// The rows [held] after a change: the rows of each id [given] supplies replace those held, those of each id [gone]
  /// go, and the order is [sequence] where the change gives one; without it the held order stays, a removed id drops
  /// out and a new row follows. Null when [sequence] names a row there is none of.
  static List<T>? _rows<T extends Object>(
    List<T> held,
    List<T> given,
    List<String> gone,
    List<String>? sequence,
    String Function(T row) idOf,
  ) {
    final rows = <String, List<T>>{};
    for (final row in held) {
      (rows[idOf(row)] ??= []).add(row);
    }
    gone.forEach(rows.remove);
    for (final row in given) {
      rows.remove(idOf(row));
    }
    for (final row in given) {
      (rows[idOf(row)] ??= []).add(row);
    }
    final used = Set<T>.identity();
    final result = <T>[];
    bool take(String id) {
      final left = rows[id];
      if (left == null || left.isEmpty) return false;
      final row = left.removeAt(0);
      used.add(row);
      result.add(row);
      return true;
    }

    if (sequence != null) return sequence.every(take) ? result : null;
    for (final row in held) {
      take(idOf(row));
    }
    result.addAll(given.where((row) => !used.contains(row)));
    return result;
  }

  /// The whole board a stream's event carries.
  static Board board(Object? json) {
    if (json is! Map<String, dynamic> || json['revision'] is! String) throw _noRevision;
    try {
      return Board.fromJson(json);
    } on BrokenAnswer catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner streamed a board that cannot be read: $error');
    }
  }

  static const _noRevision = PlanningRefusal('BadAnswer', {}, 'the planner streamed a board without a revision');

  /// [board] as the screen shows it, once what the contract leaves open is checked.
  static BoardSnapshot shown(Board board) {
    if (!_revision.hasMatch(board.revision)) throw _noRevision;
    final snapshot = BoardSnapshot.of(board);
    if (snapshot.tracker == null) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed a board without a tracker it can name');
    }
    // An issue outside the project is named once, and by no id the board holds otherwise.
    final held = {
      for (final story in snapshot.stories) ...[story.id, for (final issue in story.issues) issue.id],
      for (final issue in snapshot.noStory) issue.id,
    };
    final named = <String>{};
    if (snapshot.unlisted.any(
      (issue) =>
          !PlanningJson.issueId.hasMatch(issue.id) ||
          !PlanningJson.projectName.hasMatch(issue.repository) ||
          !issue.id.startsWith('${issue.repository}#') ||
          held.contains(issue.id) ||
          !named.add(issue.id) ||
          issue.authorName.isNotEmpty && !_login.hasMatch(issue.authorName) ||
          issue.authorStanding.isNotEmpty && !_standing.hasMatch(issue.authorStanding),
    )) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed an issue outside the project it cannot name');
    }
    workersNamed([...snapshot.stories.expand((story) => story.issues), ...snapshot.noStory]);
    if (snapshot.repositories.any((name) => !PlanningJson.projectName.hasMatch(name))) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed a board without its repositories');
    }
    return snapshot;
  }
}

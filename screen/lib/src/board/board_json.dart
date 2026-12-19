import '../shared/client.dart';
import '../shared/http/planning_json.dart';
import 'board_models.dart';
import 'move_models.dart';

/// Reading and checking the board a stream brings, the changes it applies to it and a correction's body. Everything here
/// is pure, and a failure is a [PlanningRefusal] the screen can show.
abstract final class BoardJson {
  static final _login = RegExp(r'^[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}(?:\[bot\])?$');

  static const _associations = {
    'OWNER',
    'MEMBER',
    'COLLABORATOR',
    'CONTRIBUTOR',
    'FIRST_TIME_CONTRIBUTOR',
    'FIRST_TIMER',
    'MANNEQUIN',
    'NONE',
  };

  /// The correction's body as the planner reads it, each field checked before it leaves the window.
  static Map<String, dynamic> correction(ItemCorrection correction) => {
    if (correction.story case final story?) 'story': PlanningJson.checked('story', story, PlanningJson.storyId),
    if (correction.issue case final issue?) 'issue': PlanningJson.checked('issue', issue, PlanningJson.issueId),
    if (correction.repository case final repository?)
      'repository': PlanningJson.checked('repository', repository, PlanningJson.projectName),
    'warning': PlanningJson.checked('warning', correction.warning, _kindName),
    if (correction.choice case final choice?) 'choice': PlanningJson.checked('choice', choice, _choiceName),
  };

  /// A batch of moves as a save of it and a stop made for it send it.
  static Map<String, dynamic> batch(MoveBatch batch) => {
    'seen': PlanningJson.seenOf(batch.seen),
    'moves': [for (final move in batch.moves) move.toMap()],
    'digest': batch.digest,
    'confirm': batch.confirm,
  };

  static final _kindName = RegExp(r'^[A-Z][A-Za-z]{0,63}$');

  static final _choiceName = RegExp(r'^[A-Za-z][A-Za-z0-9 _-]{0,63}$');

  /// Refuses an answer naming an issue's worker other than the description names; a planner older than the screen
  /// names none, and its issues are read with their worker unknown.
  static void workersNamed(Iterable<BoardIssue> issues) {
    if (issues.any((issue) => issue.workerMalformed)) {
      throw const PlanningRefusal(
        'BadAnswer',
        {},
        'the planner answered an issue\'s worker other than AGENT or MANUAL',
      );
    }
  }

  static final _revision = RegExp(r'^[\x21-\x7e]{1,200}$');

  /// [board] with [delta] applied as the planner's `BoardDelta` says, or null when the delta is malformed or does not
  /// follow the board at [frame] and its revision.
  static Map<String, dynamic>? merged(Map<String, dynamic> board, int frame, Map<String, dynamic> delta) {
    final after = delta['after'];
    final before = delta['before'];
    final next = delta['frame'];
    if (after is! int || next is! int || next <= after || after != frame || before is! String) return null;
    if (before != board['revision'] || delta['revision'] is! String) return null;
    final stories = _collection(board, delta, 'stories', 'removedStories', 'storyOrder');
    final noStory = _collection(board, delta, 'noStory', 'removedIssues', 'noStoryOrder');
    if (stories == null || noStory == null) return null;
    const patch = {
      'frame',
      'after',
      'before',
      'stories',
      'removedStories',
      'noStory',
      'removedIssues',
      'storyOrder',
      'noStoryOrder',
    };
    return {
      ...board,
      'stories': stories,
      'noStory': noStory,
      for (final entry in delta.entries)
        if (!patch.contains(entry.key)) entry.key: entry.value,
    };
  }

  /// The rows of [member] after [delta]: the rows of each id it supplies replace those held, those of each removed id
  /// go, and the order is the delta's when it gives one; without it the held order stays, a removed id drops out and
  /// a new row follows. Null when the delta is malformed.
  static List<Object?>? _collection(
    Map<String, dynamic> board,
    Map<String, dynamic> delta,
    String member,
    String removed,
    String order,
  ) {
    final held = board[member] ?? const <Object?>[];
    final given = delta[member];
    final gone = delta[removed];
    final sequence = delta[order];
    if (held is! List || given is! List || gone is! List) return null;
    if (sequence != null && (sequence is! List || sequence.any((id) => id is! String))) return null;
    if (gone.any((id) => id is! String)) return null;
    if (given.any((row) => row is! Map || row['id'] is! String)) return null;
    final rows = <String, List<Object?>>{};
    final ids = <String>[];
    for (final row in held) {
      if (row is! Map || row['id'] is! String) return null;
      ids.add(row['id'] as String);
      rows.putIfAbsent(row['id'] as String, () => []).add(row);
    }
    gone.forEach(rows.remove);
    for (final row in given) {
      rows.remove((row as Map)['id']);
    }
    for (final row in given) {
      rows.putIfAbsent((row as Map)['id'] as String, () => []).add(row);
    }
    final used = Set<Object?>.identity();
    final result = <Object?>[];
    void take(String id) {
      final list = rows[id];
      if (list == null || list.isEmpty) return;
      final row = list.removeAt(0);
      used.add(row);
      result.add(row);
    }

    if (sequence is List) {
      for (final id in sequence) {
        if (rows[id as String]?.isEmpty ?? true) return null;
        take(id);
      }
      return result;
    }
    ids.forEach(take);
    for (final row in given) {
      if (!used.contains(row)) result.add(row);
    }
    return result;
  }

  static BoardSnapshot board(Object? json) {
    if (json is! Map<String, dynamic> ||
        json['revision'] is! String ||
        !_revision.hasMatch(json['revision'] as String)) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed a board without a revision');
    }
    final BoardSnapshot snapshot;
    try {
      snapshot = BoardSnapshot.from(json);
    } on Object catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner streamed a board that cannot be read: $error');
    }
    if (!snapshot.complete || !snapshot.noStoryReported) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed an incomplete board');
    }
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
          issue.author.isNotEmpty && !_login.hasMatch(issue.author) ||
          issue.authorAssociation.isNotEmpty && !_associations.contains(issue.authorAssociation),
    )) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed an issue outside the project it cannot name');
    }
    workersNamed([...snapshot.stories.expand((story) => story.issues), ...snapshot.noStory]);
    if (!snapshot.repositoriesReported ||
        snapshot.repositories.any((name) => !PlanningJson.projectName.hasMatch(name))) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed a board without its repositories');
    }
    return snapshot;
  }
}

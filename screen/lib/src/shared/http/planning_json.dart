import 'dart:convert';

import '../client.dart';
import '../../board/board_models.dart';
import '../../board/move_models.dart';
import '../planning_load.dart';

/// Reading and checking what travels between the screen and the planner: the forms of its names, a refusal's body, the
/// board a stream brings and the changes it applies to it. Everything here is pure, and a failure is a
/// [PlanningRefusal] the screen can show.
abstract final class PlanningJson {
  static const _prefix = 'urn:porelo-planner:';

  static final _refusalName = RegExp(r'^[A-Z][A-Za-z]{1,63}$');
  static const _echo = 200;
  static const _parameters = 16;
  static const _key = 64;
  static final projectName = RegExp(r'^[a-z0-9][a-z0-9._-]{0,99}$');
  // An id in the mock mode's form or a tracker's reference within the project, as the description gives them.
  static final storyId = RegExp(r'^(ST[0-9]{1,5}|(?![^#]*\.\.)[a-z0-9][a-z0-9._-]{0,99}#[1-9][0-9]{0,8})$');
  static final issueId = RegExp(
    r'^([A-Z]{1,4}[0-9]{1,5}(\.[0-9]{1,3})?|(?![^#]*\.\.)[a-z0-9][a-z0-9._-]{0,99}#[1-9][0-9]{0,8})$',
  );
  // An issue's or a story's id, as the versions seen name them.
  static final itemId = RegExp('${issueId.pattern}|${storyId.pattern}');
  // A tracker's reference alone, as an issue made outside the project is named.
  static final saveId = RegExp(r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$');
  static final trackerId = RegExp(r'^(?![^#]*\.\.)[a-z0-9][a-z0-9._-]{0,99}#[1-9][0-9]{0,8}$');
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

  static final digestHex = RegExp(r'^[0-9a-f]{64}$');

  /// An item's version as the planner names it: a Git blob id or a SHA-256, in lower-case hexadecimal.
  static final versionId = RegExp(r'^([0-9a-f]{40}|[0-9a-f]{64})$');

  /// The versions seen, each id checked as an issue's or a story's and each version as the planner names one.
  static Map<String, String> seenOf(Map<String, String> seen) => {
    for (final entry in seen.entries) checked('item', entry.key, itemId): checked('version', entry.value, versionId),
  };

  static bool stoppedReadable(Object? stopped) {
    bool text(Object? value) => value is String && value.trim().isNotEmpty;
    return stopped is List &&
        stopped.every(
          (run) =>
              run is Map<String, dynamic> &&
              text(run['story']) &&
              text(run['run']) &&
              run['tasks'] is List &&
              (run['tasks'] as List).every(
                (task) => task is Map<String, dynamic> && text(task['task']) && text(task['containerId']),
              ),
        );
  }

  /// The correction's body as the planner reads it, each field checked before it leaves the window.
  static Map<String, dynamic> correction(ItemCorrection correction) => {
    if (correction.story case final story?) 'story': checked('story', story, storyId),
    if (correction.issue case final issue?) 'issue': checked('issue', issue, issueId),
    if (correction.repository case final repository?) 'repository': checked('repository', repository, projectName),
    'warning': checked('warning', correction.warning, _kindName),
    if (correction.choice case final choice?) 'choice': checked('choice', choice, _choiceName),
  };

  static final _kindName = RegExp(r'^[A-Z][A-Za-z]{0,63}$');
  static final _choiceName = RegExp(r'^[A-Za-z][A-Za-z0-9 _-]{0,63}$');

  /// [label] as a refusal may name it: a label name the tracker could hold, or empty.
  static String labelShown(String label) => _labelName.hasMatch(label) ? label : '';

  static final _labelName = RegExp(
    r'^[^\x00-\x1f\x7f-\x9f\xad\u034f\u061c\u180e\u200b-\u200f\u202a-\u202e\u2060-\u2064\u2066-\u206f\ufeff\u2028\u2029\u{e0000}-\u{e007f}]{1,50}$',
    unicode: true,
  );

  /// A proposal for chosen issues is kept apart from the story's own, so one never stands for the other.
  static String chosen(List<String>? issues) => issues == null ? '' : issues.join(' ');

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

  /// The read a BoardLoading answer names, or null where it names no start.
  static PlanningLoad? loadOf(PlanningRefusal refusal) {
    final parameters = refusal.parameters;
    final since = parameters['since'] is String ? DateTime.tryParse(parameters['since'] as String) : null;
    if (since == null) return null;
    int? count(Object? value) => value is int && value >= 0 ? value : null;
    final from = parameters['from'];
    return PlanningLoad(
      since: since,
      read: count(parameters['read']),
      total: count(parameters['total']),
      place: from is String && from.isNotEmpty && from.length <= 40 ? from : null,
    );
  }

  static bool sameLoad(PlanningLoad load, PlanningLoad? other) =>
      other != null && load.since == other.since && load.read == other.read && load.total == other.total;

  /// The wait a BoardLoading answer's Retry-After names, at least a second and at most [_mostRetry].
  static Duration retryAfter(PlanningRefusal refusal) {
    final seconds = refusal.parameters[retryAfterKey];
    if (seconds is! int || seconds < 1) return const Duration(seconds: 1);
    final wait = Duration(seconds: seconds);
    return wait < _mostRetry ? wait : _mostRetry;
  }

  /// The longest wait a Retry-After is followed for; the stream tells a read more often than that.
  static const _mostRetry = Duration(seconds: 10);

  /// The key a refusal's Retry-After is kept under among its parameters, one the planner's parameters never use.
  static const retryAfterKey = '_retryAfter';

  static String checked(String what, String value, RegExp pattern) {
    if (!pattern.hasMatch(value)) {
      throw PlanningRefusal('InvalidName', {what: value}, 'the $what name is not a valid name');
    }
    return value;
  }

  static PlanningRefusal? problem(Map<String, dynamic>? json) {
    final type = json?['type'];
    if (json == null || type is! String || !type.startsWith(_prefix)) {
      return null;
    }
    final name = type.substring(_prefix.length);
    if (!_refusalName.hasMatch(name)) return null;
    final parameters = <String, dynamic>{};
    if (json['parameters'] case final Map<String, dynamic> sent) {
      for (final entry in sent.entries) {
        if (entry.key.length > _key || parameters.length == _parameters) continue;
        final value = entry.value;
        if (entry.key == 'directory') {
          // A directory is kept whole or not at all: a shortened path would name another one.
          if (value is String && planningDirectory(value)) parameters['directory'] = value;
        } else if (entry.key == 'checks' && value is List<Object?>) {
          // A draft not ready names each open check, as getDraft names it; only the members a check has are kept.
          parameters['checks'] = List<Map<String, dynamic>>.unmodifiable([
            for (final check in value.take(3000))
              if (check is Map<String, dynamic>)
                <String, dynamic>{
                  for (final key in const ['kind', 'issue', 'names'])
                    if (check[key] case final String text) key: bounded(text),
                  if (check['settles'] case final List<Object?> settles)
                    'settles': [
                      for (final settle in settles.take(3))
                        if (settle is String) bounded(settle),
                    ],
                },
          ]);
        } else if (value is String) {
          parameters[entry.key] = bounded(value);
        } else if (value is int && value >= 0 && value <= 2147483647) {
          parameters[entry.key] = value;
        } else if (value is List && value.every((item) => item is String)) {
          parameters[entry.key] = List<String>.unmodifiable(value.take(200).cast<String>().map(bounded));
        }
      }
    }
    final detail = json['detail'] is String ? bounded(json['detail'] as String) : '';
    return PlanningRefusal(name, Map.unmodifiable(parameters), detail, name == 'NotOffered');
  }

  static Map<String, dynamic>? object(List<int> bytes) {
    try {
      final json = jsonDecode(utf8.decode(bytes));
      return json is Map<String, dynamic> ? json : null;
    } on FormatException {
      return null;
    }
  }

  static String text(List<int> bytes) =>
      utf8.decode(bytes.take(_echo).toList(), allowMalformed: true).replaceAll(RegExp(r'[\x00-\x1f\x7f]'), ' ');

  static String bounded(String text) => text.length <= 1000 ? text : '${text.substring(0, 1000)}...';

  // A revision travels back in the Last-Event-ID header, so it must be a short header value.
  static final _revision = RegExp(r'^[\x21-\x7e]{1,200}$');

  // A problem's name as the planner names a refusal: a plain name, never words.
  static final problemName = RegExp(r'^[A-Z][A-Za-z0-9]{0,63}$');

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
          !issueId.hasMatch(issue.id) ||
          !projectName.hasMatch(issue.repository) ||
          !issue.id.startsWith('${issue.repository}#') ||
          held.contains(issue.id) ||
          !named.add(issue.id) ||
          issue.author.isNotEmpty && !_login.hasMatch(issue.author) ||
          issue.authorAssociation.isNotEmpty && !_associations.contains(issue.authorAssociation),
    )) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed an issue outside the project it cannot name');
    }
    workersNamed([...snapshot.stories.expand((story) => story.issues), ...snapshot.noStory]);
    if (!snapshot.repositoriesReported || snapshot.repositories.any((name) => !projectName.hasMatch(name))) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner streamed a board without its repositories');
    }
    return snapshot;
  }
}

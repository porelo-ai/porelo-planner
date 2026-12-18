/// What a person changes on the board - moves, corrections, a new issue - and what the planner answers to it.
library;

import 'package:flutter/foundation.dart' show immutable;

import '../shared/reading.dart';
import 'board_models.dart';
import 'held_models.dart';

/// One destination in an atomic planning save.
sealed class BoardMove {
  /// Allows story and issue destinations in the same reviewed batch.
  const BoardMove();

  /// The work identifier.
  String get id;

  /// The requested state.
  String get to;

  /// The person's one sentence why the item is closed, sent only on a move into a closed state; null for none.
  String? get reason;

  /// This move with [reason], or with none for null or a blank one.
  BoardMove withReason(String? reason);

  /// The wire fields identifying the kind of work.
  Map<String, dynamic> toMap();
}

/// The reason as it is sent: trimmed, and none when blank.
String? planningReason(String? reason) {
  final trimmed = reason?.trim() ?? '';
  return trimmed.isEmpty ? null : trimmed;
}

/// The most characters, counted as Unicode code points after trimming, a move's reason holds.
const planningMostReason = 280;

/// The planner's words refusing [reason]'s text, or null when it may be sent: at most [planningMostReason] code points
/// after trimming, and no character the planner refuses.
///
/// The planner refuses by Unicode category: control, format, surrogate, unassigned and private-use characters and
/// line and paragraph separators, and U+115F, U+2800 and U+3164, which show as blank. Dart has no category table, so
/// the screen knows the format characters by their list, and of the unassigned ones only the noncharacters; the
/// planner's refusal names the rest.
String? planningReasonRefusal(String reason) {
  final trimmed = reason.trim();
  if (trimmed.runes.length > planningMostReason) return 'A reason holds at most $planningMostReason characters.';
  if (trimmed.runes.any(planningReasonRefuses)) {
    return 'A reason holds no control, format, line or paragraph separator, private, unassigned or blank-looking '
        'character.';
  }
  return null;
}

/// Whether a reason may not hold the code point [c], as far as the screen can tell; see [planningReasonRefusal].
bool planningReasonRefuses(int c) =>
    c < 0x20 ||
    (c >= 0x7F && c <= 0x9F) ||
    // Format characters.
    c == 0x00AD ||
    (c >= 0x0600 && c <= 0x0605) ||
    c == 0x061C ||
    c == 0x06DD ||
    c == 0x070F ||
    c == 0x0890 ||
    c == 0x0891 ||
    c == 0x08E2 ||
    c == 0x180E ||
    (c >= 0x200B && c <= 0x200F) ||
    (c >= 0x202A && c <= 0x202E) ||
    (c >= 0x2060 && c <= 0x2064) ||
    (c >= 0x2066 && c <= 0x206F) ||
    c == 0xFEFF ||
    (c >= 0xFFF9 && c <= 0xFFFB) ||
    c == 0x110BD ||
    c == 0x110CD ||
    (c >= 0x13430 && c <= 0x1343F) ||
    (c >= 0x1BCA0 && c <= 0x1BCA3) ||
    (c >= 0x1D173 && c <= 0x1D17A) ||
    c == 0xE0001 ||
    (c >= 0xE0020 && c <= 0xE007F) ||
    // Surrogates, private use and the noncharacters.
    (c >= 0xD800 && c <= 0xF8FF) ||
    c >= 0xF0000 ||
    (c >= 0xFDD0 && c <= 0xFDEF) ||
    (c & 0xFFFE) == 0xFFFE ||
    // Line and paragraph separators, and the characters that show as blank.
    c == 0x2028 ||
    c == 0x2029 ||
    c == 0x115F ||
    c == 0x2800 ||
    c == 0x3164;

/// One story destination in an atomic board save.
class StoryMove extends BoardMove {
  /// Keeps the daemon's story identifier and destination: a closed state closes it, an open one reopens it.
  const StoryMove(this.story, this.to, {this.reason});

  @override
  final String? reason;

  @override
  StoryMove withReason(String? reason) => StoryMove(story, to, reason: planningReason(reason));

  /// The story to move.
  final String story;

  /// The requested state.
  @override
  /// The to reported by the daemon.
  final String to;

  @override
  /// The reported value presented to the window.
  String get id => story;

  /// The wire fields.
  @override
  /// Serializes the complete record with its stable identity.
  Map<String, dynamic> toMap() => {'story': story, 'to': to, 'reason': ?planningReason(reason)};
}

/// One issue destination sent as part of an atomic issue move.
class IssueMove extends BoardMove {
  /// Keeps the daemon's issue identifier and destination.
  const IssueMove(this.issue, this.to, {this.reason});

  @override
  final String? reason;

  @override
  IssueMove withReason(String? reason) => IssueMove(issue, to, reason: planningReason(reason));

  /// The issue to move.
  final String issue;

  /// The destination state.
  @override
  /// The to reported by the daemon.
  final String to;

  @override
  /// The reported value presented to the window.
  String get id => issue;

  /// The wire fields.
  @override
  /// Serializes the complete record with its stable identity.
  Map<String, dynamic> toMap() => {'issue': issue, 'to': to, 'reason': ?planningReason(reason)};
}

/// The planner's answer to a batch of moves taken into the project's queue: the save's id, every item it moves, each
/// once, and every run a confirmed batch stopped before it was queued.
class SaveQueued {
  /// Reads the fields the planner sends.
  SaveQueued.from(Map<String, dynamic> map)
    : save = map['save'] is String ? map['save'] as String : null,
      items = [
        if (map['items'] case final List<dynamic> items)
          for (final item in items.whereType<Map<String, dynamic>>())
            (id: readText(item, 'id'), state: readText(item, 'state')),
      ],
      stopped = readRecords(map['stopped'], StoppedRun.from);

  /// The queued save, which the board's pending saves and held saves name; absent when the save changes nothing and
  /// every item is UNCHANGED.
  final String? save;

  /// Each item the save moves, with its state in the queue.
  final List<({String id, String state})> items;

  /// Each run a confirmed save stopped, whose tasks the window ends; empty when it stopped none.
  final List<StoppedRun> stopped;
}

/// A save of the planner's queue not yet ended: QUEUED while it waits, SAVING while it is written, with what it
/// changes in the lines a held save carries, each naming its item as its target.
class PendingSave {
  /// Reads the fields the planner reports.
  PendingSave.from(Map<String, dynamic> map)
    : id = readText(map, 'id'),
      state = readText(map, 'state'),
      changes = readRecords(map['changes'], HeldChange.from);

  /// The save's id.
  final String id;

  /// QUEUED or SAVING.
  final String state;

  /// What it changes.
  final List<HeldChange> changes;
}

/// A run a confirmed save of moves stopped, with each task at work the window must end.
class StoppedRun {
  /// Reads one entry of a save's answer.
  StoppedRun.from(Map<String, dynamic> map)
    : story = readText(map, 'story'),
      run = readText(map, 'run'),
      tasks = [
        if (map['tasks'] case final List<dynamic> tasks)
          for (final task in tasks.whereType<Map<String, dynamic>>())
            (task: readText(task, 'task'), container: readText(task, 'containerId')),
      ];

  /// The run's story.
  final String story;

  /// The run's id.
  final String run;

  /// Each task at work, with the container it runs in.
  final List<({String task, String container})> tasks;
}

/// The correction of one warning on exactly one story, one issue or one repository, with the person's choice.
@immutable
class ItemCorrection {
  /// Takes the item or repository, the warning's kind and the choice; exactly one of [story], [issue] and
  /// [repository] is given, and [choice] is left out only for a correction that offers none.
  const ItemCorrection({required this.warning, this.choice, this.story, this.issue, this.repository})
    : assert(
        (story == null ? 0 : 1) + (issue == null ? 0 : 1) + (repository == null ? 0 : 1) == 1,
        'exactly one story, one issue or one repository',
      );

  /// The story it corrects, or null.
  final String? story;

  /// The issue it corrects, or null.
  final String? issue;

  /// The repository it corrects, or null.
  final String? repository;

  /// The kind of the warning it sets right.
  final String warning;

  /// The value picked among the correction's choices, or null for one that offers none.
  final String? choice;

  /// The id of the item, or the name of the repository, it corrects.
  String get id => story ?? issue ?? repository!;

  /// The correction as the planner reads it.
  Map<String, dynamic> toMap() => {
    'story': ?story,
    'issue': ?issue,
    'repository': ?repository,
    'warning': warning,
    'choice': ?choice,
  };
}

/// What a correction would write, answered before it is saved, with the digest its save sends back.
class CorrectionPreview {
  /// Takes a preview's parts.
  const CorrectionPreview({
    required this.revision,
    required this.digest,
    required this.from,
    required this.to,
    this.story,
    this.issue,
    this.repository,
    this.warning = '',
    this.targets = const {},
    this.calls = const [],
  });

  /// Reads a preview as the planner answers it.
  CorrectionPreview.from(Map<String, dynamic> map)
    : revision = readText(map, 'revision'),
      digest = readText(map, 'digest'),
      from = readText(map, 'from'),
      to = readText(map, 'to'),
      story = map['story'] is String ? map['story'] as String : null,
      issue = map['issue'] is String ? map['issue'] as String : null,
      repository = map['repository'] is String ? map['repository'] as String : null,
      warning = readText(map, 'warning'),
      targets = planningTargets(map['targets']) ?? const {},
      calls = LabelCall.readAll(map['calls']) ?? const [];

  /// The revision the preview was read at.
  final String revision;

  /// What the save sends back, so it saves only what was shown.
  final String digest;

  /// The value now, empty when none is told, and the one it is written with.
  final String from, to;

  /// The story, the issue or the repository it sets right, the others null, as the planner names them.
  final String? story, issue, repository;

  /// The kind of the warning it sets right, as the planner names it.
  final String warning;

  /// Every item the correction changes with the version it stands at, by id; the save sends them back as seen.
  final Map<String, String> targets;

  /// Every call a repository's Labels makes on its forge, in its order; empty for every other kind.
  final List<LabelCall> calls;

  /// Whether it previews exactly [correction]: its item or repository, its warning and its choice, none for a
  /// repository's Labels.
  bool answers(ItemCorrection correction) =>
      story == correction.story &&
      issue == correction.issue &&
      repository == correction.repository &&
      warning == correction.warning &&
      to == (correction.choice ?? '');
}

/// The board's revision after a correction was saved; a correction writes no state, so it stops no run.
class CorrectionSaved {
  /// Reads the planner's answer.
  CorrectionSaved.from(Map<String, dynamic> map) : revision = readText(map, 'revision');

  /// The revision after the save.
  final String revision;
}

/// An issue a move carries, or one a warning names, with its state now and after the move.
class MovedIssue {
  /// Takes what the planner answered.
  const MovedIssue(this.id, this.repository, this.from, this.to);

  /// Reads one entry of a preview.
  MovedIssue.from(Map<String, dynamic> map)
    : id = readText(map, 'id'),
      repository = readText(map, 'repository'),
      from = readText(map, 'from'),
      to = readText(map, 'to');

  /// The issue's id.
  final String id;

  /// The repository that holds it.
  final String repository;

  /// Its state now.
  final String from;

  /// Its state after the move.
  final String to;
}

/// One harm a move can do, which the person confirms or cancels before it is saved.
class MoveWarning {
  /// Takes a warning's parts; [local] marks one the window adds of its own knowledge, which no digest covers.
  const MoveWarning(
    this.kind,
    this.item, {
    this.from = '',
    this.to = '',
    this.run,
    this.tasks = const [],
    this.offers = const [],
    this.issues = const [],
    this.skipped = const [],
    this.local = false,
  });

  /// Reads one warning of a preview.
  MoveWarning.from(Map<String, dynamic> map)
    : kind = readText(map, 'kind'),
      item = readText(map, 'item'),
      from = readText(map, 'from'),
      to = readText(map, 'to'),
      run = map['run'] is String ? map['run'] as String : null,
      tasks = readStrings(map['tasks']),
      offers = readStrings(map['offers']),
      issues = [
        if (map['issues'] case final List<dynamic> issues)
          for (final issue in issues.whereType<Map<String, dynamic>>()) MovedIssue.from(issue),
      ],
      skipped = readStrings(map['skipped']),
      local = false;

  /// Running agent tasks a stop ends before the move.
  static const runningWork = 'RUNNING_WORK';

  /// Issues a story's move carries along from a working state or another repository.
  static const issuesAlong = 'ISSUES_ALONG';

  /// A move forward past waiting states.
  static const skipsStates = 'SKIPS_STATES';

  /// The kind, one of the constants above; another is shown as it is named.
  final String kind;

  /// The story or issue it is about.
  final String item;

  /// The item's state now.
  final String from;

  /// The state the move sets.
  final String to;

  /// The run whose tasks [runningWork] names, or null.
  final String? run;

  /// The tasks at work a stop ends.
  final List<String> tasks;

  /// The offers not yet started a stop voids.
  final List<String> offers;

  /// The issues it names.
  final List<MovedIssue> issues;

  /// The waiting states a move forward passes.
  final List<String> skipped;

  /// Whether the window added it of its own knowledge.
  final bool local;
}

/// What a move would do, answered before it is saved, with the digest its save sends back.
class MovePreview {
  /// Takes a preview's parts.
  const MovePreview({
    required this.revision,
    required this.digest,
    this.targets = const {},
    this.issues = const [],
    this.stories = const {},
    this.warnings = const [],
  });

  /// Reads a preview as the planner answers it.
  MovePreview.from(Map<String, dynamic> map)
    : revision = readText(map, 'revision'),
      digest = readText(map, 'digest'),
      targets = planningTargets(map['targets']) ?? const {},
      issues = [
        if (map['issues'] case final List<dynamic> issues)
          for (final issue in issues.whereType<Map<String, dynamic>>()) MovedIssue.from(issue),
      ],
      stories = {
        if (map['stories'] case final List<dynamic> stories)
          for (final story in stories.whereType<Map<String, dynamic>>()) readText(story, 'id'): readText(story, 'from'),
      },
      warnings = [
        if (map['warnings'] case final List<dynamic> warnings)
          for (final warning in warnings.whereType<Map<String, dynamic>>()) MoveWarning.from(warning),
      ];

  /// The revision the preview was read at.
  final String revision;

  /// What the save sends back, so it saves only what was shown.
  final String digest;

  /// Every item the move changes with the version it stands at, by id; the save sends them back as seen.
  final Map<String, String> targets;

  /// Every issue the move carries.
  final List<MovedIssue> issues;

  /// Every story the move moves, by id, with the state it shows now.
  final Map<String, String> stories;

  /// The state each item the move changes shows now, by id: its issues' and its stories'.
  Map<String, String> get from => {for (final issue in issues) issue.id: issue.from, ...stories};

  /// What the move can do harm by; empty when it is saved without asking.
  final List<MoveWarning> warnings;

  /// A copy with [more] warnings the window adds of its own knowledge.
  MovePreview withWarnings(List<MoveWarning> more) => more.isEmpty
      ? this
      : MovePreview(
          revision: revision,
          digest: digest,
          targets: targets,
          issues: issues,
          stories: stories,
          warnings: [...warnings, ...more],
        );
}

/// A preview's targets as the planner answers them, by id, or null unless each is an id with a version, named once.
Map<String, String>? planningTargets(Object? targets) {
  if (targets is! List) return null;
  final read = <String, String>{};
  for (final target in targets) {
    if (target is! Map<String, dynamic>) return null;
    final id = target['id'];
    final version = target['version'];
    if (id is! String || id.isEmpty || version is! String || version.isEmpty || read.containsKey(id)) return null;
    read[id] = version;
  }
  return read;
}

/// A new issue the planner wrote: its id and the board's revision after the save.
class IssueAdded {
  /// Takes what the planner answered.
  const IssueAdded({required this.id, required this.revision});

  /// The id the planner gave it.
  final String id;

  /// The board's revision after the save.
  final String revision;
}

/// What the planner answered a saved worker.
class WorkerSaved {
  /// Takes what the planner answered.
  const WorkerSaved({required this.revision});

  /// The board's revision after the save.
  final String revision;
}

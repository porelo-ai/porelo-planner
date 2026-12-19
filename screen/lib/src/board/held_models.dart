/// The records of a save the planner holds back, and of what became of it.
library;

import 'package:flutter/foundation.dart' show immutable;

import '../shared/reading.dart';

/// The names the planner gives how a save or a command of it ended.
const _endings = {'SAVED', 'REFUSED', 'NOT_SENT', 'UNKNOWN', 'NEEDLESS', 'HELD'};

/// How [map]'s save or command ended, by the planner's name; empty where it names none, or one not known here.
String _readEnding(Map<String, dynamic> map) => _endings.contains(map['ending']) ? map['ending'] as String : '';

/// One command of a save the planner keeps for the person, told by its kind, its target and where it stands; what it
/// would change is in its save's [HeldSave.changes].
class HeldCommand {
  /// Reads the fields the planner reports.
  HeldCommand.from(Map<String, dynamic> map)
    : id = readText(map, 'id'),
      kind = readText(map, 'kind'),
      target = readText(map, 'target'),
      state = readText(map, 'state'),
      reason = readText(map, 'reason'),
      ending = _readEnding(map),
      failure = readText(map, 'failure'),
      subject = readText(map, 'subject'),
      creates = map['creates'] is Map<String, dynamic> && (map['creates'] as Map<String, dynamic>)['title'] is String
          ? HeldCreate.from(map['creates'] as Map<String, dynamic>)
          : null;

  /// The command's id.
  final String id;

  /// What it writes, as the planner names its kind, such as WRITE or SET_TEXT.
  final String kind;

  /// The issue or story it writes, or the repository it writes to.
  final String target;

  /// Where it stands: QUEUED, DONE, REFUSED or HELD.
  final String state;

  /// Why it is refused or held, as the planner names the refusal; NONE for one queued or done.
  final String reason;

  /// How the command itself ended: SAVED, REFUSED, NOT_SENT, UNKNOWN or HELD; empty when the planner did not tell it.
  final String ending;

  /// The kind of a failure the planner did not foresee, by its class; empty for any other reason.
  final String failure;

  /// What the reason is about; empty when it names nothing.
  final String subject;

  /// What it makes, for a command that makes a new issue or story; null for any other, or when the planner did not
  /// tell it.
  final HeldCreate? creates;

  /// Whether it makes a new story, as an idea or a story over issues that stand; otherwise a new item is an issue.
  bool get makesStory => kind == 'CREATE_IDEA' || kind == 'CREATE_STORY';
}

/// What a held command that makes a new item makes, as the planner tells it.
class HeldCreate {
  /// Reads the fields the planner reports; an outcome not reported reads as known, so nothing is claimed that the
  /// planner did not say.
  HeldCreate.from(Map<String, dynamic> map)
    : title = readText(map, 'title'),
      issues = readStrings(map['issues']),
      outcomeKnown = map['outcomeKnown'] != false,
      standing = map['standing'] is Map<String, dynamic> && (map['standing'] as Map<String, dynamic>)['id'] is String
          ? HeldStanding.from(map['standing'] as Map<String, dynamic>)
          : null;

  /// The new issue's or story's title.
  final String title;

  /// For a new idea, the titles of the issues made with its story; empty otherwise.
  final List<String> issues;

  /// False when the tracker did not say whether the last try made it.
  final bool outcomeKnown;

  /// The one item that already stands under its title, when the planner names one.
  final HeldStanding? standing;
}

/// An item that already stands under a held create's title.
class HeldStanding {
  /// Reads the fields the planner reports.
  HeldStanding.from(Map<String, dynamic> map)
    : id = readText(map, 'id'),
      title = readText(map, 'title'),
      link = readText(map, 'link');

  /// The item's id, such as `repository#12`.
  final String id;

  /// Its title.
  final String title;

  /// Its web link; empty when none was reported.
  final String link;
}

/// What the planner knew of a field a held save would change, when it last read the board.
enum HeldValueRead {
  /// The planner never read it, or tells no time of its read: no value is known.
  never,

  /// It was read, and empty.
  empty,

  /// It was read, holding [HeldChange.now].
  value,
}

/// One field of one item a held save would change: the value it would write beside the value the planner last read.
class HeldChange {
  /// Reads the fields the planner reports; a value without its time of reading, or with a time that is no time, reads
  /// as never read, since a value shown without when it was read would look current.
  HeldChange.from(Map<String, dynamic> map)
    : target = readText(map, 'target'),
      field = readText(map, 'field'),
      saved = map['saved'] is String ? map['saved'] as String : null,
      read = _heldRead(map),
      now = _heldRead(map) == HeldValueRead.value ? map['now'] as String : null,
      nowAt = _heldRead(map) == HeldValueRead.never ? null : readTime(map['nowAt']),
      movesBack = map['movesBack'] == true;

  /// The issue or story the field belongs to.
  final String target;

  /// The field, by the name its item carries it under on the board, or for a value the board does not hold by its own.
  final String field;

  /// What the planner knew of the value when it last read the board.
  final HeldValueRead read;

  /// The value last read; null unless [read] is [HeldValueRead.value].
  final String? now;

  /// When the board holding [now] was read, in UTC; null when [read] is [HeldValueRead.never].
  final DateTime? nowAt;

  /// The value the save would write; null when it removes or empties the value.
  final String? saved;

  /// Whether the planner says that sending the save again would set the issue back to an earlier state: the issue's
  /// state at its last read stands later in the workflow's order than [saved].
  final bool movesBack;
}

/// A time the planner reports, in UTC; null where it is no time or names no zone, which would be read as the screen's
/// own local time.
DateTime? readTime(Object? value) {
  if (value is! String || !RegExp(r'(Z|[+-]\d\d:?\d\d)$').hasMatch(value)) return null;
  return DateTime.tryParse(value)?.toUtc();
}

HeldValueRead _heldRead(Map<String, dynamic> map) {
  if (readTime(map['nowAt']) == null) return HeldValueRead.never;
  if (map['now'] is String) return HeldValueRead.value;
  return map['nowUnset'] == true ? HeldValueRead.empty : HeldValueRead.never;
}

/// The forge's own answer to a refused call, word for word as the planner keeps it.
class HeldAnswer {
  /// Takes the answer's parts.
  HeldAnswer._(this.status, this.text, this.requestId);

  /// The answer in [value], or null where it is absent or carries neither a status, nor words, nor a request id. A
  /// status that is missing, or outside 0 to 999, reads as 0, so the forge's words are kept whatever its status.
  static HeldAnswer? read(Object? value) {
    if (value is! Map<String, dynamic>) return null;
    final given = value['status'];
    final status = given is int && given >= 0 && given <= 999 ? given : 0;
    final text = readText(value, 'text');
    final id = value['requestId'];
    final requestId = id is String && id.isNotEmpty ? id : null;
    if (status == 0 && text.isEmpty && requestId == null) return null;
    return HeldAnswer._(status, text, requestId);
  }

  /// The HTTP status the forge answered with; 0 when it answered none.
  final int status;

  /// The forge's words, its token removed and its control characters escaped; empty when it gave none.
  final String text;

  /// The id the forge gave the request, for its support; null when it gave none.
  final String? requestId;
}

/// How one command of a try over several ended.
class HeldOutcome {
  /// Reads the fields the planner reports.
  HeldOutcome.from(Map<String, dynamic> map) : target = readText(map, 'target'), ending = _readEnding(map);

  /// The issue or story the command writes, or the repository it writes to.
  final String target;

  /// How it ended, by the planner's name; empty when it named none.
  final String ending;
}

/// One try of a held save that ended refused or held.
class HeldTry {
  /// Reads the fields the planner reports.
  HeldTry.from(Map<String, dynamic> map)
    : at = readTime(map['at']),
      result = readText(map, 'result'),
      reason = readText(map, 'reason'),
      answer = HeldAnswer.read(map['answer']),
      outcomes = readRecords(map['outcomes'], HeldOutcome.from);

  /// When it ended, in UTC; null where the planner gave no time, or one without its zone.
  final DateTime? at;

  /// How it ended: REFUSED or HELD.
  final String result;

  /// Why, in one plain sentence of the planner's words.
  final String reason;

  /// The forge's answer to it; null when it gave none.
  final HeldAnswer? answer;

  /// How each command of a try over several ended; empty for a try of one.
  final List<HeldOutcome> outcomes;
}

/// Where one save stands, as `GET /projects/{project}/saves/{save}` answers.
@immutable
class SaveState {
  /// Reads the fields the planner reports; a note is kept only on a save written whole, and only with words.
  SaveState.from(Map<String, dynamic> map)
    : id = readText(map, 'id'),
      state = readText(map, 'state'),
      ending = _readEnding(map),
      reason = readText(map, 'reason'),
      revision = readText(map, 'revision'),
      items = List.unmodifiable([if (map['items'] case final List<dynamic> items) ...items.whereType<String>()]),
      note = map['state'] == 'SAVED' && map['note'] is String && (map['note'] as String).trim().isNotEmpty
          ? map['note'] as String
          : null;

  /// The save's id.
  final String id;

  /// QUEUED, SAVING, SAVED or HELD.
  final String state;

  /// How it ended or why it waits, by the planner's name; empty when the planner told none.
  final String ending;

  /// Why it was refused or is held, in one plain sentence of the planner's words; empty otherwise.
  final String reason;

  /// The revision a written save left; empty otherwise.
  final String revision;

  /// The items the save writes, each once, a new issue by the id it was given.
  final List<String> items;

  /// What the planner says of a held save it settled or resent itself, which it then wrote whole; null otherwise.
  final String? note;
}

/// A note the planner gave on a held save it settled or resent itself, as the window shows it once: [words] on one
/// line, made safe to show.
@immutable
class HeldNote {
  /// Takes the save's id and the planner's note, made safe and bounded on one line.
  HeldNote(this.id, String note) : words = _boundedLine(planningShown(note.trim(), multiline: false));

  /// The id of the save the note is about.
  final String id;

  /// The note as shown.
  final String words;

  /// The most characters a note shows.
  static const most = 512;

  static String _boundedLine(String text) => text.length <= most ? text : '${text.substring(0, most - 1)}…';
}

/// A save the planner keeps for the person, a group of commands not written whole: refused before it wrote, or held
/// after a command that may stand in part. Every one can be dropped; one that is [resendable] can be resent. A line
/// may fold several saves of one field, value and source: [saves] names each, and the line acts on all of them.
class HeldSave {
  /// Reads the fields the planner reports.
  HeldSave.from(Map<String, dynamic> map)
    : id = readText(map, 'id'),
      settledByMaker = map['settledByMaker'] == true,
      earlier = map['earlier'] == true,
      // A save kept from elsewhere is never written here, whatever a board says.
      resendable = map['resendable'] == true && map['earlier'] != true,
      repository = readText(map, 'repository'),
      branch = readText(map, 'branch'),
      commands = readRecords(map['commands'], HeldCommand.from),
      reason = readText(map, 'reason'),
      ending = _readEnding(map),
      matches = List.unmodifiable(readStrings(map['matches'])),
      changes = readRecords(map['changes'], HeldChange.from),
      answer = HeldAnswer.read(map['answer']),
      tries = readRecords(map['tries'], HeldTry.from),
      saves = _heldSaves(map);

  /// The save's id, which a resend or a drop names.
  final String id;

  /// Whether the run that made it settles it, so it is not sent again from the list; false for a save the person made.
  final bool settledByMaker;

  /// Whether it was kept from another repository or branch the project named before.
  final bool earlier;

  /// Whether the planner resends it; false when the planner did not say, and always when [earlier].
  final bool resendable;

  /// The repository it was to be written to, named only when [earlier]; empty otherwise.
  final String repository;

  /// The branch it was to be written to, named only when [earlier] and that source named one; empty otherwise.
  final String branch;

  /// Every command of it in order, those already written included.
  final List<HeldCommand> commands;

  /// Why it is held, in one plain sentence of the planner's words.
  final String reason;

  /// How it stands: REFUSED when nothing still open was written, UNKNOWN while the planner looks up whether it was, HELD
  /// when a person decides; empty from a planner that does not tell it.
  final String ending;

  /// The items on the tracker that read like what it makes, by their references; empty when the planner names none.
  final List<String> matches;

  /// What it would change, one line per field of an item; empty when it changes no field the board names.
  final List<HeldChange> changes;

  /// The forge's answer to its last try; null when that try kept none.
  final HeldAnswer? answer;

  /// Every try that ended refused or held, oldest first.
  final List<HeldTry> tries;

  /// Every save folded into this line, oldest first, [id] last; [id] alone when nothing folds with it. Empty when the
  /// planner's list cannot be read, see [savesUnreadable].
  final List<String> saves;

  /// Whether the planner's list of the saves this line folds cannot be read: missing, empty, holding anything but
  /// ids, or not ending with [id]. Such a line is neither resent nor dropped, since the saves either would reach are
  /// not known.
  bool get savesUnreadable => saves.isEmpty;

  /// Whether it may be written and the planner is looking that up by itself.
  bool get lookedUp => ending == 'UNKNOWN';

  /// The commands of it still to be saved, those already written left out.
  Iterable<HeldCommand> get open => commands.where((command) => command.state != 'DONE');

  /// Whether sending it again would set an issue back, as the planner says of one of its [changes].
  bool get movesBack => changes.any((change) => change.movesBack);

  /// Whether a command of it not yet written makes a new item, as the planner tells it.
  bool get creates => commands.any((command) => command.state != 'DONE' && command.creates != null);

  /// Whether a command of it not yet written corrects a repository's labels.
  bool get correctsLabels => commands.any((command) => command.state != 'DONE' && command.kind == 'CORRECT_LABELS');

  /// Whether it makes a new item the tracker may already hold: the planner does not know how its last try ended.
  bool get mayStand => commands.any((command) => command.state != 'DONE' && command.creates?.outcomeKnown == false);
}

/// The saves a line folds, oldest first and its own id last; none where the planner's list is missing, empty, holds
/// anything but ids, or does not end with the line's own id.
List<String> _heldSaves(Map<String, dynamic> map) {
  final id = readText(map, 'id');
  final named = map['saves'];
  if (id.isEmpty || !stringsReported(named) || (named as List).isEmpty || named.last != id) return const [];
  return List.unmodifiable(named.cast<String>());
}

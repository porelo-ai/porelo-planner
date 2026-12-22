/// What the screen reads out of a save the planner holds back, and of what became of it.
library;

import 'package:flutter/foundation.dart' show immutable;
import 'package:porelo_contracts_planner/planner.dart'
    show
        HeldAnswer,
        HeldChange,
        HeldCommand,
        HeldCommandKind,
        HeldCommandState,
        HeldCreate,
        HeldOutcome,
        HeldSave,
        HeldTry,
        SaveEnding,
        SaveState,
        SaveStateState;

import '../shared/reading.dart';

/// The names the planner gives how a save or a command of it ended.
const _endings = {
  SaveEnding.saved,
  SaveEnding.refused,
  SaveEnding.notSent,
  SaveEnding.unknown,
  SaveEnding.needless,
  SaveEnding.held,
};

/// How a save or command ended, by the planner's name [told]; empty where it names none, or one not known here.
String _ending(String? told) => _endings.contains(told) ? told! : '';

/// One command of a save the planner keeps for the person; what it would change is in its save's changes.
extension HeldCommandView on HeldCommand {
  /// How the command itself ended: SAVED, REFUSED, NOT_SENT, UNKNOWN or HELD; empty when the planner did not tell it.
  String get endingKnown => _ending(ending);

  /// The kind of a failure the planner did not foresee, by its class; empty for any other reason.
  String get failureKind => failure ?? '';

  /// Whether it is not written yet.
  bool get open => state != HeldCommandState.done;

  /// Whether it makes a new story, as an idea or a story over issues that stand; otherwise a new item is an issue.
  bool get makesStory => kind == HeldCommandKind.createIdea || kind == HeldCommandKind.createStory;
}

/// What a held command that makes a new item makes.
extension HeldCreateView on HeldCreate {
  /// For a new idea, the titles of the issues made with its story; empty otherwise.
  List<String> get issueTitles => readStrings(issues);
}

/// What the planner knew of a field a held save would change, when it last read the board.
enum HeldValueRead {
  /// The planner never read it, or tells no time of its read: no value is known.
  never,

  /// It was read, and empty.
  empty,

  /// It was read, holding [HeldChangeView.valueRead].
  value,
}

/// One field of one item a held save would change: the value it would write beside the value the planner last read.
///
/// A value without its time of reading, or with a time that is no time, reads as never read, since a value shown
/// without when it was read would look current.
extension HeldChangeView on HeldChange {
  /// What the planner knew of the value when it last read the board.
  HeldValueRead get read {
    if (readTime(nowAt) == null) return HeldValueRead.never;
    if (now != null) return HeldValueRead.value;
    return nowUnset == true ? HeldValueRead.empty : HeldValueRead.never;
  }

  /// The value last read; null unless [read] is [HeldValueRead.value].
  String? get valueRead => read == HeldValueRead.value ? now : null;

  /// When the board holding [valueRead] was read, in UTC; null when [read] is [HeldValueRead.never].
  DateTime? get readAt => read == HeldValueRead.never ? null : readTime(nowAt);

  /// Whether the planner says that sending the save again would set the issue back to an earlier state: the issue's
  /// state at its last read stands later in the workflow's order than the value saved.
  bool get setsBack => movesBack == true;
}

/// A time the planner reports, in UTC; null where it is no time or names no zone, which would be read as the screen's
/// own local time.
DateTime? readTime(String? value) {
  if (value == null || !RegExp(r'(Z|[+-]\d\d:?\d\d)$').hasMatch(value)) return null;
  return DateTime.tryParse(value)?.toUtc();
}

/// The forge's own answer to a refused call, word for word as the planner keeps it.
extension HeldAnswerView on HeldAnswer {
  /// The HTTP status the forge answered with; 0 when it answered none, or one outside 0 to 999, so the forge's words
  /// are kept whatever its status.
  int get statusShown => status >= 0 && status <= 999 ? status : 0;

  /// The id the forge gave the request, for its support; null when it gave none.
  String? get requestNamed => requestId?.isEmpty ?? true ? null : requestId;

  /// This answer, or null where it carries neither a status, nor words, nor a request id.
  HeldAnswer? get told => statusShown == 0 && text.isEmpty && requestNamed == null ? null : this;
}

/// How one command of a try over several ended.
extension HeldOutcomeView on HeldOutcome {
  /// How it ended, by the planner's name; empty when it named one not known here.
  String get endingKnown => _ending(ending);
}

/// One try of a held save that ended refused or held.
extension HeldTryView on HeldTry {
  /// When it ended, in UTC; null where the planner gave no time, or one without its zone.
  DateTime? get endedAt => readTime(at);

  /// The forge's answer to it; null when it gave none.
  HeldAnswer? get answerTold => answer?.told;

  /// How each command of a try over several ended; empty for a try of one.
  List<HeldOutcome> get outcomesTold => outcomes ?? const [];
}

/// Where one save stands.
extension SaveStateView on SaveState {
  /// What the planner says of a held save it settled or resent itself, which it then wrote whole; null otherwise, and
  /// for a note without words.
  String? get noteTold => state == SaveStateState.saved && (note?.trim().isNotEmpty ?? false) ? note : null;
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
/// after a command that may stand in part. Every one can be dropped; one that [mayResend] can be resent. A line may
/// fold several saves of one field, value and source: [folded] names each, and the line acts on all of them.
extension HeldSaveView on HeldSave {
  /// Whether the planner resends it; never for one kept from elsewhere, which is not written here whatever a board
  /// says.
  bool get mayResend => resendable && !earlier;

  /// The repository it was to be written to, named only when it is [earlier]; empty otherwise.
  String get repositoryNamed => repository ?? '';

  /// The branch it was to be written to, named only when it is [earlier] and that source named one; empty otherwise.
  String get branchNamed => branch ?? '';

  /// How it stands: REFUSED when nothing still open was written, UNKNOWN while the planner looks up whether it was, HELD
  /// when a person decides; empty from a planner that does not tell it.
  String get endingKnown => _ending(ending);

  /// The items on the tracker that read like what it makes, by their references; empty when the planner names none.
  List<String> get matchesNamed => readStrings(matches);

  /// The forge's answer to its last try; null when that try kept none.
  HeldAnswer? get answerTold => answer?.told;

  /// Every save folded into this line, oldest first, its own id last; the id alone when nothing folds with it. Empty
  /// when the planner's list cannot be read, see [savesUnreadable].
  List<String> get folded =>
      id.isEmpty || saves.isEmpty || saves.last != id || saves.any((save) => save.trim().isEmpty) ? const [] : saves;

  /// Whether the planner's list of the saves this line folds cannot be read: empty, holding a blank id, or not ending
  /// with its own id. Such a line is neither resent nor dropped, since the saves either would reach are not known.
  bool get savesUnreadable => folded.isEmpty;

  /// Whether it may be written and the planner is looking that up by itself.
  bool get lookedUp => ending == SaveEnding.unknown;

  /// The commands of it still to be saved, those already written left out.
  Iterable<HeldCommand> get open => commands.where((command) => command.open);

  /// Whether sending it again would set an issue back, as the planner says of one of its changes.
  bool get setsBack => changes.any((change) => change.setsBack);

  /// Whether a command of it not yet written makes a new item, as the planner tells it.
  bool get creates => open.any((command) => command.creates != null);

  /// Whether a command of it not yet written corrects a repository's labels.
  bool get correctsLabels => open.any((command) => command.kind == HeldCommandKind.correctLabels);

  /// Whether it makes a new item the tracker may already hold: the planner does not know how its last try ended.
  bool get mayStand => open.any((command) => command.creates?.outcomeKnown == false);
}

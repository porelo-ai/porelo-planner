/// What the screen reads out of what a person changes on the board - moves, corrections - and of the planner's previews
/// of it.
library;

/// The reason as it is sent: trimmed, and none when blank.

import 'package:porelo_contracts_planner/planner.dart'
    show CorrectionPreview, CorrectionRequest, Move, MovePreview, Target;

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

/// One destination of a story or an issue in a save of the board: for a story, a closed state closes it and an open one
/// reopens it.
extension MoveView on Move {
  /// The story or the issue to move.
  String get id => story ?? issue ?? '';

  /// This move with [reason], the person's one sentence why the item is closed, sent only on a move into a closed state;
  /// with none for null or a blank one.
  Move withReason(String? reason) => Move(story: story, issue: issue, to: to, reason: planningReason(reason));
}

/// The correction of one warning on exactly one story, one issue or one repository, with the person's choice.
extension CorrectionRequestView on CorrectionRequest {
  /// The id of the item, or the name of the repository, it corrects.
  String get id => story ?? issue ?? repository ?? '';
}

/// What a correction would write, answered before it is saved, with the digest its save sends back.
extension CorrectionPreviewView on CorrectionPreview {
  /// Whether it previews exactly [correction]: its item or repository, its warning and its choice, none for a
  /// repository's Labels.
  bool answers(CorrectionRequest correction) =>
      story == correction.story &&
      issue == correction.issue &&
      repository == correction.repository &&
      warning == correction.warning &&
      to == (correction.choice ?? '');
}

/// What a move would do, answered before it is saved, with the digest its save sends back.
extension MovePreviewView on MovePreview {
  /// The state each item the move changes shows now, by id: its issues' and its stories'.
  Map<String, String> get from => {
    for (final issue in issues) issue.id: issue.from,
    for (final story in stories) story.id: story.from,
  };
}

/// Every item a preview's change writes, with the version it stands at.
extension TargetsView on List<Target> {
  /// Their versions by id, which the save sends back as seen.
  Map<String, String> get versions => {for (final target in this) target.id: target.version};

  /// Whether each is an id with a version, named once; a preview of any other targets is never confirmed.
  bool get sound => every((target) => target.id.isNotEmpty && target.version.isNotEmpty) && versions.length == length;
}

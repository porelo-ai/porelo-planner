import 'dart:convert';

/// The longest directory the planner takes, in bytes of UTF-8.
const planningDirectoryMostBytes = 4095;

/// The planner's words for a path longer than [planningDirectoryMostBytes].
const planningDirectoryTooLong = 'The path is longer than 4095 bytes in UTF-8.';

/// The planner's words for a path outside its rule otherwise.
const planningDirectoryNotNormal = 'The path is not an absolute path in normal form.';

/// Whether [path] is a directory as the planner takes one; see [planningDirectoryFault].
bool planningDirectory(String path) => planningDirectoryFault(path) == null;

/// Why [path] is no directory the planner takes, in the planner's own words, or null when it is one: an absolute path
/// in normal form of at most 4095 bytes in UTF-8, with no `.` or `..` segment, no empty segment and no trailing
/// separator but the root's; no control character (C0, C1), line or paragraph separator, bidirectional control or
/// unpaired surrogate; no white space at either end, which is refused, never trimmed. It starts with `/`.
String? planningDirectoryFault(String path) {
  if (utf8.encode(path).length > planningDirectoryMostBytes) return planningDirectoryTooLong;
  if (path.isEmpty || path.runes.any(_unplain) || _blank(path.runes.first) || _blank(path.runes.last)) {
    return planningDirectoryNotNormal;
  }
  if (!path.startsWith('/')) return planningDirectoryNotNormal;
  final rest = path.substring(1);
  if (rest.isEmpty) return null;
  final normal = rest.split('/').every((step) => step.isNotEmpty && step != '.' && step != '..');
  return normal ? null : planningDirectoryNotNormal;
}

bool _unplain(int c) =>
    c < 0x20 ||
    (c >= 0x7f && c <= 0x9f) ||
    c == 0x2028 ||
    c == 0x2029 ||
    (c >= 0x202a && c <= 0x202e) ||
    (c >= 0x2066 && c <= 0x2069) ||
    // An unpaired surrogate is answered as its own rune.
    (c >= 0xd800 && c <= 0xdfff);

bool _blank(int c) =>
    c == 0x20 ||
    (c >= 0x09 && c <= 0x0d) ||
    c == 0x85 ||
    c == 0xa0 ||
    c == 0x1680 ||
    (c >= 0x2000 && c <= 0x200a) ||
    c == 0x2028 ||
    c == 0x2029 ||
    c == 0x202f ||
    c == 0x205f ||
    c == 0x3000;

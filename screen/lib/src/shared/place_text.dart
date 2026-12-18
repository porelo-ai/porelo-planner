/// The version the text of a place starts with; a text of another version names no place.
const _version = '1';

/// A place's [parts] as a block's own text, which the window keeps and never reads.
String placeText(Map<String, String> parts) =>
    parts.isEmpty ? _version : '$_version?${Uri(queryParameters: parts).query}';

/// The parts [text] names; none for a text of another version, a broken one or none.
Map<String, String> placeParts(String? text) {
  if (text == null) return const {};
  final cut = text.indexOf('?');
  if ((cut < 0 ? text : text.substring(0, cut)) != _version || cut < 0) return const {};
  try {
    return Uri.splitQueryString(text.substring(cut + 1));
  } on Object catch (_) {
    // A broken percent-escape throws an ArgumentError, broken UTF-8 a FormatException: neither names a place.
    return const {};
  }
}

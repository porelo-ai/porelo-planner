/// Reads values of an open form, and shows a text of outside as one a person may read.
library;

List<String> readStrings(Object? value) =>
    value is List ? value.whereType<String>().where((text) => text.trim().isNotEmpty).toList() : const [];

/// Removes directional, control and invisible format characters only for display; wire records remain unchanged.
String planningShown(String text, {bool multiline = true}) => text.replaceAll(
  RegExp(
    multiline
        ? r'[\x00-\x08\x0b-\x1f\x7f-\x9f\u2028\u2029\u061c\u200b-\u200f\u202a-\u202e\u2060-\u2064\u2066-\u206f\ufeff]'
        : r'[\x00-\x1f\x7f-\x9f\u061c\u200b-\u200f\u202a-\u202e\u2060-\u2064\u2066-\u206f\ufeff\u2028\u2029]',
  ),
  '',
);

double? readMinutes(Object? value) => value is num && value.isFinite && value >= 0 ? value.toDouble() : null;

/// [time] as a person types a latest end: `yyyy-MM-dd HH:mm`, local time.
String planEndWords(DateTime time) {
  String two(int value) => value.toString().padLeft(2, '0');
  final year = time.year.toString().padLeft(4, '0');
  return '$year-${two(time.month)}-${two(time.day)} ${two(time.hour)}:${two(time.minute)}';
}

/// Whether [text] is one plain line, with no control character and no line separator, so it can be copied as it is
/// shown.
bool planningCopyable(String text) => !RegExp(r'[\u0000-\u001F\u007F-\u009F\u2028\u2029]').hasMatch(text);

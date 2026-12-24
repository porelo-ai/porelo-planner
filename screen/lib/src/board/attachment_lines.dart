import 'package:porelo_contracts_planner/planner.dart' show Attachment, AttachmentPlace;

final _heading = RegExp(r'^ {0,3}##[ \t]+Attachments[ \t]*#*[ \t]*$');
final _nextSection = RegExp(r'^ {0,3}#{1,2}(?:[ \t]|$)');
final _fence = RegExp(r'^ {0,3}(`{3,}|~{3,})');

/// A line that is a link or an image alone, perhaps as a list's item and with a size behind it.
final _link = RegExp(
  r'^[ \t]*(?:[-*+][ \t]+)?!?\[(?:\\.|[^\\\]])*\]\((<[^<>]*>|(?:\\.|[^\\()\s]|\([^()\s]*\))+)\)(?:[ \t]*\([^()]*\))?[ \t]*$',
);

/// The line above a file's link that names it with its size.
final _named = RegExp(r'^ {0,3}[-*+][ \t]+(.*?)[ \t]*\([0-9][0-9.,]*[ \t]*[kKMG]?i?B\)[ \t]*$');

/// A Markdown [text] without the lines of its section Attachments that stand for one of [listed], and without the
/// section's heading where nothing else stands under it. Whatever else a person wrote there stays.
String planningWithoutAttachments(String text, String format, List<Attachment> listed) {
  final left = [
    for (final file in listed)
      if (file.place == AttachmentPlace.attachments) file,
  ];
  if (format != 'MARKDOWN' || left.isEmpty) return text;
  final lines = text.replaceAll('\r\n', '\n').split('\n');
  final kept = <String>[];
  // The lines of the section being read, its heading first; null outside one.
  List<String>? section;
  void close() {
    final read = section;
    if (read == null) return;
    section = null;
    final rest = _without(read.sublist(1), left);
    if (rest == null) return kept.addAll(read);
    if (rest.every((line) => line.trim().isEmpty)) return;
    kept
      ..add(read.first)
      ..addAll(rest);
  }

  String? fence;
  for (final line in lines) {
    final mark = _fence.firstMatch(line)?.group(1);
    if (fence != null) {
      if (mark != null && mark[0] == fence[0] && mark.length >= fence.length) fence = null;
    } else if (mark != null) {
      fence = mark;
    } else if (_nextSection.hasMatch(line)) {
      close();
      if (_heading.hasMatch(line)) {
        section = [line];
        continue;
      }
    }
    (section ?? kept).add(line);
  }
  close();
  return kept.join('\n');
}

/// The lines under the heading without those of the files [left], each of which goes once; null where none is there.
List<String>? _without(List<String> lines, List<Attachment> left) {
  final rest = <String>[];
  var found = false;
  String? fence;
  for (final line in lines) {
    final mark = _fence.firstMatch(line)?.group(1);
    if (fence != null) {
      if (mark != null && mark[0] == fence[0] && mark.length >= fence.length) fence = null;
      rest.add(line);
      continue;
    }
    if (mark != null) {
      fence = mark;
      rest.add(line);
      continue;
    }
    final written = _link.firstMatch(line)?.group(1);
    final at = written == null
        ? -1
        : left.indexWhere((file) => {written, _plain(written)}.any((address) => address == file.url));
    if (at < 0) {
      rest.add(line);
      continue;
    }
    found = true;
    final file = left.removeAt(at);
    // A file that is no picture may have a line of its own above its link, with its name and size.
    final above = rest.lastIndexWhere((line) => line.trim().isNotEmpty);
    if (above >= 0 && _plain(_named.firstMatch(rest[above])?.group(1) ?? '') == file.name) {
      rest.removeRange(above, rest.length);
    }
  }
  return found ? rest : null;
}

/// [text] as its Markdown reads: without the pointed brackets around an address and the escapes.
String _plain(String text) {
  final bare = text.length > 1 && text.startsWith('<') && text.endsWith('>')
      ? text.substring(1, text.length - 1)
      : text;
  return bare
      .replaceAllMapped(RegExp(r'\\([!-/:-@\[-`{-~])'), (match) => match.group(1)!)
      .replaceAll('&lt;', '<')
      .replaceAll('&gt;', '>')
      .replaceAll('&amp;', '&');
}

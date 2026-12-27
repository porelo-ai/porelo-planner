import 'dart:async';
import 'dart:io';
import 'dart:math' as math;
import 'dart:typed_data';

import 'package:porelo_block/porelo_block.dart' show whyNotFileName;
import 'package:porelo_contracts_planner/planner.dart' show Attachment, AttachmentLimits;

import '../shared/client.dart';
import '../shared/hooks.dart';
import '../shared/http/planner_wire.dart';
import '../shared/http/planning_json.dart';
import '../shared/reading.dart';
import 'planning_board.dart';
import 'save_keys.dart';
import 'tracker_source.dart';

/// An issue or a story as one read of it gave it: an attachment's id holds for this [version] alone.
typedef AttachedItem = ({String item, String version, List<Attachment> files, bool story});

/// Why the last call on an item's attachments did nothing or may have done something, and where its file can be opened
/// in a browser instead, where that helps.
typedef AttachmentProblem = ({String words, String? address});

/// The calls on the attachments of a board's items, kept here and not on a page, so that a page opened again shows what
/// runs and what was refused.
class BoardAttachments {
  /// Keeps the calls of [_board]'s items; [_changed] tells the board's listeners.
  BoardAttachments(this._board, this._changed);

  final ProjectBoard _board;
  final void Function() _changed;
  final Map<String, ItemAttachments> _items = {};

  /// Whether the window said that it cannot ask the person for a file at all.
  bool filesNotOffered = false;

  /// The calls on [item]'s attachments.
  ItemAttachments of(String item) => _items.putIfAbsent(item, () => ItemAttachments._(this, item));

  /// Forgets every item, as the board turns to another project; an answer still to come tells nobody.
  void leave() => _items.clear();

  void _told(ItemAttachments item) {
    if (identical(_items[item.item], item)) _changed();
  }
}

/// The calls on one item's attachments, one at a time.
class ItemAttachments {
  ItemAttachments._(this._all, this.item);

  final BoardAttachments _all;

  /// The issue's or the story's id.
  final String item;

  /// Whether a call runs, from the press on, so none is pressed twice.
  bool running = false;

  /// What runs and on which file, in words, once the person chose or confirmed it; null again once its answer came or
  /// is lost.
  String? doing;

  /// What became of the last call where it did not do what was asked; null again once the next begins.
  AttachmentProblem? problem;

  /// How many writes ended whose outcome the item's read has to show.
  int writes = 0;

  /// The writes a read of the item begun after them has shown.
  int _read = 0;

  /// Whether the item is not read yet since the last write: its version is an old one, and after a lost answer the file
  /// may be attached already.
  bool get unread => _read < writes;

  /// Whether Add, Save and Remove may be pressed.
  bool get free => !running && !unread;

  /// Takes that a read of the item ended well that began after [writes] writes.
  void readAfter(int writes) => _read = math.max(_read, writes);

  /// Has the person choose a file and attaches it. [now] answers the item as its page shows it, or null once the page
  /// is gone, and then nothing is sent.
  Future<void> add(PlanningFiles files, AttachmentLimits limits, AttachedItem? Function() now) => _run((source) async {
    final path = await files.chooseFile();
    if (path == null || now() == null) return;
    final name = path.split(Platform.pathSeparator).last;
    _does('Adding', name);
    void refused(String words) => _refuse('${_shown(name)} was not attached: $words');
    final type = attachmentTypeOf(name);
    final takes = {
      for (final MapEntry(:key, :value) in limits.attach.entries) key: math.min(value, PlannerWire.mostFile),
    };
    final limit = takes[type];
    if (type == null || limit == null) return refused(attachmentTakes(takes));
    final Uint8List bytes;
    try {
      final file = File(path);
      final length = await file.length();
      if (length > limit) return refused(attachmentTakes({type: limit}));
      // One byte past the limit tells a file that grew meanwhile, however large it became.
      final read = BytesBuilder(copy: false);
      await file.openRead(0, limit + 1).forEach(read.add);
      if (read.length != length) return refused('the file changed while it was read.');
      bytes = read.takeBytes();
    } on FileSystemException catch (error) {
      return refused(_fileWords(error));
    }
    final shown = now();
    if (shown == null) return;
    try {
      await source.tracker.attachFile(source.project, item, bytes, name: name, type: type, version: shown.version);
      writes++;
    } on Object catch (error) {
      final words = _words(error);
      if (!_mayStand(error)) {
        final uploaded = error is PlanningRefusal && error.parameters.containsKey('uploaded');
        return refused(uploaded ? '${_sentence(words)} The file lies at the tracker, though no text links it.' : words);
      }
      _refuse(
        '${_shown(name)} may already be attached: ${_sentence(words)} Look at the files before you add it again.',
      );
      await _readAnew(source);
    }
  });

  /// Has the person choose where [file] goes and writes it there whole, or not at all. [now] is as [add] takes it.
  Future<void> save(PlanningFiles files, Attachment file, AttachedItem read, AttachedItem? Function() now) =>
      _run((source) async {
        final path = await files.chooseSaveLocation(attachmentFileName(file.name));
        if (path == null || now() == null) return;
        _does('Saving', file.name);
        void refused(String words, {String? address}) =>
            _refuse('${_shown(file.name)} was not saved: $words', address: address);
        final AttachmentFile answer;
        try {
          answer = await source.tracker.fetchAttachment(source.project, item, file.id);
        } on Object catch (error) {
          return refused(_words(error), address: file.url);
        }
        if (!isAttachment(file, answer)) return refused(attachmentChanged(story: read.story));
        try {
          await writeWhole(path, answer.bytes);
        } on FileSystemException catch (error) {
          refused(_fileWords(error));
        }
      });

  /// Takes [file] out of the item, as [read] gave both when Remove was pressed, whatever was read since.
  Future<void> remove(Attachment file, AttachedItem read) => _run((source) async {
    _does('Removing', file.name);
    try {
      await source.tracker.removeAttachment(source.project, item, file.id, version: read.version);
      writes++;
    } on Object catch (error) {
      final words = _words(error);
      if (!_mayStand(error)) return _refuse('${_shown(file.name)} was not removed: $words');
      _refuse('${_shown(file.name)} may already be removed: ${_sentence(words)}');
      await _readAnew(source);
    }
  });

  /// Runs [call] where none runs, against the source and the project the board has now.
  Future<void> _run(Future<void> Function(({TrackerSource tracker, String project}) source) call) async {
    if (!free) return;
    running = true;
    problem = null;
    _all._told(this);
    try {
      await call((tracker: _all._board.tracker, project: _all._board.project));
    } on Object catch (error) {
      // Only the window's own dialogs still throw here.
      if (planningUnsupported(error)) _all.filesNotOffered = true;
      _refuse(planningFailureWords(error));
    } finally {
      running = false;
      doing = null;
      _all._told(this);
    }
  }

  void _does(String what, String name) {
    doing = '$what ${_shown(name)}…';
    _all._told(this);
  }

  /// Ends what runs in words too, so that they never stand beside a refusal.
  void _refuse(String words, {String? address}) {
    doing = null;
    problem = (words: words, address: address);
  }

  /// Has the planner read the item from the tracker, since only that shows what became of a write whose answer was
  /// lost. A failure leaves the item unread until a page reads it.
  Future<void> _readAnew(({TrackerSource tracker, String project}) source) async {
    writes++;
    _all._told(this);
    try {
      await source.tracker.refreshItem(source.project, item);
    } on Object {
      // The page's own read says why the item cannot be read.
    }
    // The read a page began meanwhile may have come before the planner's own.
    writes++;
  }

  /// Whether the write may stand although [error] came for its answer: it went out, and the answer is lost or cannot be
  /// read.
  static bool _mayStand(Object error) =>
      !(error is PlanningRefusal && error.parameters.containsKey(PlanningJson.unsentKey)) &&
      (SaveKeys.lost(error) || planningRefused(error, 'BadAnswer') || planningRefused(error, 'AnswerTooLarge'));
}

/// What [error] says; the reason of this one refusal is a mark, and its sentence stands beside it.
String _words(Object error) =>
    error is PlanningRefusal && error.name == 'AttachmentRefused' && error.description.trim().isNotEmpty
    ? planningShown(error.description, multiline: false)
    : planningFailureWords(error);

String _shown(String name) => planningShown(name, multiline: false);

/// [words] with a full stop, so that a sentence may follow.
String _sentence(String words) => words.endsWith('.') ? words : '$words.';

String _fileWords(FileSystemException error) => planningShown(error.osError?.message ?? error.message);

/// Why a file whose address is another than its attachment's is not taken.
String attachmentChanged({required bool story}) =>
    'the ${story ? 'story' : 'issue'} changed since it was read. Try again once its files are read anew.';

/// Whether [answer] is [file]'s: ids are given anew with each version of the item, so only the address tells it.
bool isAttachment(Attachment file, AttachmentFile answer) {
  final asked = _address(file.url);
  return asked != null && asked == _address(answer.location ?? '');
}

/// [address] without its query and fragment; null for none.
String? _address(String address) {
  final uri = Uri.tryParse(address);
  if (uri == null || !uri.hasScheme) return null;
  return Uri(
    scheme: uri.scheme,
    userInfo: uri.userInfo,
    host: uri.host,
    port: uri.hasPort ? uri.port : null,
    path: uri.path,
  ).toString();
}

/// Writes [bytes] to [path] whole or not at all: to a new file beside it that takes its place once it is written.
Future<void> writeWhole(String path, Uint8List bytes) async {
  final random = math.Random.secure();
  final name = [for (var at = 0; at < 8; at++) random.nextInt(256).toRadixString(16).padLeft(2, '0')].join();
  final part = File('${File(path).parent.path}${Platform.pathSeparator}.$name.part');
  // Exclusive, so that nothing that stands there is ever written to or deleted.
  await part.create(exclusive: true);
  try {
    await part.writeAsBytes(bytes, flush: true);
    await part.rename(path);
  } on Object {
    try {
      await part.delete();
    } on FileSystemException {
      // The first failure is the one to tell.
    }
    rethrow;
  }
}

/// [name] as the window may suggest it for a new file: itself, or without what the window refuses in it.
String attachmentFileName(String name) {
  if (whyNotFileName(name) == null) return name;
  final cleaned = [
    // Asked behind a letter, since a dot is refused only as the first character.
    for (final rune in name.runes)
      if (whyNotFileName('a${String.fromCharCode(rune)}') == null) rune else 0x5f,
  ];
  if (whyNotFileName(String.fromCharCodes(cleaned.take(1))) != null) cleaned.insert(0, 0x5f);
  // A name too long is cut before its ending, which stays whole.
  final dot = cleaned.lastIndexOf(0x2e);
  var end = dot > 0 && cleaned.length - dot <= 16 ? dot : cleaned.length;
  while (end > 1 && whyNotFileName(String.fromCharCodes(cleaned)) != null) {
    cleaned.removeAt(--end);
  }
  final safe = String.fromCharCodes(cleaned);
  return whyNotFileName(safe) == null ? safe : 'attachment';
}

/// The media type each ending tells, as the planner tells it, since the platform's own table differs from one computer
/// to the next, and what a person calls it.
const _types = {
  'png': ('image/png', 'PNG'),
  'gif': ('image/gif', 'GIF'),
  'jpg': ('image/jpeg', 'JPEG'),
  'jpeg': ('image/jpeg', 'JPEG'),
  'svg': ('image/svg+xml', 'SVG'),
  'webp': ('image/webp', 'WebP'),
  'bmp': ('image/bmp', 'BMP'),
  'tif': ('image/tiff', 'TIFF'),
  'tiff': ('image/tiff', 'TIFF'),
  'mp4': ('video/mp4', 'MP4'),
  'mov': ('video/quicktime', 'MOV'),
  'webm': ('video/webm', 'WebM'),
  'pdf': ('application/pdf', 'PDF'),
  'zip': ('application/zip', 'ZIP'),
  'gz': ('application/gzip', 'GZ'),
  'json': ('application/json', 'JSON'),
  'txt': ('text/plain', 'TXT'),
  'log': ('text/plain', 'TXT'),
  'md': ('text/markdown', 'MD'),
  'csv': ('text/csv', 'CSV'),
};

String? _ending(String name) {
  final dot = name.lastIndexOf('.');
  return dot < 0 ? null : name.substring(dot + 1).toLowerCase();
}

/// The media type [name] tells by its ending; null where it tells none.
String? attachmentTypeOf(String name) => _types[_ending(name)]?.$1;

/// What a person calls the media type [type]; the type itself where no name is known.
String attachmentTypeWords(String type) =>
    _types.values.where((each) => each.$1 == type).firstOrNull?.$2 ?? planningShown(type, multiline: false);

/// What a person calls [file]'s type; empty where neither its type nor its name's ending tells it.
String attachmentKind(Attachment file) {
  if (file.contentType case final type?) return attachmentTypeWords(type);
  final ending = _ending(file.name) ?? '';
  return RegExp(r'^[a-z0-9]{1,5}$').hasMatch(ending) ? ending.toUpperCase() : '';
}

/// The size [bytes] in words, in the decimal units the planner writes into a text.
String attachmentSize(int bytes) {
  if (bytes < 1000) return '$bytes B';
  if (bytes < 999500) return '${(bytes / 1000).round()} KB';
  final tenths = (bytes / 100000).round();
  return '${tenths ~/ 10}${tenths % 10 == 0 ? '' : '.${tenths % 10}'} MB';
}

/// The files a tracker takes by [limits], each type with its largest size, in words.
String attachmentTakes(Map<String, int> limits) {
  if (limits.isEmpty) return 'this tracker takes no files.';
  final bySize = <int, List<String>>{};
  limits.forEach((type, most) => (bySize[most] ??= []).add(attachmentTypeWords(type)));
  return 'this tracker takes ${_listed([for (final MapEntry(key: most, value: types) in bySize.entries) '${_listed(types)} files of at most ${attachmentSize(most)}'])}.';
}

String _listed(List<String> words) =>
    words.length < 2 ? words.join() : '${words.take(words.length - 1).join(', ')} and ${words.last}';

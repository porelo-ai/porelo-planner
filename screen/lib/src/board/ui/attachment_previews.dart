import 'dart:async';
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart' show Attachment;

import '../../shared/client.dart';
import '../../shared/http/planner_http.dart';
import '../../shared/planning_limits.dart';
import '../board_attachments.dart';
import '../tracker_source.dart';

/// The small pictures of an item's images, fetched for one page and dropped with it.
class AttachmentPreviews extends ChangeNotifier {
  /// Fetches by [fetch], which is given an attachment's id, and waits between two tries as [limits] say.
  AttachmentPreviews(this._fetch, {this.limits = PlanningLimits.ones});

  final Future<AttachmentFile> Function(String attachment) _fetch;

  /// The factors the waits follow.
  final PlanningLimits limits;

  /// How many are fetched at once: the planner serves four files at once to everybody.
  static const atOnce = 2;

  /// The most pixels of a picture that is decoded, and the most along one side: decoding takes four bytes for each,
  /// however small the file is.
  static const mostPixels = 40000000, mostSide = 16384;

  /// The most bytes the small pictures of a page take together.
  static const mostKept = 32000000;

  /// Each small picture by its file's address, since an attachment's id holds for one version of the item alone.
  final Map<String, ui.Image> _shown = {};

  /// Each address that gave no picture, with the item's version it was asked under.
  final Map<String, String> _none = {};

  final Map<String, ({Attachment file, String version, ui.Size box})> _waiting = {};
  final Set<String> _fetching = {};
  Timer? _pause;
  int _busy = 0;
  int _kept = 0;
  bool _disposed = false;

  /// The version of the item under which an answer was another file's than asked; null without one.
  String? changedAt;

  /// The small picture of [file]; null while there is none.
  ui.Image? of(Attachment file) => _shown[file.url];

  /// Has [file] of the item's [version] fetched, to fill [box] in physical pixels.
  void want(Attachment file, String version, ui.Size box) {
    if (_disposed || _shown.containsKey(file.url) || _fetching.contains(file.url) || _none[file.url] == version) return;
    _waiting[file.url] = (file: file, version: version, box: box);
    _next();
  }

  /// No longer waits for [file], which left the screen.
  void leave(Attachment file) => _waiting.remove(file.url);

  void _next() {
    while (!_disposed && _pause == null && _fetching.length < atOnce && _waiting.isNotEmpty) {
      final address = _waiting.keys.first;
      unawaited(_load(address, _waiting.remove(address)!));
    }
  }

  Future<void> _load(String address, ({Attachment file, String version, ui.Size box}) asked) async {
    _fetching.add(address);
    try {
      final answer = await _fetch(asked.file.id);
      if (_disposed) return;
      _busy = 0;
      if (!isAttachment(asked.file, answer)) {
        changedAt = asked.version;
        _none[address] = asked.version;
        return;
      }
      final picture = await _small(answer.bytes, asked.box);
      final size = picture == null ? 0 : picture.width * picture.height * 4;
      if (picture == null || _disposed || _kept + size > mostKept) {
        picture?.dispose();
        _none[address] = asked.version;
        return;
      }
      _kept += size;
      _shown[address] = picture;
    } on Object catch (error) {
      if (_disposed) return;
      if (planningRefused(error, 'Busy')) {
        _waiting[address] = asked;
        _wait();
      } else {
        // Without its picture the file still stands in the list and can be saved.
        _none[address] = asked.version;
      }
    } finally {
      _fetching.remove(address);
      if (!_disposed) {
        notifyListeners();
        _next();
      }
    }
  }

  /// Asks for nothing until a wait is over, a longer one each time the planner is busy again.
  void _wait() {
    if (_pause != null) return;
    final wait = PlannerHttp.defaultBackoff * (1 << _busy.clamp(0, 5));
    _busy++;
    _pause = Timer(
      limits.retryPauseOf(wait < PlannerHttp.defaultBackoffMost ? wait : PlannerHttp.defaultBackoffMost),
      () {
        _pause = null;
        _next();
      },
    );
  }

  /// [bytes] decoded no larger than [box]; null where they are no picture this screen draws, or too large a one.
  static Future<ui.Image?> _small(Uint8List bytes, ui.Size box) async {
    ui.ImmutableBuffer? buffer;
    ui.ImageDescriptor? picture;
    ui.Codec? codec;
    try {
      buffer = await ui.ImmutableBuffer.fromUint8List(bytes);
      // Reads the picture's head alone.
      picture = await ui.ImageDescriptor.encoded(buffer);
      final (width, height) = (picture.width, picture.height);
      if (width < 1 || height < 1 || width > mostSide || height > mostSide || width * height > mostPixels) return null;
      final scale = [1.0, box.width / width, box.height / height].reduce((a, b) => a < b ? a : b);
      codec = await picture.instantiateCodec(
        targetWidth: (width * scale).ceil(),
        targetHeight: (height * scale).ceil(),
      );
      return (await codec.getNextFrame()).image;
    } on Object {
      return null;
    } finally {
      codec?.dispose();
      picture?.dispose();
      buffer?.dispose();
    }
  }

  @override
  void dispose() {
    _disposed = true;
    _pause?.cancel();
    _waiting.clear();
    for (final picture in _shown.values) {
      picture.dispose();
    }
    _shown.clear();
    super.dispose();
  }
}

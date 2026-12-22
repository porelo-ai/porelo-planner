import 'dart:async';
import 'dart:convert';
import 'dart:math';

import 'package:porelo_contracts_planner/planner.dart' show SaveState;

import '../shared/client.dart';
import 'tracker_source.dart';

/// Sends each save of a board under a key of its own and finds out what became of one whose answer was lost.
///
/// A key is drawn for a save's content - its project, its method and every argument - and kept with it until the
/// planner answered, so the same save pressed again after a lost answer carries the same key and is made once. A
/// changed save, and the same one after an answer, gets a new key.
class SaveKeys {
  /// Takes how long a lost save is looked up at most, the first and the longest pause between two looks, and what to
  /// tell when a look-up begins or ends.
  SaveKeys({required this.within, required this.firstPause, required this.longestPause, required this.changed});

  /// How long a lost save is looked up at most: as long as a save may take.
  final Duration within;

  /// The pause after the first look; each one after it is twice as long, up to [longestPause].
  final Duration firstPause;

  /// The longest pause between two looks.
  final Duration longestPause;

  /// Tells that [looksUp] changed.
  final void Function() changed;

  /// The keys of the saves the planner has not answered, by their content, which names the project. What makes the
  /// boards gives those of one planner one map, since a planner reached anew gets a board of its own, while the save
  /// it lost the answer to may stand.
  Map<String, String> kept = {};

  final Set<_LookUp> _lookUps = {};

  bool _closed = false;

  /// Whether a save of [project] at [source] is being looked up and still asked for: any, or one of [method].
  bool looksUp(TrackerSource source, String project, [String? method]) => _lookUps.any(
    (each) =>
        identical(each.source, source) &&
        each.project == project &&
        (method == null || each.method == method) &&
        each.stands(),
  );

  /// Whether [error] leaves open what became of the save: no answer of the planner came, or it did not reach its
  /// tracker, which may have taken the save all the same.
  static bool lost(Object error) =>
      _trackerAway(error) ||
      error is PlanningRefusal &&
          const {'TimedOut', 'PlannerUnreachable', 'Http502', 'Http503', 'Http504'}.contains(error.name);

  /// Whether the planner took the key before and keeps no answer for it any more: the content is the key's own, so
  /// its other reason, another content, never holds.
  static bool _keyGone(Object error) => planningRefused(error, 'RequestKeyReused');

  static bool _trackerAway(Object error) => planningRefused(error, 'Unreachable');

  /// Sends a save of [project] by [call] under the key of its [content] and answers as the planner's first answer
  /// would have, refusals included.
  ///
  /// When the answer is lost, [onLost] is told and the save is looked up at [source] by its key: one that never came
  /// is sent again, and one the planner took is asked for again, which it answers with its first answer and writes
  /// nothing. Where it can no longer give that answer, [stood] makes it from the save's state, or answers null where
  /// the state does not tell it.
  ///
  /// A save nobody can tell of fails with [SaveUntold]. Its key is let go where the planner knows it no more or told
  /// how the save stands, so it is never sent again under it, and stays where only the look-up failed or took too
  /// long. Nothing more is asked once [stands] no longer holds; the lost answer is the failure then.
  Future<T> send<T>({
    required TrackerSource source,
    required String project,
    required String method,
    required List<Object?> content,
    required bool Function() stands,
    required Future<T> Function(String key) call,
    T? Function(SaveState state)? stood,
    void Function()? onLost,
  }) async {
    final name = jsonEncode([project, method, ...content]);
    final kept = this.kept;
    final key = kept.putIfAbsent(name, _drawn);
    void answered() {
      if (kept[name] == key) kept.remove(name);
    }

    try {
      final answer = await call(key);
      answered();
      return answer;
    } catch (error, stack) {
      if (!lost(error)) {
        answered();
        if (_keyGone(error) && !_closed && stands()) throw SaveUntold(error);
        rethrow;
      }
      if (_closed || !stands()) rethrow;
      final look = _LookUp(source, project, method, within, stands);
      _lookUps.add(look);
      onLost?.call();
      changed();
      try {
        final found = await _found(look, key, error, stands, call, stood);
        answered();
        return found.answer;
      } on _NotTold catch (untold) {
        if (_closed || !stands()) Error.throwWithStackTrace(error, stack);
        if (untold.ended) answered();
        throw SaveUntold(error, state: untold.state, kept: !untold.ended);
      } catch (_) {
        // The planner's own refusal of the save.
        answered();
        rethrow;
      } finally {
        look.end();
        _lookUps.remove(look);
        if (!_closed) changed();
      }
    }
  }

  /// Looks the save of [key] up, whose answer was [lost], until the planner answered it, or throws [_NotTold].
  Future<({T answer})> _found<T>(
    _LookUp look,
    String key,
    Object lost,
    bool Function() stands,
    Future<T> Function(String key) call,
    T? Function(SaveState state)? stood,
  ) async {
    var last = lost;
    var pause = firstPause;
    Future<void> wait() async {
      await look.pause(pause);
      pause = pause * 2 > longestPause ? longestPause : pause * 2;
    }

    while (true) {
      if (look.over || !stands()) throw const _NotTold();
      SaveState? state;
      try {
        state = await look.bounded(look.source.readSave(look.project, key));
      } catch (error) {
        if (SaveKeys.lost(error)) {
          await wait();
          continue;
        }
        if (!planningRefused(error, 'NeverTaken')) {
          throw _NotTold(ended: planningRefused(error, 'NoLongerKept') || planningRefused(error, 'SaveNotTold'));
        }
        // The tracker took nothing of it, so the planner's own words are the answer.
        if (_trackerAway(last)) throw last;
      }
      if (!stands()) throw const _NotTold();
      if (state?.state == 'SAVING') {
        await wait();
        continue;
      }
      if (state == null || !_trackerAway(last)) {
        try {
          return (answer: await look.bounded(call(key)));
        } catch (error) {
          if (SaveKeys.lost(error)) {
            last = error;
            await wait();
            continue;
          }
          if (_keyGone(error)) throw const _NotTold(ended: true);
          if (state == null || !planningRefused(error, 'Busy')) rethrow;
        }
      }
      // The planner cannot give its first answer, as after a start anew: only the state still tells of the save.
      final T? made = stood?.call(state);
      if (made != null) return (answer: made);
      if (state.state != 'QUEUED') throw _NotTold(state: state.state, ended: true);
      await wait();
    }
  }

  /// Ends every look-up, for a board that closes.
  void close() {
    _closed = true;
    for (final look in _lookUps) {
      look.end();
    }
  }

  static final _random = Random.secure();

  /// A random UUID, version 4.
  static String _drawn() {
    final bytes = [for (var at = 0; at < 16; at++) _random.nextInt(256)];
    bytes[6] = bytes[6] & 0x0f | 0x40;
    bytes[8] = bytes[8] & 0x3f | 0x80;
    final hex = [for (final byte in bytes) byte.toRadixString(16).padLeft(2, '0')].join();
    return [
      hex.substring(0, 8),
      hex.substring(8, 12),
      hex.substring(12, 16),
      hex.substring(16, 20),
      hex.substring(20),
    ].join('-');
  }
}

/// One save being looked up, and the time that bounds it.
class _LookUp {
  _LookUp(this.source, this.project, this.method, Duration within, this.stands) {
    _deadline = Timer(within, end);
  }

  final TrackerSource source;
  final String project;
  final String method;

  /// Whether what became of the save is still asked for.
  final bool Function() stands;

  late final Timer _deadline;
  Timer? _pausing;
  final _ended = Completer<void>();

  /// Whether its time is over.
  bool get over => _ended.isCompleted;

  /// The answer of [asked], or [_NotTold] once its time is over.
  Future<T> bounded<T>(Future<T> asked) => Future.any([asked, _ended.future.then((_) => throw const _NotTold())]);

  /// Waits [time], or until it ends.
  Future<void> pause(Duration time) async {
    if (over) return;
    final paused = Completer<void>();
    _pausing = Timer(time, paused.complete);
    await Future.any([paused.future, _ended.future]);
  }

  /// Ends it, its pause too.
  void end() {
    _deadline.cancel();
    _pausing?.cancel();
    if (!over) _ended.complete();
  }
}

/// What became of the save is not told; [ended] where the planner will never tell it by its key, or told its [state].
class _NotTold implements Exception {
  const _NotTold({this.state, this.ended = false});

  final String? state;
  final bool ended;
}

/// A save whose answer was lost and of which the planner cannot say whether it was written, so it is neither told as
/// failed nor sent again unasked.
class SaveUntold implements Exception {
  /// Takes the lost answer, the state the planner told where it knows one, and whether the key is kept.
  const SaveUntold(this.cause, {this.state, this.kept = false});

  /// The lost answer.
  final Object cause;

  /// `SAVED` or `HELD` where the planner knows how the save stands, but no longer its answer; null otherwise.
  final String? state;

  /// Whether the planner may still know the save, so the same one carries its key again.
  final bool kept;

  @override
  String toString() => 'SaveUntold($cause)';
}

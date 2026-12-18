import 'dart:async';

import 'package:flutter/foundation.dart';

import '../board/planning_board.dart' show planningFailureWords;
import 'run_models.dart';

/// The work rules of one project, which the planner's stream does not carry: read whenever the stream says that the
/// project's files may be others now; null before the first answer, and [WorkRules.unread] after a read that failed.
///
/// The rules of before stand while they are read again. A read that failed leaves them not known, so no work is started
/// by rules nobody knows, and is made again after a wait that doubles each time, as long as somebody listens.
class RulesWatch extends ValueNotifier<WorkRules?> {
  /// Reads the rules with [ask]; a failed read is made again after [backoff], at most after [backoffMost].
  RulesWatch(this.ask, {required this.backoff, required this.backoffMost}) : super(null);

  /// Asks the planner for the project's work rules.
  final Future<Map<String, dynamic>> Function() ask;

  /// The first and the longest wait before a failed read is made again.
  final Duration backoff, backoffMost;

  /// The number of the last read, so an earlier one that answers late changes nothing.
  int _reads = 0;
  Timer? _again;

  /// Whether a failed read waits for a listener before it is made again.
  bool _owed = false;
  bool _ended = false;

  /// Reads the rules now; should it fail, again after [wait], the first wait where none is given.
  Future<void> read([Duration? wait]) async {
    if (_ended) return;
    final read = ++_reads;
    _again?.cancel();
    _owed = false;
    WorkRules now;
    try {
      now = WorkRules.from(await ask());
    } on FormatException catch (error) {
      now = WorkRules.unread(error.message);
    } on Object catch (error) {
      now = WorkRules.unread(planningFailureWords(error));
    }
    if (_ended || read != _reads) return;
    if (now.unread != null) _readAgain(wait ?? backoff);
    value = now;
  }

  void _readAgain(Duration wait) {
    final doubled = wait * 2;
    _again = Timer(wait, () {
      if (hasListeners) {
        unawaited(read(doubled > backoffMost ? backoffMost : doubled));
      } else {
        _owed = true;
      }
    });
  }

  @override
  void addListener(VoidCallback listener) {
    super.addListener(listener);
    if (_owed) unawaited(read());
  }

  /// Reads no more; what was read last stands.
  void end() {
    _ended = true;
    _again?.cancel();
  }
}

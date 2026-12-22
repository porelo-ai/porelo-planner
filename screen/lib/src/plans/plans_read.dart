/// The machine's plans as its planner last answered them, kept beside the boards so the rail counts them and the
/// Plans page lists them from one read.
library;

import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlansList;

import '../shared/client.dart';
import 'planner_source.dart';

/// Reads every plan of the machine through the source [sourceOf] names, and tells its listeners each answer. From the
/// first read that is answered on, while it has a source, it follows the planner's stream of the plans' changes and
/// reads the plans anew on each, so the Plans page and the count beside Plans show a change made elsewhere; a machine
/// whose plans were never read keeps no stream.
class PlanningPlans extends ChangeNotifier {
  /// Reads through the source [sourceOf] answers when asked; none answers while the machine offers no plans.
  PlanningPlans(this.sourceOf, {DateTime Function()? clock}) : _clock = clock ?? DateTime.now;

  /// The machine's source of plans, or null while none is reached.
  final PlannerSource? Function() sourceOf;

  final DateTime Function() _clock;

  /// The plans last read; kept while a later read fails, so the page says the failure beside them.
  PlansList? list;

  /// Why the last read failed, or null after one that was answered.
  PlanningRefusal? failed;

  /// When the plans were read last.
  DateTime? readAt;

  /// Whether a read runs.
  bool reading = false;

  /// Whether a read was asked for while one ran.
  bool _again = false;

  bool _disposed = false;

  /// The following of the source's stream while one runs, and the source it follows.
  PlansFollowing? _following;
  PlannerSource? _followed;

  /// Whether the source refused the stream in a way waiting cannot mend; it is followed again after a read succeeds.
  bool _refused = false;

  /// Follows the stream of [source], unless it is followed already or was refused; one stream at most.
  void _start(PlannerSource source) {
    if (_disposed || _refused) return;
    if (_following != null && identical(source, _followed)) return;
    _stop();
    _followed = source;
    try {
      _following = source.followPlans(() => unawaited(read()), (refusal) {
        if (!identical(source, _followed)) return;
        _following = null;
        _refused = true;
      });
    } on Object {
      // A source that follows no plans is read when asked alone.
      _following = null;
      _refused = true;
    }
  }

  void _stop() {
    _following?.close();
    _following = null;
    _followed = null;
  }

  /// Whether a source of plans is reached.
  bool get offered => sourceOf() != null;

  /// How many plans the machine keeps, or null where none were read.
  int? get count => list?.plans.length;

  /// Reads the plans anew; a read asked for while one runs follows it.
  Future<void> read() async {
    final source = sourceOf();
    if (source == null) _stop();
    if (source == null || _disposed) return;
    if (reading) {
      _again = true;
      return;
    }
    // Told with the answer alone: a read is asked for while a page or the rail is built, where a notice would ask for
    // a build within the build.
    reading = true;
    try {
      final read = await source.readPlans();
      if (_disposed) return;
      list = read;
      failed = null;
      readAt = _clock();
      _refused = false;
      _start(source);
    } on PlanningRefusal catch (refusal) {
      if (_disposed) return;
      failed = refusal;
      // Without the homeserver the planner keeps none, so no count of before stands.
      if (refusal.plansNeedHomeserver) list = null;
    } on PlanningUnsupported catch (unsupported) {
      if (_disposed) return;
      failed = PlanningRefusal('Unsupported', const {}, unsupported.words);
    } on Object catch (error) {
      if (_disposed) return;
      failed = PlanningRefusal('BadAnswer', const {}, 'The plans could not be read: $error');
    } finally {
      if (!_disposed) {
        reading = false;
        notifyListeners();
      }
    }
    if (_again && !_disposed) {
      _again = false;
      await read();
    }
  }

  @override
  void dispose() {
    _disposed = true;
    _stop();
    super.dispose();
  }
}

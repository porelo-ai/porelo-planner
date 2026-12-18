/// The machine's plans as its planner last answered them, kept beside the boards so the rail counts them and the
/// Plans page lists them from one read.
library;

import 'package:flutter/foundation.dart';

import '../shared/client.dart';
import 'plan_read.dart';
import 'planner_source.dart';

/// Reads every plan of the machine through the source [sourceOf] names, and tells its listeners each answer.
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

  /// Whether a source of plans is reached.
  bool get offered => sourceOf() != null;

  /// How many plans the machine keeps, or null where none were read.
  int? get count => list?.plans.length;

  /// Reads the plans anew; a read asked for while one runs follows it.
  Future<void> read() async {
    final source = sourceOf();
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
    super.dispose();
  }
}

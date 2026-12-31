import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart' show Analysis, AnalysisStanding, AnalysisState;

import '../shared/client.dart';
import 'analysis_source.dart';

/// The analyses a start on this board just made: from the planner's answer on, while their keys are released and their
/// agents start, which takes a while. Meanwhile nobody is asked to start them; a start that failed is kept until the
/// person starts the analysis again. A start whose answer was lost may still go on, so it is under way until the analysis
/// itself says how it went.
class AnalysisStarts extends ChangeNotifier {
  final _underWay = <String>{};
  final _failed = <String, Object>{};

  /// Ends following each analysis whose start's answer was lost.
  final _following = <String, void Function()>{};
  bool _disposed = false;

  /// Whether the start of [analysis] is under way.
  bool underWay(String analysis) => _underWay.contains(analysis);

  /// What the start of [analysis]'s agents failed with, or null.
  Object? failed(String analysis) => _failed[analysis];

  /// Notes that a start made [analysis], whose keys the person is asked for next.
  void made(String analysis) {
    _underWay.add(analysis);
    _changed();
  }

  /// Notes that the start of [analysis] is undone.
  void undone(String analysis) {
    _following.remove(analysis)?.call();
    _underWay.remove(analysis);
    _changed();
  }

  /// Forgets what the start of [analysis] failed with, as the person starts it again.
  void again(String analysis) {
    if (_failed.remove(analysis) != null) _changed();
  }

  /// Starts the agents of [analysis] of [project], whose keys are released.
  Future<void> start(AnalysisSource source, String project, String analysis) async {
    try {
      if (!await begin(source, project, analysis)) return;
    } on Object catch (error) {
      _failed[analysis] = error;
    }
    _underWay.remove(analysis);
    _changed();
  }

  /// Starts the agents of [analysis] of [project] for a caller that shows a refusal itself. False where the answer was
  /// lost: the start is under way then, until the analysis says how it went.
  Future<bool> begin(AnalysisSource source, String project, String analysis) async {
    try {
      await source.startAnalysis(project, analysis);
      return true;
    } on PlanningRefusal catch (error) {
      if (!const {'TimedOut', 'PlannerUnreachable'}.contains(error.name)) rethrow;
    }
    if (_disposed) return false;
    _follow(source, project, analysis);
    return false;
  }

  void _follow(AnalysisSource source, String project, String analysis) {
    final live = source.watchAnalysis(project, analysis);
    void settle(Analysis? read) {
      if (read == null || !_following.containsKey(analysis)) return;
      if (read.state == AnalysisState.made) {
        // The planner says a standing of its own while it starts the agents.
        if (read.standing != AnalysisStanding.notStarted) return;
        _failed[analysis] = 'The analysis is not started yet.';
      }
      undone(analysis);
    }

    void told() => settle(live.value);
    _following.remove(analysis)?.call();
    _following[analysis] = () => live.removeListener(told);
    live.addListener(told);
    _underWay.add(analysis);
    _changed();
    // What was told before the answer was lost says nothing; an event since may have been lost with it. Where this read
    // fails too, the planner's next event of the analysis settles it.
    unawaited(source.readAnalysis(project, analysis).then(settle, onError: (Object _) {}));
  }

  void _changed() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    for (final end in _following.values) {
      end();
    }
    _following.clear();
    super.dispose();
  }
}

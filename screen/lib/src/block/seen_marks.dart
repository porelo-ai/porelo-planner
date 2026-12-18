import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

import '../plans/story_work.dart';

/// What the person marked seen in Needs you, kept in the window's store.
///
/// A mark that cannot be kept holds for this window's life; the store's refusal is logged. Kept marks that cannot be
/// read are dropped, which at worst says a row again.
class SeenMarks extends ChangeNotifier implements PlanningSeen {
  /// Reads the marks of [store]; [onProblem] takes what could not be read or kept.
  SeenMarks(this.store, {this.onProblem}) {
    try {
      _read(store.read(key));
    } on Object catch (error) {
      onProblem?.call('The marks of Needs you cannot be read: ${error.runtimeType}.');
    }
  }

  /// The window's store.
  final BlockStore store;

  /// Takes what could not be read or kept.
  final void Function(String words)? onProblem;

  /// The key the marks are kept under.
  static const key = 'marks';

  /// How many marks of each kind are kept; the oldest goes past it.
  static const most = 2000;

  final _ends = <PlanningStoryEnd>{};
  final _readings = <PlanningPutAway>{};
  Future<void> _tail = Future<void>.value();

  /// The marked ends of stories.
  Set<PlanningStoryEnd> get ends => Set.unmodifiable(_ends);

  /// The rows put away.
  Set<PlanningPutAway> get readings => Set.unmodifiable(_readings);

  @override
  bool putAwaySeen(PlanningPutAway row) => _readings.contains(row);

  @override
  bool endSeen(PlanningStoryEnd end) => _ends.contains(end);

  /// Marks [end] seen.
  void markEnd(PlanningStoryEnd end) {
    if (!_ends.add(end)) return;
    _changed();
  }

  /// Puts [row] away.
  void markReading(PlanningPutAway row) {
    if (!_readings.add(row)) return;
    _changed();
  }

  /// Drops every mark that no longer hides anything.
  void forget({required bool Function(PlanningStoryEnd) end, required bool Function(PlanningPutAway) reading}) {
    final before = _ends.length + _readings.length;
    _ends.removeWhere(end);
    _readings.removeWhere(reading);
    if (_ends.length + _readings.length != before) _changed();
  }

  void _changed() {
    while (_ends.length > most) {
      _ends.remove(_ends.first);
    }
    while (_readings.length > most) {
      _readings.remove(_readings.first);
    }
    final text = jsonEncode({
      // Without a time, a mark could hide the story's next end; it lasts as long as this window.
      'ends': [
        for (final each in _ends)
          if (each.at.isNotEmpty)
            {'machine': each.machine, 'project': each.project, 'story': each.story, 'at': each.at},
      ],
      'readings': [
        for (final each in _readings)
          {
            'machine': each.machine,
            'project': each.project,
            'issue': each.issue,
            'reason': each.reason,
            'state': each.state,
          },
      ],
    });
    _tail = _tail
        .then((_) => store.write(key, text))
        .catchError(
          (Object error) => onProblem?.call('The marks of Needs you could not be kept: ${error.runtimeType}.'),
        );
    notifyListeners();
  }

  void _read(String? text) {
    if (text == null) return;
    final stored = jsonDecode(text) as Map<String, dynamic>;
    for (final each in (stored['ends'] as List<dynamic>? ?? const []).take(most)) {
      if (each case {
        'machine': final String machine,
        'project': final String project,
        'story': final String story,
        'at': final String at,
      }) {
        _ends.add(PlanningStoryEnd(machine: machine, project: project, story: story, at: at));
      }
    }
    for (final each in (stored['readings'] as List<dynamic>? ?? const []).take(most)) {
      if (each case {
        'machine': final String machine,
        'project': final String project,
        'issue': final String issue,
        'reason': final String reason,
        'state': final String state,
      }) {
        _readings.add(PlanningPutAway(machine: machine, project: project, issue: issue, reason: reason, state: state));
      }
    }
  }
}

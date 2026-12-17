import 'dart:async';
import 'dart:convert';

import 'package:porelo_block/porelo_block.dart';

import '../planning_board.dart';

/// The boards' view choices by project, kept in the window's store: the priority limit and what is folded or unfolded;
/// and the Plans page's sort by machine. A search, a scroll position and Open work's sort stay this window's own.
class KeptPreferences {
  /// Reads the choices of [store]; [onProblem] takes what could not be read or kept.
  KeptPreferences(this.store, {this.onProblem}) {
    try {
      final text = store.read(key);
      if (text != null) _read(jsonDecode(text) as Map<String, dynamic>);
      _kept = text;
    } on Object catch (error) {
      onProblem?.call("The board's view choices cannot be read: ${error.runtimeType}.");
    }
    try {
      final text = store.read(plansKey);
      if (text != null) {
        for (final MapEntry(:key, :value) in (jsonDecode(text) as Map<String, dynamic>).entries) {
          if (value is String) _plansSorts[key] = value;
        }
      }
    } on Object catch (error) {
      onProblem?.call("The Plans page's sort cannot be read: ${error.runtimeType}.");
    }
  }

  /// The key the Plans page's sorts are kept under, by machine.
  static const plansKey = 'plansSort';

  final _plansSorts = <String, String>{};

  /// The Plans page's sort kept for [machine], by its name; null where none was chosen there.
  String? plansSortOf(String machine) => _plansSorts[machine];

  /// Keeps [sort] as the Plans page's sort for [machine].
  void keepPlansSort(String machine, String sort) {
    if (_plansSorts[machine] == sort) return;
    _plansSorts[machine] = sort;
    final text = jsonEncode(_plansSorts);
    _tail = _tail
        .then((_) => store.write(plansKey, text))
        .catchError(
          (Object error) => onProblem?.call("The Plans page's sort could not be kept: ${error.runtimeType}."),
        );
  }

  /// The window's store.
  final BlockStore store;

  /// Takes what could not be read or kept.
  final void Function(String words)? onProblem;

  /// The key the choices are kept under.
  static const key = 'preferences';

  /// How many entries of one kind are kept for a project.
  static const most = 500;

  final _byProject = <String, PlanningPreferences>{};
  String? _kept;
  Future<void> _tail = Future<void>.value();

  /// The choices of [project], the same object each time.
  PlanningPreferences of(String project) => _byProject.putIfAbsent(project, PlanningPreferences.new);

  /// Keeps the choices as they are now, where they changed.
  void keep() {
    final text = jsonEncode({for (final MapEntry(:key, :value) in _byProject.entries) key: _written(value)});
    if (text == _kept || _kept == null && _byProject.values.every(_isFirst)) return;
    _kept = text;
    _tail = _tail
        .then((_) => store.write(key, text))
        .catchError(
          (Object error) => onProblem?.call("The board's view choices could not be kept: ${error.runtimeType}."),
        );
  }

  static bool _isFirst(PlanningPreferences each) =>
      jsonEncode(_written(each)) == jsonEncode(_written(PlanningPreferences()));

  static Map<String, Object?> _written(PlanningPreferences each) => {
    'priority': each.priority.name,
    'foldedPhases': each.foldedPhases.take(most).toList(),
    'foldedStates': each.foldedStates.take(most).toList(),
    'expandedStories': each.expandedStories.take(most).toList(),
    'foldedDescriptions': each.foldedDescriptions.take(most).toList(),
  };

  void _read(Map<String, dynamic> stored) {
    for (final MapEntry(:key, :value) in stored.entries) {
      if (value is! Map<String, dynamic>) continue;
      final each = of(key);
      each.priority = PlanningPriority.values.asNameMap()[value['priority']] ?? each.priority;
      _fill(each.foldedPhases, value['foldedPhases']);
      _fill(each.foldedStates, value['foldedStates']);
      _fill(each.expandedStories, value['expandedStories']);
      _fill(each.foldedDescriptions, value['foldedDescriptions']);
    }
  }

  static void _fill(Set<String> into, Object? stored) {
    if (stored is! List) return;
    into
      ..clear()
      ..addAll(stored.whereType<String>().take(most));
  }
}

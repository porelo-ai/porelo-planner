import 'dart:async';
import 'dart:convert';

import 'package:porelo_block/porelo_block.dart';

/// The Plans page's sort by machine, kept in the window's store.
class KeptPlansSort {
  /// Reads the sorts of [store]; [onProblem] takes what could not be read or kept.
  KeptPlansSort(this.store, {this.onProblem}) {
    try {
      final text = store.read(key);
      if (text == null) return;
      for (final MapEntry(:key, :value) in (jsonDecode(text) as Map<String, dynamic>).entries) {
        if (value is String) _sorts[key] = value;
      }
    } on Object catch (error) {
      onProblem?.call("The Plans page's sort cannot be read: ${error.runtimeType}.");
    }
  }

  /// The window's store.
  final BlockStore store;

  /// Takes what could not be read or kept.
  final void Function(String words)? onProblem;

  /// The key the sorts are kept under, by machine.
  static const key = 'plansSort';

  final _sorts = <String, String>{};
  Future<void> _tail = Future<void>.value();

  /// The sort kept for [machine], by its name; null where none was chosen there.
  String? of(String machine) => _sorts[machine];

  /// Keeps [sort] for [machine].
  void keep(String machine, String sort) {
    if (_sorts[machine] == sort) return;
    _sorts[machine] = sort;
    final text = jsonEncode(_sorts);
    _tail = _tail
        .then((_) => store.write(key, text))
        .catchError(
          (Object error) => onProblem?.call("The Plans page's sort could not be kept: ${error.runtimeType}."),
        );
  }
}

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

/// A block's rows in the window's rail, under each machine.
class BlockRows {
  final _byMachine = <String, ValueNotifier<List<BlockEntry>>>{};
  final _none = ValueNotifier<List<BlockEntry>>(const []);

  /// The rows under [machine]; none at the top of the tree, where it is null.
  ValueListenable<List<BlockEntry>> of(String? machine) =>
      machine == null ? _none : _byMachine.putIfAbsent(machine, () => ValueNotifier(const []));

  /// Takes the rows [entriesOf] gives each watched machine of [machines]; every other one has none.
  void take(List<BlockMachine> machines, List<BlockEntry> Function(BlockMachine machine) entriesOf) {
    for (final machine in machines) {
      final shown = machine.watched ? entriesOf(machine) : const <BlockEntry>[];
      final notifier = _byMachine.putIfAbsent(machine.id, () => ValueNotifier(const []));
      // The boards notify on every step of a read; the window draws its rail anew only where a row changed.
      if (!listEquals(notifier.value.map(_row).toList(), shown.map(_row).toList())) notifier.value = shown;
    }
    for (final (id, notifier) in [for (final each in _byMachine.entries) (each.key, each.value)]) {
      if (machines.every((machine) => machine.id != id) && notifier.value.isNotEmpty) notifier.value = const [];
    }
  }

  static Object _row(BlockEntry entry) =>
      (entry.id, entry.parent, entry.place, entry.label, entry.count, entry.countWords, entry.badge);

  /// Lets go of the rows.
  void dispose() {
    for (final each in [..._byMachine.values, _none]) {
      each.dispose();
    }
  }
}

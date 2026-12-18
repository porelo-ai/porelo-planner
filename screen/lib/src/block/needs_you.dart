import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

import '../board/planning_board.dart';
import '../plans/planning_client.dart';
import 'block_window.dart';

/// One row of Needs you, from a machine's planning of one project.
abstract class NeedsYouPanel implements BlockPanel {
  NeedsYouPanel({required this.id, required this.machine, required this.provider, required this.since});

  @override
  final String id;

  @override
  final String machine;

  /// The provider's name, which the row is shown and marked by.
  final String provider;

  @override
  final DateTime since;

  /// The project whose planning says it.
  @override
  String get project;

  /// What of the row is drawn: two of one are the same row, unchanged.
  Object get shown;

  /// The words the person's search looks in.
  String get words;

  @override
  bool matches(String query) => words.toLowerCase().contains(query.trim().toLowerCase());
}

/// A block's rows in Needs you, from the boards: a row stays as it was last read while its board is gone, not live or
/// not read whole, and ends only on a whole board that no longer says it.
abstract class NeedsYou<P extends NeedsYouPanel> extends ValueNotifier<List<BlockPanel>> {
  /// Follows [boards], told by [changes], and the machines of [host].
  NeedsYou(this.host, this.client, this.boards, this._changes, {DateTime Function()? clock})
    : _clock = clock ?? DateTime.now,
      super(const []) {
    _changes.addListener(changed);
    host.machines.addListener(changed);
  }

  /// The window.
  final BlockHost host;

  /// The providers of planning.
  final PlanningClient client;

  /// The boards.
  final MachineBoards boards;

  final Listenable _changes;
  final DateTime Function() _clock;
  var _rows = <String, P>{};

  /// Whether the rows are followed no more.
  @protected
  bool disposed = false;

  /// The rows the boards say now, by their ids.
  @protected
  Iterable<P> said();

  /// Whether [old], which [board], live and read whole, says no more, is only unread.
  @protected
  bool unread(P old, ProjectBoard board) => false;

  /// Whether [old] is over although its board, null for none, says nothing of it.
  @protected
  bool over(P old, ProjectBoard? board) => false;

  /// Told of a row that ended.
  @protected
  void ended(P old) {}

  /// Reads the rows anew.
  @protected
  void changed() {
    if (disposed) return;
    final rows = {for (final row in said()) row.id: row};
    for (final old in _rows.values) {
      if (rows.containsKey(old.id)) continue;
      if (_stays(old)) {
        rows[old.id] = old;
      } else {
        ended(old);
      }
    }
    _rows = rows;
    final now = rows.values.toList();
    if (!listEquals(
      [for (final each in value.cast<NeedsYouPanel>()) each.shown],
      [for (final each in now) each.shown],
    )) {
      value = now;
    }
  }

  bool _stays(P old) {
    if (!_known(old)) return false;
    final board = boards.sources
        .where((each) => boards.machineOf(each) == old.provider && each.project == old.project)
        .firstOrNull;
    if (over(old, board)) return false;
    return board == null || !board.live || board.snapshot?.complete != true || unread(old, board);
  }

  bool _known(P old) =>
      host.machines.value.any((each) => each.name == old.provider || each.id == old.machine) ||
      client.providers.any((each) => each.name == old.provider);

  /// The machine [board]'s planning stands for; the one its row named before while none is known, else this computer.
  @protected
  String machineOf(String id, ProjectBoard board) =>
      providerMachineOf(
        host.machines.value,
        client,
        client.providers.where((provider) => identical(provider.tracker, board.tracker)).firstOrNull,
        project: board.project,
      )?.id ??
      _rows[id]?.machine ??
      host.machines.value.where((each) => each.isThisComputer).firstOrNull?.id ??
      '';

  /// Since when the row [id] stands: [at] where the planner says it, else since it was first read.
  @protected
  DateTime sinceOf(String id, [String? at]) =>
      (at == null ? null : DateTime.tryParse(at)) ?? _rows[id]?.since ?? _clock();

  @override
  void dispose() {
    if (disposed) return;
    disposed = true;
    _changes.removeListener(changed);
    host.machines.removeListener(changed);
    super.dispose();
  }
}

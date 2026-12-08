import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

/// What a planner says of one project it lists.
enum PlanningProjectState {
  /// Planned here and its board is read.
  open,

  /// Planned here and its board is being read.
  opening,

  /// Planned here, but its settings or its tracker cannot be read.
  unreadable,

  /// Planned here, but the Porelo-Vault is locked, so its board cannot be read.
  vaultLocked,

  /// Planned by another host, named in [PlanningProjectEntry.host].
  elsewhere,

  /// Which host plans it is not known yet, so nobody plans it for now.
  unknown;

  /// The state a planner's answer names, or null for a word this screen does not know.
  static PlanningProjectState? named(Object? word) => switch (word) {
    'open' => open,
    'opening' => opening,
    'unreadable' => unreadable,
    'vaultLocked' => vaultLocked,
    'elsewhere' => elsewhere,
    'unknown' => unknown,
    _ => null,
  };

  /// Whether this machine's planner plans the project, so that its count and its board are this planner's.
  bool get plannedHere => this != elsewhere && this != unknown;
}

/// One project of the list a planner answers.
@immutable
class PlanningProjectEntry {
  /// Takes the entry; a project planned here carries its [needsYou] count, one planned elsewhere its [host].
  PlanningProjectEntry({required this.name, required this.state, this.needsYou, this.host}) {
    if (state.plannedHere != (needsYou != null)) {
      throw ArgumentError.value(needsYou, 'needsYou', 'Only a project planned here has a count, and it must');
    }
    if ((state == PlanningProjectState.elsewhere) != (host != null)) {
      throw ArgumentError.value(host, 'host', 'Only a project planned elsewhere names its host, and it must');
    }
  }

  /// Reads one entry of GET /projects: `name`, `state`, `needsYou` and `host`.
  factory PlanningProjectEntry.fromJson(Map<String, dynamic> json) {
    final state = PlanningProjectState.named(json['state']);
    if (json['name'] is! String || state == null) {
      throw FormatException('The planner listed a project this screen cannot read', json);
    }
    return PlanningProjectEntry(
      name: json['name'] as String,
      state: state,
      needsYou: json['needsYou'] as int?,
      host: json['host'] as String?,
    );
  }

  /// The project's name.
  final String name;

  /// What the planner says of it.
  final PlanningProjectState state;

  /// How many items need the person, for a project planned here.
  final int? needsYou;

  /// The host that plans it, as the organization's list names it, for a project planned elsewhere.
  final String? host;

  @override
  bool operator ==(Object other) =>
      other is PlanningProjectEntry &&
      other.name == name &&
      other.state == state &&
      other.needsYou == needsYou &&
      other.host == host;

  @override
  int get hashCode => Object.hash(name, state, needsYou, host);
}

/// What a window may also give the screen: the machine the screen shows, the machines it knows and the projects of
/// that machine's planner alone.
///
/// Optional: the screen finds it by `host is PlanningMachineProjects` and shows no machine header to a host without it.
/// It notifies its listeners when the machines or the planner's list change.
abstract interface class PlanningMachineProjects implements Listenable {
  /// The machine whose planner the screen shows, or null while the window lists none that is this computer.
  BlockMachine? get machine;

  /// Every machine of the window, this one among them.
  List<BlockMachine> get machines;

  /// What this machine's planner lists, or null while it does not answer, which is never the same as an empty list.
  List<PlanningProjectEntry>? get projects;

  /// Opens [project]'s board on [machine]'s planner.
  void goTo(BlockMachine machine, String project);
}

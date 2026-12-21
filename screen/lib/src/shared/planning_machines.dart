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
  unknown,

  /// Porelo lists it without a repository, so nobody plans it until Porelo names one.
  noRepository;

  /// The state a planner's answer names, or null for a word this screen does not know.
  static PlanningProjectState? named(Object? word) => switch (word) {
    'open' => open,
    'opening' => opening,
    'unreadable' => unreadable,
    'vaultLocked' => vaultLocked,
    'elsewhere' => elsewhere,
    'unknown' => unknown,
    'noRepository' => noRepository,
    _ => null,
  };

  /// Whether this machine's planner plans the project, so that its count and its board are this planner's.
  bool get plannedHere => this != elsewhere && this != unknown && this != noRepository;
}

/// One project of the list a planner answers.
@immutable
class PlanningProjectEntry {
  /// Takes the entry; a project planned elsewhere carries its [host] and never a count, and a project planned here
  /// its [needsYou] and [atWork] counts where the planner knows them.
  PlanningProjectEntry({required this.name, required this.state, this.needsYou, this.atWork, this.host}) {
    if (!state.plannedHere && (needsYou != null || atWork != null)) {
      throw ArgumentError.value(state, 'state', 'A project planned elsewhere has no count of this planner');
    }
    if ((state == PlanningProjectState.elsewhere) != (host != null)) {
      throw ArgumentError.value(host, 'host', 'Only a project planned elsewhere names its host, and it must');
    }
  }

  /// Reads one entry of GET /projects: `name`, `state`, `needsYou`, `atWork` and `host`.
  factory PlanningProjectEntry.fromJson(Map<String, dynamic> json) {
    final state = PlanningProjectState.named(json['state']);
    final needsYou = json['needsYou'];
    final atWork = json['atWork'];
    final host = json['host'];
    // A number of another kind, a negative count or a host that is no text is no answer this screen takes in.
    if (json['name'] is! String ||
        state == null ||
        (needsYou != null && (needsYou is! int || needsYou < 0)) ||
        (atWork != null && (atWork is! int || atWork < 0)) ||
        (host != null && host is! String)) {
      throw FormatException('The planner listed a project this screen cannot read', json);
    }
    return PlanningProjectEntry(
      name: json['name'] as String,
      state: state,
      needsYou: needsYou as int?,
      atWork: atWork as int?,
      host: host as String?,
    );
  }

  /// The project's name.
  final String name;

  /// What the planner says of it.
  final PlanningProjectState state;

  /// How many issues a run of the planner raised for the person, from its work record without a board read and
  /// without the held saves; null where it is not known.
  final int? needsYou;

  /// How many of the planner's runs are at work in the project, from its work record; null where it is not known.
  final int? atWork;

  /// The host that plans it, as the organization's list names it, for a project planned elsewhere.
  final String? host;

  @override
  bool operator ==(Object other) =>
      other is PlanningProjectEntry &&
      other.name == name &&
      other.state == state &&
      other.needsYou == needsYou &&
      other.atWork == atWork &&
      other.host == host;

  @override
  int get hashCode => Object.hash(name, state, needsYou, atWork, host);
}

/// Why the projects of a planner are not known.
enum PlanningProjectsGap {
  /// The list is being read.
  notRead,

  /// The planner answered a list this screen cannot read.
  unreadable,

  /// The planner does not answer.
  noAnswer,
}

/// What a window may also give the screen: the machine the screen shows, the machines it knows and the projects of
/// that machine's planner alone.
///
/// Optional: the screen finds it by `host is PlanningMachineProjects` and shows no machine header to a host without it,
/// or whose planner lists no projects.
abstract interface class PlanningMachineProjects {
  /// Notifies when the machines or the planner's list change, so the header alone is drawn again.
  Listenable get changes;

  /// Whether this machine's planner lists projects at all; where it does not, no header is shown.
  bool get listsProjects;

  /// Why [projects] is null.
  PlanningProjectsGap get gap;

  /// The machine whose planner the screen shows, or null while the window lists none that is this computer.
  BlockMachine? get machine;

  /// Every machine of the window, this one among them.
  List<BlockMachine> get machines;

  /// What this machine's planner lists, or null while it does not answer, which is never the same as an empty list.
  List<PlanningProjectEntry>? get projects;

  /// Opens [project]'s board on [machine]'s planner.
  void goTo(BlockMachine machine, String project);
}

import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../hooks.dart';
import '../http/planner_source.dart' show PlannerProject;
import '../planning_limits.dart';
import '../planning_machines.dart';
import 'block_place.dart';

/// The machine a task the planner orders for a project runs on: one of [machines] that carries the project, its host
/// where a host carries it, otherwise the one the window shows now; null where that one is not watched.
BlockMachine? plannedTaskMachine(Iterable<BlockMachine> machines, bool Function(BlockMachine) carries) {
  final current = machines.where((machine) => machine.current && machine.watched).firstOrNull;
  final carrying = [
    if (current != null && carries(current)) current,
    ...machines.where((machine) => !machine.current && carries(machine)),
  ];
  return carrying.where((machine) => machine.kind == 'host').firstOrNull ?? carrying.firstOrNull ?? current;
}

/// The machine [client] names as the provider of [source], if the window still lists it.
///
/// A provider is named as the machine it stands for. One named as no machine, as the planner on the path is, has its
/// tasks on the machine that carries [project], by default the client's chosen one; where neither is known, a project
/// the provider lists.
BlockMachine? planningMachineOf(
  Iterable<BlockMachine> machines,
  PlanningClient client,
  PlanningSource source, {
  String? project,
}) {
  final provider = client.providers.where((provider) => identical(provider.source, source)).firstOrNull;
  if (provider == null) return null;
  final named = machines.where((machine) => machine.name == provider.name).firstOrNull;
  if (named != null) return named;
  final carried = switch (project ?? client.chosenProject) {
    final known? => {known},
    null => provider.projects.toSet(),
  };
  if (carried.isEmpty) return null;
  return plannedTaskMachine(
    machines,
    (machine) => machine.watched && (machine.projects ?? const []).any((each) => carried.contains(each.name)),
  );
}

/// The projects the watched machines list, each once, without the one a machine has for work of no project, which has
/// no repository of its own.
List<String> plannedProjects(Iterable<BlockMachine> machines) => {
  for (final machine in machines.where((machine) => machine.watched))
    for (final project in machine.projects ?? const <BlockProject>[])
      if (!project.isDefault) project.name,
}.toList();

/// Where [project]'s planning is kept, as the watched machines list it, the machine shown first: the upstream of its
/// own repository, the first remote clone URL, else the first upstream at all, which the planner then refuses in its
/// own words; refused in words where none is named.
PlannerProject plannerProjectOf(Iterable<BlockMachine> machines, String project) {
  final watched = machines.where((machine) => machine.watched);
  final known = [
    for (final machine in [
      ...watched.where((machine) => machine.current),
      ...watched.where((machine) => !machine.current),
    ])
      ...?machine.projects,
  ];
  final upstreams = [
    for (final listed in known.where((each) => each.name == project))
      if (listed.ownRepository != null) (listed.upstream ?? '').trim(),
  ].where((upstream) => upstream.isNotEmpty);
  if ((upstreams.where(isRemoteCloneUrl).firstOrNull ?? upstreams.firstOrNull) case final upstream?) {
    return PlannerProject(upstream);
  }
  final words =
      'No watched machine names where $project\'s own repository is followed from, so porelo-planner cannot be told '
      'where its planning is kept.';
  // In the parameters as well, where the board reads a refusal's words.
  throw PlanningRefusal('NoRepository', {'project': project, 'detail': words}, words);
}

/// Whether [upstream] names a repository on another machine: a URL of a scheme other than `file`, or git's
/// `host:path` form, whose colon comes before any slash.
bool isRemoteCloneUrl(String upstream) {
  if (RegExp('^([A-Za-z][A-Za-z0-9+.-]*)://').firstMatch(upstream) case final url?) {
    return url.group(1)!.toLowerCase() != 'file';
  }
  final colon = upstream.indexOf(':');
  final slash = upstream.indexOf('/');
  return colon > 0 && (slash < 0 || colon < slash);
}

/// A refusal of the window in the screen's words, so it reads there as every other refusal does.
Exception planningRefusalOf(BlockRefusal refused) => refused.notOffered
    ? PlanningUnsupported(refused.words)
    : PlanningRefusal(refused.name, {...refused.parameters}, refused.words);

/// The window, as the screen asks it: the block's place, and the window's base functions for the planner on this
/// computer, whose vault is the only one a planner the block reaches uses.
class BlockPlanningHost implements PlanningHost, PlanningForgeAccess, PlanningVaultUnlock, PlanningMachineProjects {
  /// Asks [window]; [planner] is the provider's name of this computer's planner, null for none.
  BlockPlanningHost(this.window, {required this.planner, ValueListenable<List<PlanningProjectEntry>?>? listed})
    : _listed = listed ?? ValueNotifier(null);

  /// What this computer's planner lists, null while it does not answer.
  final ValueListenable<List<PlanningProjectEntry>?> _listed;

  /// The window.
  final BlockHost window;

  /// The provider whose planner runs on this computer.
  final String? planner;

  /// The place drawn while the window names none, as in the frame that leaves the page.
  BlockPlace? drawn;

  (String, Future<bool>)? _unlocking;
  ((String, String), Future<bool>)? _handingOn;

  @override
  void addListener(VoidCallback listener) {
    window.addListener(listener);
    window.machines.addListener(listener);
    _listed.addListener(listener);
  }

  @override
  void removeListener(VoidCallback listener) {
    window.removeListener(listener);
    window.machines.removeListener(listener);
    _listed.removeListener(listener);
  }

  @override
  BlockMachine? get machine => window.machines.value.where((each) => each.isThisComputer).firstOrNull;

  @override
  List<BlockMachine> get machines => window.machines.value;

  @override
  List<PlanningProjectEntry>? get projects => _listed.value;

  @override
  void goTo(BlockMachine machine, String project) => window.go(
    BlockPlace(
      place: planningPlaceWritten(PlanningPlace(project: project)),
      machine: machine.id,
    ),
  );

  @override
  PlanningPlace get place => planningPlaceOf((window.place ?? drawn)?.place);

  @override
  void go(PlanningPlace place) => window.go(BlockPlace(place: planningPlaceWritten(place)));

  @override
  Future<void> openLink(Uri address) => window.openLink(address);

  @override
  void openNeedsYou() => window.openNeedsYou();

  /// Opens the vault only for this computer's planner; one unlock at a time, so a second ask while the first still
  /// waits on the person opens nothing more.
  @override
  Future<bool> unlockVault({required String provider}) {
    if (_unlocking case (final key, final running)) return key == provider ? running : Future.value(false);
    final unlocking = _here(provider, 'opened no vault', (machine) => window.unlockVault(machine));
    _unlocking = (provider, unlocking);
    return unlocking.whenComplete(() => _unlocking = null);
  }

  /// Hands the person's token on only for this computer's planner; one at a time, so a second ask while the first
  /// still waits on the person opens nothing more.
  @override
  Future<bool> handOnForgeToken({required String provider, required String address}) {
    if (_handingOn case (final key, final running)) {
      // The same ask shares the run's answer; any other is not what that run hands on.
      return key == (provider, address) ? running : Future.value(false);
    }
    final handing = _here(provider, 'handed no forge token on', (machine) async {
      final origin = forgeOrigin(address);
      if (origin == null) {
        window.log(BlockLogLevel.warn, 'A planner named no https origin of a forge, so no token was handed on.');
        return false;
      }
      return window.handOnForgeToken(machine, origin);
    });
    _handingOn = ((provider, address), handing);
    return handing.whenComplete(() => _handingOn = null);
  }

  Future<bool> _here(String provider, String not, Future<bool> Function(String machine) ask) async {
    final here = window.machines.value.where((machine) => machine.isThisComputer).firstOrNull;
    if (provider != planner || here == null) {
      window.log(BlockLogLevel.warn, 'A planner that is not this computer\'s asked the window, which $not.');
      return false;
    }
    try {
      return await ask(here.id);
    } on Object catch (error) {
      // Never the error's own words: a failed hand-on must not carry what was handed on.
      window.log(BlockLogLevel.warn, 'The window $not: ${error is BlockRefusal ? error.name : error.runtimeType}.');
      return false;
    }
  }
}

/// [address] as a forge's https origin with nothing beside its host, or null where it is none.
///
/// Read from the text itself: a parsed address drops a default port such as `:443` and an empty one.
String? forgeOrigin(String address) {
  final host = RegExp(r'^https://([^/:@?#\\\s]+)/?$').firstMatch(address)?.group(1);
  return host == null ? null : 'https://$host';
}

/// The agents the machine of a provider offers a start, asked of the window.
class BlockPlanningAgents implements PlanningAgents {
  /// Asks [window] for the machine of a provider of [client]; [project] is the one the person plans.
  const BlockPlanningAgents(this.window, this.client, {required this.project});

  /// The window.
  final BlockHost window;

  /// The providers of planning.
  final PlanningClient client;

  /// The project the person plans, whose machine a planner named as no machine starts on.
  final String? Function() project;

  @override
  Future<BlockAgents> on(PlanningSource source) async {
    final machine = planningMachineOf(window.machines.value, client, source, project: project());
    if (machine == null) {
      final followed = client.providers.any((provider) => identical(provider.source, source));
      throw StateError(switch ((followed, project() ?? client.chosenProject)) {
        (false, _) => 'This window no longer follows ${source.label}.',
        (true, null) => 'This window does not know which project ${source.label} starts on.',
        (true, final project?) => 'This window no longer knows the machine that carries $project.',
      });
    }
    try {
      return await window.agents(machine.id);
    } on BlockRefusal catch (refused) {
      throw planningRefusalOf(refused);
    }
  }
}

/// The window's wizard for the screen's steps.
class BlockPlanningWizards implements PlanningWizards {
  /// Shows them in [window].
  const BlockPlanningWizards(this.window);

  /// The window.
  final BlockHost window;

  @override
  Future<bool> show(
    BuildContext context, {
    required String title,
    required List<BlockWizardStep> steps,
    required Listenable changes,
    required String Function() startLabel,
    required Future<bool> Function() start,
    required bool Function() canCancel,
  }) => window.wizard(
    context,
    title: title,
    steps: steps,
    changes: changes,
    startLabel: startLabel,
    start: start,
    canCancel: canCancel,
  );
}

/// The limits of [machine] as [window] knows them, 1.0 for none or for a factor outside what the limits line allows.
PlanningLimits limitsOf(BlockHost window, BlockMachine? machine) {
  if (machine == null) return PlanningLimits.ones;
  try {
    final limits = window.limits(machine.id);
    return PlanningLimits(
      services: limits.services,
      machines: limits.machines,
      polling: limits.polling,
      retries: limits.retries,
    );
  } on Object {
    return PlanningLimits.ones;
  }
}

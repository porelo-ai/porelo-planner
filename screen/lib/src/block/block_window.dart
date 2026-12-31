import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectRow, TaskRefusal;

import '../shared/client.dart';
import '../shared/hooks.dart';
import '../shared/planning_limits.dart';
import '../shared/planning_machines.dart';
import 'machine_planner.dart' show listedMachine;
import 'planner_project_list.dart';
import '../plans/planning_client.dart';
import '../plans/planner_source.dart';
import '../plans/start_hooks.dart';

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
  PlannerSource source, {
  String? project,
}) => providerMachineOf(
  machines,
  client,
  client.providers.where((provider) => identical(provider.planner, source)).firstOrNull,
  project: project,
);

/// The machine [provider] of [client] stands for, as [planningMachineOf] names it.
BlockMachine? providerMachineOf(
  Iterable<BlockMachine> machines,
  PlanningClient client,
  PlanningProvider? provider, {
  String? project,
}) {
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

/// A refusal of the window in the screen's words, so it reads there as every other refusal does.
Exception planningRefusalOf(BlockRefusal refused) => refused.notOffered
    ? PlanningUnsupported(refused.words)
    : PlanningRefusal(refused.name, {...refused.parameters}, refused.words);

/// Where an analysis is shown: the window as the block of its pages asks it, and its place there.
typedef AnalysisPlace = ({BlockHost window, PlanningPlace place});

/// The window, as the screen asks it: the block's place, and the window's base functions for the planner on this
/// computer, whose vault is the only one a planner the block reaches uses.
class BlockPlanningHost
    implements
        PlanningHost,
        PlanningForgeAccess,
        PlanningVaultUnlock,
        PlanningMachineProjects,
        PlanningMachinePage,
        PlanningAnalyses,
        PlanningConversation,
        PlanningConsole,
        PlanningFiles {
  /// Asks [window]; [planner] is the provider's name of this computer's planner, null for none.
  ///
  /// [read] gives the place a text of the window names, and [open] the block's first page of a project.
  BlockPlanningHost(
    this.window, {
    required this.planner,
    required this.read,
    required this.open,
    this.listed,
    this.machineId,
    this.analysisPlace,
  });

  /// Where an analysis of this host's machine is shown: the window of the block whose pages show it, and its place
  /// there; null for a window that shows none, or none beyond the pages shown.
  final AnalysisPlace? Function(String project, String? source, String analysis, String? plan)? analysisPlace;

  /// The place of the block's own pages a text of the window names.
  final PlanningPlace Function(String? text) read;

  /// The block's first page of a project.
  final PlanningPlace Function(String project) open;

  /// The machine whose planner this host stands for; null for this computer's.
  final String? machineId;

  /// What this machine's planner lists; null for a client that lists no projects.
  final PlannerProjectList? listed;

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
  }

  @override
  void removeListener(VoidCallback listener) {
    window.removeListener(listener);
  }

  @override
  BlockMachine? get machine => listedMachine(window, machineId);

  @override
  List<BlockMachine> get machines => window.machines.value;

  @override
  Listenable get changes => Listenable.merge([window.machines, ?listed]);

  @override
  bool get listsProjects => listed != null;

  @override
  List<ProjectRow>? get projects => listed?.value;

  @override
  PlanningProjectsGap get gap => listed?.gap ?? PlanningProjectsGap.noAnswer;

  @override
  void goTo(BlockMachine machine, String project) =>
      window.go(BlockPlace(place: open(project).written, machine: machine.id));

  @override
  PlanningPlace get place => read((window.place ?? drawn)?.place);

  /// Names the machine of every place, this computer's as the window lists it when the screen goes there: the rows
  /// stand under each machine, and a place of no machine selects none.
  @override
  void go(PlanningPlace place) =>
      window.go(BlockPlace(place: place.written, machine: machineId ?? listedMachine(window, null)?.id));

  @override
  void openAnalysis({required String project, required String analysis, String? source, String? plan}) {
    final shown = analysisPlace?.call(project, source, analysis, plan);
    shown?.window.go(BlockPlace(place: shown.place.written, machine: machineId ?? listedMachine(window, null)?.id));
  }

  @override
  Future<void> openLink(Uri address) => window.openLink(address);

  @override
  void openNeedsYou() => window.openNeedsYou();

  @override
  Future<String?> chooseFile() => _chosen(window.chooseFile);

  @override
  Future<String?> chooseSaveLocation(String suggestedName) => _chosen(() => window.chooseSaveLocation(suggestedName));

  static Future<String?> _chosen(Future<String?> Function() ask) async {
    try {
      return await ask();
    } on BlockRefusal catch (refused) {
      throw planningRefusalOf(refused);
    }
  }

  /// Opens the vault only for this computer's planner; one unlock at a time, so a second ask while the first still
  /// waits on the person opens nothing more.
  @override
  Future<bool> unlockVault({required String provider}) {
    if (_unlocking case (final key, final running)) return key == provider ? running : Future.value(false);
    final unlocking = _here(provider, 'opened no vault', (machine) => window.unlockVault(machine));
    _unlocking = (provider, unlocking);
    return unlocking.whenComplete(() => _unlocking = null);
  }

  /// Opens a machine's page by the window's base function: the host's own machine where it stands for one, since a
  /// planner of another machine is named by its service and never by that machine; otherwise the machine named
  /// [provider], or this computer's for its own planner; [section] names the entry of that page to open.
  @override
  bool openMachinePage({required String provider, String? section}) {
    final machine = _machineOf(provider);
    if (machine == null) return false;
    window.openMachine(machine.id, section: section);
    return true;
  }

  /// Has the window open the chat on the machine [openMachinePage] would show.
  @override
  Future<void> openConversation({
    required String provider,
    required String project,
    required String conversation,
  }) async {
    final machine = _listed(provider);
    try {
      await window.openConversation(machine.id, project, conversation);
    } on BlockRefusal catch (refused) {
      throw planningRefusalOf(refused);
    }
  }

  @override
  bool get canShowConsole => window.canShowConsole;

  @override
  void showConsole({required String provider, required String project, required String task, required String agent}) =>
      window.showConsole(BlockTask(machine: _listed(provider).id, project: project, name: task), agent);

  @override
  void closeConsole({required String provider, required String project, required String task}) {
    final machine = _machineOf(provider);
    if (machine != null) window.closeConsole(BlockTask(machine: machine.id, project: project, name: task));
  }

  /// The machine [_machineOf] finds, or the refusal that says the window lists none.
  BlockMachine _listed(String provider) =>
      _machineOf(provider) ??
      (throw PlanningRefusal('NoMachine', const {}, 'This window does not list the machine "$provider".'));

  BlockMachine? _machineOf(String provider) {
    if (machineId != null) return listedMachine(window, machineId);
    final machines = window.machines.value;
    return machines.where((each) => each.name == provider).firstOrNull ??
        (provider == planner ? machines.where((each) => each.isThisComputer).firstOrNull : null);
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
  /// Asks [window] for the agents of the machine [machineOf] names for a source; [project] is the one the person plans.
  const BlockPlanningAgents(this.window, this.client, {required this.project, required this.machineOf});

  /// The window.
  final BlockHost window;

  /// The providers of planning.
  final PlanningClient client;

  /// The project the person plans, whose machine a planner named as no machine starts on.
  final String? Function() project;

  /// The machine whose planner provides a source, for the project.
  final BlockMachine? Function(PlannerSource source, String? project) machineOf;

  @override
  Future<BlockAgents> on(PlannerSource source) async {
    final machine = machineOf(source, project());
    if (machine == null) {
      final followed = client.providers.any((provider) => identical(provider.planner, source));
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

  @override
  BlockSignIn? signIn(PlannerSource source) {
    final machine = machineOf(source, project());
    return machine == null ? null : _signInOn(window, machine);
  }

  @override
  AssistantMachine assistantOn(PlannerSource source, String project) {
    final machine = machineOf(source, project);
    if (machine == null) {
      throw PlanningRefusal('NoMachine', const {}, 'This window knows no machine that carries $project.');
    }
    return _BlockAssistantMachine(window, machine);
  }
}

/// The sign-in of [window] on [machine]; null where the window refuses one, since the machine's answer to the start
/// decides then.
BlockSignIn? _signInOn(BlockHost window, BlockMachine machine) {
  try {
    return window.signIn(machine.id);
  } on BlockRefusal catch (refused) {
    window.log(BlockLogLevel.warn, 'The window shows no sign-in: ${refused.name}.', machine: machine.id);
    return null;
  }
}

/// The window's words for a start the machine of a provider refused.
class BlockRefusedStarts implements PlanningRefusedStarts {
  /// Asks [window] for the machine [machineOf] names for a source and a project.
  const BlockRefusedStarts(this.window, this.machineOf);

  /// The window.
  final BlockHost window;

  /// The machine whose planner provides a source, for the project.
  final BlockMachine? Function(PlannerSource source, String? project) machineOf;

  @override
  String? words(PlannerSource source, String project, TaskRefusal refusal, {String? agentLabel}) {
    final machine = machineOf(source, project);
    if (machine == null) return null;
    return window.refusedStartWords(
      machine.id,
      refusal.name,
      parameters: refusal.parameters,
      detail: refusal.detail.trim().isEmpty ? null : refusal.detail,
      agentLabel: agentLabel,
    );
  }
}

/// One machine of the window an assistant runs on.
class _BlockAssistantMachine implements AssistantMachine {
  const _BlockAssistantMachine(this.window, this.machine);

  final BlockHost window;
  final BlockMachine machine;

  @override
  String get name => machine.name;

  @override
  Future<BlockAgents> agents() => window.agents(machine.id);

  // An assistant runs in no repository of its own, which the window's contract calls a discussion.
  @override
  Future<String?> whyNot() => window.whyNotStart(machine.id, discussion: true);

  @override
  BlockSignIn? signIn() => _signInOn(window, machine);
}

/// The starts and tasks the window tells of one machine.
@immutable
class BlockMachineStarts implements MachineStarts {
  /// Asks [window] of the machine whose id is [machine].
  const BlockMachineStarts(this.window, this.machine);

  /// The window.
  final BlockHost window;

  /// The machine's id.
  final String machine;

  @override
  ValueListenable<List<BlockStart>?> get starts => window.starts(machine);

  @override
  ValueListenable<List<BlockTaskRow>?> get tasks => window.tasks(machine);

  @override
  Future<void> stop(String id) => _asked(() => window.stopStart(machine, id));

  @override
  String refusedWords(String name, {Map<String, Object?> parameters = const {}, String? detail, String? agentLabel}) =>
      window.refusedStartWords(machine, name, parameters: parameters, detail: detail, agentLabel: agentLabel);

  @override
  Future<bool> signIn(String agent, {String? label}) => _asked(() => window.openSignIn(machine, agent, label: label));

  @override
  Future<bool> unlockVault() => _asked(() => window.unlockVault(machine));

  @override
  String? whyNotOpen(BlockTask task) => window.whyNotOpen(task);

  @override
  void openTerminal(BlockTask task) {
    try {
      window.openTerminal(task, startedNow: true);
    } on BlockRefusal catch (refused) {
      throw planningRefusalOf(refused);
    }
  }

  static Future<T> _asked<T>(Future<T> Function() ask) async {
    try {
      return await ask();
    } on BlockRefusal catch (refused) {
      throw planningRefusalOf(refused);
    }
  }

  @override
  bool operator ==(Object other) =>
      other is BlockMachineStarts && identical(other.window, window) && other.machine == machine;

  @override
  int get hashCode => Object.hash(window, machine);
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
    String Function()? head,
    WidgetBuilder? lead,
  }) => window.wizard(
    context,
    title: title,
    steps: steps,
    changes: changes,
    startLabel: startLabel,
    start: start,
    canCancel: canCancel,
    head: head,
    lead: lead,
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

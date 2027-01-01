import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_planning/src/block/block_window.dart';
import 'package:porelo_planning/src/block/board_block.dart';
import 'package:porelo_planning/src/block/planning_core.dart';
import 'package:porelo_planning/src/block/plans_block.dart';
import 'package:porelo_planning/src/block/seen_marks.dart';
import 'package:porelo_planning/src/board/board_place.dart';
import 'package:porelo_planning/src/board/planning_board.dart';
import 'package:porelo_planning/src/plans/machine_plans.dart';
import 'package:porelo_planning/src/plans/plan_keys.dart';
import 'package:porelo_planning/src/plans/planning_client.dart';
import 'package:porelo_planning/src/plans/plans_place.dart';
import 'package:porelo_planning/src/plans/start_hooks.dart';
import 'package:porelo_planning/src/shared/hooks.dart';
import 'package:porelo_planning/src/shared/planning_machines.dart';

/// Whether [text] is a place of the plans' block: its places always name their view.
bool isPlansPlace(String? text) => text != null && PlansView.values.any((view) => text.contains('view=${view.name}'));

/// The place [text] names, of the block it belongs to.
PlanningPlace placeOf(String? text) => isPlansPlace(text) ? PlansPlace.of(text) : BoardPlace.of(text);

/// [window] as the board's pages of the machine [machineId] ask it, this computer's without one.
BlockPlanningHost boardWindow(BlockHost window, {required String? planner, String? machineId}) => BlockPlanningHost(
  window,
  planner: planner,
  machineId: machineId,
  read: BoardPlace.of,
  open: (project) => BoardPlace(project: project),
);

/// Both blocks of one window over one core, seen as the window sees them together: a place leads to the block it
/// belongs to, and what each says stands side by side, the board's first.
class BothBlocks implements Block {
  /// Stands both up in [host], as `planningBlocks` does.
  BothBlocks(this.host, {PlanningClient? client, String? planner, PlanningClient Function(String machine)? othersOf}) {
    final board = SideHost(host, plans: false);
    final plans = SideHost(host, plans: true);
    core = PlanningCore(board: board, plans: plans, client: client, planner: planner, othersOf: othersOf);
    boardBlock = BoardBlock.over(core, board);
    plansBlock = PlansBlock.over(core, plans);
  }

  final BlockHost host;
  late final PlanningCore core;
  late final BoardBlock boardBlock;
  late final PlansBlock plansBlock;

  final _entries = <String?, _Joined<BlockEntry>>{};
  late final _panels = _Joined<BlockPanel>(boardBlock.panels, plansBlock.panels);

  PlanningClient get client => core.here.client;
  MachineBoards get boards => core.here.boards;
  MachinePlans get plans => core.here.plans!;
  MachineBoards? boardsOfMachine(String machine) => core.others[machine]?.boards;
  PlanningMachineProjects get machineProjects => boardBlock.side.windowOf(core.here);
  PlanKeys get keys => core.tools!.keys;
  SeenMarks get seen => core.tools!.seen;
  PlanningTaskChanges get work => core.tools!.work;

  Block _of(BlockPlace place) => isPlansPlace(place.place) ? plansBlock : boardBlock;

  @override
  ValueListenable<List<BlockEntry>> entries(String? machine) =>
      _entries.putIfAbsent(machine, () => _Joined(boardBlock.entries(machine), plansBlock.entries(machine)));
  @override
  Widget page(BlockPlace place, BlockPageFrame frame) => _of(place).page(place, frame);
  @override
  String title(BlockPlace place) => _of(place).title(place);
  @override
  BlockPlace? above(BlockPlace place) => _of(place).above(place);
  @override
  ValueListenable<List<BlockPanel>> get panels => _panels;
  @override
  Listenable get tasks => plansBlock.tasks;
  @override
  Map<BlockSlot, WidgetBuilder> decorate(BlockTask task) => plansBlock.decorate(task);
  @override
  List<BlockCommand> commands(String? machine) => [...boardBlock.commands(machine), ...plansBlock.commands(machine)];
  @override
  ValueListenable<List<String>> get about => boardBlock.about;
  @override
  List<String> get logFiles => [...boardBlock.logFiles, ...plansBlock.logFiles];
  @override
  Future<BlockLevelAnswer> level(BlockLogLevel level) async {
    final answer = await boardBlock.level(level);
    await plansBlock.level(level);
    return answer;
  }

  @override
  Future<bool> mayLeave(BuildContext context, {bool closing = false}) => boardBlock.mayLeave(context, closing: closing);
  @override
  bool get asksToLeave => boardBlock.asksToLeave;
  @override
  Future<void> refresh() => Future.wait([boardBlock.refresh(), plansBlock.refresh()]);

  @override
  String get id => 'both';
  @override
  String get name => 'Both';
  @override
  List<BlockHelp> get help => [...boardBlock.help, ...plansBlock.help];
  @override
  BlockTaskFacts? taskFacts(BlockTask task) => plansBlock.taskFacts(task);
  @override
  Set<BlockReported> reports(BlockTask task) => plansBlock.reports(task);
  @override
  Future<String?> forgetProject(String machine, String project) => boardBlock.forgetProject(machine, project);

  @override
  void dispose() {
    boardBlock.dispose();
    plansBlock.dispose();
  }
}

class _Joined<T> extends ChangeNotifier implements ValueListenable<List<T>> {
  _Joined(this._first, this._second) {
    _first.addListener(notifyListeners);
    _second.addListener(notifyListeners);
  }

  final ValueListenable<List<T>> _first;
  final ValueListenable<List<T>> _second;

  @override
  List<T> get value => [..._first.value, ..._second.value];
}

/// The window as one of the two blocks sees it: its place is the window's only while that is one of the block's own.
class SideHost implements BlockHost {
  /// Passes everything on to [_window]; [plans] tells which block this is for.
  SideHost(this._window, {required this.plans});

  final BlockHost _window;
  final bool plans;

  @override
  BlockPlace? get place => switch (_window.place) {
    final place? when isPlansPlace(place.place) == plans => place,
    _ => null,
  };

  @override
  Future<void> certifyTask(BlockTask task, DateTime until) => _window.certifyTask(task, until);

  @override
  ValueListenable<List<BlockMachine>> get machines => _window.machines;

  @override
  ValueListenable<List<BlockTaskRow>?> tasks(String machine) => _window.tasks(machine);

  @override
  ValueListenable<List<BlockStart>?> starts(String machine) => _window.starts(machine);

  @override
  Future<void> stopStart(String machine, String id) => _window.stopStart(machine, id);

  @override
  void holdStarts(String machine, List<BlockHeldStart> starts) => _window.holdStarts(machine, starts);

  @override
  Future<List<BlockTaskRow>> readTasks(String machine) => _window.readTasks(machine);

  @override
  ValueListenable<String?> get chosenProject => _window.chosenProject;

  @override
  Future<String?> whyNotStart(String machine, {bool discussion = false}) =>
      _window.whyNotStart(machine, discussion: discussion);

  @override
  Future<BlockRun> run(String machine, List<String> argv) => _window.run(machine, argv);

  @override
  Future<void> terminal(String machine, {String? typedLine, String? title, String? explanation}) =>
      _window.terminal(machine, typedLine: typedLine, title: title, explanation: explanation);

  @override
  String? get runtimeDirectory => _window.runtimeDirectory;

  @override
  void openMachine(String machine, {String? section}) => _window.openMachine(machine, section: section);

  @override
  Future<void> openConversation(String machine, String project, String conversation) =>
      _window.openConversation(machine, project, conversation);

  @override
  bool get canShowConsole => _window.canShowConsole;

  @override
  void showConsole(BlockTask task, String agent) => _window.showConsole(task, agent);

  @override
  void closeConsole(BlockTask task) => _window.closeConsole(task);

  @override
  void openTask(BlockTask task) => _window.openTask(task);

  @override
  void openTerminal(BlockTask task, {bool startedNow = false}) => _window.openTerminal(task, startedNow: startedNow);

  @override
  String? whyNotOpen(BlockTask task) => _window.whyNotOpen(task);

  @override
  Future<BlockAgents> agents(String machine) => _window.agents(machine);

  @override
  Future<bool> openSignIn(String machine, String agent, {String? label}) =>
      _window.openSignIn(machine, agent, label: label);

  @override
  BlockSignIn signIn(String machine) => _window.signIn(machine);

  @override
  String refusedStartWords(
    String machine,
    String name, {
    Map<String, Object?> parameters = const {},
    String? detail,
    String? agentLabel,
  }) => _window.refusedStartWords(machine, name, parameters: parameters, detail: detail, agentLabel: agentLabel);

  @override
  Future<bool> unlockVault(String machine) => _window.unlockVault(machine);

  @override
  Future<bool> handOnForgeToken(String machine, String origin) => _window.handOnForgeToken(machine, origin);

  @override
  Future<bool> wizard(
    BuildContext context, {
    required String title,
    required List<BlockWizardStep> steps,
    required Listenable changes,
    required String Function() startLabel,
    required Future<bool> Function() start,
    required bool Function() canCancel,
    String Function()? head,
    WidgetBuilder? lead,
  }) => _window.wizard(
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

  @override
  Future<BlockConnection> connect(String machine, BlockService service) => _window.connect(machine, service);

  @override
  Stream<BlockCertifyEvent> certify(
    String machine,
    String project,
    String purpose,
    int count,
    DateTime until, {
    required BlockRelease release,
  }) => _window.certify(machine, project, purpose, count, until, release: release);

  @override
  DateTime? latestReleaseEnd() => _window.latestReleaseEnd();

  @override
  BlockLimits limits(String machine) => _window.limits(machine);

  @override
  Future<void> get limitsAsked => _window.limitsAsked;

  @override
  Future<String?> chooseDirectory({String? initial}) => _window.chooseDirectory(initial: initial);

  @override
  Future<String?> chooseFile() => _window.chooseFile();

  @override
  Future<String?> chooseSaveLocation(String suggestedName) => _window.chooseSaveLocation(suggestedName);

  @override
  Future<void> openLink(Uri address) => _window.openLink(address);

  @override
  void go(BlockPlace place) => _window.go(place);

  @override
  void openNeedsYou([String? panel]) => _window.openNeedsYou(panel);

  @override
  BlockStore get store => _window.store;

  @override
  void say(String words, {String? machine}) => _window.say(words, machine: machine);

  @override
  void log(BlockLogLevel level, String words, {String? machine}) => _window.log(level, words, machine: machine);

  @override
  ValueListenable<BlockLogLevel> get logLevel => _window.logLevel;

  @override
  void addListener(VoidCallback listener) => _window.addListener(listener);

  @override
  void removeListener(VoidCallback listener) => _window.removeListener(listener);
}

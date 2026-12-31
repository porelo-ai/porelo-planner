import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show OpenAnalysis;

import '../board/board_place.dart';
import '../board/planning_board.dart';
import '../board/ui/planning_leave.dart';
import '../plans/analysis_models.dart';
import '../plans/analysis_source.dart';
import '../plans/machine_plans.dart';
import '../plans/open_analyses.dart';
import '../plans/plan_keys.dart';
import '../plans/planner_source.dart';
import '../plans/planning_client.dart';
import '../plans/plans_place.dart';
import '../plans/start_hooks.dart';
import '../shared/hooks.dart';
import '../shared/planning_machines.dart';
import '../shared/reading.dart';
import 'block_key_certifier.dart';
import 'block_window.dart';
import 'block_work.dart';
import 'held_starts.dart';
import 'kept_preferences.dart';
import 'local_planner.dart';
import 'machine_planner.dart';
import 'planner_project_list.dart';
import 'seen_marks.dart';

/// An open analysis of [project], which the provider [source] plans.
typedef ShownAnalysis = ({String project, String source, OpenAnalysis analysis});

/// What the board's and the plans' block of one window share: one connection to each machine's planner and one set of
/// boards over it, so with both blocks each project is still read once. It lives until the last of its blocks is
/// released.
class PlanningCore extends ChangeNotifier {
  /// Serves a board's block that asks [board], a plans' block that asks [plans], or both. [client] is the planner drawn
  /// in place of this account's own, and [planner] the provider's name of this computer's planner, the only one the
  /// window unlocks a vault or hands a token on for; without a [client] the core reaches this account's planner itself
  /// and lets go of it at the end. [othersOf], where given, hands the planner of each other machine opened, which the
  /// core never disposes; without it each is reached through the window.
  PlanningCore({this.board, BlockHost? plans, PlanningClient? client, String? planner, this._othersOf})
    : assert(board != null || plans != null, 'a core serves at least one block'),
      _plansHost = plans,
      planner = planner ?? (client == null ? LocalPlanner.name : null),
      host = (board ?? plans)! {
    tools = plans == null ? null : PlanTools._(this, plans);
    here = PlanningMachine._(this, null, client ?? plannerOfMachine(host), own: client == null);
    _hosts = {?board, ?plans};
    host.machines.addListener(changed);
    for (final each in _hosts) {
      each.addListener(changed);
    }
    changed();
    if (here._own) unawaited(here.reach());
  }

  /// The window as the board's block asks it; null where no board's block is served.
  final BlockHost? board;

  final BlockHost? _plansHost;

  /// The window, for what both blocks need of it: its machines and the connections to them.
  final BlockHost host;

  /// The provider's name of this computer's planner; null for none.
  final String? planner;

  final PlanningClient Function(String machine)? _othersOf;
  late final Set<BlockHost> _hosts;

  /// What only the runs and plans need of the window; null where no plans' block is served.
  late final PlanTools? tools;

  /// This computer's planner with its boards and plans.
  late final PlanningMachine here;

  /// The other machines' planners, reached for the boards opened from those machines' rows.
  final others = <String, PlanningMachine>{};

  /// The boards' view choices, kept in the window's store.
  late final preferences = KeptPreferences(host.store, onProblem: logged);

  final _sides = <PlanningSide>{};
  PlanningSide? _drawn;
  PlanningMachine? _shown;

  /// The place whose project was selected last; one choice is applied once, so a project chosen on a board stands.
  String? _selectedAt;
  bool _disposed = false;
  bool _plansReleased = false;

  /// Whether the runs and plans are served now, so the boards' places are filled.
  bool get servesPlans => tools != null && !_plansReleased;

  /// Whether the core is gone.
  bool get isDisposed => _disposed;

  /// Says [words] as a warning in the window's log.
  void logged(String words) => host.log(BlockLogLevel.warn, words);

  /// Every machine reached, this computer first.
  Iterable<PlanningMachine> get machines => [here, ...others.values];

  /// Whether this computer's planner is reached, so what its boards say can be relied on.
  bool get reached => switch (here.client) {
    PlanningReach(notReached: _?) => false,
    _ => true,
  };

  /// Takes part as one block, asking [window]; [read] gives the place a text of that block names, [open] its first page
  /// of a project.
  PlanningSide hold(
    BlockHost window, {
    required PlanningPlace Function(String? text) read,
    required PlanningPlace Function(String project) open,
  }) {
    final side = PlanningSide._(this, window, read, open);
    _sides.add(side);
    return side;
  }

  /// The side whose page the window shows, else the one drawn last.
  PlanningSide? get _side => _sides.where((side) => side.host.place != null).firstOrNull ?? _drawn;

  BlockPlace? get _at => _side?.at;

  /// The place shown, or the one drawn last while the window holds none; null before any was.
  PlanningPlace? get place => switch (_side) {
    final side? => side.read(side.at?.place),
    null => null,
  };

  /// [place] where it is one of this computer; null where another machine's is shown, whose project is none of this
  /// computer's.
  PlanningPlace? get placeHere {
    final machine = _at?.machine;
    return machine == null || machine == listedMachine(host, null)?.id ? place : null;
  }

  /// The page drawn last, over which a form the person asked for is shown.
  BuildContext? get page => _drawn?.page;

  /// The machine [place] names where it is another one, its planner reached now; this computer otherwise.
  PlanningMachine machineAt(BlockPlace place) {
    final machine = place.machine;
    if (machine == null || machine == listedMachine(host, null)?.id) return here;
    return others.putIfAbsent(machine, () => PlanningMachine._(this, machine, null));
  }

  /// The machine whose id is [id] as far as it was reached; null for none.
  PlanningMachine? reachedMachine(BlockMachine machine) => machine.isThisComputer ? here : others[machine.id];

  /// The machine whose planner provides [source]: the machine of the board's own page where another machine's planner
  /// does, else the one this computer's client names for it.
  BlockMachine? machineOf(PlannerSource source, String? project) {
    for (final other in others.values) {
      if (other.client.providers.any((provider) => identical(provider.planner, source))) {
        return listedMachine(host, other.id);
      }
    }
    return planningMachineOf(host.machines.value, here.client, source, project: project);
  }

  /// The provider whose planner runs on [machine]: this computer's own by the machine's name or the planner's, another
  /// machine's by the way that machine was reached, whatever its name; null while none is reached.
  PlanningProvider? providerOf(BlockMachine machine) {
    final providers = reachedMachine(machine)?.client.providers.where((each) => each.connected);
    if (!machine.isThisComputer) return providers?.firstOrNull;
    return providers?.where((each) => each.name == machine.name).firstOrNull ??
        providers?.where((each) => each.name == LocalPlanner.name).firstOrNull;
  }

  /// The open analyses of the projects [machine]'s planner plans, each project's oldest first.
  List<ShownAnalysis> analysesOn(BlockMachine machine) => switch (providerOf(machine)) {
    final PlanningProvider provider when provider.planner is AnalysesOffered => [
      for (final project in provider.projects)
        for (final each in (provider.planner as AnalysesOffered).analyses.open.of(project))
          (project: project, source: provider.name, analysis: each),
    ],
    _ => const [],
  };

  /// The analysis [task] works for, on the machine that lists the task; null for a task of none.
  ShownAnalysis? analysisOf(BlockTask task) => switch (host.machines.value
      .where((each) => each.id == task.machine)
      .firstOrNull) {
    // The planner names its machine by the host's own name, which is not the window's: the machine is the planner's.
    final machine? =>
      analysesOn(machine)
          .where((each) => each.analysis.tasks.any((its) => its.project == task.project && its.name == task.name))
          .firstOrNull,
    null => null,
  };

  /// Where an analysis is shown: one of a plan's draft at its plan, any other over the board; null where the window has
  /// no block for it.
  AnalysisPlace? analysisPlace(String project, String? source, String analysis, String? plan) {
    if (tools case final tools? when plan != null) {
      final place = PlansPlace(
        project: project,
        source: source,
        view: PlansView.analysis,
        plan: plan,
        analysis: analysis,
      );
      return (window: tools.host, place: place);
    }
    return switch (board) {
      final board? => (window: board, place: BoardPlace(project: project, source: source).analyzing(analysis)),
      null => null,
    };
  }

  /// [analysisPlace] of [shown].
  AnalysisPlace? placeOfAnalysis(ShownAnalysis shown) =>
      analysisPlace(shown.project, shown.source, shown.analysis.analysis, shown.analysis.plan);

  /// How many items ask the person on [machine], from its planner's list of projects: null where that planner does
  /// not answer.
  int? waitingOn(BlockMachine machine) {
    final shown = reachedMachine(machine);
    final rows = shown?.projectList?.value;
    if (shown == null || rows == null) return null;
    var total = 0;
    for (final row in rows.where((row) => row.plannedHere)) {
      final board = shown.boards.selected;
      final count = board != null && board.project == row.name && board.live && shown.boards.isShown(board)
          ? shown.needsCount(board)
          : row.needsYou;
      if (count == null) return null;
      total += count;
    }
    return total;
  }

  /// Takes what changed in the window, its machines or a planner, and tells the blocks.
  void changed() {
    if (_disposed) return;
    for (final side in _sides) {
      side._placeThisComputer();
    }
    preferences.keep();
    final machines = host.machines.value;
    // A machine the window no longer lists or watches has no planner to ask, unless its page is open; each other
    // watched machine's planner is reached at once, since its list gives the counts of its rows as well as its boards'
    // projects.
    others.removeWhere((id, other) {
      // The open page's planner stays, so the page can say that the window lists its machine no longer.
      final gone =
          !machines.any((machine) => machine.id == id && machine.watched && !machine.isThisComputer) &&
          _sides.every((side) => side.host.place?.machine != id);
      if (gone) other._leave();
      return gone;
    });
    for (final machine in machines) {
      if (machine.watched && !machine.isThisComputer) {
        others.putIfAbsent(machine.id, () => PlanningMachine._(this, machine.id, null));
      }
    }
    for (final machine in this.machines) {
      machine._followAnalyses();
    }
    _selectKept();
    notifyListeners();
  }

  /// The board shows the selected project, so a saved place selects the one it names, once per place, on the boards of
  /// the machine the place names: another machine's once its boards are made. A place that names a story selects its
  /// project too, so the story is read from that project's own board and stream.
  void _selectKept() {
    final at = _at;
    final machine = at?.machine;
    final shown = machine == null || machine == listedMachine(host, null)?.id ? here : others[machine];
    // Only the shown machine's boards follow their selected project: every other machine's stream is let go first.
    // The selected project's stream stays open while no page is shown: Needs you resends and drops its held saves only
    // on a live board, whose held saves only that stream's saves events tell; the keys its running plans want and the
    // tasks of the window's other pages come from its work, read when the stream's frame changed it; and a project not
    // followed would read its work only on a change of its listed count.
    if (!identical(shown, _shown)) {
      _shown = shown;
      for (final each in machines) {
        if (!identical(each, shown)) each.boards.watching = false;
      }
      shown?.boards.watching = true;
    }
    final key = at == null ? null : '${at.machine}\u0000${at.place}';
    if (key == _selectedAt || shown == null) return;
    // Taken as applied before the boards tell of the choice, so their notice does not choose again; a project they do
    // not hold yet stays chosen and is shown once they do.
    _selectedAt = key;
    final place = this.place;
    final boards = shown.boards;
    final selected = boards.selected;
    if (place?.project case final project?
        when selected?.project != project || place!.source != null && boards.sourceOf(selected!) != place.source) {
      boards.select(project, source: place!.source);
    }
  }

  Future<void>? _refreshing;

  /// Reads this computer's list and the shown board anew; asked again while it runs, the same read answers.
  Future<void> refresh() => _refreshing ??= _refresh().whenComplete(() => _refreshing = null);

  Future<void> _refresh() async {
    final machine = _at?.machine;
    final shown = machine == null || machine == listedMachine(host, null)?.id ? here : others[machine];
    await Future.wait([
      if (here.client case final LocalPlanner planner) planner.refresh() else here.reach(),
      if (shown?.boards.selected case final board?) board.reloadPlanning(),
    ]);
  }

  /// The planner's log file on this computer, where it names one.
  List<String> get logFiles => switch (here.client) {
    LocalPlanner(:final log?) => [log],
    _ => const [],
  };

  /// Tells this computer's planner the [level] chosen.
  Future<BlockLevelAnswer> level(BlockLogLevel level) async => switch (here.client) {
    final LocalPlanner planner => await planner.level(level),
    _ => const BlockLevelAnswer(null, whyNot: 'The planner that answers takes no log level from this window.'),
  };

  Future<bool>? _leaving;

  /// Asks before leaving while a save waits for its answer; asked again while it asks, the same answer counts, since
  /// both blocks hold the same boards.
  Future<bool> mayLeave(BuildContext context, {required bool closing}) async {
    if (!here.boards.hasPendingMoves) return true;
    return _leaving ??= confirmPlanningLeave(
      context,
      here.boards.pendingBoards,
      quitting: closing,
    ).whenComplete(() => _leaving = null);
  }

  void _release(PlanningSide side) {
    if (!_sides.remove(side)) return;
    if (identical(_drawn, side)) _drawn = null;
    if (_sides.isEmpty) return dispose();
    if (identical(side.host, _plansHost)) {
      _plansReleased = true;
      for (final machine in machines) {
        for (final board in machine.boards.sources) {
          board.placesChanged();
        }
      }
    }
    changed();
  }

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    preferences.keep();
    host.machines.removeListener(changed);
    for (final each in _hosts) {
      each.removeListener(changed);
    }
    for (final machine in machines) {
      machine._dispose();
    }
    others.clear();
    tools?._dispose();
    super.dispose();
  }
}

/// One block's part in the core: its window, its places and its page.
class PlanningSide {
  PlanningSide._(this.core, this.host, this.read, this._open);

  /// What the blocks share.
  final PlanningCore core;

  /// The window as this block asks it.
  final BlockHost host;

  /// The place a text of the block names.
  final PlanningPlace Function(String? text) read;

  final PlanningPlace Function(String project) _open;

  /// The page's context, where a form the person asked for on it is shown.
  BuildContext? page;

  BlockPlace? _shownPlace;
  final _windows = Expando<BlockPlanningHost>();

  /// Where the block stands, or stood when its page was drawn last.
  BlockPlace? get at => host.place ?? _shownPlace;

  /// The window as [machine]'s pages of this block ask it.
  BlockPlanningHost windowOf(PlanningMachine machine) => _windows[machine] ??= BlockPlanningHost(
    host,
    planner: machine.id == null ? core.planner : null,
    read: read,
    open: _open,
    listed: machine.projectList,
    machineId: machine.id,
    analysisPlace: core.analysisPlace,
  );

  /// Takes [place] as the one drawn and answers its machine, whose plans are read once from then on.
  PlanningMachine drawn(BlockPlace place) {
    final machine = core.machineAt(place);
    windowOf(machine).drawn = place;
    _shownPlace = place;
    core._drawn = this;
    core._selectKept();
    // The machine's plans are read once its first page is shown, so the rail counts them from then on; the Plans page
    // reads them anew each time it opens. Blocks whose pages were never shown ask for none.
    if (core.servesPlans) {
      if (machine.plans?.plans case final list?
          when list.offered && list.readAt == null && list.failed == null && !list.reading) {
        unawaited(list.read());
      }
    }
    return machine;
  }

  /// The place of [at]'s page above it, as the block's own place; null for none.
  BlockPlace? placeOf(BlockPlace place, PlanningPlace? above) =>
      above == null ? null : BlockPlace(machine: place.machine ?? listedMachine(host, null)?.id, place: above.written);

  /// What a story or an issue stands under: the story for an issue of one, else the view. An issue of no story, named
  /// under the empty story, stands under the view, as a story does.
  PlanningPlace aboveItem(PlanningPlace at) =>
      at.to(project: at.project, source: at.source, story: at.issue == null || at.story!.isEmpty ? null : at.story);

  /// The row of the story opened, under the row [parent] of the page it was opened from; null for none.
  BlockEntry? openedUnder(String parent) {
    final place = read(host.place?.place);
    return host.place == null || place.story == null
        ? null
        : BlockEntry(
            id: 'story',
            parent: parent,
            place: place.to(project: place.project, source: place.source, story: place.story).written,
            label: '› ${place.story}',
            icon: Icons.article_outlined,
          );
  }

  /// The rows of [machine]'s open analyses this block shows, under the row [parent], each with how it stands beside it.
  List<BlockEntry> analysesUnder(String parent, BlockMachine machine) {
    final open = core.analysesOn(machine);
    final several = {for (final each in open) each.project}.length > 1;
    return [
      for (final each in open)
        if (core.placeOfAnalysis(each) case final way? when identical(way.window, host))
          BlockEntry(
            id: 'analysis ${each.project} ${each.analysis.analysis}',
            parent: parent,
            place: (_placeShowing(each, machine) ?? way.place).written,
            label: [
              'Analysis',
              _storiesOf(each, machine),
              if (several) planningShown(each.project, multiline: false),
            ].join(' · '),
            icon: Icons.manage_search,
            badge: analysisWords(each.analysis.standing).row,
          ),
    ];
  }

  /// The place shown where it is [shown]'s page, however it was reached, so the window marks the row of it; null while
  /// another page is shown.
  PlanningPlace? _placeShowing(ShownAnalysis shown, BlockMachine machine) {
    final at = host.place;
    if (at == null || (at.machine == null ? !machine.isThisComputer : at.machine != machine.id)) return null;
    final place = read(at.place);
    if ((place.project ?? shown.project) != shown.project) return null;
    return switch (place) {
      BoardPlace(:final analysis) when analysis == shown.analysis.analysis => place,
      PlansPlace(:final analysis, :final plan, story: null) when analysis == shown.analysis.analysis => PlansPlace(
        project: place.project,
        source: place.source,
        view: PlansView.analysis,
        plan: plan,
        analysis: analysis,
      ),
      _ => null,
    };
  }

  /// The one story of [shown] by its name on its board, by its id where that board was not read yet; several counted.
  String _storiesOf(ShownAnalysis shown, BlockMachine machine) {
    final stories = shown.analysis.stories;
    if (stories.length != 1) return '${stories.length} stories';
    final board = core.reachedMachine(machine)?.boards.sources.where((board) => board.project == shown.project);
    final name = board?.firstOrNull?.snapshot?.storyNames[stories.single] ?? stories.single;
    return planningShown(name, multiline: false);
  }

  /// A place the window holds without a machine, restored from before the machines were listed or gone to before this
  /// computer was, takes this computer's listed id once there is one, so its rail row is selected.
  void _placeThisComputer() {
    final at = host.place;
    if (at == null || at.machine != null) return;
    final here = listedMachine(host, null)?.id;
    if (here != null) host.go(BlockPlace(machine: here, place: at.place));
  }

  /// Lets go of the core, which ends with its last side.
  void release() => core._release(this);
}

/// What the runs and plans alone need of the window: keys, the agents, the wizard, the tasks, and what the person
/// marked seen.
class PlanTools {
  PlanTools._(this._core, this.host);

  final PlanningCore _core;

  /// The window as the plans' block asks it.
  final BlockHost host;

  /// Opens the tasks the planner started through the window.
  late final work = BlockWork(host, _core.machineOf);

  /// What the person marked seen in Needs you.
  late final seen = SeenMarks(host.store, onProblem: _core.logged);

  /// Shows a start's steps in the window.
  late final wizards = BlockPlanningWizards(host);

  /// The keys of the plans and presses, certified through the window.
  late final keys = PlanKeys(
    BlockKeyCertifier(
      host,
      silence: () => limitsOf(
        host,
        host.machines.value.where((machine) => machine.isThisComputer).firstOrNull,
      ).machinesOf(const Duration(minutes: 10)),
    ),
    machineOf: (source, project) => _core.machineOf(source, project)?.id,
  );

  /// Certifies the key of a start the person pressed once the planner's answer names it; the planner starts it.
  late final PlanningPress press = keys.pressing(runLength: (_) => pressRunLength);

  void _dispose() {
    keys.dispose();
    seen.dispose();
  }
}

/// One machine's planner with its boards and, where a plans' block is served, their runs and plans. What the person
/// marked, the keys and the board preferences stay the core's, so nothing kept is told twice.
class PlanningMachine {
  PlanningMachine._(this._core, this.id, PlanningClient? client, {bool own = false})
    : client = client ?? _core._othersOf?.call(id!) ?? plannerOfMachine(_core.host, machine: id),
      _own = own || client == null && _core._othersOf == null {
    final tools = _core.tools;
    if (tools != null) {
      plans = MachinePlans(
        this.client,
        watching: false,
        press: tools.press,
        keys: tools.keys,
        agents: BlockPlanningAgents(
          tools.host,
          this.client,
          project: () => _core.place?.project,
          machineOf: _core.machineOf,
        ),
        refusedStarts: BlockRefusedStarts(tools.host, _core.machineOf),
        wizards: tools.wizards,
        starts: (source, project) => switch (_core.machineOf(source, project)) {
          final machine? => BlockMachineStarts(tools.host, machine.id),
          null => null,
        },
        seen: tools.seen,
        taskChanges: tools.work,
        preferencesOf: _core.preferences.of,
      );
      boards = plans!.boards;
    } else {
      plans = null;
      boards = MachineBoards(this.client, watching: false, preferencesOf: _core.preferences.of);
    }
    _told.addListener(_core.changed);
    if (plans case final plans?) {
      _held = HeldStarts(tools!.host, this.client, plans, machine: () => id ?? listedMachine(tools.host, null)?.id);
    }
    projectList?.addListener(_core.changed);
    this.client.addListener(_core.changed);
    if (id != null) unawaited(reach());
  }

  final PlanningCore _core;

  /// Hands the window the starts this machine's planner holds back; null where no plans' block is served.
  HeldStarts? _held;

  /// The machine's id in the window; null for this computer.
  final String? id;

  /// Its planner, reached through the window alone unless it was handed in.
  final PlanningClient client;

  /// Whether the core made [client] and so lets go of it.
  final bool _own;

  /// The boards of its projects.
  late final MachineBoards boards;

  /// The boards' runs and plans; null where no plans' block is served.
  late final MachinePlans? plans;

  /// Tells of the boards and, where they are served, of the runs and plans.
  Listenable get told => _told;
  Listenable get _told => plans ?? boards;

  /// The planner's list of projects, where it keeps one.
  PlannerProjectList? get projectList => switch (client) {
    final LocalPlanner local => local.projectList,
    _ => null,
  };

  /// The open analyses of each planner reached, whose changes the rows and the tasks' links follow.
  Set<OpenAnalyses> _analyses = const {};

  void _followAnalyses() {
    final now = {
      for (final provider in client.providers)
        if (provider.planner case final AnalysesOffered offered) offered.analyses.open,
    };
    for (final gone in _analyses.difference(now)) {
      gone.removeListener(_core.changed);
    }
    for (final added in now.difference(_analyses)) {
      added.addListener(_core.changed);
    }
    _analyses = now;
  }

  /// How many items of [board]'s project need the person; null while unknown.
  int? needsCount(ProjectBoard board) => _core.servesPlans ? plans!.needsCount(board) : boards.entryOf(board)?.needsYou;

  /// Looks for the planner where none is reached; a look that fails is said in the window's log.
  Future<void> reach() async {
    try {
      if (client case final PlanningReach planner when planner.notReached != null) await planner.reach();
    } on Object catch (error) {
      if (!_core._disposed) _core.host.log(BlockLogLevel.error, 'The planner could not be looked for: $error');
    }
  }

  /// Lets the machine go once the notification under way ends: the core sees a machine leave from inside a
  /// notification of that machine's own boards or list, which must not be disposed while they notify.
  void _leave() {
    _unheard();
    scheduleMicrotask(_close);
  }

  void _dispose() {
    _unheard();
    _close();
  }

  void _close() {
    _held?.dispose();
    plans == null ? boards.dispose() : plans!.dispose();
    if (client case final LocalPlanner local when _own) local.dispose();
  }

  void _unheard() {
    client.removeListener(_core.changed);
    projectList?.removeListener(_core.changed);
    _told.removeListener(_core.changed);
    for (final each in _analyses) {
      each.removeListener(_core.changed);
    }
    _analyses = const {};
  }
}

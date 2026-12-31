import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectWorkRun, ProjectWorkTask;

import '../plans/board_runs.dart';
import '../plans/planner_draft_analysis.dart';
import '../plans/planner_source.dart';
import '../plans/planning_client.dart';
import '../plans/plans_pages.dart';
import '../plans/plans_place.dart';
import '../plans/project_work.dart';
import '../shared/reading.dart';
import '../shared/ui/style.dart';
import 'block_rows.dart';
import 'block_window.dart';
import 'kept_plans_sort.dart';
import 'local_planner.dart';
import 'machine_planner.dart';
import 'needs_you_runs.dart';
import 'planner_service_page.dart';
import 'planning_core.dart';
import 'task_role_field.dart';

/// The plans as one building block of the window: the plans a machine's planner keeps, their runs and keys, the tasks
/// the planner started and the runs that need the person, with a row under each watched machine. It starts no task and
/// reports none itself.
class PlansBlock implements Block {
  /// The plans alone, through [host], over [client] or this account's own planner, as [PlanningCore] takes them.
  PlansBlock(
    BlockHost host, {
    PlanningClient? client,
    String? planner,
    PlanningClient Function(String machine)? othersOf,
  }) : this.over(PlanningCore(plans: host, client: client, planner: planner, othersOf: othersOf), host);

  /// The plans over [core], which a board's block may share.
  PlansBlock.over(this.core, this.host) {
    side = core.hold(
      host,
      read: PlansPlace.of,
      open: (project) => PlansPlace(project: project),
    );
    host.machines.addListener(_tasksChanged);
    _panels = NeedsYouRuns(host, core.here.plans!, _tools.seen);
    core.addListener(_changed);
    // A place the window holds already is taken now, not with its next change; the core tells this block too.
    core.changed();
  }

  /// The block's id, by which a window names its host, its store and its places.
  static const blockId = 'plans';

  /// What the board's and the plans' block share.
  final PlanningCore core;

  /// The window.
  final BlockHost host;

  /// This block's part in the core.
  late final PlanningSide side;

  late final NeedsYouRuns _panels;
  late final _sorts = KeptPlansSort(host.store, onProblem: core.logged);
  final _rows = BlockRows();
  final _about = ValueNotifier<List<String>>(const []);
  final _tasks = ValueNotifier<int>(0);

  /// The tasks of the open analyses, by machine, project and name, each with its analysis.
  Set<(String, String, String, String)> _analyzed = const {};
  bool _disposed = false;

  PlanTools get _tools => core.tools!;

  /// Whether no board's block speaks for the planner, so this one does.
  bool get _alone => core.board == null;

  @override
  String get id => blockId;

  @override
  String get name => 'Plans';

  @override
  ValueListenable<List<BlockEntry>> entries(String? machine) => _rows.of(machine);

  void _tasksChanged() => _tasks.value++;

  void _changed() {
    if (core.here.client case final LocalPlanner planner when _alone && _about.value.firstOrNull != planner.about) {
      _about.value = [planner.about];
    }
    _followWorks();
    _rows.take(host.machines.value, _entriesOf);
    final worked = {
      for (final machine in host.machines.value)
        for (final each in core.analysesOn(machine))
          for (final task in each.analysis.tasks) (machine.id, task.project, task.name, each.analysis.analysis),
    };
    if (!setEquals(worked, _analyzed)) {
      _analyzed = worked;
      _tasksChanged();
    }
  }

  /// The row under [machine] with how many plans its planner keeps, once read; an unread count is none, never 0. One
  /// plan is opened from the machine's plans, which stand for every project, so the row names none.
  List<BlockEntry> _entriesOf(BlockMachine machine) {
    final kept = core.reachedMachine(machine)?.plans?.plans.count;
    return [
      BlockEntry(
        id: 'plans',
        place: const PlansPlace().written,
        label: name,
        icon: Icons.view_timeline_outlined,
        count: kept,
        countWords: switch (kept) {
          null => null,
          1 => '1 plan',
          _ => '$kept plans',
        },
        startsOpen: true,
      ),
      ...side.analysesUnder('plans', machine),
      if (machine.isThisComputer) ?side.openedUnder('plans'),
    ];
  }

  @override
  List<BlockHelp> get help => const [
    BlockHelp(
      'What are Plans?',
      'The plans this machine\'s planner keeps, each the order in which agents work the issues of a project. Open a '
          'plan to see what runs now, what comes next and what waits for you.',
    ),
  ];

  @override
  Widget page(BlockPlace place, BlockPageFrame frame) {
    final machine = side.drawn(place);
    final window = side.windowOf(machine);
    final plans = machine.plans!;
    final sort = machine.id ?? listedMachine(host, null)?.id ?? 'this computer';
    Widget screen() => ListenableBuilder(
      listenable: Listenable.merge([plans, window]),
      builder: (context, _) => PlansPages(
        plans: plans,
        host: window,
        place: window.place as PlansPlace,
        placesOf: (board) => plans.placesOf(board, hooks: plans.startHooks!, host: window),
        sortKept: _sorts.of(sort),
        keepSort: (chosen) => _sorts.keep(sort, chosen),
        pageButton: frame.help,
        pageNote: frame.note,
        // A draft's check that waits for its analysis opens that analysis, as the planner's answer names it.
        draftAnalysis: const PlannerDraftAnalysis(),
      ),
    );
    return Builder(
      builder: (context) {
        side.page = context;
        return switch (machine.client) {
          final OffersThePlannerService service => PlannerServicePage(
            service: service,
            host: host,
            machine: () => listedMachine(host, machine.id)?.id,
            title: name,
            frame: frame,
            screen: screen,
            offers: _alone,
          ),
          _ => screen(),
        };
      },
    );
  }

  @override
  String title(BlockPlace place) => switch (PlansPlace.of(place.place)) {
    PlansPlace(view: PlansView.plan) => 'Plan',
    PlansPlace(view: PlansView.analysis) => 'Analysis',
    PlansPlace(view: PlansView.variants) => 'Variants',
    _ => name,
  };

  @override
  BlockPlace? above(BlockPlace place) {
    final at = PlansPlace.of(place.place);
    return side.placeOf(
      place,
      // One plan and an analysis stand under the machine's plans, from which they were opened; a draft's page opened
      // from its analysis under that analysis, and a plan's variants under that plan.
      at.story != null
          ? side.aboveItem(at)
          : switch (at.view) {
              PlansView.plan when at.analysis != null => PlansPlace(
                project: at.project,
                source: at.source,
                view: PlansView.analysis,
                plan: at.plan,
                analysis: at.analysis,
              ),
              PlansView.variants => at.asPlan,
              PlansView.plan || PlansView.analysis => const PlansPlace(),
              PlansView.plans => null,
            },
    );
  }

  @override
  ValueListenable<List<BlockPanel>> get panels => _panels;

  @override
  Listenable get tasks => _tasks;

  @override
  Map<BlockSlot, WidgetBuilder> decorate(BlockTask task) {
    final planned = _plannedOf(task);
    return {
      if (planned case final planned?)
        BlockSlot.rowLine: (context) => Text(
          planningShown(
            '${planned.task.issues.join(', ')} of ${planned.run.story}, ${planned.task.state}',
            multiline: false,
          ),
          key: const Key('tile-works-on'),
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: Theme.of(context).textTheme.bodySmall,
        ),
      if (planned case final planned?) BlockSlot.detailFields: (context) => TaskRoleField(planned.task.role),
      if (_analysisPlaceOf(task) != null)
        BlockSlot.terminalBar: (context) => TextButton.icon(
          key: const Key('terminal-open-analysis'),
          onPressed: () {
            // Asked anew, since the analysis may have ended since the bar was drawn.
            final shown = _analysisPlaceOf(task);
            shown?.window.go(BlockPlace(machine: task.machine, place: shown.place.written));
          },
          icon: const Icon(Icons.manage_search, size: PlanningStyle.rowIcon),
          label: const Text('Open analysis'),
        ),
    };
  }

  AnalysisPlace? _analysisPlaceOf(BlockTask task) => switch (core.analysisOf(task)) {
    final shown? => core.placeOfAnalysis(shown),
    null => null,
  };

  /// The running work of each project a board shows or a task asks about, by its source, read while the block lives.
  final _works = <(PlannerSource, String), ProjectWork>{};

  /// The listener the block keeps on each work in [_works], removed when the work is let go.
  final _workListeners = <ProjectWork, VoidCallback>{};

  void _letGoOfWork(ProjectWork work) {
    if (_workListeners.remove(work) case final listener?) work.removeListener(listener);
  }

  /// The running work of [project] of [source], started where the planner plans the project; null where it does not,
  /// since a project it never plans would be asked for again and again.
  ProjectWork? _workOf(PlannerSource source, String project) {
    if (!_plans(source, project)) return null;
    for (final shown in core.machines.map((machine) => machine.plans!)) {
      final board = shown.boards.sources
          .where((board) => identical(board.runs.planner, source) && board.project == project)
          .firstOrNull;
      if (board == null) continue;
      final work = shown.workOf(board);
      if (work != null && !identical(_works[(source, project)], work)) {
        if (_works[(source, project)] case final before?) _letGoOfWork(before);
        _works[(source, project)] = work;
        void listener() => _workChanged(work);
        _workListeners[work] = listener;
        work.addListener(listener);
      }
      return work;
    }
    return null;
  }

  /// Lets go of the work of a planner reached again, and of a project its planner no longer plans.
  void _sweepWorks() {
    _works.removeWhere((key, work) {
      final (source, project) = key;
      final gone = !_plans(source, project);
      if (gone) _letGoOfWork(work);
      return gone;
    });
  }

  /// Whether a planner reached, this computer's or another machine's, plans [project] of [source].
  bool _plans(PlannerSource source, String project) => core.machines
      .expand((machine) => machine.client.providers)
      .any((each) => each.connected && identical(each.planner, source) && each.projects.contains(project));

  /// Follows the work of each project a board shows, this computer's or another machine's, so the keys its plans
  /// want are told from the one read.
  void _followWorks() {
    _sweepWorks();
    for (final machine in core.machines) {
      for (final board in machine.boards.sources) {
        _workOf(board.runs.planner, board.project);
      }
    }
  }

  void _workChanged(ProjectWork work) {
    if (_disposed) return;
    if (work.value case ProjectWorkKnown(:final read, :final begun)) {
      _tools.keys.workRead(work.source, work.project, read, begun: begun);
    }
    _tasksChanged();
  }

  /// What the planner's running work says of [task], found by the key its row says it was started by; null where the
  /// work is not known, its machine has no planner reached, or no task of the work has that key.
  ({ProjectWorkRun run, ProjectWorkTask task})? _plannedOf(BlockTask task) {
    final machine = host.machines.value.where((each) => each.id == task.machine).firstOrNull;
    if (machine == null) return null;
    final row = host.tasks(task.machine).value?.where((each) => each.task == task).firstOrNull;
    if (row == null || row.callerKey.isEmpty) return null;
    final source = core.providerOf(machine)?.planner;
    if (source == null) return null;
    _sweepWorks();
    return switch (_workOf(source, task.project)?.value) {
      ProjectWorkKnown(:final read) => read.taskOf(row.callerKey),
      _ => null,
    };
  }

  /// Nothing beyond what the machine lists: the planner, not the block, knows what its tasks may do.
  @override
  BlockTaskFacts? taskFacts(BlockTask task) => null;

  @override
  Set<BlockReported> reports(BlockTask task) => const {};

  @override
  List<BlockCommand> commands(String? machine) => const [];

  @override
  ValueListenable<List<String>> get about => _about;

  @override
  List<String> get logFiles => _alone ? core.logFiles : const [];

  /// Asked of the planner by the board's block where there is one, so the planner is told once.
  @override
  Future<BlockLevelAnswer> level(BlockLogLevel level) async =>
      _alone ? await core.level(level) : const BlockLevelAnswer(null);

  @override
  Future<bool> mayLeave(BuildContext context, {bool closing = false}) => core.mayLeave(context, closing: closing);

  @override
  bool get asksToLeave => core.here.boards.hasPendingMoves;

  /// The planner lists the projects itself; there is nothing to take from it.
  @override
  Future<String?> forgetProject(String machine, String project) async => null;

  /// Reads nothing of its own where the board's block reads the same planner anew.
  @override
  Future<void> refresh() async {
    if (_alone) await core.refresh();
  }

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    core.removeListener(_changed);
    host.machines.removeListener(_tasksChanged);
    _panels.dispose();
    for (final work in _works.values) {
      _letGoOfWork(work);
    }
    _works.clear();
    side.release();
    _rows.dispose();
    _about.dispose();
    _tasks.dispose();
  }
}

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../hooks.dart';
import '../plan_keys.dart';
import '../project_work.dart';
import '../planning_machines.dart';
import '../planning_board.dart';
import '../models.dart';
import '../ui/actions.dart';
import '../ui/open_work_figures.dart';
import '../ui/planning_screen.dart';
import 'block_key_certifier.dart';
import 'block_place.dart';
import 'block_window.dart';
import 'block_work.dart';
import 'discussion_start_dialog.dart';
import 'kept_preferences.dart';
import 'needs_you.dart';
import 'seen_marks.dart';
import 'task_role_field.dart';
import 'local_planner.dart';
import 'machine_planner.dart';
import 'planner_project_list.dart';
import 'planner_service_page.dart';

/// The planning screen as one building block of the window: its pages, its rows under each watched machine with that
/// machine's count of items that ask the person, its place and its commands. It asks the window through [BlockHost]
/// alone.
class PlanningBlock implements Block {
  /// Draws the boards of [client] and asks [host]; [planner] is the provider's name of this computer's planner, the
  /// only one the window unlocks a vault or hands a token on for. Without a [client] the block reaches this account's
  /// planner itself, and lets go of it in [dispose]. [othersOf], where given, hands the planner of each other machine
  /// the block opens, which the block never disposes; without it the block reaches each through the window itself.
  PlanningBlock(
    BlockHost host, {
    PlanningClient? client,
    String? planner,
    PlanningClient Function(String machine)? othersOf,
  }) : this._(
         host,
         client ?? plannerOfMachine(host),
         own: client == null,
         planner: planner ?? (client == null ? LocalPlanner.name : null),
         othersOf: othersOf,
       );

  PlanningBlock._(this.host, this.client, {required this._own, required String? planner, required this._othersOf})
    : _planning = BlockPlanningHost(
        host,
        planner: planner,
        listed: client is LocalPlanner ? client.projectList : null,
      ) {
    boards.addListener(_changed);
    boards.review.addListener(_changed);
    host.machines.addListener(_changed);
    if (client case final LocalPlanner local) local.projectList.addListener(_changed);
    host.addListener(_changed);
    host.machines.addListener(_tasksChanged);
    _needsYou;
    client.addListener(_changed);
    _changed();
    if (_own) unawaited(_reach());
  }

  /// Looks for the planner where none is reached; a look that fails is said in the window's log.
  Future<void> _reach() async {
    try {
      if (client case final PlanningReach planner when planner.notReached != null) await planner.reach();
    } on Object catch (error) {
      if (!_disposed) host.log(BlockLogLevel.error, 'The planner could not be looked for: $error');
    }
  }

  /// Whether the block made [client] itself.
  final bool _own;

  /// Hands the planner of another machine, or null where the block reaches each through the window.
  final PlanningClient Function(String machine)? _othersOf;

  /// Whether a planner is reached, so what the boards say can be relied on.
  bool get _reached => switch (client) {
    PlanningReach(notReached: _?) => false,
    _ => true,
  };

  /// The window.
  final BlockHost host;

  /// The providers of planning.
  final PlanningClient client;

  /// Opens the tasks the planner started through the window.
  late final work = BlockWork(host, _machineOf);

  /// What the person marked seen in Needs you.
  late final seen = SeenMarks(host.store, onProblem: _logged);

  late final _preferences = KeptPreferences(host.store, onProblem: _logged);

  late final _needsYou = NeedsYou(host, boards, seen);

  /// How many items ask the person on [machine], from its planner's list of projects: null where that planner does
  /// not answer.
  int? _waitingOn(BlockMachine machine) {
    final rows = machine.isThisComputer
        ? (client is LocalPlanner ? (client as LocalPlanner).projectList.value : null)
        : _others[machine.id]?.projectList?.value;
    if (rows == null) return null;
    final shown = machine.isThisComputer ? boards : _others[machine.id]?.boards;
    var total = 0;
    for (final row in rows.where((row) => row.state.plannedHere)) {
      final board = shown?.selected;
      final count = board != null && board.project == row.name && board.live && shown!.isShown(board)
          ? shown.needsCount(board)
          : row.needsYou;
      if (count == null) return null;
      total += count;
    }
    return total;
  }

  void _logged(String words) => host.log(BlockLogLevel.warn, words);

  final BlockPlanningHost _planning;

  /// What the header reads of the machines and their planner's projects.
  @visibleForTesting
  PlanningMachineProjects get machineProjects => _planning;

  late final _agents = BlockPlanningAgents(host, client, project: () => _planning.place.project, machineOf: _machineOf);
  late final _wizards = BlockPlanningWizards(host);

  /// The keys of the plans and presses, certified through the window.
  late final keys = PlanKeys(
    BlockKeyCertifier(
      host,
      silence: () => limitsOf(
        host,
        host.machines.value.where((machine) => machine.isThisComputer).firstOrNull,
      ).machinesOf(const Duration(minutes: 10)),
    ),
    machineOf: (source, project) => _machineOf(source, project)?.id,
  );

  /// Certifies the key of a start the person pressed once the planner's answer names it; the planner starts it.
  late final PlanningPress _press = keys.pressing(runLength: (_) => pressRunLength);

  /// The boards, kept while the page is not shown.
  late final boards = PlanningBoards(
    client,
    watching: false,
    press: _press,
    chooseDiscussion: _chooseDiscussion,
    keys: keys,
    agents: _agents,
    wizards: _wizards,
    seen: seen,
    taskChanges: work,
    preferencesOf: _preferences.of,
  );

  /// The page's context, where a form the person asked for on it is shown.
  BuildContext? _page;

  /// The place of the page drawn last, which names the machine and project shown while the window holds no place.
  BlockPlace? _shownPlace;

  /// The boards of the machine shown, the only ones that hold a stream.
  PlanningBoards? _shownBoards;

  final _byMachine = <String, ValueNotifier<List<BlockEntry>>>{};
  final _none = ValueNotifier<List<BlockEntry>>(const []);
  final _about = ValueNotifier<List<String>>(const []);
  final _tasks = ValueNotifier<int>(0);
  bool _disposed = false;

  /// The place whose project was selected last; one choice is applied once, so a project chosen on a board stands.
  String? _selectedAt;

  @override
  String get id => 'planning';

  @override
  String get name => 'Planning';

  @override
  ValueListenable<List<BlockEntry>> entries(String? machine) =>
      machine == null ? _none : _byMachine.putIfAbsent(machine, () => ValueNotifier(const []));

  void _tasksChanged() => _tasks.value++;

  void _changed() {
    if (_disposed) return;
    _placeThisComputer();
    _preferences.keep();
    if (client case final LocalPlanner planner when _about.value.firstOrNull != planner.about) {
      _about.value = [planner.about];
    }
    final place = planningPlaceOf((host.place ?? _shownPlace ?? _planning.drawn)?.place);
    final project = place.project;
    final machines = host.machines.value;
    // A machine the window no longer lists or watches has no planner to ask, unless its page is open; each other watched machine's planner is
    // reached at once, since its list gives the counts of its rows as well as its boards' projects.
    _others.removeWhere((id, other) {
      // The open page's planner stays, so the page can say that the window lists its machine no longer.
      final gone = !_watched(machines, id) && host.place?.machine != id;
      if (gone) other.leave();
      return gone;
    });
    for (final machine in machines) {
      if (machine.watched && !machine.isThisComputer) {
        _others.putIfAbsent(machine.id, () => _MachineBoards(this, machine.id));
      }
    }
    _selectKept(project, place);
    _followWorks();
    for (final machine in machines) {
      final shown = machine.watched ? _entriesOf(machine, place, project) : const <BlockEntry>[];
      final notifier = _byMachine.putIfAbsent(machine.id, () => ValueNotifier(const []));
      // The boards notify on every step of a read; the window draws its rail anew only where a row changed.
      if (!listEquals(notifier.value.map(_row).toList(), shown.map(_row).toList())) notifier.value = shown;
    }
    for (final (id, notifier) in [for (final each in _byMachine.entries) (each.key, each.value)]) {
      if (machines.every((machine) => machine.id != id) && notifier.value.isNotEmpty) notifier.value = const [];
    }
  }

  /// The board shows the selected project, so a saved place or the count of reviews selects the one it names, once
  /// per place, on the boards of the machine the place names: another machine's once its boards are made. A place that
  /// names a story selects its project too, so the story is read from that project's own board and stream.
  void _selectKept(String? project, PlanningPlace place) {
    final at = host.place ?? _shownPlace;
    final machine = at?.machine ?? _planning.drawn?.machine;
    final here = machine == null || machine == listedMachine(host, null)?.id;
    final shown = here ? boards : _others[machine]?.boards;
    // Only the shown machine's boards follow their selected project: every other machine's stream is let go first.
    // The selected project's stream stays open while the planning page is not shown: Needs you resends and drops its
    // held saves only on a live board, whose held saves only that stream's saves events tell; the keys its running
    // plans want and the tasks of the window's other pages come from its work, read when the stream's frame changed
    // it; and a project not followed would read its work only on a change of its listed count.
    if (!identical(shown, _shownBoards)) {
      _shownBoards = shown;
      for (final each in [boards, for (final other in _others.values) other.boards]) {
        if (!identical(each, shown)) each.watching = false;
      }
      shown?.watching = true;
    }
    final key = at == null ? null : '${at.machine}\u0000${at.place}';
    if (key == _selectedAt || shown == null) return;
    // Taken as applied before the boards tell of the choice, so their notice does not choose again; a project they do
    // not hold yet stays chosen and is shown once they do.
    _selectedAt = key;
    final selected = shown.selected;
    if (project != null &&
        (selected?.project != project || place.source != null && shown.sourceOf(selected!) != place.source)) {
      shown.select(project, source: place.source);
    }
  }

  static bool _watched(List<BlockMachine> machines, String id) =>
      machines.any((machine) => machine.id == id && machine.watched && !machine.isThisComputer);

  /// The rows under [machine]: Planning with its Board and Open work, each with the count of items that ask the person
  /// on that machine. No count stands where its planner does not answer and where none waits: the rail cannot tell the
  /// two apart, the header does, and an unknown count is never 0.
  List<BlockEntry> _entriesOf(BlockMachine machine, PlanningPlace place, String? project) {
    final waiting = _waitingOn(machine);
    final count = waiting != null && waiting > 0 ? waiting : null;
    final words = switch (count) {
      null => null,
      1 => '1 item needs you',
      _ => '$count items need you',
    };
    // The place shown is this computer's board; another machine's rows open its own, with no project chosen yet.
    final shown = machine.isThisComputer;
    // How many plans the machine's planner keeps, once read; an unread count is none, never 0.
    final plans = (shown ? boards : _others[machine.id]?.boards)?.plans.count;
    return [
      BlockEntry(
        id: 'planning',
        // While stories wait for review the row of this computer opens them; else a text of its own, since of two rows
        // with one place the window leaves the second out.
        place:
            shown &&
                _reached &&
                ((boards.review.value ?? 0) > 0 ||
                    boards.sources.any((board) => !boards.isShown(board) && (boards.needsCount(board) ?? 0) > 0))
            ? planningPlaceWritten(_reviewPlace())
            : '${planningPlaceWritten(const PlanningPlace())}?view=board',
        label: name,
        count: count,
        countWords: words,
        icon: Icons.view_kanban_outlined,
        startsOpen: true,
      ),
      // One plan is opened from the machine's Plans, which stand for every project, so they name none.
      for (final view in const [PlanningView.board, PlanningView.openWork, PlanningView.plans]) ...[
        if (view == PlanningView.plans)
          BlockEntry(
            id: view.name,
            parent: 'planning',
            place: planningPlaceWritten(const PlanningPlace(view: PlanningView.plans)),
            label: _viewName(view),
            icon: Icons.view_timeline_outlined,
            count: plans,
            countWords: switch (plans) {
              null => null,
              1 => '1 plan',
              _ => '$plans plans',
            },
          )
        else
          BlockEntry(
            id: view.name,
            parent: 'planning',
            place: planningPlaceWritten(
              PlanningPlace(project: shown ? project : null, source: shown ? place.source : null, view: view),
            ),
            label: _viewName(view),
            icon: switch (view) {
              PlanningView.openWork => Icons.checklist_outlined,
              _ => Icons.view_column_outlined,
            },
            count: count,
            countWords: words,
          ),
        // A story opened from one plan stands under the Plans it was opened from.
        if (shown &&
            host.place != null &&
            place.story != null &&
            (place.view == view || view == PlanningView.plans && place.view == PlanningView.plan))
          BlockEntry(
            id: 'story',
            parent: view.name,
            place: planningPlaceWritten(place.copyWith(issue: () => null)),
            label: '› ${place.story}',
            icon: Icons.article_outlined,
          ),
      ],
    ];
  }

  static Object _row(BlockEntry entry) =>
      (entry.id, entry.parent, entry.place, entry.label, entry.count, entry.countWords);

  /// The board filtered to the stories waiting for review: on the project shown when it has some, else on the first
  /// project that has some, since the count covers every project and a board shows one.
  PlanningPlace _reviewPlace() {
    // Only a board the count was taken from, live or reopening after a save; a stale one may still say reviews that
    // are gone.
    bool reviewing(PlanningBoard board) {
      if (!(board.live || board.reopening) || board.unsupported) return false;
      final waiting = planningStoryReviewState(board.snapshot);
      return waiting != null && board.stories.any((story) => story.state == waiting);
    }

    final shown = boards.selected;
    final board = shown != null && reviewing(shown)
        ? shown
        : boards.sources.where((board) => (boards.needsCount(board) ?? 0) > 0).firstOrNull;
    return PlanningPlace(
      project: board?.project,
      source: board == null ? null : boards.sourceOf(board),
      filter: PlanningFilter.review,
    );
  }

  static String _viewName(PlanningView view) => switch (view) {
    PlanningView.board => 'Board',
    PlanningView.openWork => 'Open work',
    PlanningView.plan => 'Plan',
    PlanningView.plans => 'Plans',
  };

  @override
  List<BlockHelp> get help => const [
    BlockHelp(
      'What is Planning?',
      "A project's stories in the steps of its workflow, read from its planning. Open a story to see its issues "
          'and start work on them.',
    ),
  ];

  @override
  Widget page(BlockPlace place, BlockPageFrame frame) {
    final other = _otherOf(place);
    final planning = other?.planning ?? _planning;
    planning.drawn = place;
    _shownPlace = place;
    final at = planningPlaceOf((host.place ?? place).place);
    _selectKept(at.project, at);
    // The machine's plans are read once its planning page is first shown, so the rail counts them from then on; the
    // Plans page reads them anew each time it opens. A block whose page was never shown asks for none.
    final plans = (other?.boards ?? boards).plans;
    if (plans.offered && plans.readAt == null && plans.failed == null && !plans.reading) unawaited(plans.read());
    return Builder(
      builder: (context) {
        _page = context;
        final shown = other?.boards ?? boards;
        Widget screen() => PlanningScreen(
          boards: shown,
          host: planning,
          press: _press,
          chooseDiscussion: _chooseDiscussion,
          taskChanges: work,
          agents: other?.agents ?? _agents,
          wizards: _wizards,
          pageButton: frame.help,
          pageNote: frame.note,
          chooseDirectory: _chooseDirectory,
          plansSortKept: _preferences.plansSortOf(_sortMachine(other)),
          keepPlansSort: (sort) => _preferences.keepPlansSort(_sortMachine(other), sort),
        );
        return switch (other?.planner ?? client) {
          final OffersThePlannerService service => PlannerServicePage(
            service: service,
            host: host,
            machine: () => listedMachine(host, other?.machine)?.id,
            title: name,
            frame: frame,
            screen: screen,
          ),
          _ => screen(),
        };
      },
    );
  }

  /// The machine the Plans page's sort is kept for: [other]'s, else this computer's, by the window's id.
  String _sortMachine(_MachineBoards? other) => other?.machine ?? listedMachine(host, null)?.id ?? 'this computer';

  /// The planner and boards of the machine [place] names where it is not this computer; null for this computer's.
  _MachineBoards? _otherOf(BlockPlace place) {
    final machine = place.machine;
    if (machine == null || machine == listedMachine(host, null)?.id) return null;
    return _others.putIfAbsent(machine, () => _MachineBoards(this, machine));
  }

  /// The boards of [machine]'s planner where a page was opened for it, else null.
  @visibleForTesting
  PlanningBoards? boardsOfMachine(String machine) => _others[machine]?.boards;

  /// Another machine's planner, reached for the boards opened from that machine's rows.
  final _others = <String, _MachineBoards>{};

  /// The machine whose planner provides [source]: the machine of the board's own page where another machine's planner
  /// does, else the one this computer's client names for it.
  BlockMachine? _machineOf(PlanningSource source, String? project) {
    for (final other in _others.values) {
      if (other.planner.providers.any((provider) => identical(provider.source, source))) {
        return listedMachine(host, other.machine);
      }
    }
    return planningMachineOf(host.machines.value, client, source, project: project);
  }

  /// The form for a discussion, shown over the page it was asked for on before the planner is asked; without a page or
  /// a machine the person is not asked, so nothing is ordered.
  Future<PlanningDiscussionChoice?> _chooseDiscussion(PlanningSource source, String project) async {
    final page = _page;
    final machine = _machineOf(source, project);
    // Said on the board, never a silent turn-away, which only the person's own cancel of the form is.
    if (machine == null) {
      throw PlanningRefusal('NoMachine', const {}, 'This window knows no machine that carries $project.');
    }
    if (page == null || !page.mounted) return null;
    return showDialog<PlanningDiscussionChoice>(
      context: page,
      builder: (_) => DiscussionStartDialog(
        machine: machine.name,
        project: project,
        agents: () => host.agents(machine.id),
        whyNot: () => host.whyNotStart(machine.id, discussion: true),
      ),
    );
  }

  Future<String?> _chooseDirectory(String? initial) async {
    try {
      return await host.chooseDirectory(initial: initial);
    } on BlockRefusal catch (refused) {
      throw planningRefusalOf(refused);
    }
  }

  @override
  String title(BlockPlace place) => _viewName(planningPlaceOf(place.place).view);

  @override
  BlockPlace? above(BlockPlace place) {
    final at = planningPlaceOf(place.place);
    // One plan stands under the machine's Plans, from which it was opened.
    if (at.story == null && at.view == PlanningView.plan) {
      return BlockPlace(
        machine: _placeMachine(place),
        place: planningPlaceWritten(const PlanningPlace(view: PlanningView.plans)),
      );
    }
    if (at.story == null) {
      // A filtered list stands under its view, whose row the window selects for it.
      if (at.filter == null) return null;
      return BlockPlace(
        machine: _placeMachine(place),
        place: planningPlaceWritten(at.copyWith(filter: () => null)),
      );
    }
    // An issue of no story, named under the empty story, stands under the view, as a story does.
    final up = at.issue == null || at.story!.isEmpty
        ? at.copyWith(story: () => null, issue: () => null)
        : at.copyWith(issue: () => null);
    return BlockPlace(machine: _placeMachine(place), place: planningPlaceWritten(up));
  }

  /// The machine [place] stands under: the one it names, else this computer as the window lists it.
  String? _placeMachine(BlockPlace place) => place.machine ?? listedMachine(host, null)?.id;

  /// A place the window holds without a machine, restored from before the machines were listed or gone to before this
  /// computer was, takes this computer's listed id once there is one, so its rail row is selected.
  void _placeThisComputer() {
    final at = host.place;
    if (at == null || at.machine != null) return;
    final here = listedMachine(host, null)?.id;
    if (here != null) host.go(BlockPlace(machine: here, place: at.place));
  }

  @override
  ValueListenable<List<BlockPanel>> get panels => _needsYou;

  @override
  Listenable get tasks => _tasks;

  @override
  Map<BlockSlot, WidgetBuilder> decorate(BlockTask task) {
    final planned = _plannedOf(task);
    return {
      if (planned case final planned?)
        BlockSlot.rowLine: (context) => Text(
          planningShown('${planned.issues.join(', ')} of ${planned.story}, ${planned.state}', multiline: false),
          key: const Key('tile-works-on'),
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: Theme.of(context).textTheme.bodySmall,
        ),
      if (planned case final planned?) BlockSlot.detailFields: (context) => TaskRoleField(planned.role),
    };
  }

  /// The running work of each project a board shows or a task asks about, by its source, read while the block lives.
  final _works = <(PlanningSource, String), ProjectWork>{};

  /// The listener the block keeps on each work in [_works], removed when the work is let go.
  final _workListeners = <ProjectWork, VoidCallback>{};

  void _letGoOfWork(ProjectWork work) {
    if (_workListeners.remove(work) case final listener?) work.removeListener(listener);
  }

  /// The running work of [project] of [source], started where the planner plans the project; null where it does not,
  /// since a project it never plans would be asked for again and again.
  ProjectWork? _workOf(PlanningSource source, String project) {
    if (!_plans(source, project)) return null;
    for (final shown in [boards, for (final other in _others.values) other.boards]) {
      final board = shown.sources
          .where((board) => identical(board.backend, source) && board.project == project)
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
  bool _plans(PlanningSource source, String project) => _planners
      .expand((planner) => planner.providers)
      .any((each) => each.connected && identical(each.source, source) && each.projects.contains(project));

  /// This computer's planner and those of the other machines reached.
  Iterable<PlanningClient> get _planners => [client, for (final other in _others.values) other.planner];

  /// Follows the work of each project a board shows, this computer's or another machine's, so the keys its plans
  /// want are told from the one read.
  void _followWorks() {
    _sweepWorks();
    for (final shown in [boards, for (final other in _others.values) other.boards]) {
      for (final board in shown.sources) {
        _workOf(board.backend, board.project);
      }
    }
  }

  void _workChanged(ProjectWork work) {
    if (_disposed) return;
    if (work.value case ProjectWorkKnown(:final read)) {
      for (final each in read.keys) {
        keys.keysRead(work.source, work.project, each);
      }
    }
    _tasksChanged();
  }

  /// What the planner's running work says of [task], found by the key its row says it was started by; null where the
  /// work is not known, its machine has no planner reached, or no task of the work has that key. A machine is matched
  /// to its planner by its name, which the window keeps unique.
  ProjectWorkTask? _plannedOf(BlockTask task) {
    final machine = host.machines.value.where((each) => each.id == task.machine).firstOrNull;
    if (machine == null) return null;
    final row = host.tasks(task.machine).value?.where((each) => each.task == task).firstOrNull;
    if (row == null || row.callerKey.isEmpty) return null;
    final providers = client.providers.where((each) => each.connected);
    final source =
        (providers.where((each) => each.name == machine.name).firstOrNull ??
                (machine.isThisComputer
                    ? providers.where((each) => each.name == LocalPlanner.name).firstOrNull
                    : null) ??
                _others[machine.id]?.planner.providers.where((each) => each.connected).firstOrNull)
            ?.source;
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
  List<BlockCommand> commands(String? machine) => machine != null
      ? const []
      : [
          // Two entries of one id are the same action, a link two stories name.
          for (final action in {for (final each in planningActions(boards, _planning)) each.id: each}.values) ...[
            BlockCommand(
              id: action.id,
              label: action.label,
              unavailable: action.unavailable,
              run: () async => action.run(),
            ),
            // A suffix of its own, so a shortcut never takes it for the action.
            if (action.wayOn case final wayOn? when !action.available)
              BlockCommand(id: '${action.id} way-on', label: wayOn.label, run: () async => wayOn.run()),
          ],
        ];

  @override
  ValueListenable<List<String>> get about => _about;

  @override
  List<String> get logFiles => switch (client) {
    LocalPlanner(:final log?) => [log],
    _ => const [],
  };

  @override
  Future<BlockLevelAnswer> level(BlockLogLevel level) async => switch (client) {
    final LocalPlanner planner => await planner.level(level),
    _ => const BlockLevelAnswer(null, whyNot: 'The planner that answers takes no log level from this window.'),
  };

  @override
  Future<bool> mayLeave(BuildContext context, {bool closing = false}) async =>
      !boards.hasPendingMoves || await confirmPlanningLeave(context, boards.pendingBoards, quitting: closing);

  @override
  bool get asksToLeave => boards.hasPendingMoves;

  @override
  Future<String?> forgetProject(String machine, String project) async {
    // The planner lists the projects itself; there is nothing to take from it.
    return null;
  }

  @override
  Future<void> refresh() async {
    final other = (host.place ?? _shownPlace ?? _planning.drawn)?.machine;
    final shown = other == null || other == listedMachine(host, null)?.id ? boards : _others[other]?.boards;
    await Future.wait([
      if (client case final LocalPlanner planner) planner.refresh() else _reach(),
      if (shown?.selected case final board?) board.reloadPlanning(),
    ]);
  }

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _preferences.keep();
    host.removeListener(_changed);
    host.machines.removeListener(_tasksChanged);
    host.machines.removeListener(_changed);
    _needsYou.dispose();
    client.removeListener(_changed);
    for (final work in _works.values) {
      _letGoOfWork(work);
    }
    boards.removeListener(_changed);
    boards.dispose();
    keys.dispose();
    seen.dispose();
    work.dispose();
    if (client case final LocalPlanner planner) {
      planner.projectList.removeListener(_changed);
      if (_own) planner.dispose();
    }
    _works.clear();
    for (final other in _others.values) {
      other.dispose();
    }
    _others.clear();
    for (final each in [..._byMachine.values, _none, _about, _tasks]) {
      each.dispose();
    }
  }
}

/// The planner of another machine and the boards of its projects. What the person marked, the keys and the board
/// preferences stay the block's, so nothing kept is told twice.
class _MachineBoards {
  _MachineBoards(PlanningBlock block, this.machine)
    : planner = block._othersOf?.call(machine) ?? plannerOfMachine(block.host, machine: machine),
      _own = block._othersOf == null,
      _block = block {
    planning = BlockPlanningHost(block.host, planner: null, listed: projectList, machineId: machine);
    agents = BlockPlanningAgents(
      block.host,
      planner,
      project: () => planning.place.project,
      machineOf: block._machineOf,
    );
    boards = PlanningBoards(
      planner,
      watching: false,
      press: block._press,
      chooseDiscussion: block._chooseDiscussion,
      keys: block.keys,
      agents: agents,
      wizards: block._wizards,
      seen: block.seen,
      taskChanges: block.work,
      preferencesOf: block._preferences.of,
    );
    projectList?.addListener(block._changed);
    // A board opened or closed on this machine's page changes which works the block follows.
    boards.addListener(block._changed);
    unawaited(_reach());
  }

  final PlanningBlock _block;

  /// The machine's id in the window.
  final String machine;

  /// Its planner, reached through the window alone unless the block was handed it.
  final PlanningClient planner;

  /// Whether the block made [planner] and so lets go of it.
  final bool _own;

  /// The planner's list of projects, where it keeps one.
  PlannerProjectList? get projectList => switch (planner) {
    final LocalPlanner local => local.projectList,
    _ => null,
  };

  /// What the screen reads of the window for this machine.
  late final BlockPlanningHost planning;

  late final BlockPlanningAgents agents;

  /// The boards of its projects.
  late final PlanningBoards boards;

  Future<void> _reach() async {
    try {
      if (planner case final PlanningReach reach when reach.notReached != null) await reach.reach();
    } on Object catch (error) {
      if (!_block._disposed) _block.host.log(BlockLogLevel.error, 'The planner could not be looked for: $error');
    }
  }

  void dispose() {
    _unheard();
    boards.dispose();
    if (planner case final LocalPlanner local when _own) local.dispose();
  }

  /// Lets the machine go once the notification under way ends: the block sees a machine leave from inside a
  /// notification of that machine's own boards or list, which must not be disposed while they notify.
  void leave() {
    _unheard();
    scheduleMicrotask(() {
      boards.dispose();
      if (planner case final LocalPlanner local when _own) local.dispose();
    });
  }

  void _unheard() {
    projectList?.removeListener(_block._changed);
    boards.removeListener(_block._changed);
  }
}

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

import '../client.dart';
import '../http/planner_source.dart' show plannerService;
import '../hooks.dart';
import '../plan_keys.dart';
import '../project_work.dart';
import '../planning_board.dart';
import '../models.dart';
import '../story_work_order.dart';
import '../ui/actions.dart';
import '../ui/open_work_figures.dart';
import '../ui/planning_screen.dart';
import 'block_key_certifier.dart';
import 'block_place.dart';
import 'block_window.dart';
import 'block_work.dart';
import 'discussion_start_dialog.dart';
import 'kept_preferences.dart';
import 'kept_starts.dart';
import 'needs_you.dart';
import 'seen_marks.dart';
import 'task_role_field.dart';
import 'local_planner.dart';
import 'planner_service.dart';
import 'planner_service_page.dart';
import 'task_starts.dart';

/// The planning screen as one building block of the window: its pages, its entry at the rail's top with its counts,
/// the count of reviews on its own row, its place and its commands. It asks the window through [BlockHost] alone.
class PlanningBlock implements Block {
  /// Draws the boards of [client] and asks [host]; [planner] is the provider's name of this computer's planner, the
  /// only one the window unlocks a vault or hands a token on for. Without a [client] the block reaches this account's
  /// planner itself, and lets go of it in [dispose].
  PlanningBlock(BlockHost host, {PlanningClient? client, String? planner})
    : this._(
        host,
        client ?? _ownPlanner(host),
        own: client == null,
        planner: planner ?? (client == null ? LocalPlanner.name : null),
      );

  PlanningBlock._(this.host, this.client, {required this._own, required String? planner})
    : _planning = BlockPlanningHost(host, planner: planner) {
    if (client case final LocalPlanner local) local.reports = work.reports.report;
    work.starts.chooseDiscussion = _chooseDiscussion;
    work.reports.onProblem = _reportProblem;
    boards.addListener(_changed);
    boards.review.addListener(_changed);
    boards.open.addListener(_changed);
    host.addListener(_changed);
    work.starts.kept.changes.addListener(_tasksChanged);
    host.machines.addListener(_tasksChanged);
    _needsYou;
    client.addListener(_changed);
    _changed();
    if (_own) unawaited(_reach());
  }

  /// This account's planner, reached through [host] alone.
  static LocalPlanner _ownPlanner(BlockHost host) => LocalPlanner(
    projects: () => plannedProjects(host.machines.value),
    repositories: (project) => plannerProjectOf(host.machines.value, project),
    changes: Listenable.merge([host.machines, host.chosenProject]),
    chosen: () => host.chosenProject.value,
    service: PlannerService(run: host.runHere),
    connect: () async {
      final here = host.machines.value.where((machine) => machine.isThisComputer).firstOrNull;
      if (here == null) {
        throw const BlockConnectRefused(
          BlockConnectFailure.unreachable,
          'unreachable',
          'The window lists no machine for this computer.',
        );
      }
      return host.connect(here.id, plannerService);
    },
    limits: () => limitsOf(host, host.machines.value.where((machine) => machine.isThisComputer).firstOrNull),
    limitsAsked: () => host.limitsAsked,
    logLevel: host.logLevel,
    log: host.log,
  );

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

  /// Whether a planner is reached, so its counts can be said.
  bool get _reached => switch (client) {
    PlanningReach(notReached: _?) => false,
    _ => true,
  };

  /// The window.
  final BlockHost host;

  /// The providers of planning.
  final PlanningClient client;

  /// The planned work, its tasks started, followed, stopped and reported through the window.
  late final work = BlockWork(host, client);

  /// What the person marked seen in Needs you.
  late final seen = SeenMarks(host.store, onProblem: _logged);

  late final _preferences = KeptPreferences(host.store, onProblem: _logged);

  late final _needsYou = NeedsYou(host, boards, seen);

  void _logged(String words) => host.log(BlockLogLevel.warn, words);

  final BlockPlanningHost _planning;

  late final _agents = BlockPlanningAgents(host, client, project: () => _planning.place.project);
  late final _wizards = BlockPlanningWizards(host);

  /// The keys of the plans and presses, certified through the window.
  late final keys = PlanKeys(BlockKeyCertifier(host, (name) => work.starts.machineNamed(name)?.id));

  /// Starts a task for a press of the person's, its key certified first; a plan's order starts through [work] alone.
  late final PlanningStartTask _press = keys.pressing(work.starts.pressed, runLength: (_) => pressRunLength);

  /// The boards, kept while the page is not shown.
  late final boards = PlanningBoards(
    client,
    startTask: _press,
    planTask: work.starts.pressed,
    keys: keys,
    startOffered: work.starts.call,
    agents: _agents,
    wizards: _wizards,
    seen: seen,
    taskChanges: work,
    preferencesOf: _preferences.of,
  );

  /// The page's context, where a form the person asked for on it is shown.
  BuildContext? _page;

  final _entries = ValueNotifier<List<BlockEntry>>(const []);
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
  ValueListenable<List<BlockEntry>> entries(String? machine) => machine == null ? _entries : _none;

  void _tasksChanged() => _tasks.value++;

  void _changed() {
    if (_disposed) return;
    _preferences.keep();
    if (client case final LocalPlanner planner when _about.value.firstOrNull != planner.about) {
      _about.value = [planner.about];
    }
    final place = planningPlaceOf((host.place ?? _planning.drawn)?.place);
    final project = place.project;
    // The board shows the selected project, so a saved place or the count of reviews must select the one it names.
    final at = host.place?.place;
    if (at != _selectedAt) {
      _selectedAt = at;
      if (project != null && place.story == null && boards.selected?.project != project) boards.select(project);
    }
    // Nothing waiting shows no count, as no planner reached does.
    final waiting = _reached ? boards.review.value : null;
    final review = waiting != null && waiting > 0 ? waiting : null;
    final entries = [
      BlockEntry(
        id: 'planning',
        // While stories wait for review the row opens them; else a text of its own, since of two rows with one place
        // the window leaves the second out.
        place: review != null
            ? planningPlaceWritten(_reviewPlace())
            : '${planningPlaceWritten(const PlanningPlace())}?view=board',
        label: name,
        count: review,
        countWords: switch (review) {
          null => null,
          1 => '1 story waits for your review',
          _ => '$review stories wait for your review',
        },
        icon: Icons.view_kanban_outlined,
        startsOpen: true,
      ),
      for (final view in PlanningView.values) ...[
        BlockEntry(
          id: view.name,
          parent: 'planning',
          place: planningPlaceWritten(PlanningPlace(project: project, source: place.source, view: view)),
          label: _viewName(view),
          icon: switch (view) {
            PlanningView.board => Icons.view_column_outlined,
            PlanningView.openWork => Icons.checklist_outlined,
          },
          count: view == PlanningView.openWork && _reached ? boards.open.value : null,
        ),
        if (host.place != null && place.story != null && place.view == view)
          BlockEntry(
            id: 'story',
            parent: view.name,
            place: planningPlaceWritten(place.copyWith(issue: () => null)),
            label: '› ${place.story}',
            icon: Icons.article_outlined,
          ),
      ],
    ];
    // The boards notify on every step of a read; the window draws its rail anew only where a row changed.
    if (!listEquals(_entries.value.map(_row).toList(), entries.map(_row).toList())) _entries.value = entries;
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
    final board = shown != null && reviewing(shown) ? shown : boards.sources.where(reviewing).firstOrNull;
    return PlanningPlace(
      project: board?.project,
      source: board == null ? null : boards.sourceOf(board),
      filter: PlanningFilter.review,
    );
  }

  static String _viewName(PlanningView view) => switch (view) {
    PlanningView.board => 'Board',
    PlanningView.openWork => 'Open work',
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
    _planning.drawn = place;
    return Builder(
      builder: (context) {
        _page = context;
        Widget screen() => PlanningScreen(
          boards: boards,
          host: _planning,
          startTask: _press,
          taskChanges: work,
          agents: _agents,
          wizards: _wizards,
          pageButton: frame.help,
          pageNote: frame.note,
          chooseDirectory: _chooseDirectory,
        );
        return switch (client) {
          final OffersThePlannerService service => PlannerServicePage(
            service: service,
            host: host,
            title: name,
            frame: frame,
            screen: screen,
          ),
          _ => screen(),
        };
      },
    );
  }

  /// The form for a discussion the planner ordered, shown over the page it was asked for on; without one the person
  /// is not asked, so nothing is started.
  Future<DiscussionChoice?> _chooseDiscussion(BlockMachine machine, String project, PlanningTaskOrder task) async {
    final page = _page;
    if (page == null || !page.mounted) return null;
    return showDialog<DiscussionChoice>(
      context: page,
      builder: (_) => DiscussionStartDialog(
        machine: machine.name,
        project: project,
        task: task,
        agents: () => host.agents(machine.id),
        whyNot: () => host.whyNotStart(machine.id, discussion: true),
      ),
    );
  }

  /// A refused report of a planned task, or a refused follow-up start: on its project's board where there is one, else
  /// on the window's status line.
  void _reportProblem(String? provider, String? project, Object error) {
    if (_disposed) return;
    if (boards.at(provider, project) case final board?) {
      board.reportActionProblem(error);
    } else {
      host.say(planningFailureWords(error));
    }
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
    if (at.story == null) {
      // A filtered list stands under its view, whose row the window selects for it.
      if (at.filter == null) return null;
      return BlockPlace(
        machine: place.machine,
        place: planningPlaceWritten(at.copyWith(filter: () => null)),
      );
    }
    final up = at.issue == null ? at.copyWith(story: () => null) : at.copyWith(issue: () => null);
    return BlockPlace(machine: place.machine, place: planningPlaceWritten(up));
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

  /// The running work of each project a task asks about, by its source, read while the block lives.
  final _works = <(PlanningSource, String), ProjectWork>{};

  /// What the planner's running work says of [task], found by the key its row says it was started by; null where the
  /// work is not known, its machine has no planner reached, or no task of the work has that key.
  ProjectWorkTask? _plannedOf(BlockTask task) {
    final machine = host.machines.value.where((each) => each.id == task.machine).firstOrNull;
    if (machine == null) return null;
    final row = host.tasks(task.machine).value?.where((each) => each.task == task).firstOrNull;
    if (row == null || row.callerKey.isEmpty) return null;
    final providers = client.providers.where((each) => each.connected);
    final source =
        (providers.where((each) => each.name == machine.name).firstOrNull ??
                (machine.isThisComputer ? providers.where((each) => each.name == LocalPlanner.name).firstOrNull : null))
            ?.source;
    if (source == null) return null;
    // A planner reached again is a new source; the work read from the one before is let go.
    _works.removeWhere((key, work) {
      final gone = !providers.any((each) => identical(each.source, key.$1));
      if (gone) work.dispose();
      return gone;
    });
    final work = _works.putIfAbsent(
      (source, task.project),
      () => ProjectWork(source, task.project)
        ..addListener(_tasksChanged)
        ..start(),
    );
    return switch (work.value) {
      ProjectWorkKnown(:final read) => read.taskOf(row.callerKey),
      ProjectWorkUnknown() => null,
    };
  }

  /// What is kept of [task], found by its own machine and container alone.
  PlannedOffer? _offerOf(BlockTask task) {
    final machine = host.machines.value.where((each) => each.id == task.machine).firstOrNull;
    final offer = machine == null ? null : work.starts.kept.offerOf(machine.name, task.name);
    // Another run of the container is another task, before the kept offer is let go.
    final run = host.tasks(task.machine).value?.where((row) => row.task == task).firstOrNull?.run;
    if (run != null && offer?.run != null && run != offer!.run) return null;
    // A container's name is taken again by another project's task only after this offer's own was removed.
    return offer?.project == null || offer!.project == task.project ? offer : null;
  }

  @override
  BlockTaskFacts? taskFacts(BlockTask task) => switch (_offerOf(task)) {
    null => null,
    final offer => BlockTaskFacts(mayPush: offer.writesCode),
  };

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
    // The planner keeps planning a project another watched machine still lists.
    final others = host.machines.value.where((each) => each.id != machine);
    if (plannedProjects(others).contains(project)) return null;
    return switch (client) {
      final LocalPlanner planner => await planner.forgetProject(project),
      _ => null,
    };
  }

  @override
  Future<void> refresh() async {
    await Future.wait([
      if (client case final LocalPlanner planner) planner.refresh() else _reach(),
      for (final board in boards.sources) board.reloadPlanning(),
    ]);
  }

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _preferences.keep();
    host.removeListener(_changed);
    host.machines.removeListener(_tasksChanged);
    work.starts.kept.changes.removeListener(_tasksChanged);
    _needsYou.dispose();
    client.removeListener(_changed);
    boards.removeListener(_changed);
    boards.dispose();
    keys.dispose();
    seen.dispose();
    work.dispose();
    if (client case final LocalPlanner planner) {
      planner.reports = null;
      if (_own) planner.dispose();
    }
    for (final work in _works.values) {
      work.dispose();
    }
    _works.clear();
    for (final each in [_entries, _none, _about, _tasks]) {
      each.dispose();
    }
  }
}

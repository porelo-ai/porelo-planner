// The test app shows the screen without a window.
// ignore_for_file: implementation_imports
import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanningStartTask, TaskEnded;
import 'package:porelo_contracts_planner/planner.dart' as planner show StartedTask;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'hook_log.dart';

/// How the window answers a start the person pressed: the planner's start that waits for the person's key.
enum PressAnswer {
  /// The window certified the key the start waits for.
  certified,

  /// The press failed, with the words the form holds.
  refused,

  /// No answer ever comes.
  never,
}

/// A provider as the window lists it, entered by hand.
@immutable
class ProviderEntry {
  /// Takes its name, whether it answers and its projects.
  const ProviderEntry(this.name, {this.connected = true, this.projects = const ['demo']});

  /// The provider's name.
  final String name;

  /// Whether it answers now.
  final bool connected;

  /// The projects it lists.
  final List<String> projects;
}

/// A task the mock's planner started itself, so events can be fired for it as Porelo reports them to the planner.
@immutable
class StartedTask {
  /// Takes its project, story, offer, task and container.
  const StartedTask(this.project, this.story, this.offer, this.task, this.container);

  /// The project and story it works for.
  final String project, story;

  /// Its offer, task and container.
  final String offer, task, container;
}

/// Everything the window hands the screen, set by hand, and every call the screen makes toward it, logged.
class WindowStandIn extends ChangeNotifier {
  /// Starts against the in-package fake, logging with [clock].
  WindowStandIn({DateTime Function()? clock, MockPlanningSource? fake})
    : log = HookLog(clock: clock),
      fake = fake ?? MockPlanningSource('fake') {
    this.fake.onTaskStarted = (project, story, offer, task, container) {
      log.add('planner started', {'project': project, 'story': story, 'offer': offer, 'task': task});
      started.add(StartedTask(project, story, offer, task, container));
      notifyListeners();
    };
  }

  /// The log of every call between the screen and the window.
  final HookLog log;

  /// The in-package fake, which needs no process.
  final MockPlanningSource fake;

  /// The way to a planner started with `--mock`, or null while the in-package fake serves.
  PlannerConnection? get connection => _served?.connection;
  ({PlannerConnection connection, HttpTrackerSource tracker, HttpPlannerSource planner})? _served;

  /// Where every provider's board is.
  TrackerSource get tracker => _served?.tracker ?? fake;

  /// Where every provider's runs and plans are.
  PlannerSource get planner => _served?.planner ?? fake;

  /// Whether the in-package fake serves, the only one whose board events can be fired by hand.
  bool get onFake => _served == null;

  /// Serves every provider over [connection], or from the fake for null; a connection let go is closed.
  set connection(PlannerConnection? connection) {
    final old = _served?.connection;
    if (identical(old, connection)) return;
    _served = connection == null
        ? null
        : (connection: connection, tracker: HttpTrackerSource(connection), planner: HttpPlannerSource(connection));
    old?.close();
    started.clear();
    notifyListeners();
  }

  List<ProviderEntry> _providers = const [ProviderEntry('mock')];

  /// The providers, with their projects and connection.
  List<ProviderEntry> get providers => _providers;
  set providers(List<ProviderEntry> value) {
    _providers = List.unmodifiable(value);
    notifyListeners();
  }

  String? _currentProvider = 'mock';

  /// The provider the window has chosen.
  String? get currentProvider => _currentProvider;
  set currentProvider(String? value) {
    _currentProvider = value;
    notifyListeners();
  }

  String? _chosenProject;

  /// The project chosen elsewhere in the window.
  String? get chosenProject => _chosenProject;
  set chosenProject(String? value) {
    _chosenProject = value;
    notifyListeners();
  }

  /// The agents a start may choose.
  List<String> agents = const ['an-agent', 'other-agent'];

  /// How the window answers a start the person pressed.
  PressAnswer pressAnswer = PressAnswer.certified;

  /// The words of a refused press.
  String pressRefusal = 'The key could not be certified.';

  /// Why a task cannot be opened, or null when it can.
  String? openUnavailable;

  /// The tasks the mock's planner started itself, the newest last.
  final List<StartedTask> started = [];

  /// Tells the forms that a setting changed.
  void changed() => notifyListeners();

  /// The providers as the screen's client lists them, each serving from [tracker] and [planner].
  List<PlanningProvider> get planningProviders => [
    for (final entry in _providers)
      PlanningProvider(
        name: entry.name,
        connected: entry.connected,
        projects: entry.projects,
        tracker: tracker,
        planner: planner,
      ),
  ];

  /// The window's press of a start that waits for the person's key: logs it and answers as [pressAnswer] says.
  Future<void> press(PlannerSource source, String project, String story, PlanningStartTask task) async {
    log.add('press', {'source': source.label, 'project': project, 'story': story, ...orderFields(task)});
    switch (pressAnswer) {
      case PressAnswer.refused:
        throw PlanningRefusal('NotCertified', const {}, pressRefusal);
      case PressAnswer.never:
        return Completer<void>().future;
      case PressAnswer.certified:
        return;
    }
  }

  /// Fires a task's event on the mock's planner, as Porelo reports it to the planner.
  Future<void> fire(StartedTask task, String event, {required String machine, TaskEnded? ended}) async {
    log.add('planner.taskEvent', {
      'project': task.project,
      'task': task.task,
      'event': event.toLowerCase(),
      'offer': task.offer,
      'container': task.container,
      'machine': machine,
      if (ended != null) 'ended': ended.toJson(),
    });
    try {
      await fake.taskEvent(
        task.project,
        task.task,
        event,
        offer: task.offer,
        container: task.container,
        machine: machine,
        ended: ended,
      );
    } catch (error) {
      log.add('planner.taskEvent refused', {'error': '$error'});
    }
  }
}

/// A planner order's fields as the window is handed them, as the log shows them: the members of the order's role,
/// never the role.
Map<String, Object?> orderFields(PlanningStartTask task) => {
  'offer': task.offer,
  'repository': task.repository,
  'issues': task.issues,
  'kind': task.kind,
  'agent': task.agent,
  'model': task.model,
  'mode': task.mode,
  'prompt': task.prompt,
  'rights': task.rights,
  'readLanded': task.readLanded,
  'projectServices': task.projectServices,
  if (task.opensTerminal ?? false) 'opensTerminal': true,
  if (task.readOnly ?? false) 'readOnly': true,
  if (task.allRepositories ?? false) 'allRepositories': true,
  if (task.noGate ?? false) 'noGate': true,
  if (task.task != null) 'task': task.task,
  if (task.ownTask ?? false) 'ownTask': true,
  if (task.place != null) 'place': task.place!.toJson(),
};

/// The window's place, moved by the screen and by hand; the screen's moves are logged.
class RecordingHost extends ChangeNotifier implements PlanningHost {
  /// Logs into [log].
  RecordingHost(this.log);

  /// Where the calls are written.
  final HookLog log;

  PlanningPlace _place = const BoardPlace();

  @override
  PlanningPlace get place => _place;

  @override
  void go(PlanningPlace place) {
    log.add('host.go', _placeFields(place));
    _place = place;
    notifyListeners();
  }

  /// Moves the screen as the window would, without a call of the screen's.
  void setPlace(PlanningPlace place) {
    _place = place;
    notifyListeners();
  }

  @override
  Future<void> openLink(Uri address) async => log.add('host.openLink', {'address': '$address'});

  @override
  void openNeedsYou() => log.add('host.openNeedsYou', const {});
}

Map<String, Object?> _placeFields(PlanningPlace place) => {
  'project': place.project,
  'source': place.source,
  'story': place.story,
  'issue': place.issue,
};

/// What the window does with a run's tasks: opening one is logged.
class RecordingTasks implements PlanningTaskChanges {
  /// Logs into [window]'s log.
  RecordingTasks(this.window);

  /// The window whose log this keeps.
  final WindowStandIn window;

  // Asked on every frame that shows a task, so it is answered from the form and not logged.
  @override
  String? unavailable(ProjectBoard board, String task) => window.openUnavailable;

  @override
  void open(ProjectBoard board, String task) => window.log.add('taskChanges.open', {'task': task});

  @override
  void follow(
    ProjectBoard board,
    PlannerSource source,
    String project,
    PlanningStartTask order,
    planner.StartedTask start, {
    String? Function()? recorded,
    bool Function()? stopped,
  }) => window.log.add('taskChanges.follow', {'project': project, 'offer': order.offer});
}

/// The agents a start may choose, as the form lists them; each ask is logged.
class RecordingAgents implements PlanningAgents {
  /// Answers from [window]'s form.
  RecordingAgents(this.window);

  /// The window whose agents and log this uses.
  final WindowStandIn window;

  @override
  Future<BlockAgents> on(PlannerSource source) async {
    window.log.add('agents.on', {'source': source.label});
    return _listed;
  }

  BlockAgents get _listed => BlockAgents([for (final agent in window.agents) BlockAgent(agent, choice: Text(agent))]);

  @override
  AssistantMachine assistantOn(PlannerSource source, String project) {
    window.log.add('agents.assistantOn', {'source': source.label, 'project': project});
    return _StandInMachine(this);
  }
}

/// The machine an assistant runs on, with the agents of the form.
class _StandInMachine implements AssistantMachine {
  const _StandInMachine(this.agentsOf);

  final RecordingAgents agentsOf;

  @override
  String get name => 'stand-in machine';

  @override
  Future<BlockAgents> agents() async => agentsOf._listed;

  @override
  Future<String?> whyNot() async => null;
}

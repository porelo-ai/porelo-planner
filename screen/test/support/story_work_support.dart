import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart' show Key, Text, Widget;
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

/// The agents a test's machine offers a start, and what it could not read.
class FakeAgents implements PlanningAgents {
  /// Offers [agents], two by default as a machine with two agents installed does.
  FakeAgents([
    this.agents = const [
      BlockAgent('an-agent', choice: Text('an-agent')),
      BlockAgent('other-agent', choice: Text('other-agent')),
    ],
  ]);

  /// The agents offered.
  final List<BlockAgent> agents;

  /// What could not be read, by agent, in the window's words.
  Map<String, String> failures = {};

  /// The sources asked, in order.
  final List<PlannerSource> asked = [];

  @override
  Future<BlockAgents> on(PlannerSource source) async {
    asked.add(source);
    return BlockAgents(agents, failures);
  }

  /// Why the machine cannot start an assistant, or null where it can.
  Future<String?> Function() whyNot = () async => null;

  /// Lists the agents for an assistant.
  late Future<BlockAgents> Function() listing = () async => BlockAgents(agents, failures);

  @override
  BlockSignIn? signIn(PlannerSource source) => null;

  @override
  AssistantMachine assistantOn(PlannerSource source, String project) => _FakeMachine(this);
}

class _FakeMachine implements AssistantMachine {
  const _FakeMachine(this.of);

  final FakeAgents of;

  @override
  String get name => 'laptop';

  @override
  Future<BlockAgents> agents() => of.listing();

  @override
  Future<String?> whyNot() => of.whyNot();

  @override
  BlockSignIn? signIn() => null;
}

/// A start form whose start is the stand-in's own and whose agents are [agents], two by default.
StoryWork planningStoryWork(
  ProjectBoard board,
  Story story,
  String to, {
  Map<ProjectBoard, String>? machines,
  List<String> unavailableMachines = const [],
  PlanningAgents? agents,
  PlanningPress? press,
  PlanKeys? keys,
}) => StoryWork(
  board,
  story,
  to,
  press: press,
  keys: keys,
  agentChoices: agents ?? FakeAgents(),
  machines: machines,
  unavailableMachines: unavailableMachines,
);

/// Lets a frame and its animations finish, as the window's scenarios settle.
Future<void> settle(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 350));
  await tester.pump(const Duration(milliseconds: 350));
}

/// Types [text], an end as `yyyy-MM-dd HH:mm`, into the date and the time of the end field [name].
Future<void> enterEnd(WidgetTester tester, String name, String text) async {
  final [date, time] = text.split(' ');
  await tester.enterText(find.byKey(Key('$name-date')), date);
  await tester.enterText(find.byKey(Key('$name-time')), time);
}

/// Goes on through Start work's steps, as a person pressing Next does, until [target] shows.
Future<void> nextUntil(WidgetTester tester, Finder target) async {
  for (var step = 0; step < 5 && target.evaluate().isEmpty; step++) {
    final next = find.byKey(const Key('story-work-next'));
    expect(next, findsOneWidget, reason: 'Start work offers Next on the way to $target');
    await tester.tap(next);
    await settle(tester);
  }
  expect(target, findsWidgets, reason: 'Start work reaches $target');
}

/// The window's place as a test holds it: where the screen stands, and every move it asked for.
class TestHost extends ChangeNotifier implements PlanningHost {
  PlanningPlace _place = const BoardPlace();

  /// The places the screen went to, in order.
  final List<PlanningPlace> history = [];

  /// The links the screen opened.
  final List<Uri> opened = [];

  @override
  PlanningPlace get place => _place;

  @override
  void go(PlanningPlace place) {
    history.add(place);
    _place = place;
    notifyListeners();
  }

  @override
  Future<void> openLink(Uri address) async => opened.add(address);

  @override
  void openNeedsYou() {}
}

/// A window that opens no task and holds none back.
class NoTasks implements PlanningTaskChanges {
  /// Opens no task.
  const NoTasks();

  @override
  String? unavailable(ProjectBoard board, String task) => null;

  @override
  void open(ProjectBoard board, String task) {}

  @override
  void openTerminal(ProjectBoard board, String task) {}
}

/// The planning screen over [boards], starting on the stand-in and choosing from [agents].
PlanningScreen planningView({
  required MachinePlans plans,
  PlanningHost? host,
  PlanningAgents? agents,
  PlanningWizards? wizards,
  Widget? pageButton,
  Widget? pageNote,
}) => PlanningScreen(
  plans: plans,
  host: host ?? TestHost(),
  press: null,
  taskChanges: const NoTasks(),
  agents: agents ?? FakeAgents(),
  wizards: wizards,
  pageButton: pageButton,
  pageNote: pageNote,
);

/// What the runs of [board] fill its pages with, whose tasks [onTask] opens and [unavailable] refuses; no start is
/// offered.
RunPlaces runPlaces(
  ProjectBoard board, {
  void Function(String task)? onTask,
  String? Function(String task)? unavailable,
}) {
  board.runs.taskChanges = _Tasks(onTask ?? (_) {}, unavailable ?? (_) => null);
  return RunPlaces(board, hooks: null, host: null, machine: '', work: null);
}

class _Tasks implements PlanningTaskChanges {
  _Tasks(this._open, this._unavailable);

  final void Function(String task) _open;
  final String? Function(String task) _unavailable;

  @override
  String? unavailable(ProjectBoard board, String task) => _unavailable(task);

  @override
  void open(ProjectBoard board, String task) => _open(task);

  @override
  void openTerminal(ProjectBoard board, String task) => _open(task);
}

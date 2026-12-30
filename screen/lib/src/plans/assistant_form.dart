import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show StartedTask, WorkRule;

import '../board/planning_board.dart';
import '../shared/client.dart';
import '../shared/reading.dart';
import 'board_runs.dart';
import 'planner_source.dart';
import 'start_hooks.dart';

/// What the person fills in to start their assistant, and what became of the start. It keeps everything typed until it
/// is disposed, whatever was refused meanwhile.
class AssistantForm extends ChangeNotifier {
  /// A form for the project [board] shows, whose assistant runs on [machine]; [projectFileLines] are the lines the
  /// project's file lacks, none where nothing is missing.
  AssistantForm(this.board, {required this.machine, required this.projectFileLines, this.press})
    : project = board.project,
      _source = board.runs.planner {
    _stopFollowing = board.follow(notifyListeners);
    unawaited(_readAgents());
    unawaited(_readWhyNot());
  }

  /// The most characters the first words hold, as the planner takes them.
  static const mostWords = 4000;

  /// The board the assistant works on.
  final ProjectBoard board;

  /// The machine the assistant runs on.
  final AssistantMachine machine;

  /// What the window does for a start that waits for the person's key.
  final PlanningPress? press;

  /// The project the assistant is for.
  final String project;

  /// The planner asked for it.
  final PlannerSource _source;

  /// The first words to the assistant, as typed.
  String words = '';

  /// The model, as typed; empty for the one the work rules name.
  String model = '';

  /// The lines the project's file lacks, for the person to add; those of the last refusal that named some.
  List<String> projectFileLines;

  /// Whether the last start was refused for [projectFileLines].
  bool linesRefused = false;

  /// The agents the machine offers, once it said so.
  BlockAgents? listed;

  /// The name of the agent chosen; until the person chooses, the first one listed that a work rule offers, else the
  /// first one listed.
  String? agent;

  /// Whether the start is under way.
  bool starting = false;

  /// Why the last start was refused, in words, until the next one.
  String? refused;

  /// The planner's start, once it took one.
  StartedTask? started;

  String? _agentsProblem;
  String? _notOffered;
  bool _asked = false;
  bool _disposed = false;
  late final VoidCallback _stopFollowing;

  /// Why the first words cannot be sent, or null when they can.
  String? get wordsProblem {
    if (words.trim().isEmpty) return 'Say in a few words what it is about.';
    // The planner counts characters, not what the field shows as one.
    return words.runes.length > mostWords ? 'At most $mostWords characters.' : null;
  }

  /// Why the agent and the model cannot start, or null when they can.
  String? get whoProblem {
    if (_notOffered ?? _agentsProblem case final problem?) return problem;
    if (!_asked || listed == null) return 'Waiting for the agents of $_machine.';
    if (agent == null) return 'No agent is installed on $_machine; nothing can be started until one is.';
    // The planner takes no agent that no rule offers, whatever model is named beside it.
    if (board.runs.rules != null && _ruled(agent) == null) {
      return 'The project\'s work rules do not offer ${planningShown(agentWords)}. Choose another agent.';
    }
    return _modelSent == null ? 'The project\'s work rules are not read, so name a model.' : null;
  }

  /// The chosen agent in words.
  String get agentWords => listed?.agents.where((each) => each.name == agent).firstOrNull?.words ?? agent ?? 'No agent';

  /// The model in words.
  String get modelWords => _modelTyped ?? 'model of the work rules';

  String? get _modelTyped => model.trim().isEmpty ? null : model.trim();

  /// The model sent: the one typed, else the one the first work rule that offers the agent names for it. The planner
  /// takes an agent only with its model, so an agent no rule names has none.
  String? get _modelSent => _modelTyped ?? _ruled(agent);

  /// The model the first work rule that offers the agent named [name] names for it; null where none offers it.
  String? _ruled(String? name) =>
      (board.runs.rules?.rules ?? const <WorkRule>[]).map((rule) => rule.models[name]).nonNulls.firstOrNull;

  String get _machine => planningShown(machine.name);

  /// Takes [typed] as the first words.
  void typeWords(String typed) {
    words = typed;
    _changed();
  }

  /// Takes [typed] as the model.
  void typeModel(String typed) {
    model = typed;
    _changed();
  }

  /// Chooses the agent named [name].
  void chooseAgent(String name) {
    agent = name;
    _changed();
  }

  /// Hands the words to the planner and answers whether it started the assistant. A refusal stands in [refused], with
  /// everything typed kept, so the person can change it or try again.
  Future<bool> start() async {
    if (starting || wordsProblem != null || whoProblem != null) return false;
    if (!_boardStands) {
      refused = 'The board shows another project or planner now. Cancel and open this again.';
      _changed();
      return false;
    }
    starting = true;
    refused = null;
    linesRefused = false;
    _changed();
    try {
      started = await board.runs.startAssistant(words, agent: agent, model: _modelSent, press: press);
      return started != null;
    } catch (error) {
      _refuse(error);
      return false;
    } finally {
      starting = false;
      _changed();
    }
  }

  bool get _boardStands => !board.isDisposed && board.project == project && identical(board.runs.planner, _source);

  void _refuse(Object error) {
    refused = planningFailureWords(error);
    if (error is PlanningRefusal && error.name == 'ProjectFileLacks') {
      if (error.parameters['projectFileLines'] case final List<String> lines) {
        projectFileLines = lines;
        linesRefused = true;
      }
    }
  }

  Future<void> _readAgents() async {
    try {
      final read = await machine.agents();
      listed = read;
      final names = read.agents.map((each) => each.name);
      agent = names.where((name) => _ruled(name) != null).firstOrNull ?? names.firstOrNull;
    } catch (error) {
      _agentsProblem = 'The agents of $_machine could not be read: ${planningFailureWords(error)}';
    }
    _changed();
  }

  Future<void> _readWhyNot() async {
    try {
      _notOffered = await machine.whyNot();
    } catch (error) {
      _notOffered = 'Whether $_machine can start an assistant could not be read: ${planningFailureWords(error)}';
    }
    _asked = true;
    _changed();
  }

  void _changed() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _stopFollowing();
    super.dispose();
  }
}

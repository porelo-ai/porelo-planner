import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show WorkRule;

import '../board/planning_board.dart';
import '../shared/reading.dart';
import 'board_runs.dart';
import 'planner_source.dart';
import 'start_hooks.dart';

/// The first words the assistant's start holds for the pre-analysis of a story where the project gives none of its own;
/// `{story}` stands for the story's id.
const preAnalysisWords = 'Analyze the story {story} with me.';

/// What the person fills in to start their assistant.
class AssistantForm extends ChangeNotifier {
  /// A form for the project [board] shows, whose assistant runs on [machine]; [projectFileLines] are the lines the
  /// project's file lacks, none where nothing is missing. With [story] it starts that story's pre-analysis.
  AssistantForm(this.board, {required this.machine, required this.projectFileLines, this.story, this.press})
    : project = board.project,
      _source = board.runs.planner,
      signIn = machine.signIn() {
    signIn?.addListener(_changed);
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

  /// The window's sign-in of the agent chosen; null where no window offers one.
  final BlockSignIn? signIn;

  /// The story without issues it is started for, as the person saw it; null for an assistant of no story.
  final AssistantStory? story;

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

  /// The lines the project's file lacks, for the person to add.
  final List<String> projectFileLines;

  /// The agents the machine offers, once it said so.
  BlockAgents? listed;

  /// The name of the agent chosen; until the person chooses, the first one listed that a work rule offers, else the
  /// first one listed.
  String? agent;

  /// Whether the board was told to ask for the assistant.
  bool _begun = false;

  /// Why nothing was asked of the planner, in words.
  String? refused;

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
    if (agent == null) {
      return listed!.failures.isEmpty
          ? 'No agent is installed on $_machine; nothing can be started until one is.'
          : 'No agent of $_machine can be used; nothing can be started until one can.';
    }
    // The planner takes no agent that no rule offers, whatever model is named beside it.
    if (board.runs.rules != null && _ruled(agent) == null) {
      return 'The project\'s work rules do not offer ${planningShown(agentWords)}. Choose another agent.';
    }
    if (_modelSent == null) return 'The project\'s work rules are not read, so name a model.';
    return signIn?.holds;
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
    _followAgent();
    _changed();
  }

  /// Has the board ask the planner for the assistant and answers whether it does: the board's line shows from then on
  /// what becomes of it, a refusal too, so nothing is waited for here.
  Future<bool> start() async {
    if (_begun || wordsProblem != null || whoProblem != null) return false;
    if (!_boardStands) {
      refused = 'The board shows another project or planner now. Cancel and open this again.';
      _changed();
      return false;
    }
    _begun = true;
    unawaited(
      board.runs.beginAssistant(
        (words: words, agent: agent, agentWords: agentWords, model: model),
        model: _modelSent,
        story: story,
        press: press,
      ),
    );
    return true;
  }

  bool get _boardStands => !board.isDisposed && board.project == project && identical(board.runs.planner, _source);

  Future<void> _readAgents() async {
    try {
      final read = await machine.agents();
      listed = read;
      final names = read.agents.map((each) => each.name);
      // The agent of a start opened again stays, where it is still offered.
      if (!names.contains(agent)) {
        agent = names.where((name) => _ruled(name) != null).firstOrNull ?? names.firstOrNull;
      }
      _followAgent();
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

  void _followAgent() {
    if (!_disposed) signIn?.follow(agent, label: agentWords);
  }

  void _changed() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _stopFollowing();
    signIn?.dispose();
    super.dispose();
  }
}

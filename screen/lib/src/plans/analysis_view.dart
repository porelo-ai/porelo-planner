import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart' show weakerProtectionWords;
import 'package:porelo_contracts_planner/planner.dart' hide Size, State;

import '../board/planning_board.dart' show planningChangedItems;
import '../shared/client.dart';
import '../shared/hooks.dart';
import '../shared/reading.dart';
import 'analysis_models.dart';
import 'analysis_release.dart';
import 'analysis_source.dart';
import 'analysis_starts.dart';
import 'plan_keys.dart' show KeyCertifier;
import 'ui/run_widgets.dart' show planningUnknownWord;
import 'ui/weaker_protection.dart';

part 'analysis_accepting.dart';
part 'analysis_questions.dart';
part 'analysis_undecided.dart';

/// What the view reads of the board: the stories' titles, their issues in the board's order and the issues' titles.
abstract interface class AnalysisBoard {
  /// The story's title, or null where the board does not hold it.
  String? storyTitle(String story);

  /// The story's name where its whole id takes too much room.
  String storyName(String story);

  /// The story's issues in the board's order.
  List<String> issuesOf(String story);

  /// The issue's title, or null where the board does not hold it.
  String? issueTitle(String issue);

  /// Whether the issue stands in a state whose work is an analysis or an estimate.
  bool inAnalysis(String issue);

  /// What [refusal] of an agent's start says to the person, never by its name.
  String refusedStartWords(TaskRefusal refusal);
}

/// The view's colors, as the released design draws them.
abstract final class AnalysisColors {
  static const text = Color(0xFF1F2A30);
  static const muted = Color(0xFF5B6770);
  static const heading = Color(0xFF445259);
  static const line = Color(0xFFDCE2E5);
  static const teal = Color(0xFF0B6B6E);
  static const tealSoft = Color(0xFFDDF0F0);
  static const tealDeep = Color(0xFF0B5557);
  static const waits = Color(0xFF7A4A00);
  static const amberSoft = Color(0xFFFFF1D6);
  static const amberText = Color(0xFF5A3A00);
  static const green = Color(0xFF1E6B34);
  static const greenSoft = Color(0xFFDDF2E3);
  static const violet = Color(0xFF46338A);
  static const violetSoft = Color(0xFFECE6FB);
  static const grey = Color(0xFF33414B);
  static const greySoft = Color(0xFFE6EBEE);
  static const blocking = Color(0xFFB0186B);
  static const blockingSoft = Color(0xFFFCE4F1);
}

/// The most UTF-16 code units a rejection's reason takes, as the contract counts them.
const analysisReasonMost = 2000;

/// The most UTF-16 code units the person's own words to a question take, as the contract counts them.
const analysisWordsMost = 4000;

/// The most million tokens per issue Extend takes: the contract's 64-bit count of tokens, in millions.
const analysisMostMillionTokens = 9223372036854;

/// Below this width the head's buttons stand under its lines and a group's summary under its title.
const analysisNarrow = 640.0;

/// The tabs this view draws.
enum AnalysisTab {
  /// The points to decide.
  issues,

  /// The agents' questions to the person.
  questions,

  /// The agents.
  agents,

  /// The questions between agents.
  between,
}

/// The name the group of points that name several issues goes by among the issues.
const analysisAcross = 'Across several issues';

/// The plan whose draft an analysis analyzes, as the analysis's head names it.
@immutable
class AnalysisPlan {
  /// The draft's [title], and [onViewWhole], which opens the draft's own page.
  const AnalysisPlan({required this.title, required this.onViewWhole});

  /// The draft's name, or when it was made while it has none.
  final String title;

  /// Opens the draft's own page with its Gantt chart.
  final VoidCallback onViewWhole;
}

/// One analysis, live, as the released design draws it: its head, the changes the person's answers made, and the
/// tabs To decide, Questions for you, Agents and Questions between agents.
class AnalysisView extends StatefulWidget {
  /// Shows [analysis] of [project] from [source]; [window] is the window as the screen asks it, [certifier] its
  /// certify, [machine] the machine the agents' keys are made on and [provider] the planner's name for its chat.
  const AnalysisView({
    super.key,
    required this.source,
    required this.project,
    required this.analysis,
    required this.board,
    required this.machine,
    required this.provider,
    this.window,
    this.certifier,
    this.plan,
    this.starts,
    this.now = DateTime.now,
  });

  /// The planner's analyses.
  final AnalysisSource source;

  /// The project.
  final String project;

  /// The analysis's id.
  final String analysis;

  /// The board the analysis's stories stand on.
  final AnalysisBoard board;

  /// The machine whose keys the agents draw.
  final String machine;

  /// The planner's name, as the window opens its chats.
  final String provider;

  /// The window; a console or a chat is offered only where it has one.
  final Object? window;

  /// The window's certify; nothing is released or started without it.
  final KeyCertifier? certifier;

  /// The plan whose draft is analyzed; null for loose stories.
  final AnalysisPlan? plan;

  /// The starts made elsewhere, whose agents start while the page already shows; null for none.
  final AnalysisStarts? starts;

  /// The clock.
  final DateTime Function() now;

  @override
  State<AnalysisView> createState() => _AnalysisViewState();
}

class _AnalysisViewState extends State<AnalysisView> {
  late ValueListenable<Analysis?> _live;
  Analysis? _shown;
  Object? _failed;
  String? _problem;

  /// What the refusal shown as [_problem] names, one line each; empty where it names nothing.
  List<String> _reasons = const [];

  /// The questions of the block sent last that were answered already, in words; shown until the next step.
  String? _notice;
  bool _busy = false;

  /// Whether this page's own acceptance is under way.
  bool _accepting = false;

  /// Whether nothing may be sent now: a step of this page is under way, or the analysis is being accepted, here or in
  /// another window.
  bool get _held => _busy || _shown?.accepting != null;

  /// Whether the page shows how far the acceptance of [read] is: from the press on, here or in another window.
  bool _saving(Analysis read) => read.state != AnalysisState.accepted && (_accepting || read.accepting != null);

  AnalysisTab _tab = AnalysisTab.issues;
  final _open = <String>{};
  final _agentsOpen = <String>{};
  String? _rejecting;
  final _reason = TextEditingController();
  bool _extending = false;
  final _hours = TextEditingController(text: '1');
  final _tokens = TextEditingController(text: '40');

  @override
  void initState() {
    super.initState();
    _follow();
  }

  @override
  void didUpdateWidget(AnalysisView old) {
    super.didUpdateWidget(old);
    if (old.source != widget.source || old.project != widget.project || old.analysis != widget.analysis) {
      _live.removeListener(_changed);
      _shown = null;
      _follow();
    }
  }

  void _follow() {
    _live = widget.source.watchAnalysis(widget.project, widget.analysis)..addListener(_changed);
    _shown = _live.value;
    unawaited(
      widget.source
          .readAnalysis(widget.project, widget.analysis)
          .then(
            (_) {},
            onError: (Object error) {
              if (mounted) setState(() => _failed = error);
            },
          ),
    );
  }

  @override
  void dispose() {
    _live.removeListener(_changed);
    _reason.dispose();
    _walk.dispose();
    _hours.dispose();
    _tokens.dispose();
    super.dispose();
  }

  PlanningConsole? get _console => switch (widget.window) {
    final PlanningConsole console when console.canShowConsole => console,
    _ => null,
  };

  void _changed() {
    final now = _live.value;
    if (now == null) return;
    final before = _shown;
    final window = widget.window;
    if (before != null && window is PlanningConsole) {
      // A task no agent runs any more closes the window's panel where it shows that task: its agent was stopped, has
      // another task, as after Analyze again in another window, or is gone. While the analysis itself runs, the task of
      // an agent that ended by itself stays open, since the person may be reading what it wrote last.
      bool open(Analysis read, AnalysisAgent agent) =>
          read.state == AnalysisState.running || agent.live != AnalysisAgentLive.ended;
      final running = {
        for (final agent in now.agents)
          if (open(now, agent)) ?_taskOf(agent),
      };
      for (final agent in before.agents) {
        if (!open(before, agent)) continue;
        if (_taskOf(agent) case final task? when !running.contains(task)) {
          window.closeConsole(provider: widget.provider, project: task.project, task: task.name);
        }
      }
    }
    final gone = [
      if (before != null) ...[..._walk.carry(before.questions, now.questions), ?_carryRejection(before, now)],
    ];
    setState(() {
      _shown = now;
      _failed = null;
      if (gone.isNotEmpty) _notice = [?_notice, ...gone].join('\n');
    });
  }

  /// Keeps the reason being written for a point whose key [now] holds no longer: at the same point of the same agent
  /// where it only reads otherwise. Answers what the person is told, or null where nothing was written.
  String? _carryRejection(Analysis before, Analysis now) {
    bool rejected(AnalysisPoint point) => point.key == _rejecting;
    final old = before.points.where(rejected).firstOrNull;
    if (old == null || now.points.any(rejected)) return null;
    final next = now.points
        .where((point) => point.agent == old.agent && point.id == old.id && point.kind == old.kind && point.toDecide)
        .firstOrNull;
    _rejecting = next?.key;
    final reason = _reason.text.trim();
    if (next == null) _reason.clear();
    if (reason.isEmpty) return null;
    return next == null
        ? 'The point you were rejecting is gone, and your reason with it: "$reason"'
        : 'The point you are rejecting changed: read it again. Your reason is kept.';
  }

  static ({String project, String name})? _taskOf(AnalysisAgent agent) => switch (agent.task) {
    final task? => (project: task.project, name: task.name),
    null => null,
  };

  Future<void> _act(Future<void> Function() step) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _problem = null;
      _reasons = const [];
      _notice = null;
    });
    try {
      await step();
    } on Object catch (error) {
      if (mounted) {
        setState(() {
          _problem = _problemWords(error);
          _reasons = _reasonsOf(error);
        });
        if (_outdated(error)) _readAnew();
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// Whether [error] says that the planner holds the analysis otherwise than this page shows it.
  static bool _outdated(Object error) =>
      error is PlanningRefusal &&
      error.name == 'AnalysisRefused' &&
      const {
        AnalysisProblemParametersCode.unknownPoint,
        AnalysisProblemParametersCode.answered,
        AnalysisProblemParametersCode.notAcceptable,
        AnalysisProblemParametersCode.notEndable,
      }.contains(error.parameters['code']);

  /// Reads the analysis once more, beside the refusal shown; a read that fails leaves what is shown.
  void _readAnew() =>
      unawaited(widget.source.readAnalysis(widget.project, widget.analysis).then((_) {}, onError: (_) {}));

  /// What [error] of a step says; a start Porelo refused is said as on every other page.
  String _problemWords(Object error) => switch (error) {
    PlanningRefusal(name: 'AnalysisStartRefused', parameters: {'refusal': final TaskRefusal refusal}) =>
      widget.board.refusedStartWords(_ended(refusal)),
    _ => '$error',
  };

  /// [refusal] with the last line of its words alone, where the reason that ended a start stands.
  static TaskRefusal _ended(TaskRefusal refusal) =>
      TaskRefusal(name: refusal.name, parameters: refusal.parameters, detail: _linesOf(refusal).lastOrNull ?? '');

  static List<String> _linesOf(TaskRefusal refusal) => [
    for (final line in refusal.detail.split(RegExp(r'\r\n|\r|\n')))
      if (line.trim().isNotEmpty) line.trimRight(),
  ];

  /// What [error] names beside its description: the reasons of a refused analysis, the whole output of a start that
  /// said more than one line, or the question and the line of a block of answers refused for a date.
  List<String> _reasonsOf(Object error) {
    if (error is! PlanningRefusal) return const [];
    final named = error.parameters;
    if (error.name == 'AnalysisRefused') {
      return [for (final reason in readStrings(named['reasons'])) planningShown(reason, multiline: false)];
    }
    if (named['refusal'] case final TaskRefusal refusal) {
      final lines = _linesOf(refusal);
      return lines.length < 2 ? const [] : [planningShown(lines.join('\n'))];
    }
    final question = _shown?.questions.where((each) => each.key == named['item']).firstOrNull;
    if (error.name != 'TextDated' || question == null) return _itemOf(error);
    return [
      planningShown(
        'The question "${question.text}", line ${named['line']} of its answer: ${named['text']}',
        multiline: false,
      ),
    ];
  }

  /// The issue a [refusal] of the board names, with the field and the reason as far as it gives them; empty where it
  /// names no issue.
  static List<String> _itemOf(PlanningRefusal refusal) {
    String? named(String key) => switch (refusal.parameters[key]) {
      final String value when value.trim().isNotEmpty => value,
      _ => null,
    };
    final item = named('item');
    if (item == null) return planningChangedItems(refusal);
    final where = [item, ?named('field')].join(', ');
    final why = named('reason') ?? named('text');
    return [planningShown('$where${why == null ? '' : ': $why'}', multiline: false)];
  }

  /// Releases the keys the analysis's release names until [wanted], kept within the window's latest end, and runs
  /// [then] once the window signed them.
  Future<void> _released(Analysis read, DateTime wanted, Future<void> Function() then) async {
    if (widget.machine.isEmpty) {
      throw const PlanningRefusal(
        'NoMachine',
        {},
        "This window names no machine for the agents' keys, so nothing is released.",
      );
    }
    final certifier = widget.certifier;
    if (certifier == null) {
      throw const PlanningRefusal('NoCertify', {}, 'This window cannot release keys, so no agent is started.');
    }
    final until = analysisReleaseUntil(wanted, certifier.latestReleaseEnd());
    if (until == null) {
      throw const PlanningRefusal(
        'NoReleaseEnd',
        {},
        'This window does not know how long a release may hold, so nothing can be released.',
      );
    }
    final stock = read.release.stock;
    final release = analysisRelease(read.release, work: _work(read), until: until);
    if (release.workProblem case final problem?) throw PlanningRefusal('WorkTooLong', const {}, problem);
    await certifier.certify(
      machine: widget.machine,
      project: widget.project,
      purpose: stock,
      count: release.tasks,
      until: until,
      release: release.toBlock(stock),
    );
    await then();
  }

  String _work(Analysis read) =>
      analysisWorkWords([for (final story in read.stories) (story, widget.board.storyTitle(story))]);

  /// Reads the analysis anew, so the release ends where the planner's answer of now says, and releases it as
  /// [_released] does.
  Future<void> _releasedAnew(Analysis read, Future<void> Function(Analysis fresh) then) async {
    final fresh = await widget.source.readAnalysis(widget.project, read.analysis);
    await _released(fresh, fresh.release.untilTime, () => then(fresh));
  }

  void _start(Analysis read) {
    final starts = widget.starts;
    starts?.again(read.analysis);
    _act(
      () => _releasedAnew(
        read,
        (fresh) =>
            starts?.begin(widget.source, widget.project, fresh.analysis) ??
            widget.source.startAnalysis(widget.project, fresh.analysis),
      ),
    );
  }

  /// Whether the agents wait for the person to start them, which they do not while a start made elsewhere goes on.
  bool _unstarted(Analysis read) =>
      read.state == AnalysisState.made && !(widget.starts?.underWay(read.analysis) ?? false);

  void _again(Analysis read) => _act(
    () => _releasedAnew(read, (fresh) async {
      await widget.source.analyzeAgain(widget.project, fresh.analysis);
      // The agents it replaces have ended; their consoles close.
      final window = widget.window;
      if (window is! PlanningConsole) return;
      for (final agent in fresh.agents) {
        if (agent.task case final task?) {
          window.closeConsole(provider: widget.provider, project: task.project, task: task.name);
        }
      }
    }),
  );

  /// Ends the analysis once the person says so.
  Future<void> _askEnd(Analysis read) async {
    final what = switch (read.stories) {
      [final story] => planningShown(story, multiline: false),
      final stories => '${stories.length} stories',
    };
    final yes = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text('End the analysis of $what?'),
        content: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 440),
          child: Text(
            _unstarted(read)
                ? 'It was not started. Each issue keeps its state.'
                : 'Its agents are stopped, and it takes no more answers. No plan is written into an issue, and each '
                      'issue keeps its state. Proposals you already accepted stay.',
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(context, false), child: const Text('Cancel')),
          FilledButton(
            key: const Key('analysis-end-confirm'),
            onPressed: () => Navigator.pop(context, true),
            child: const Text('End analysis'),
          ),
        ],
      ),
    );
    if (yes != true || !mounted) return;
    await _act(() => widget.source.endAnalysis(widget.project, read.analysis));
  }

  int? get _hoursEntered {
    final value = int.tryParse(_hours.text.trim());
    return value != null && value >= 1 && value <= 168 ? value : null;
  }

  int? get _tokensEntered {
    final value = int.tryParse(_tokens.text.trim());
    return value != null && value >= 1 && value <= analysisMostMillionTokens ? value : null;
  }

  void _extend(Analysis read) {
    final hours = _hoursEntered;
    final tokens = _tokensEntered;
    if (hours == null || tokens == null) return;
    _act(
      () => _released(read, widget.now().add(Duration(hours: hours)), () async {
        await widget.source.extendAnalysis(
          widget.project,
          read.analysis,
          hours: hours,
          tokensPerIssue: tokens * 1000000,
        );
        if (mounted) setState(() => _extending = false);
      }),
    );
  }

  void _answer(AnalysisPoint point, String answer, {String? reason}) => _act(() async {
    await widget.source.answerPoint(widget.project, widget.analysis, point.key, answer, reason: reason);
    if (answer == AnalysisAnswerKind.reject && mounted) setState(() => _rejecting = null);
  });

  void _discuss(AnalysisPoint point) {
    final task = point.task;
    final console = _console;
    _act(() async {
      await widget.source.answerPoint(widget.project, widget.analysis, point.key, AnalysisAnswerKind.discuss);
      if (!mounted) return;
      if (task != null && console != null) {
        console.showConsole(provider: widget.provider, project: task.project, task: task.name, agent: point.agent);
      }
    });
  }

  void _openTask(AnalysisAgent agent) {
    final task = agent.task;
    final console = _console;
    if (task == null || console == null) return;
    try {
      console.showConsole(provider: widget.provider, project: task.project, task: task.name, agent: agent.name);
    } on PlanningRefusal catch (refused) {
      setState(() {
        _problem = '$refused';
        _reasons = const [];
      });
    }
  }

  void _openChat(String chat) {
    final window = widget.window;
    if (window is! PlanningConversation) return;
    _act(() => window.openConversation(provider: widget.provider, project: widget.project, conversation: chat));
  }

  void _redraw() => setState(() {});

  final _walk = _QuestionWalk();

  Widget _questions(Analysis read, bool narrow) => _QuestionsTab(
    read: read,
    board: widget.board,
    walk: _walk,
    narrow: narrow,
    busy: _held,
    // A stopped analysis's agents have no task to discuss in; the planner refuses it then.
    canDiscuss: _console != null && read.state != AnalysisState.stopped,
    ended: read.over,
    refuse: (problem) => setState(() {
      _problem = problem;
      _reasons = const [];
    }),
    submit: (answers, sent) => _act(() async {
      final answered = await widget.source.answerQuestions(widget.project, widget.analysis, answers);
      if (!mounted) return;
      sent();
      final already = answered.answeredAlready.toSet();
      if (already.isEmpty) return;
      setState(
        () => _notice = [
          for (final question in read.questions)
            if (already.contains(question.key))
              'The question "${question.text}" was answered already on the console; its answer stands.',
        ].join('\n'),
      );
    }),
    discuss: _discussQuestion,
  );

  void _discussQuestion(AnalysisQuestion question) {
    final task = question.task;
    final console = _console;
    _act(() async {
      await widget.source.answerPoint(widget.project, widget.analysis, question.key, AnalysisAnswerKind.discuss);
      if (!mounted) return;
      if (task != null && console != null) {
        console.showConsole(provider: widget.provider, project: task.project, task: task.name, agent: question.agent);
      }
    });
  }

  @override
  Widget build(BuildContext context) =>
      ListenableBuilder(listenable: Listenable.merge([widget.starts]), builder: (context, _) => _page(context));

  Widget _page(BuildContext context) {
    final read = _shown;
    // What the page's own last step was refused with, else what the start made elsewhere failed with.
    final failed = _problem == null && read?.state == AnalysisState.made
        ? widget.starts?.failed(widget.analysis)
        : null;
    final problem = _problem ?? (failed == null ? null : _problemWords(failed));
    final reasons = failed == null ? _reasons : _reasonsOf(failed);
    if (read == null) {
      return Padding(
        padding: const EdgeInsets.all(24),
        child: Text(
          _failed == null ? 'Reading the analysis' : 'The analysis cannot be read: ${_words(_failed!)}',
          style: const TextStyle(color: AnalysisColors.muted),
        ),
      );
    }
    return LayoutBuilder(
      builder: (context, constraints) {
        final narrow = constraints.maxWidth < analysisNarrow;
        return DefaultTextStyle.merge(
          style: const TextStyle(color: AnalysisColors.text, fontSize: 14),
          child: Container(
            decoration: BoxDecoration(
              color: Colors.white,
              border: Border.all(color: AnalysisColors.line),
              borderRadius: BorderRadius.circular(12),
            ),
            padding: const EdgeInsets.all(20),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                _head(read, narrow),
                if (read.state == AnalysisState.stopped && _extending) ...[
                  const SizedBox(height: 12),
                  _extendForm(read),
                ],
                if (read.changes.isNotEmpty) ...[const SizedBox(height: 14), _changes(read)],
                if (problem != null) ...[
                  const SizedBox(height: 10),
                  Semantics(
                    container: true,
                    liveRegion: true,
                    child: Text(
                      problem,
                      key: const Key('analysis-problem'),
                      style: TextStyle(color: Colors.red.shade800),
                    ),
                  ),
                  if (reasons.isNotEmpty)
                    Padding(
                      key: const Key('analysis-problem-reasons'),
                      padding: const EdgeInsets.only(left: 16),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          for (final reason in reasons)
                            Padding(
                              padding: const EdgeInsets.only(top: 4),
                              child: Text(reason, style: TextStyle(color: Colors.red.shade800)),
                            ),
                        ],
                      ),
                    ),
                ],
                if (_saving(read)) ...[const SizedBox(height: 14), _Accepting(read.accepting)],
                if (read.state == AnalysisState.accepted) ...[
                  const SizedBox(height: 14),
                  _NotTakenOver(read, headOf: _pointHead),
                ],
                if (_notice case final notice?) ...[
                  const SizedBox(height: 10),
                  Text(
                    notice,
                    key: const Key('analysis-notice'),
                    style: const TextStyle(color: AnalysisColors.waits),
                  ),
                ],
                const SizedBox(height: 14),
                _tabs(read),
                switch (_tab) {
                  AnalysisTab.issues => _issues(read, narrow),
                  AnalysisTab.questions => _questions(read, narrow),
                  AnalysisTab.agents => _agents(read),
                  AnalysisTab.between => _betweens(read),
                },
              ],
            ),
          ),
        );
      },
    );
  }

  static String _words(Object error) => '$error';

  // The head.

  String _title(Analysis read) => switch (read.stories) {
    [_] when widget.plan != null => "Analysis of the plan's story",
    final stories when widget.plan != null => "Analysis of the plan's ${stories.length} stories",
    [final story] => 'Analysis of $story ${widget.board.storyTitle(story) ?? ''}'.trimRight(),
    final stories => 'Analysis of ${stories.length} stories',
  };

  int _issueCount(Analysis read) => {for (final story in read.stories) ...widget.board.issuesOf(story)}.length;

  String _sub(Analysis read) {
    final issues = _issueCount(read);
    if (widget.plan case final plan?) {
      final count = read.stories.length;
      return '${plan.title} · draft · $count stor${count == 1 ? 'y' : 'ies'} · $issues issue${issues == 1 ? '' : 's'} · '
          'the agents set its order; Release on the Plans page · chat ${read.chat}';
    }
    final stories = switch (read.stories) {
      [_] => '1 story',
      [final first, final second] => '$first and $second',
      final many => '${many.sublist(0, many.length - 1).join(', ')} and ${many.last}',
    };
    return '$stories · $issues issue${issues == 1 ? '' : 's'} · no plan, so no order and no Release · chat ${read.chat}';
  }

  /// Whether the planner says that nothing holds the acceptance of [read].
  static bool _acceptable(Analysis read) => read.standing == AnalysisStanding.ready;

  /// Accepts [read] with its points not decided yet, once the person said yes to those; the yes names them as they were
  /// shown, and the changes in the issues it writes over, so the planner refuses it for what came in meanwhile.
  Future<void> _accept(Analysis read) async {
    final undecided = read.undecided;
    if (!await _acceptAsked(context, read, undecided) || !mounted) return;
    await _act(() async {
      setState(() => _accepting = true);
      try {
        await widget.source.acceptAnalysis(
          widget.project,
          read.analysis,
          undecided: [for (final point in undecided) point.key],
          changed: [for (final change in read.changed) change.key],
        );
      } finally {
        _accepting = false;
      }
    });
  }

  /// Whether an issue the acceptance of [read] moves still stands where it was analyzed: the planner tries a move the
  /// tracker refused again, and leaves an issue whose plan the person rejected.
  bool _moving(Analysis read) {
    final left = {
      for (final point in read.points)
        if (point.kind == AnalysisPointKind.issue && point.standing == AnalysisPointStanding.rejected) point.issue,
    };
    return read.stories
        .expand(widget.board.issuesOf)
        .any((issue) => !left.contains(issue) && widget.board.inAnalysis(issue));
  }

  /// Whether an agent of the accepted [read] is not stopped yet; one that waits was never started.
  static bool _stopping(Analysis read) =>
      read.agents.any((agent) => !const {AnalysisAgentLive.ended, AnalysisAgentLive.waiting}.contains(agent.live));

  Widget _head(Analysis read, bool narrow) {
    final waits = analysisWaits(read);
    final undecided = read.undecided.length;
    // Made, the analysis shows its state only by Start analysis at the top right.
    final chip = switch (read.state) {
      AnalysisState.made => null,
      AnalysisState.running when _endedByThemselves(read).isNotEmpty => (
        'Stopped',
        AnalysisColors.amberSoft,
        AnalysisColors.waits,
      ),
      AnalysisState.running => ('Analysis running', AnalysisColors.tealSoft, AnalysisColors.tealDeep),
      AnalysisState.stopped => ('Stopped', AnalysisColors.amberSoft, AnalysisColors.waits),
      AnalysisState.accepted => ('Accepted', AnalysisColors.greenSoft, AnalysisColors.green),
      AnalysisState.ended => ('Ended', AnalysisColors.greySoft, AnalysisColors.grey),
      // A state this screen does not know is shown as the planner names it, and nothing is offered on it.
      final unknown => (planningUnknownWord(unknown), AnalysisColors.greySoft, AnalysisColors.grey),
    };
    final movesTo = read.movesTo;
    final to = movesTo == null ? '' : planningShown(movesTo, multiline: false);
    final (String? why, Color whyColor) = switch (read.state) {
      AnalysisState.made => (null, AnalysisColors.muted),
      // The steps below say how far the acceptance is.
      _ when _saving(read) => (null, AnalysisColors.muted),
      _ when read.over => (null, AnalysisColors.muted),
      AnalysisState.accepted => (
        'Accepted. The accepted points are written into the issues'
            '${movesTo == null
                ? ''
                : _moving(read)
                ? ', the issues go to $to'
                : ', the issues stand in $to'}'
            ', and the agents ${_stopping(read) ? 'are being stopped' : 'have ended'}.',
        AnalysisColors.green,
      ),
      _ when _acceptable(read) => (
        'Ready. Accepting writes the points into the issues'
            '${movesTo == null ? '' : ', moves the issues to $to'}'
            ' and stops the agents.'
            '${undecided == 0 ? '' : ' ${_many(undecided, 'point')} not decided yet ${undecided == 1 ? 'is' : 'are'} accepted with it.'}',
        AnalysisColors.green,
      ),
      _ when waits.isEmpty => (null, AnalysisColors.muted),
      _ => (
        'Accept analysis waits for ${waits.join(', ')}. Points not decided until then are accepted with it.',
        AnalysisColors.waits,
      ),
    };
    final title = Text(
      _title(read),
      style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w600, color: AnalysisColors.text),
    );
    final chipWidget = switch (chip) {
      (final label, final back, final fore) => _Chip(label, back: back, fore: fore, key: const Key('analysis-state')),
      null => null,
    };
    final lines = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Wrap(spacing: 10, runSpacing: 4, crossAxisAlignment: WrapCrossAlignment.center, children: [title, ?chipWidget]),
        const SizedBox(height: 6),
        Text(_sub(read), style: const TextStyle(fontSize: 13, color: AnalysisColors.muted)),
        if (why != null)
          Semantics(
            container: true,
            liveRegion: read.state == AnalysisState.accepted,
            child: Text(
              why,
              key: const Key('analysis-why'),
              style: TextStyle(fontSize: 13, color: whyColor),
            ),
          ),
        if (_stopLine(read) case final stopLine?) ...[
          const SizedBox(height: 6),
          Container(
            key: const Key('analysis-stopped'),
            width: double.infinity,
            decoration: BoxDecoration(color: AnalysisColors.amberSoft, borderRadius: BorderRadius.circular(8)),
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
            child: Text(stopLine, style: const TextStyle(fontSize: 13, color: AnalysisColors.amberText)),
          ),
        ],
        if (read.notAnalyzed.isNotEmpty) ...[const SizedBox(height: 6), _notAnalyzed(read)],
      ],
    );
    // An ended analysis takes nothing more: it offers no button but the way to its plan.
    final ended = read.over;
    final buttons = Wrap(
      spacing: 8,
      runSpacing: 8,
      children: [
        if (widget.plan case final plan?)
          _outlined(
            'View the whole plan',
            icon: Icons.view_timeline_outlined,
            key: const Key('analysis-whole-plan'),
            onPressed: plan.onViewWhole,
          ),
        if (read.state == AnalysisState.stopped)
          _outlined(
            'Extend',
            icon: Icons.schedule,
            key: const Key('analysis-extend'),
            onPressed: _held ? null : () => setState(() => _extending = true),
          ),
        if (read.state != AnalysisState.made && !ended)
          _outlined(
            'Analyze again',
            key: const Key('analysis-again'),
            onPressed: _held || read.state == AnalysisState.accepted ? null : () => _again(read),
          ),
        if (read.endable)
          _outlined('End analysis', key: const Key('analysis-end'), onPressed: _held ? null : () => _askEnd(read)),
        if (widget.window is PlanningConversation && !ended)
          _outlined(
            'Open chat',
            icon: Icons.forum_outlined,
            key: const Key('analysis-chat'),
            onPressed: () => _openChat(read.chat),
          ),
        if (_unstarted(read))
          _filled(
            'Start analysis',
            key: const Key('analysis-start'),
            onPressed: _held || widget.certifier == null ? null : () => _start(read),
          )
        else if (read.state != AnalysisState.made && !ended)
          _filled(
            'Accept analysis',
            key: const Key('analysis-accept'),
            onPressed: _held || !_acceptable(read) ? null : () => _accept(read),
          ),
      ],
    );
    // The line saying what Start analysis or Analyze again releases stands above the buttons.
    final (String, Key)? releaseLine = switch (read.state) {
      AnalysisState.made => _unstarted(read) ? ('Starting', const Key('analysis-release-line')) : null,
      AnalysisState.running || AnalysisState.stopped => ('Analyzing again', const Key('analysis-again-line')),
      _ => null,
    };
    final right = releaseLine != null
        ? Column(
            crossAxisAlignment: narrow ? CrossAxisAlignment.start : CrossAxisAlignment.end,
            children: [
              ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 360),
                child: Text(
                  analysisReleaseLine(releaseLine.$1, read.release, read.agents.length),
                  key: releaseLine.$2,
                  textAlign: narrow ? TextAlign.start : TextAlign.end,
                  style: const TextStyle(fontSize: 13, color: AnalysisColors.muted),
                ),
              ),
              const SizedBox(height: 8),
              buttons,
            ],
          )
        : buttons;
    if (narrow) {
      return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [lines, const SizedBox(height: 12), right]);
    }
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Expanded(child: lines),
        const SizedBox(width: 16),
        right,
      ],
    );
  }

  /// The open issues of the stories of [read] that nobody analyzes in it.
  Widget _notAnalyzed(Analysis read) {
    final issues = read.notAnalyzed;
    final of = 'of ${read.stories.length == 1 ? 'this story' : 'these stories'}';
    return Container(
      key: const Key('analysis-not-analyzed'),
      width: double.infinity,
      decoration: BoxDecoration(color: AnalysisColors.amberSoft, borderRadius: BorderRadius.circular(8)),
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
      child: DefaultTextStyle.merge(
        style: const TextStyle(fontSize: 13, color: AnalysisColors.amberText),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              issues.length == 1
                  ? '1 issue $of is not analyzed. No agent is given it, so it gets no plan and keeps its state.'
                  : '${issues.length} issues $of are not analyzed. '
                        'No agent is given them, so they get no plan and keep their state.',
              style: const TextStyle(fontWeight: FontWeight.w600),
            ),
            for (final issue in issues) Text('$issue  ${widget.board.issueTitle(issue) ?? ''}'.trimRight()),
          ],
        ),
      ),
    );
  }

  /// The agents of [read] whose tasks ended by themselves without a finished result, while no bound stopped it and it
  /// is not being started anew.
  static List<String> _endedByThemselves(Analysis read) => [
    if (read.state == AnalysisState.running && read.standing == AnalysisStanding.stopped)
      for (final agent in read.agents)
        if (agent.live == AnalysisAgentLive.ended) agent.name,
  ];

  /// Whether [read] was stopped for a usage that could not be read, not for one that reached the bound: the planner
  /// answers both as `USAGE`, and the usage it read last is then below the bound.
  static bool _usageUnread(Analysis read) => read.stoppedBy == AnalysisStoppedBy.usage && read.usage < read.bound;

  /// Why [read] stands as stopped and what the person can do, or null where it does not.
  String? _stopLine(Analysis read) {
    if (_endedByThemselves(read) case final gone when gone.isNotEmpty) {
      final names = gone.length == 1 ? gone.single : '${gone.sublist(0, gone.length - 1).join(', ')} and ${gone.last}';
      return 'The task${gone.length == 1 ? '' : 's'} of $names ended without a finished result. '
          'Analyze again starts every agent anew; your answers are kept.';
    }
    if (read.state != AnalysisState.stopped) return null;
    const kept = "every agent's task is stopped. Results, points and your answers are kept. Extend, or Analyze again.";
    if (_usageUnread(read)) {
      return 'Stopped because the tokens its agents used could not be read, as when the model refuses every request: '
          '$kept';
    }
    if (read.stoppedBy == AnalysisStoppedBy.usage) {
      final issues = _issueCount(read);
      final million = read.bound ~/ 1000000;
      final each = issues == 0 ? million : million ~/ issues;
      return 'Stopped at its usage bound ($million million tokens, $each million per issue): $kept';
    }
    final hours = switch (read.hours) {
      null => '',
      1 => ' (1 hour)',
      final hours => ' ($hours hours)',
    };
    final at = switch (read.stoppedBy) {
      null || AnalysisStoppedBy.time => 'end time',
      final unknown => planningUnknownWord(unknown),
    };
    return 'Stopped at its $at$hours: $kept';
  }

  Widget _extendForm(Analysis read) {
    final issues = _issueCount(read);
    final tokens = _tokensEntered;
    final ready = _hoursEntered != null && tokens != null;
    return Container(
      key: const Key('analysis-extend-form'),
      decoration: BoxDecoration(
        border: Border.all(color: AnalysisColors.line),
        borderRadius: BorderRadius.circular(8),
      ),
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            analysisReleaseLine('Extending', read.release, read.agents.length),
            key: const Key('analysis-extend-line'),
            style: const TextStyle(fontSize: 13, color: AnalysisColors.muted),
          ),
          const SizedBox(height: 8),
          Wrap(
            spacing: 10,
            runSpacing: 10,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              const Text('Extend from now:', style: TextStyle(fontWeight: FontWeight.w600)),
              _NumberField('Hours', _hours, key: const Key('analysis-extend-hours'), width: 72, changed: _redraw),
              _NumberField(
                'Million tokens per issue',
                _tokens,
                key: const Key('analysis-extend-tokens'),
                width: 84,
                changed: _redraw,
              ),
              Text(
                tokens == null ? '' : '= ${tokens * issues} million tokens for $issues issue${issues == 1 ? '' : 's'}',
                style: const TextStyle(fontSize: 13, color: AnalysisColors.muted),
              ),
              _textButton('Cancel', onPressed: () => setState(() => _extending = false)),
              _filled(
                'Extend and start the agents',
                key: const Key('analysis-extend-go'),
                onPressed: _held || !ready || widget.certifier == null ? null : () => _extend(read),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _changes(Analysis read) => Container(
    key: const Key('analysis-changes'),
    decoration: BoxDecoration(color: AnalysisColors.amberSoft, borderRadius: BorderRadius.circular(8)),
    padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
    child: DefaultTextStyle.merge(
      style: const TextStyle(color: AnalysisColors.amberText, fontSize: 13),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'Changes since the analysis started (revision ${_changedFrom(read)} -> ${read.revision}), by your answers:',
            style: const TextStyle(fontWeight: FontWeight.w600),
          ),
          const SizedBox(height: 4),
          for (final change in read.changes) Text(change.line),
        ],
      ),
    ),
  );

  /// The revision before the first change the person's answers made.
  static int _changedFrom(Analysis read) =>
      read.changes.map((change) => change.revision).reduce((first, next) => first < next ? first : next) - 1;

  // The tabs.

  Widget _tabs(Analysis read) {
    Widget count(int value, bool on) => Container(
      padding: const EdgeInsets.symmetric(horizontal: 6),
      constraints: const BoxConstraints(minWidth: 20, minHeight: 20),
      alignment: Alignment.center,
      decoration: BoxDecoration(
        color: on ? AnalysisColors.tealSoft : AnalysisColors.greySoft,
        borderRadius: BorderRadius.circular(10),
      ),
      child: Text('$value', style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600)),
    );

    Widget tab(AnalysisTab which, String label, Widget after) {
      final on = _tab == which;
      return InkWell(
        key: Key('analysis-tab-${which.name}'),
        onTap: () => setState(() => _tab = which),
        child: Container(
          constraints: const BoxConstraints(minHeight: 44),
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
          decoration: BoxDecoration(
            border: Border(bottom: BorderSide(color: on ? AnalysisColors.teal : Colors.transparent, width: 3)),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                label,
                style: TextStyle(
                  fontWeight: FontWeight.w600,
                  color: on ? AnalysisColors.tealDeep : AnalysisColors.heading,
                ),
              ),
              const SizedBox(width: 8),
              after,
            ],
          ),
        ),
      );
    }

    return Container(
      decoration: const BoxDecoration(
        border: Border(bottom: BorderSide(color: AnalysisColors.line)),
      ),
      child: Wrap(
        children: [
          tab(AnalysisTab.issues, 'To decide', count(read.toDecide, _tab == AnalysisTab.issues)),
          tab(AnalysisTab.questions, 'Questions for you', count(read.questionsOpen, _tab == AnalysisTab.questions)),
          tab(AnalysisTab.agents, 'Agents', _AgentCounts(read)),
          tab(AnalysisTab.between, 'Questions between agents', count(read.between.length, _tab == AnalysisTab.between)),
        ],
      ),
    );
  }

  // Issues.

  /// The groups of points: each issue of the stories that has points, in the board's order, then the points that name
  /// several issues or none.
  List<(String, List<AnalysisPoint>)> _groups(Analysis read) {
    final order = [for (final story in read.stories) ...widget.board.issuesOf(story)];
    final byIssue = <String, List<AnalysisPoint>>{};
    final across = <AnalysisPoint>[];
    for (final point in read.points) {
      final named = point.named;
      if (named.length == 1) {
        byIssue.putIfAbsent(named.single, () => []).add(point);
      } else {
        across.add(point);
      }
    }
    final known = {...order};
    return [
      for (final issue in order)
        if (byIssue[issue] case final points?) (issue, points),
      for (final entry in byIssue.entries)
        if (!known.contains(entry.key)) (entry.key, entry.value),
      if (across.isNotEmpty) (analysisAcross, across),
    ];
  }

  String? _storyOf(Analysis read, String issue) {
    // A plan's analysis notes no story on its rows: the plan, not its stories, is what it analyzes.
    if (read.stories.length < 2 || widget.plan != null) return null;
    for (final story in read.stories) {
      if (widget.board.issuesOf(story).contains(issue)) return story;
    }
    return null;
  }

  Widget _issues(Analysis read, bool narrow) {
    final groups = _groups(read);
    final names = [for (final (name, _) in groups) name];
    final allOpen = names.isNotEmpty && names.every(_open.contains);
    final decide = read.toDecide;
    final answering = read.state == AnalysisState.running || read.state == AnalysisState.stopped;
    final controls = Wrap(
      spacing: 6,
      runSpacing: 6,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        _textButton(
          allOpen ? 'Collapse all' : 'Expand all',
          key: const Key('analysis-expand-all'),
          onPressed: () => setState(() => allOpen ? _open.removeAll(names) : _open.addAll(names)),
        ),
        Text('$decide to decide', style: const TextStyle(fontSize: 13, color: AnalysisColors.muted)),
        if (!read.over)
          _outlined(
            'Accept all',
            icon: Icons.done_all,
            key: const Key('analysis-accept-all'),
            onPressed: _held || decide == 0 || !answering
                ? null
                : () => _act(() async => widget.source.acceptAll(widget.project, read.analysis)),
          ),
      ],
    );
    const heading = Text(
      'WHAT YOU DECIDE',
      style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, letterSpacing: 0.7, color: AnalysisColors.heading),
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const SizedBox(height: 16),
        if (narrow)
          Column(crossAxisAlignment: CrossAxisAlignment.start, children: [heading, const SizedBox(height: 8), controls])
        else
          Row(children: [heading, const Spacer(), controls]),
        const SizedBox(height: 10),
        if (groups.isEmpty)
          const Padding(
            padding: EdgeInsets.symmetric(vertical: 12),
            child: Text('No points yet.', style: TextStyle(color: AnalysisColors.muted)),
          ),
        for (final (name, points) in groups) _group(read, name, points, narrow, answering),
      ],
    );
  }

  Widget _group(Analysis read, String name, List<AnalysisPoint> points, bool narrow, bool answering) {
    final open = _open.contains(name);
    final decide = points.where(read.undecidedYet).length;
    final blocking = points.where(read.blocking).length;
    final summary = Text.rich(
      key: Key('analysis-group-summary $name'),
      TextSpan(
        style: const TextStyle(fontSize: 13, color: AnalysisColors.muted),
        children: [
          TextSpan(
            text:
                '${points.length} point${points.length == 1 ? '' : 's'} · '
                '${decide == 0 ? 'all decided' : '$decide to decide'}',
          ),
          if (blocking > 0)
            TextSpan(
              text: ' · $blocking blocking',
              style: const TextStyle(color: AnalysisColors.blocking, fontWeight: FontWeight.w600),
            ),
        ],
      ),
    );
    final across = name == analysisAcross;
    final story = across ? null : _storyOf(read, name);
    final title = Text.rich(
      TextSpan(
        children: [
          TextSpan(
            text: name,
            style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 15),
          ),
          if (!across) TextSpan(text: '  ${widget.board.issueTitle(name) ?? ''}', style: const TextStyle(fontSize: 15)),
          if (story != null)
            TextSpan(
              text: '   story ${widget.board.storyName(story)}',
              style: const TextStyle(fontSize: 13, color: AnalysisColors.muted),
            ),
        ],
      ),
    );
    return Container(
      decoration: const BoxDecoration(
        border: Border(top: BorderSide(color: AnalysisColors.line)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          InkWell(
            key: Key('analysis-group $name'),
            onTap: () => setState(() => open ? _open.remove(name) : _open.add(name)),
            child: Padding(
              padding: const EdgeInsets.symmetric(vertical: 10),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Icon(open ? Icons.expand_more : Icons.chevron_right, size: 20, color: AnalysisColors.heading),
                  const SizedBox(width: 6),
                  Expanded(
                    // Narrow, an issue's summary goes under its id and title; the shorter across line keeps it beside.
                    child: narrow && !across
                        ? Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [title, const SizedBox(height: 2), summary],
                          )
                        : narrow
                        ? Wrap(spacing: 12, crossAxisAlignment: WrapCrossAlignment.center, children: [title, summary])
                        : Row(
                            children: [
                              Expanded(child: title),
                              const SizedBox(width: 12),
                              summary,
                            ],
                          ),
                  ),
                ],
              ),
            ),
          ),
          if (open)
            Padding(
              padding: EdgeInsets.only(left: narrow ? 20 : 26, bottom: 10),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [for (final point in points) _point(read, point, narrow, answering)],
              ),
            ),
        ],
      ),
    );
  }

  (String, Color, Color) _pointChip(AnalysisPoint point) => switch (point.kind) {
    AnalysisPointKind.issue => ('ANALYSIS', AnalysisColors.violetSoft, AnalysisColors.violet),
    AnalysisPointKind.proposal => ('PROPOSAL', AnalysisColors.violetSoft, AnalysisColors.violet),
    AnalysisPointKind.finding => (point.findingKind ?? 'FINDING', AnalysisColors.greySoft, AnalysisColors.grey),
    final unknown => (planningUnknownWord(unknown), AnalysisColors.greySoft, AnalysisColors.grey),
  };

  String _pointHead(AnalysisPoint point) => switch (point.kind) {
    AnalysisPointKind.issue => [
      if (point.size != null) 'Size ${point.size}',
      if (point.estimate != null) '${point.estimate} min',
    ].join(' · '),
    AnalysisPointKind.finding => (point.issues ?? const []).join(', '),
    AnalysisPointKind.proposal => switch (point.proposalKind) {
      AnalysisPointProposalKind.newIssue => ['new issue', ?point.repository, ?point.size].join(' · '),
      AnalysisPointProposalKind.size => 'size -> ${point.size ?? ''}',
      AnalysisPointProposalKind.estimate => 'estimate -> ${point.estimate ?? ''} min',
      AnalysisPointProposalKind.blockerAdded => 'waits on ${point.blocker ?? ''}',
      AnalysisPointProposalKind.blockerRemoved => 'no longer waits on ${point.blocker ?? ''}',
      _ => 'proposal',
    },
    _ => '',
  };

  String _pointText(AnalysisPoint point) => switch (point.kind) {
    AnalysisPointKind.issue when point.plan != null => 'Plan: ${point.plan}',
    AnalysisPointKind.issue => (point.toCheck ?? const []).isEmpty ? '' : 'Uncertain: ${point.toCheck!.join('; ')}',
    AnalysisPointKind.proposal => point.text ?? point.title ?? '',
    _ => point.text ?? '',
  };

  String _acceptedWords(AnalysisPoint point) => switch (point.kind) {
    AnalysisPointKind.proposal => 'Accepted: applied at revision ${point.revision ?? ''}',
    AnalysisPointKind.issue => 'Accepted: written into the issue when you accept the analysis',
    _ => 'Accepted',
  };

  Widget _point(Analysis read, AnalysisPoint point, bool narrow, bool answering) {
    final (label, back, fore) = _pointChip(point);
    final chip = _Chip(label, back: back, fore: fore);
    final head = Wrap(
      spacing: 8,
      runSpacing: 4,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        if (narrow) chip,
        if (_pointHead(point) case final head when head.isNotEmpty)
          Text(head, style: const TextStyle(fontWeight: FontWeight.w600)),
        Text('by ${point.agent}', style: const TextStyle(fontSize: 13, color: AnalysisColors.muted)),
        if ((point.blocks ?? false) && !read.settled(point))
          const _Chip('blocks', back: AnalysisColors.blockingSoft, fore: AnalysisColors.blocking),
      ],
    );
    // Nothing is left to decide on a finding its answers settled.
    final settled = read.settled(point);
    final rejecting = _rejecting == point.key && !settled && !(_shown?.over ?? false);
    final console = _console;
    final reject = _action(
      'Reject',
      Icons.close,
      key: Key('analysis-point-reject ${point.key}'),
      onPressed: _held
          ? null
          : () => setState(() {
              _rejecting = point.key;
              _reason.clear();
            }),
    );
    final body = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        head,
        const SizedBox(height: 2),
        if (_pointText(point) case final text when text.isNotEmpty) Text(text),
        if (read.undecidedYet(point) && point.answerable && answering && !rejecting) ...[
          const SizedBox(height: 4),
          Wrap(
            spacing: 4,
            children: [
              _action(
                'Accept',
                Icons.check,
                key: Key('analysis-point-accept ${point.key}'),
                onPressed: _held ? null : () => _answer(point, AnalysisAnswerKind.accept),
              ),
              reject,
              if (console != null &&
                  point.task != null &&
                  _shown?.state != AnalysisState.stopped &&
                  !(_shown?.over ?? false))
                _action(
                  'Discuss in console',
                  Icons.terminal,
                  key: Key('analysis-point-discuss ${point.key}'),
                  onPressed: _held ? null : () => _discuss(point),
                ),
            ],
          ),
        ],
        if (point.standing == AnalysisPointStanding.inDiscussion && !settled)
          const Text(
            'In discussion · decide when ready',
            style: TextStyle(color: AnalysisColors.violet, fontWeight: FontWeight.w500),
          ),
        if (point.standing == AnalysisPointStanding.accepted)
          Text(
            _acceptedWords(point),
            style: const TextStyle(color: AnalysisColors.green, fontWeight: FontWeight.w500),
          ),
        // The planner still takes the rejection of an issue's accepted analysis, so the rest can be accepted without it.
        if (point.standing == AnalysisPointStanding.accepted &&
            point.kind == AnalysisPointKind.issue &&
            answering &&
            !rejecting)
          reject,
        if (rejecting) ...[
          const SizedBox(height: 6),
          const Text('Why do you reject it?', style: TextStyle(fontWeight: FontWeight.w500)),
          const SizedBox(height: 6),
          TextField(
            key: Key('analysis-reject-reason ${point.key}'),
            controller: _reason,
            minLines: 3,
            maxLines: 6,
            style: const TextStyle(fontSize: 13),
            inputFormatters: const [_CodeUnitLimit(analysisReasonMost)],
            onChanged: (_) => _redraw(),
            decoration: const InputDecoration(
              hintText: 'Your reason, the agents read it',
              border: OutlineInputBorder(),
              isDense: true,
            ),
          ),
          const SizedBox(height: 8),
          Wrap(
            spacing: 8,
            children: [
              _filled(
                'Reject',
                key: Key('analysis-reject-confirm ${point.key}'),
                onPressed: _held || _reason.text.trim().isEmpty || _reason.text.trim().length > analysisReasonMost
                    ? null
                    : () => _answer(point, AnalysisAnswerKind.reject, reason: _reason.text.trim()),
              ),
              _textButton('Cancel', onPressed: () => setState(() => _rejecting = null)),
            ],
          ),
        ],
        if (point.standing == AnalysisPointStanding.rejected)
          Text(
            'Rejected: ${point.reason ?? ''}',
            style: const TextStyle(color: AnalysisColors.muted, fontWeight: FontWeight.w500),
          ),
        if (!point.toDecide &&
            point.standing != AnalysisPointStanding.accepted &&
            point.standing != AnalysisPointStanding.rejected)
          Text(
            planningUnknownWord(point.standing),
            style: const TextStyle(color: AnalysisColors.muted, fontWeight: FontWeight.w500),
          ),
      ],
    );
    return Padding(
      key: Key('analysis-point ${point.key}'),
      padding: const EdgeInsets.symmetric(vertical: 6),
      child: narrow
          ? body
          : Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                SizedBox(
                  width: 106,
                  child: Align(alignment: Alignment.topLeft, child: chip),
                ),
                Expanded(child: body),
              ],
            ),
    );
  }

  // Agents.

  Widget _agents(Analysis read) => Align(
    alignment: Alignment.topLeft,
    child: ConstrainedBox(
      constraints: const BoxConstraints(maxWidth: 760),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const SizedBox(height: 14),
          if (read.lanes.isNotEmpty) ...[
            const Text(
              'Per repository',
              style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: AnalysisColors.heading),
            ),
            for (final agent in read.lanes) _agent(read, agent),
            const SizedBox(height: 14),
          ],
          if (read.reviewers.isNotEmpty) ...[
            const Text(
              'Whole-set reviewers',
              style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: AnalysisColors.heading),
            ),
            for (final agent in read.reviewers) _agent(read, agent),
          ],
        ],
      ),
    ),
  );

  static const _refusedLine = 'its newest result was refused; it was told why:';

  /// An agent's state words, colors and line.
  (String, Color, Color, String) _agentState(Analysis read, AnalysisAgent agent) {
    final result = agent.resultRevision == 0 ? 'no result yet' : 'result to revision ${agent.resultRevision}';
    if (read.state == AnalysisState.stopped) {
      if (_usageUnread(read)) {
        return ('Stopped', AnalysisColors.greySoft, AnalysisColors.grey, '$result · stopped, its usage unread');
      }
      final bound = switch (read.stoppedBy) {
        AnalysisStoppedBy.usage => 'usage bound',
        null || AnalysisStoppedBy.time => 'end time',
        final unknown => planningUnknownWord(unknown),
      };
      return ('Stopped', AnalysisColors.greySoft, AnalysisColors.grey, '$result · stopped at the $bound');
    }
    if (agent.refused.isNotEmpty && agent.live != AnalysisAgentLive.ended) {
      return ('Result refused', AnalysisColors.amberSoft, AnalysisColors.waits, _refusedLine);
    }
    return switch (agent.live) {
      AnalysisAgentLive.waiting => (
        'Waiting',
        AnalysisColors.greySoft,
        AnalysisColors.grey,
        'starts with the analysis',
      ),
      AnalysisAgentLive.running => (
        'Running',
        AnalysisColors.tealSoft,
        AnalysisColors.tealDeep,
        'reads the stories and the repositories',
      ),
      AnalysisAgentLive.asking => (
        'Asking',
        AnalysisColors.violetSoft,
        AnalysisColors.violet,
        _waitsInConsole(read, agent) ? 'waits for you in its console' : 'waits for you',
      ),
      AnalysisAgentLive.resultGiven => (
        'Result given · running',
        AnalysisColors.greenSoft,
        AnalysisColors.green,
        'result to revision ${agent.resultRevision} · keeps running until you accept',
      ),
      AnalysisAgentLive.revising => (
        'Revising',
        AnalysisColors.amberSoft,
        AnalysisColors.waits,
        'result to revision ${agent.resultRevision} · reads revision ${read.revision}',
      ),
      AnalysisAgentLive.ended => (
        'Ended',
        AnalysisColors.greySoft,
        AnalysisColors.grey,
        read.state == AnalysisState.running ? '$result · its task ended without a finished result' : result,
      ),
      final unknown => (planningUnknownWord(unknown), AnalysisColors.greySoft, AnalysisColors.grey, result),
    };
  }

  Widget _agent(Analysis read, AnalysisAgent agent) {
    final open = _agentsOpen.contains(agent.name);
    final (state, back, fore, line) = _agentState(read, agent);
    final where = agent.wholeProject ? 'every repository, read only' : agent.repositories.join(', ');
    final console = _console;
    return Container(
      decoration: const BoxDecoration(
        border: Border(bottom: BorderSide(color: AnalysisColors.line)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          InkWell(
            key: Key('analysis-agent ${agent.name}'),
            onTap: () => setState(() => open ? _agentsOpen.remove(agent.name) : _agentsOpen.add(agent.name)),
            child: Padding(
              padding: const EdgeInsets.symmetric(vertical: 8),
              child: Row(
                children: [
                  Icon(open ? Icons.expand_more : Icons.chevron_right, size: 20, color: AnalysisColors.heading),
                  const SizedBox(width: 6),
                  Expanded(
                    child: Text(agent.name, style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 15)),
                  ),
                  _Chip(state, back: back, fore: fore),
                ],
              ),
            ),
          ),
          if (open)
            Padding(
              padding: const EdgeInsets.only(left: 26, bottom: 12),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text('$where · ${agent.model}', style: const TextStyle(fontSize: 13, color: AnalysisColors.muted)),
                  Text(line, style: const TextStyle(fontSize: 13, color: AnalysisColors.heading)),
                  if (agent.refused.isNotEmpty && line != _refusedLine)
                    Text(
                      agent.live == AnalysisAgentLive.ended ? 'its newest result was refused:' : _refusedLine,
                      style: const TextStyle(fontSize: 13, color: AnalysisColors.heading),
                    ),
                  for (final fault in agent.refused)
                    Text(
                      '• ${planningShown(fault, multiline: false)}',
                      style: const TextStyle(fontSize: 13, color: AnalysisColors.muted),
                    ),
                  // An agent without a task has not started, so nothing is to say of it. The page is light in every theme.
                  if (agent.task != null)
                    if (weakerProtectionWords(weaker: agent.weaker, runtime: agent.runtime, lacks: agent.lacks)
                        case final words?)
                      WeakerProtectionLine(
                        words,
                        key: Key('analysis-agent-weaker ${agent.name}'),
                        ink: weakerProtectionInk(Brightness.light),
                        style: const TextStyle(fontSize: 13, color: AnalysisColors.muted),
                      ),
                  if (console != null && agent.task != null && !read.over) ...[
                    const SizedBox(height: 6),
                    _action(
                      'Open task',
                      Icons.terminal,
                      key: Key('analysis-open-task ${agent.name}'),
                      onPressed: () => _openTask(agent),
                    ),
                  ],
                ],
              ),
            ),
        ],
      ),
    );
  }

  // Questions between agents.

  Widget _betweens(Analysis read) {
    if (read.between.isEmpty) {
      return const Padding(
        padding: EdgeInsets.symmetric(vertical: 14),
        child: Text('No open questions between agents.', style: TextStyle(color: AnalysisColors.muted)),
      );
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        for (final question in read.between)
          Container(
            decoration: const BoxDecoration(
              border: Border(bottom: BorderSide(color: AnalysisColors.line)),
            ),
            padding: const EdgeInsets.symmetric(vertical: 12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  '${question.from} asks ${question.to} · waiting',
                  style: const TextStyle(fontSize: 13, color: AnalysisColors.muted),
                ),
                Text(question.text),
                if (widget.window is PlanningConversation && !read.over) ...[
                  const SizedBox(height: 4),
                  _action(
                    'Open in chat',
                    Icons.forum_outlined,
                    key: Key('analysis-open-in-chat ${question.key}'),
                    onPressed: () => _openChat(read.chat),
                  ),
                ],
              ],
            ),
          ),
      ],
    );
  }
}

/// The counts after the tab Agents: per state an icon with its number, in the design's order, a state with no agent
/// left out; an agent that answers another counts under Running.
class _AgentCounts extends StatelessWidget {
  const _AgentCounts(this.read);

  final Analysis read;

  @override
  Widget build(BuildContext context) {
    int count(String live) => read.agents.where((agent) => agent.live == live).length;
    final states = [
      ('Result given', count(AnalysisAgentLive.resultGiven), Icons.check_circle_outline, AnalysisColors.green),
      ('Running', count(AnalysisAgentLive.running), null, AnalysisColors.tealDeep),
      ('Asking', count(AnalysisAgentLive.asking), Icons.help_outline, AnalysisColors.violet),
      ('Revising', count(AnalysisAgentLive.revising), Icons.sync, AnalysisColors.waits),
      ('Ended', count(AnalysisAgentLive.ended), Icons.stop_circle_outlined, AnalysisColors.grey),
    ];
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        for (final (name, number, icon, color) in states)
          if (number > 0)
            Semantics(
              label: '$number $name',
              excludeSemantics: true,
              child: Padding(
                padding: const EdgeInsets.only(right: 8),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    if (icon == null)
                      SizedBox(
                        width: 13,
                        height: 13,
                        child: CircularProgressIndicator(value: 0.75, strokeWidth: 2, color: color),
                      )
                    else
                      Icon(icon, size: 16, color: color),
                    const SizedBox(width: 3),
                    Text('$number', style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600)),
                  ],
                ),
              ),
            ),
      ],
    );
  }
}

class _Chip extends StatelessWidget {
  const _Chip(this.label, {required this.back, required this.fore, super.key});

  final String label;
  final Color back;
  final Color fore;

  @override
  Widget build(BuildContext context) => Container(
    padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 3),
    decoration: BoxDecoration(color: back, borderRadius: BorderRadius.circular(12)),
    child: Text(
      label,
      style: TextStyle(color: fore, fontSize: 12, fontWeight: FontWeight.w600),
    ),
  );
}

/// A button's label: bold and small, in the font the theme gives the button.
Widget _label(String label) => Text(label, style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 13));

Widget _outlined(String label, {IconData? icon, required VoidCallback? onPressed, Key? key}) {
  final style = OutlinedButton.styleFrom(
    foregroundColor: AnalysisColors.tealDeep,
    side: const BorderSide(color: AnalysisColors.violet),
    shape: const StadiumBorder(),
    padding: const EdgeInsets.symmetric(horizontal: 14),
    minimumSize: const Size(0, 36),
  );
  return icon == null
      ? OutlinedButton(key: key, style: style, onPressed: onPressed, child: _label(label))
      : OutlinedButton.icon(
          key: key,
          style: style,
          onPressed: onPressed,
          icon: Icon(icon, size: 18),
          label: _label(label),
        );
}

Widget _filled(String label, {required VoidCallback? onPressed, Key? key}) => FilledButton(
  key: key,
  style: FilledButton.styleFrom(
    backgroundColor: AnalysisColors.tealDeep,
    disabledBackgroundColor: const Color(0xFFE2E4E6),
    disabledForegroundColor: const Color(0xFF9AA2A8),
    padding: const EdgeInsets.symmetric(horizontal: 22),
    minimumSize: const Size(0, 36),
  ),
  onPressed: onPressed,
  child: _label(label),
);

Widget _textButton(String label, {required VoidCallback? onPressed, Key? key}) => TextButton(
  key: key,
  style: TextButton.styleFrom(foregroundColor: AnalysisColors.tealDeep),
  onPressed: onPressed,
  child: _label(label),
);

Widget _action(String label, IconData icon, {required VoidCallback? onPressed, Key? key}) => TextButton.icon(
  key: key,
  // As drawn: the row sits right under the text it answers, with no padded tap target around it.
  style: TextButton.styleFrom(
    foregroundColor: AnalysisColors.tealDeep,
    padding: const EdgeInsets.symmetric(horizontal: 4),
    minimumSize: const Size(0, 26),
    tapTargetSize: MaterialTapTargetSize.shrinkWrap,
  ),
  onPressed: onPressed,
  icon: Icon(icon, size: 16),
  label: _label(label),
);

class _NumberField extends StatelessWidget {
  const _NumberField(this.label, this.controller, {required this.width, required this.changed, super.key});

  final String label;
  final TextEditingController controller;
  final double width;
  final VoidCallback changed;

  @override
  Widget build(BuildContext context) => Row(
    mainAxisSize: MainAxisSize.min,
    children: [
      Text(label),
      const SizedBox(width: 6),
      SizedBox(
        width: width,
        child: TextField(
          controller: controller,
          keyboardType: TextInputType.number,
          inputFormatters: [FilteringTextInputFormatter.digitsOnly],
          onChanged: (_) => changed(),
          style: const TextStyle(fontSize: 13),
          decoration: const InputDecoration(
            isDense: true,
            contentPadding: EdgeInsets.symmetric(horizontal: 10, vertical: 9),
            border: OutlineInputBorder(),
          ),
        ),
      ),
    ],
  );
}

/// Keeps a field within [max] UTF-16 code units, as the contract counts them, never splitting a surrogate pair.
class _CodeUnitLimit extends TextInputFormatter {
  const _CodeUnitLimit(this.max);

  final int max;

  @override
  TextEditingValue formatEditUpdate(TextEditingValue oldValue, TextEditingValue newValue) {
    final text = newValue.text;
    if (text.length <= max) return newValue;
    var end = max;
    final last = text.codeUnitAt(end - 1);
    if (last >= 0xD800 && last <= 0xDBFF) end--;
    final kept = text.substring(0, end);
    return TextEditingValue(
      text: kept,
      selection: TextSelection.collapsed(offset: kept.length),
    );
  }
}

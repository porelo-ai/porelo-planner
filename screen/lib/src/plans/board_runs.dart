import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        AssistantStarted,
        Issue,
        IssueWork,
        Move,
        Moves,
        OpenAnalysis,
        PassOver,
        PlanWork,
        PlanWorkIssue,
        PlanningStartTask,
        PlanningStartTaskKind,
        RunAtWork,
        StartedTask,
        StartedTaskState,
        StartedTaskWaitsOn,
        Story,
        StoryWorkReply,
        TaskEnded,
        TaskRefusal,
        WorkRules;

import 'package:porelo_contracts_planner/planner.dart' as planner_answer show AssistantStart, State;

import '../board/board_models.dart';
import '../board/board_work.dart';
import '../board/planning_board.dart';
import '../shared/client.dart';
import '../shared/planning_limits.dart';
import '../shared/reading.dart';
import 'analysis_source.dart';
import 'analysis_starts.dart';
import 'assistant_start.dart';
import 'deputy_answer.dart';
import 'deputy_report.dart';
import 'plan_keys.dart';
import 'planner_source.dart';
import 'run_attention.dart';
import 'run_models.dart';
import 'story_work.dart';
import 'story_work_order.dart';
import 'task_runs.dart';
import 'work_models.dart';
import 'start_hooks.dart';
import 'ui/run_widgets.dart' show planningStartRefusalWords;
import 'work_rule.dart';

/// The runs beside a board.
extension RunsOfBoard on ProjectBoard {
  static final _runs = Expando<BoardRuns>('runs');

  /// What the planner's runs are for this board's stories and issues; the same for every reader of the board.
  BoardRuns get runs => _runs[this] ??= BoardRuns._(this);
}

/// The runs of a board's project: what its stories are at, whether one may be started or stopped, and the reservation
/// of a start. The runs come from the planner on their own and are joined to the board by the ids of its stories and
/// issues; what they are read with is the board's revision, so a start waits until both name one.
class BoardRuns extends ChangeNotifier implements BoardWork {
  BoardRuns._(this.board) {
    board.work = this;
    board.addListener(_boardChanged);
    analysisStarts.addListener(_changed);
    board.whenClosed(dispose);
    _bind();
  }

  /// The board whose stories and issues the runs work.
  final ProjectBoard board;

  /// The analyses a start on this board just made, until their agents are started.
  final analysisStarts = AnalysisStarts();

  bool _disposed = false;
  PlannerSource? _bound;
  String _boundProject = '';
  ValueListenable<WorkRead?>? _told;
  ValueListenable<WorkRulesRead?>? _ruled;
  BoardSnapshot? _snapshot;

  /// What a stop or a start answered for a story, shown until the planner tells the runs again.
  final Map<String, StoryWorkReply> _answered = {};

  /// Per story, why its order's start waits for something the person does in Porelo, until the story is at work or
  /// the person starts anew.
  final Map<String, String> startWaits = {};

  /// Whether the planner is being asked what an assistant lacks, or handed one to start.
  bool assistantPending = false;

  final _assistants = <String, AssistantStart>{};

  /// The start of the person's newest assistant in the project shown; each project keeps its own.
  AssistantStart get assistant => _assistants[project] ??= _newStart();

  /// Per project and story, the start of its pre-analysis, which goes on while another assistant is the newest.
  final _preAnalyses = <(String, String), _PreAnalysis>{};

  /// The start of the pre-analysis of [story], a story of the project shown; null where none is known.
  AssistantStart? preAnalysisOf(String story) => _preAnalyses[(project, story)]?.start;

  Iterable<AssistantStart> get _preAnalysisStarts => [
    for (final MapEntry(key: (name, _), :value) in _preAnalyses.entries)
      if (name == project) value.start,
  ];

  AssistantStart _newStart() => AssistantStart(project)..addListener(_assistantChanged);

  /// Has [start] be the newest one shown; the one before goes on where a story follows it.
  void _showNewest(AssistantStart start) {
    final before = _assistants[project];
    _assistants[project] = start;
    _release(before);
  }

  void _followPreAnalysis(String story, _PreAnalysis followed) {
    final before = _preAnalyses[(project, story)];
    _preAnalyses[(project, story)] = followed;
    _release(before?.start);
  }

  /// Ends [start] unless the line or a story still shows it.
  void _release(AssistantStart? start) {
    if (start == null || _assistants.containsValue(start)) return;
    if (!_preAnalyses.values.any((each) => identical(each.start, start))) start.dispose();
  }

  /// How long until the planner is asked again of a start its machine does not list.
  static const _assistantPeriod = Duration(seconds: 20);

  /// How long until it is asked what becomes of a start of which the machine lists a try that ended.
  static const _judgedPeriod = Duration(seconds: 1);

  Timer? _askAgain;

  /// Whether [_askAgain] asks for a try that ended.
  bool _askSoon = false;
  bool _asking = false;

  /// The planner and project whose assistant was looked for as the board opened.
  (PlannerSource, String)? _lookedFor;

  /// What the window does with this board's tasks: opens them.
  PlanningTaskChanges? taskChanges;

  /// Where the keys of this board's plans are certified; null where the window certifies none.
  PlanKeys? keys;

  /// What a start from a Needs you row of this board asks of the window; null until the window handed it.
  PlanningStartHooks? startHooks;

  /// How the window words a start Porelo refused; null where no window does.
  PlanningRefusedStarts? refusedStarts;

  /// What [refusal] of a start says to the person, never by its name: the window's words, with the refused agent's
  /// [agentLabel] where it is known. The planner's own refusal, and every one where no window words it, is said by the
  /// screen.
  String refusedStartWords(TaskRefusal refusal, {String? agentLabel}) {
    final said = refusal.name == 'NotStartedByPlanner'
        ? null
        : refusedStarts?.words(planner, project, refusal, agentLabel: agentLabel);
    return said == null ? planningStartRefusalWords(refusal) : planningShown(said);
  }

  /// The name of one of the project's plans by its id, or null where the plans read hold none; handed in by the plans
  /// that made this board.
  String? Function(String plan)? planNamed;

  /// Whether the window marked a row of Needs you seen, handed in by the boards that made this board.
  bool Function(PlanningAttention row)? rowSeen;

  PlannerSource _planner = NoPlanner();

  /// The planner that keeps the runs; a [NoPlanner] where none are kept, and then no work is started.
  PlannerSource get planner => _planner;

  set planner(PlannerSource planner) {
    if (_disposed || identical(planner, _planner) && _boundProject == project) return;
    _planner = planner;
    _bind();
  }

  @override
  void leave() => planner = NoPlanner();

  @override
  Future<List<RunAtWork>> over(List<Move> moves) async =>
      planner is NoPlanner ? const [] : await planner.movesOverWork(project, moves);

  @override
  Future<void> stopFor(List<RunAtWork> runs, Moves batch, void Function(String story) stopped) async {
    // The board may go to another project meanwhile; what the person confirmed is stopped where it was asked about.
    final (source, name) = (planner, project);
    for (final run in runs) {
      final local = PlanningRun.on(source, name, run.story);
      final answer = await source.stopStoryWork(
        name,
        run.story,
        run: run.run,
        tasks: run.tasks,
        offers: run.offers,
        move: batch,
      );
      local.observe(answer.work);
      stopped(run.story);
      if (_sameRuns(source, name)) applyWork(run.story, answer);
    }
  }

  @override
  String? storyResaving(String save) {
    for (final MapEntry(key: story, :value) in (read?.resavable ?? const <String, List<String>>{}).entries) {
      if ((_answered[story]?.resavable ?? value).contains(save)) return story;
    }
    return null;
  }

  @override
  Future<void> resave(String story, String save) async {
    final (source, name) = (planner, project);
    final answer = await source.resaveWork(name, story, save);
    if (!_sameRuns(source, name)) return;
    runOf(story).observe(answer.work);
    applyWork(story, answer);
  }

  @override
  void stopping(String story) => runOf(story).cancel();

  /// The project whose runs these are.
  String get project => board.project;

  /// The runs as the planner told them last, of this board or of the one before it; null before it told any.
  WorkRead? get read => identical(_bound, planner) && _boundProject == project ? _told?.value : null;

  /// Whether the runs are known, if perhaps as of the board before.
  bool get known => read != null && read!.unavailable == null;

  /// Why the planner cannot read its runs, in its words; null while it can.
  String? get unavailable => read?.unavailable;

  /// The project's work rules as the planner answered them last; null while they are not known.
  WorkRules? get rules => _rulesTold?.rules;

  /// The first working state whose rule takes what stands in [state]; null where none does or no rules are known.
  planner_answer.State? workingStateFrom(String state) => board.states
      .where((each) => each.startsWork && (rules?.of(each.name)?.from.contains(state) ?? false))
      .firstOrNull;

  /// What the planner's last answer of the work rules was, a failed read among them.
  WorkRulesRead? get _rulesTold => identical(_bound, planner) && _boundProject == project ? _ruled?.value : null;

  /// What the planner could not read beside the board, in words for the person, each by the key its line carries.
  Map<String, String> get problems => {
    if (unavailable case final why?)
      'planning-runs-unavailable': planningShown('The planner cannot read its runs: $why', multiline: false),
    if (_rulesTold?.unread case final why?)
      'planning-rules-unread': planningShown('The planner cannot read the work rules: $why', multiline: false),
    if (rules?.faults case final faults? when faults.isNotEmpty)
      'planning-rules-faults': planningShown(faults.join('\n')),
  };

  /// Whether the runs told are those of the board shown.
  bool get joined => known && board.snapshot != null && read!.revision == board.snapshot!.revision;

  /// What the runs know of [issue]; one they do not name has no work.
  IssueWork issueWork(String issue) => read?.of(issue) ?? noWorkOf(issue);

  void _bind() {
    // A connection made anew brings another source of the same machine; a start of another machine is none of it.
    final held = _assistants[project];
    if (held?.window != null && planner is! NoPlanner && startHooks?.starts?.call(planner, project) != held!.window) {
      _assistants.remove(project);
      _release(held);
    }
    if (planner is! NoPlanner) {
      final window = startHooks?.starts?.call(planner, project);
      for (final MapEntry(key: at, value: followed) in _preAnalyses.entries.toList()) {
        if (at.$1 != project || followed.start.window == null || followed.start.window == window) continue;
        _preAnalyses.remove(at);
        _release(followed.start);
      }
    }
    _told?.removeListener(_workTold);
    _ruled?.removeListener(_changed);
    _bound = planner;
    _boundProject = project;
    _told = planner.watchWork(project)..addListener(_workTold);
    _ruled = planner.watchRules(project)..addListener(_changed);
    _answered.clear();
    startWaits.clear();
    assistantPending = false;
    _observe();
  }

  void _boardChanged() {
    if (_disposed) return;
    if (!identical(_bound, planner) || _boundProject != project) _bind();
    unawaited(_lookForAssistant());
    if (identical(_snapshot, board.snapshot)) return;
    _snapshot = board.snapshot;
    for (final story in board.stories) {
      _acknowledgeStoryStart(story);
    }
    _hearPreAnalyses();
  }

  /// Takes what the board says of each story's pre-analysis, since the planner itself tells the newest start alone. Said
  /// [again] after a while, unchanged words count too: the start still waits although its key was certified.
  void _hearPreAnalyses({bool again = false}) {
    if (!board.live) return;
    for (final story in board.stories) {
      final (told, followed) = (story.preAnalysis, _preAnalyses[(project, story.id)]);
      // The planner has not answered yet, so what the board says may be of an earlier start.
      if (followed != null && followed.start.sending) continue;
      if (told == null) {
        // A refusal is kept, so that the next try can say it.
        if (followed == null || !followed.onBoard || followed.start.state == AssistantStartState.failed) continue;
        _preAnalyses.remove((project, story.id));
        _release(followed.start);
      } else if (followed != null && followed.start.key == told.key) {
        final repeated = again && followed.start.toldByPlanner && !identical(followed.start, _assistants[project]);
        if (repeated || !followed.heardAs(told)) followed.start.hear(told);
        followed
          ..heard = told
          ..onBoard = true;
      } else {
        final window = startHooks?.starts?.call(planner, project);
        final start = _newStart();
        _followPreAnalysis(
          story.id,
          _PreAnalysis(start)
            ..heard = told
            ..onBoard = true,
        );
        if (_assistants[project]?.key == told.key) _showNewest(start);
        start.take(told, window: window, story: story.id, certify: _certifyLater(told));
      }
    }
  }

  void _workTold() {
    if (_disposed) return;
    _answered.clear();
    _observe();
    for (final story in board.stories) {
      _acknowledgeStoryStart(story);
    }
    _changed();
    unawaited(_askOfAssistant());
  }

  void _assistantChanged() {
    _followAssistant();
    _changed();
  }

  /// Asks the planner again after a while, as long as only it can tell what becomes of an assistant followed.
  void _followAssistant() {
    final told = [
      for (final start in {?_assistants[project], ..._preAnalysisStarts})
        if (start.toldByPlanner) start,
    ];
    if (_disposed || told.isEmpty) {
      _askAgain?.cancel();
      _askAgain = null;
      return;
    }
    final limits = switch (planner) {
      PlanningLimited(:final limits) => limits,
      _ => PlanningLimits.ones,
    };
    final soon = told.any((start) => start.undecided);
    if (soon && !_askSoon) {
      _askAgain?.cancel();
      _askAgain = null;
    }
    if (_askAgain != null) return;
    _askSoon = soon;
    _askAgain = Timer(limits.pollingOf(soon ? _judgedPeriod : _assistantPeriod), () {
      _askAgain = null;
      _hearPreAnalyses(again: true);
      unawaited(_askOfAssistant().whenComplete(_followAssistant));
    });
  }

  Future<void> _askOfAssistant() async {
    final (source, name, start) = (planner, project, _assistants[project]);
    if (_disposed || _asking || start == null || !start.toldByPlanner) return;
    final key = start.key;
    _asking = true;
    try {
      final last = (await source.getAssistantStart(name)).last;
      if (!_sameRuns(source, name) || last == null || !identical(_assistants[name], start) || start.key != key) return;
      if (last.key == key) {
        start.hear(last);
        // A window that did not begin the start has no task to certify, so another assistant may begin.
        if (last.waitsForKey && start.state == AssistantStartState.none) _sayCannotCertify();
      } else {
        // A story's own start goes on without the line.
        start.story == null ? start.replaced() : _showNewest(_newStart());
        takeOverAssistant(last);
      }
    } catch (_) {
      // Nothing is known now, so what was known stands until it is asked again.
    } finally {
      _asking = false;
      _followAssistant();
    }
  }

  /// Looks once, as the board opens, for an assistant that is being started already.
  Future<void> _lookForAssistant() async {
    final (source, name) = (planner, project);
    if (_disposed || !board.live || source is NoPlanner || startHooks?.starts == null) return;
    if (_lookedFor == (source, name) || board.unavailableActions.containsKey('StartAssistant')) return;
    _lookedFor = (source, name);
    try {
      final last = (await source.getAssistantStart(name)).last;
      if (last != null && _sameRuns(source, name)) takeOverAssistant(last);
    } catch (_) {
      // The press on Start assistant reads it again and says what is wrong.
    }
  }

  /// Shows [last], the newest start of the project's assistant by the planner, if it is under way or waits,
  /// and answers whether it does. One that is over is not taken from a window that did not begin it, nor is one
  /// that waits for a key, since nobody tells whether that key ever comes.
  bool takeOverAssistant(StartedTask last) {
    final window = startHooks?.starts?.call(planner, project);
    final now = assistant.state;
    if (_disposed || window == null || now != AssistantStartState.none && now != AssistantStartState.failed) {
      return false;
    }
    if (_preAnalysisStarts.where((start) => start.key == last.key).firstOrNull case final own?) {
      if (own.state == AssistantStartState.none || own.state == AssistantStartState.failed) return false;
      _showNewest(own);
      _changed();
      return true;
    }
    if (last.state != StartedTaskState.starting && (last.waiting == null || last.waitsForKey)) return false;
    if (assistant.story != null) _showNewest(_newStart());
    assistant.take(last, window: window);
    return true;
  }

  /// Asks the planner for an assistant with what the person [typed] and [model], as [startAssistant] does, and shows
  /// the start from now on: also that the planner refused it, and why. It stays through a new connection to the same
  /// machine; a board that shows another project or machine by the time the planner answers shows nothing of it. With
  /// [story] it is the pre-analysis of that story, which is followed on when a later assistant takes the line.
  Future<void> beginAssistant(
    AssistantTyped typed, {
    String? model,
    AssistantStory? story,
    PlanningPress? press,
  }) async {
    final name = project;
    if (assistant.story case final other? when other != story?.id) _showNewest(_newStart());
    final sent = assistant;
    final followed = _PreAnalysis(sent);
    if (story != null) _followPreAnalysis(story.id, followed);
    final window = startHooks?.starts?.call(planner, name);
    bool shown() =>
        !_disposed &&
        project == name &&
        (identical(_assistants[name], sent) || identical(_preAnalyses[(name, story?.id)], followed));
    sent.send(typed, window: window, story: story?.id);
    try {
      final asked = await _askForAssistant(
        typed.words,
        agent: typed.agent,
        model: model,
        story: story,
        press: press,
        answered: (start, certify) {
          if (!shown()) return;
          followed.heard = start;
          sent.take(start, window: window, typed: typed, story: story?.id, certify: certify);
        },
      );
      if (asked == null || !shown()) sent.forget();
    } catch (error) {
      if (shown()) return sent.refuse(planningFailureWords(error));
      sent.forget();
      if (!_disposed) board.reportActionProblem(error);
    }
  }

  void _observe() {
    for (final MapEntry(:key, :value) in (read?.stories ?? const <String, PlanWork>{}).entries) {
      runOf(key).observe(value);
    }
  }

  void _changed() {
    if (_disposed) return;
    notifyListeners();
    board.placesChanged();
  }

  @override
  void dispose() {
    _disposed = true;
    _told?.removeListener(_workTold);
    _ruled?.removeListener(_changed);
    _askAgain?.cancel();
    analysisStarts.dispose();
    for (final start in {..._assistants.values, for (final each in _preAnalyses.values) each.start}) {
      start.dispose();
    }
    super.dispose();
  }

  static final _storyStarts = Expando<Map<(String, String), _StoryStart>>();

  /// Whether the board still shows [name] of the runs' source [source], which an answer asked of it was for.
  bool _sameRuns(PlannerSource source, String name) => !_disposed && identical(planner, source) && project == name;

  Map<(String, String), _StoryStart> _startsOn(PlannerSource source) => _storyStarts[source] ??= {};

  /// Prevents separate forms from requesting concurrent orders for the same story.
  Object? beginStoryStart(Story story, {PassOver? passOver}) {
    if (startUnavailable(story, passOver: passOver) != null) return null;
    final token = _StoryStart();
    startWaits.remove(story.id);
    _startsOn(planner)[(project, story.id)] = token;
    _changed();
    return token;
  }

  /// Whether a start of [story] this window handed to Porelo is not reported by the planner yet.
  @override
  bool startPending(String story) => _startsOn(planner).containsKey((project, story));

  /// An old completion must not release a newer form's reservation.
  void endStoryStart(PlannerSource source, String project, String story, Object token, {required bool accepted}) {
    final key = (project, story);
    final starts = _startsOn(source);
    final start = starts[key];
    if (start == null || !identical(start, token)) return;
    start.pending = false;
    if (!accepted || start.confirmed) starts.remove(key);
    _changed();
  }

  /// Whether the window marked seen every row of [story] that needs a person, its run's end among them, so its card
  /// no longer says so.
  bool attentionSeen(Story story) {
    final seen = rowSeen;
    if (seen == null) return false;
    final rows = storyAttention(story);
    return rows.isNotEmpty && rows.every(seen);
  }

  /// All forms share the same origin and stop epoch.
  PlanningRun runOf(String story) {
    final run = PlanningRun.on(planner, project, story);
    if (keys != null) run.keys = keys;
    return run;
  }

  void _acknowledgeStoryStart(Story story) {
    final key = (project, story.id);
    final starts = _startsOn(planner);
    final start = starts[key];
    if (workOf(story)?.atWork == true) startWaits.remove(story.id);
    if (start == null) return;
    // After the order ended, the planner refuses another while a recorded run is active.
    if (!start.pending) {
      starts.remove(key);
    } else if (workOf(story)?.atWork == true) {
      start.confirmed = true;
    }
  }

  /// The work a stop or a start just answered, otherwise the run the planner told last.
  PlanWork? workOf(Story story) => switch (_answered[story.id]) {
    final answered? => answered.work,
    null => read?.stories[story.id],
  };

  /// The end of [story]'s run that needs a person, but for a task whose issue the plan's deputy moved back, while that
  /// answer stands. Task outcomes are authoritative only after a complete work read.
  TaskEnded? endedOf(Story story) =>
      workOf(story)?.endedBeside({for (final row in storyAnswered(story)) ?row.answer?.task});

  /// Whether an ended outcome is current enough to resolve a retained attention row.
  bool endedCurrent(Story story) => joined || _answered.containsKey(story.id);

  /// Why a story cannot start, preserving unknown work as unknown; a row's [passOver] lets its own reason through.
  String? startUnavailable(
    Story story, {
    Object? ownStart,
    List<PlanningTaskStarted> ownTasks = const [],
    PassOver? passOver,
  }) => startHold(story, ownStart: ownStart, ownTasks: ownTasks, passOver: passOver)?.words;

  /// Why a story cannot start, with the run's attention when that is what holds it.
  PlanningStartHold? startHold(
    Story story, {
    Object? ownStart,
    List<PlanningTaskStarted> ownTasks = const [],
    PassOver? passOver,
  }) {
    return switch (_startUnavailable(story, ownStart: ownStart, ownTasks: ownTasks, passOver: passOver)) {
      final PlanningRunAttention attention => PlanningStartHold(attention.words, attention: attention),
      final String words => PlanningStartHold(words),
      _ => null,
    };
  }

  /// What in the story's run needs a person: its end and each issue with its reason, or null when nothing does.
  PlanningRunAttention? runAttention(Story story) {
    final work = workOf(story);
    final reported = <String, PlanWorkIssue>{for (final issue in work?.issues ?? <PlanWorkIssue>[]) issue.issue: issue};
    final issues = [for (final id in _raised(story, work)) _issueAttention(story, id, reported[id], issueWork(id))];
    final analysis = _analysisOf(story, work);
    if (work?.ended == null && issues.isEmpty && analysis == null) return null;
    return PlanningRunAttention(
      ended: work?.ended != null,
      issues: issues,
      analysis: analysis == null ? null : (id: analysis.analysis, standing: analysis.standing),
    );
  }

  /// The open analysis the run of [story] waits for, or null for none.
  OpenAnalysis? analysisOf(Story story) => _analysisOf(story, workOf(story));

  /// The open analysis [work], the run of [story], waits for: such a run has no task and no offer, and asks for
  /// nothing itself. Null for a run that works, was stopped or needs the person, and where the planner told none.
  OpenAnalysis? _analysisOf(Story story, PlanWork? work) {
    final source = planner;
    if (work == null || work.ended != null || work.tasks.isNotEmpty || work.starts.isNotEmpty) return null;
    if (source is! AnalysesOffered || _raised(story, work).isNotEmpty) return null;
    return (source as AnalysesOffered).analyses.open.ofRun(project, story.id);
  }

  /// The deputy's report [issue] of [story] asks the person for, or null where it asks for none.
  DeputyReport? deputyReport(Story story, String issue) {
    final work = workOf(story);
    final reason = work?.issues.where((each) => each.issue == issue).firstOrNull?.reason;
    final told = issueWork(issue).reported;
    if (told == null || reason != planningReported) return null;
    return DeputyReport(
      told,
      plan: planNamed?.call(told.plan),
      atWork: work!.tasks.any((task) => task.atWork && task.issues.contains(issue)),
    );
  }

  PlanningIssueAttention _issueAttention(Story story, String id, PlanWorkIssue? work, IssueWork issue) =>
      PlanningIssueAttention(
        id,
        reason: work?.reason ?? '',
        // The report asks in place of the stopped reading, and a Start may pass over it.
        readingStopped: work?.reason != planningReported && (work?.readingStopped == true || issue.readingStopped),
        needsYou: work?.needsYou == true || issue.needsYou,
        report: deputyReport(story, id),
      );

  /// Whether [passOver] names the run shown and exactly the reason that holds the start: its issue's, with no other
  /// issue raised for another reason and no task at work; the versions the start sends bind it to the issue shown.
  bool _passes(Story story, PlanningRunAttention attention, PassOver? passOver) {
    final work = workOf(story);
    if (passOver == null ||
        work == null ||
        work.atWork == true ||
        work.run != passOver.run ||
        !passOverReasons.contains(passOver.reason)) {
      return false;
    }
    return attention.issues.any((issue) => issue.issue == passOver.issue && issue.reason == passOver.reason) &&
        attention.issues.every((issue) => issue.reason == passOver.reason && !issue.readingStopped);
  }

  /// Why a run cannot be stopped now, or null when it can: one at work, ended with reasons, halted or waiting for the
  /// story's analysis can.
  String? stopUnavailable(Story story) {
    if (board.unavailableActions['StopStoryWork'] case final reason?) return reason;
    // Unlike a move, kept on a live watch: a stop ends the tasks of the run shown, which a board whose watch opens
    // anew may show at work after it ended or another started.
    if (_disposed || !board.live) return 'the planning board is not live';
    if (board.actionBusy) return board.waitingWords;
    final work = workOf(story);
    if (work == null) return 'no run was reported';
    final open =
        work.atWork == true ||
        work.issues.any((issue) => planReasonNeedsAttention(issue.reason) && issue.reason != 'STOPPED') ||
        _analysisOf(story, work) != null;
    if (!open) return 'no running or raised work was reported';
    return null;
  }

  /// A reason in words, or the run's attention when that is what holds the start.
  Object? _startUnavailable(
    Story story, {
    Object? ownStart,
    List<PlanningTaskStarted> ownTasks = const [],
    PassOver? passOver,
  }) {
    final reported = board.stories.where((each) => each.id == story.id).firstOrNull;
    if (reported == null) return 'the story is no longer reported';
    story = reported;
    if (board.inPreAnalysis(story)) return 'the story is in pre-analysis';
    if (_startsOn(planner).containsKey((project, story.id)) &&
        !identical(_startsOn(planner)[(project, story.id)], ownStart)) {
      return 'a story start is awaiting confirmation';
    }
    if (board.unavailableActions['StartStoryWork'] ?? board.unavailableActions['ProposeStoryWork'] case final reason?) {
      return reason;
    }
    if (planner is NoPlanner) return 'this project has no planner that keeps runs';
    if (_disposed || !board.live || board.snapshot?.complete != true) {
      return 'the planning board is not live and complete';
    }
    if (board.snapshot!.revision.isEmpty) return 'the planning revision was not reported';
    if (rules == null) return 'the work rules are not known yet';
    if (ProjectBoard.heldBy(story.warnings) case final words?) return words;
    final kind = board.state(story.state)?.kind;
    if (!{'WAITING', 'WORKING', 'REVIEW', 'CLOSED'}.contains(kind)) {
      return 'the story state does not permit starting work';
    }
    if (unavailable case final why?) return 'the planner cannot read its runs: $why';
    if (!endedCurrent(story)) return 'work status not reported';
    final work = workOf(story);
    if (runAttention(story) case final attention? when !_passes(story, attention, passOver)) return attention;
    if (work == null && (kind != 'WORKING' || board.workedByHand(story))) return null;
    return switch (work?.atWork) {
      false => null,
      true =>
        ownStart != null &&
                work!.tasks.any((task) => task.atWork == true) &&
                work.tasks
                    .where((task) => task.atWork == true)
                    .every((task) => ownTasks.any((own) => own.task == task.task && own.container == task.containerId))
            ? null
            : 'work is already running',
      null => 'work status not reported',
    };
  }

  /// Says on the board what the starts of [story]'s order wait for in Porelo; a wait
  /// for the person's key is not said, for the window presses that.
  void noteStartWaits(String story, Iterable<StartedTask> starts) {
    if (_disposed) return;
    final waits = {for (final start in starts) ?start.waiting};
    final words = [
      if (waits.contains(StartedTaskWaitsOn.vaultLocked)) 'the Porelo-Vault is locked. Unlock it in Porelo',
      if (waits.contains(StartedTaskWaitsOn.startsHeld))
        'Porelo holds the starts on this machine. Lift the hold in Porelo',
      if (waits.contains(StartedTaskWaitsOn.conversationUnreachable))
        'the plan\'s chat cannot be reached. The planner tries again by itself',
      if (waits.contains(StartedTaskWaitsOn.memoryShort))
        'too little of your memory on the host is free. The planner tries again by itself',
      for (final agent in {for (final start in starts) ?start.signInAgent})
        '${planningShown(agent, multiline: false)} is not signed in on this machine. It starts by itself after the '
            'sign-in',
      for (final missing in {
        for (final start in starts)
          if (start.waiting == StartedTaskWaitsOn.functionNotOffered) start.missingFunctions,
      })
        'this machine\'s Porelo does not offer $missing. It starts by itself once they are offered',
    ];
    if (words.isEmpty) return;
    startWaits[story] = 'The start of ${planningShown(story, multiline: false)} waits: ${words.join('; ')}.';
    _changed();
  }

  /// Says why [story]'s start, which goes on after its form closed, was refused or failed.
  ///
  /// With [again], the board offers Certify again for a key the window refused, which runs it once more.
  void reportStartProblem(String story, Object error, {Future<void> Function()? again}) => board.reportActionProblem(
    error,
    said: 'Start work on ${planningShown(story, multiline: false)}: ${planningFailureWords(error)}',
    again: again,
  );

  /// Reads the lines the project's file still lacks for an assistant and the newest start of one; null where they could
  /// not be read, which the board then says, where one is asked for already, or where the board shows another project by
  /// now.
  Future<planner_answer.AssistantStart?> readAssistantStart() => _assistant(starts: false, (source, name) async {
    try {
      final lacks = await source.getAssistantStart(name);
      return _sameRuns(source, name) ? lacks : null;
    } catch (error) {
      if (_sameRuns(source, name)) _reportAssistant(error);
      return null;
    }
  });

  /// Hands [words] to the planner as the first words to an assistant, with [agent] and [model]; the planner starts it
  /// itself, and [press] does the window's part for a start the person pressed. Answers the planner's start, or null
  /// where one is asked for already; one Porelo refused carries its refusal. Throws what the planner refused.
  ///
  /// The task belongs to no story: no run is started or told of it.
  Future<StartedTask?> startAssistant(String words, {String? agent, String? model, PlanningPress? press}) =>
      _askForAssistant(words, agent: agent, model: model, press: press);

  /// Does what [startAssistant] says. [answered] takes the start as soon as the planner answered, before the window
  /// certifies its key, and what has the window certify a key the start turns out to need later, null where the window
  /// is asked for one now or cannot.
  Future<StartedTask?> _askForAssistant(
    String words, {
    String? agent,
    String? model,
    AssistantStory? story,
    PlanningPress? press,
    void Function(StartedTask start, Future<void> Function()? certify)? answered,
  }) => _assistant((source, name) async {
    final tracker = board.tracker;
    final assistant = await _untoldOnBoard(
      source,
      name,
      () => board.sendSave(
        source: tracker,
        name: name,
        method: 'startAssistant',
        content: [words, agent, model, ?story?.id, ?story?.seen],
        stands: () => _sameRuns(source, name) && identical(board.tracker, tracker),
        call: (key) => source.startAssistant(name, words, agent: agent, model: model, story: story, requestKey: key),
      ),
    );
    // Later, the board may have a new connection to the same machine; the start is dropped with any other one.
    Future<void> certify() => _pressAssistant(planner, name, assistant, press);
    final now = assistant.start.waitsForKey;
    // A story stays in pre-analysis without its key, so its start keeps the way to certify it.
    answered?.call(assistant.start, now && story == null || press == null ? null : certify);
    if (now) await _pressAssistant(source, name, assistant, press);
    return assistant.start;
  });

  /// Runs [send] and says on the board too that nobody can tell whether it was made, for a person who leaves the form.
  Future<T> _untoldOnBoard<T>(PlannerSource source, String name, Future<T> Function() send) async {
    try {
      return await send();
    } on PlanningRefusal catch (refusal) {
      if (refusal.name == 'SaveUntold' && _sameRuns(source, name)) board.reportActionProblem(refusal);
      rethrow;
    }
  }

  /// Has [press] certify the key [assistant]'s start waits for; one the window refused is said on the board, which
  /// offers it again. A board that moved to another project asks nothing more of the person.
  Future<void> _pressAssistant(
    PlannerSource source,
    String name,
    AssistantStarted assistant,
    PlanningPress? press,
  ) async {
    if (!_sameRuns(source, name)) return _sayNoKey(name);
    if (press == null) {
      _sayCannotCertify();
      return;
    }
    final key = assistant.start.key;
    // Another assistant may be the newest by now, so the start is found by its key.
    AssistantStart start() => _preAnalysisStarts.where((each) => each.key == key).firstOrNull ?? this.assistant;
    final asked = start();
    asked.certifying(key);
    try {
      await press(source, name, '', assistant.task);
      if (_sameRuns(source, name)) start().certified(key);
    } catch (error) {
      if (!_sameRuns(source, name)) return _sayNoKey(name);
      board.reportActionProblem(error, again: () => _pressAssistant(source, name, assistant, press));
    } finally {
      asked.certifyingEnded(key);
    }
  }

  /// What has the window certify the key of [start], a pre-analysis this window did not begin; null where it cannot.
  Future<void> Function()? _certifyLater(StartedTask start) {
    final press = startHooks?.press;
    if (press == null) return null;
    final name = project;
    // The key is drawn for the offer alone, over the whole project; what was asked of the agent is the planner's.
    final task = PlanningStartTask(
      offer: start.offer,
      issues: const [],
      kind: PlanningStartTaskKind.assistant,
      agent: '',
      model: '',
      mode: 'AGENT',
      prompt: '',
      screenGiven: false,
      allRepositories: true,
      rights: const [],
      readLanded: const [],
      projectServices: false,
    );
    return () => _pressAssistant(planner, name, AssistantStarted(task: task, start: start), press);
  }

  void _sayCannotCertify() =>
      board.sayActionProblem('The assistant waits: this window cannot certify the key it needs.');

  /// Says on the board, which shows another project or planner by now, that the assistant of [name] got no key.
  void _sayNoKey(String name) => board.sayActionProblem(
    'The assistant of ${planningShown(name, multiline: false)} was not started: its key was not certified before the '
    'board moved on. Start it again there.',
  );

  /// Runs [call] of the planner for an assistant, one at a time; null where one runs already. A call that
  /// [starts] nothing leaves the board's Certify again, and why it is offered, as they stand.
  Future<T?> _assistant<T>(Future<T?> Function(PlannerSource source, String name) call, {bool starts = true}) async {
    if (_disposed || assistantPending) return null;
    final source = planner;
    final name = project;
    assistantPending = true;
    if (starts || board.certifyAgain == null) board.beginAction();
    _changed();
    try {
      return await call(source, name);
    } finally {
      // A watch that failed or opened anew meanwhile leaves the board the assistant was asked on.
      if (_sameRuns(source, name)) {
        assistantPending = false;
        _changed();
      }
    }
  }

  void _reportAssistant(Object error) {
    board.reportActionProblem(error);
    if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
      board.unavailableActions['StartAssistant'] = planningFailureWords(error);
    }
  }

  /// Stops work without moving the story locally, naming [run], the run shown when the person asked to stop.
  Future<void> stopWork(
    String story, {
    required String? run,
    required String revision,
    required PlannerSource source,
    required String sourceProject,
  }) async {
    if (_disposed || board.actionBusy) return;
    if (!board.live ||
        !identical(planner, source) ||
        project != sourceProject ||
        board.snapshot?.complete != true ||
        ![...board.stories, ...alone].any((each) => each.id == story && stopUnavailable(each) == null)) {
      board.sayActionProblem('The board changed while Stop work was open. Open it again for the current run.');
      return;
    }
    final tasks = runOf(story)..cancel();
    board.beginStoryAction();
    try {
      final answer = await source.stopStoryWork(sourceProject, story, run: run);
      tasks.observe(answer.work);
      // The planner stops the run's tasks itself, and tells the run as it then stands on its own, with no new board.
      if (_sameRuns(source, sourceProject)) applyWork(story, answer);
    } catch (error) {
      if (_sameRuns(source, sourceProject)) {
        board.reportActionProblem(error);
        if (planningUnsupported(error) || planningRefused(error, 'NotYetBuilt')) {
          board.unavailableActions['StopStoryWork'] = planningFailureWords(error);
        }
      }
    } finally {
      if (_sameRuns(source, sourceProject)) board.endStoryAction();
    }
  }

  /// Applies a run reply immediately, until the planner tells the runs again.
  void applyWork(String story, StoryWorkReply status) {
    if (_disposed) return;
    _answered[story] = status;
    _changed();
  }

  /// Whether a run of this planner works [issue] now: at work on it, or a run of a story holding it or its parent
  /// with a task at work or not ended. Runs not known count as one, so no move goes beside a run the screen cannot
  /// see; the planner's refusal is the last word on offers the screen does not show.
  @override
  bool holds(Issue issue) {
    if (planner is NoPlanner) return false;
    return !known ||
        issueWork(issue.id).atWork ||
        board.stories.any(
          (story) =>
              _working(workOf(story)) &&
              story.issues.any((each) => each.id == issue.id || issue.parent != null && each.id == issue.parent),
        );
  }

  static bool _working(PlanWork? work) =>
      work != null && (work.atWork != false || work.tasks.any((task) => task.ended == null));

  /// Stories with reported active tasks; lost working records keep the count unknown.
  int? get workingCount {
    if (board.snapshot?.complete != true ||
        !board.live ||
        !known ||
        board.stories.any((story) => board.state(story.state)?.kind.isEmpty ?? true)) {
      return null;
    }
    for (final story in board.stories) {
      final work = workOf(story);
      if (work == null && (board.state(story.state)?.startsWork ?? false) && !board.workedByHand(story)) {
        return null;
      }
    }
    return board.stories.where((story) => workOf(story)?.tasks.any((task) => task.atWork == true) == true).length;
  }

  /// The rows of [story] that need a person: the run's end, then each issue.
  List<PlanningAttention> storyAttention(Story story) => [
    if (endedOf(story) case final ended?) PlanningAttention(board, story, ended: ended),
    for (final issue in attentionIssues(story))
      PlanningAttention(
        board,
        story,
        issue: issue,
        ended: issueEnd(story, issue.id),
        reason: workOf(story)?.issues.where((item) => item.issue == issue.id).firstOrNull?.reason ?? '',
        report: deputyReport(story, issue.id),
        answer: switch (_deputyAnswer(story, issue.id)) {
          final answer? when answer.left => answer,
          _ => null,
        },
      ),
  ];

  /// The issues of [story] its plan's deputy answered, which wait for nobody: rows that only tell of the answer, those
  /// the person marked seen too.
  List<PlanningAttention> storyAnswered(Story story) {
    final work = workOf(story);
    final raised = _raised(story, work);
    return [
      for (final issue in story.issues)
        if (issueWork(issue.id) case final own when !own.needsYou && !own.readingStopped && !raised.contains(issue.id))
          if (_deputyAnswer(story, issue.id) case final answer? when !answer.left)
            PlanningAttention(
              board,
              story,
              issue: AttentionIssue(
                issue.id,
                issue: issue,
                work: own,
                run: work?.issues.where((each) => each.issue == issue.id).firstOrNull,
              ),
              answer: answer,
            ),
    ];
  }

  DeputyAnswer? _deputyAnswer(Story story, String issue) => switch (issueWork(issue).answered) {
    final told? => DeputyAnswer.of(told, issue: issue, work: workOf(story), planNamed: planNamed),
    null => null,
  };

  /// Every durable issue reason remains visible, including successful readers whose findings could not save.
  List<AttentionIssue> attentionIssues(Story story) {
    final work = workOf(story);
    return [
      for (final id in _raised(story, work))
        AttentionIssue(
          id,
          issue: story.issues.where((issue) => issue.id == id).firstOrNull,
          work: issueWork(id),
          run: work?.issues.where((issue) => issue.issue == id).firstOrNull,
        ),
    ];
  }

  Set<String> _raised(Story story, PlanWork? work) => {
    for (final issue in story.issues)
      if (issueWork(issue.id) case IssueWork(:final needsYou, :final readingStopped)
          when (needsYou || readingStopped) && !_planAsks(work, issue.id))
        issue.id,
    for (final issue in work?.issues ?? const <PlanWorkIssue>[])
      if ((planReasonNeedsAttention(issue.reason) || issue.needsYou == true || issue.readingStopped == true) &&
          !_planAsks(work, issue.issue))
        issue.issue,
  };

  /// Whether [issue] of [work] waits for a key of a running plan's stock: its plan asks the person once, for all of
  /// them, in a row of its own.
  bool _planAsks(PlanWork? work, String issue) {
    final run = work?.run;
    final reason = work?.issues.where((each) => each.issue == issue).firstOrNull?.reason;
    if (run == null || reason != 'NO_CERTIFIED_KEY' && reason != 'NOT_RELEASED') return false;
    return keys?.keysOf(planner, project, run)?.plan != null;
  }

  /// Pairs the issue with its latest raw task result, even when finished is true.
  TaskEnded? issueEnd(Story story, String issue) =>
      workOf(story)?.tasks.reversed
          .where((task) => task.issues.contains(issue) && task.ended != null)
          .firstOrNull
          ?.ended;

  /// Each issue in no story, standing where its rows ask for a story: its run stands under the issue's own id. One a
  /// story's run still asks for has its row there.
  List<Story> get alone {
    final asked = {
      for (final story in board.stories)
        for (final issue in attentionIssues(story)) issue.id,
    };
    return [
      for (final issue in board.noStory)
        if (!asked.contains(issue.id))
          Story(
            version: issue.version,
            id: issue.id,
            sortKey: issue.sortKey,
            shortName: issue.shortName,
            title: issue.title,
            state: issue.state,
            closedAt: null,
            priority: issue.priority ?? '',
            leastPriority: null,
            size: issue.size,
            labels: issue.labels,
            link: issue.link,
            issues: [issue],
            warnings: const [],
          ),
    ];
  }

  /// The rows of the board that need a person: those of its stories, then each issue in no story, whose row tells of its
  /// run's end too.
  List<PlanningAttention> get attention => [
    for (final story in board.stories) ...storyAttention(story),
    for (final issue in alone) ...storyAttention(issue).where((row) => row.issue != null),
  ];

  /// The rows of the board that tell of a deputy's answer, in stories and in none.
  List<PlanningAttention> get answered => [
    for (final story in board.stories) ...storyAnswered(story),
    for (final issue in alone) ...storyAnswered(issue),
  ];

  /// How many items of the board its Needs-you rows show: its stories' issues and those in no story.
  int get needing => [...board.stories, ...alone].fold<int>(0, (sum, story) => sum + attentionIssues(story).length);
}

class _StoryStart {
  bool pending = true;
  bool confirmed = false;
}

/// The start of a story's pre-analysis, with what the board said of it last.
class _PreAnalysis {
  _PreAnalysis(this.start);

  final AssistantStart start;
  StartedTask? heard;

  /// Whether the board named it, so that its absence there means it is over.
  bool onBoard = false;

  /// Whether [told] says what was heard already.
  bool heardAs(StartedTask told) => jsonEncode(heard) == jsonEncode(told);
}

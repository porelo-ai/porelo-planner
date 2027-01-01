import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue, PlanWorkIssue, Story;
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../board/board_models.dart';
import '../board/planning_board.dart';
import '../board/planning_detail.dart';
import '../board/ui/actions.dart';
import '../board/ui/board_marks.dart';
import '../board/ui/board_places.dart';
import '../board/ui/board_problems.dart';
import '../board/ui/planning_detail_widgets.dart';
import '../shared/hooks.dart';
import '../shared/reading.dart';
import '../shared/ui/style.dart';
import 'analysis_entry.dart';
import 'analysis_models.dart';
import 'analysis_source.dart';
import 'assistant_form.dart';
import 'assistant_start.dart';
import 'board_runs.dart';
import 'plan_held_line.dart';
import 'planner_source.dart';
import 'project_work.dart';
import 'run_attention.dart';
import 'run_models.dart';
import 'start_hooks.dart';
import 'story_work.dart';
import 'ui/assistant_start_line.dart';
import 'ui/assistant_wizard.dart';
import 'ui/plan_keys_notice.dart';
import 'ui/planning_start.dart';
import 'ui/run_widgets.dart';
import 'ui/story_work_attention.dart';
import '../shared/task_role.dart';

/// Fills the places of a board's pages with its runs: Start and Stop work, what a run is at, its keys and what in it
/// needs the person.
class RunPlaces implements BoardPlaces {
  /// Fills the places of [board], whose page stands under [host]; [machine] names the provider supplying it, and
  /// [work] is its project's running work, or null where none is read.
  RunPlaces(
    this.board, {
    required this.hooks,
    required this.host,
    required this.machine,
    required this.work,
    this.tasksClosed,
  });

  /// The board whose places are filled.
  final ProjectBoard board;

  /// What a start asks of the window; null where the page starts none.
  PlanningStartHooks? hooks;

  /// Why the page opens no task at all; null where the window is asked of each.
  final String? tasksClosed;

  /// What the window opens for the held line; null where no page of it stands.
  final PlanningHost? host;

  /// The provider supplying the board.
  final String machine;

  /// The running work of the board's project, or null where none is read.
  final ValueListenable<ProjectWorkState>? work;

  /// Finds the line of the assistant's start, to bring it into view.
  final _line = GlobalKey();

  BoardRuns get _runs => board.runs;

  /// Lets go of what follows the planner for these places.
  void dispose() {
    _analyses?.dispose();
    _analyses = null;
  }

  @override
  bool get starts => hooks != null;

  @override
  List<Widget> head(BuildContext context, BoardHead at) => switch (at) {
    BoardHead.asked => [
      for (final MapEntry(:key, :value) in _runs.startWaits.entries) Text(value, key: Key('planning-start-waits $key')),
      if (_runs.assistant.state != AssistantStartState.none) AssistantStartLine(_runs.assistant, key: _line),
    ],
    BoardHead.problems => [
      if (board.certifyAgain != null)
        Align(
          alignment: Alignment.centerLeft,
          child: TextButton(
            key: const Key('planning-certify-again'),
            onPressed: () => unawaited(board.retryCertify()),
            child: const Text('Certify again'),
          ),
        ),
      for (final MapEntry(:key, :value) in _runs.problems.entries) FailureLine(value, textKey: Key(key)),
    ],
    BoardHead.last => [
      if (host case final host?)
        PlanHeldLine(
          board: board,
          host: host,
          provider: machine,
          work: work,
          signIn: switch (hooks?.starts?.call(_runs.planner, board.project)) {
            final starts? => (agent) => unawaited(_signIn(starts, agent)),
            null => null,
          },
        ),
    ],
  };

  /// The start goes on by itself after the sign-in, so only a sign-in that could not be opened is said.
  Future<void> _signIn(MachineStarts starts, String agent) async {
    try {
      await starts.signIn(agent);
    } catch (error) {
      board.reportActionProblem(error);
    }
  }

  @override
  BoardAssistant? assistant(BuildContext context) {
    const id = 'planning-start-assistant';
    final start = _runs.assistant;
    return switch (start.state) {
      AssistantStartState.starting || AssistantStartState.waiting => BoardAssistant(
        id: id,
        label: start.state == AssistantStartState.waiting
            ? 'Assistant waits'
            : start.stopping
            ? 'Assistant is stopping'
            : 'Assistant is starting',
        look: StartLook.starting,
        detail: start.shortStep,
        run: _showLine,
      ),
      AssistantStartState.ready => BoardAssistant(
        id: id,
        label: 'Assistant',
        look: StartLook.ready,
        detail: 'Ready, open its terminal',
        run: () {
          start.openTerminal();
          // Where it did not open, the line says why.
          _showLine();
        },
      ),
      AssistantStartState.failed => BoardAssistant(
        id: id,
        label: 'Assistant did not start',
        look: StartLook.failed,
        detail: 'See why',
        unavailable: _assistantUnavailable,
        run: () => unawaited(_startAssistant(context)),
      ),
      AssistantStartState.none => BoardAssistant(
        id: id,
        label: 'Start Assistant',
        unavailable: _assistantUnavailable,
        run: () => unawaited(_startAssistant(context)),
      ),
    };
  }

  String? get _assistantUnavailable =>
      board.unavailableActions['StartAssistant'] ??
      (hooks?.wizards == null
          ? 'This window cannot show the steps of an assistant\'s start.'
          : _runs.assistantPending
          ? board.waitingWords
          : null);

  /// Scrolls to the line of the assistant's start only as far as it lies out of view.
  void _showLine() {
    for (final policy in [
      ScrollPositionAlignmentPolicy.keepVisibleAtEnd,
      ScrollPositionAlignmentPolicy.keepVisibleAtStart,
    ]) {
      if (_line.currentContext case final line?) unawaited(Scrollable.ensureVisible(line, alignmentPolicy: policy));
    }
  }

  /// Reads what the project's file lacks, then shows the wizard, which starts the assistant. After a failed start it
  /// opens with what was typed for that one, and with why it failed. With [story] it starts that story's pre-analysis,
  /// whatever other assistant is under way, and opens with the project's words for it.
  Future<void> _startAssistant(BuildContext context, {Story? story}) async {
    final hooks = this.hooks;
    final wizards = hooks?.wizards;
    if (hooks == null || wizards == null) return;
    // The button may be gone once the lines are read, as a board drawn anew replaces it; the page below it is not.
    final page = Navigator.of(context).context;
    final project = board.project;
    final read = await _runs.readAssistantStart();
    final under = context.mounted ? context : page;
    if (read == null || !under.mounted) return;
    if (read.last case final last? when story == null && _runs.takeOverAssistant(last)) {
      // The line stands on the next frame.
      WidgetsBinding.instance.addPostFrameCallback((_) => _showLine());
      return;
    }
    final AssistantMachine machine;
    try {
      machine = hooks.agents.assistantOn(_runs.planner, project);
    } catch (error) {
      board.reportActionProblem(error);
      return;
    }
    final last = story == null ? _runs.assistant : _runs.preAnalysisOf(story.id);
    final failed = last?.state == AssistantStartState.failed ? last : null;
    // A failed pre-analysis opened again from the board's button is tried again for the same story.
    final analyzed = story ?? board.stories.where((each) => each.id == failed?.story).firstOrNull;
    final form = AssistantForm(
      board,
      machine: machine,
      press: hooks.press,
      projectFileLines: read.projectFileLines,
      story: analyzed == null ? null : (id: analyzed.id, seen: {analyzed.id: analyzed.version}),
    );
    if (story != null) form.typeWords((read.preAnalysisWords ?? preAnalysisWords).replaceAll('{story}', story.id));
    if (failed?.typed case final typed?) {
      form
        ..typeWords(typed.words)
        ..typeModel(typed.model);
      if (typed.agent case final agent?) form.chooseAgent(agent);
    }
    try {
      await showAssistant(under, form, wizards: wizards, failure: failed?.failure);
    } finally {
      form.dispose();
    }
  }

  @override
  Future<void> startPreAnalysis(BuildContext context, Story story) async {
    if (_assistantUnavailable case final why?) return board.sayActionProblem(why);
    await _startAssistant(context, story: story);
  }

  /// Opens the terminal of the task that works out the first issues of the story [id], as the board names it now.
  void _openPreAnalysis(String id) {
    final story = board.stories.where((each) => each.id == id).firstOrNull;
    final container = story?.preAnalysis?.container;
    if (container == null) return;
    if (_taskUnavailable(container) case final why?) return board.sayActionProblem(why);
    try {
      _runs.taskChanges?.openTerminal(board, container);
    } catch (error) {
      board.reportActionProblem(error);
    }
  }

  /// The start of the pre-analysis [story] stands in, while it waits for something; null otherwise.
  AssistantStart? _waitingPreAnalysis(Story story) {
    final start = board.inPreAnalysis(story) ? _runs.preAnalysisOf(story.id) : null;
    return start?.state == AssistantStartState.waiting ? start : null;
  }

  /// Does what ends the wait of the story [id]'s pre-analysis, as it stands now.
  Future<void> _remedyPreAnalysis(String id) async {
    final start = _runs.preAnalysisOf(id);
    final remedy = start?.remedy;
    if (start == null || remedy == null) return;
    await remedy.run();
    // The line above the board says it of the newest start alone.
    if (start.problem case final problem? when !identical(start, _runs.assistant)) board.sayActionProblem(problem);
  }

  @override
  List<BoardLine> lines(Story story) {
    final stopped =
        !_runs.attentionSeen(story) && story.issues.any((issue) => _runs.issueWork(issue.id).readingStopped);
    final reading = story.issues.where((issue) => issue.state == 'Reading' || issue.state == 'Reworking');
    final words = _workWords(story);
    return [
      if (words != null && words.isNotEmpty) BoardLine([words], kind: BoardLineKind.note),
      if (reading.isNotEmpty || story.issues.any((issue) => _runs.issueWork(issue.id).readingStopped))
        BoardLine(
          [
            for (final work in reading.map((issue) => _runs.issueWork(issue.id)))
              'reading ${work.roundsDone ?? '?'} of ${work.roundsAllowed ?? '?'}',
            if (stopped) 'stopped in Reading - needs you',
          ],
          needsYou: stopped,
          key: 'planning-reading ${story.id}',
        ),
      if (_entry?.shownOf(story.id) case final open?)
        BoardLine(
          ['Analysis: ${analysisWords(open.standing).card}'],
          key: 'planning-analysis ${story.id}',
          open: () {
            final entry = _entry;
            if (entry?.shownOf(story.id) case final shown?) entry!.open(shown.analysis);
          },
        ),
      if (_waitingPreAnalysis(story) case final start?) ...[
        BoardLine([start.waitWords!], kind: BoardLineKind.note, key: 'planning-pre-analysis-waits ${story.id}'),
        if (start.remedy case final remedy?)
          BoardLine(
            [remedy.label],
            key: 'planning-pre-analysis-remedy ${story.id}',
            open: () => unawaited(_remedyPreAnalysis(story.id)),
          ),
      ] else if (board.inPreAnalysis(story) && story.preAnalysis?.container != null)
        BoardLine(
          const ['Open the terminal'],
          key: 'planning-pre-analysis-terminal ${story.id}',
          open: () => _openPreAnalysis(story.id),
        ),
      if (_raised(story))
        BoardLine(
          const ['needs you'],
          kind: BoardLineKind.warning,
          needsYou: true,
          key: 'planning-warning ${story.id}',
        ),
    ];
  }

  String? _workWords(Story story) {
    // The person's assistant works on it, which is no run to report.
    if (board.inPreAnalysis(story)) return null;
    // Said of every story left to finish, so no card reads as if nobody worked it while nobody can tell.
    if (!_runs.known && _runs.planner is! NoPlanner) {
      return board.state(story.state)?.kind == 'CLOSED' ? null : 'Its run is not known';
    }
    final work = _runs.workOf(story);
    final working = board.state(story.state)?.kind == 'WORKING';
    // The tasks that build the story's work; one that reads it is told by its reading.
    final mainTasks = work?.tasks.where((task) => task.role.pushesWork && task.atWork == true).length ?? 0;
    if (work == null) return working ? 'Work not reported' : null;
    if (work.atWork == false && work.issues.any((issue) => issue.reason == 'STOPPED')) return 'stopped';
    if (work.atWork == false) return working ? 'nobody at work' : null;
    return [
      if (work.coordinator?.isNotEmpty ?? false) planningLine(work.coordinator!),
      if (mainTasks > 0) '$mainTasks ${mainTasks == 1 ? 'task' : 'tasks'}',
      work.agent.isEmpty ? 'Agent not reported' : planningLine(work.agent),
      work.model.isEmpty ? 'Model not reported' : planningLine(work.model),
      if (work.mode.isNotEmpty)
        switch (work.mode) {
          'UNATTENDED' => 'unattended',
          'AGENT' => 'shell with you',
          _ => planningLine(work.mode),
        },
      if (work.since.isNotEmpty) 'since ${planningLine(planningLocalTime(work.since))}',
    ].join(' · ');
  }

  @override
  bool needsYou(Story story) =>
      !_runs.attentionSeen(story) &&
      (_raised(story) || story.issues.any((issue) => _runs.issueWork(issue.id).readingStopped));

  /// Whether an issue of the story was raised outside a stopped reading, such as by a task that failed.
  bool _raised(Story story) {
    if (_runs.attentionSeen(story)) return false;
    final stopped = {
      for (final issue in story.issues)
        if (_runs.issueWork(issue.id).readingStopped) issue.id,
    };
    return story.issues.any((issue) => _runs.issueWork(issue.id).needsYou && !stopped.contains(issue.id)) ||
        (_runs.workOf(story)?.issues ?? const <PlanWorkIssue>[]).any(
          (issue) =>
              (planReasonNeedsAttention(issue.reason) || issue.needsYou == true) &&
              issue.readingStopped != true &&
              !stopped.contains(issue.issue),
        );
  }

  @override
  List<BoardAction> actions(BuildContext Function() context, Story story, {required VoidCallback open}) => [
    BoardAction(
      id: 'planning-start ${story.id}',
      label: 'Start work…',
      unavailable:
          _runs.startUnavailable(story) ??
          (!board.states.any((state) => state.startsWork) ? 'no working state was reported' : null),
      run: () => unawaited(start(context(), story)),
      wayOn: switch (_runs.startHold(story)?.attention) {
        null => null,
        PlanningRunAttention(analysis: (:final id, standing: _)) when analyses != null => BoardWayOn(
          label: 'Open analysis',
          run: () => analyses?.open(id),
        ),
        _ => BoardWayOn(label: 'Open the run that needs attention', run: open),
      },
    ),
    BoardAction(
      id: 'planning-stop ${story.id}',
      label: 'Stop work',
      unavailable: _runs.stopUnavailable(story),
      run: () => unawaited(_stop(context(), story)),
    ),
  ];

  @override
  Future<void> start(BuildContext context, Story story, {planner.State? target, List<String>? issues}) async {
    final named = target != null;
    target ??=
        _runs.workingStateFrom(story.state) ??
        board.states.where((state) => state.startsWork && state.name != story.state).firstOrNull ??
        board.states.where((state) => state.startsWork).firstOrNull;
    final hooks = this.hooks;
    if (target == null || hooks == null) return;
    await openPlanningStart(
      context,
      board,
      story,
      target,
      press: hooks.press,
      agents: hooks.agents,
      wizards: hooks.wizards,
      machines: hooks.machines(board),
      unavailableMachines: hooks.unavailableMachines(board),
      issues: issues,
      stateNamed: named,
      openAnalysis: (on, analysis) =>
          identical(on, board) ? _entry?.open(analysis) : _entry?.openOn(hooks.machines(board)[on], analysis),
    );
  }

  Future<void> _stop(BuildContext context, Story story) async {
    final planner = _runs.planner;
    final project = board.project;
    final revision = board.snapshot?.revision;
    final run = _runs.workOf(story)?.run;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text('Stop work on ${planningLine(story.id)}?'),
        content: Text(
          _runs.runAttention(story)?.analysis != null
              ? 'Its analysis ends, and each issue nobody moved meanwhile goes back to the state it had before.'
              : 'The story stays in its working state with nobody at work until it is moved.',
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(context, false), child: const Text('Cancel')),
          FilledButton(
            key: const Key('story-work-stop-confirm'),
            onPressed: () => Navigator.pop(context, true),
            child: const Text('Stop work'),
          ),
        ],
      ),
    );
    if (!context.mounted || confirmed != true || revision == null) return;
    await _runs.stopWork(story.id, run: run, revision: revision, source: planner, sourceProject: project);
  }

  @override
  bool noRunHere(Issue issue) => _runs.issueWork(issue.id).noRunHere;

  @override
  String? worker(Story story, Issue issue) => _runs
      .workOf(story)
      ?.tasks
      .where((task) => task.ended == null && task.agent.isNotEmpty && task.issues.contains(issue.id))
      .firstOrNull
      ?.agent;

  String? _taskUnavailable(String task) =>
      tasksClosed ??
      (_runs.taskChanges == null ? 'This window opens no tasks.' : _runs.taskChanges!.unavailable(board, task));

  void _openTask(String task) => _runs.taskChanges?.open(board, task);

  AnalysisEntry? _analyses;

  @override
  BoardAnalyses? get analyses => _entry;

  AnalysisEntry? get _entry {
    final planner = _runs.planner;
    final host = this.host;
    if (planner is! AnalysesOffered || host == null) return null;
    final held = _analyses;
    final source = (planner as AnalysesOffered).analyses;
    if (held != null && identical(held.source, source) && held.board.project == board.project) return held;
    held?.dispose();
    return _analyses = AnalysisEntry(
      board,
      source,
      host: host,
      keys: _runs.keys,
      provider: machine,
      start: hooks == null ? null : (context, story, state) => start(context, story, target: state),
    );
  }

  @override
  List<Widget> storySections(BuildContext context, ItemDetail detail, Story story) {
    final work = _runs.workOf(story);
    return [
      if (detail.story != null)
        planningSection(context, 'Work', [
          if (work == null)
            Text(_runs.known ? 'Work not reported' : 'Its run is not known')
          else ...[
            Text(work.atWork ? 'At work' : 'Nobody at work'),
            if (work.coordinator case final coordinator? when coordinator.trim().isNotEmpty)
              Text('Coordinator: ${planningShown(coordinator, multiline: false)}'),
            Text('Agent: ${planningValue(work.agent)} · Model: ${planningValue(work.model)}'),
            Text('Mode: ${planningWorkMode(work.mode)}'),
            if (work.since.isNotEmpty) Text('Since ${work.since}'),
            PlanKeysNotice(board: board, run: work.run, story: story),
            for (final task in work.tasks)
              BoardTaskLink(
                name: task.task,
                onOpen: () => _openTask(task.containerId),
                unavailable: _taskUnavailable(task.containerId),
                run: task,
              ),
          ],
        ]),
      ListenableBuilder(listenable: board, builder: (context, _) => _attention(context, detail.storyId)),
    ];
  }

  /// The run's attention for the story [id], from its own board, each row read only once it is opened.
  Widget _attention(BuildContext context, String id) {
    final story = board.stories.where((story) => story.id == id).firstOrNull;
    final rows = story == null
        ? const <PlanningAttention>[]
        : [
            ..._runs.storyAttention(story),
            for (final row in _runs.storyAnswered(story))
              if (_runs.rowSeen?.call(row) != true) row,
          ];
    if (rows.isEmpty) return const SizedBox.shrink();
    final causes = {
      for (final issue in _runs.runAttention(story!)?.issues ?? const <PlanningIssueAttention>[])
        issue.issue: issue.causes,
    };
    return planningSection(context, 'Needs attention', [
      for (final row in rows)
        ExpansionTile(
          key: row.issue == null ? const Key('planning-story-ended') : Key('planning-story-attention ${row.issue!.id}'),
          title: Text(
            row.issue == null
                ? 'The run ended'
                : row.answered
                ? '${row.issue!.id}: answered by the deputy'
                : '${row.issue!.id}: ${(causes[row.issue!.id] ?? const ['it needs attention']).join(', ')}',
          ),
          children: [StoryWorkAttentionView(row: row, resolved: false, machine: board.tracker.label, openStory: false)],
        ),
    ]);
  }

  @override
  List<Widget> issueSections(BuildContext context, ItemDetail detail, Issue issue) => [
    planningSection(context, 'Last reader findings', [
      if (!_runs.known)
        const Text('Findings not reported')
      else if (_runs.issueWork(issue.id).orderedFindings.isEmpty)
        const Text('No findings in the last reading.'),
      for (final finding in _runs.issueWork(issue.id).orderedFindings)
        Container(
          padding: const EdgeInsets.all(Space.small),
          child: Column(
            key: Key('planning-finding ${finding.number}'),
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Wrap(
                spacing: Space.small,
                children: [
                  if (finding.severity == 'BLOCKING')
                    Icon(Icons.error_outline, color: Theme.of(context).colorScheme.error),
                  Text(
                    '${finding.number} · ${planningValue(finding.severity)}',
                    style: Theme.of(context).textTheme.titleSmall,
                  ),
                ],
              ),
              SelectableText(planningValue(finding.text)),
              if (finding.fileNamed != null || finding.line != null)
                SelectableText(
                  [
                    if (finding.fileNamed != null) planningShown(finding.fileNamed!, multiline: false),
                    if (finding.line != null) 'line ${finding.line}',
                  ].join(' · '),
                ),
            ],
          ),
        ),
    ]),
  ];

  @override
  List<Widget>? issueWork(BuildContext context, ItemDetail detail, Issue issue, {required String? story}) {
    final held = detail.story?.story;
    final work = held == null ? null : _runs.workOf(held.onBoard);
    return [
      if (story == null)
        const Text('Owning story not reported')
      else if (work == null && detail.storyProblem == null)
        const Text('Not reported yet')
      else if (work != null) ...[
        Text(work.atWork ? 'At work on this story' : 'Nobody at work on this story'),
        for (final task in work.tasks.where(
          (task) => task.issues.contains(issue.id) || task.repository == issue.repository,
        ))
          BoardTaskLink(
            name: task.task,
            onOpen: () => _openTask(task.task),
            machine: task.machine,
            endedAt: task.ended?.at,
            run: task,
            opens: task.atWork == true && task.ended == null,
            // Only a task at work is asked of the window, so an ended one carries no words of it.
            unavailable: task.atWork == true && task.ended == null ? _taskUnavailable(task.task) : null,
          ),
        if (work.issues.where((item) => item.issue == issue.id).firstOrNull case final step?) ...[
          // A step a person works by hand has no task, so no role and no rights to show.
          if (step.reason == 'MANUAL') Text(planningByHandWords, key: Key('planning-by-hand ${issue.id}')),
          if (step.startRefusal case final refusal?)
            Text(_runs.refusedStartWords(refusal), key: Key('planning-start-refused ${issue.id}')),
          // The two reasons that ask the person for something no task of the issue can do.
          if (step.reason == 'RESULT_WAITS')
            Text(planningReasonWords(step.reason), key: Key('planning-attention-reason ${issue.id}')),
          if (const {'NO_CERTIFIED_KEY', 'NOT_RELEASED'}.contains(step.reason))
            if (board.stories.where((story) => story.id == detail.storyId).firstOrNull case final story?) ...[
              Text(
                releaseReasonWords(board, work.run, step.reason, story: story),
                key: Key('planning-attention-reason ${issue.id}'),
              ),
              PlanReleaseMore(board: board, run: work.run, story: story, reason: step.reason),
            ],
        ],
      ],
    ];
  }
}

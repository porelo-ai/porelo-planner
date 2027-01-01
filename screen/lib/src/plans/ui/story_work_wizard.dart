import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        PlanRepositoryWork,
        ProposedAnalysisAgent,
        ProposedAnalysisAgentKind,
        StartedTask,
        StartedTaskState,
        StartedTaskWaitsOn,
        StoryWorkProposal;

import '../run_models.dart';
import '../../shared/reading.dart';
import '../../board/board_models.dart' show StateView;
import '../../board/planning_board.dart';
import '../../board/story_issue_counts.dart';
import '../story_work.dart';
import '../story_work_order.dart';
import '../work_mode_words.dart';
import '../../shared/ui/style.dart';
import '../start_hooks.dart';
import '../plan_release.dart';
import 'end_field.dart';
import 'release_box.dart';
import 'set_all_dialog.dart';
import '../../shared/task_role.dart';

/// What a proposal the board has moved past says.
const _stale = 'The board changed or is no longer live. Cancel and open Start work again.';

/// Shows Start work for [work] through the window's [wizards] when it has them, else in the screen's own frame, and
/// answers whether the planner took the order. With [stateNamed] the person named the working state already, so a start
/// into an analysis does not ask for it again.
///
/// The window takes a wizard's steps once, as it opens. A working state that asks for the other kind of work, chosen on
/// the way or known only by the planner's proposal, therefore closes the wizard and opens it anew with its own steps.
Future<bool> showStoryWork(
  BuildContext context,
  StoryWork work, {
  PlanningWizards? wizards,
  bool stateNamed = false,
}) async {
  if (wizards == null) {
    final started = await showDialog<bool>(
      context: context,
      barrierDismissible: false,
      builder: (_) => StoryWorkWizard(work, stateNamed: stateNamed),
    );
    return started ?? false;
  }
  unawaited(work.load());
  while (context.mounted) {
    final parts = _StoryWorkSteps(work, stateNamed: stateNamed);
    final unfollow = work.follow(parts.closeWhenOther);
    final started = await wizards.show(
      context,
      title: 'Start work',
      steps: parts.steps,
      changes: work,
      startLabel: () => work.startLabel,
      start: work.start,
      canCancel: () => _canCancel(work),
      head: parts.headLine,
      lead: work.keys == null ? null : parts.lead,
    );
    unfollow();
    if (!parts.closed) return started;
  }
  return false;
}

/// Cancel waits only while a start the planner may already have taken is answered.
bool _canCancel(StoryWork work) => !(work.busy && work.proposal != null);

/// What an agent or a repository wrote, as the screen shows it.
String _said(String text, {bool multiline = false}) =>
    text.isEmpty ? 'not reported' : planningShown(text, multiline: multiline);

/// A list with its label above it; the list keeps its own key, as the window's tests find it by that.
Widget _labeled(String label, Widget list) => InputDecorator(
  decoration: InputDecoration(labelText: label),
  child: DropdownButtonHideUnderline(child: list),
);

/// A wait the person sees as one: the screen's still mark beside its words.
Widget _waiting(String words) => Row(
  spacing: Space.small,
  children: [
    // A still mark: an endless animation would keep a waiting dialog from ever settling.
    const Icon(Icons.hourglass_empty, size: PlanningStyle.mark),
    Flexible(child: Text(words)),
  ],
);

/// The modes the screen knows how to start in, among those the planner offered.
List<String> _modes(StoryWork work) =>
    work.proposal?.modes.where((mode) => ['UNATTENDED', 'AGENT'].contains(mode)).toSet().toList() ?? const [];

String _modeWords(String mode) =>
    mode == 'AGENT' ? 'Work with the agents in the terminal.' : 'The agents work unattended.';

/// One entry of Who as its block shows it: the repository or the agent it is named by, what it works, who chose its
/// proposal, what its model field says beside, and what else its open block tells.
typedef _Entry = ({String name, String under, String? chosenBy, String? help, List<Widget> Function()? more});

/// Start work's steps over one form: where, how, who and how the work is read.
class _StoryWorkSteps {
  /// Builds the steps of [work].
  _StoryWorkSteps(this.work, {required this.stateNamed}) : _askFindings = work.needsFindings, analyzes = work.analyzes;

  final StoryWork work;

  /// Whether the person named the working state before the wizard opened.
  final bool stateNamed;

  /// Whether these are the steps of a start into an analysis.
  final bool analyzes;

  /// Whether [closeWhenOther] closed the wizard of these steps.
  bool closed = false;

  /// The panel drawn last, by which the wizard around it is found.
  BuildContext? _drawn;

  /// Closes the wizard, and what stands over it, once the work asks for the other kind of steps.
  void closeWhenOther() {
    final drawn = _drawn;
    if (closed || work.analyzes == analyzes || drawn == null || !drawn.mounted) return;
    final route = ModalRoute.of(drawn);
    if (route == null || !route.isActive) return;
    closed = true;
    Navigator.of(drawn)
      ..popUntil((each) => identical(each, route))
      ..pop(false);
  }

  /// [panel], which tells [closeWhenOther] where the wizard stands.
  WidgetBuilder _found(WidgetBuilder panel) =>
      (_) => Builder(
        builder: (context) {
          _drawn = context;
          // The proposal may have come before anything was drawn that could be closed.
          if (work.analyzes != analyzes) WidgetsBinding.instance.addPostFrameCallback((_) => closeWhenOther());
          return panel(context);
        },
      );

  /// Whether the Findings step stands among the steps. Before the proposal is read the story's issues judge it, of
  /// which the proposal can only take fewer, so a step built then is never missed, only passed over.
  final bool _askFindings;

  late final List<BlockWizardStep> steps = analyzes ? _analysisSteps : _taskSteps;

  /// Whether a start into an analysis asks where: for one of several machines, or for the working state nobody named.
  bool get _asksWhere => _machineChoice || !stateNamed;

  /// The steps that have an effect on an analysis.
  List<BlockWizardStep> get _analysisSteps => [
    if (_asksWhere)
      BlockWizardStep(
        title: 'Where',
        words: _whereWords,
        panel: _found(_where),
        check: _whereProblem,
        summary: _whereSummary,
      ),
    BlockWizardStep(
      title: 'Who',
      words: 'The agent, model and effort of each agent of the analysis.',
      panel: _found(_analysts),
      check: () => _whereProblem() ?? work.whoProblem,
      summary: _analystsSummary,
    ),
    BlockWizardStep(
      title: 'Limits',
      words: 'How long the analysis may run, how much it may use, and a comment for its agents.',
      panel: _found((context) => _proposed(context, _analysisLimits)),
      check: () => work.untilProblem,
      summary: () => [
        '${work.hours == null ? 'Hours not set' : '${work.hours} hour${work.hours == 1 ? '' : 's'}'} · '
            '${work.tokensPerIssue == null ? 'no usage bound' : '${_said(work.tokensText.trim())} million tokens per issue'} · '
            '${_commentSaid()}',
      ],
    ),
  ];

  static const _whereWords = 'The machine the work runs on and the planner’s proposal for it.';

  List<String> _whereSummary() => ['Runs on ${_said(_machine)} · working state ${_said(work.to)}'];

  String _commentSaid() => work.comment.trim().isEmpty ? 'no comment' : 'comment: ${_said(work.comment)}';

  List<BlockWizardStep> get _taskSteps => [
    // A story sent back from Review is reworked from what the person found, asked before anything else.
    if (_askFindings)
      BlockWizardStep(
        title: 'Findings',
        words: 'What you found in review: the rework fixes it, and it is written as each issue’s Findings.',
        panel: _found(_findings),
        check: () => work.findingsProblem,
        summary: () => [
          if (work.needsFindings) work.findings.trim().isEmpty ? 'No findings' : _said(work.findings, multiline: true),
        ],
        shown: () => work.needsFindings,
      ),
    BlockWizardStep(
      title: 'Where',
      words: _whereWords,
      panel: _found(_where),
      check: _whereProblem,
      summary: _whereSummary,
      shown: () => _machineChoice || _targets.length > 1 || _whereProblem() != null,
    ),
    BlockWizardStep(
      title: 'How',
      words: 'Whether the agents work unattended or with you.',
      panel: _found((context) => _proposed(context, _how)),
      check: _howProblem,
      summary: () => [if (_modes(work).contains(work.mode)) workModeName(work.mode!) else 'No mode chosen'],
      shown: () => _modes(work).length > 1 || _howProblem() != null,
    ),
    BlockWizardStep(
      title: 'Who',
      words: 'The agent, model and effort of each task.',
      panel: _found((context) => _proposed(context, _who)),
      check: () => work.whoProblem,
      summary: _whoSummary,
    ),
    // Without words here, which a window takes once as it opens: the working state chosen on the way says whether a
    // reading follows, so the panel says them itself.
    BlockWizardStep(
      title: 'Reading',
      panel: _found((context) => _proposed(context, _reading)),
      check: () => work.readingProblem,
      summary: () {
        final comment = _commentSaid();
        if (!work.readingFollows) return ['No reading follows · $comment'];
        return [
          '${work.rounds.isEmpty ? 'Reading rounds not given' : 'At most ${_said(work.rounds)} rounds'} · $comment',
          for (final each in work.issueRounds.entries)
            if (each.value.isNotEmpty) 'Reading rounds of ${_said(each.key)}: ${_said(each.value)}',
        ];
      },
    ),
    // Only a window that releases tasks asks until when and how many; it stays last, as the number follows the rounds.
    if (work.keys != null)
      BlockWizardStep(
        title: 'Limits',
        panel: _found((context) => _proposed(context, _limits)),
        check: () => work.untilProblem,
        summary: () => [
          '${work.tasksMost ?? 'No number of'} task${work.tasksMost == 1 ? '' : 's'}, '
              'until ${work.until == null ? 'not set' : planEndWords(work.until!)}',
        ],
      ),
  ];

  /// The line under the title of every page: the story and its move.
  String headLine() =>
      '${_said(work.story.id)} — ${_said(work.story.title)} · ${_said(work.story.state)} to ${_said(work.to)}';

  /// What stands above the rows of the last page: the box `You release`, the same as on Limits.
  Widget lead(BuildContext context) => ListenableBuilder(
    listenable: work,
    builder: (context, _) {
      _drawn = context;
      return switch (work.release) {
        final release? => ReleaseBox(release),
        null => const SizedBox.shrink(),
      };
    },
  );

  bool get _enabled => work.current && !work.busy && work.tasks.isEmpty;

  String get _machine => work.machines[work.board] ?? work.backend.label;

  bool get _machineChoice => work.machines.length > 1 || work.unavailableMachines.isNotEmpty;

  List<String> get _targets => [
    for (final state in work.board.states)
      if (state.startsWork) state.name,
  ];

  String? _whereProblem() {
    if (work.busy && work.proposal == null) return 'Waiting for the planner’s answer.';
    // The chosen machine's board that cannot be read says why once, here, under the step.
    if (work.boardUnread) return work.problem;
    // A refusal is the answer; a board that moved since leaves it as it stands. A proposal the window holds goes stale
    // as well, so its problem comes first and the stale line after it.
    if (work.problem case final problem?) return !work.current && work.proposal != null ? '$problem\n$_stale' : problem;
    if (!work.current) return _stale;
    if (work.proposal == null) return 'The planner has not proposed the work yet.';
    return null;
  }

  String? _howProblem() {
    if (work.proposal == null) return 'The planner has not proposed the work yet.';
    final modes = _modes(work);
    if (modes.isEmpty) return 'The planner offered no supported modes.';
    return modes.contains(work.mode) ? null : 'Choose how to work.';
  }

  /// A panel drawn from the proposal, its fields started again when another proposal arrives.
  Widget _proposed(BuildContext context, Widget Function(BuildContext, StoryWorkProposal) panel) {
    final proposal = work.proposal;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (proposal == null)
          const Text('The planner has not proposed the work yet.')
        else
          KeyedSubtree(key: ObjectKey(proposal), child: panel(context, proposal)),
      ],
    );
  }

  Widget _where(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      if (_machineChoice)
        _labeled(
          'Runs on',
          DropdownButton<ProjectBoard>(
            key: const Key('story-work-machine'),
            value: work.board,
            isExpanded: true,
            hint: const Text('Machine'),
            items: [
              for (final source in work.machines.entries)
                DropdownMenuItem(
                  value: source.key,
                  enabled: !source.key.isDisposed && !source.key.unsupported,
                  // Named by its machine alone: another machine's board is read once chosen, and only the board of
                  // the work says that its planning is not live.
                  child: Text(
                    identical(source.key, work.board) && !(source.key.live && source.key.snapshot?.complete == true)
                        ? '${source.value} — planning not live'
                        : source.value,
                  ),
                ),
              for (final machine in work.unavailableMachines)
                DropdownMenuItem<ProjectBoard>(enabled: false, child: Text('$machine — project planning not reported')),
            ],
            onChanged: work.starting || work.tasks.isNotEmpty
                ? null
                : (source) {
                    if (source != null) work.changeMachine(source);
                  },
          ),
        ),
      if (_targets.length > 1 || !_targets.contains(work.to))
        _labeled(
          'Working state',
          DropdownButton<String>(
            key: const Key('story-work-target'),
            value: _targets.contains(work.to) ? work.to : null,
            isExpanded: true,
            hint: const Text('Working state'),
            items: [for (final state in _targets) DropdownMenuItem(value: state, child: Text(_said(state)))],
            onChanged: !work.sourceCurrent || work.busy || work.tasks.isNotEmpty
                ? null
                : (value) {
                    if (value != null) work.changeTarget(value);
                  },
          ),
        )
      else
        Text('Working state: ${_said(work.to)}', key: const Key('story-work-target-name')),
      ..._asked(),
    ],
  );

  /// How the planner's proposal stands while it is not one to choose from: that it is waited for, or why there is none
  /// and *Retry proposal*.
  List<Widget> _asked() => [
    if (work.busy) _waiting('Waiting for the planner’s answer…'),
    // Only a proposal the window holds goes stale; a refused or missing one has nothing to go stale.
    if (!work.current && work.proposal != null) const Text(_stale),
    if (work.problem case final problem? when !work.boardUnread) ...[
      Text(problem, key: const Key('story-work-error')),
      TextButton(
        key: const Key('story-work-retry'),
        onPressed: work.busy ? null : () => unawaited(work.load()),
        child: const Text('Retry proposal'),
      ),
    ],
  ];

  Widget _how(BuildContext context, StoryWorkProposal proposal) {
    final modes = _modes(work);
    if (modes.isEmpty) return const Text('The planner offered no supported modes.');
    if (modes.length == 1) {
      return Text('${workModeName(modes.single)}: ${_modeWords(modes.single)}', key: const Key('story-work-mode-name'));
    }
    final cards = [for (final mode in modes) _mode(context, mode)];
    return MediaQuery.sizeOf(context).width < PlanningStyle.compactWidth
        ? Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: cards)
        : Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [for (final card in cards) Expanded(child: card)],
          );
  }

  Widget _mode(BuildContext context, String mode) => Card(
    key: Key('story-work-mode $mode'),
    color: work.mode == mode ? Theme.of(context).colorScheme.primaryContainer : null,
    child: InkWell(
      onTap: !_enabled ? null : () => work.chooseMode(mode),
      child: Padding(
        padding: const EdgeInsets.all(Space.normal),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(work.mode == mode ? Icons.radio_button_checked : Icons.radio_button_unchecked),
                const SizedBox(width: Space.small),
                Flexible(child: Text(workModeName(mode))),
              ],
            ),
            Text(_modeWords(mode)),
          ],
        ),
      ),
    ),
  );

  String get _coordinator => switch (work.proposal?.coordinator) {
    'START' => 'Start the project coordinator.',
    'TELL' => 'Tell the running project coordinator about this story.',
    final other => 'Coordinator: ${_said(other ?? '')}',
  };

  /// An effort as Who's summary says it.
  String _effortShort(String? effort) => effort == null ? 'default effort' : 'effort ${_said(effort)}';

  /// The agent, model and effort chosen for the entry [entry] of Who, in words; what is not chosen is said.
  String _mainSaid(String entry) {
    final main = work.repositories[entry];
    if (main == null || main.agent.isEmpty) return 'no agent chosen';
    final agent = work.agents.where((each) => each.name == main.agent).firstOrNull?.words ?? main.agent;
    final model = work.takesNoModel(main.agent)
        ? 'no model'
        : main.model.trim().isEmpty
        ? 'no model chosen'
        : _said(main.model);
    return '${_said(agent)} · $model · ${_effortShort(main.effort)}';
  }

  /// The value most of [values] have; with a tie, the first of them.
  static String? _most(List<String> values) {
    final counts = <String, int>{};
    for (final value in values) {
      counts[value] = (counts[value] ?? 0) + 1;
    }
    String? most;
    var top = 0;
    for (final value in values) {
      if (counts[value]! > top) (most, top) = (value, counts[value]!);
    }
    return most;
  }

  /// Who in short: the setting most tasks have and one line for each repository that differs.
  List<String> _whoSummary() {
    final proposal = work.proposal;
    if (proposal == null) return const ['The planner has not proposed the work yet.'];
    final repos = proposal.repositories;
    final mains = [for (final repo in repos) _mainSaid(repo.repository)];
    final main = _most(mains);
    return [
      ?main,
      for (final (index, repo) in repos.indexed)
        if (mains[index] != main) 'Different: ${_said(repo.repository)}: ${mains[index]}',
      _coordinatorShort,
      if (proposal.manual.isNotEmpty) 'Worked by a person, with no task: ${proposal.manual.join(', ')}',
      if (proposal.heldOnce.isNotEmpty)
        'Stays behind: ${proposal.heldOnce.map((held) => _said(held.issue)).join(', ')}',
    ];
  }

  /// The project coordinator, as Who's summary says it.
  String get _coordinatorShort => switch (work.proposal?.coordinator) {
    'START' => 'With the project coordinator',
    'TELL' => 'Tells the running project coordinator',
    final other => 'Coordinator: ${_said(other ?? '')}',
  };

  Widget _who(BuildContext context, StoryWorkProposal proposal) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      const SizedBox(height: Space.normal),
      ..._entries(context, [
        for (final repo in proposal.repositories)
          (
            name: repo.repository,
            under: '${repo.issues.length} issue${repo.issues.length == 1 ? '' : 's'}',
            chosenBy: repo.main.chosenBy,
            help: 'Model proposed for ${_said(work.to)}.',
            more: () => _taskFields(context, repo),
          ),
      ]),
      ..._withoutAgent(context, proposal),
      const SizedBox(height: Space.normal),
      Text(_coordinator, key: const Key('story-work-coordinator')),
    ],
  );

  /// The issues of [proposal] no agent is given: those a person works, and those that stay behind, each with why.
  List<Widget> _withoutAgent(BuildContext context, StoryWorkProposal proposal) => [
    if (proposal.manual.isNotEmpty) ...[
      const SizedBox(height: Space.normal),
      Text(
        'Worked by a person, with no task: ${proposal.manual.map(releaseUnbroken).join(', ')}',
        key: const Key('story-work-manual'),
      ),
    ],
    if (proposal.heldOnce.isNotEmpty) ...[
      const SizedBox(height: Space.normal),
      Text('Stays behind', key: const Key('story-work-held'), style: Theme.of(context).textTheme.titleSmall),
      for (final held in proposal.heldOnce)
        Text('${_said(held.issue)}: ${_said(held.reason)}', key: Key('story-work-held ${held.issue}')),
    ],
  ];

  /// The agents of the analysis; before the proposal is there, how it stands where no step Where says so.
  Widget _analysts(BuildContext context) {
    final asked = _asksWhere ? const <Widget>[] : _asked();
    if (work.proposal?.analysis == null && asked.isNotEmpty) {
      return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: asked);
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _proposed(
          context,
          (context, proposal) => Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              const SizedBox(height: Space.normal),
              ..._entries(context, [
                for (final agent in proposal.analysis?.agents ?? const <ProposedAnalysisAgent>[])
                  (name: agent.name, under: _reads(agent), chosenBy: null, help: null, more: null),
              ]),
              ..._withoutAgent(context, proposal),
            ],
          ),
        ),
        ...asked,
      ],
    );
  }

  static bool _reviews(ProposedAnalysisAgent agent) => agent.kind == ProposedAnalysisAgentKind.reviewer;

  /// What [agent] of the analysis does.
  String _reads(ProposedAnalysisAgent agent) {
    if (_reviews(agent)) return 'Reviews all issues${agent.wholeProject ? ', reads every repository' : ''}';
    final count = work.analyzedIssues.where((issue) => agent.repositories.contains(issue.repository)).length;
    return 'Analyzes $count issue${count == 1 ? '' : 's'}';
  }

  /// Who analyzes in short: once where every agent of several is set alike, else one line for each.
  List<String> _analystsSummary() {
    if (work.proposal == null) return const ['The planner has not proposed the work yet.'];
    final said = {for (final entry in work.offered) entry.name: _mainSaid(entry.name)};
    if (said.length > 1 && said.values.toSet().length == 1) return ['${work.allWords}: ${said.values.first}'];
    return [for (final MapEntry(:key, :value) in said.entries) '${_said(key)}: $value'];
  }

  /// How often every entry was set at once, which draws the typed efforts of open blocks anew.
  int _allSet = 0;

  /// Asks for one agent, model and effort and gives them to every entry of Who.
  Future<void> _setAll(BuildContext context) async {
    final first = work.offered.first;
    final reviewers = work.proposal?.analysis?.agents.any(_reviews) ?? false;
    final all = ValueNotifier(work.allProposed);
    final apply = await askSetAll(
      context,
      title: 'Set ${work.allWords} to',
      note:
          '${reviewers ? 'Reviewers are set too. ' : ''}'
          'Each ${analyzes ? 'agent' : 'task'} can still be changed afterwards.',
      changes: Listenable.merge([all, work]),
      problem: () => _enabled ? work.allProblem(all.value) : _whereProblem() ?? _stale,
      fields: () => _assignment(
        what: 'all',
        agent: all.value.agent,
        model: all.value.model,
        effort: all.value.effort,
        proposed: (
          agent: first.agent,
          model: first.model,
          effort: first.effort,
          chosenBy: work.proposal?.repositories.firstOrNull?.main.chosenBy,
        ),
        enabled: _enabled,
        choose: ({agent, model, effort}) =>
            all.value = work.allChanged(all.value, agent: agent, model: model, effort: effort),
      ),
    );
    if (!apply) return;
    _allSet++;
    work.chooseAll(all.value);
  }

  /// The entries whose block is open, kept here so that a person who comes back finds them as they left them.
  final _open = <String>{};

  /// One card with a block for each of [entries], and above it the button that sets several at once.
  List<Widget> _entries(BuildContext context, List<_Entry> entries) => [
    if (entries.length > 1) ...[
      SetAllButton(
        buttonKey: const Key('story-work-all'),
        onPressed: _enabled ? () => unawaited(_setAll(context)) : null,
      ),
      const SizedBox(height: Space.normal),
    ],
    StatefulBuilder(
      builder: (context, redraw) => Material(
        color: Theme.of(context).colorScheme.surfaceContainerLowest,
        borderRadius: BorderRadius.circular(PlanningStyle.radiusSmall),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            for (final (index, entry) in entries.indexed) ...[
              if (index > 0) const Divider(height: 1),
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: Space.wide, vertical: Space.normal),
                child: _entry(context, entry, redraw),
              ),
            ],
          ],
        ),
      ),
    ),
    // Shown, never dropped: an agent missing from the choice looks like one that was never installed.
    for (final MapEntry(key: name, value: why) in work.unlisted.entries)
      _remark(
        Icons.info_outline,
        '${_said(name)} cannot be used: ${_said(why)}',
        key: Key('story-work-unlisted $name'),
      ),
  ];

  /// One entry's block: what is chosen in short and what is wrong with it; open, its fields too.
  Widget _entry(BuildContext context, _Entry entry, StateSetter redraw) {
    final name = entry.name;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _entryHead(context, entry, redraw),
        if (work.passedOver[name] case final passed?)
          _remark(Icons.info_outline, passed, key: Key('story-work-passed-over $name')),
        if (work.entryProblem(name) case final problem?)
          _remark(
            Icons.warning_amber,
            problem,
            key: Key('story-work-problem $name'),
            color: Theme.of(context).colorScheme.error,
          ),
        if (_open.contains(name)) ..._entryFields(entry) else ?work.signInOf(name)?.panel(),
      ],
    );
  }

  /// The entry's name, what is chosen for it, what it works, and the button of its block.
  Widget _entryHead(BuildContext context, _Entry entry, StateSetter redraw) {
    final texts = Theme.of(context).textTheme;
    final name = entry.name;
    final open = _open.contains(name);
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(releaseUnbroken(name), key: Key('story-work-task $name'), style: texts.titleSmall),
              Text(_mainSaid(name), key: Key('story-work-chosen $name')),
              Text(entry.under, style: texts.bodySmall),
            ],
          ),
        ),
        TextButton(
          key: Key('story-work-open $name'),
          onPressed: () => redraw(() => open ? _open.remove(name) : _open.add(name)),
          child: Text(open ? 'Close' : 'Change…'),
        ),
      ],
    );
  }

  /// A line of a block with its mark: why an agent was passed over, or what is wrong, in [color].
  Widget _remark(IconData icon, String words, {required Key key, Color? color}) => Padding(
    key: key,
    padding: const EdgeInsets.only(top: Space.small),
    child: Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      spacing: Space.small,
      children: [
        Icon(icon, size: PlanningStyle.mark, color: color),
        Expanded(
          child: Text(words, style: color == null ? null : TextStyle(color: color)),
        ),
      ],
    ),
  );

  /// What an open block adds: the choices, and what else is said of the entry.
  List<Widget> _entryFields(_Entry entry) {
    final name = entry.name;
    final chosen = work.repositories[name]!;
    final offered = work.offered.firstWhere((each) => each.name == name);
    return [
      const SizedBox(height: Space.wide),
      _beside(
        _assignment(
          what: name,
          agent: chosen.agent,
          model: chosen.model,
          effort: chosen.effort,
          proposed: (agent: offered.agent, model: offered.model, effort: offered.effort, chosenBy: entry.chosenBy),
          help: entry.help,
          enabled: _enabled,
          choose: ({agent, model, effort}) => work.chooseMain(name, agent: agent, model: model, effort: effort),
        ),
      ),
      ?work.signInOf(name)?.panel(),
      ...?entry.more?.call(),
    ];
  }

  /// What an open block says of a repository's task: the role, the issues by name and the work order.
  List<Widget> _taskFields(BuildContext context, PlanRepositoryWork repo) {
    final texts = Theme.of(context).textTheme;
    final name = repo.repository;
    return [
      const SizedBox(height: Space.normal),
      Text(planningRoleText(repo.main.role), key: Key('story-work-role $name'), style: texts.bodySmall),
      Text(
        'Issues: ${repo.issues.isEmpty ? 'none' : repo.issues.join(', ')}',
        key: Key('story-work-issues $name'),
        style: texts.bodySmall,
      ),
      ExpansionTile(
        tilePadding: EdgeInsets.zero,
        shape: const Border(),
        title: Text('The work order for ${_said(repo.task)}', style: texts.bodyMedium),
        children: [SelectableText(_said(repo.workOrder, multiline: true), key: Key('story-work-order $name'))],
      ),
    ];
  }

  /// Fields side by side, one below the other where the room is narrow. Of an analysis, whose agent has the shorter names, the first field is the narrower one.
  Widget _beside(List<Widget> fields) => LayoutBuilder(
    builder: (context, room) => room.maxWidth < PlanningStyle.fieldsBeside
        ? Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            spacing: analyzes ? Space.wide : Space.normal,
            children: fields,
          )
        : Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            spacing: Space.normal,
            children: [
              for (final (index, field) in fields.indexed) Expanded(flex: analyzes && index == 0 ? 4 : 5, child: field),
            ],
          ),
  );

  /// The agent, model and effort of the entry [what] of Who, or of all of them.
  List<Widget> _assignment({
    required String what,
    required String agent,
    required String model,
    required String? effort,
    required ({String agent, String model, String? effort, String? chosenBy}) proposed,
    required bool enabled,
    required void Function({String? agent, String? model, String? effort}) choose,
    String? help,
  }) {
    final listed = work.agents.where((each) => each.name == agent).firstOrNull;
    final ownProposal = agent == proposed.agent;
    final efforts = listed?.efforts;
    return [
      _agentPicker(
        key: Key('story-work-main-agent $what'),
        value: agent,
        proposed: proposed.agent,
        enabled: enabled,
        choose: (value) => choose(agent: value),
      ),
      if (work.takesNoModel(agent))
        Padding(
          key: Key('story-work-main-model $what'),
          padding: const EdgeInsets.symmetric(vertical: 8),
          child: Text('${planningShown(agent)} takes no model.'),
        )
      else
        PlanningModelField(
          fieldKey: Key('story-work-main-model $what'),
          listKey: Key('story-work-main-models $what'),
          initialValue: model,
          models: listed?.models ?? const [],
          proposed: ownProposal ? proposed.model : null,
          help: _modelHelp(help, listed?.modelsWhy),
          hint: 'Choose a model',
          enabled: enabled,
          onChanged: (value) => choose(model: value),
        ),
      KeyedSubtree(
        // Another agent starts its effort again from the proposal, and all may be set at once, so the field is drawn
        // anew.
        key: ValueKey(('effort', what, agent, _allSet)),
        child: efforts == null
            ? _effortField(
                key: Key('story-work-main-effort $what'),
                value: effort,
                chosenBy: proposed.chosenBy,
                enabled: enabled,
                onChanged: (value) => choose(effort: value),
              )
            : _effortList(
                key: Key('story-work-main-effort $what'),
                value: effort,
                efforts: efforts,
                proposed: proposed.effort,
                chosenBy: proposed.chosenBy,
                enabled: enabled,
                onChanged: (value) => choose(effort: value),
              ),
      ),
    ];
  }

  Widget _agentName(String name) =>
      work.agents.where((agent) => agent.name == name).firstOrNull?.choice ?? Text(_said(name));

  Widget _agentItem(String name) {
    final shown = _agentName(name);
    final unready = work.unreadyWhy(name);
    if (unready == null) return shown;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [shown, Text('Cannot work there: ${planningShown(unready)}')],
    );
  }

  Widget _agentPicker({
    required Key key,
    required String value,
    required String proposed,
    required bool enabled,
    required ValueChanged<String> choose,
  }) {
    // An analysis takes only the agents its rule offers.
    final names = {
      if (proposed.isNotEmpty && !work.unlisted.containsKey(proposed)) proposed,
      if (analyzes)
        for (final entry in work.offered)
          ...entry.offers.map((offer) => offer.agent).where((name) => !work.unlisted.containsKey(name))
      else
        ...work.agents.map((agent) => agent.name),
      if (value.isNotEmpty) value,
    };
    return DropdownButtonFormField<String>(
      key: key,
      initialValue: value.isEmpty ? null : value,
      isExpanded: true,
      itemHeight: null,
      decoration: const InputDecoration(labelText: 'Agent', hintText: 'not reported', border: OutlineInputBorder()),
      items: [for (final name in names) DropdownMenuItem(value: name, child: _agentItem(name))],
      // The field shows the chosen agent's name alone: its reason, if any, stands under the step, and what the window
      // knows of its sign-in in the open list.
      selectedItemBuilder: (_) => [for (final name in names) Text(_said(name), overflow: TextOverflow.ellipsis)],
      onChanged: !enabled
          ? null
          : (value) {
              if (value != null) choose(value);
            },
    );
  }

  /// How long the analysis runs, its usage bound and the comment, and below them the box `You release`.
  Widget _analysisLimits(BuildContext context, StoryWorkProposal proposal) {
    InputDecoration outlined({String? label, String? helper}) => InputDecoration(
      labelText: label,
      helperText: helper,
      alignLabelWithHint: true,
      border: const OutlineInputBorder(),
    );
    final issues = work.analyzedIssues.length;
    final tokens = work.tokensPerIssue;
    // A screen reader says the question with its field, as nothing else names the field.
    Widget named(String question, Widget field) => ReleaseLimitBox(
      question: question,
      field: MergeSemantics(
        child: Semantics(label: question, child: field),
      ),
    );
    final hours = named(
      'How many hours may it run?',
      TextFormField(
        key: const Key('story-work-hours'),
        initialValue: work.hoursText,
        keyboardType: TextInputType.number,
        enabled: _enabled,
        decoration: outlined(helper: 'From the start, 1 to $analysisHoursMost.'),
        onChanged: work.setHours,
      ),
    );
    final bound = named(
      'How many million tokens per issue?',
      TextFormField(
        key: const Key('story-work-tokens'),
        initialValue: work.tokensText,
        keyboardType: const TextInputType.numberWithOptions(decimal: true),
        enabled: _enabled,
        decoration: outlined(
          helper: tokens == null
              ? null
              : '= ${StoryWork.millionTokens(tokens * issues)} million for $issues issue${issues == 1 ? '' : 's'}.',
        ),
        onChanged: work.setTokens,
      ),
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: Space.normal,
      children: [
        const SizedBox.shrink(),
        if (MediaQuery.sizeOf(context).width < PlanningStyle.compactWidth) ...[
          hours,
          bound,
        ] else
          IntrinsicHeight(
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              spacing: Space.normal,
              children: [
                Expanded(child: hours),
                Expanded(child: bound),
              ],
            ),
          ),
        TextFormField(
          key: const Key('story-work-comment'),
          initialValue: planningShown(work.comment),
          minLines: 2,
          maxLines: 5,
          enabled: _enabled,
          decoration: outlined(label: 'Comment for the agents', helper: 'Optional'),
          onChanged: work.setComment,
        ),
        if (work.release case final release?) ReleaseBox(release),
      ],
    );
  }

  /// Until when and how many, and below them the box `You release`, redrawn with each key typed, which stands also
  /// before an end is set.
  Widget _limits(BuildContext context, StoryWorkProposal proposal) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: Space.normal,
      children: [
        ReleaseLimits(
          until: EndField(
            name: 'story-work-until',
            text: work.untilText,
            enabled: _enabled,
            helper: switch (storyMinutesLeft(work.story)) {
              final minutes? when minutes > StoryWork.leastEnd.inMinutes =>
                'Proposed from the minutes left of the story.',
              _ when work.endCut => null,
              _ => 'Proposed: ${StoryWork.leastEnd.inHours} hours from now.',
            },
            onChanged: work.setUntil,
          ),
          tasks: _TasksField(work: work, enabled: _enabled),
        ),
        if (work.release case final release?)
          ReleaseBox(release)
        else if (work.releaseUnset case final release?)
          ReleaseBox(
            release,
            endShown: work.until == null ? 'a latest end you set' : null,
            tasksShown: work.tasksMost == null ? 'the number of tasks you set' : null,
          ),
      ],
    );
  }

  Widget _findings(BuildContext context) => TextFormField(
    key: const Key('story-work-findings'),
    initialValue: planningShown(work.findings),
    minLines: 4,
    maxLines: null,
    enabled: _enabled,
    autofocus: true,
    decoration: const InputDecoration(
      labelText: 'Findings',
      helperText: 'Required. What is to be fixed, one finding a line.',
      helperMaxLines: 3,
      alignLabelWithHint: true,
    ),
    onChanged: work.setFindings,
  );

  Widget _reading(BuildContext context, StoryWorkProposal proposal) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    spacing: Space.normal,
    children: [
      Padding(
        padding: const EdgeInsets.only(bottom: Space.wide),
        child: Text(
          work.readingFollows ? 'How often the work is read, and a comment for the task.' : 'A comment for the task.',
          style: Theme.of(context).textTheme.bodySmall,
        ),
      ),
      TextFormField(
        key: const Key('story-work-comment'),
        initialValue: planningShown(work.comment),
        maxLines: null,
        enabled: _enabled,
        decoration: const InputDecoration(labelText: 'Comment', helperText: 'Optional'),
        onChanged: work.setComment,
      ),
      if (work.readingFollows)
        TextFormField(
          key: const Key('story-work-rounds'),
          initialValue: work.rounds,
          keyboardType: TextInputType.number,
          enabled: _enabled,
          decoration: const InputDecoration(labelText: 'Most reading rounds', helperText: 'A whole number, 1 or more.'),
          onChanged: (value) => work.setRounds(value),
        ),
      if (work.readingFollows && proposal.issues.isNotEmpty)
        ExpansionTile(
          title: const Text('Per issue'),
          childrenPadding: const EdgeInsets.only(top: Space.small),
          children: [
            Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              spacing: Space.normal,
              children: [
                for (final issue in proposal.issues)
                  TextFormField(
                    key: Key('story-work-rounds ${issue.id}'),
                    initialValue: work.issueRounds[issue.id],
                    keyboardType: TextInputType.number,
                    enabled: _enabled,
                    decoration: InputDecoration(labelText: '${issue.id} · ${issue.repository}', hintText: work.rounds),
                    onChanged: (value) => work.setRounds(value, issue.id),
                  ),
              ],
            ),
          ],
        ),
    ],
  );
}

/// Start work in the screen's own frame, for a window without a wizard: its steps one by one, then a review of every
/// choice with a Change per step and the Start.
class StoryWorkWizard extends StatefulWidget {
  /// Uses a form owned by the caller until the frame closes, and asks its proposal.
  const StoryWorkWizard(this.work, {this.stateNamed = false, super.key});

  /// Whether the person named the working state already.
  final bool stateNamed;

  /// The current proposal, source, choices and refusal.
  final StoryWork work;

  @override
  State<StoryWorkWizard> createState() => _StoryWorkWizardState();
}

class _StoryWorkWizardState extends State<StoryWorkWizard> {
  StoryWork get work => widget.work;
  late var _parts = _StoryWorkSteps(work, stateNamed: widget.stateNamed);
  List<BlockWizardStep> get _steps => _parts.steps;

  /// The planner's refusal for missing findings the form last went back to the Findings step for.
  String? _sentBack;
  late final VoidCallback _stopFollowing;

  /// The step shown, or the steps' count for the review.
  int _index = 0;

  @override
  void initState() {
    super.initState();
    _stopFollowing = work.follow(_changed);
    unawaited(work.load());
    _passOver();
  }

  /// A step with nothing to choose is passed over once it says so, never while it waits or was refused.
  void _passOver() {
    if (_index < _steps.length && !_steps[_index].shown()) _index = _next(_index);
  }

  void _changed() {
    if (!mounted) return;
    setState(() {
      // A state of the other kind has steps of its own.
      if (_parts.analyzes != work.analyzes) {
        _parts = _StoryWorkSteps(work, stateNamed: widget.stateNamed);
        _index = 0;
      }
      // A start the planner refused for findings it needs goes back to them, with its words.
      final refused = work.findingsRefused;
      if (refused != null && refused != _sentBack && !work.starting && work.tasks.isEmpty) {
        _sentBack = refused;
        final findings = _steps.indexWhere((step) => step.title == 'Findings');
        if (findings >= 0) _index = findings;
      }
      _passOver();
    });
  }

  @override
  void dispose() {
    _stopFollowing();
    super.dispose();
  }

  /// The number of the page at [index] among those shown, the review last.
  int _place(int index) => [for (final step in _steps.take(index)) step.shown()].where((shown) => shown).length + 1;

  int _next(int from) {
    for (var index = from + 1; index < _steps.length; index++) {
      if (_steps[index].shown()) return index;
    }
    return _steps.length;
  }

  int? _previous(int from) {
    for (var index = from - 1; index >= 0; index--) {
      if (_steps[index].shown()) return index;
    }
    return null;
  }

  @override
  Widget build(BuildContext context) {
    // Once a start is under way, the review shows how far it is.
    final index = work.starting || work.tasks.isNotEmpty ? _steps.length : _index;
    final review = index == _steps.length;
    final step = review ? null : _steps[index];
    final problem = step?.check();
    final previous = _previous(index);
    final canCancel = _canCancel(work);
    return PopScope(
      canPop: canCancel,
      child: AlertDialog(
        key: const Key('story-work-dialog'),
        title: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Wrap(
              spacing: Space.small,
              crossAxisAlignment: WrapCrossAlignment.end,
              children: [
                Text(review ? 'Start work — Review' : 'Start work — ${step!.title}'),
                Text(
                  'Step ${_place(index)} of ${_place(_steps.length)}',
                  key: const Key('story-work-step-number'),
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              ],
            ),
            Text(
              _parts.headLine(),
              key: const Key('story-work-head'),
              style: Theme.of(context).textTheme.bodyMedium
                  ?.copyWith(color: Theme.of(context).colorScheme.onSurfaceVariant),
            ),
          ],
        ),
        content: SizedBox(
          width: PlanningStyle.dialog,
          child: SingleChildScrollView(
            child: KeyedSubtree(
              key: ValueKey(index),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  if (step == null)
                    _review(context)
                  else ...[
                    if (step.words.isNotEmpty) Text(step.words),
                    step.panel(context),
                    if (problem != null) ...[
                      const SizedBox(height: Space.normal),
                      Text(problem, key: const Key('story-work-step-problem')),
                    ],
                  ],
                ],
              ),
            ),
          ),
        ),
        actions: [
          TextButton(
            key: const Key('story-work-cancel'),
            onPressed: canCancel ? () => Navigator.pop(context, false) : null,
            child: const Text('Cancel'),
          ),
          TextButton(
            key: const Key('story-work-back'),
            onPressed: previous == null || work.starting || work.tasks.isNotEmpty
                ? null
                : () => setState(() => _index = previous),
            child: const Text('Back'),
          ),
          if (review)
            FilledButton(
              key: const Key('story-work-start'),
              onPressed: !work.canStart || _steps.any((step) => step.check() != null)
                  ? null
                  : () async {
                      final started = await work.start();
                      if (context.mounted && started) Navigator.pop(context, true);
                    },
              child: Text(_said(work.startLabel)),
            )
          else
            FilledButton(
              key: const Key('story-work-next'),
              onPressed: problem != null ? null : () => setState(() => _index = _next(index)),
              child: const Text('Next'),
            ),
        ],
      ),
    );
  }

  Widget _review(BuildContext context) {
    final proposal = work.proposal;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (work.keys != null) ...[_parts.lead(context), const SizedBox(height: Space.normal)],
        for (final (index, step) in _steps.indexed)
          // A step with nothing to choose and nothing to say, as findings no issue needs, is left off the review.
          if (step.shown() || step.summary().isNotEmpty) ...[
            Row(
              children: [
                Expanded(child: Text(step.title, style: Theme.of(context).textTheme.titleSmall)),
                if (step.shown())
                  TextButton(
                    key: Key('story-work-change $index'),
                    onPressed: work.starting || work.tasks.isNotEmpty ? null : () => setState(() => _index = index),
                    child: const Text('Change'),
                  ),
              ],
            ),
            for (final line in step.summary()) Text(line),
            const SizedBox(height: Space.small),
          ],
        if (proposal != null && !_parts.analyzes)
          ExpansionTile(
            // Short enough for one line on a narrow window, where the dialog cuts a tile's second line off.
            title: const Text('The agent’s work order'),
            children: [
              SelectableText(
                planningShown(proposal.repositories.map((repo) => repo.workOrder).join('\n\n')),
                key: const Key('story-work-order'),
              ),
            ],
          ),
        if (work.problem case final problem?) Text(problem, key: const Key('story-work-error')),
        for (final task in work.tasks) ...[
          Text(
            _said(
              '${task.order.repository} · ${planningRoleText(task.order.role, readLanded: task.order.readLanded)}'
              ' · ${task.order.issues.join(', ')}',
            ),
            key: Key('story-work-ordered ${task.order.offer}'),
          ),
          if (task.problem case final problem?)
            Text(_said(problem, multiline: true))
          else
            Text(_said(_startWords(task.start)), key: Key('story-work-task-start ${task.order.offer}')),
        ],
      ],
    );
  }
}

/// The most tasks: the proposal, which follows the steps before it until the person types a number, with its parts
/// under it.
class _TasksField extends StatefulWidget {
  const _TasksField({required this.work, required this.enabled});

  final StoryWork work;
  final bool enabled;

  @override
  State<_TasksField> createState() => _TasksFieldState();
}

class _TasksFieldState extends State<_TasksField> {
  late final _typed = TextEditingController(text: _shown);

  String get _shown =>
      widget.work.tasksText.isNotEmpty ? widget.work.tasksText : widget.work.tasksProposed?.tasks.toString() ?? '';

  @override
  void didUpdateWidget(_TasksField old) {
    super.didUpdateWidget(old);
    // Until the person types a number, the field shows the proposal as the steps before it change it.
    if (widget.work.tasksText.isEmpty && _typed.text != _shown) _typed.text = _shown;
  }

  @override
  void dispose() {
    _typed.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => TextField(
    key: const Key('story-work-tasks'),
    controller: _typed,
    keyboardType: TextInputType.number,
    enabled: widget.enabled,
    decoration: InputDecoration(
      border: const OutlineInputBorder(),
      helperText: widget.work.tasksProposed?.words,
      helperMaxLines: 6,
    ),
    onChanged: widget.work.setTasks,
  );
}

/// How the planner's start of a task stands, in words.
String _startWords(StartedTask start) => switch (start) {
  StartedTask(state: StartedTaskState.started, :final container, :final machine) =>
    'Started in ${container ?? 'a container'}${machine == null ? '' : ' on $machine'}',
  StartedTask(state: StartedTaskState.starting) => 'Starting',
  StartedTask(state: StartedTaskState.waiting, :final waitsOn) => switch (waitsOn) {
    StartedTaskWaitsOn.vaultLocked => 'Waiting: the Porelo-Vault is locked',
    StartedTaskWaitsOn.startsHeld => 'Waiting: Porelo holds the starts on this machine',
    StartedTaskWaitsOn.noCertifiedKey => 'Waiting for your release',
    StartedTaskWaitsOn.notReleased => 'Waiting: its repository is not released',
    StartedTaskWaitsOn.conversationUnreachable => 'Waiting: the plan\'s chat cannot be reached',
    StartedTaskWaitsOn.functionNotOffered => 'Waiting: this machine\'s Porelo does not offer ${start.missingFunctions}',
    StartedTaskWaitsOn.memoryShort =>
      'Waiting: too little of your memory on the host is free; the planner tries again by itself',
    StartedTaskWaitsOn.signInNeeded =>
      'Waiting: ${planningShown(start.signInAgent!, multiline: false)} is not signed in on this machine; it starts by '
          'itself after the sign-in',
    _ => 'Waiting',
  },
  _ => 'Not started',
};

/// The effort a task starts with, typed, for an agent whose efforts the window does not know; empty is none.
Widget _effortField({
  required Key key,
  required String? value,
  required String? chosenBy,
  required bool enabled,
  required ValueChanged<String> onChanged,
}) => TextFormField(
  key: key,
  initialValue: value,
  enabled: enabled,
  decoration: InputDecoration(
    labelText: 'Effort',
    hintText: 'none',
    border: const OutlineInputBorder(),
    helperText: [
      if (chosenBy != null && chosenBy.isNotEmpty) 'Proposed by ${planningShown(chosenBy)}.',
      'An agent that knows no effort starts without it.',
    ].join(' '),
    helperMaxLines: 4,
  ),
  onChanged: onChanged,
);

/// The effort a task starts with, chosen from those the agent lists, or the agent's default (empty).
Widget _effortList({
  required Key key,
  required String? value,
  required List<String> efforts,
  required String? proposed,
  required String? chosenBy,
  required bool enabled,
  required ValueChanged<String> onChanged,
}) => DropdownButtonFormField<String>(
  key: key,
  initialValue: value != null && efforts.contains(value) ? value : '',
  isExpanded: true,
  decoration: InputDecoration(
    labelText: 'Effort',
    border: const OutlineInputBorder(),
    helperText: chosenBy != null && chosenBy.isNotEmpty ? 'Proposed by ${planningShown(chosenBy)}.' : null,
    helperMaxLines: 4,
  ),
  items: [
    const DropdownMenuItem(value: '', child: Text('The agent’s default')),
    for (final effort in efforts)
      DropdownMenuItem(
        value: effort,
        child: Text(effort == proposed ? '${planningShown(effort)} (proposed)' : planningShown(effort)),
      ),
  ],
  onChanged: !enabled
      ? null
      : (value) {
          if (value != null) onChanged(value);
        },
);

/// A model typed as it is named, or chosen from the agent's models, or the one a proposal names.
class PlanningModelField extends StatefulWidget {
  /// Takes the input's key, what to do with a change and what to show around it; with [models], a list beside the
  /// input fills it.
  const PlanningModelField({
    required this.fieldKey,
    required this.onChanged,
    this.initialValue,
    this.help,
    this.hint = 'The default',
    this.enabled = true,
    this.models = const [],
    this.proposed,
    this.listKey,
    super.key,
  });

  /// The key of the actual text input.
  final Key fieldKey;

  /// The explicit model choice to retain.
  final ValueChanged<String> onChanged;

  /// The model proposed, kept by the form; a changed value replaces what the input holds.
  final String? initialValue;

  /// The provider's explanation of the proposal.
  final String? help;

  /// The words shown for an unfilled model.
  final String hint;

  /// Whether the captured source still accepts choices.
  final bool enabled;

  /// The models the agent lists, offered beside the input; none offers no list.
  final List<BlockModel> models;

  /// The model the proposal names, marked in the list.
  final String? proposed;

  /// The key of the list beside the input.
  final Key? listKey;

  @override
  State<PlanningModelField> createState() => _PlanningModelFieldState();
}

class _PlanningModelFieldState extends State<PlanningModelField> {
  late final _text = TextEditingController(text: widget.initialValue);

  @override
  void didUpdateWidget(PlanningModelField old) {
    super.didUpdateWidget(old);
    final value = widget.initialValue ?? '';
    // A value set from outside (another agent, a list) is shown; one that only trims what is typed is not.
    if (widget.initialValue != old.initialValue && value.trim() != _text.text.trim()) _text.text = value;
  }

  @override
  void dispose() {
    _text.dispose();
    super.dispose();
  }

  void _choose(String model) {
    _text.text = model;
    widget.onChanged(model);
  }

  @override
  Widget build(BuildContext context) => TextFormField(
    key: widget.fieldKey,
    controller: _text,
    decoration: InputDecoration(
      labelText: 'Model',
      hintText: widget.hint,
      border: const OutlineInputBorder(),
      helperText: widget.help,
      helperMaxLines: 4,
      suffixIcon: widget.models.isEmpty
          ? null
          : PopupMenuButton<String>(
              key: widget.listKey,
              enabled: widget.enabled,
              tooltip: 'The agent’s models',
              icon: const Icon(Icons.arrow_drop_down),
              onSelected: _choose,
              itemBuilder: (_) => [
                for (final model in widget.models)
                  PopupMenuItem(
                    value: model.id,
                    child: Text(
                      [planningShown(model.label ?? model.id), if (model.id == widget.proposed) '(proposed)'].join(' '),
                    ),
                  ),
              ],
            ),
    ),
    enabled: widget.enabled,
    onChanged: widget.onChanged,
  );
}

/// The model field's help: the proposal's words, then why the agent's models could not be listed.
String? _modelHelp(String? help, String? modelsWhy) {
  final words = [
    if (help != null && help.isNotEmpty) help,
    if (modelsWhy != null && modelsWhy.isNotEmpty) planningShown(modelsWhy, multiline: false),
  ];
  return words.isEmpty ? null : words.join(' ');
}

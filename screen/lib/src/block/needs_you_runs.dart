import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        AnalysisNeed,
        AnalysisStanding,
        IssueWork,
        PlanWork,
        PlanWorkTask,
        ProjectWorkNeed,
        ProjectWorkReply,
        StoryWork;

import '../board/planning_board.dart';
import '../plans/board_runs.dart';
import '../plans/deputy_answer.dart';
import '../plans/machine_plans.dart';
import '../plans/plan_keys.dart';
import '../plans/plan_read.dart';
import '../plans/planner_source.dart';
import '../plans/plans_place.dart';
import '../plans/project_work.dart';
import '../plans/run_attention.dart';
import '../plans/story_work.dart' hide StoryWork;
import '../plans/ui/plan_keys_notice.dart';
import '../plans/ui/story_work_attention.dart';
import '../shared/reading.dart';
import '../shared/ui/style.dart';
import 'needs_you.dart';
import 'seen_marks.dart';
import '../plans/run_models.dart';

/// A story's ended work, or an issue that waits for the person.
class NeedsYouWork extends NeedsYouPanel {
  /// Shows [row]; [onSeen] marks it seen.
  NeedsYouWork({
    required super.id,
    required super.machine,
    required super.provider,
    required super.since,
    required this.row,
    required this.onSeen,
  });

  /// What the board said.
  final PlanningAttention row;

  /// Marks it seen.
  final VoidCallback onSeen;

  @override
  String get project => row.project;

  @override
  String get words =>
      '${row.story.id} ${row.story.title} ${row.issue?.id ?? ''} ${row.ended?.reason ?? ''} ${row.project} $provider';

  @override
  BlockUrgency get urgency => switch ((row.issue, row.ended)) {
    (null, final ended?) when ended.finished == true && !ended.declaredStop => BlockUrgency.finishedWell,
    (null, _?) => BlockUrgency.finishedBadly,
    _ when row.answered => BlockUrgency.answered,
    _ => BlockUrgency.waiting,
  };

  @override
  String get title => planningShown(
    '${row.issue?.id ?? row.story.id} — ${row.issue?.title ?? row.story.title}'
    '${row.issue == null
        ? ': its work ended'
        : row.answered
        ? ' was answered by the deputy'
        : ' needs you'}',
    multiline: false,
  );

  @override
  Object get shown => (
    id,
    machine,
    since,
    title,
    urgency,
    identityHashCode(row.board),
    row.board.isDisposed,
    !row.board.isDisposed && row.board.live,
    row.revision,
    row.reason,
    row.report,
    row.answer,
    row.ended?.at,
    row.ended?.outcome,
    row.ended?.reason,
    row.issue?.state,
    row.issue?.attention,
    row.issue?.readingStopped,
    row.issue?.rounds,
  );

  @override
  Widget build(BuildContext context) => SingleChildScrollView(
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        StoryWorkAttentionView(row: row, machine: provider, resolved: false),
        Align(
          alignment: Alignment.centerLeft,
          child: TextButton(key: ValueKey('story-seen $id'), onPressed: onSeen, child: const Text('Seen')),
        ),
      ],
    ),
  );

  @override
  Widget? resolved(BuildContext context) => SingleChildScrollView(
    child: StoryWorkAttentionView(row: row, machine: provider, resolved: true),
  );
}

/// An item read from a hidden project's work; opening it selects its project before reading the story.
class NeedsYouProjectItem extends NeedsYouPanel {
  /// Shows the planner's item and opens its story through the window.
  NeedsYouProjectItem({
    required super.id,
    required super.machine,
    required super.provider,
    required super.since,
    required this.project,
    required this.item,
    this.refused,
    this.answer,
    required this.open,
  });

  @override
  final String project;

  /// The item the project's work names.
  final ProjectWorkNeed item;

  /// What the refused start of its task says, or null where the project's work names no refusal.
  final String? refused;

  /// The last answer of the plan's deputy, or null.
  final DeputyAnswer? answer;

  /// Why it waits, in words.
  String get _why => refused ?? planningReasonWords(item.reason ?? '');

  /// Whether the plan's deputy answered the item, so nothing waits for the person.
  bool get answered => answer?.left == false;

  /// Opens the item's story, or the issue of no story, on its own board.
  final VoidCallback open;

  /// Whether the item is an issue of no story, whose run stands under its own id.
  bool get _alone => item.story == item.issue;

  @override
  String get title =>
      planningShown('${item.issue} ${answered ? 'was answered by the deputy' : 'needs you'}', multiline: false);

  @override
  String get words => '${item.issue} ${item.story} $_why $project $provider';

  @override
  BlockUrgency get urgency => answered ? BlockUrgency.answered : BlockUrgency.waiting;

  @override
  Object get shown => (id, machine, since, title, item.story, item.reason, refused, answer);

  @override
  Widget build(BuildContext context) => SingleChildScrollView(
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(planningShown('${item.issue}${_alone ? '' : ' · ${item.story}'} · $project on $provider')),
        Text(answered ? answer!.asked : planningShown(_why)),
        if (answer case final answer?) ...[Text(answer.deed), Text(answer.why)],
        TextButton(onPressed: open, child: Text(_alone ? 'Open issue' : 'Open story')),
      ],
    ),
  );

  @override
  Widget? resolved(BuildContext context) => Text(planningShown('${item.issue} no longer needs you.'));
}

/// A running plan that asks the person once, for the whole plan: its issues wait for a release, or it reached a usage
/// bound of its own. Shown for the shown project and for the others alike.
class NeedsYouPlan extends NeedsYouPanel {
  /// Shows [asking] of the plan [name] in [project], read through [source] and released through [keys].
  NeedsYouPlan({
    required super.id,
    required super.machine,
    required super.provider,
    required super.since,
    required this.project,
    required this.asking,
    required this.name,
    required this.end,
    this.tokens,
    required this.source,
    required this.keys,
  });

  @override
  final String project;

  /// What the plan asks.
  final PlanAsking asking;

  /// The plan's name, or its id while the plans are not read.
  final String name;

  /// The plan's end, or null while the plans are not read.
  final DateTime? end;

  /// The plan's bound on tokens, or null while the plans are not read.
  final int? tokens;

  /// The planner the plan is read from.
  final PlannerSource source;

  /// Where a release is signed; null where the window signs none.
  final PlanKeys? keys;

  @override
  String get title => planningShown('Plan “$name” needs you', multiline: false);

  @override
  String get words => '$name ${asking.plan} $project $provider';

  @override
  BlockUrgency get urgency => BlockUrgency.waiting;

  @override
  Object get shown => (
    id,
    machine,
    since,
    title,
    end,
    asking.stock?.keysLeft,
    asking.stock?.keysWanted,
    asking.stock?.needsYou,
    Object.hashAll([for (final each in asking.stock?.releaseRepositories ?? const []) (each.repository, each.left)]),
    Object.hashAll([for (final each in asking.overBound?.reached ?? const []) (each.model, each.bound, each.used)]),
  );

  @override
  Widget build(BuildContext context) => SingleChildScrollView(
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(planningShown('Plan “$name” · $project on $provider')),
        if (asking.stock != null)
          PlanStockNotice(
            keys: keys,
            source: source,
            project: project,
            plan: asking.plan,
            name: name,
            end: end,
            tokens: tokens,
          ),
        if (asking.overBound case final over?)
          PlanOverBoundNotice(source: source, project: project, name: name, over: over),
      ],
    ),
  );

  @override
  Widget? resolved(BuildContext context) => Text(planningShown('Plan “$name” no longer needs you.'));
}

/// An analysis that asks the person: it is ready to be accepted, has a question, stopped or is not started. One row for
/// the whole analysis, whatever number of issues it analyzes.
class NeedsYouAnalysis extends NeedsYouPanel {
  /// Shows [need] of the stories [stories] names; [open] opens the analysis's page and [onSeen] marks the row seen.
  NeedsYouAnalysis({
    required super.id,
    required super.machine,
    required super.provider,
    required super.since,
    required this.project,
    required this.need,
    required this.stories,
    required this.open,
    required this.onSeen,
  });

  @override
  final String project;

  /// What the analysis asks for.
  final AnalysisNeed need;

  /// The stories it analyzes, each by its id and, where the board shows it, its title.
  final List<String> stories;

  /// Opens the analysis's page.
  final VoidCallback open;

  /// Marks the row seen, until the analysis asks for something else.
  final VoidCallback onSeen;

  String get _stories => stories.length == 1 ? stories.single : '${stories.length} stories';

  @override
  String get title => planningShown(
    'The analysis of $_stories ${switch (need.standing) {
      AnalysisStanding.ready => 'is ready to be accepted',
      AnalysisStanding.question => 'has a question for you',
      AnalysisStanding.stopped => 'stopped',
      AnalysisStanding.notStarted => 'is not started yet',
      _ => 'needs you',
    }}',
    multiline: false,
  );

  /// What is wanted, in words.
  String get _wanted => switch (need.standing) {
    AnalysisStanding.ready => 'Every agent has given its result. Read what they found and accept the analysis.',
    AnalysisStanding.question => 'The analysis has a question for you.',
    AnalysisStanding.stopped => 'The analysis stopped.',
    AnalysisStanding.notStarted => 'The analysis is not started yet.',
    _ => 'The analysis needs you.',
  };

  @override
  String get words => '${stories.join(' ')} $_wanted $project $provider';

  @override
  BlockUrgency get urgency => BlockUrgency.waiting;

  @override
  Object get shown => (id, machine, since, title);

  Widget _card(String state, [List<Widget> below = const []]) => Card(
    child: Padding(
      padding: const EdgeInsets.all(Space.normal),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        spacing: below.isEmpty ? 0 : Space.small,
        children: [
          Text(planningShown('$state · $project · $provider', multiline: false)),
          for (final story in stories) Text(planningShown(story, multiline: false)),
          ...below,
        ],
      ),
    ),
  );

  @override
  Widget build(BuildContext context) => SingleChildScrollView(
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        _card('Needs you', [
          Text(_wanted),
          FilledButton(key: ValueKey('analysis-open $id'), onPressed: open, child: const Text('Open analysis')),
        ]),
        Align(
          alignment: Alignment.centerLeft,
          child: TextButton(key: ValueKey('story-seen $id'), onPressed: onSeen, child: const Text('Seen')),
        ),
      ],
    ),
  );

  @override
  Widget? resolved(BuildContext context) => SingleChildScrollView(child: _card('Resolved'));
}

/// The runs that ended and the issues that wait for the person.
class NeedsYouRuns extends NeedsYou<NeedsYouPanel> {
  /// Follows the runs of [plans] and [marks].
  NeedsYouRuns(BlockHost host, this.plans, this.marks, {super.clock}) : super(host, plans.client, plans.boards, plans) {
    marks.addListener(changed);
    changed();
  }

  /// The runs and plans beside the boards.
  final MachinePlans plans;

  /// What the person marked seen.
  final SeenMarks marks;

  bool _forgetting = false;

  /// The plans read once more because a plan that asks was not among them; one still not found shows its id.
  final _plansAsked = <String>{};

  @override
  Iterable<NeedsYouPanel> said() sync* {
    for (final entry in [...plans.needsYou, ...plans.answered]) {
      final board = entry.attention.board;
      // The plan's name comes from the plans read, asked for once where they do not name it yet.
      final PlanningAttention(:report, :answer) = entry.attention;
      if (report != null && report.plan == null || answer != null && answer.plan == null) _askPlans(entry.id);
      yield NeedsYouWork(
        id: entry.id,
        machine: machineOf(entry.id, board),
        provider: entry.machine,
        since: sinceOf(entry.id, entry.attention.ended?.at),
        row: entry.attention,
        onSeen: () => _seen(entry.id, entry.machine, entry.attention),
      );
    }
    // A running plan that asks is one row, for the shown project and the others alike.
    for (final board in boards.sources) {
      final provider = boards.machineOf(board);
      for (final asking in plans.plansAsking(board)) {
        final id = 'plan $provider/${board.project}/${asking.plan}';
        final summary = plans.plans.list?.plans
            .where((each) => each.project == board.project && each.id == asking.plan)
            .firstOrNull;
        // Its name and end come from the plans read, asked for once where they do not name it yet.
        if (summary == null) _askPlans(asking.plan);
        yield NeedsYouPlan(
          id: id,
          machine: machineOf(id, board),
          provider: provider,
          since: sinceOf(id),
          project: board.project,
          asking: asking,
          name: summary?.title ?? asking.plan,
          end: summary?.endsAt,
          tokens: summary?.bounds.tokens,
          source: board.runs.planner,
          keys: plans.keys,
        );
      }
    }
    // An analysis that asks is one row too, in a project not shown while its listed count says anything waits there.
    for (final board in boards.sources) {
      if (!board.live && boards.entryOf(board)?.needsYou == 0) continue;
      final provider = boards.machineOf(board);
      for (final asking in plans.analysesAsking(board)) {
        final need = asking.analysis!;
        final id = 'analysis $provider/${board.project}/${need.analysis}';
        if (plans.analysisSeen(board, need)) continue;
        yield NeedsYouAnalysis(
          id: id,
          machine: machineOf(id, board),
          provider: provider,
          since: sinceOf(id, asking.since),
          project: board.project,
          need: need,
          stories: [
            for (final story in need.stories)
              switch (board.stories.where((each) => each.id == story).firstOrNull?.title) {
                final title? when title.isNotEmpty => '$story — $title',
                _ => story,
              },
          ],
          open: () => host.go(
            BlockPlace(
              machine: machineOf(id, board),
              place: PlansPlace(
                project: board.project,
                source: boards.sourceOf(board),
                view: PlansView.analysis,
                plan: plans.planOfAnalysis(board, need.analysis),
                analysis: need.analysis,
              ).written,
            ),
          ),
          onSeen: () {
            host.log(BlockLogLevel.info, planningShown('Needs you: put away $id', multiline: false));
            unawaited(_putAway(board, need));
          },
        );
      }
    }
    // A project not shown has the items its work read names, those that wait only while its listed count says any.
    for (final board in boards.sources) {
      if (board.live) continue;
      final work = plans.workOf(board)?.value;
      if (work is! ProjectWorkKnown) continue;
      final provider = boards.machineOf(board);
      final waits = boards.entryOf(board)?.needsYou != 0;
      for (final (item, answer) in _items(board, provider, work.read, waits: waits)) {
        final id = 'reading $provider/${board.project}/${item.issue}';
        if (answer != null && answer.plan == null) _askPlans(id);
        yield NeedsYouProjectItem(
          id: id,
          machine: machineOf(id, board),
          provider: provider,
          since: sinceOf(id),
          project: board.project,
          item: item,
          refused: _refusedWords(board, work.read, item),
          answer: answer,
          open: () => host.go(
            BlockPlace(
              machine: machineOf(id, board),
              place: PlansPlace(
                project: board.project,
                source: boards.sourceOf(board),
                // An issue of no story has its run under its own id, which no story of the board has.
                story: item.story == item.issue ? '' : item.story ?? '',
                issue: item.issue,
              ).written,
            ),
          ),
        );
      }
    }
  }

  /// The items [read] names of [board], a project not shown: where it [waits], those that wait for the person, each
  /// with the answer that left it to them; then each issue a plan's deputy answered and the person did not mark seen.
  Iterable<(ProjectWorkNeed, DeputyAnswer?)> _items(
    ProjectBoard board,
    String provider,
    ProjectWorkReply read, {
    required bool waits,
  }) sync* {
    final told = {for (final issue in read.issues ?? const <IssueWork>[]) issue.issue: issue};
    DeputyAnswer? answerTo(String issue, {PlanWork? work}) => switch (told[issue]?.answered) {
      final answered? => DeputyAnswer.of(answered, issue: issue, work: work, planNamed: board.runs.planNamed),
      null => null,
    };
    if (waits) {
      for (final item in read.needsYou) {
        final issue = item.issue;
        // An analysis that asks names no issue and has a row of its own.
        if (issue == null) continue;
        final answer = answerTo(issue);
        yield (item, answer?.left == true ? answer : null);
      }
    }
    final asking = {for (final item in read.needsYou) item.issue};
    for (final IssueWork(:issue, :needsYou, :readingStopped) in told.values) {
      if (needsYou || readingStopped || asking.contains(issue)) continue;
      final story = (read.stories ?? const <StoryWork>[])
          .where((each) => each.work.issues.any((step) => step.issue == issue))
          .firstOrNull;
      final answer = answerTo(issue, work: story?.work);
      if (answer == null || answer.left) continue;
      if (marks.putAwaySeen(answer.putAway(machine: provider, project: board.project, issue: issue))) continue;
      yield (
        ProjectWorkNeed(
          issue: issue,
          story: story?.story ?? issue,
          reason: answer.told.askedFor,
          since: answer.told.at,
        ),
        answer,
      );
    }
  }

  /// What the start Porelo refused for [item] says, from the same [read] of [board]'s work; null where it names none.
  String? _refusedWords(ProjectBoard board, ProjectWorkReply read, ProjectWorkNeed item) {
    if (item.reason != 'START_REFUSED') return null;
    final refusal = (read.stories ?? const <StoryWork>[])
        .where((each) => each.story == item.story)
        .expand((each) => each.work.issues)
        .where((each) => each.issue == item.issue)
        .firstOrNull
        ?.startRefusal;
    return refusal == null ? null : board.runs.refusedStartWords(refusal);
  }

  /// Reads the plans once for the row [id], whose plan they do not name yet.
  void _askPlans(String id) {
    if (!plans.plans.reading && _plansAsked.add(id)) scheduleMicrotask(plans.plans.read);
  }

  @override
  void changed() {
    super.changed();
    _forget();
  }

  @override
  void ended(NeedsYouPanel old) {
    // The window's own line names the row's title alone; the planner's code says why it stood.
    if (old case NeedsYouWork(row: PlanningAttention(:final reason))) {
      host.log(BlockLogLevel.info, planningShown('Needs you: resolved ${old.id}: $reason', multiline: false));
    }
  }

  @override
  bool over(NeedsYouPanel old, ProjectBoard? board) {
    if (old is NeedsYouWork && _marked(old.provider, old.row)) return true;
    // A plan's row stands while its project's work read names it.
    if (old is NeedsYouPlan) return board == null || plans.workOf(board)?.value is ProjectWorkKnown;
    if (old is NeedsYouAnalysis && board != null && plans.analysisSeen(board, old.need)) {
      return true;
    }
    // A project not shown answers for its items by its listed count and its work read, not by a board it no longer
    // reads.
    if (board == null || board.live || old is NeedsYouWork && old.row.issue == null) return false;
    // A count that fell may be the deputy's answer, which only the work tells, so the row stands until it is read.
    if (plans.workBehind(board)) return false;
    final answered = switch (old) {
      NeedsYouWork(:final row) => row.answered,
      NeedsYouProjectItem(:final answered) => answered,
      _ => false,
    };
    return !answered && boards.entryOf(board)?.needsYou == 0 || plans.workOf(board)?.value is ProjectWorkKnown;
  }

  /// A story's end is unread while its work cannot be read.
  @override
  bool unread(NeedsYouPanel old, ProjectBoard board) {
    if (old is! NeedsYouWork) return false;
    final stories = old.row.alone ? board.runs.alone : board.stories;
    final story = stories.where((each) => each.id == old.row.story.id).firstOrNull;
    return story != null && !board.runs.endedCurrent(story);
  }

  bool _marked(String provider, PlanningAttention row) => switch ((row.endOn(provider), row.putAwayOn(provider))) {
    (final end?, _) => marks.endSeen(end),
    (_, final reading?) => marks.putAwaySeen(reading),
    _ => false,
  };

  void _seen(String id, String provider, PlanningAttention row) {
    // What a person put away may be looked for later; never a text a task or a person wrote.
    host.log(BlockLogLevel.info, planningShown('Needs you: put away $id', multiline: false));
    if (row.endOn(provider) case final end?) {
      marks.markEnd(end);
    } else if (row.putAwayOn(provider) case final reading?) {
      marks.markReading(reading);
    }
  }

  /// Drops each mark that no longer hides anything, after this round of changes, since dropping one tells the boards.
  void _forget() {
    if (_forgetting || marks.ends.isEmpty && marks.readings.isEmpty) return;
    _forgetting = true;
    scheduleMicrotask(() {
      _forgetting = false;
      if (disposed) return;
      marks.forget(end: _endGone(), reading: _readingGone());
    });
  }

  /// Every row the boards say, those marked seen too: what a mark is judged gone against.
  Iterable<(String, PlanningAttention)> get _said sync* {
    for (final board in boards.sources) {
      for (final row in [...board.runs.attention, ...board.runs.answered]) {
        yield (boards.machineOf(board), row);
      }
      for (final story in [...board.stories, ...board.runs.alone]) {
        // An end is told by the work as long as its task is listed, also while a deputy's answer keeps its row away.
        for (final task in board.runs.workOf(story)?.tasks ?? const <PlanWorkTask>[]) {
          if (task.ended case final ended?) {
            yield (boards.machineOf(board), PlanningAttention(board, story, ended: ended));
          }
        }
      }
    }
  }

  /// The provider and project of each board read whole: live, complete, and every story's work read.
  Set<(String, String)> get _readWhole => {
    for (final board in boards.sources)
      if (board.live &&
          board.snapshot?.complete == true &&
          [...board.stories, ...board.runs.alone].every(board.runs.endedCurrent))
        (boards.machineOf(board), board.project),
  };

  bool Function(PlanningStoryEnd) _endGone() {
    final said = {for (final (provider, row) in _said) ?row.endOn(provider)};
    final whole = _readWhole;
    final gone = _placeGone();
    return (mark) =>
        gone(mark.machine, mark.project) || !said.contains(mark) && whole.contains((mark.machine, mark.project));
  }

  /// Puts the row of [need] away for what it asks for now.
  Future<void> _putAway(ProjectBoard board, AnalysisNeed need) async {
    for (final mark in await plans.marksToPutAway(board, need) ?? const <PlanningPutAway>[]) {
      marks.markReading(mark);
    }
  }

  /// Whether a row put away hides nothing any more: its board, read whole, says it no longer or otherwise; no machine
  /// lists its project, each having answered with its whole list; or its provider is neither a machine nor a provider
  /// any more. What cannot be read now keeps it.
  bool Function(PlanningPutAway) _readingGone() {
    final said = {
      for (final (provider, row) in _said) ?row.putAwayOn(provider),
      for (final board in boards.sources)
        for (final asking in plans.analysesAsking(board)) ...?plans.marksOfAnalysis(board, asking.analysis!),
    };
    // The marks of an analysis whose questions are not read yet, as after a restart, are not over.
    final unread = {
      for (final board in boards.sources)
        for (final asking in plans.analysesAsking(board))
          if (plans.marksOfAnalysis(board, asking.analysis!) == null)
            (boards.machineOf(board), board.project, MachinePlans.issueOfAnalysis(asking.analysis!.analysis)),
    };
    final whole = _readWhole;
    final gone = _placeGone();
    return (mark) =>
        gone(mark.machine, mark.project) ||
        whole.contains((mark.machine, mark.project)) &&
            !said.contains(mark) &&
            !unread.contains((mark.machine, mark.project, mark.issue));
  }

  /// Whether a mark's provider or its project is gone, once the machines, or their lists, are read.
  bool Function(String provider, String project) _placeGone() {
    final machines = host.machines.value;
    final listed = machines.isNotEmpty && machines.every((each) => each.reached && each.projects != null)
        ? {
            for (final machine in machines)
              for (final project in machine.projects!) project.name,
          }
        : null;
    final providers = client.providers;
    final known = providers.isEmpty || machines.isEmpty
        ? null
        : {
            for (final machine in machines) machine.name,
            for (final provider in providers) provider.name,
            for (final board in boards.sources) boards.machineOf(board),
          };
    return (provider, project) =>
        known != null && !known.contains(provider) || listed != null && !listed.contains(project);
  }

  @override
  void dispose() {
    if (!disposed) marks.removeListener(changed);
    super.dispose();
  }
}

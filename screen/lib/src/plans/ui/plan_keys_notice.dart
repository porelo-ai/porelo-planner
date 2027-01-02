import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanBoundReached, PlanOverBound, PlanSeen, Story;

import '../board_runs.dart';
import '../run_attention.dart';
import '../plan_gantt.dart';
import '../plan_keys.dart';
import '../plan_read.dart';
import '../planner_source.dart';
import '../../board/planning_board.dart';
import '../../shared/client.dart';
import '../../shared/reading.dart';
import '../plan_release.dart';
import '../../board/story_issue_counts.dart';

/// What the screen says of the keys of one run with a stock of its own, as [PlanStockNotice] says it; nothing for a run
/// that draws from its plan's stock, whose keys are said once, for the plan.
class PlanKeysNotice extends StatelessWidget {
  /// Shows the release of [run] of [story] in [board]'s project.
  const PlanKeysNotice({required this.board, required this.run, required this.story, super.key});

  /// The board whose project the run belongs to.
  final ProjectBoard board;

  /// The planner's id of the run.
  final String run;

  /// The story the run works.
  final Story story;

  @override
  Widget build(BuildContext context) {
    final keys = board.runs.keys;
    if (keys == null) return const SizedBox.shrink();
    final (source, project) = (board.runs.planner, board.project);
    return ListenableBuilder(
      listenable: keys,
      builder: (context, _) {
        if (keys.stockOf(source, project, run) != run) return const SizedBox.shrink();
        final read = keys.keysOf(source, project, run);
        final plan = keys.planOf(source, project, run);
        final waiting = read?.waiting ?? false;
        // A repository missing is named alone, where the tasks released are not all started.
        final missing = read?.short.length == 1 && !(read!.keysLeft! < read.keysWanted!) ? read.short.single : null;
        return Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (plan != null) ReleaseProgress(plan),
            if (waiting) ...[
              Text(
                releaseReasonWords(board, run, missing == null ? 'NO_CERTIFIED_KEY' : 'NOT_RELEASED', story: story),
                key: const Key('plan-keys-waiting'),
              ),
              PlanReleaseMore(
                board: board,
                run: run,
                story: story,
                reason: missing == null ? 'NO_CERTIFIED_KEY' : 'NOT_RELEASED',
              ),
            ],
          ],
        );
      },
    );
  }
}

/// How the window's release of a stock goes: under way with its steps, or refused with the window's words; nothing
/// once it ended.
class ReleaseProgress extends StatelessWidget {
  /// Shows the release of [plan].
  const ReleaseProgress(this.plan, {super.key});

  /// What the screen keeps of the stock.
  final PlanKeysState plan;

  @override
  Widget build(BuildContext context) {
    if (plan.certifying) {
      return Text(switch (plan.progress) {
        (final done, final count) => 'Released $done of $count tasks',
        null => 'Releasing…',
      }, key: const Key('plan-keys-certifying'));
    }
    if (plan.refusal case final refusal?) {
      return Text(
        'Not released: $refusal',
        key: const Key('plan-keys-refusal'),
        style: TextStyle(color: Theme.of(context).colorScheme.error),
      );
    }
    return const SizedBox.shrink();
  }
}

/// What a running plan whose issues wait for a release asks of the person, the same on the plan's row and in Needs
/// you: why it waits, the sentence of what more is released, and its button; and how the window's release goes, or
/// its words where it refused. The plan's [name] and [end] are its own, as the planner names them: no dialog asks for
/// the end.
///
/// It draws nothing where the window releases nothing, where the planner named no stock of the plan, or where nothing
/// of the plan waits and no release of it is under way or refused.
class PlanStockNotice extends StatelessWidget {
  /// Shows what the running [plan] in [project] of [source] asks.
  const PlanStockNotice({
    required this.keys,
    required this.source,
    required this.project,
    required this.plan,
    required this.name,
    required this.end,
    this.tokens,
    this.padding = EdgeInsets.zero,
    super.key,
  });

  /// Where the release is signed; null where the window signs none.
  final PlanKeys? keys;

  /// The planner the plan is read from, or null where none is reached.
  final PlannerSource? source;

  /// The project the plan belongs to.
  final String project;

  /// The plan's id.
  final String plan;

  /// The plan's name, or its id where it has none.
  final String name;

  /// The plan's end, which a release of it holds until; null where the planner did not say.
  final DateTime? end;

  /// The plan's bound on tokens, which the sentence names and the window does not sign; null where the planner did
  /// not say.
  final int? tokens;

  /// The room around what is shown; none is taken where nothing is.
  final EdgeInsets padding;

  @override
  Widget build(BuildContext context) {
    final (keys, source) = (this.keys, this.source);
    if (keys == null || source == null) return const SizedBox.shrink();
    return ListenableBuilder(
      listenable: keys,
      builder: (context, _) {
        final read = keys.keysOf(source, project, plan);
        final kept = keys.planOf(source, project, plan);
        final asks = read != null && (read.needsYou || read.waiting);
        if (!asks && kept?.refusal == null && kept?.certifying != true) return const SizedBox.shrink();
        // A repository missing is named alone, where the tasks released are not all started.
        final missing = read != null && !_usedUp(read) && read.short.length == 1 ? read.short.single.repository : null;
        final end = this.end;
        final release = end == null
            ? null
            : keys.releaseOf(
                source,
                project,
                plan,
                work: planWorkWords(name),
                until: end.toLocal(),
                repository: missing,
                tokens: tokens,
              );
        final busy = kept?.certifying == true;
        final endProblem = release == null ? null : keys.releaseEndProblem(release.until);
        return Padding(
          padding: padding,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              ?(kept == null ? null : ReleaseProgress(kept)),
              if (asks) ...[
                Text(
                  missing != null
                      ? '${releaseUnbroken(missing)} is not released for this plan'
                      : read.short.isEmpty
                      ? 'this plan has started all the tasks you released'
                      : [
                          for (final each in read.short)
                            '${releaseUnbroken(each.repository)} has started all its released tasks',
                        ].join('\n'),
                  key: const Key('plan-keys-waiting'),
                ),
                if (release == null)
                  const Text("The plan's end is not known, so nothing more can be released from here.")
                else if (missing != null) ...[
                  Text(
                    'Work on ${releaseUnbroken(release.work)} now also needs ${releaseUnbroken(missing)}.',
                    key: const Key('plan-release-needs'),
                  ),
                  Text(
                    'It may start at most ${release.tasks} task${release.tasks == 1 ? '' : 's'} there until '
                    '${planEndWords(release.until)}.',
                    key: const Key('plan-release-there'),
                  ),
                ] else ...[
                  Text(release.sentence(more: true, drawn: true), key: const Key('plan-release-sentence')),
                  for (final name in release.namesBelow) Text(releaseUnbroken(name)),
                ],
              ],
              // A refused or unanswered release is tried again from here, as a plan that waits is.
              if (release != null && (asks || kept?.refusal != null)) ...[
                Align(
                  alignment: Alignment.centerLeft,
                  child: TextButton(
                    key: const Key('plan-keys-more'),
                    onPressed: busy || endProblem != null
                        ? null
                        : () => keys.certifyMore(source: source, project: project, run: plan, release: release),
                    child: Text(missing == null ? 'Release' : 'Release ${releaseUnbroken(missing)}'),
                  ),
                ),
                ?(endProblem == null
                    ? null
                    : Text(
                        endProblem,
                        key: const Key('plan-keys-end-problem'),
                        style: TextStyle(color: Theme.of(context).colorScheme.error),
                      )),
              ],
            ],
          ),
        );
      },
    );
  }

  /// Whether the stock holds fewer keys than the plan's tasks want, whatever their repository.
  static bool _usedUp(PlanRunKeys read) =>
      read.keysLeft != null && read.keysWanted != null && read.keysLeft! < read.keysWanted!;
}

/// The words for a usage bound [reached] of plan [name]: the bound and, where it is a model's, the model; where the
/// tokens its tasks used are not known, that they could not be read.
String planBoundWords(String name, PlanBoundReached reached) {
  final bound =
      '${releaseTokenWords(reached.bound)} tokens'
      '${reached.model == null ? '' : ' for ${releaseClean(reached.model!)}'}';
  return reached.used == null
      ? 'The tokens the tasks of plan “${releaseClean(name)}” used could not be read, as when the model refuses every '
            'request, so it starts nothing more under its bound of $bound.'
      : 'Plan “${releaseClean(name)}” reached its bound of $bound, so it starts nothing more.';
}

/// What a running plan that reached a usage bound of its own asks of the person: the plan and the bound, and a button
/// to the running plan's dialog for its bounds, where the person can raise it. Tasks at work go on.
class PlanOverBoundNotice extends StatefulWidget {
  /// Shows [over] of plan [name] in [project] of [source].
  const PlanOverBoundNotice({
    required this.source,
    required this.project,
    required this.name,
    required this.over,
    super.key,
  });

  /// The planner the plan is read from.
  final PlannerSource source;

  /// The project the plan belongs to.
  final String project;

  /// The plan's name, or its id where it has none.
  final String name;

  /// The bounds the plan reached.
  final PlanOverBound over;

  @override
  State<PlanOverBoundNotice> createState() => _PlanOverBoundNoticeState();
}

class _PlanOverBoundNoticeState extends State<PlanOverBoundNotice> {
  bool _busy = false;
  String? _said;

  Future<void> _raise() async {
    setState(() {
      _busy = true;
      _said = null;
    });
    try {
      // The bounds dialog opens with the plan as the planner reads it now, and the change names that revision.
      final plan = await widget.source.readPlan(widget.project, plan: widget.over.plan);
      if (!mounted) return;
      final chosen = await askPlanInputs(
        context,
        end: plan.answer.endsAt,
        tokens: plan.answer.bounds.tokens,
        seen: PlanSeen(revision: plan.answer.revision),
      );
      if (chosen == null || chosen.isEmpty || !mounted) return;
      await widget.source.setPlanInputs(widget.project, widget.over.plan, chosen);
    } on PlanningRefusal catch (refusal) {
      if (mounted) setState(() => _said = planningShown(refusal.description, multiline: false));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      for (final reached in widget.over.reached)
        Text(planBoundWords(widget.name, reached), key: const Key('plan-over-bound')),
      ?(_said == null ? null : Text(_said!, style: TextStyle(color: Theme.of(context).colorScheme.error))),
      Align(
        alignment: Alignment.centerLeft,
        child: TextButton(
          key: const Key('plan-over-bound-raise'),
          onPressed: _busy ? null : _raise,
          child: const Text('Change its bounds'),
        ),
      ),
    ],
  );
}

/// Which of the three things Needs you says of a run's release.
enum ReleaseNeed {
  /// A repository its work needs is not released.
  missing,

  /// It started all the tasks released.
  allStarted,

  /// Nothing was released for it yet, as when the window was closed between the Start and the signing.
  nothing,
}

/// Which [ReleaseNeed] stands for [run] waiting for [reason]: a repository missing for `NOT_RELEASED`, else all
/// started once a release was seen for the run, by the planner or in this life of the window, else nothing released;
/// a release the window refused counts as none.
ReleaseNeed releaseNeedOf(PlanKeys keys, PlannerSource source, String project, String run, String reason) {
  if (reason == 'NOT_RELEASED') return ReleaseNeed.missing;
  final read = keys.keysOf(source, project, run);
  final plan = keys.planOf(source, project, run);
  return read?.lastReleaseEnd != null || (plan?.release != null && plan?.refusal == null) || plan?.certified != null
      ? ReleaseNeed.allStarted
      : ReleaseNeed.nothing;
}

/// The words for the work of [story]'s [run] after `Work on`: the issue's where the planner says the run serves one
/// issue alone, else the story's.
String releaseWorkOf(PlanKeys keys, PlannerSource source, String project, String run, Story story) {
  final issue = keys.keysOf(source, project, run)?.issue;
  if (issue == null) return storyWorkWords(story.title);
  return issueWorkWords(issue, story.issues.where((each) => each.id == issue).firstOrNull?.title ?? '');
}

/// The line under the story of a Needs you row whose work waits for a release, or null where the run draws on a
/// running plan's stock, which [PlanReleaseMore] names itself.
String releaseReasonWords(ProjectBoard board, String run, String reason, {required Story story}) {
  final keys = board.runs.keys;
  final (source, project) = (board.runs.planner, board.project);
  if (keys == null) return planningReasonWords(reason);
  if (keys.stockOf(source, project, run) != run) return 'the plan has started all the tasks you released';
  final what = keys.keysOf(source, project, run)?.issue == null ? 'this story' : 'this issue';
  final repository = releaseMissingOf(keys, source, project, run);
  return switch (releaseNeedOf(keys, source, project, run, reason)) {
    ReleaseNeed.missing =>
      '${repository == null ? 'its repository' : releaseUnbroken(repository)} is not released for $what',
    ReleaseNeed.allStarted => '$what has started all the tasks you released',
    ReleaseNeed.nothing => 'nothing is released for $what yet',
  };
}

/// The one repository [run] misses a release for, by the name the planner answers and Porelo knows, which
/// may differ from the board's; null where several or none are missing, so the whole list is released.
String? releaseMissingOf(PlanKeys keys, PlannerSource source, String project, String run) {
  final short = keys.keysOf(source, project, run)?.short;
  return short?.length == 1 ? short!.single.repository : null;
}

/// The release of an issue's work that waits for one, where a person looks at the issue: the sentence beside its
/// button, so reading and pressing stay one step. It fills the stock of the running plan the issue's run draws from,
/// else the run's own, and draws nothing where the window releases nothing.
class PlanReleaseMore extends StatelessWidget {
  /// Offers the release for [run] of [story] in [board]'s project, which waits for [reason], for
  /// the repository [releaseMissingOf] names where that one alone is missing.
  const PlanReleaseMore({required this.board, required this.run, required this.story, required this.reason, super.key});

  /// The board whose project the run belongs to.
  final ProjectBoard board;

  /// The planner's id of the run.
  final String run;

  /// The story the run works.
  final Story story;

  /// `NO_CERTIFIED_KEY` or `NOT_RELEASED`.
  final String reason;

  @override
  Widget build(BuildContext context) {
    final keys = board.runs.keys;
    if (keys == null) return const SizedBox.shrink();
    final (source, project) = (board.runs.planner, board.project);
    final minutes = storyMinutesLeft(story);
    return ListenableBuilder(
      listenable: keys,
      builder: (context, _) {
        final stock = keys.stockOf(source, project, run);
        final busy = keys.planOf(source, project, stock)?.certifying == true;
        // An issue of a running plan offers no release of its own: its plan asks once, for all of them.
        if (stock != run) return const SizedBox.shrink();
        final need = releaseNeedOf(keys, source, project, run, reason);
        final kept = keys.endOf(source, project, run);
        final named = need == ReleaseNeed.missing ? releaseMissingOf(keys, source, project, run) : null;
        // The sentence before the end is asked names it as `…`; the dialog asks it with the sentence.
        final release = keys.releaseOf(
          source,
          project,
          run,
          work: releaseWorkOf(keys, source, project, run, story),
          until: kept ?? DateTime.now(),
          repository: named,
        );
        final endShown = kept == null ? '…' : null;
        return Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (release != null)
              if (named != null) ...[
                Text(
                  'Work on ${releaseUnbroken(release.work)} now also needs ${releaseUnbroken(named)}.',
                  key: const Key('plan-release-needs'),
                ),
                Text(
                  'It may start at most ${release.tasks} task${release.tasks == 1 ? '' : 's'} there until '
                  '${endShown ?? '${planEndWords(release.until)}.'}',
                  key: const Key('plan-release-there'),
                ),
              ] else
                Text(
                  release.sentence(more: need == ReleaseNeed.allStarted, endShown: endShown, drawn: true),
                  key: const Key('plan-release-sentence'),
                ),
            for (final name in release?.namesBelow ?? const <String>[]) Text(releaseUnbroken(name)),
            Align(
              alignment: Alignment.centerLeft,
              child: TextButton(
                key: const Key('plan-certify-more'),
                onPressed: busy || release == null
                    ? null
                    : () => _release(context, keys, source, project, release, need, kept, minutes),
                child: Text(named == null ? 'Release' : 'Release ${releaseUnbroken(named)}'),
              ),
            ),
          ],
        );
      },
    );
  }

  /// Releases [release]: until the end kept while it lies ahead, else until the end the person writes in the dialog.
  Future<void> _release(
    BuildContext context,
    PlanKeys keys,
    PlannerSource source,
    String project,
    PlanRelease release,
    ReleaseNeed need,
    DateTime? kept,
    double? minutes,
  ) async {
    var end = kept;
    if (end == null) {
      final proposed = keys.proposedEnd(minutes);
      end = await showDialog<DateTime>(
        context: context,
        builder: (_) => _EndDialog(
          keys,
          proposed == null ? '' : planEndWords(proposed.toLocal()),
          sentence: (until) => release.sentence(more: need == ReleaseNeed.allStarted, endShown: until, drawn: true),
        ),
      );
    }
    if (end == null) return;
    await keys.certifyMore(
      source: source,
      project: project,
      run: run,
      release: PlanRelease(
        work: release.work,
        repositories: release.repositories,
        wholeProject: release.wholeProject,
        tasks: release.tasks,
        until: end,
      ),
    );
  }
}

/// Asks for the latest end of the keys certified more; it holds the field's text and lets it go when it closes.
class _EndDialog extends StatefulWidget {
  const _EndDialog(this.keys, this.proposed, {this.sentence});

  final PlanKeys keys;
  final String proposed;

  /// The sentence of what is released, with the end as typed; null for a plan of the page Plans.
  final String Function(String until)? sentence;

  @override
  State<_EndDialog> createState() => _EndDialogState();
}

class _EndDialogState extends State<_EndDialog> {
  late final TextEditingController _typed = TextEditingController(text: widget.proposed);

  @override
  void dispose() {
    _typed.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final keys = widget.keys;
    final end = planEndFrom(_typed.text);
    final sentence = widget.sentence;
    // A release holds no later than the window's latest end; a plan of the page Plans keeps its own check.
    String? check(DateTime? end) => sentence == null ? keys.endProblem(end) : keys.releaseEndProblem(end);
    final problem = _typed.text.trim().isEmpty
        ? null
        : end == null
        ? 'Write the latest end as year-month-day hour:minute.'
        : check(end);
    return AlertDialog(
      title: const Text('Release'),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (sentence != null)
            Text(sentence(end == null ? '…' : planEndWords(end)), key: const Key('plan-release-dialog-sentence')),
          TextField(
            key: const Key('plan-keys-end'),
            controller: _typed,
            autofocus: true,
            decoration: InputDecoration(
              labelText: 'Latest end',
              helperText: 'Year-month-day hour:minute, local time.',
              errorText: problem,
            ),
            onChanged: (_) => setState(() {}),
          ),
        ],
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('Cancel')),
        TextButton(
          key: const Key('plan-keys-certify'),
          onPressed: check(end) == null ? () => Navigator.of(context).pop(end) : null,
          child: const Text('Release'),
        ),
      ],
    );
  }
}

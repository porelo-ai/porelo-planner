import 'package:flutter/material.dart';

import '../board_runs.dart';
import '../run_attention.dart';
import '../plan_keys.dart';
import '../planner_source.dart';
import '../../board/planning_board.dart';
import '../../shared/reading.dart';
import '../plan_release.dart';
import '../../board/board_models.dart';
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
  final BoardStory story;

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
                releaseReasonWords(
                  board,
                  run,
                  missing == null ? 'NO_CERTIFIED_KEY' : 'NOT_RELEASED',
                  story: story,
                  repository: missing?.repository,
                ),
                key: const Key('plan-keys-waiting'),
              ),
              PlanReleaseMore(
                board: board,
                run: run,
                story: story,
                reason: missing == null ? 'NO_CERTIFIED_KEY' : 'NOT_RELEASED',
                repository: missing?.repository,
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

/// What the screen says of the keys of one stock: that its plan waits for more than are certified, with Certify more,
/// and the window's words where it refused to certify.
///
/// It draws nothing where the window certifies no keys, where the planner named no keys of the stock, or where the
/// keys stand as wanted.
class PlanStockNotice extends StatelessWidget {
  /// Shows the keys of [stock] in [project] of [source]; [proposed] answers the end Certify more proposes.
  const PlanStockNotice({
    required this.keys,
    required this.source,
    required this.project,
    required this.stock,
    required this.proposed,
    this.padding = EdgeInsets.zero,
    super.key,
  });

  /// Where the keys are certified; null where the window certifies none.
  final PlanKeys? keys;

  /// The planner the stock is read from, or null where none is reached.
  final PlannerSource? source;

  /// The project the stock belongs to.
  final String project;

  /// The id the stock is named by: a running plan's, or that of a run with its own.
  final String stock;

  /// The end proposed where none is kept.
  final Future<DateTime?> Function() proposed;

  /// The room around what is shown; none is taken where nothing is.
  final EdgeInsets padding;

  @override
  Widget build(BuildContext context) {
    final (keys, source) = (this.keys, this.source);
    if (keys == null || source == null) return const SizedBox.shrink();
    return ListenableBuilder(
      listenable: keys,
      builder: (context, _) {
        final read = keys.keysOf(source, project, stock);
        final plan = keys.planOf(source, project, stock);
        final waiting = keys.waiting(source, project, stock);
        if (!waiting && plan?.refusal == null && plan?.certifying != true) {
          return const SizedBox.shrink();
        }
        return Padding(
          padding: padding,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              ?(plan == null ? null : ReleaseProgress(plan)),
              if (waiting)
                Text(
                  'The plan has started all the tasks you released (${read!.keysLeft} left of ${read.keysWanted} '
                  'wanted).',
                  key: const Key('plan-keys-waiting'),
                ),
              // A refused or unanswered certify is tried again from here, as a plan that waits is.
              if (waiting || plan?.refusal != null && read != null) ...[
                Align(
                  alignment: Alignment.centerLeft,
                  child: TextButton(
                    key: const Key('plan-keys-more'),
                    onPressed: plan?.certifying == true
                        ? null
                        : () => planCertifyMore(context, keys, source, project, stock, proposed: proposed),
                    child: const Text('Release'),
                  ),
                ),
              ],
            ],
          ),
        );
      },
    );
  }
}

/// Certifies more keys for [stock] as the person asks: until the end the plan was released with while it lies ahead,
/// else until an end the person writes, where the one [proposed] answers stands first.
Future<void> planCertifyMore(
  BuildContext context,
  PlanKeys keys,
  PlannerSource source,
  String project,
  String stock, {
  required Future<DateTime?> Function() proposed,
}) async {
  // The end the plan was released with stands while it lies ahead; after a restart or past it, the person sets it.
  var end = keys.endOf(source, project, stock);
  if (end == null) {
    final words = switch (await proposed()) {
      final end? => planEndWords(end.toLocal()),
      null => '',
    };
    if (!context.mounted) return;
    end = await showDialog<DateTime>(context: context, builder: (_) => _EndDialog(keys, words));
  }
  if (end == null) return;
  await keys.certifyMore(source: source, project: project, run: stock, until: end);
}

/// The end of the running [plan] of [project] as the planner lists it now, or null where it does not say.
Future<DateTime?> _planEnd(PlannerSource source, String project, String plan) async {
  try {
    final list = await source.readPlans();
    return list.plans.where((each) => each.project == project && each.id == plan).firstOrNull?.end;
  } on Object {
    // Without an end to propose, the person writes one.
    return null;
  }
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
String releaseWorkOf(PlanKeys keys, PlannerSource source, String project, String run, BoardStory story) {
  final issue = keys.keysOf(source, project, run)?.issue;
  if (issue == null) return storyWorkWords(story.title);
  return issueWorkWords(issue, story.issues.where((each) => each.id == issue).firstOrNull?.title ?? '');
}

/// The line under the story of a Needs you row whose work waits for a release, or null where the run draws on a
/// running plan's stock, which [PlanReleaseMore] names itself.
String releaseReasonWords(
  ProjectBoard board,
  String run,
  String reason, {
  required BoardStory story,
  String? repository,
}) {
  final keys = board.runs.keys;
  final (source, project) = (board.runs.planner, board.project);
  if (keys == null) return planningReasonWords(reason);
  if (keys.stockOf(source, project, run) != run) return 'the plan has started all the tasks you released';
  final what = keys.keysOf(source, project, run)?.issue == null ? 'this story' : 'this issue';
  return switch (releaseNeedOf(keys, source, project, run, reason)) {
    ReleaseNeed.missing =>
      '${repository == null ? 'its repository' : releaseUnbroken(repository)} is not released for $what',
    ReleaseNeed.allStarted => '$what has started all the tasks you released',
    ReleaseNeed.nothing => 'nothing is released for $what yet',
  };
}

/// The release of an issue's work that waits for one, where a person looks at the issue: the sentence beside its
/// button, so reading and pressing stay one step. It fills the stock of the running plan the issue's run draws from,
/// else the run's own, and draws nothing where the window releases nothing.
class PlanReleaseMore extends StatelessWidget {
  /// Offers the release for [run] of [story] in [board]'s project, which waits for [reason]; [repository] is the
  /// issue's, named where that one alone is missing.
  const PlanReleaseMore({
    required this.board,
    required this.run,
    required this.story,
    required this.reason,
    this.repository,
    super.key,
  });

  /// The board whose project the run belongs to.
  final ProjectBoard board;

  /// The planner's id of the run.
  final String run;

  /// The story the run works.
  final BoardStory story;

  /// `NO_CERTIFIED_KEY` or `NOT_RELEASED`.
  final String reason;

  /// The repository of the issue that waits.
  final String? repository;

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
        // A story of a running plan offers no release of its own: what is pressed fills the plan's stock.
        if (stock != run) {
          return Align(
            alignment: Alignment.centerLeft,
            child: TextButton(
              key: const Key('plan-certify-more'),
              onPressed: busy
                  ? null
                  : () => planCertifyMore(
                      context,
                      keys,
                      source,
                      project,
                      stock,
                      proposed: () => _planEnd(source, project, stock),
                    ),
              child: const Text('Release'),
            ),
          );
        }
        final need = releaseNeedOf(keys, source, project, run, reason);
        final kept = keys.endOf(source, project, run);
        final named = need == ReleaseNeed.missing ? repository : null;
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
      until: end,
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

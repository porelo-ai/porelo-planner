/// A plan's draft, by its id, as the planner's draft routes answer it: each open check with the ways the planner names
/// to settle it, the plan's picture as the planner placed it, an empty one too, its issues by story, with a group for
/// the issues of no story, and the release into a plan of its own with what became of each story's order.
///
/// The view computes no check and no placement: each change the person makes - issues added through the picker, a story or an issue
/// removed, a check settled by taking the issue it names in or leaving the checked one out - is sent to the planner
/// as the draft's issues, and the draft it answers is shown. Nothing of a draft runs, and removing an issue from it
/// leaves the board and the tracker as they are.
library;

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show Issue, PlanDraft, PlanDraftCheck, PlanDraftIssue, PlanDraftSettle, PlanReleased, Story;

import '../shared/client.dart';
import '../board/board_models.dart';
import 'plan_keys.dart';
import 'plan_draft.dart';
import 'plan_gantt.dart';
import 'draft_analysis.dart';
import 'plan_list.dart';
import 'plan_read.dart';
import 'plan_pick.dart';
import 'planner_source.dart';
import 'ui/plan_release_dialog.dart';
import 'ui/plan_keys_notice.dart';
import 'work_mode_words.dart';

/// The draft [plan] of [project], read and changed through [source].
class PlanDraftView extends StatefulWidget {
  const PlanDraftView({
    super.key,
    required this.source,
    required this.project,
    required this.plan,
    this.board,
    this.keys,
    this.now,
    this.openLink,
    this.onGone,
    this.onNeedsHomeserver,
    this.onShowPlan,
    this.draftAnalysis = const NoDraftAnalysis(),
    this.onOpenAnalysis,
  });

  final PlannerSource source;
  final String project;

  /// The draft's id.
  final String plan;

  /// The board the picker offers issues of and the issues' titles, states and dependencies are read from.
  final BoardSnapshot? board;

  /// Where the keys of the released plan are certified; null where the window certifies none.
  final PlanKeys? keys;

  /// The time the picture's now line marks; the clock's when absent.
  final DateTime Function()? now;

  /// Opens a story's or an issue's page on the tracker; without it no link is offered.
  final Future<void> Function(Uri link)? openLink;

  /// Called when the planner answers that [plan] is no draft, or none it keeps, and after the person deleted it.
  final VoidCallback? onGone;

  /// Called with the planner's refusal when it answers that the machine has no Matrix homeserver, which every plan
  /// needs.
  final void Function(PlanningRefusal refusal)? onNeedsHomeserver;

  /// Shows the project's plans after a release; without it the view offers no way there.
  final VoidCallback? onShowPlan;

  /// What the draft's answer says of its analysis.
  final DraftAnalysis draftAnalysis;

  /// Opens the draft's analysis by its id; without it the check that waits for the analysis offers no way there.
  final void Function(String analysis)? onOpenAnalysis;

  @override
  State<PlanDraftView> createState() => _PlanDraftViewState();
}

class _PlanDraftViewState extends State<PlanDraftView> {
  PlanDraft? _draft;

  /// Why the draft could not be read, while none was.
  PlanningRefusal? _failed;

  /// What the planner answered to the person's last change, or null.
  String? _said;

  /// The checks the planner named when it refused the release.
  List<PlanDraftCheck> _refusedChecks = const [];

  /// The plan the draft was released into, with its orders.
  PlanReleased? _released;

  bool _busy = false;

  /// Counts the draft's reads and the answers to the person's changes, so that a read an answer overtook is dropped.
  int _reads = 0;

  @override
  void initState() {
    super.initState();
    _read();
  }

  @override
  void didUpdateWidget(PlanDraftView old) {
    super.didUpdateWidget(old);
    if (old.plan != widget.plan || old.project != widget.project || !identical(old.source, widget.source)) {
      _draft = null;
      _failed = null;
      _said = null;
      _refusedChecks = const [];
      _released = null;
      _read();
    } else if (_released == null && !_busy && old.board?.revision != widget.board?.revision) {
      // A board read anew may have settled a check, or opened one: the planner judges the draft on it.
      _read();
    }
  }

  Future<void> _read() async {
    final plan = widget.plan;
    final read = ++_reads;
    try {
      final draft = await widget.source.readDraft(widget.project, plan);
      if (!mounted || plan != widget.plan || read != _reads) return;
      setState(() {
        _draft = draft;
        _failed = null;
      });
    } on PlanningRefusal catch (refusal) {
      if (!mounted || plan != widget.plan) return;
      if (refusal.name == 'NoPlan' && _released == null) {
        widget.onGone?.call();
        return;
      }
      if (widget.onNeedsHomeserver case final missing? when refusal.plansNeedHomeserver) {
        missing(refusal);
        return;
      }
      setState(() => _failed = refusal);
    } on PlanningUnsupported {
      if (mounted && plan == widget.plan) widget.onGone?.call();
    }
  }

  /// Sends [issues] as the draft's issues on the revision seen, with the work mode the person chose for each story and
  /// issue of no story they still name and [chosen] beside them, and shows the draft the planner answers; a draft
  /// changed since, or a mode the rules no longer take, is read anew, and every refusal is said. A story or issue of no story taken out
  /// sends no mode, so taken in again it has none.
  Future<void> _put(List<PlanDraftIssue> issues, {Map<String, String> chosen = const {}}) async {
    final draft = _draft;
    if (draft == null || _busy) return;
    final runs = {for (final issue in issues) issue.story ?? issue.issue};
    // Only the person's own choices and the one just made: a default is never sent, so it keeps following the rules.
    // A choice the rules no longer offer is not sent back, so the draft can still change; it takes the default then.
    final modes = {
      for (final each in draft.modes)
        if (runs.contains(each.run) && each.picked && each.offered.contains(each.chosen)) each.run: each.chosen,
      for (final MapEntry(key: run, value: mode) in chosen.entries)
        if (runs.contains(run)) run: mode,
    };
    setState(() {
      _busy = true;
      _said = null;
      _refusedChecks = const [];
    });
    try {
      final answer = await widget.source.putDraft(widget.project, draft.id, issues, draft.revision, modes: modes);
      _reads++;
      if (mounted) setState(() => _draft = answer);
    } on PlanningRefusal catch (refusal) {
      if (mounted) setState(() => _said = 'The draft was not changed: ${_why(refusal)}');
      // A mode refused as the rules changed since the read is read anew too, so the person chooses among those offered.
      if (refusal.name == 'PlanChanged' || refusal.name == 'InvalidSettings' || refusal.plansNeedHomeserver) {
        await _read();
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// The board's issues by their ids, those of a story and those of no story.
  Map<String, Issue> get _issues => {
    for (final story in widget.board?.stories ?? const <Story>[])
      for (final issue in story.issues) issue.id: issue,
    for (final issue in widget.board?.noStory ?? const <Issue>[]) issue.id: issue,
  };

  /// The story of the board that holds [issue] or its parent, or null.
  String? _storyOf(String issue) {
    final parent = _issues[issue]?.parent;
    for (final story in widget.board?.stories ?? const <Story>[]) {
      if (story.issues.any((each) => each.id == issue || each.id == parent)) return story.id;
    }
    return null;
  }

  /// The choice of [run]'s work mode, where its rule offers more than one; the mode chosen stays among the items even
  /// where the rules no longer offer it, so the person sees it.
  Widget? _mode(String run) {
    final modes = _draft?.modes.where((each) => each.run == run).firstOrNull;
    if (modes == null || modes.offered.length < 2) return null;
    return DropdownButton<String>(
      key: Key('plan-draft-mode $run'),
      value: modes.chosen,
      isDense: true,
      items: [
        for (final mode in {...modes.offered, modes.chosen})
          DropdownMenuItem(value: mode, child: Text(workModeName(mode))),
      ],
      onChanged: _busy || widget.board == null
          ? null
          : (mode) {
              final draft = _draft;
              if (mode == null || mode == modes.chosen || draft == null) return;
              _put(draft.issues, chosen: {run: mode});
            },
    );
  }

  Future<void> _add() async {
    final draft = _draft;
    if (draft == null) return;
    final candidates = planCandidates(widget.board, {for (final issue in draft.issues) issue.issue});
    final picked = await planPick(context, candidates, const {});
    if (picked == null || picked.isEmpty || !mounted) return;
    await _put([...draft.issues, ...planPicked(candidates, picked)]);
  }

  /// Removes [ids] from the draft: an issue with its sub-issues, and a sub-issue with the issue it is a step of. Where
  /// an issue left in the draft waits for one removed, the person is asked first.
  Future<void> _remove(Set<String> ids) async {
    final draft = _draft;
    if (draft == null) return;
    final issues = _issues;
    final held = {for (final issue in draft.issues) issue.issue};
    final taken = {
      ...ids,
      for (final id in ids)
        if (issues[id]?.parent case final parent? when held.contains(parent)) parent,
    };
    final gone = {
      ...taken,
      for (final issue in draft.issues)
        if (issues[issue.issue]?.parent case final parent? when taken.contains(parent)) issue.issue,
    };
    final waiting = [
      for (final issue in draft.issues)
        if (!gone.contains(issue.issue) && (issues[issue.issue]?.blockedBy ?? const <String>[]).any(gone.contains))
          issue.issue,
    ];
    if (waiting.isNotEmpty) {
      final sure = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          key: const Key('plan-draft-waiting'),
          title: const Text('An issue left in the draft waits for it'),
          content: Text(
            '${waiting.join(', ')} ${waiting.length == 1 ? 'waits' : 'wait'} for ${gone.join(', ')}. Removed, it '
            'leaves the draft with an open check until it is settled.',
          ),
          actions: [
            TextButton(
              key: const Key('plan-draft-keep'),
              onPressed: () => Navigator.pop(context, false),
              child: const Text('Keep it'),
            ),
            FilledButton(
              key: const Key('plan-draft-remove-anyway'),
              onPressed: () => Navigator.pop(context, true),
              child: const Text('Remove anyway'),
            ),
          ],
        ),
      );
      if (sure != true || !mounted) return;
    }
    await _put([
      for (final issue in draft.issues)
        if (!gone.contains(issue.issue)) issue,
    ]);
  }

  Future<void> _settle(PlanDraftCheck check, String settle) async {
    final draft = _draft;
    if (draft == null) return;
    switch (settle) {
      case PlanDraftSettle.takeIn:
        final names = check.names;
        if (names == null || draft.issues.any((issue) => issue.issue == names)) return;
        await _put([...draft.issues, PlanDraftIssue(issue: names, story: _storyOf(names))]);
      case PlanDraftSettle.leaveOut:
        await _remove({check.issue});
    }
  }

  /// Whether a release is being read or asked, so a second press opens no second dialog.
  bool _releasing = false;

  Future<void> _release() async {
    if (_releasing) return;
    _releasing = true;
    try {
      await _releaseOnce();
    } finally {
      _releasing = false;
    }
  }

  Future<void> _releaseOnce() async {
    final shown = _draft;
    if (shown == null || _busy) return;
    final (source, project, keys) = (widget.source, widget.project, widget.keys);
    // The dialog proposes from the draft as the planner reads it now, and the release names the revision read.
    final PlanDraft draft;
    try {
      draft = await source.readDraft(project, shown.id);
    } on PlanningRefusal catch (refusal) {
      if (mounted) setState(() => _said = 'The draft was not released: ${_why(refusal)}');
      return;
    }
    if (!mounted || _draft?.id != shown.id) return;
    // A draft with an open check opens no dialog: its checks stand on the page.
    if (!draft.releasable) return setState(() => _draft = draft);
    final asked = await askPlanRelease(context, keys: keys, project: project, draft: draft);
    // The view may show another draft by now; the one asked about is released only where it still stands.
    if (!mounted || asked == null || _draft?.id != draft.id || _busy) return;
    setState(() {
      _busy = true;
      _said = null;
      _refusedChecks = const [];
    });
    try {
      final released = await source.releasePlan(
        project,
        draft.id,
        draft.revision,
        end: asked.until,
        tokens: asked.tokens!,
      );
      if (keys != null) {
        unawaited(keys.planReleased(source: source, project: project, plan: released.plan.id, release: asked));
      }
      if (mounted) setState(() => _released = released);
    } on PlanningRefusal catch (refusal) {
      if (!mounted) return;
      setState(() {
        _said = 'The draft was not released: ${_why(refusal)}';
        _refusedChecks = planChecksOf(refusal);
      });
      await _read();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _delete() async {
    final draft = _draft;
    if (draft == null || _busy) return;
    final sure = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Delete the draft?'),
        content: const Text('Its issues stay on the board as they are; nothing of the draft ran.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(context, false), child: const Text('Keep it')),
          FilledButton(
            key: const Key('plan-draft-delete-sure'),
            onPressed: () => Navigator.pop(context, true),
            child: const Text('Delete'),
          ),
        ],
      ),
    );
    if (sure != true || !mounted) return;
    setState(() => _busy = true);
    try {
      await widget.source.deleteDraft(widget.project, draft.id, draft.revision);
      if (mounted) widget.onGone?.call();
    } on PlanningRefusal catch (refusal) {
      if (mounted) setState(() => _said = 'The draft was not deleted: ${_why(refusal)}');
      if (refusal.name == 'PlanChanged' || refusal.plansNeedHomeserver) await _read();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  static String _why(PlanningRefusal refusal) => refusal.description.isEmpty ? refusal.name : refusal.description;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final muted = theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final draft = _draft;
    if (draft == null) {
      return Center(
        child: switch (_failed) {
          final failed? => Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text('The draft could not be read: ${_why(failed)}', key: const Key('plan-draft-failed')),
              TextButton(onPressed: _read, child: const Text('Read again')),
            ],
          ),
          null => const CircularProgressIndicator(),
        },
      );
    }
    return LayoutBuilder(
      builder: (context, box) => _page(theme, muted, draft, narrow: box.maxWidth < PlanGantt.narrow),
    );
  }

  /// The draft's page; a [narrow] one lists the placed issues instead of drawing them.
  Widget _page(ThemeData theme, TextStyle? muted, PlanDraft draft, {required bool narrow}) {
    final released = _released;
    return SingleChildScrollView(
      key: const Key('plan-draft-view'),
      padding: const EdgeInsets.all(12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Wrap(
            spacing: 8,
            runSpacing: 4,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              Chip(
                key: const Key('plan-draft'),
                visualDensity: VisualDensity.compact,
                label: Text(released == null ? 'Draft' : 'Released'),
              ),
              Text(draft.title, key: const Key('plan-draft-title'), style: theme.textTheme.titleMedium),
            ],
          ),
          const SizedBox(height: 4),
          Text('Nothing of a draft runs until it is released; its issues stay on the board as they are.', style: muted),
          const SizedBox(height: 8),
          if (released != null)
            _releaseResult(theme, muted, released)
          else ...[
            Wrap(
              spacing: 8,
              runSpacing: 8,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                OutlinedButton.icon(
                  key: const Key('plan-draft-add'),
                  onPressed: _busy || widget.board == null ? null : _add,
                  icon: const Icon(Icons.playlist_add),
                  label: const Text('Add stories and issues'),
                ),
                if (draft.releasable)
                  FilledButton(
                    key: const Key('plan-draft-release'),
                    onPressed: _busy ? null : _release,
                    child: const Text('Release into a plan of its own'),
                  ),
                TextButton(
                  key: const Key('plan-draft-delete'),
                  onPressed: _busy ? null : _delete,
                  child: const Text('Delete the draft'),
                ),
              ],
            ),
            if (!draft.releasable)
              Padding(
                padding: const EdgeInsets.only(top: 8),
                child: Text(
                  draft.issues.isEmpty
                      ? 'Add issues to release the draft.'
                      : 'Settle each open check to release the draft.',
                  key: const Key('plan-draft-not-ready'),
                  style: muted,
                ),
              ),
            if (_said case final said?)
              Padding(
                padding: const EdgeInsets.only(top: 8),
                child: Text(
                  said,
                  key: const Key('plan-draft-words'),
                  style: muted?.copyWith(color: theme.colorScheme.error),
                ),
              ),
            for (final check in _refusedChecks)
              Text(check.words, key: Key('plan-draft-refused ${_checkKey(check)}'), style: muted),
            if (draft.checks.isNotEmpty) ...[
              const SizedBox(height: 16),
              Text('Open checks', style: theme.textTheme.titleSmall),
              for (final check in draft.checks) _check(theme, check, analysis: _analysisOf(draft, check)),
            ],
            const SizedBox(height: 16),
            Text('The plan as a release now would start it', style: theme.textTheme.titleSmall),
            // Read only: the planner takes an order, inputs and a name of a running plan alone.
            if (narrow)
              PlanList(plan: draft.picture)
            else
              PlanGantt(
                plan: draft.picture,
                now: (widget.now ?? () => DateTime.now().toUtc())(),
                onLink: widget.openLink,
              ),
            const SizedBox(height: 16),
            Text('Issues', style: theme.textTheme.titleSmall),
            if (draft.issues.isEmpty)
              Padding(
                padding: const EdgeInsets.only(top: 4),
                child: Text('The draft holds no issue yet.', key: const Key('plan-draft-empty'), style: muted),
              ),
            for (final (story, issues) in _groups(draft)) _group(theme, muted, story, issues),
          ],
        ],
      ),
    );
  }

  static String _checkKey(PlanDraftCheck check) => [check.issue, check.kind, ?check.names].join(' ');

  /// The analysis [check] waits for, where the answer names it and the page can open it; null otherwise.
  String? _analysisOf(PlanDraft draft, PlanDraftCheck check) =>
      widget.onOpenAnalysis != null && widget.draftAnalysis.waitsForAnalysis(check)
      ? widget.draftAnalysis.analysisOf(draft)
      : null;

  Widget _check(ThemeData theme, PlanDraftCheck check, {String? analysis}) => Padding(
    key: Key('plan-draft-check ${_checkKey(check)}'),
    padding: const EdgeInsets.only(top: 8),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(check.words),
        if (analysis != null)
          TextButton(
            key: const Key('plan-draft-open-analysis'),
            onPressed: () => widget.onOpenAnalysis?.call(analysis),
            child: const Text('Open analysis'),
          ),
        // A check settled outside the planner, as NO_PLAN_FIELD is, offers no way here.
        if (check.ways.isNotEmpty)
          Wrap(
            spacing: 8,
            children: [
              for (final settle in check.ways)
                TextButton(
                  key: Key('plan-draft-settle ${_checkKey(check)} $settle'),
                  // Each way reads the board: the story an issue is taken in with, and what waits for one left out.
                  onPressed: _busy || widget.board == null ? null : () => _settle(check, settle),
                  child: Text(switch (settle) {
                    PlanDraftSettle.takeIn => 'Take in ${check.names ?? 'the issue it names'}',
                    _ => 'Leave out ${check.issue}',
                  }),
                ),
            ],
          ),
      ],
    ),
  );

  /// The draft's issues by the story they are chosen with, in the order the draft first names each; the issues of no
  /// story in a group of their own, last.
  static List<(String?, List<PlanDraftIssue>)> _groups(PlanDraft draft) {
    final stories = <String, List<PlanDraftIssue>>{};
    final alone = <PlanDraftIssue>[];
    for (final issue in draft.issues) {
      if (issue.story case final story?) {
        stories.putIfAbsent(story, () => []).add(issue);
      } else {
        alone.add(issue);
      }
    }
    return [
      for (final MapEntry(key: story, value: issues) in stories.entries) (story, issues),
      if (alone.isNotEmpty) (null, alone),
    ];
  }

  Widget _group(ThemeData theme, TextStyle? muted, String? story, List<PlanDraftIssue> issues) {
    final board = _issues;
    final title = story == null ? null : widget.board?.stories.where((each) => each.id == story).firstOrNull?.title;
    final name = story ?? 'no story';
    return Padding(
      key: Key('plan-draft-group $name'),
      padding: const EdgeInsets.only(top: 8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  story == null ? 'No story' : [story, ?title].join('  '),
                  style: story == null
                      ? theme.textTheme.bodyMedium?.copyWith(fontStyle: FontStyle.italic)
                      : theme.textTheme.bodyMedium?.copyWith(fontWeight: FontWeight.w600),
                ),
              ),
              if (story != null) ?_mode(story),
              IconButton(
                key: Key('plan-draft-remove-story $name'),
                tooltip: story == null ? 'Remove the issues of no story' : 'Remove the story from the draft',
                onPressed: _busy || widget.board == null
                    ? null
                    : () => _remove({for (final issue in issues) issue.issue}),
                icon: const Icon(Icons.remove_circle_outline),
              ),
            ],
          ),
          for (final issue in issues)
            Padding(
              key: Key('plan-draft-issue ${issue.issue}'),
              padding: const EdgeInsets.only(left: 16),
              child: Row(
                children: [
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text([issue.issue, ?board[issue.issue]?.title].join('  ')),
                        Text(
                          [
                            if (board[issue.issue] case final known?) ...[
                              if (known.sizeName.isNotEmpty) known.sizeName,
                              known.state,
                              if (known.parent case final parent?) 'step of $parent',
                            ],
                          ].join(' · '),
                          style: muted,
                        ),
                      ],
                    ),
                  ),
                  if (story == null) ?_mode(issue.issue),
                  IconButton(
                    key: Key('plan-draft-remove ${issue.issue}'),
                    tooltip: 'Remove from the draft',
                    onPressed: _busy || widget.board == null ? null : () => _remove({issue.issue}),
                    icon: const Icon(Icons.close),
                  ),
                ],
              ),
            ),
        ],
      ),
    );
  }

  Widget _releaseResult(ThemeData theme, TextStyle? muted, PlanReleased released) => Column(
    key: const Key('plan-draft-released'),
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      Text(
        'Released into the plan ${released.plan.name ?? released.plan.id}, which runs beside the other plans.',
        key: const Key('plan-draft-released-words'),
      ),
      for (final order in released.orders)
        Padding(
          padding: const EdgeInsets.only(top: 6),
          child: Text(
            order.words,
            key: Key('plan-draft-order ${order.run}'),
            style: order.refused == null ? null : muted?.copyWith(color: theme.colorScheme.error),
          ),
        ),
      PlanStockNotice(
        keys: widget.keys,
        source: widget.source,
        project: widget.project,
        plan: released.plan.id,
        name: released.plan.name ?? released.plan.id,
        end: released.plan.endsAt,
        tokens: released.plan.bounds.tokens,
        padding: const EdgeInsets.only(top: 12),
      ),
      if (widget.onShowPlan case final show?)
        Padding(
          padding: const EdgeInsets.only(top: 12),
          child: Align(
            alignment: Alignment.centerLeft,
            child: OutlinedButton(
              key: const Key('plan-draft-show-plan'),
              onPressed: show,
              child: const Text('Show the plan'),
            ),
          ),
        ),
    ],
  );
}

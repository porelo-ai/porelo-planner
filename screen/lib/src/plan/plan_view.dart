/// The planning block's Plan view: the project's plan as the planner computed it, drawn as each agent's lane over
/// time, with the window's own issue and story views in a panel over the chart's right side.
///
/// The view reads the plan when it opens, when the board shows a change and when the person reads it again. It
/// computes no schedule: each change the person makes in the picture - a bar dragged, a story moved in the stories'
/// table, an issue or a story taken out, a lane's sub-agents, the WIP limit, the end or the usage - is sent to the
/// planner as the plan's order of its issues or as its inputs, and the planner's plan read anew. Issues the person
/// picks go into the project's draft, which the planner places as not analyzed and which is shown beside the plan and
/// released into a plan of its own; a planner that keeps no draft offers no picker. A planner that cannot be reached
/// leaves the last picture with the time it was read; an ended plan is drawn and marked so; a narrow window shows the
/// plan as a list, whole. On a computer with the minimal installation, which makes no plan, the view says so and names
/// the step to the full one instead.
library;

import 'package:flutter/material.dart';

import '../client.dart';
import '../hooks.dart';
import '../models.dart';
import '../planning_board.dart';
import '../planning_detail.dart';
import '../ui/planning_issue_view.dart';
import '../ui/planning_story_view.dart';
import 'plan_durations.dart';
import 'plan_events.dart';
import 'plan_gantt.dart';
import 'plan_pick.dart';
import 'plan_read.dart';
import 'plans_need_full.dart';

/// The plan of [board]'s project, read through its source.
class PlanningPlanView extends StatefulWidget {
  const PlanningPlanView({super.key, required this.board, this.now, this.openLink, this.host, this.provider = ''});

  final PlanningBoard board;

  /// The window; under the minimal installation it offers the machine's Installation entry only when it is a
  /// [PlanningMachinePage].
  final PlanningHost? host;

  /// The provider supplying the board, as the window's page is asked for it; none offers no way to the page.
  final String provider;

  /// The time the chart's now line marks; the clock's when absent.
  final DateTime Function()? now;

  /// Opens a story's or an issue's page on the tracker; without it no link is offered.
  final Future<void> Function(Uri link)? openLink;

  /// Below this width the plan is a list, not a chart.
  static const double narrow = 560;

  @override
  State<PlanningPlanView> createState() => _PlanningPlanViewState();
}

class _PlanningPlanViewState extends State<PlanningPlanView> {
  PlanRead? _plan;
  DateTime? _readAt;

  // The plan's events and each size's 80th percentile, read with the plan for the shifts and late marks, each on its
  // own; why either could not be read, shown beside the plan, which is drawn without what is missing.
  PlanEventList? _events;
  PlanDurations? _durations;
  String? _eventsFailed;
  String? _durationsFailed;

  /// Counts the reads of the events and durations, so an answer to an older one is dropped.
  int _extrasRead = 0;

  /// Why the last read failed: the project has no plan, or the planner did not answer.
  PlanningRefusal? _failed;
  bool _reading = false;

  /// Whether a read was asked for while one ran: the plan may have changed after that read was answered.
  bool _again = false;

  /// The board's revision the plan was last read at; a board read anew reads the plan anew.
  String? _boardSeen;

  /// Whether the window answered the last press of Open the installation that it does not list the board's machine.
  bool _installationNotOpened = false;

  /// The installation the board named when last seen; another one is shown at once and the plan read anew.
  PlanInstallation? _installationSeen;

  /// Whether a read waits for the board's first answer, which names the installation the plan may need.
  bool _waiting = false;

  /// Counts the times what was read was dropped, on entering or leaving the minimal installation or on another board,
  /// so an answer to a read asked before is dropped too.
  int _dropped = 0;

  // The project's draft as the planner answers it, null while there is none; whether the planner keeps drafts at all;
  // whether the picture shows the draft rather than the plan; and what became of the person's last draft change.
  PlanRead? _draft;
  bool _draftsOffered = false;
  bool _showDraft = false;
  String? _draftWords;

  // The opened bar's story and issue, shown in the panel over the chart's right side.
  PlanningDetail? _detail;
  String? _story;
  String? _issue;
  double _panelWidth = 560;
  bool _panelWhole = false;

  PlanningPlan? get _source => switch (widget.board.backend) {
    final PlanningPlan plan => plan,
    _ => null,
  };

  @override
  void initState() {
    super.initState();
    widget.board.addListener(_boardChanged);
    _boardSeen = widget.board.snapshot?.revision;
    _installationSeen = widget.board.snapshot?.installation;
    _read();
  }

  /// Drops the plan, its extras, its open detail and why it could not be read, and every answer still in flight.
  void _drop() {
    _dropped++;
    _extrasRead++;
    _plan = null;
    _readAt = null;
    _failed = null;
    _events = null;
    _durations = null;
    _eventsFailed = null;
    _durationsFailed = null;
    _detail?.dispose();
    _detail = null;
    _story = null;
    _issue = null;
    _panelWhole = false;
    _draft = null;
    _draftsOffered = false;
    _showDraft = false;
    _draftWords = null;
  }

  @override
  void didUpdateWidget(PlanningPlanView old) {
    super.didUpdateWidget(old);
    if (!identical(old.board, widget.board)) {
      old.board.removeListener(_boardChanged);
      widget.board.addListener(_boardChanged);
      // Nothing of the other board's plan stays: the new one is seen from its own revision and installation.
      _drop();
      _boardSeen = widget.board.snapshot?.revision;
      _installationSeen = widget.board.snapshot?.installation;
      _read();
    }
  }

  @override
  void dispose() {
    widget.board.removeListener(_boardChanged);
    _detail?.dispose();
    super.dispose();
  }

  /// A board read anew may have moved the plan: the plan is read anew once per revision, and once per installation
  /// the board names. Entering the minimal installation drops the plan and why it could not be read; leaving it reads
  /// the plan anew with nothing of before shown meanwhile.
  void _boardChanged() {
    final board = widget.board;
    final revision = board.snapshot?.revision;
    final installation = board.snapshot?.installation;
    final answered = _waiting && (board.snapshot != null || board.problem != null);
    if (!answered && revision == _boardSeen && installation == _installationSeen) return;
    final wasMinimal = _installationSeen?.plansNeedFull ?? false;
    _boardSeen = revision;
    _installationSeen = installation;
    if (wasMinimal != (installation?.plansNeedFull ?? false)) setState(_drop);
    _read();
  }

  /// The minimal installation the board or the planner's refusal of the plan names, under which no plan is drawn; a
  /// refusal the board does not back is answered once the board names the installation, or read again by the person.
  PlanInstallation? get _needsFull {
    if (widget.board.snapshot?.installation case final installation? when installation.plansNeedFull) {
      return installation;
    }
    return _failed?.installation;
  }

  /// Reads the plan's events whole and the durations, each on its own; an answer to a read a later one overtook is
  /// dropped.
  Future<void> _readExtras(PlanningPlan source, String plan) async {
    // The planner refuses the plan's events under the minimal installation, so none is asked.
    if (widget.board.snapshot?.plansNeedFull ?? false) return;
    final project = widget.board.project;
    final read = ++_extrasRead;
    String why(PlanningRefusal refusal) => refusal.description.isEmpty ? refusal.name : refusal.description;
    Future<void> events() async {
      try {
        final events = await planEventsAll((since) => source.readPlanEvents(project, plan, since: since));
        if (mounted && read == _extrasRead) {
          setState(() {
            _events = events;
            _eventsFailed = null;
          });
        }
      } on PlanningRefusal catch (refusal) {
        if (mounted && read == _extrasRead) {
          setState(() {
            _events = null;
            _eventsFailed = why(refusal);
          });
        }
      }
    }

    Future<void> durations() async {
      try {
        final durations = await source.readDurations(project);
        if (mounted && read == _extrasRead) {
          setState(() {
            _durations = durations;
            _durationsFailed = null;
          });
        }
      } on PlanningRefusal catch (refusal) {
        if (mounted && read == _extrasRead) {
          setState(() {
            _durations = null;
            _durationsFailed = why(refusal);
          });
        }
      }
    }

    await Future.wait([events(), durations()]);
  }

  Future<void> _read() async {
    final source = _source;
    if (source == null) return;
    final board = widget.board;
    // The board's first answer names the installation; until it comes, or fails, no plan route is asked.
    if (board.snapshot == null && board.problem == null) {
      _waiting = true;
      return;
    }
    _waiting = false;
    // The planner refuses every plan route under the minimal installation, so none is asked.
    if (board.snapshot?.plansNeedFull ?? false) return;
    if (_reading) {
      _again = true;
      return;
    }
    final dropped = _dropped;
    setState(() => _reading = true);
    try {
      final plan = await source.readPlan(board.project);
      if (mounted && dropped == _dropped) {
        setState(() {
          _plan = plan;
          _readAt = DateTime.now();
          _failed = null;
        });
        await _readExtras(source, plan.id);
        await _readDraft(source);
      }
    } on PlanningRefusal catch (refusal) {
      if (mounted && dropped == _dropped) {
        setState(() {
          _failed = refusal;
          // A plan the planner says is gone is no longer drawn; one it did not answer for stays with its time.
          if (refusal.name == 'NoPlan') _plan = null;
        });
        // A draft is made while no plan runs too.
        if (refusal.name == 'NoPlan') await _readDraft(source);
      }
    } on Object catch (error) {
      if (mounted && dropped == _dropped) {
        setState(() => _failed = PlanningRefusal('BadAnswer', const {}, 'The plan could not be read: $error'));
      }
    } finally {
      if (mounted) setState(() => _reading = false);
    }
    if (_again && mounted) {
      _again = false;
      await _read();
    }
  }

  Future<void> _rename(PlanRead plan, String name) async {
    final source = _source;
    if (source == null) return;
    final renamed = await source.renamePlan(widget.board.project, plan.id, name, plan.revision);
    if (!mounted) return;
    setState(() => _plan = plan.copy(name: renamed.name, revision: renamed.revision));
  }

  /// Sends [issues] as the order of [plan]'s issues; a refusal, such as a plan changed since it was read, reads the
  /// plan again so that the next change is sent on the revision the planner holds, and is passed on to be shown.
  Future<void> _order(PlanRead plan, List<String> issues) =>
      _change((source) => source.orderPlan(widget.board.project, plan.id, issues, plan.revision));

  /// Sends [inputs] as [plan]'s inputs, as [_order] sends an order.
  Future<void> _inputs(PlanRead plan, PlanInputsSet inputs) =>
      _change((source) => source.setPlanInputs(widget.board.project, plan.id, inputs, plan.revision));

  /// Sends a change through [send] and reads the plan anew, after a refusal too, which is passed on to be shown.
  Future<void> _change(Future<void> Function(PlanningPlan source) send) async {
    final source = _source;
    if (source == null) return;
    try {
      await send(source);
    } on Object {
      await _read();
      rethrow;
    }
    await _read();
  }

  /// Reads the project's draft; a planner that keeps none offers no picker.
  Future<void> _readDraft(PlanningPlan source) async {
    if (widget.board.snapshot?.plansNeedFull ?? false) return;
    final dropped = _dropped;
    try {
      final draft = await source.readDraft(widget.board.project);
      if (mounted && dropped == _dropped) {
        setState(() {
          _draftsOffered = true;
          _draft = draft;
          if (draft == null) _showDraft = false;
        });
      }
    } on PlanningUnsupported {
      if (mounted && dropped == _dropped) {
        setState(() {
          _draftsOffered = false;
          _draft = null;
          _showDraft = false;
        });
      }
    } on PlanningRefusal catch (refusal) {
      if (mounted && dropped == _dropped) setState(() => _draftWords = 'The draft could not be read: ${_why(refusal)}');
    }
  }

  static String _why(PlanningRefusal refusal) => refusal.description.isEmpty ? refusal.name : refusal.description;

  /// The ids of the issues [plan] holds, its steps' sub-issues included.
  static Set<String> _issuesOf(PlanRead? plan) => {
    for (final placed in plan?.placements ?? const <PlanPlaced>[]) placed.group.split(':').last,
  };

  /// The board's issues that neither the plan nor the draft holds, by story, and those of no story.
  List<PlanCandidateStory> get _candidates =>
      planCandidates(widget.board.snapshot, {..._issuesOf(_plan), ..._issuesOf(_draft)});

  /// Makes [issues] the draft's issues, each by its id, and shows the draft as the planner placed it; a refusal is
  /// passed on to be shown.
  Future<void> _putDraft(List<String> issues) async {
    final source = _source;
    if (source == null) return;
    final draft = await source.putDraft(widget.board.project, issues);
    if (!mounted) return;
    setState(() {
      _draft = draft.placements.isEmpty ? null : draft;
      _showDraft = _draft != null;
      _draftWords = null;
    });
  }

  /// Adds the issues [picked] to the draft, after those it holds.
  Future<void> _addToDraft(Set<String> picked) => _putDraft([
    for (final placed in _draft?.placements ?? const <PlanPlaced>[])
      if (placed.parent == null) placed.group.split(':').last,
    for (final issue in picked)
      if (!_issuesOf(_draft).contains(issue)) issue,
  ]);

  /// Sends the draft's issues in the order [issues] names them by group; one left out leaves the draft.
  Future<void> _orderDraft(List<String> issues) => _putDraft([for (final group in issues) group.split(':').last]);

  /// Opens the picker while no plan is drawn, and adds what is picked to the draft.
  Future<void> _pickFirst() async {
    final picked = await planPick(context, _candidates, const {});
    if (picked == null || picked.isEmpty || !mounted) return;
    try {
      await _addToDraft(picked);
    } on Object catch (refusal) {
      if (mounted) setState(() => _draftWords = 'The issues were not added: ${_said(refusal)}');
    }
  }

  /// Releases the draft into a plan of its own; the plan drawn stays as it is.
  Future<void> _release(PlanRead draft) async {
    final source = _source;
    if (source == null) return;
    try {
      final plan = await source.releaseDraft(widget.board.project, draft.revision);
      if (!mounted) return;
      setState(() {
        _draft = null;
        _showDraft = false;
        _draftWords = 'The draft was released into the plan ${plan.name ?? plan.id}.';
      });
    } on Object catch (refusal) {
      if (!mounted) return;
      setState(() => _draftWords = 'The draft was not released: ${_said(refusal)}');
      await _readDraft(source);
    }
  }

  static String _said(Object refusal) => switch (refusal) {
    final PlanningRefusal refused => _why(refused),
    PlanningUnsupported(:final words) => words,
    _ => '$refusal',
  };

  /// The refusals that say the planner did not answer, rather than answer with a refusal.
  static const _silent = {'PlannerUnreachable', 'PlannerSilent', 'TimedOut', 'Unreachable'};

  /// Opens a placed group: an issue of a story under its story; an issue of no story, which owns its group, and a step of
  /// one under no story, as the board opens such an issue.
  void _open(PlanPlaced placed) {
    final drawn = _showDraft ? _draft : _plan;
    final alone = drawn?.stories.any((end) => end.alone && end.story == placed.story) ?? false;
    if (alone) {
      _go('', placed.group.split(':').last);
    } else {
      _go(placed.story, placed.group.contains(':') ? placed.group.split(':').last : null);
    }
  }

  /// Shows [story], or [issue] of it, in the panel.
  void _go(String story, String? issue) {
    _detail?.dispose();
    setState(() {
      _story = story;
      _issue = issue;
      _detail = PlanningDetail(widget.board, story, issue);
    });
  }

  void _close() {
    _detail?.dispose();
    if (!mounted) return;
    setState(() {
      _detail = null;
      _story = null;
      _issue = null;
      _panelWhole = false;
    });
  }

  /// The issue [issue] is a sub-issue of, as the board holds it.
  String? _parentOf(String issue) {
    for (final story in widget.board.snapshot?.stories ?? const <PlanStory>[]) {
      for (final each in story.issues) {
        if (each.id == issue) return each.parent;
      }
    }
    // A sub-issue of an issue of no story stands among the board's issues of no story.
    for (final each in widget.board.snapshot?.noStory ?? const <PlanIssue>[]) {
      if (each.id == issue) return each.parent;
    }
    return null;
  }

  String? _storyTitle(String story) =>
      _plan?.stories.where((s) => s.story == story).firstOrNull?.title ??
      _draft?.stories.where((s) => s.story == story).firstOrNull?.title ??
      widget.board.snapshot?.stories.where((s) => s.id == story).firstOrNull?.title;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final running = _plan;
    final draft = _showDraft ? _draft : null;
    // The draft while the person shows it, else the plan.
    final plan = draft ?? running;
    if (_source == null) {
      return const Center(child: Text('This planner draws no plan.', key: Key('plan-unsupported')));
    }
    if (_needsFull case final installation?) {
      // A refusal the board does not back may be older than the installation, so the plan can be read again.
      final board = widget.board.snapshot?.plansNeedFull ?? false;
      return PlansNeedFullInstallation(
        installation: installation,
        openStep: _openInstallation(),
        readAgain: board ? null : _readAgain(),
      );
    }
    if (plan == null) {
      return switch (_failed) {
        PlanningRefusal(name: 'NoPlan') => Center(
          child: Column(
            key: const Key('plan-none'),
            mainAxisSize: MainAxisSize.min,
            children: [
              Text('This project has no plan yet.', style: theme.textTheme.titleMedium),
              if (_draftsOffered) ...[
                const SizedBox(height: 8),
                if (_draft case final kept?)
                  OutlinedButton(
                    key: const Key('plan-draft-show'),
                    onPressed: () => setState(() => _showDraft = true),
                    child: Text('Show the draft of ${_issueCount(kept)}'),
                  )
                else
                  OutlinedButton.icon(
                    key: const Key('plan-none-pick'),
                    onPressed: _pickFirst,
                    icon: const Icon(Icons.playlist_add),
                    label: const Text('Pick issues for a plan of their own'),
                  ),
              ],
              if (_draftWords case final words?)
                Padding(
                  padding: const EdgeInsets.only(top: 8),
                  child: Text(words, key: const Key('plan-draft-words')),
                ),
            ],
          ),
        ),
        final failed? => Center(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(failed.description.isEmpty ? failed.name : failed.description, key: const Key('plan-failed')),
              const SizedBox(height: 8),
              _readAgain(),
            ],
          ),
        ),
        null => const Center(child: CircularProgressIndicator()),
      };
    }
    return LayoutBuilder(
      builder: (context, box) {
        final narrow = box.maxWidth < PlanningPlanView.narrow;
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            _statusLine(theme, plan),
            Expanded(
              child: narrow
                  ? Stack(
                      children: [
                        Positioned.fill(
                          child: _PlanList(plan: plan, onOpen: _open),
                        ),
                        if (_story != null) Positioned.fill(child: _panel(theme, box.maxWidth, narrow: true)),
                      ],
                    )
                  : Stack(
                      children: [
                        Positioned.fill(
                          child: draft != null
                              ? PlanGantt(
                                  key: const ValueKey('plan-gantt draft'),
                                  plan: draft,
                                  now: (widget.now ?? () => DateTime.now().toUtc())(),
                                  onOpen: _open,
                                  onLink: widget.openLink,
                                  onOrder: _orderDraft,
                                  candidates: _candidates,
                                  onAdd: _addToDraft,
                                )
                              : PlanGantt(
                                  key: const ValueKey('plan-gantt plan'),
                                  plan: plan,
                                  now: (widget.now ?? () => DateTime.now().toUtc())(),
                                  onOpen: _open,
                                  onLink: widget.openLink,
                                  onRename: (name) => _rename(plan, name),
                                  // Only a running plan takes a change; an ended one is read, not changed.
                                  onOrder: plan.state == 'RUNNING' ? (issues) => _order(plan, issues) : null,
                                  onInputs: plan.state == 'RUNNING' ? (inputs) => _inputs(plan, inputs) : null,
                                  candidates: _draftsOffered ? _candidates : const [],
                                  onAdd: _draftsOffered ? _addToDraft : null,
                                  events: _events,
                                  durations: _durations,
                                ),
                        ),
                        if (_story != null)
                          Positioned(
                            top: 0,
                            bottom: 0,
                            right: 0,
                            width: _panelWhole ? box.maxWidth : _panelWidth.clamp(320.0, box.maxWidth - 80).toDouble(),
                            child: _panel(theme, box.maxWidth),
                          ),
                      ],
                    ),
            ),
          ],
        );
      },
    );
  }

  /// The window's way to the machine's Installation entry, where the window opens machine pages and the board names
  /// its machine; none otherwise, which leaves the console command alone.
  Widget? _openInstallation() {
    final page = switch (widget.host) {
      final PlanningMachinePage page when widget.provider.isNotEmpty => page,
      _ => null,
    };
    if (page == null) return null;
    return Wrap(
      spacing: 16,
      runSpacing: 8,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        FilledButton.tonal(
          key: const Key('plan-needs-full open'),
          onPressed: () {
            final opened = page.openMachinePage(provider: widget.provider, section: PlanningMachinePage.installation);
            setState(() => _installationNotOpened = !opened);
          },
          child: const Text('Open the installation'),
        ),
        if (_installationNotOpened)
          const Text(
            'The window no longer lists this board\'s machine, so its installation was not opened.',
            key: Key('plan-needs-full not-opened'),
          ),
      ],
    );
  }

  Widget _readAgain() => TextButton.icon(
    key: const Key('plan-read-again'),
    onPressed: _reading ? null : _read,
    icon: const Icon(Icons.refresh, size: 18),
    label: const Text('Read again'),
  );

  /// The line above the plan: whether it ended, and when it was read where the planner did not answer since.
  Widget _statusLine(ThemeData theme, PlanRead plan) {
    final failed = _failed;
    final readAt = _readAt;
    final muted = theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 8),
      child: Wrap(
        alignment: WrapAlignment.end,
        crossAxisAlignment: WrapCrossAlignment.center,
        spacing: 12,
        children: [
          if (plan.state == 'ENDED')
            const Chip(
              key: Key('plan-ended'),
              visualDensity: VisualDensity.compact,
              label: Text('This plan has ended'),
            ),
          if (plan.state == 'DRAFT')
            const Chip(key: Key('plan-draft'), visualDensity: VisualDensity.compact, label: Text('Draft')),
          if (_draft case final draft?) ...[
            if (_plan != null)
              TextButton(
                key: const Key('plan-draft-show'),
                onPressed: () => setState(() => _showDraft = !_showDraft),
                child: Text(_showDraft ? 'Show the plan' : 'Show the draft of ${_issueCount(draft)}'),
              ),
            if (_showDraft)
              FilledButton(
                key: const Key('plan-draft-release'),
                onPressed: draft.placements.isEmpty ? null : () => _release(draft),
                child: const Text('Release the draft into a plan of its own'),
              ),
          ],
          if (_draftWords case final words?) Text(words, key: const Key('plan-draft-words'), style: muted),
          if (failed != null && readAt != null)
            Text(
              _silent.contains(failed.name)
                  ? 'The planner did not answer: the plan as read at ${_clock(readAt)}.'
                  : 'The plan was not read again (${failed.description.isEmpty ? failed.name : failed.description}): '
                        'the plan as read at ${_clock(readAt)}.',
              key: const Key('plan-stale'),
              style: muted?.copyWith(color: theme.colorScheme.error),
            ),
          if (_eventsFailed case final why?)
            Text(
              "The plan's events could not be read, so no shift names its event: $why",
              key: const Key('plan-events-failed'),
              style: muted?.copyWith(color: theme.colorScheme.error),
            ),
          if (_durationsFailed case final why?)
            Text(
              'The durations could not be read, so no issue is marked late: $why',
              key: const Key('plan-durations-failed'),
              style: muted?.copyWith(color: theme.colorScheme.error),
            ),
          _readAgain(),
        ],
      ),
    );
  }

  /// The draft's issues counted in words, its steps not counted.
  static String _issueCount(PlanRead draft) {
    final count = draft.placements.where((placed) => placed.parent == null).length;
    return '$count ${count == 1 ? 'issue' : 'issues'}';
  }

  static String _clock(DateTime at) {
    final local = at.toLocal();
    String two(int n) => n.toString().padLeft(2, '0');
    return '${two(local.hour)}:${two(local.minute)}';
  }

  /// The way to what the panel shows: its story, a sub-issue's parent issue, and itself, each before the last a button
  /// that goes there.
  Widget _crumbs(ThemeData theme) {
    final story = _story!;
    final issue = _issue;
    final parent = issue == null ? null : _parentOf(issue);
    final storyWords = story.isEmpty ? 'No story' : [story, ?_storyTitle(story)].join(' ');
    Widget crumb(String key, String words, VoidCallback? go) => go == null
        ? Padding(
            padding: const EdgeInsets.symmetric(horizontal: 8),
            child: Text(words, key: Key(key), style: theme.textTheme.titleSmall, overflow: TextOverflow.ellipsis),
          )
        : TextButton(
            key: Key(key),
            onPressed: go,
            child: Text(words, overflow: TextOverflow.ellipsis),
          );
    return Wrap(
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        crumb('plan-crumb story', storyWords, issue == null || story.isEmpty ? null : () => _go(story, null)),
        if (parent != null) ...[const Text('›'), crumb('plan-crumb parent', parent, () => _go(story, parent))],
        if (issue != null) ...[const Text('›'), crumb('plan-crumb issue', issue, null)],
      ],
    );
  }

  /// The opened story or issue; in a [narrow] window it covers the list whole, with no edge to drag.
  Widget _panel(ThemeData theme, double whole, {bool narrow = false}) {
    final detail = _detail!;
    final open = widget.openLink ?? (_) async {};
    return Material(
      key: const Key('plan-panel'),
      elevation: 8,
      color: theme.colorScheme.surface,
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          // The splitter: the panel's left edge dragged makes it wider or narrower.
          if (!_panelWhole && !narrow)
            MouseRegion(
              cursor: SystemMouseCursors.resizeColumn,
              child: GestureDetector(
                key: const Key('plan-panel-edge'),
                behavior: HitTestBehavior.opaque,
                onHorizontalDragUpdate: (drag) =>
                    setState(() => _panelWidth = (_panelWidth - drag.delta.dx).clamp(320.0, whole - 80).toDouble()),
                child: Container(
                  width: 8,
                  decoration: BoxDecoration(
                    border: Border(left: BorderSide(color: theme.dividerColor)),
                  ),
                  child: Center(child: Container(width: 3, height: 40, color: theme.colorScheme.outlineVariant)),
                ),
              ),
            ),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(12, 4, 4, 0),
                  child: Row(
                    children: [
                      Expanded(child: _crumbs(theme)),
                      if (!narrow)
                        IconButton(
                          key: const Key('plan-panel-whole'),
                          tooltip: _panelWhole ? 'Back beside the plan' : 'Fill the page',
                          onPressed: () => setState(() => _panelWhole = !_panelWhole),
                          icon: Icon(_panelWhole ? Icons.close_fullscreen : Icons.open_in_full),
                        ),
                      IconButton(
                        key: const Key('plan-panel-close'),
                        tooltip: 'Close',
                        onPressed: _close,
                        icon: const Icon(Icons.close),
                      ),
                    ],
                  ),
                ),
                const Divider(height: 1),
                Expanded(
                  child: ListenableBuilder(
                    listenable: detail,
                    builder: (context, _) => SingleChildScrollView(
                      padding: const EdgeInsets.all(12),
                      child: _issue == null
                          ? PlanningStoryView(
                              detail: detail,
                              onIssue: (issue) => _go(_story!, issue),
                              onTask: (_) {},
                              taskUnavailable: (_) => 'The plan opens no tasks.',
                              openLink: open,
                            )
                          : PlanningIssueView(
                              detail: detail,
                              onStory: (story) => _go(story, null),
                              onIssue: (issue) => _go(_story!, issue),
                              onIssueOf: _go,
                              onTask: (_) {},
                              taskUnavailable: (_) => 'The plan opens no tasks.',
                              openLink: open,
                            ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

/// The plan as a list, for a narrow window: each lane with its placements in time, each a line that opens it.
class _PlanList extends StatelessWidget {
  const _PlanList({required this.plan, required this.onOpen});

  final PlanRead plan;
  final ValueChanged<PlanPlaced> onOpen;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final muted = theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final built = [for (final p in plan.placements) ?p.end]
        .fold<DateTime?>(null, (a, b) => a == null || b.isAfter(a) ? b : a);
    return SingleChildScrollView(
      key: const Key('plan-list'),
      padding: const EdgeInsets.all(8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(plan.name ?? 'Plan ${plan.id}', style: theme.textTheme.titleMedium),
          if (built != null) Text('all built ${planClock(built)}', style: muted),
          for (final row in planRows(plan)) ...[
            const SizedBox(height: 12),
            Text(row.subLane == null ? row.lane : '${row.lane}, ${row.subLane}', style: theme.textTheme.titleSmall),
            for (final placed in [
              ...row.placements,
            ]..sort((a, b) => (a.start ?? DateTime(0)).compareTo(b.start ?? DateTime(0))))
              InkWell(
                key: Key('plan-list ${placed.group}'),
                onTap: () => onOpen(placed),
                child: Padding(
                  padding: EdgeInsets.fromLTRB(placed.parent == null ? 12 : 28, 4, 0, 4),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        [placed.title, ?placed.issueTitle].join('  '),
                        style: placed.critical ? const TextStyle(fontWeight: FontWeight.bold) : null,
                      ),
                      Text(
                        [
                          [
                            if (placed.start case final start?) planClock(start),
                            if (placed.end case final end?) planClock(end),
                          ].join(' – '),
                          ?placed.size,
                          ?placed.priority,
                          if (placed.waits) 'waits',
                          if (placed.critical) 'critical path',
                        ].join(' · '),
                        style: muted,
                      ),
                    ],
                  ),
                ),
              ),
          ],
        ],
      ),
    );
  }
}

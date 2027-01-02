/// The planning block's Plan view: the project's plan as the planner computed it, drawn as each agent's lane over
/// time, with the window's own issue and story views in a panel over the chart's right side.
///
/// The view reads the plan when it opens, when the board shows a change and when the person reads it again. It
/// computes no schedule: each change the person makes in the picture - a bar dragged, a story moved in the stories'
/// table, an issue or a story taken out, a lane's sub-agents, the WIP limit, the end or the usage - is sent to the
/// planner as the plan's order of its issues or as its inputs, and the planner's plan read anew. Issues the person
/// picks make a new draft, a plan of its own in the making, which the view then shows by its id with its open checks
/// until it is released; a place that names a draft opens it the same way. A planner that cannot be reached
/// leaves the last picture with the time it was read; an ended plan is drawn and marked so; a narrow window shows the
/// plan as a list, whole. On a machine without the Matrix homeserver, which makes no plan, the view says so and opens
/// the machine's Installation entry instead.
library;

import 'work_models.dart';
import 'board_runs.dart';

import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show Installation, Issue, PlanDraftIssue, PlanInputsRequest, PlanSeen, PlanStoryBound, PlanWork, Story;

import '../shared/client.dart';
import '../shared/hooks.dart';
import '../board/planning_board.dart';
import '../board/planning_detail.dart';
import '../board/ui/planning_issue_view.dart';
import '../board/ui/planning_story_view.dart';
import '../shared/reading.dart';
import 'draft_analysis.dart';
import 'plan_chat_link.dart';
import 'plan_deputy.dart';
import 'plan_draft_view.dart';
import 'plan_durations.dart';
import 'plan_events.dart';
import 'plan_gantt.dart';
import 'plan_pick.dart';
import 'plan_read.dart';
import 'plan_report_view.dart';
import 'plans_need_homeserver.dart';
import 'planner_source.dart';
import 'run_places.dart';
import 'ui/plan_keys_notice.dart';
import 'ui/story_bound_card.dart';

/// The plan of [board]'s project, read through its source.
class PlanningPlanView extends StatefulWidget {
  const PlanningPlanView({
    super.key,
    required this.board,
    this.now,
    this.openLink,
    this.host,
    this.provider = '',
    this.plan,
    this.onPlansChanged,
    this.draftAnalysis = const NoDraftAnalysis(),
    this.onOpenAnalysis,
    this.onOpenVariants,
  });

  final ProjectBoard board;

  /// The plan the place names, by its id; a draft is shown as a draft, and after it, as any other plan, running or
  /// ended, read and drawn by that id. None names the project's plan: its newest running one, else its newest.
  final String? plan;

  /// Called once a draft was deleted here or is found gone, so the machine's plans are read anew for their count.
  final VoidCallback? onPlansChanged;

  /// What a draft's answer says of its analysis.
  final DraftAnalysis draftAnalysis;

  /// Opens the analysis of the draft shown, by the draft's id and the analysis's.
  final void Function(String draft, String analysis)? onOpenAnalysis;

  /// Opens the variants of the running plan shown, by the id the planner answered it with; none offers no way there.
  final void Function(String plan)? onOpenVariants;

  /// The window; without the homeserver it offers the machine's Installation entry only when it is a
  /// [PlanningMachinePage].
  final PlanningHost? host;

  /// The provider supplying the board, as the window's page is asked for it; none offers no way to the page.
  final String provider;

  /// The time the chart's now line marks; the clock's when absent.
  final DateTime Function()? now;

  /// Opens a story's or an issue's page on the tracker; without it no link is offered.
  final Future<void> Function(Uri link)? openLink;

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
  bool _againAsked = false;

  /// The board's revision the plan was last read at; a board read anew reads the plan anew.
  String? _boardSeen;

  /// The installation the board named when last seen; another one is shown at once and the plan read anew.
  Installation? _installationSeen;

  /// The protection of the board's tasks when last seen.
  String _protectionSeen = '';

  /// Whether the planner answered a plan route while the board still says the homeserver is missing: the board names
  /// the installation only with its next change, so the person's own read is the newer word.
  bool _homeserverAnswered = false;

  /// Whether the board says the homeserver is missing and no later answer of the planner's says otherwise.
  bool get _boardSaysMissing =>
      !_homeserverAnswered && (widget.board.runs.read?.installation?.plansNeedHomeserver ?? false);

  /// Whether a read waits for the board's first answer, which names the installation the plan may need.
  bool _waiting = false;

  /// Counts the times what was read was dropped, on the homeserver missing or there again, or on another board,
  /// so an answer to a read asked before is dropped too.
  int _dropped = 0;

  /// Whether a switch of the deputy is under way, and why the last one was refused.
  bool _switching = false;
  String? _switchRefused;

  // The draft shown in place of the plan, by its id, until the planner says it is no draft or the person leaves it;
  // and why the last draft the person asked for was not made.
  late String? _draftShown = widget.plan;
  String? _draftWords;

  // The plan read and drawn, by its id, once no draft is shown; none reads the project's plan, as does a plan named
  // that the planner no longer holds, such as a draft deleted.
  late String? _planShown = widget.plan;

  // The opened bar's story and issue, shown in the panel over the chart's right side.
  ItemDetail? _detail;
  String? _story;
  String? _issue;
  double _panelWidth = 560;
  bool _panelWhole = false;

  /// What the opened item's page says of its runs; the plan opens no tasks and starts none from there.
  late final _places = RunPlaces(
    widget.board,
    hooks: null,
    tasksClosed: 'The plan opens no tasks.',
    host: widget.host,
    machine: widget.provider,
    work: null,
  );

  PlannerSource? get _source => switch (widget.board.runs.planner) {
    NoPlanner() => null,
    final plan => plan,
  };

  @override
  void initState() {
    super.initState();
    widget.board.addListener(_boardChanged);
    _boardSeen = widget.board.snapshot?.revision;
    _installationSeen = widget.board.runs.read?.installation;
    _protectionSeen = _protection;
    _read(asked: true);
  }

  /// Drops the plan, its extras, its open detail and why it could not be read, and every answer still in flight.
  void _drop() {
    _dropped++;
    _extrasRead++;
    _homeserverAnswered = false;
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
    _draftWords = null;
    _switching = false;
    _switchRefused = null;
  }

  @override
  void didUpdateWidget(PlanningPlanView old) {
    super.didUpdateWidget(old);
    if (!identical(old.board, widget.board)) {
      old.board.removeListener(_boardChanged);
      widget.board.addListener(_boardChanged);
      // Nothing of the other board's plan stays: the new one is seen from its own revision and installation.
      _drop();
      _draftShown = widget.plan;
      _planShown = widget.plan;
      _boardSeen = widget.board.snapshot?.revision;
      _installationSeen = widget.board.runs.read?.installation;
      _protectionSeen = _protection;
      _read(asked: true);
    } else if (old.plan != widget.plan) {
      // Another plan named: nothing of the one drawn stays, and the one named is read.
      _drop();
      _draftShown = widget.plan;
      _planShown = widget.plan;
      _read(asked: true);
    }
  }

  @override
  void dispose() {
    widget.board.removeListener(_boardChanged);
    _detail?.dispose();
    super.dispose();
  }

  /// What the board's work says of its tasks' protection, which changes without a new revision of the board.
  String get _protection => [
    for (final MapEntry(:key, :value) in (widget.board.runs.read?.stories ?? const <String, PlanWork>{}).entries)
      for (final task in value.tasks) '$key ${task.task} ${task.since} ${task.weaker} ${task.runtime} ${task.lacks}',
  ].join('\n');

  /// A board read anew may have moved the plan: the plan is read anew once per revision, once per change of its tasks'
  /// protection, and once per installation the board names. A missing homeserver drops the plan and why it could not be read; one installed reads
  /// the plan anew with nothing of before shown meanwhile.
  void _boardChanged() {
    final board = widget.board;
    final revision = board.snapshot?.revision;
    final installation = board.runs.read?.installation;
    final answered = _waiting && (board.runs.read != null || board.problem != null);
    final sameInstallation = installation?.same(_installationSeen) ?? _installationSeen == null;
    final protection = _protection;
    if (!answered && revision == _boardSeen && sameInstallation && protection == _protectionSeen) return;
    final wasMissing = _installationSeen?.plansNeedHomeserver ?? false;
    _boardSeen = revision;
    _protectionSeen = protection;
    if (!sameInstallation) _homeserverAnswered = false;
    _installationSeen = installation;
    if (wasMissing != (installation?.plansNeedHomeserver ?? false)) setState(_drop);
    _read();
  }

  /// Whether the board or the planner's refusal of the plan says the homeserver is missing, so that no plan is drawn;
  /// a refusal the board does not back is answered once the board names the installation, or read again by the person.
  bool get _needsHomeserver => _boardSaysMissing || (_failed?.plansNeedHomeserver ?? false);

  /// Reads the plan's events whole and the durations, each on its own; an answer to a read a later one overtook is
  /// dropped.
  Future<void> _readExtras(PlannerSource source, String plan) async {
    // The planner refuses the plan's events without the homeserver, so none is asked.
    if (_boardSaysMissing) return;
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

  /// Reads the plan; [asked] by the person, by opening the view or by its button, even where the board says the
  /// homeserver is missing, since the board may be older than the installation.
  Future<void> _read({bool asked = false}) async {
    final source = _source;
    if (source == null) return;
    final board = widget.board;
    // The first word on the runs names the installation; until it comes, or fails, no plan route is asked.
    if (board.runs.read == null && board.problem == null) {
      _waiting = true;
      return;
    }
    _waiting = false;
    // The planner refuses every plan route without the homeserver, so none is asked.
    if (_boardSaysMissing && !asked) return;
    if (_reading) {
      _again = true;
      _againAsked |= asked;
      return;
    }
    final dropped = _dropped;
    setState(() => _reading = true);
    try {
      // While a draft is shown, the plan beside it is the project's; after it, the one named.
      final named = _draftShown == null ? _planShown : null;
      PlanRead? plan;
      try {
        plan = await source.readPlan(board.project, plan: named);
      } on PlanningRefusal catch (refusal) {
        if (refusal.name != 'NoPlan' || named == null) rethrow;
        // The plan named is gone, a draft deleted among them: the project's plan stands in its place.
        if (_planShown == named) _planShown = null;
        _again = true;
        _againAsked |= asked;
      }
      if (plan != null && mounted && dropped == _dropped) {
        setState(() {
          _plan = plan;
          _readAt = DateTime.now();
          _failed = null;
          _homeserverAnswered = true;
        });
        await _readExtras(source, plan.answer.id);
      }
    } on PlanningRefusal catch (refusal) {
      if (mounted && dropped == _dropped) {
        setState(() {
          // Without the homeserver nothing read before is drawn again, whatever a later read answers.
          if (refusal.plansNeedHomeserver) _drop();
          _failed = refusal;
          // A plan the planner says is gone is no longer drawn; one it did not answer for stays with its time.
          if (refusal.name == 'NoPlan') {
            _plan = null;
            _homeserverAnswered = true;
          }
        });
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
      final again = _againAsked;
      _againAsked = false;
      await _read(asked: again);
    }
  }

  Future<void> _rename(PlanRead plan, String name) async {
    final source = _source;
    if (source == null) return;
    final renamed = await source.renamePlan(widget.board.project, plan.answer.id, name, plan.answer.revision);
    if (!mounted) return;
    setState(() => _plan = plan.named(renamed));
  }

  /// What is to say of the deputy, in a row of its own below its switch.
  Widget _deputyLine(String words, {required Key key, required Color color}) => Padding(
    padding: const EdgeInsets.fromLTRB(12, 0, 12, 4),
    child: Text(
      planningShown(words, multiline: false),
      key: key,
      textAlign: TextAlign.end,
      style: Theme.of(context).textTheme.bodySmall?.copyWith(color: color),
    ),
  );

  /// Switches [plan]'s deputy on or off and reads the plan anew; a refusal is said below the switch.
  Future<void> _switchDeputy(PlanRead plan, bool on) async {
    final dropped = _dropped;
    setState(() {
      _switching = true;
      _switchRefused = null;
    });
    String? refused;
    try {
      await _change((source) => source.switchDeputy(widget.board.project, plan.answer.id, on: on));
    } on Object catch (refusal) {
      refused = _said(refusal);
    }
    // Another board's plan may be shown by now, which nobody switched.
    if (!mounted || dropped != _dropped) return;
    setState(() {
      _switching = false;
      _switchRefused = refused;
    });
  }

  /// Sends [issues] as the order of [plan]'s issues; a refusal, such as a plan changed since it was read, reads the
  /// plan again so that the next change is sent on the revision the planner holds, and is passed on to be shown.
  Future<void> _order(PlanRead plan, List<String> issues) =>
      _change((source) => source.orderPlan(widget.board.project, plan.answer.id, issues, plan.answer.revision));

  /// Sends [inputs] as [plan]'s inputs, as [_order] sends an order.
  Future<void> _inputs(PlanRead plan, PlanInputsRequest inputs) => _change(
    (source) => source.setPlanInputs(widget.board.project, plan.answer.id, inputs.seenAt(plan.answer.revision)),
  );

  /// Sets what the assistant may add to [story] of [plan], or takes it away with null. The planner takes the bounds of
  /// all stories at once, so the others go along as they stand.
  Future<void> _boundStory(PlanRead plan, String story, PlanStoryBound? bound) => _inputs(
    plan,
    PlanInputsRequest(
      storyBounds: {
        for (final MapEntry(key: other, value: set) in (plan.answer.bounds.storyBounds ?? const {}).entries)
          if (other != story) other: set,
        story: ?bound,
      },
      seen: PlanSeen(revision: plan.answer.revision),
    ),
  );

  /// What the assistant may add to the story the panel shows; none for a story the plan does not hold and for a draft,
  /// which has no assistant yet.
  Widget? _storyBound() {
    final plan = _plan;
    final story = _story;
    if (plan == null || story == null || plan.answer.state == 'DRAFT') return null;
    if (!plan.stories.any((end) => !end.alone && end.story == story)) return null;
    return StoryBoundCard(
      key: ValueKey('story-bound ${plan.answer.id} $story'),
      bound: plan.answer.bounds.storyBounds?[story],
      used: plan.answer.bounds.storyUsed?[story],
      onSet: plan.answer.state == 'RUNNING' ? (bound) => _boundStory(plan, story, bound) : null,
    );
  }

  /// Sends a change through [send] and reads the plan anew, after a refusal too, which is passed on to be shown.
  Future<void> _change(Future<void> Function(PlannerSource source) send) async {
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

  static String _why(PlanningRefusal refusal) => refusal.description.isEmpty ? refusal.name : refusal.description;

  /// The ids of the issues [plan] holds, its steps' sub-issues included.
  static Set<String> _issuesOf(PlanRead? plan) => {
    for (final placed in plan?.placements ?? const <PlanPlaced>[]) placed.answer.group.split(':').last,
  };

  /// The issues the plan drawn holds while it runs, which the picker leaves out; an ended plan holds none, so the
  /// issues it left can join a new draft.
  Set<String> _held() => _plan?.answer.state == 'RUNNING' ? _issuesOf(_plan) : const {};

  /// Whether the board has an issue the plan drawn does not hold.
  bool get _anyOutside {
    final held = _held();
    final snapshot = widget.board.snapshot;
    return [
      for (final story in snapshot?.stories ?? const <Story>[]) ...story.issues,
      ...?snapshot?.noStory,
    ].any((issue) => !held.contains(issue.id));
  }

  /// Opens the picker over the board without the issues [held] answers; null when the person picks none, or when
  /// another board is shown by then.
  Future<List<PlanDraftIssue>?> _pick(Set<String> Function() held) async {
    final source = _source;
    if (source == null) return null;
    final board = widget.board;
    final picked = await planPick(context, board: board, source: source, held: held, openLink: widget.openLink);
    return mounted && identical(board, widget.board) ? picked : null;
  }

  /// Makes a new draft of the issues [picked] and shows it; a refusal is said.
  Future<void> _newDraft(List<PlanDraftIssue> picked) async {
    final source = _source;
    if (source == null || picked.isEmpty) return;
    try {
      final draft = await source.createDraft(widget.board.project, picked);
      if (mounted) {
        setState(() {
          _draftShown = draft.id;
          _draftWords = null;
        });
      }
    } on Object catch (refusal) {
      if (mounted) setState(() => _draftWords = 'No draft was made of the issues: ${_said(refusal)}');
    }
  }

  /// Opens the picker while no plan is drawn, and makes a draft of what is picked.
  Future<void> _pickFirst() async {
    final picked = await _pick(() => const {});
    if (picked == null || picked.isEmpty || !mounted) return;
    await _newDraft(picked);
  }

  static String _said(Object refusal) => switch (refusal) {
    final PlanningRefusal refused => _why(refused),
    PlanningUnsupported(:final words) => words,
    _ => '$refusal',
  };

  /// The refusals that say the planner did not answer, rather than answer with a refusal.
  static const _silent = {'PlannerUnreachable', 'PlannerSilent', 'TimedOut', 'Unreachable'};

  /// Opens a placed group: an issue of a story under its story; an issue of no story, which owns its group, and a step
  /// of one under no story, as the board opens such an issue.
  void _open(PlanPlaced placed) {
    final alone = _plan?.stories.any((end) => end.alone && end.story == placed.story) ?? false;
    if (alone) {
      _go('', placed.answer.group.split(':').last);
    } else {
      _go(placed.story, placed.answer.group.contains(':') ? placed.answer.group.split(':').last : null);
    }
  }

  /// Opens [issue], which may have left the plan since: as its bar does, else under the story it has on the board.
  void _openIssue(String issue) {
    final placed = _plan?.placements.where((each) => each.answer.group.split(':').last == issue).firstOrNull;
    if (placed != null) {
      _open(placed);
      return;
    }
    final stories = widget.board.snapshot?.stories ?? const <Story>[];
    _go(stories.where((story) => story.issues.any((each) => each.id == issue)).firstOrNull?.id ?? '', issue);
  }

  /// Shows [story], or [issue] of it, in the panel.
  void _go(String story, String? issue) {
    _detail?.dispose();
    setState(() {
      _story = story;
      _issue = issue;
      _detail = ItemDetail(widget.board, story, issue);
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
    for (final story in widget.board.snapshot?.stories ?? const <Story>[]) {
      for (final each in story.issues) {
        if (each.id == issue) return each.parent;
      }
    }
    // A sub-issue of an issue of no story stands among the board's issues of no story.
    for (final each in widget.board.snapshot?.noStory ?? const <Issue>[]) {
      if (each.id == issue) return each.parent;
    }
    return null;
  }

  String? _storyTitle(String story) =>
      _plan?.stories.where((s) => s.story == story).firstOrNull?.answer.title ??
      widget.board.snapshot?.stories.where((s) => s.id == story).firstOrNull?.title;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final plan = _plan;
    final source = _source;
    if (source == null) {
      return const Center(child: Text('This planner draws no plan.', key: Key('plan-unsupported')));
    }
    if (_needsHomeserver) {
      // The board and a refusal alike may be older than the installation, so the plan can always be read again.
      return PlansNeedHomeserver(
        host: widget.host,
        provider: widget.provider,
        readAgain: () => unawaited(_read(asked: true)),
      );
    }
    if (_draftShown case final shown?) {
      // The draft takes an issue in with the story the board holds it in, and asks before a removal another issue
      // waits for; until the board answers, or fails, no draft is drawn.
      if (widget.board.snapshot == null && widget.board.problem == null) {
        return const Center(child: CircularProgressIndicator(key: Key('plan-draft-board-wait')));
      }
      return PlanDraftView(
        key: ValueKey(('plan-draft', widget.board.project, shown)),
        source: source,
        project: widget.board.project,
        plan: shown,
        board: widget.board.snapshot,
        pick: _pick,
        keys: widget.board.runs.keys,
        now: widget.now,
        openLink: widget.openLink,
        draftAnalysis: widget.draftAnalysis,
        onOpenAnalysis: switch (widget.onOpenAnalysis) {
          final open? => (analysis) => open(shown, analysis),
          null => null,
        },
        onGone: () {
          setState(() => _draftShown = null);
          widget.onPlansChanged?.call();
          // The plan named is no draft, or no longer: it is read as a plan, or the project's plan in its place.
          _read();
        },
        onNeedsHomeserver: (refusal) => setState(() {
          _drop();
          _failed = refusal;
        }),
        onShowPlan: () {
          setState(() => _draftShown = null);
          _read();
        },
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
              const SizedBox(height: 8),
              OutlinedButton.icon(
                key: const Key('plan-none-pick'),
                onPressed: _pickFirst,
                icon: const Icon(Icons.playlist_add),
                label: const Text('Pick issues for a plan of their own'),
              ),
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
        final narrow = box.maxWidth < PlanGantt.narrow;
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            _statusLine(theme, plan),
            if (_switchRefused case final why?)
              _deputyLine(
                'The deputy was not switched: $why',
                key: const Key('plan-deputy-refused'),
                color: theme.colorScheme.error,
              )
            else if (plan.answer.state == 'RUNNING')
              if (plan.deputy?.why case final why?)
                _deputyLine(why, key: const Key('plan-deputy-why'), color: theme.colorScheme.onSurfaceVariant),
            if (plan.answer.held.isNotEmpty)
              Padding(
                key: const Key('plan-page-held'),
                padding: const EdgeInsets.fromLTRB(12, 0, 12, 4),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    const Text('The plan starts nothing now:'),
                    for (final reason in plan.answer.held) Text(reason.text),
                  ],
                ),
              ),
            if (plan.answer.state != 'DRAFT')
              PlanReportLine(
                key: ValueKey(('plan-report', widget.board.project, plan.answer.id)),
                source: source,
                project: widget.board.project,
                plan: plan,
                most: box.maxHeight / 2,
              ),
            if (plan.answer.state == 'RUNNING')
              PlanStockNotice(
                keys: widget.board.runs.keys,
                source: source,
                project: widget.board.project,
                plan: plan.answer.id,
                name: plan.answer.name ?? plan.answer.id,
                end: plan.answer.endsAt,
                tokens: plan.answer.bounds.tokens,
                padding: const EdgeInsets.fromLTRB(12, 0, 12, 4),
              ),
            Expanded(
              // Below the narrow width the chart draws itself as a list, with the same changes and their state.
              child: Stack(
                children: [
                  Positioned.fill(
                    child: PlanGantt(
                      key: const ValueKey('plan-gantt plan'),
                      plan: plan,
                      now: (widget.now ?? () => DateTime.now().toUtc())(),
                      onOpen: _open,
                      onIssue: _openIssue,
                      onLink: widget.openLink,
                      onRename: (name) => _rename(plan, name),
                      // Only a running plan takes a change; an ended one is read, not changed.
                      onOrder: plan.answer.state == 'RUNNING' ? (issues) => _order(plan, issues) : null,
                      onInputs: plan.answer.state == 'RUNNING' ? (inputs) => _inputs(plan, inputs) : null,
                      // Issues picked over the plan make a draft of their own, not a change of this plan.
                      onPick: _anyOutside ? () => _pick(_held) : null,
                      onAdd: _newDraft,
                      events: _events,
                      durations: _durations,
                      chat: _chat(plan),
                      asList: narrow,
                    ),
                  ),
                  if (_story != null && narrow)
                    Positioned.fill(child: _panel(theme, box.maxWidth, narrow: true))
                  else if (_story != null)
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

  /// The way to [plan]'s chat; none for a draft, which has no chat, and in a window that opens none.
  Widget? _chat(PlanRead plan) {
    final window = widget.host;
    final conversation = plan.answer.conversation;
    if (plan.answer.state == 'DRAFT' ||
        conversation == null ||
        widget.provider.isEmpty ||
        window is! PlanningConversation) {
      return null;
    }
    return PlanChatLink(
      // Another plan's chat is a link of its own: what one under way answers is not this one's.
      key: ValueKey(('plan-chat-link', widget.provider, widget.board.project, conversation)),
      window: window as PlanningConversation,
      provider: widget.provider,
      project: widget.board.project,
      conversation: conversation,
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
          if (plan.answer.state == 'ENDED')
            const Chip(
              key: Key('plan-ended'),
              visualDensity: VisualDensity.compact,
              label: Text('This plan has ended'),
            ),
          if (plan.answer.state == 'DRAFT')
            const Chip(key: Key('plan-draft'), visualDensity: VisualDensity.compact, label: Text('Draft')),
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
          if (plan.deputy case final deputy? when plan.answer.state == 'RUNNING')
            PlanDeputySwitch(
              standing: deputy.standing,
              onSwitch: _switching ? null : (on) => unawaited(_switchDeputy(plan, on)),
            ),
          if (widget.onOpenVariants case final open? when plan.answer.state == 'RUNNING')
            TextButton.icon(
              key: const Key('plan-variants'),
              onPressed: () => open(plan.answer.id),
              icon: const Icon(Icons.compare_arrows, size: 18),
              label: const Text('Variants'),
            ),
          _readAgain(),
        ],
      ),
    );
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
    final files = switch (widget.host) {
      final PlanningFiles files => files,
      _ => null,
    };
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
                          ? Column(
                              crossAxisAlignment: CrossAxisAlignment.stretch,
                              children: [
                                ?_storyBound(),
                                BoardStoryView(
                                  detail: detail,
                                  onIssue: (issue) => _go(_story!, issue),
                                  places: _places,
                                  files: files,
                                  openLink: open,
                                ),
                              ],
                            )
                          : BoardIssueView(
                              detail: detail,
                              onStory: (story) => _go(story, null),
                              onIssue: (issue) => _go(_story!, issue),
                              onIssueOf: _go,
                              places: _places,
                              files: files,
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

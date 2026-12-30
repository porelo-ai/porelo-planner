/// The page of one plan's variants: the inputs the person kept under a name, compared by each story's ends.
///
/// The page stands on the one plan its place names, never on the project's newest, so a variant is only ever shown
/// beside the plan it was kept for. An ended plan has no variants, which the page says in place of them.
library;

import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanInputs, PlanPreview, PlanState, PlanVariant;

import '../board/planning_board.dart';
import '../shared/client.dart';
import '../shared/hooks.dart';
import '../shared/reading.dart';
import '../shared/ui/style.dart';
import 'board_runs.dart';
import 'plan_gantt.dart';
import 'plan_read.dart';
import 'plan_variants_table.dart';
import 'planner_source.dart';
import 'plans_need_homeserver.dart';

/// The variants of the plan [plan] of [board]'s project, with the way back to that plan.
class PlanVariantsPage extends StatefulWidget {
  /// Takes the board whose planner keeps the plan, the plan's id and the way back.
  const PlanVariantsPage({
    required this.board,
    required this.plan,
    required this.onBack,
    this.host,
    this.provider = '',
    super.key,
  });

  /// The board of the plan's own project and machine.
  final ProjectBoard board;

  /// The plan, by its id.
  final String plan;

  /// Goes back to the plan's page.
  final VoidCallback onBack;

  /// The window, which opens the machine's Installation entry where plans need the homeserver.
  final PlanningHost? host;

  /// The machine whose planner keeps the plan, as the window's page is asked for it.
  final String provider;

  @override
  State<PlanVariantsPage> createState() => _PlanVariantsPageState();
}

class _PlanVariantsPageState extends State<PlanVariantsPage> {
  PlanRead? _plan;

  /// The plan's own variants, read with it; empty for an ended plan.
  List<PlanVariant> _variants = const [];

  /// The variant opened, by its name, with what its inputs give now, or why that is not known; neither while asked.
  String? _opened;
  PlanPreview? _now;
  String? _nowFailed;

  final _name = TextEditingController();

  /// Where what became of the last change stands, brought into view with it.
  final _saidAt = GlobalKey();

  /// Whether a change is on its way to the planner, and what became of the last one.
  bool _busy = false;
  ({String words, bool failed})? _said;

  /// Why the last read failed; the plan read before stays beside it.
  PlanningRefusal? _failed;

  /// The board's revision and planner the plan was last read at: a board read anew may have moved the plan.
  (String?, PlannerSource)? _seen;

  /// Counts the reads, so the answer to one a later read overtook is dropped, with the newest one.
  int _reads = 0;
  Future<void> _newest = Future.value();

  /// Counts what was asked for the variant opened, so an answer for another variant or an older plan is dropped.
  int _weighs = 0;

  @override
  void initState() {
    super.initState();
    widget.board.addListener(_boardChanged);
    _boardChanged();
  }

  @override
  void didUpdateWidget(PlanVariantsPage old) {
    super.didUpdateWidget(old);
    if (identical(old.board, widget.board) && old.plan == widget.plan) return;
    old.board.removeListener(_boardChanged);
    widget.board.addListener(_boardChanged);
    _plan = null;
    _variants = const [];
    _failed = null;
    _seen = null;
    _opened = null;
    _now = null;
    _nowFailed = null;
    _said = null;
    _weighs++;
    _boardChanged();
  }

  @override
  void dispose() {
    widget.board.removeListener(_boardChanged);
    _name.dispose();
    super.dispose();
  }

  void _boardChanged() {
    final now = (widget.board.snapshot?.revision, widget.board.runs.planner);
    if (now == _seen) return;
    _seen = now;
    unawaited(_read());
  }

  /// Reads the plan and its variants, and has the variant opened weighed anew; [again] as [_weigh] takes it. Completes
  /// once the newest read is applied, so whoever waited goes on with what the page shows.
  Future<void> _read({bool again = false}) {
    final source = widget.board.runs.planner;
    return source is NoPlanner ? Future.value() : _newest = _readFrom(source, ++_reads, again: again);
  }

  Future<void> _readFrom(PlannerSource source, int read, {required bool again}) async {
    final project = widget.board.project;
    PlanRead? plan;
    var variants = const <PlanVariant>[];
    PlanningRefusal? failed;
    try {
      plan = await source.readPlan(project, plan: widget.plan);
      if (plan.answer.state == PlanState.running) variants = await source.readVariants(project, widget.plan);
    } on PlanningRefusal catch (refusal) {
      failed = refusal;
    }
    if (!mounted) return;
    if (read != _reads) return _newest;
    final applied = failed == null || failed.name == 'NoPlan';
    setState(() {
      _failed = failed;
      if (!applied) return;
      _plan = plan;
      _variants = variants;
      if (!_variants.any((each) => each.name == _opened)) _opened = null;
      // What the variant gave on the plan before says nothing of this one.
      _now = null;
      _nowFailed = null;
    });
    if (applied) unawaited(_weigh(again: again));
  }

  /// Opens the variant [name], or closes it where it is open.
  void _open(String name) {
    setState(() {
      _opened = _opened == name ? null : name;
      _now = null;
      _nowFailed = null;
    });
    unawaited(_weigh());
  }

  /// Asks what the opened variant's inputs give now. Where the plan changed since it was read, it is read anew and asked
  /// once more; [again] is that second time, whose refusal is shown.
  Future<void> _weigh({bool again = false}) async {
    final weigh = ++_weighs;
    final plan = _plan;
    final opened = _variants.where((each) => each.name == _opened).firstOrNull;
    if (plan == null || opened == null) return;
    PlanPreview? now;
    PlanningRefusal? failed;
    try {
      final PlanInputs inputs = plan.fitting(opened.inputs);
      now = await widget.board.runs.planner.previewPlan(
        widget.board.project,
        widget.plan,
        inputs,
        plan.answer.revision,
      );
    } on PlanningRefusal catch (refusal) {
      failed = refusal;
    }
    if (!mounted || weigh != _weighs) return;
    if (failed?.name == 'PlanChanged' && !again) {
      await _read(again: true);
      // A read that was applied asked anew; without one, this refusal is what is known.
      if (!mounted || weigh != _weighs) return;
    }
    setState(() {
      _now = now;
      _nowFailed = failed == null ? null : _why(failed);
    });
  }

  static String _why(PlanningRefusal refusal) => refusal.description.isEmpty ? refusal.name : refusal.description;

  /// Sends a change through [send] and reads the plan and its variants anew, after a refusal too: [done] says it was
  /// made, [undone] begins what says it was not. A plan that changed since the person saw it is said with [again], what
  /// to do once they looked at it; every other refusal is said in the planner's words.
  Future<void> _change(
    Future<void> Function(PlannerSource source) send, {
    required String done,
    required String undone,
    String? again,
  }) async {
    setState(() {
      _busy = true;
      _said = null;
    });
    ({String words, bool failed}) said;
    try {
      await send(widget.board.runs.planner);
      said = (words: done, failed: false);
    } on PlanningRefusal catch (refusal) {
      final why = again != null && refusal.name == 'PlanChanged'
          ? 'the plan changed in the meantime. Look at it again, then $again.'
          : _why(refusal);
      said = (words: '$undone: $why', failed: true);
    }
    if (!mounted) return;
    await _read();
    if (!mounted) return;
    setState(() {
      _busy = false;
      _said = said;
    });
    // A variant far down the page is pressed with these words out of view.
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (_saidAt.currentContext case final at? when at.mounted) {
        unawaited(Scrollable.ensureVisible(at, alignment: 0.1));
      }
    });
  }

  /// Asks once whether to go on with what [title] and [words] say; [key] is the button that does.
  Future<bool> _sure({
    required String title,
    required String words,
    required String keep,
    required String go,
    required Key key,
  }) async =>
      await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          constraints: const BoxConstraints(minWidth: 280, maxWidth: 560),
          title: Text(title),
          content: Text(words),
          actions: [
            TextButton(onPressed: () => Navigator.pop(context, false), child: Text(keep)),
            TextButton(key: key, onPressed: () => Navigator.pop(context, true), child: Text(go)),
          ],
        ),
      ) ??
      false;

  /// Keeps the inputs of the plan as it is shown under the name typed: one that changed since is refused. The variants
  /// are read anew first, so that a name taken meanwhile is asked about too.
  Future<void> _keep() async {
    // The planner keeps a name without the blanks at its ends, so a taken one is found by that form.
    final name = _name.text.trim();
    final plan = _plan;
    if (plan == null || name.isEmpty || _busy) return;
    setState(() => _busy = true);
    await _read();
    if (!mounted) return;
    setState(() => _busy = false);
    if (_failed != null || _plan?.answer.state != PlanState.running) return;
    final shown = planningShown(name, multiline: false);
    if (_variants.where((each) => each.name == name).firstOrNull case final taken?) {
      final sure = await _sure(
        title: 'Replace the variant $shown?',
        words:
            'It was kept on ${planEndWords(taken.keptAt.toLocal())}. '
            'Its inputs and ends give way to those the plan has now.',
        keep: 'Keep the old one',
        go: 'Replace',
        key: const Key('plan-variants-replace-sure'),
      );
      if (!sure || !mounted) return;
    }
    await _change(
      (source) async {
        await source.keepVariant(widget.board.project, widget.plan, name, plan.answer.revision);
        if (mounted) _name.clear();
      },
      done: 'Kept as $shown.',
      undone: 'Not kept',
      again: 'keep its inputs',
    );
  }

  Future<void> _take(PlanVariant variant) async {
    final plan = _plan;
    if (plan == null || _busy) return;
    final shown = planningShown(variant.name, multiline: false);
    // The inputs have no word for no limit, and the planner does not say whether the plan has one.
    final unlimited = variant.inputs.wip == null;
    final sure = await _sure(
      title: 'Take over the variant $shown?',
      words:
          'The plan runs on with the inputs of the variant: the order of its issues, the sub-agents of each lane, '
          '${unlimited ? '' : 'the most tasks at work at once, '}the end, the usage, and how many issues and minutes the '
          'assistant may add to each story. '
          '${unlimited ? 'The variant has no limit of tasks at work at once: one the plan has now stays. ' : ''}'
          'The planner places the plan anew. The variant stays.',
      keep: 'Leave the plan as it is',
      go: 'Take over',
      key: const Key('plan-variants-take-sure'),
    );
    if (!sure || !mounted) return;
    await _change(
      (source) => source.takeVariant(widget.board.project, widget.plan, variant.name, plan.answer.revision),
      done: 'The plan runs with the inputs of $shown.',
      undone: 'Not taken over',
      again: 'take the variant over',
    );
  }

  Future<void> _remove(PlanVariant variant) async {
    if (_busy) return;
    final shown = planningShown(variant.name, multiline: false);
    final sure = await _sure(
      title: 'Remove the variant $shown?',
      words: 'The plan stays as it is.',
      keep: 'Keep it',
      go: 'Remove',
      key: const Key('plan-variants-remove-sure'),
    );
    if (!sure || !mounted) return;
    await _change(
      (source) => source.removeVariant(widget.board.project, widget.plan, variant.name),
      done: '$shown is removed.',
      undone: 'Not removed',
    );
  }

  /// The name field with its button, what became of the last change, and the variants or how to keep a first one.
  List<Widget> _running(ThemeData theme, PlanRead plan) => [
    Wrap(
      spacing: Space.small,
      runSpacing: Space.small,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        SizedBox(
          width: 320,
          child: TextField(
            key: const Key('plan-variants-name'),
            controller: _name,
            decoration: const InputDecoration(
              labelText: 'Name of the variant',
              isDense: true,
              border: OutlineInputBorder(),
            ),
            onSubmitted: (_) => unawaited(_keep()),
          ),
        ),
        ValueListenableBuilder(
          valueListenable: _name,
          builder: (context, name, _) => FilledButton.tonal(
            key: const Key('plan-variants-keep'),
            onPressed: _busy || name.text.trim().isEmpty ? null : () => unawaited(_keep()),
            child: const Text('Keep present inputs'),
          ),
        ),
      ],
    ),
    if (_said case final said?)
      KeyedSubtree(
        key: _saidAt,
        child: Text(
          said.words,
          key: const Key('plan-variants-said'),
          style: said.failed ? TextStyle(color: theme.colorScheme.error) : null,
        ),
      ),
    if (_nowFailed case final why?)
      Text(
        'What the variant opened gives now was not computed: $why',
        key: const Key('plan-variants-now-failed'),
        style: TextStyle(color: theme.colorScheme.error),
      ),
    if (_variants.isEmpty)
      const Text(
        "A variant is a copy of the plan's inputs under a name, with the ends they give: name one above to keep the "
        'first.',
        key: Key('plan-variants-empty'),
      )
    else
      LayoutBuilder(
        builder: (context, box) => PlanVariantsTable(
          plan: plan,
          variants: _variants,
          opened: _opened,
          now: _now,
          nowFailed: _nowFailed != null,
          narrow: box.maxWidth < PlanGantt.narrow,
          onOpen: _open,
          onTake: _busy ? null : (variant) => unawaited(_take(variant)),
          onRemove: _busy ? null : (variant) => unawaited(_remove(variant)),
        ),
      ),
  ];

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final plan = _plan;
    final failed = _failed;
    final Widget body;
    if (widget.board.runs.planner is NoPlanner) {
      body = const Text('This planner keeps no plan.', key: Key('plan-variants-unsupported'));
    } else if (failed?.plansNeedHomeserver ?? false) {
      body = PlansNeedHomeserver(host: widget.host, provider: widget.provider, readAgain: () => unawaited(_read()));
    } else if (failed?.name == 'NoPlan') {
      body = const Text('The planner no longer holds this plan.', key: Key('plan-variants-none'));
    } else if (plan == null && failed == null) {
      body = const Center(child: CircularProgressIndicator());
    } else {
      body = Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        spacing: Space.normal,
        children: [
          if (failed != null)
            Wrap(
              crossAxisAlignment: WrapCrossAlignment.center,
              spacing: Space.small,
              children: [
                Text(
                  'The plan and its variants were not read: ${_why(failed)}',
                  key: const Key('plan-variants-failed'),
                  style: TextStyle(color: theme.colorScheme.error),
                ),
                TextButton.icon(
                  key: const Key('plan-variants-read-again'),
                  onPressed: () => unawaited(_read()),
                  icon: const Icon(Icons.refresh, size: 18),
                  label: const Text('Read again'),
                ),
              ],
            ),
          if (plan != null && plan.answer.state != PlanState.running)
            const Text('This plan has ended, and its variants went with it.', key: Key('plan-variants-ended'))
          else if (plan != null)
            ..._running(theme, plan),
        ],
      );
    }
    final name = plan == null ? 'Plan ${widget.plan}' : plan.answer.name ?? 'Plan ${plan.answer.id}';
    return ColoredBox(
      color: theme.colorScheme.surface,
      child: SingleChildScrollView(
        key: const Key('plan-variants-page'),
        padding: const EdgeInsets.fromLTRB(Space.tight, Space.tight, Space.normal, Space.normal),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            TextButton.icon(
              key: const Key('plan-variants-back'),
              onPressed: widget.onBack,
              icon: const Icon(Icons.arrow_back),
              label: const Text('Back to the plan'),
            ),
            Padding(
              padding: const EdgeInsets.fromLTRB(Space.small, Space.small, 0, Space.normal),
              child: Text(
                'Variants of ${planningShown(name, multiline: false)}',
                key: const Key('plan-variants-title'),
                style: theme.textTheme.titleLarge,
              ),
            ),
            Padding(
              padding: const EdgeInsets.only(left: Space.small),
              child: body,
            ),
          ],
        ),
      ),
    );
  }
}

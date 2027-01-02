/// The Plans page: every plan the planner of a machine keeps, of every project it plans there, from which each plan
/// opens into the plan view, a draft with its issues and open checks, and a draft is released or deleted. New plan
/// makes an empty draft and opens it. The page itself draws no plan.
library;

import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDraft, PlanSummary, PlansList;

import '../shared/client.dart';
import '../shared/hooks.dart';
import '../shared/reading.dart';
import 'plan_draft.dart';
import 'plan_keys.dart';
import 'plan_read.dart';
import 'plans_need_homeserver.dart';
import 'plans_read.dart';
import 'planner_source.dart';
import 'ui/plan_release_dialog.dart';
import 'ui/plan_keys_notice.dart';

/// Which plans the page lists, by their state.
enum PlansShown { all, running, drafts, ended }

/// How the page orders its plans.
enum PlansSort { state, name, project, end }

/// The page's colors, as the design names them.
abstract final class _Colors {
  static const ink = Color(0xFF1B1F33);
  static const muted = Color(0xFF464E70);
  static const faint = Color(0xFF6B7396);
  static const line = Color(0xFFE1E4F0);
  static const field = Color(0xFFC6CBE0);
  static const head = Color(0xFFECEEF6);
  static const iconBack = Color(0xFFF6F7FC);
  static const accent = Color(0xFF006872);
  static const runningBack = Color(0xFFD6F5F7);
  static const runningInk = Color(0xFF00474E);
  static const draftBack = Color(0xFFFFF1D6);
  static const draftInk = Color(0xFF6B3F00);
  static const draftIcon = Color(0xFF8A5300);
  static const endedBack = Color(0xFFECEEF6);
  static const needsBack = Color(0xFFFFE8F7);
  static const needsInk = Color(0xFFA3127F);
  static const switchOn = Color(0xFFA6F9FF);
}

/// Below this width a row's buttons stand under its words and the fold's columns stand one under the other.
const _narrow = 600.0;

/// The width the state switch takes as one pill of four; below it the switch stands in two rows.
const _switchWide = 440.0;

/// Lists every plan of [plans], read anew each time the page is shown. The page of another machine's plans starts
/// anew: nothing chosen on one machine's page, its state, filter, sort, folds or words, stands on another's.
class PlansPage extends StatelessWidget {
  const PlansPage({
    super.key,
    required this.plans,
    required this.onOpen,
    this.machine,
    this.host,
    this.provider = '',
    this.keys,
    this.projects = const [],
    this.sortKept,
    this.keepSort,
    this.pageButton,
    this.pageNote,
    this.now,
  });

  /// The machine's plans, read through its planner.
  final PlanningPlans plans;

  /// Opens a plan in the plan view: a running or ended one as its picture, a draft with its issues and checks.
  final void Function(PlanSummary plan) onOpen;

  /// The machine's name, or null for this machine.
  final String? machine;

  /// The window, whose Installation entry of [provider] is offered where plans need the homeserver.
  final PlanningHost? host;

  /// The machine as the window's connection names it; empty where none is known.
  final String provider;

  /// Where the keys of a released plan are certified; null where the window certifies none.
  final PlanKeys? keys;

  /// The projects a new plan may be made for.
  final List<String> projects;

  /// The sort kept for this machine, by its name; null for the first, by state.
  final String? sortKept;

  /// Keeps the sort chosen for this machine.
  final void Function(String sort)? keepSort;

  /// The window's own button and words for the page, shown beside and under the breadcrumb.
  final Widget? pageButton;
  final Widget? pageNote;

  /// The clock the times are said against; the system's when null.
  final DateTime Function()? now;

  @override
  Widget build(BuildContext context) => _PlansView(key: ObjectKey(plans), page: this);
}

/// The page over one machine's plans, keyed by them.
class _PlansView extends StatefulWidget {
  const _PlansView({super.key, required this.page});

  final PlansPage page;

  @override
  State<_PlansView> createState() => _PlansPageState();
}

class _PlansPageState extends State<_PlansView> {
  PlansPage get _page => widget.page;

  PlansShown _shown = PlansShown.all;
  late PlansSort _sort = PlansSort.values.asNameMap()[_page.sortKept] ?? PlansSort.state;
  final _filter = TextEditingController();
  final _unfolded = <String>{};

  /// The checks a refused release named, by the draft, shown in its row where the list read named none.
  final _refused = <String, List<String>>{};

  /// What the last action of the page answered, or null.
  String? _said;

  /// The plan an action is under way for.
  String? _busy;

  DateTime get _now => (_page.now ?? DateTime.now)();

  String get _where => _page.machine ?? 'this machine';

  @override
  void initState() {
    super.initState();
    // Read after the first frame: the page is built within the screen's build, which the answer must not change.
    WidgetsBinding.instance.addPostFrameCallback((_) {
      // A read the block began as the page opened is the page's own.
      if (mounted && !_page.plans.reading) unawaited(_page.plans.read());
    });
  }

  @override
  void dispose() {
    _filter.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: Listenable.merge([_page.plans, _filter]),
    builder: (context, _) {
      final plans = _page.plans;
      // Without the homeserver the machine keeps no plan; the notice scrolls by itself.
      if (plans.failed?.plansNeedHomeserver ?? false) {
        return Padding(
          key: const Key('plans-page'),
          padding: const EdgeInsets.fromLTRB(24, 20, 24, 0),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              _crumb(),
              ?_page.pageNote,
              Expanded(
                child: PlansNeedHomeserver(
                  host: _page.host,
                  provider: _page.provider,
                  readAgain: () => unawaited(plans.read()),
                ),
              ),
            ],
          ),
        );
      }
      return SingleChildScrollView(
        key: const Key('plans-page'),
        padding: const EdgeInsets.fromLTRB(24, 20, 24, 40),
        child: Align(
          alignment: Alignment.topLeft,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 1040),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                _crumb(),
                ?_page.pageNote,
                const SizedBox(height: 16),
                Align(
                  alignment: Alignment.topLeft,
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 760),
                    child: Text(
                      'Every plan the planner of $_where keeps, of every project it plans here. A project may run '
                      'several plans side by side; a draft is released once its checks are settled.',
                      key: const Key('plans-intro'),
                      style: const TextStyle(fontSize: 14, height: 1.5, color: _Colors.muted),
                    ),
                  ),
                ),
                const SizedBox(height: 16),
                _section(plans),
                if (_said case final said?) ...[
                  const SizedBox(height: 12),
                  Text(
                    said,
                    key: const Key('plans-said'),
                    style: const TextStyle(color: _Colors.needsInk),
                  ),
                ],
                const SizedBox(height: 16),
                _foot(plans),
              ],
            ),
          ),
        ),
      );
    },
  );

  Widget _crumb() => Wrap(
    key: const Key('plans-crumb'),
    crossAxisAlignment: WrapCrossAlignment.center,
    spacing: 6,
    children: [
      Text(_where, style: const TextStyle(fontSize: 15, color: _Colors.muted)),
      const Text('›', style: TextStyle(fontSize: 15, color: _Colors.faint)),
      const Text(
        'Plans',
        style: TextStyle(fontSize: 15, color: _Colors.ink, fontWeight: FontWeight.w500),
      ),
      ?_page.pageButton,
    ],
  );

  Widget _section(PlanningPlans plans) {
    final list = plans.list;
    return Container(
      decoration: BoxDecoration(
        color: Colors.white,
        border: Border.all(color: _Colors.line),
        borderRadius: BorderRadius.circular(12),
      ),
      clipBehavior: Clip.antiAlias,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          _head(list),
          if (list == null)
            _unread(plans)
          else ...[
            if (plans.failed case final failed?)
              _note(
                'plans-stale',
                'The plans could not be read again: ${planningShown(failed.toString(), multiline: false)}. '
                    'They stand as read last.',
              ),
            ..._rows(list),
          ],
        ],
      ),
    );
  }

  Widget _head(PlansList? list) {
    final all = list?.plans ?? const <PlanSummary>[];
    final running = all.where((plan) => plan.isRunning).length;
    final drafts = all.where((plan) => plan.isDraft).length;
    final projects = list?.projects.length ?? 0;
    return Container(
      color: _Colors.head,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
      child: Wrap(
        spacing: 12,
        runSpacing: 12,
        crossAxisAlignment: WrapCrossAlignment.center,
        children: [
          Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                'Plans on $_where',
                key: const Key('plans-title'),
                style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w600, color: _Colors.ink),
              ),
              if (list != null)
                Text(
                  '${_count(all.length, 'plan')} of ${_count(projects, 'project')} · $running running · '
                  '${_count(drafts, 'draft')}',
                  key: const Key('plans-counts'),
                  style: const TextStyle(fontSize: 13, color: _Colors.muted),
                ),
            ],
          ),
          _switch(),
          SizedBox(
            width: 200,
            height: 40,
            child: TextField(
              key: const Key('plans-filter'),
              controller: _filter,
              style: const TextStyle(fontSize: 14),
              decoration: InputDecoration(
                hintText: 'Filter',
                prefixIcon: const Icon(Icons.search, size: 18, color: _Colors.muted),
                isDense: true,
                contentPadding: const EdgeInsets.symmetric(horizontal: 10, vertical: 10),
                filled: true,
                fillColor: Colors.white,
                border: OutlineInputBorder(
                  borderRadius: BorderRadius.circular(8),
                  borderSide: const BorderSide(color: _Colors.field),
                ),
                enabledBorder: OutlineInputBorder(
                  borderRadius: BorderRadius.circular(8),
                  borderSide: const BorderSide(color: _Colors.field),
                ),
              ),
            ),
          ),
          _sortButton(),
          _newButton(),
        ],
      ),
    );
  }

  /// The state switch: one pill of four where it fits, else two rows of two, so no state is cut off.
  Widget _switch() => LayoutBuilder(
    builder: (context, constraints) {
      final segments = [for (final shown in PlansShown.values) _segment(shown)];
      return Container(
        decoration: BoxDecoration(
          border: Border.all(color: _Colors.faint),
          borderRadius: BorderRadius.circular(20),
        ),
        clipBehavior: Clip.antiAlias,
        child: constraints.maxWidth >= _switchWide
            ? Row(mainAxisSize: MainAxisSize.min, children: segments)
            : SizedBox(
                width: constraints.maxWidth,
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Row(children: [for (final segment in segments.take(2)) Expanded(child: segment)]),
                    const Divider(height: 1, thickness: 1, color: _Colors.faint),
                    Row(children: [for (final segment in segments.skip(2)) Expanded(child: segment)]),
                  ],
                ),
              ),
      );
    },
  );

  Widget _segment(PlansShown shown) => Material(
    color: shown == _shown ? _Colors.switchOn : Colors.white,
    child: InkWell(
      key: Key('plans-state ${shown.name}'),
      onTap: () => setState(() => _shown = shown),
      child: Container(
        constraints: const BoxConstraints(minHeight: 38),
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
        alignment: Alignment.center,
        child: Text(
          switch (shown) {
            PlansShown.all => 'All',
            PlansShown.running => 'Running',
            PlansShown.drafts => 'Drafts',
            PlansShown.ended => 'Ended',
          },
          textAlign: TextAlign.center,
          style: TextStyle(
            fontSize: 14,
            color: shown == _shown ? _Colors.runningInk : _Colors.ink,
            fontWeight: shown == _shown ? FontWeight.w600 : FontWeight.w400,
          ),
        ),
      ),
    ),
  );

  Widget _sortButton() => PopupMenuButton<PlansSort>(
    key: const Key('plans-sort'),
    tooltip: 'Sort the plans',
    onSelected: (sort) {
      setState(() => _sort = sort);
      _page.keepSort?.call(sort.name);
    },
    itemBuilder: (context) => [
      for (final sort in PlansSort.values)
        PopupMenuItem(value: sort, key: Key('plans-sort ${sort.name}'), child: Text('By ${sort.name}')),
    ],
    child: Container(
      height: 40,
      padding: const EdgeInsets.symmetric(horizontal: 10),
      decoration: BoxDecoration(
        color: Colors.white,
        border: Border.all(color: _Colors.field),
        borderRadius: BorderRadius.circular(8),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Text('Sorted by ${_sort.name}', style: const TextStyle(fontSize: 14, color: _Colors.ink)),
          const Icon(Icons.arrow_drop_down, size: 20, color: _Colors.ink),
        ],
      ),
    ),
  );

  Widget _newButton() {
    final projects = _page.projects;
    final style = FilledButton.styleFrom(
      backgroundColor: _Colors.accent,
      foregroundColor: Colors.white,
      minimumSize: const Size(0, 40),
      padding: const EdgeInsets.symmetric(horizontal: 18),
      // From the theme's label style, so the button takes the window's font.
      textStyle: Theme.of(context).textTheme.labelLarge?.copyWith(fontSize: 14, fontWeight: FontWeight.w500),
    );
    const label = Text('+ New plan');
    if (projects.length == 1) {
      return FilledButton(
        key: const Key('plans-new'),
        style: style,
        onPressed: () => unawaited(_new(projects.single)),
        child: label,
      );
    }
    // With several projects the person names the project of the new draft first.
    return MenuAnchor(
      menuChildren: [
        for (final project in projects)
          MenuItemButton(
            key: Key('plans-new $project'),
            onPressed: () => unawaited(_new(project)),
            child: Text(project),
          ),
      ],
      builder: (context, menu, _) => FilledButton(
        key: const Key('plans-new'),
        style: style,
        onPressed: projects.isEmpty ? null : () => menu.isOpen ? menu.close() : menu.open(),
        child: label,
      ),
    );
  }

  Widget _unread(PlanningPlans plans) {
    final failed = plans.failed;
    if (failed == null && !plans.offered) {
      return _note('plans-unreached', 'The planner of $_where is not reached, so no plan can be read.', again: true);
    }
    if (failed == null) return _note('plans-reading', 'Reading the plans of $_where…');
    return _note(
      'plans-unreached',
      'The plans of $_where could not be read: ${planningShown(failed.toString(), multiline: false)}',
      again: true,
    );
  }

  Widget _note(String key, String words, {bool again = false}) => Container(
    decoration: const BoxDecoration(
      border: Border(top: BorderSide(color: _Colors.line)),
    ),
    padding: const EdgeInsets.all(16),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          words,
          key: Key(key),
          style: const TextStyle(fontSize: 14, color: _Colors.muted),
        ),
        if (again)
          TextButton(
            key: const Key('plans-read'),
            onPressed: _page.plans.reading ? null : () => unawaited(_page.plans.read()),
            child: const Text('Read again'),
          ),
      ],
    ),
  );

  List<Widget> _rows(PlansList list) {
    _titles = {for (final plan in list.plans) plan: list.titleOf(plan, now: _now)};
    final words = _filter.text.toLowerCase().split(RegExp(r'\s+')).where((word) => word.isNotEmpty).toList();
    final shown = [
      for (final plan in list.plans)
        if (_inState(plan) && words.every(_haystack(plan).contains)) plan,
    ]..sort(_compare);
    if (list.plans.isEmpty) return [_note('plans-none', 'The planner of $_where keeps no plan yet.')];
    if (shown.isEmpty) return [_note('plans-none', 'No plan matches.')];
    return [for (final plan in shown) _PlanRow(key: Key('plans-row ${plan.id}'), plan: plan, page: this)];
  }

  bool _inState(PlanSummary plan) => switch (_shown) {
    PlansShown.all => true,
    PlansShown.running => plan.isRunning,
    PlansShown.drafts => plan.isDraft,
    PlansShown.ended => plan.isEnded,
  };

  /// Each listed plan's name, by which the page shows, finds and sorts it.
  Map<PlanSummary, String> _titles = const {};

  String _title(PlanSummary plan) => _titles[plan] ?? plan.title;

  String _haystack(PlanSummary plan) => [
    _title(plan),
    plan.project,
    for (final story in plan.stories) ...[story.id, ?story.title],
  ].join('\n').toLowerCase();

  int _compare(PlanSummary a, PlanSummary b) {
    int byState() => _rank(a).compareTo(_rank(b));
    int byName() => _title(a).toLowerCase().compareTo(_title(b).toLowerCase());
    int byProject() => a.project.compareTo(b.project);
    int byEnd() {
      final left = a.endedAt ?? a.endsAt;
      final right = b.endedAt ?? b.endsAt;
      return left.compareTo(right);
    }

    final order = switch (_sort) {
      PlansSort.state => [byState, byName],
      PlansSort.name => [byName, byState],
      PlansSort.project => [byProject, byState, byName],
      PlansSort.end => [byEnd, byName],
    };
    for (final each in order) {
      final told = each();
      if (told != 0) return told;
    }
    return a.id.compareTo(b.id);
  }

  static int _rank(PlanSummary plan) => plan.isRunning
      ? 0
      : plan.isDraft
      ? 1
      : 2;

  Widget _foot(PlanningPlans plans) {
    final at = plans.readAt;
    if (at == null) return const SizedBox.shrink();
    final minutes = _now.difference(at).inMinutes;
    final when = minutes < 1
        ? 'just now'
        : minutes < 60
        ? '$minutes min ago'
        : 'at ${_clock(at, withToday: false)}';
    return Text(
      'Read from the planner of $_where · $when',
      key: const Key('plans-foot'),
      style: const TextStyle(fontSize: 12, color: _Colors.faint),
    );
  }

  /// [at] in local time to the minute: on today's date its time alone, or `today` before it where [withToday]; on the
  /// day before or after `yesterday` or `tomorrow`; else its date.
  String _clock(DateTime at, {bool withToday = false}) {
    final local = at.toLocal();
    final now = _now.toLocal();
    String two(int value) => value.toString().padLeft(2, '0');
    final time = '${two(local.hour)}:${two(local.minute)}';
    final days = DateTime(local.year, local.month, local.day).difference(DateTime(now.year, now.month, now.day)).inDays;
    return switch (days) {
      0 => withToday ? 'today $time' : time,
      1 => 'tomorrow $time',
      -1 => 'yesterday $time',
      _ => '${local.year}-${two(local.month)}-${two(local.day)} $time',
    };
  }

  Future<void> _act(String plan, Future<void> Function(PlannerSource source) action) async {
    final source = _page.plans.sourceOf();
    if (source == null) {
      setState(() => _said = 'The planner of $_where is not reached.');
      return;
    }
    setState(() {
      _busy = plan;
      _said = null;
    });
    try {
      await action(source);
    } on PlanningRefusal catch (refusal) {
      if (mounted) setState(() => _said = planningShown(refusal.toString(), multiline: false));
    } on PlanningUnsupported catch (unsupported) {
      if (mounted) setState(() => _said = planningShown(unsupported.words, multiline: false));
    } finally {
      if (mounted) setState(() => _busy = null);
    }
    await _page.plans.read();
  }

  /// The drafts whose release is being read or asked; a second press on one of them does nothing.
  final _releasing = <String>{};

  Future<void> _release(PlanSummary plan) async {
    if (!_releasing.add(plan.id)) return;
    try {
      await _releaseOnce(plan);
    } finally {
      _releasing.remove(plan.id);
    }
  }

  Future<void> _releaseOnce(PlanSummary plan) async {
    final keys = _page.keys;
    final source = _page.plans.sourceOf();
    if (source == null) {
      setState(() => _said = 'The planner of $_where is not reached.');
      return;
    }
    // The dialog proposes from the draft as the planner reads it now, and the release names the revision read.
    final PlanDraft draft;
    try {
      draft = await source.readDraft(plan.project, plan.id);
    } on PlanningRefusal catch (refusal) {
      if (mounted) setState(() => _said = planningShown('Not released: ${refusal.description}', multiline: false));
      return;
    }
    if (!mounted) return;
    if (!draft.releasable) {
      // A draft with a check open opens no dialog: the checks that wait stand in its fold, opened.
      setState(() {
        _refused[plan.id] = [for (final check in draft.checks) check.listed];
        _unfolded.add(plan.id);
      });
      return;
    }
    // Read as releasable now, so what an earlier release was refused for is settled.
    setState(() => _refused.remove(plan.id));
    final asked = await askPlanRelease(
      context,
      keys: keys,
      project: plan.project,
      draft: draft,
      // From the draft as read now, which may have got a name since the list was read.
      title: draft.name ?? _page.plans.list?.draftTitle(plan.project, draft.id, draft.madeAt, now: _now),
    );
    if (!mounted || asked == null) return;
    String? said;
    await _act(plan.id, (source) async {
      try {
        final released = await source.releasePlan(
          plan.project,
          plan.id,
          draft.revision,
          end: asked.release.until,
          tokens: asked.release.tokens!,
          deputy: asked.deputy,
        );
        if (keys != null) {
          unawaited(
            keys.planReleased(source: source, project: plan.project, plan: released.plan.id, release: asked.release),
          );
        }
        // Each story or issue of no story the planner did not order is named, beside the plan that now runs.
        said = [
          'Released into the plan ${released.plan.name ?? released.plan.id}.',
          for (final order in released.refused) order.words,
        ].join(' ');
      } on PlanningRefusal catch (refusal) {
        final checks = planChecksOf(refusal);
        if (checks.isEmpty) rethrow;
        said = 'Not released: ${refusal.description}';
        // The checks the planner named stand in the draft's fold, opened, as a check the list named does.
        if (mounted) {
          setState(() {
            _refused[plan.id] = [for (final check in checks) check.listed];
            _unfolded.add(plan.id);
          });
        }
      }
    });
    if (said case final words? when mounted) setState(() => _said = planningShown(words, multiline: false));
  }

  Future<void> _new(String project) async {
    PlanSummary? made;
    await _act('new', (source) async => made = (await source.createDraft(project, const [])).summary(project));
    if (made case final draft? when mounted) _page.onOpen(draft);
  }

  Future<void> _delete(PlanSummary plan) async {
    final sure = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text('Delete the draft ${_title(plan)}?'),
        content: const Text('Its issues stay on the board as they are; nothing of the draft ran.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(context, false), child: const Text('Keep it')),
          TextButton(
            key: const Key('plans-delete-sure'),
            onPressed: () => Navigator.pop(context, true),
            child: const Text('Delete'),
          ),
        ],
      ),
    );
    if (sure != true || !mounted) return;
    await _act(plan.id, (source) => source.deleteDraft(plan.project, plan.id, plan.revision));
  }

  Future<void> _end(PlanSummary plan) async {
    final sure = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text('End the plan ${_title(plan)}?'),
        content: const Text('Tasks that run go on; work not started stays so, and joins a later plan only when added.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(context, false), child: const Text('Keep it running')),
          TextButton(
            key: const Key('plans-end-sure'),
            onPressed: () => Navigator.pop(context, true),
            child: const Text('End'),
          ),
        ],
      ),
    );
    if (sure != true || !mounted) return;
    await _act(plan.id, (source) => source.endPlan(plan.project, plan.id, plan.revision));
  }

  Future<void> _rename(PlanSummary plan) async {
    final field = TextEditingController(text: plan.name ?? '');
    final name = await showDialog<String>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Rename the plan'),
        content: TextField(key: const Key('plans-rename-field'), controller: field, autofocus: true),
        actions: [
          TextButton(onPressed: () => Navigator.pop(context), child: const Text('Cancel')),
          TextButton(
            key: const Key('plans-rename-set'),
            onPressed: () => Navigator.pop(context, field.text.trim()),
            child: const Text('Rename'),
          ),
        ],
      ),
    );
    field.dispose();
    if (!mounted || name == null || name.isEmpty || name == plan.name) return;
    await _act(plan.id, (source) => source.renamePlan(plan.project, plan.id, name, plan.revision));
  }

  void _fold(String plan) => setState(() => _unfolded.contains(plan) ? _unfolded.remove(plan) : _unfolded.add(plan));
}

/// One plan's row: its mark, words and buttons, and its fold.
class _PlanRow extends StatelessWidget {
  const _PlanRow({super.key, required this.plan, required this.page});

  final PlanSummary plan;
  final _PlansPageState page;

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    builder: (context, constraints) {
      final narrow = constraints.maxWidth < _narrow;
      final buttons = _buttons(context);
      final words = Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Wrap(
            spacing: 10,
            runSpacing: 4,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              Text(
                planningShown(page._title(plan), multiline: false),
                key: Key('plans-name ${plan.id}'),
                style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w600, color: _Colors.ink),
              ),
              _stateChip(),
              if (plan.needsYou > 0)
                _chip(
                  plan.needsYou == 1 ? '1 needs you' : '${plan.needsYou} need you',
                  _Colors.needsBack,
                  _Colors.needsInk,
                  Key('plans-needs ${plan.id}'),
                ),
            ],
          ),
          const SizedBox(height: 6),
          Text(
            _line(),
            key: Key('plans-line ${plan.id}'),
            style: const TextStyle(fontSize: 13, height: 1.45, color: _Colors.muted),
          ),
          ?_progress(),
          if (plan.isRunning)
            PlanStockNotice(
              keys: page._page.keys,
              source: page._page.plans.sourceOf(),
              project: plan.project,
              plan: plan.id,
              name: page._title(plan),
              end: plan.endsAt,
              tokens: plan.bounds.tokens,
              padding: const EdgeInsets.only(top: 6),
            ),
          if (narrow) ...[const SizedBox(height: 8), buttons],
        ],
      );
      return Container(
        decoration: const BoxDecoration(
          border: Border(top: BorderSide(color: _Colors.line)),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 14),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Container(
                    width: 40,
                    height: 40,
                    decoration: const BoxDecoration(color: _Colors.iconBack, shape: BoxShape.circle),
                    child: Icon(
                      Icons.tune,
                      size: 20,
                      color: plan.isRunning
                          ? _Colors.accent
                          : plan.isDraft
                          ? _Colors.draftIcon
                          : _Colors.faint,
                    ),
                  ),
                  const SizedBox(width: 14),
                  Expanded(child: words),
                  if (!narrow) ...[const SizedBox(width: 8), buttons],
                ],
              ),
            ),
            if (page._unfolded.contains(plan.id))
              Padding(padding: EdgeInsets.fromLTRB(narrow ? 16 : 70, 0, 16, 16), child: _fold(narrow)),
          ],
        ),
      );
    },
  );

  Widget _stateChip() {
    final (words, back, ink) = plan.isRunning
        ? ('Running', _Colors.runningBack, _Colors.runningInk)
        : plan.isDraft
        ? ('Draft', _Colors.draftBack, _Colors.draftInk)
        : ('Ended', _Colors.endedBack, _Colors.muted);
    return _chip(words, back, ink, Key('plans-chip ${plan.id}'));
  }

  static Widget _chip(String words, Color back, Color ink, Key key) => Container(
    key: key,
    padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 2),
    decoration: BoxDecoration(color: back, borderRadius: BorderRadius.circular(10)),
    child: Text(
      words,
      style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: ink),
    ),
  );

  /// The draft's open checks in words: the list's, or where it names none those its refused release named. Null where
  /// neither says anything.
  List<String>? get _checks => switch (plan.checks) {
    final checks? when checks.isNotEmpty => [for (final check in checks) check.text],
    final none => page._refused[plan.id] ?? (none == null ? null : const []),
  };

  String _line() {
    // The plan's stories alone: an issue of no story stands among them in the answer, but is no story.
    final stories = _count(plan.stories.where((each) => each.story != null).length, 'story', 'stories');
    final issues = _count(plan.issues, 'issue');
    final parts = <String>[planningShown(plan.project, multiline: false), stories];
    if (plan.isDraft) {
      parts.add(issues);
      // Checks the planner could not read for want of a board are not said at all, never as none open.
      if (_checks case final checks?) {
        // A draft of no issue is never ready: the planner refuses to release it.
        parts.add(switch (checks) {
          _ when plan.issues == 0 => 'no issue yet',
          [] => 'ready to release',
          _ =>
            '${_count(checks.length, 'check')} open: '
                '${checks.map((check) => planningShown(check, multiline: false)).toSet().join(' ')}',
        });
      }
    } else {
      // A built count the planner could not read is not said, never as 0.
      parts.add(switch (plan.built) {
        null => issues,
        final built when plan.issues > 0 && built == plan.issues => '$issues, all built',
        final built => '$issues, $built built',
      });
      if (plan.isRunning) {
        if (plan.startedAt case final started?) parts.add('since ${page._clock(started)}');
        parts.add('ends ${page._clock(plan.endsAt)}');
      } else if (plan.endedAt case final ended?) {
        parts.add('ended ${page._clock(ended, withToday: true)}');
      }
    }
    return parts.join(' · ');
  }

  Widget? _progress() {
    if (plan.isDraft) return null;
    final ended = plan.isEnded;
    final share = ended ? 1.0 : (plan.timeUsed ?? 0);
    final tokens = plan.tokensShare;
    final words = ended
        ? planningShown(plan.endedReason?.text ?? 'ended', multiline: false)
        : '${_percent(share)} of its time, '
              '${tokens == null ? 'its tokens not known' : '${_percent(tokens)} of its tokens'}';
    return Padding(
      padding: const EdgeInsets.only(top: 6),
      child: Wrap(
        spacing: 10,
        runSpacing: 4,
        crossAxisAlignment: WrapCrossAlignment.center,
        children: [
          SizedBox(
            width: 260,
            child: ClipRRect(
              borderRadius: BorderRadius.circular(3),
              child: LinearProgressIndicator(
                key: Key('plans-bar ${plan.id}'),
                value: share.clamp(0.0, 1.0),
                minHeight: 6,
                backgroundColor: _Colors.line,
                color: ended ? _Colors.faint : _Colors.accent,
              ),
            ),
          ),
          Text(
            words,
            key: Key('plans-share ${plan.id}'),
            style: const TextStyle(fontSize: 12, color: _Colors.muted),
          ),
        ],
      ),
    );
  }

  Widget _buttons(BuildContext context) {
    final busy = page._busy == plan.id;
    final unfolded = page._unfolded.contains(plan.id);
    final style = OutlinedButton.styleFrom(
      foregroundColor: _Colors.accent,
      backgroundColor: Colors.white,
      side: const BorderSide(color: _Colors.faint),
      shape: const StadiumBorder(),
      minimumSize: const Size(0, 36),
      padding: const EdgeInsets.symmetric(horizontal: 14),
      // From the theme's label style, so the button takes the window's font.
      textStyle: Theme.of(context).textTheme.labelLarge?.copyWith(fontSize: 13, fontWeight: FontWeight.w500),
    );
    // A Wrap, so a draft's four buttons take a second line where the row is narrow.
    return Wrap(
      spacing: 4,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        // A draft with no issue has nothing to release; the planner would refuse it as DraftEmpty. One with a check
        // open, its analysis's among them, waits, as its line and fold say; one whose checks were not read is left to
        // the planner to judge.
        if (plan.isDraft && plan.issues > 0 && (plan.checks?.isEmpty ?? true)) ...[
          OutlinedButton(
            key: Key('plans-release ${plan.id}'),
            style: style,
            onPressed: busy ? null : () => unawaited(page._release(plan)),
            child: const Text('Release'),
          ),
        ],
        OutlinedButton(
          key: Key('plans-open ${plan.id}'),
          style: style,
          onPressed: () => page._page.onOpen(plan),
          child: const Text('Open'),
        ),
        IconButton(
          key: Key('plans-fold ${plan.id}'),
          tooltip: unfolded ? 'Fold' : 'Unfold',
          color: _Colors.muted,
          onPressed: () => page._fold(plan.id),
          icon: Icon(unfolded ? Icons.expand_less : Icons.expand_more),
        ),
        // An ended plan allows no step, so it has no menu.
        if (!plan.isEnded)
          PopupMenuButton<String>(
            key: Key('plans-menu ${plan.id}'),
            tooltip: 'More',
            icon: const Icon(Icons.more_vert, color: _Colors.muted),
            enabled: !busy,
            onSelected: (choice) {
              if (choice == 'rename') unawaited(page._rename(plan));
              if (choice == 'end') unawaited(page._end(plan));
              if (choice == 'delete') unawaited(page._delete(plan));
            },
            // Only the steps the plan's state allows: a running plan is renamed or ended, a draft deleted.
            itemBuilder: (context) => [
              if (plan.isRunning) ...[
                PopupMenuItem(value: 'rename', key: Key('plans-rename ${plan.id}'), child: const Text('Rename')),
                PopupMenuItem(value: 'end', key: Key('plans-end ${plan.id}'), child: const Text('End the plan')),
              ],
              if (plan.isDraft)
                PopupMenuItem(
                  value: 'delete',
                  key: Key('plans-delete ${plan.id}'),
                  child: const Text('Delete the draft'),
                ),
            ],
          ),
      ],
    );
  }

  Widget _fold(bool narrow) {
    final columns = [
      _column('Stories', 'stories', [
        for (final story in plan.stories) planningShown(story.title ?? story.id, multiline: false),
        if (plan.stories.isEmpty) 'no story yet',
      ]),
      _column('Lanes', 'lanes', [
        for (final lane in plan.lanes)
          '${planningShown(lane.lane, multiline: false)} · ${_count(lane.subAgentsMost, 'sub-agent')}',
        if (plan.lanes.isEmpty) 'no lane yet',
      ]),
      _column('Bounds', 'bounds', _bounds()),
      if (_checks case final checks? when plan.isDraft && checks.isNotEmpty)
        _column('Checks', 'checks', [for (final words in checks) planningShown(words, multiline: false)]),
    ];
    if (narrow) {
      return Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          for (final (index, column) in columns.indexed) ...[if (index > 0) const SizedBox(height: 12), column],
        ],
      );
    }
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        for (final (index, column) in columns.indexed) ...[
          if (index > 0) const SizedBox(width: 16),
          Expanded(child: column),
        ],
      ],
    );
  }

  List<String> _bounds() {
    final end = plan.endsAt;
    final tokens = plan.bounds.tokens;
    final started = plan.startedAt;
    final span = started == null ? null : _span(end.difference(started));
    return [
      'ends ${page._clock(end, withToday: true)}',
      [?span, '${_tokens(tokens)} tokens'].join(', '),
    ];
  }

  Widget _column(String title, String name, List<String> lines) => Column(
    key: Key('plans-$name ${plan.id}'),
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      Text(
        title.toUpperCase(),
        style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: _Colors.faint, letterSpacing: 0.5),
      ),
      for (final line in lines) ...[
        const SizedBox(height: 6),
        Text(line, style: const TextStyle(fontSize: 13, color: _Colors.ink)),
      ],
    ],
  );
}

String _count(int count, String one, [String? many]) => count == 1 ? '1 $one' : '$count ${many ?? '${one}s'}';

String _percent(double share) => '${(share * 100).round()} %';

/// [span] in hours, with minutes where it is not whole.
String _span(Duration span) {
  final minutes = span.inMinutes;
  final hours = minutes ~/ 60;
  final rest = minutes % 60;
  return rest == 0 ? '$hours h' : '$hours h $rest min';
}

/// [tokens] in millions or thousands where they are whole enough to read.
String _tokens(int tokens) {
  if (tokens >= 1000000) {
    final millions = tokens / 1000000;
    return '${tokens % 1000000 == 0 ? millions.toStringAsFixed(0) : millions.toStringAsFixed(1)} M';
  }
  if (tokens >= 1000) return '${(tokens / 1000).round()} k';
  return '$tokens';
}

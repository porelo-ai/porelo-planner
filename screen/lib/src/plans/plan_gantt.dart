/// The plan as its picture: a line of what it reaches, a Gantt chart of the agents' lanes with their sub-agents, the
/// stories' ends on top, what each group waits for, the critical path, a legend and the stories in their order.
///
/// A bar tells its group on hover and opens it on a click. The time axis zooms with its slider or Ctrl and the wheel
/// and pans by dragging the empty chart, Shift and the wheel or its scrollbar. The person changes the plan here: a bar
/// dragged before another one, a story moved up or down in the stories' table, an issue or a whole story taken out by
/// its bar's menu, a lane's sub-agents changed with − and +, the WIP limit, the end and the usage, and issues added by
/// the picker. The screen computes no schedule: each change is sent to the planner, as the plan's order of its
/// issues or as its inputs, and the planner's answer drawn; the last changes are undone by sending what stood before.
library;

import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show PlanDraftIssue, PlanEvent, PlanInputsRequest, PlanSeen, PlanTokens;

import '../shared/client.dart';
import 'plan_deputy.dart';
import 'plan_durations.dart';
import 'plan_events.dart';
import 'plan_events_view.dart';
import 'plan_late.dart';
import 'plan_list.dart';
import 'plan_read.dart';
import 'plan_shift.dart';
import 'ui/weaker_protection.dart';

/// One row of the chart: an agent's lane, or one of its sub-agents' sub-lanes, or the row of the plan's deputy.
class PlanRow {
  const PlanRow(this.lane, this.subLane, this.placements, this.repository, {this.done = const []}) : deputy = false;

  /// The row of the plan's deputy, which is no lane.
  const PlanRow.deputy()
    : lane = 'Deputy',
      subLane = null,
      placements = const [],
      done = const [],
      repository = null,
      deputy = true;

  final bool deputy;

  final String lane;
  final String? subLane;
  final List<PlanPlaced> placements;

  /// What was built on it and is done.
  final List<PlanBuilt> done;

  /// The repository the lane's main row names below the agent.
  final String? repository;
}

/// The rows of [plan] in the order its lanes first appear, each lane's own row before its sub-lanes'; [added] names
/// sub-lanes per lane that are shown even while nothing is placed on them. With [done], each row has what was built on
/// it too, and one with nothing else left stays.
List<PlanRow> planRows(
  PlanRead plan, {
  Map<String, List<String>> added = const {},
  List<String> order = const [],
  bool done = false,
}) {
  // The lanes of [order] first and in it, so a lane keeps its place while its first bars leave the plan.
  final lanes = <String, Map<String?, List<PlanPlaced>>>{};
  final built = <(String, String?), List<PlanBuilt>>{};
  for (final each in done ? plan.done : const <PlanBuilt>[]) {
    built.putIfAbsent((each.answer.lane, each.answer.subLane), () => []).add(each);
  }
  final present = {for (final placed in plan.placements) placed.answer.lane, for (final (lane, _) in built.keys) lane};
  for (final lane in order) {
    if (present.contains(lane)) lanes[lane] = {null: []};
  }
  final repositories = <String, Set<String>>{};
  for (final placed in plan.placements) {
    lanes.putIfAbsent(placed.answer.lane, () => {null: []}).putIfAbsent(placed.answer.subLane, () => []).add(placed);
    if (placed.answer.repository case final repository?) {
      repositories.putIfAbsent(placed.answer.lane, () => {}).add(repository);
    }
  }
  for (final MapEntry(key: (lane, sub), value: each) in built.entries) {
    lanes.putIfAbsent(lane, () => {null: []}).putIfAbsent(sub, () => []);
    for (final PlanBuilt(:answer) in each) {
      if (answer.repository case final repository?) repositories.putIfAbsent(lane, () => {}).add(repository);
    }
  }
  for (final MapEntry(key: lane, value: subs) in added.entries) {
    for (final sub in subs) {
      lanes.putIfAbsent(lane, () => {null: []}).putIfAbsent(sub, () => []);
    }
  }
  String? named(String lane) => switch (repositories[lane]) {
    null => null,
    final Set<String> one when one.length == 1 => one.single,
    final Set<String> many => '${many.length} repositories',
  };
  return [
    for (final MapEntry(key: lane, value: subs) in lanes.entries)
      for (final MapEntry(key: sub, value: placed) in subs.entries)
        if (sub == null || placed.isNotEmpty || built.containsKey((lane, sub)) || (added[lane]?.contains(sub) ?? false))
          PlanRow(lane, sub, placed, sub == null ? named(lane) : null, done: built[(lane, sub)] ?? const []),
  ];
}

/// The color of each agent of [plan]: the one [kept] names, else the first free one from the place its name gives. The
/// agents the plan names since its start take theirs first, whether or not they have work in it now, so an agent keeps
/// its color as long as the plan exists. The row of a repository without an agent takes one after them, by the names
/// alone, and keeps it while the page stands.
Map<String, Color> planLaneColors(PlanRead plan, [Map<String, Color> kept = const {}]) {
  final colors = {...kept};
  final lanes = {
    for (final placed in plan.placements) placed.answer.lane,
    for (final built in plan.done) built.answer.lane,
    ...plan.answer.subAgentsMost.keys,
  };
  for (final lane in [
    ...[...?plan.answer.agents]..sort(),
    ...lanes.toList()..sort(),
  ]) {
    if (colors.containsKey(lane)) continue;
    final from = lane.codeUnits.fold<int>(0, (sum, unit) => (sum * 31 + unit) % 65521) % _laneStarts;
    final free = [
      for (var step = 0; step < _laneStarts; step++) _laneColors[(from + step) % _laneStarts],
      ..._laneColors.skip(_laneStarts),
    ].where((color) => !colors.containsValue(color));
    colors[lane] = free.firstOrNull ?? _laneColors[from];
  }
  return colors;
}

/// The color of each story of [plan]: the one [kept] names, else the first free one in the order the stories joined it,
/// which neither the order the person set nor a new end changes.
Map<String, Color> planStoryColors(PlanRead plan, [Map<String, Color> kept = const {}]) {
  final colors = {...kept};
  final joined = [...plan.stories]
    ..sort((a, b) {
      final at = a.answer.baseline.at.compareTo(b.answer.baseline.at);
      return at == 0 ? a.story.compareTo(b.story) : at;
    });
  for (final story in joined) {
    colors[story.story] ??=
        _storyColors.where((color) => !colors.containsValue(color)).firstOrNull ??
        _storyColors[colors.length % _storyColors.length];
  }
  return colors;
}

/// The local time of [at] as `Fri 14:00`.
String planClock(DateTime at) {
  final local = at.toLocal();
  const days = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];
  final hour = local.hour.toString().padLeft(2, '0');
  final minute = local.minute.toString().padLeft(2, '0');
  return '${days[local.weekday - 1]} $hour:$minute';
}

/// A span in hours and minutes, as `1h 30m`, `2h` or `45m`, its sign dropped.
String planSpan(Duration span) {
  final minutes = span.inMinutes.abs();
  final hours = minutes ~/ 60;
  final rest = minutes % 60;
  if (hours == 0) return '${rest}m';
  return rest == 0 ? '${hours}h' : '${hours}h ${rest}m';
}

/// A story's shift in words: `1h 30m late`, `45m early` or `on time`.
String planShiftWords(PlanStoryShift shift) =>
    shift.minutes == 0 ? 'on time' : '${planSpan(Duration(minutes: shift.minutes))} ${shift.late ? 'late' : 'early'}';

const _lateInk = Color(0xFFD1495B);
const _earlyInk = Color(0xFF2B9348);

const _storyColors = [
  Color(0xFF2F6FDE),
  Color(0xFFE0712C),
  Color(0xFF2A9D6F),
  Color(0xFFC2417A),
  Color(0xFF7A5AF0),
  Color(0xFFB58B00),
  Color(0xFF1F9BB5),
  Color(0xFF5F7D2A),
  Color(0xFF8A6A55),
  Color(0xFF607080),
];

/// The agents' colors: the stories' ten and six more, so a round's lanes rarely share one.
const _laneColors = [
  ..._storyColors,
  Color(0xFFD1495B),
  Color(0xFF3D5A80),
  Color(0xFF8E7DBE),
  Color(0xFF2B9348),
  Color(0xFFC77D2E),
  Color(0xFF4A4E69),
];

/// How many of them an agent's name may begin at; those after them are near the deputy's and the late mark's color, or
/// near one before them, and serve only once these are taken.
const _laneStarts = 9;
const _ghost = Color(0xFF8A93A3);
const _hatch = Color(0xFFC9CED8);
const _accent = Color(0xFF2F6FDE);
const _criticalInk = Color(0xFF1B1B1F);
const _criticalGlow = Color(0xFFE5383B);

/// Draws [plan] at [now]; [onOpen] is told the group a click opens.
class PlanGantt extends StatefulWidget {
  const PlanGantt({
    super.key,
    required this.plan,
    required this.now,
    this.onOpen,
    this.onIssue,
    this.onLink,
    this.onRename,
    this.onOrder,
    this.onInputs,
    this.onPick,
    this.onAdd,
    this.onAnalyze,
    this.events,
    this.durations,
    this.chat,
    this.asList = false,
  });

  final PlanRead plan;
  final DateTime now;
  final ValueChanged<PlanPlaced>? onOpen;

  /// Opens the issue of a mark of the plan's deputy, one that left the plan too; without it a mark opens nothing.
  final ValueChanged<String>? onIssue;

  /// Opens a story's or an issue's page on the tracker; without it no link is offered.
  final Future<void> Function(Uri link)? onLink;

  /// Gives the plan a new name; without it the name is shown, not edited.
  final Future<void> Function(String name)? onRename;

  /// Sends the plan's new order of its issues, each by its group, as the plan's input; an issue left out is taken
  /// out of the plan. The planner's new plan then comes as [plan]. Without it the order is shown, not changed, and
  /// nothing is taken out.
  final Future<void> Function(List<String> issues)? onOrder;

  /// Sends the inputs the person changed, a lane's sub-agents, the WIP limit, the end or the usage; the planner's new
  /// plan then comes as [plan]. Without it the inputs are shown, not changed.
  final Future<void> Function(PlanInputsRequest inputs)? onInputs;

  /// Lets the person pick issues, answering null when the person picked none; without it nothing is added.
  final Future<List<PlanDraftIssue>?> Function()? onPick;

  /// Adds the issues the person picked, to be placed as not analyzed; without it nothing is added.
  final Future<void> Function(List<PlanDraftIssue> issues)? onAdd;

  /// Has every agent with a lane analyze the plan anew, whose answer then comes as [plan]; without it the plan offers
  /// no analysis.
  final Future<void> Function(List<String> lanes)? onAnalyze;

  /// The plan's events read whole, for each story's shift and the events section; none while not read.
  final PlanEventList? events;

  /// Each size's 80th percentile, for the marks on running issues past it; none while not read.
  final PlanDurations? durations;

  /// The way to the plan's chat, shown beside its name; none where there is no way or no chat.
  final Widget? chat;

  /// Whether the plan is shown as a list, as its caller decides from the width of the page it lays out, so a plan and a
  /// draft turn to the list at the same width.
  final bool asList;

  static const double axisHeight = 30;

  /// The height of one story's line in the story timeline.
  static const double storyLine = 18;

  /// The least height the story timeline is dragged to; below its whole height its lines scroll.
  static const double storiesLeast = 30;

  /// The height of the story timeline, a line of [line] per story; none where [line] is 0, the timeline hidden.
  static double storiesHeightFor(int stories, double line) => line == 0 ? 0 : 6 + math.max(2, stories) * line;
  static const double rowHeight = 38;
  static const double labelWidth = 210;
  static double headerHeightFor(int stories, double line) => axisHeight + storiesHeightFor(stories, line);
  static const double mostZoom = 8;

  /// Below this width the plan is a list, not a chart.
  static const double narrow = 560;

  @override
  State<PlanGantt> createState() => _PlanGanttState();
}

/// What the pointer is over: a bar, a lane's wait, a story's mark, or something of the plan's deputy.
sealed class _Hit {}

class _BarHit extends _Hit {
  _BarHit(this.placed);
  final PlanPlaced placed;
}

/// The bar of a done issue: it tells and opens its issue, and is neither moved nor taken out.
class _DoneHit extends _Hit {
  _DoneHit(this.built);
  final PlanBuilt built;
}

class _DeputyHit extends _Hit {
  _DeputyHit(this.words, {this.issue, this.weaker});

  final String words;

  /// What the sign says of this run of it; null where nothing is to say.
  final String? weaker;

  /// The issue of the answer or report under the pointer; null on the bar, which opens nothing.
  final String? issue;
}

class _WaitHit extends _Hit {
  _WaitHit(this.placed, this.from, this.until);
  final PlanPlaced placed;
  final DateTime from;
  final DateTime until;
}

class _StoryHit extends _Hit {
  _StoryHit(this.story);
  final PlanStoryEnd story;
}

/// A change the person sent, named in words, with what stood before it: the order of the plan's issues, or the
/// inputs it set.
class _Change {
  _Change(this.what, {this.order, this.inputs});

  final String what;
  final List<String>? order;
  final PlanInputsRequest? inputs;
}

/// Places the tip at [at], and as much higher as it is long, since the legend below the chart is drawn over it.
class _TipPlace extends SingleChildLayoutDelegate {
  const _TipPlace(this.at, this.width);

  final Offset at;
  final double width;

  @override
  BoxConstraints getConstraintsForChild(BoxConstraints constraints) => BoxConstraints.tightFor(width: width);

  @override
  Offset getPositionForChild(Size size, Size childSize) =>
      Offset(at.dx, math.min(at.dy, size.height - childSize.height));

  @override
  bool shouldRelayout(_TipPlace old) => old.at != at || old.width != width;
}

class _PlanGanttState extends State<PlanGantt> {
  late final ScrollController _across = ScrollController()..addListener(() => setState(() {}));
  PlanRead get _plan => widget.plan;

  /// Whether the chart has the deputy's row and marks. A draft names its deputy for its release alone: none worked yet.
  bool get _showsDeputy => _plan.deputy != null && _plan.answer.state != 'DRAFT';
  late List<String> _rank = _ranked(widget.plan);
  late Map<String, Color> _colors = planLaneColors(widget.plan);
  late Map<String, Color> _storyColorOf = planStoryColors(widget.plan);
  double _zoom = 1;

  /// The widths of the stories' columns: story, size, priority, duration, issues, start, built, lane; each heading's
  /// edge drags its own.
  final List<double> _columns = [520, 56, 80, 90, 60, 100, 100, 420];

  /// The stories opened in the table to show their issues.
  final Set<String> _open = {};

  /// The height the stories take below the splitter.
  double _storiesHeight = 260;

  // The story timeline above the lanes and the story details below the plan, each shown on demand; the timeline's
  // line height, dragged at its lower edge.
  bool _timeline = false;
  bool _details = false;
  double get _line => _timeline ? PlanGantt.storyLine : 0;

  // The timeline's shown height, dragged at its lower edge, null for all its lines; below that its lines scroll.
  double? _timelineShown;
  late final ScrollController _timelineScroller = ScrollController()..addListener(() => setState(() {}));

  double get _timelineWhole => PlanGantt.storiesHeightFor(_plan.stories.length, _line);

  double get _timelineHeight =>
      _timeline ? math.min(_timelineWhole, math.max(PlanGantt.storiesLeast, _timelineShown ?? _timelineWhole)) : 0;

  double get _timelineScroll => _timelineScroller.hasClients ? _timelineScroller.offset : 0;
  bool _needs = true;
  bool _critical = false;

  // The plan's events below the plan, shown on demand or by a story's link, which marks the event it follows.
  bool _events = false;
  int? _eventMarked;
  double _eventsHeight = 220;

  Set<String> get _storyIds => {for (final story in _plan.stories) story.story};

  // The shifts and late marks of the plan, its events, durations and time they were computed for: computed once per
  // read, not on every pointer move.
  (PlanRead, PlanEventList?, PlanDurations?, DateTime)? _marksFor;
  Map<String, PlanStoryShift> _shiftsKept = const {};
  Map<String, PlanLate> _lateKept = const {};

  void _marks() {
    final key = _marksFor;
    if (key != null &&
        identical(key.$1, _plan) &&
        identical(key.$2, widget.events) &&
        identical(key.$3, widget.durations) &&
        key.$4 == widget.now) {
      return;
    }
    final events = widget.events?.events ?? const <PlanEvent>[];
    final stories = _storyIds;
    final keptFrom = widget.events?.startsAt == null || events.isEmpty ? null : events.first.time;
    _shiftsKept = {
      for (final story in _plan.stories) story.story: ?planStoryShift(story, events, stories, _plan.answer.id),
    };
    _lateKept = {
      if (widget.durations case final durations?)
        for (final placed in _plan.placements)
          placed.answer.group: ?planLate(placed, events, durations, widget.now, keptFrom: keptFrom),
    };
    _marksFor = (_plan, widget.events, widget.durations, widget.now);
  }

  /// Each story's shift against its baseline end, by story; none without a baseline.
  Map<String, PlanStoryShift> get _shifts {
    _marks();
    return _shiftsKept;
  }

  /// The running issues past their size's 80th percentile, by group.
  Map<String, PlanLate> get _late {
    _marks();
    return _lateKept;
  }

  _Hit? _hovered;
  Offset _hoveredAt = Offset.zero;

  // The plan's name: shown, and while edited a field of its own; a rename the window has not yet answered stays shown.
  bool _naming = false;
  String? _renamed;

  /// Why the last rename was refused, shown under the name's field until the next try.
  String? _renameRefused;
  late final TextEditingController _nameField = TextEditingController();

  static Object? _hitKey(_Hit? hit) => switch (hit) {
    _BarHit(:final placed) => ('bar', placed.answer.group),
    _DoneHit(:final built) => ('done', built.answer.group, built.start),
    _WaitHit(:final placed) => ('wait', placed.answer.group),
    _DeputyHit(:final words) => ('deputy', words),
    _StoryHit(:final story) => ('story', story.story),
    null => null,
  };

  /// Shows the tip of what the pointer is over, where it first came onto it; nothing over the chart's background.
  void _hover(_Hit? hit, Offset at) {
    if (hit == null) {
      if (_hovered != null) setState(() => _hovered = null);
      return;
    }
    if (_hitKey(hit) == _hitKey(_hovered)) return;
    setState(() {
      _hovered = hit;
      _hoveredAt = at;
    });
  }

  String? _story;
  PlanPlaced? _dragged;
  Offset _dragAt = Offset.zero;

  /// Why the planner refused the last change sent, naming the change, shown under the toolbar until the next.
  String? _orderRefused;

  /// Whether a change was sent and its answer not yet drawn; no further change is sent meanwhile.
  bool _sending = false;

  /// Whether an analysis runs; nothing is taken out of the plan meanwhile.
  bool _analyzing = false;

  /// The lanes in the order they first came, so a lane keeps its place while its bars change.
  late List<String> _lanes = _lanesOf(widget.plan, const []);

  /// Each lane's sub-agents as the person last set them, shown while the planner placed nothing on some of them.
  final Map<String, int> _subsSet = {};

  /// The changes sent, last on top, each with what stood before it, which an undo sends back.
  final List<_Change> _undo = [];

  /// The stories in the plan's own order, which the person sets and the planner answers.
  static List<String> _ranked(PlanRead plan) => [for (final story in plan.stories) story.story];

  static List<String> _lanesOf(PlanRead plan, List<String> known) => [
    ...known,
    for (final lane in {
      for (final placed in plan.placements) placed.answer.lane,
      for (final built in plan.done) built.answer.lane,
    })
      if (!known.contains(lane)) lane,
  ];

  /// The groups not analyzed yet, which the planner placed for their size's rough minutes alone.
  Set<String> get _unanalyzed => {
    for (final placed in _plan.placements)
      if (placed.answer.reason.code == 'NOT_ANALYZED') placed.answer.group,
  };

  @override
  void didUpdateWidget(PlanGantt old) {
    super.didUpdateWidget(old);
    if (old.plan != widget.plan) {
      _rank = _ranked(widget.plan);
      final same = old.plan.answer.id == widget.plan.answer.id;
      _colors = planLaneColors(widget.plan, same ? _colors : const {});
      _storyColorOf = planStoryColors(widget.plan, same ? _storyColorOf : const {});
      _lanes = _lanesOf(widget.plan, _lanes);
      // A plan read again carries the name the planner keeps, the person's own rename included.
      _renamed = null;
      // A story the plan no longer holds would dim every bar, and a tip would name what is gone.
      final stories = {for (final story in widget.plan.stories) story.story};
      final groups = {for (final placed in widget.plan.placements) placed.answer.group};
      final done = {for (final built in widget.plan.done) (built.answer.group, built.start)};
      if (!stories.contains(_story)) _story = null;
      _hovered = switch (_hovered) {
        _BarHit(:final placed) || _WaitHit(:final placed) when !groups.contains(placed.answer.group) => null,
        _DoneHit(:final built) when !done.contains((built.answer.group, built.start)) => null,
        _StoryHit(:final story) when !stories.contains(story.story) => null,
        final hit => hit,
      };
    }
  }

  /// The plan's issues in its order, each by its group, in the order of the stories' table; a step is not named,
  /// it goes with its issue.
  List<String> get _issueOrder => [
    for (final owner in [
      ..._rank,
      for (final story in _plan.stories)
        if (!_rank.contains(story.story)) story.story,
    ])
      for (final placed in _plan.placements)
        if (placed.answer.parent == null && placed.story == owner) placed.answer.group,
  ];

  /// Words for a refusal of [what].
  static String _refusalWords(String what, Object refusal) => switch (refusal) {
    PlanningRefusal(name: 'PlanChanged') =>
      '$what was not made: the plan changed since it was read. It is drawn as the planner holds it now; make the '
          'change again.',
    PlanningRefusal(:final description) when description.isNotEmpty => '$what was not made: $description',
    PlanningRefusal(:final name) => '$what was not made: the planner refused it as $name.',
    PlanningUnsupported(:final words) => '$what was not made: $words.',
    _ => '$what was not sent: $refusal',
  };

  /// Sends a change through [send], keeping [before], what stood before it, for an undo; a refusal names [what] and
  /// why.
  Future<void> _send(String what, Future<void> Function() send, {_Change? before}) async {
    if (_sending) return;
    setState(() {
      _sending = true;
      _orderRefused = null;
    });
    try {
      await send();
      if (before != null) {
        _undo.add(before);
        if (_undo.length > 20) _undo.removeAt(0);
      }
    } on Object catch (refusal) {
      if (!mounted) return;
      setState(() {
        _rank = _ranked(widget.plan);
        _orderRefused = _refusalWords(what, refusal);
      });
    } finally {
      if (mounted) setState(() => _sending = false);
    }
  }

  /// Sends [issues] as the plan's order of its issues, with [before] as the order that stood before it, the plan's
  /// own where none is given; a change that is not [undoable] is kept for no undo.
  Future<void> _sendOrder(String what, List<String> issues, {List<String>? before, bool undoable = true}) async {
    final order = widget.onOrder;
    if (order == null) return;
    final was = before ?? _issueOrder;
    await _send(what, () => order(issues), before: undoable ? _Change(what, order: was) : null);
  }

  /// Sends [inputs] as the plan's inputs, with [before] as what stood before them.
  Future<void> _sendInputs(String what, PlanInputsRequest inputs, PlanInputsRequest before) async {
    final set = widget.onInputs;
    if (set == null || inputs.isEmpty) return;
    await _send(what, () => set(inputs), before: _Change(what, inputs: before));
  }

  /// Sends what stood before the last change, as a change of its own; an issue taken out since is left out of the
  /// order, one added since stays in it last.
  Future<void> _undoLast() async {
    if (_undo.isEmpty || _sending) return;
    final last = _undo.removeLast();
    final undoing = 'The undo of "${last.what}"';
    if (last.order case final order?) {
      final held = _issueOrder;
      final kept = [
        for (final group in order)
          if (held.contains(group)) group,
        for (final group in held)
          if (!order.contains(group)) group,
      ];
      final send = widget.onOrder;
      if (send != null) await _send(undoing, () => send(kept));
    }
    if (last.inputs case final inputs? when !inputs.isEmpty) {
      final send = widget.onInputs;
      if (send != null) {
        if (inputs.subAgents case final subs?) _subsSet.addAll(subs);
        await _send(undoing, () => send(inputs));
      }
    }
  }

  // ---- The person's changes ----

  Future<void> _pick() async {
    final chosen = await widget.onPick?.call();
    final add = widget.onAdd;
    if (chosen == null || chosen.isEmpty || add == null || !mounted) return;
    await _send('Adding ${chosen.length} ${chosen.length == 1 ? 'issue' : 'issues'}', () => add(chosen));
  }

  /// Takes the issues [groups] out of the plan, with their steps; asks first where an issue left in the plan waits
  /// for one of them. Sent as the plan's order without them.
  Future<void> _remove(Set<String> groups, String what) async {
    final gone = {
      ...groups,
      for (final p in _plan.placements)
        if (p.answer.parent != null && groups.contains(p.answer.parent)) p.answer.group,
    };
    final waiting = [
      for (final p in _plan.placements)
        if (!gone.contains(p.answer.group) && p.needs.any(gone.contains)) p.title,
    ];
    if (waiting.isNotEmpty) {
      final sure = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          key: const Key('plan-remove-ask'),
          title: Text('Remove $what from the plan?'),
          content: Text('${waiting.join(', ')} ${waiting.length == 1 ? 'waits' : 'wait'} for it. They will no longer.'),
          actions: [
            TextButton(
              key: const Key('plan-remove-keep'),
              onPressed: () => Navigator.of(context).pop(false),
              child: const Text('Keep it'),
            ),
            FilledButton(
              key: const Key('plan-remove-sure'),
              onPressed: () => Navigator.of(context).pop(true),
              child: const Text('Remove anyway'),
            ),
          ],
        ),
      );
      if (sure != true || !mounted) return;
    }
    // An order of issues taken out is not sent back by an undo: the planner holds them no longer.
    await _sendOrder('Removing $what', [
      for (final group in _issueOrder)
        if (!gone.contains(group)) group,
    ], undoable: false);
    if (mounted) setState(_undo.clear);
  }

  /// The menu of [placed]'s bar at [at]: takes its issue out of the plan, a sub-issue's step with its issue, since
  /// a step alone cannot go, or its whole story; an issue of no story is its own story.
  Future<void> _barMenu(PlanPlaced placed, Offset at) async {
    setState(() => _hovered = null);
    final issue = placed.issueGroup;
    final issueTitle = _plan.placements.where((p) => p.answer.group == issue).firstOrNull?.title ?? placed.title;
    final owner = _plan.stories.where((end) => end.story == placed.story).firstOrNull;
    final off = _analyzing || _sending || widget.onOrder == null;
    final overlay = Overlay.of(context).context.findRenderObject()! as RenderBox;
    final chosen = await showMenu<String>(
      context: context,
      position: RelativeRect.fromRect(at & const Size(1, 1), Offset.zero & overlay.size),
      items: [
        PopupMenuItem(
          key: const Key('plan-bar-remove-issue'),
          value: 'issue',
          enabled: !off,
          child: Text(
            placed.answer.parent == null
                ? 'Remove issue $issueTitle from plan'
                : 'Remove issue $issueTitle from plan, with this sub-issue',
          ),
        ),
        if (!(owner?.alone ?? false))
          PopupMenuItem(
            key: const Key('plan-bar-remove-story'),
            value: 'story',
            enabled: !off,
            child: Text('Remove whole story ${owner?.short ?? placed.story} from plan'),
          ),
      ],
    );
    if (!mounted) return;
    switch (chosen) {
      case 'issue':
        await _remove({issue}, issueTitle);
      case 'story':
        await _remove({
          for (final p in _plan.placements)
            if (p.story == placed.story && p.answer.parent == null) p.answer.group,
        }, 'story ${owner?.short ?? placed.story}');
    }
  }

  /// Has every agent with a lane analyze the plan; its answer comes as the plan read anew.
  Future<void> _analyze() async {
    final analyze = widget.onAnalyze;
    if (analyze == null || _analyzing) return;
    setState(() => _analyzing = true);
    try {
      await analyze({for (final p in _plan.placements) p.answer.lane}.toList());
    } on Object catch (refusal) {
      if (mounted) setState(() => _orderRefused = _refusalWords('The analysis', refusal));
    } finally {
      if (mounted) setState(() => _analyzing = false);
    }
  }

  /// Sends the order with [placed]'s issue moved before the bar that stands right of [point] in the row under it, or
  /// after that row's last bar; the planner chooses the lane, the order says only what comes first.
  Future<void> _drop(_GanttLayout layout, PlanPlaced placed, Offset point) async {
    final index = layout.rowAt(point.dy);
    if (index == null) return;
    final target = layout.rows[index];
    final moved = placed.issueGroup;
    final others = [
      for (final p in target.placements)
        if (p.issueGroup != moved) p,
    ]..sort((a, b) => (layout.barOf[a]?.left ?? 0).compareTo(layout.barOf[b]?.left ?? 0));
    final before = others.where((p) => (layout.barOf[p]?.center.dx ?? 0) > point.dx).firstOrNull;
    final after = before == null ? others.lastOrNull : null;
    final order = before != null
        ? _orderWith(moved, before.issueGroup, after: false)
        : after != null
        ? _orderWith(moved, after.issueGroup, after: true)
        : null;
    if (order == null) return;
    await _sendOrder(
      'Moving ${placed.answer.parent == null ? placed.title : _issueOf(_plan.placements, moved)}',
      order,
    );
  }

  /// The plan's issue order with [moved] taken out and put right before [beside], or right after it; null where
  /// [beside] is not in the order or nothing changes.
  List<String>? _orderWith(String moved, String beside, {required bool after}) {
    final order = [
      for (final group in _issueOrder)
        if (group != moved) group,
    ];
    final at = order.indexOf(beside);
    if (at < 0) return null;
    order.insert(after ? at + 1 : at, moved);
    return listEquals(order, _issueOrder) ? null : order;
  }

  /// The most sub-agents [lane] takes: its agent's answer from the plan's last analysis, or the planner's bound before
  /// one.
  int _mostOf(String lane) => math.min(
    planMostSubAgents,
    _plan.answer.subAgentsMost.isEmpty ? planMostSubAgents : (_plan.answer.subAgentsMost[lane] ?? 0),
  );

  /// The plan's revision a change is chosen at.
  PlanSeen get _seen => PlanSeen(revision: _plan.answer.revision);

  /// Asks for the WIP limit, the end and the usage, and sends those the person changed.
  Future<void> _editInputs() async {
    final end = _plan.answer.endsAt;
    final tokens = _plan.answer.bounds.tokens;
    final chosen = await askPlanInputs(context, end: end, tokens: tokens, seen: _seen);
    if (chosen == null || chosen.isEmpty || !mounted) return;
    await _sendInputs(
      'Setting ${[if (chosen.wip != null) 'the WIP limit', if (chosen.end != null) 'the end', if (chosen.usage != null) 'the usage'].join(', ')}',
      chosen,
      // The WIP limit the plan does not answer, so an undo sends back the end and the usage alone.
      PlanInputsRequest(
        end: chosen.end == null ? null : planTimeText(end),
        usage: chosen.usage == null ? null : PlanTokens(tokens: tokens),
        seen: _seen,
      ),
    );
  }

  /// The sub-lanes of [count] sub-agents.
  static List<String> _subsOf(int count) => [for (var sub = 1; sub <= count; sub++) 'sub-agent $sub'];

  /// Sets [lane]'s sub-agents to [count].
  Future<void> _setSubs(String lane, int had, int count) async {
    if (count < 0 || count > _mostOf(lane)) return;
    setState(() => _subsSet[lane] = count);
    await _sendInputs(
      "$lane's sub-agents to $count",
      PlanInputsRequest(subAgents: {lane: count}, seen: _seen),
      PlanInputsRequest(subAgents: {lane: had}, seen: _seen),
    );
    if (_orderRefused != null && mounted) setState(() => _subsSet[lane] = had);
  }

  @override
  void dispose() {
    _nameField.dispose();
    _timelineScroller.dispose();
    _across.dispose();
    super.dispose();
  }

  /// The plan's stories in the order of the stories' table.
  List<PlanStoryEnd> get _storiesInOrder {
    final byId = {for (final story in _plan.stories) story.story: story};
    return [
      for (final id in _rank) ?byId[id],
      for (final story in _plan.stories)
        if (!_rank.contains(story.story)) story,
    ];
  }

  Color _colorOf(String story) => _storyColorOf[story] ?? _storyColors.first;

  /// An agent's color, which all its rows share.
  Color _laneColor(String lane) => _colors[lane] ?? _laneColors.first;

  /// Moves [story] one place up or down in the order and sends the plan's issues in that order to the planner, whose
  /// new plan comes back as the widget's; a refusal keeps the order the plan has and says why.
  Future<void> _rankStory(String story, int by) async {
    final index = _rank.indexOf(story);
    final to = index + by;
    if (widget.onOrder == null || _sending || index < 0 || to < 0 || to >= _rank.length) return;
    final wanted = [..._rank]
      ..removeAt(index)
      ..insert(to, story);
    final before = _issueOrder;
    setState(() => _rank = wanted);
    final short = _plan.stories.where((end) => end.story == story).firstOrNull?.short ?? story;
    await _sendOrder('Moving $short ${by < 0 ? 'up' : 'down'}', _issueOrder, before: before);
  }

  // ---- Zoom ----

  /// How far the chart is scrolled across.
  double get _seenFrom => _across.hasClients ? _across.offset : 0;

  void _zoomTo(double zoom, {double? anchor, required double viewport}) {
    final next = zoom.clamp(1.0, PlanGantt.mostZoom);
    if (next == _zoom) return;
    final at = anchor ?? viewport / 2;
    final offset = _across.hasClients ? _across.offset : 0.0;
    // The time under the anchor, as the layout's x places it, so it stays there however far right it stands.
    final share = (offset + at - 4) / (viewport * _zoom - 12);
    setState(() => _zoom = next);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!_across.hasClients) return;
      _across.jumpTo((4 + share * (viewport * next - 12) - at).clamp(0.0, _across.position.maxScrollExtent));
    });
  }

  // ---- Build ----

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final lanes = planRows(
      _plan,
      added: {for (final MapEntry(key: lane, value: count) in _subsSet.entries) lane: _subsOf(count)},
      order: _lanes,
      done: !widget.asList,
    );
    final rows = [if (_showsDeputy) const PlanRow.deputy(), ...lanes];
    final height = PlanGantt.axisHeight + _timelineHeight + rows.length * PlanGantt.rowHeight + 8;
    return LayoutBuilder(
      builder: (context, constraints) {
        if (widget.asList) return _list(theme, lanes, bounded: constraints.maxHeight.isFinite);
        final full = constraints.maxWidth.isFinite ? constraints.maxWidth : 1200.0;
        final viewport = math.max(100.0, full - PlanGantt.labelWidth - 2);
        final layout = _GanttLayout(
          _plan,
          rows,
          widget.now,
          viewport * _zoom,
          _rank,
          _line,
          _timelineHeight,
          _timelineScroll,
          shifts: _shifts,
          labelStyle: _timelineLabelStyle(theme),
          viewFrom: _seenFrom,
          viewTo: _seenFrom + viewport,
        );
        final total = constraints.maxHeight.isFinite ? constraints.maxHeight : 1000.0;
        final stories = _storiesHeight.clamp(60.0, math.max(60.0, total - 160)).toDouble();
        // A page that scrolls gives no height: the plan is then as tall as it needs and the page scrolls it.
        final bounded = constraints.maxHeight.isFinite;
        final parts = <Widget>[
          _summary(theme),
          _toolbar(theme, viewport),
          if (_orderRefused case final refused?)
            Padding(
              padding: const EdgeInsets.fromLTRB(8, 0, 8, 4),
              child: Text(
                refused,
                key: const Key('plan-order-refused'),
                style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.error),
              ),
            ),
          const Divider(height: 1),
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              _labels(theme, rows, height),
              Container(width: 1, height: height, color: theme.dividerColor),
              Expanded(child: _chart(theme, layout, height, viewport)),
            ],
          ),
          if (_plan.placements.isEmpty && _plan.done.isEmpty)
            Padding(
              padding: const EdgeInsets.fromLTRB(8, 0, 8, 8),
              child: Text(
                'Nothing is placed in this plan yet.',
                key: const Key('plan-empty'),
                style: theme.textTheme.bodyMedium?.copyWith(color: theme.colorScheme.onSurfaceVariant),
              ),
            ),
          const Divider(height: 1),
          _legend(theme),
        ];
        return Column(
          mainAxisSize: bounded ? MainAxisSize.max : MainAxisSize.min,
          children: [
            if (bounded)
              Expanded(child: ListView(children: parts))
            else
              Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: parts),
            if (_details) ...[
              _splitter(theme, total),
              SizedBox(
                height: stories,
                child: SingleChildScrollView(child: _storiesTable(theme)),
              ),
            ],
            if (_events && widget.events != null) ...[
              _eventsSplitter(theme, total),
              SizedBox(
                key: const Key('plan-events'),
                height: _eventsHeight.clamp(60.0, math.max(60.0, total - 160)).toDouble(),
                child: PlanEventsView(
                  events: widget.events ?? const PlanEventList([], null),
                  stories: _storyIds,
                  planId: _plan.answer.id,
                  highlighted: _eventMarked,
                ),
              ),
            ],
          ],
        );
      },
    );
  }

  /// The story timeline's lower edge, dragged up or down to show fewer or more of its lines.
  Widget _timelineEdge(ThemeData theme) => MouseRegion(
    cursor: SystemMouseCursors.resizeRow,
    child: GestureDetector(
      key: const Key('plan-timeline-edge'),
      behavior: HitTestBehavior.opaque,
      onVerticalDragUpdate: (drag) => setState(
        () => _timelineShown = (_timelineHeight + drag.delta.dy)
            .clamp(PlanGantt.storiesLeast, math.max(PlanGantt.storiesLeast, _timelineWhole))
            .toDouble(),
      ),
      child: Center(child: Container(height: 2, color: theme.colorScheme.outlineVariant)),
    ),
  );

  /// The bar between the plan and the stories, dragged up or down to give the stories more or less room.
  Widget _splitter(ThemeData theme, double total) => MouseRegion(
    cursor: SystemMouseCursors.resizeRow,
    child: GestureDetector(
      key: const Key('plan-splitter'),
      behavior: HitTestBehavior.opaque,
      onVerticalDragUpdate: (drag) => setState(
        () => _storiesHeight = (_storiesHeight - drag.delta.dy).clamp(60.0, math.max(60.0, total - 160)).toDouble(),
      ),
      child: SizedBox(
        height: 12,
        child: Center(
          child: Container(
            width: 48,
            height: 4,
            decoration: BoxDecoration(color: theme.colorScheme.outlineVariant, borderRadius: BorderRadius.circular(2)),
          ),
        ),
      ),
    ),
  );

  /// The events section's upper edge, dragged to give it more or less height.
  Widget _eventsSplitter(ThemeData theme, double total) => MouseRegion(
    cursor: SystemMouseCursors.resizeRow,
    child: GestureDetector(
      key: const Key('plan-events-splitter'),
      behavior: HitTestBehavior.opaque,
      onVerticalDragUpdate: (drag) => setState(
        () => _eventsHeight = (_eventsHeight - drag.delta.dy).clamp(60.0, math.max(60.0, total - 160)).toDouble(),
      ),
      child: SizedBox(
        height: 12,
        child: Center(
          child: Container(
            width: 48,
            height: 4,
            decoration: BoxDecoration(color: theme.colorScheme.outlineVariant, borderRadius: BorderRadius.circular(2)),
          ),
        ),
      ),
    ),
  );

  /// Shows the events section with the event behind [shift] marked.
  void _follow(PlanStoryShift shift) => setState(() {
    _events = true;
    _eventMarked = shift.event?.revision;
  });

  Widget _toolbar(ThemeData theme, double viewport) => Padding(
    padding: const EdgeInsets.symmetric(vertical: 4),
    child: Wrap(
      crossAxisAlignment: WrapCrossAlignment.center,
      spacing: 12,
      children: [
        if (widget.onAdd != null && widget.onPick != null)
          OutlinedButton.icon(
            key: const Key('plan-add'),
            onPressed: _analyzing || _sending ? null : _pick,
            icon: const Icon(Icons.playlist_add),
            label: const Text('Add stories'),
          ),
        if (widget.onInputs != null)
          OutlinedButton.icon(
            key: const Key('plan-inputs'),
            onPressed: _sending ? null : _editInputs,
            icon: const Icon(Icons.tune),
            label: const Text('WIP, end, usage'),
          ),
        _check('plan-show-needs', 'Dependencies', _needs, (on) => setState(() => _needs = on)),
        _check('plan-show-critical', 'Critical path', _critical, (on) => setState(() => _critical = on)),
        _check('plan-show-timeline', 'Story timeline', _timeline, (on) => setState(() => _timeline = on)),
        _check('plan-show-details', 'Story details', _details, (on) => setState(() => _details = on)),
        if (widget.events != null)
          _check('plan-show-events', 'Plan events', _events, (on) => setState(() => _events = on)),
        Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Text('Zoom'),
            SizedBox(
              width: 180,
              child: Slider(
                key: const Key('plan-zoom'),
                min: 1,
                max: PlanGantt.mostZoom,
                value: _zoom,
                // The left edge stays where it is: the chart grows to the right.
                onChanged: (zoom) => _zoomTo(zoom, anchor: 0, viewport: viewport),
              ),
            ),
          ],
        ),
        if (_undo.isNotEmpty)
          Tooltip(
            message: 'Undo: ${_undo.last.what}',
            child: TextButton(
              key: const Key('plan-undo-moves'),
              onPressed: _sending ? null : _undoLast,
              child: const Text('Undo the last change'),
            ),
          ),
        if (_sending)
          const SizedBox(
            key: Key('plan-sending'),
            width: 16,
            height: 16,
            child: CircularProgressIndicator(strokeWidth: 2),
          ),
        if (_story case final story?)
          TextButton(
            key: const Key('plan-story-clear'),
            onPressed: () => setState(() => _story = null),
            child: Text(
              'Show all, not only ${_plan.stories.where((end) => end.story == story).firstOrNull?.short ?? story}',
            ),
          ),
      ],
    ),
  );

  Widget _check(String key, String label, bool value, ValueChanged<bool> changed) => Row(
    mainAxisSize: MainAxisSize.min,
    children: [
      Checkbox(key: Key(key), value: value, onChanged: (on) => changed(on ?? false)),
      Text(label),
    ],
  );

  Widget _summary(ThemeData theme) {
    final built = _plan.built;
    final steps = _plan.placements.where((p) => p.critical).length;
    final muted = theme.textTheme.bodyMedium?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    // When the plan is built: its last issue's end, and how many issues set that end.
    // A Wrap, so a long name wraps and the line after it moves under it in a narrow window, none of it cut.
    return Padding(
      padding: const EdgeInsets.fromLTRB(8, 4, 8, 4),
      child: Wrap(
        spacing: 16,
        runSpacing: 4,
        crossAxisAlignment: WrapCrossAlignment.center,
        children: [
          // A draft's page names it above.
          if (_plan.answer.state != 'DRAFT') ...[_name(theme), ?widget.chat],
          // New stories or issues in the plan, or a running analysis: the plan is analyzed anew by every agent with
          // a lane before its times hold.
          if (widget.onAnalyze != null && (_unanalyzed.isNotEmpty || _analyzing)) ...[
            FilledButton.icon(
              key: const Key('plan-analyze'),
              style: FilledButton.styleFrom(
                backgroundColor: theme.colorScheme.tertiary,
                foregroundColor: theme.colorScheme.onTertiary,
              ),
              onPressed: _analyzing ? null : _analyze,
              icon: _analyzing
                  ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2))
                  : const Icon(Icons.auto_awesome),
              label: Text(
                _analyzing
                    ? 'Analyzing the plan…'
                    : 'Analyze Plan · ${_unanalyzed.length} new ${_unanalyzed.length == 1 ? 'issue' : 'issues'}',
              ),
            ),
          ],
          Text(
            [
              if (built != null) ['all built ${planClock(built)}', ?_plan.leftOut].join(', '),
              'critical path: $steps ${steps == 1 ? 'issue' : 'issues'}',
            ].join(' · '),
            key: const Key('plan-summary'),
            style: muted,
          ),
        ],
      ),
    );
  }

  /// The plan's name, where the window lets it be changed a click to edit: Enter keeps it, Escape leaves it.
  Widget _name(ThemeData theme) {
    final name = _renamed ?? _plan.answer.name ?? 'Plan ${_plan.answer.id}';
    final rename = widget.onRename;
    if (!_naming || rename == null) {
      return Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Flexible(
            child: Text(name, key: const Key('plan-name'), style: theme.textTheme.titleMedium),
          ),
          if (rename != null)
            IconButton(
              key: const Key('plan-name-edit'),
              tooltip: 'Rename the plan',
              iconSize: 16,
              visualDensity: VisualDensity.compact,
              onPressed: () => setState(() {
                _nameField.text = name;
                _naming = true;
                _renameRefused = null;
              }),
              icon: const Icon(Icons.edit_outlined),
            ),
        ],
      );
    }
    Future<void> keep() async {
      final wanted = _nameField.text.trim();
      if (wanted.isEmpty || wanted == name) {
        setState(() => _naming = false);
        return;
      }
      setState(() {
        _renamed = wanted;
        _naming = false;
        _renameRefused = null;
      });
      try {
        await rename(wanted);
      } on Object catch (refusal) {
        // The field opens again with the name typed, saying why, so the person can change it or leave it.
        if (!mounted) return;
        setState(() {
          _renamed = null;
          _naming = true;
          _nameField.text = wanted;
          _renameRefused = switch (refusal) {
            PlanningRefusal(:final description) when description.isNotEmpty => description,
            PlanningRefusal(:final name) => 'The planner refused the name: $name.',
            _ => 'The name was not saved: $refusal',
          };
        });
      }
    }

    return SizedBox(
      width: 320,
      child: CallbackShortcuts(
        bindings: {
          const SingleActivator(LogicalKeyboardKey.escape): () => setState(() {
            _naming = false;
            _renameRefused = null;
          }),
        },
        child: TextField(
          key: const Key('plan-name-field'),
          controller: _nameField,
          autofocus: true,
          maxLength: 120,
          style: theme.textTheme.titleMedium,
          decoration: InputDecoration(
            isDense: true,
            counterText: '',
            hintText: 'The plan\'s name',
            errorText: _renameRefused,
            errorMaxLines: 2,
          ),
          onSubmitted: (_) => keep(),
          onTapOutside: (_) => keep(),
        ),
      ),
    );
  }

  Widget _labels(ThemeData theme, List<PlanRow> rows, double height) {
    final shifts = _shifts;
    final muted = theme.colorScheme.onSurfaceVariant;
    final small = theme.textTheme.bodySmall ?? const TextStyle(fontSize: 12);
    return SizedBox(
      width: PlanGantt.labelWidth,
      height: height,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const SizedBox(height: PlanGantt.axisHeight),
          // A line per story, in the order of the stories' table, its color as its marks', its edge below dragged.
          if (_timeline)
            SizedBox(
              height: _timelineHeight,
              child: Stack(
                children: [
                  Scrollbar(
                    controller: _timelineScroller,
                    thumbVisibility: _timelineWhole > _timelineHeight,
                    child: SingleChildScrollView(
                      key: const Key('plan-timeline-scroll'),
                      controller: _timelineScroller,
                      child: Padding(
                        padding: const EdgeInsets.only(left: 8, right: 12, top: 3, bottom: 3),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.stretch,
                          children: [
                            for (final story in _storiesInOrder)
                              SizedBox(
                                height: PlanGantt.storyLine,
                                child: Row(
                                  children: [
                                    Container(width: 8, height: 8, color: _colorOf(story.story)),
                                    const SizedBox(width: 6),
                                    Expanded(
                                      child: Text(
                                        [story.short, ?story.answer.title].join(' '),
                                        key: Key('plan-story-line ${story.story}'),
                                        style: small.copyWith(fontSize: 11),
                                        maxLines: 1,
                                        overflow: TextOverflow.ellipsis,
                                      ),
                                    ),
                                    if (shifts[story.story] case final shift?)
                                      InkWell(
                                        key: Key('plan-story-shift ${story.story}'),
                                        onTap: shift.event == null ? null : () => _follow(shift),
                                        child: Padding(
                                          padding: const EdgeInsets.only(left: 4),
                                          child: Text(
                                            planShiftWords(shift),
                                            style: small.copyWith(
                                              fontSize: 11,
                                              color: shift.late ? _lateInk : _earlyInk,
                                              decoration: shift.event == null ? null : TextDecoration.underline,
                                            ),
                                          ),
                                        ),
                                      ),
                                  ],
                                ),
                              ),
                          ],
                        ),
                      ),
                    ),
                  ),
                  Positioned(left: 0, right: 0, bottom: 0, height: 8, child: _timelineEdge(theme)),
                ],
              ),
            ),
          for (final row in rows)
            Container(
              height: PlanGantt.rowHeight,
              padding: const EdgeInsets.symmetric(horizontal: 8),
              decoration: BoxDecoration(
                border: Border(top: row.subLane == null ? BorderSide(color: theme.dividerColor) : BorderSide.none),
              ),
              child: row.deputy
                  ? Align(
                      alignment: Alignment.centerLeft,
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        spacing: 6,
                        children: [
                          Text(row.lane, style: small.copyWith(fontSize: 14, fontWeight: FontWeight.bold)),
                          if (_plan.deputy case final deputy?) PlanDeputyFigure(standing: deputy.standing, size: 24),
                        ],
                      ),
                    )
                  : row.subLane == null
                  ? _laneLabel(rows, row, small, muted)
                  : Padding(
                      padding: const EdgeInsets.only(left: 16, top: 11),
                      child: Text('${row.subLane}', style: small.copyWith(color: muted)),
                    ),
            ),
        ],
      ),
    );
  }

  Widget _laneLabel(List<PlanRow> rows, PlanRow row, TextStyle small, Color muted) {
    // A sub-lane that stands for its done work alone is no sub-agent the lane still has.
    final subs = {
      for (final each in rows)
        if (each.lane == row.lane && each.placements.isNotEmpty) ?each.subLane,
      ..._subsOf(_subsSet[row.lane] ?? 0),
    }.length;
    // The most sub-agents the lane's agent named at the plan's last analysis, or the planner's own bound before one.
    final most = _mostOf(row.lane);
    final change = widget.onInputs != null && !_sending && !_analyzing;
    return Row(
      children: [
        Expanded(
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                row.lane,
                style: const TextStyle(fontWeight: FontWeight.bold),
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
              ),
              if (_analyzing)
                Text(
                  'analyzing…',
                  key: Key('plan-lane-analyzing ${row.lane}'),
                  style: small.copyWith(color: muted, fontSize: 11, fontStyle: FontStyle.italic),
                )
              else if (row.repository case final repository?)
                Text(
                  repository,
                  style: small.copyWith(color: muted, fontSize: 11),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
            ],
          ),
        ),
        Tooltip(
          message: "This lane's sub-agents, of the most its agent allows",
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (widget.onInputs != null)
                _counter(
                  'plan-sub-less ${row.lane}',
                  '−',
                  !change || subs == 0 ? null : () => _setSubs(row.lane, subs, subs - 1),
                ),
              SizedBox(
                width: 30,
                child: Text(
                  _plan.answer.subAgentsMost.isEmpty ? '$subs' : '$subs/$most',
                  key: Key('plan-sub-count ${row.lane}'),
                  textAlign: TextAlign.center,
                ),
              ),
              if (widget.onInputs != null)
                _counter(
                  'plan-sub-more ${row.lane}',
                  '+',
                  !change || subs >= most ? null : () => _setSubs(row.lane, subs, subs + 1),
                ),
            ],
          ),
        ),
      ],
    );
  }

  /// The plan as a list, with the changes the chart offers where it offers them; scrolled by itself where its height is
  /// [bounded].
  Widget _list(ThemeData theme, List<PlanRow> rows, {required bool bounded}) {
    final small = theme.textTheme.bodySmall ?? const TextStyle(fontSize: 12);
    final list = PlanList(
      plan: _plan,
      rows: rows,
      onOpen: widget.onOpen,
      chat: widget.chat,
      refused: _orderRefused,
      laneHead: widget.onInputs == null
          ? null
          : (row) => SizedBox(
              height: PlanGantt.rowHeight,
              child: _laneLabel(rows, row, small, theme.colorScheme.onSurfaceVariant),
            ),
      edit: widget.onOrder == null ? null : _listMenu,
    );
    return bounded
        ? SingleChildScrollView(key: const Key('plan-list'), child: list)
        : KeyedSubtree(key: const Key('plan-list'), child: list);
  }

  /// The menu of [placed]'s line in [row]: moves its issue one place up or down among the issues of its lane, or takes
  /// it out of the plan, a sub-issue's step with its issue.
  Widget _listMenu(PlanRow row, PlanPlaced placed) {
    final issue = placed.issueGroup;
    final issueTitle = _plan.placements.where((p) => p.answer.group == issue).firstOrNull?.title ?? placed.title;
    final off = _analyzing || _sending;
    return PopupMenuButton<String>(
      key: Key('plan-list-menu ${placed.answer.group}'),
      tooltip: 'Change ${placed.title} in the plan',
      enabled: !off,
      itemBuilder: (context) => [
        PopupMenuItem(
          key: const Key('plan-list-up'),
          value: 'up',
          enabled: _listNeighbor(row, placed, -1) != null,
          child: const Text('Move up'),
        ),
        PopupMenuItem(
          key: const Key('plan-list-down'),
          value: 'down',
          enabled: _listNeighbor(row, placed, 1) != null,
          child: const Text('Move down'),
        ),
        PopupMenuItem(
          key: const Key('plan-list-remove'),
          value: 'remove',
          child: Text(
            placed.answer.parent == null
                ? 'Remove issue $issueTitle from plan'
                : 'Remove issue $issueTitle from plan, with this sub-issue',
          ),
        ),
      ],
      onSelected: (chosen) => unawaited(switch (chosen) {
        'up' => _moveInList(row, placed, -1),
        'down' => _moveInList(row, placed, 1),
        _ => _remove({issue}, issueTitle),
      }),
    );
  }

  /// The nearest line of another issue above [placed] in [row]'s list where [by] is negative, below it otherwise.
  PlanPlaced? _listNeighbor(PlanRow row, PlanPlaced placed, int by) {
    final lines = planListOrder(row);
    final index = lines.indexOf(placed);
    final side = by < 0 ? lines.take(index).toList().reversed : lines.skip(index + 1);
    return side.where((p) => p.issueGroup != placed.issueGroup).firstOrNull;
  }

  /// Sends the order with [placed]'s issue moved before the issue above it in [row]'s list, or after the one below it;
  /// the planner chooses the lane, the order says only what comes first.
  Future<void> _moveInList(PlanRow row, PlanPlaced placed, int by) async {
    final neighbor = _listNeighbor(row, placed, by);
    if (neighbor == null) return;
    final moved = placed.issueGroup;
    final order = _orderWith(moved, neighbor.issueGroup, after: by > 0);
    if (order == null) return;
    final what = placed.answer.parent == null ? placed.title : _issueOf(_plan.placements, moved);
    await _sendOrder('Moving $what ${by < 0 ? 'up' : 'down'}', order);
  }

  Widget _counter(String key, String sign, VoidCallback? pressed) => SizedBox(
    width: 22,
    height: 22,
    child: OutlinedButton(
      key: Key(key),
      onPressed: pressed,
      style: OutlinedButton.styleFrom(padding: EdgeInsets.zero, minimumSize: const Size(22, 22)),
      child: Text(sign),
    ),
  );

  Widget _chart(ThemeData theme, _GanttLayout layout, double height, double viewport) {
    final late = _late;
    final shifts = _shifts;
    return _chartWith(theme, layout, height, viewport, late, shifts);
  }

  Widget _chartWith(
    ThemeData theme,
    _GanttLayout layout,
    double height,
    double viewport,
    Map<String, PlanLate> late,
    Map<String, PlanStoryShift> shifts,
  ) => Listener(
    onPointerSignal: (signal) {
      // The wheel over the story timeline scrolls its lines, as over their names.
      final band = signal.localPosition.dy - PlanGantt.axisHeight;
      if (signal is PointerScrollEvent &&
          !HardwareKeyboard.instance.isControlPressed &&
          _timeline &&
          band >= 0 &&
          band < _timelineHeight &&
          _timelineScroller.hasClients) {
        GestureBinding.instance.pointerSignalResolver.register(signal, (_) {
          final position = _timelineScroller.position;
          _timelineScroller.jumpTo(
            (position.pixels + signal.scrollDelta.dy).clamp(0.0, position.maxScrollExtent).toDouble(),
          );
        });
        return;
      }
      if (signal is PointerScrollEvent && HardwareKeyboard.instance.isControlPressed) {
        GestureBinding.instance.pointerSignalResolver.register(signal, (_) {
          final offset = _across.hasClients ? _across.offset : 0.0;
          _zoomTo(
            _zoom * (signal.scrollDelta.dy < 0 ? 1.25 : 1 / 1.25),
            anchor: signal.localPosition.dx - offset,
            viewport: viewport,
          );
        });
      }
    },
    child: ScrollConfiguration(
      behavior: ScrollConfiguration.of(context)
          .copyWith(dragDevices: {PointerDeviceKind.touch, PointerDeviceKind.trackpad}),
      child: Scrollbar(
        controller: _across,
        thumbVisibility: layout.width > viewport,
        child: SingleChildScrollView(
          controller: _across,
          scrollDirection: Axis.horizontal,
          child: MouseRegion(
            onHover: (event) => _hover(layout.hitAt(event.localPosition), event.localPosition),
            onExit: (_) => _hover(null, Offset.zero),
            cursor: switch (_hovered) {
              _BarHit() when widget.onOrder != null => SystemMouseCursors.grab,
              _DeputyHit(issue: _?) when widget.onIssue != null => SystemMouseCursors.click,
              _BarHit() when widget.onOpen == null => MouseCursor.defer,
              _BarHit() => SystemMouseCursors.click,
              _DoneHit() when widget.onIssue != null => SystemMouseCursors.click,
              _StoryHit() => SystemMouseCursors.click,
              _ => MouseCursor.defer,
            },
            child: GestureDetector(
              // A bar dragged moves its issue in the plan's order; an empty spot dragged pans the chart.
              onPanStart: (pan) => setState(() {
                _dragged = switch (layout.hitAt(pan.localPosition)) {
                  _BarHit(:final placed) when widget.onOrder != null && !_sending && !_analyzing => placed,
                  _ => null,
                };
                _dragAt = pan.localPosition;
                _hovered = null;
              }),
              onPanUpdate: (pan) {
                if (_dragged != null) {
                  setState(() => _dragAt = pan.localPosition);
                } else if (_across.hasClients) {
                  _across.jumpTo((_across.offset - pan.delta.dx).clamp(0.0, _across.position.maxScrollExtent));
                }
              },
              onPanEnd: (_) {
                if (_dragged case final placed?) unawaited(_drop(layout, placed, _dragAt));
                setState(() => _dragged = null);
              },
              onPanCancel: () => setState(() => _dragged = null),
              // A bar's menu: its issue, or its whole story, out of the plan.
              onSecondaryTapUp: (tap) {
                if (widget.onOrder == null) return;
                if (layout.hitAt(tap.localPosition) case _BarHit(:final placed)) {
                  unawaited(_barMenu(placed, tap.globalPosition));
                }
              },
              onTapUp: (tap) {
                switch (layout.hitAt(tap.localPosition)) {
                  case _BarHit(:final placed):
                    widget.onOpen?.call(placed);
                  case _DoneHit(:final built):
                    widget.onIssue?.call(built.answer.issue);
                  case _DeputyHit(:final issue?):
                    widget.onIssue?.call(issue);
                  case _StoryHit(:final story):
                    setState(() => _story = _story == story.story ? null : story.story);
                  case _:
                    if (_story != null) setState(() => _story = null);
                }
              },
              child: SizedBox(
                width: layout.width,
                height: height,
                child: Stack(
                  clipBehavior: Clip.none,
                  children: [
                    CustomPaint(
                      key: const Key('plan-gantt'),
                      size: Size(layout.width, height),
                      painter: _ChartPainter(
                        layout,
                        theme,
                        story: _story,
                        needs: _needs,
                        critical: _critical,
                        colorOf: _colorOf,
                        laneColor: _laneColor,
                        late: late.keys.toSet(),
                        shifts: shifts,
                        unanalyzed: _unanalyzed,
                      ),
                    ),
                    for (final (placed, rect) in layout.untimed)
                      Positioned.fromRect(
                        rect: rect,
                        child: IgnorePointer(
                          child: _UntimedMark(
                            placed,
                            color: _laneColor(placed.answer.lane),
                            shown: _story == null || _story == placed.story,
                          ),
                        ),
                      ),
                    if (_dragged case final placed?) ..._ghostOf(theme, layout, placed),
                    // Where the marks a pointer reads stand, for the window's tests and its readers.
                    for (final (story, rect) in layout.marks) ...[
                      Positioned.fromRect(
                        rect: rect,
                        child: IgnorePointer(child: SizedBox.expand(key: Key('plan-story-mark ${story.story}'))),
                      ),
                      if (layout.labels[story.story] case (_, final label))
                        Positioned.fromRect(
                          rect: label,
                          child: IgnorePointer(child: SizedBox.expand(key: Key('plan-story-label ${story.story}'))),
                        ),
                    ],
                    for (final (placed, bar) in layout.bars)
                      if (late.containsKey(placed.answer.group))
                        Positioned.fromRect(
                          rect: Rect.fromLTWH(bar.right - 12, bar.top, 12, 12),
                          child: IgnorePointer(child: SizedBox.expand(key: Key('plan-late ${placed.answer.group}'))),
                        ),
                    if (_timeline)
                      Positioned(left: 0, right: 0, top: layout.header - 4, height: 8, child: _timelineEdge(theme)),
                    for (final (index, (_, rect)) in layout.deputyMarks.indexed)
                      Positioned.fromRect(
                        rect: rect,
                        child: IgnorePointer(child: SizedBox.expand(key: Key('plan-deputy-mark $index'))),
                      ),
                    if (_hovered case final hit?)
                      _tip(theme, hit, math.min(layout.width, _seenFrom + viewport), height),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    ),
  );

  /// The dragged bar under the pointer, and the row it would be dropped on.
  List<Widget> _ghostOf(ThemeData theme, _GanttLayout layout, PlanPlaced placed) {
    final rect = layout.barOf[placed];
    if (rect == null) return const [];
    final index = layout.rowAt(_dragAt.dy);
    return [
      if (index != null)
        Positioned(
          left: 0,
          width: layout.width,
          top: layout.rowTop(index),
          height: PlanGantt.rowHeight,
          child: IgnorePointer(child: ColoredBox(color: theme.colorScheme.primary.withValues(alpha: 0.08))),
        ),
      Positioned(
        left: _dragAt.dx - rect.width / 2,
        top: _dragAt.dy - rect.height / 2,
        width: rect.width,
        height: rect.height,
        child: IgnorePointer(
          child: DecoratedBox(
            key: const Key('plan-dragged'),
            decoration: BoxDecoration(
              color: _laneColor(placed.answer.lane).withValues(alpha: 0.6),
              borderRadius: BorderRadius.circular(4),
              border: Border.all(color: theme.colorScheme.primary, width: 2),
            ),
            child: Padding(
              padding: const EdgeInsets.only(left: 5, top: 7),
              child: Text(
                placed.title,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(color: Colors.white, fontWeight: FontWeight.bold, fontSize: 11),
              ),
            ),
          ),
        ),
      ),
    ];
  }

  Widget _tip(ThemeData theme, _Hit hit, double width, double height) {
    const tipWidth = 340.0;
    final left = math.min(_hoveredAt.dx + 14, width - tipWidth - 4).clamp(0.0, math.max(0.0, width - 40)).toDouble();
    final top = _hoveredAt.dy + 14;
    final Widget facts = switch (hit) {
      _BarHit(:final placed) => PlanPlacedFacts(
        placed,
        story: _plan.stories.where((story) => story.story == placed.story).firstOrNull,
        late: _late[placed.answer.group],
      ),
      _DoneHit(:final built) => _BuiltFacts(
        built,
        _plan.stories.where((story) => story.story == built.story).firstOrNull,
      ),
      _WaitHit(:final placed, :final from, :final until) => _WaitFacts(placed, from, until, _plan.placements),
      _StoryHit(:final story) => _StoryFacts(
        story,
        _shifts[story.story],
        partly: _plan.partlyEstimated.contains(story.story),
      ),
      _DeputyHit(:final words, :final weaker) =>
        weaker == null
            ? Text(words)
            : Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [Text(words), WeakerProtectionLine(weaker)],
              ),
    };
    return Positioned.fill(
      child: CustomSingleChildLayout(
        delegate: _TipPlace(Offset(left, top > height - 160 ? math.max(0.0, _hoveredAt.dy - 160) : top), tipWidth),
        // The tip only tells; a click on the bar opens the issue, where its links are.
        child: IgnorePointer(
          child: Material(
            key: const Key('plan-tip'),
            elevation: 4,
            borderRadius: BorderRadius.circular(8),
            color: theme.colorScheme.surface,
            child: Container(
              padding: const EdgeInsets.all(8),
              decoration: BoxDecoration(
                border: Border.all(color: theme.colorScheme.outlineVariant, width: 0.5),
                borderRadius: BorderRadius.circular(8),
              ),
              child: DefaultTextStyle(style: theme.textTheme.bodySmall ?? const TextStyle(fontSize: 12), child: facts),
            ),
          ),
        ),
      ),
    );
  }

  Widget _legend(ThemeData theme) {
    final muted = (theme.textTheme.bodySmall ?? const TextStyle(fontSize: 12)).copyWith(
      color: theme.colorScheme.onSurfaceVariant,
    );
    Widget entry(Widget swatch, String words) => Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        swatch,
        const SizedBox(width: 6),
        Text(words, style: muted),
      ],
    );
    return Padding(
      key: const Key('plan-legend'),
      padding: const EdgeInsets.all(8),
      child: Wrap(
        spacing: 18,
        runSpacing: 6,
        children: [
          entry(Container(width: 18, height: 10, color: _storyColors.first), 'Issue (color = agent)'),
          entry(
            Container(
              width: 18,
              height: 10,
              decoration: BoxDecoration(
                border: Border.all(color: _criticalInk, width: 2.5),
                boxShadow: [BoxShadow(color: _criticalGlow.withValues(alpha: 0.5), blurRadius: 4)],
              ),
            ),
            'critical path',
          ),
          if (_plan.done.isNotEmpty)
            entry(CustomPaint(size: const Size(24, 12), painter: _DoneSwatch(theme, _storyColors.first)), 'done'),
          if (_showsDeputy) ...[
            entry(const CustomPaint(size: Size(16, 14), painter: PlanDeputySwatch(report: false)), "deputy's answer"),
            entry(const CustomPaint(size: Size(16, 14), painter: PlanDeputySwatch(report: true)), "deputy's report"),
            entry(const CustomPaint(size: Size(14, 14), painter: PlanDeputySwitchedSwatch(on: true)), 'deputy on'),
            entry(const CustomPaint(size: Size(14, 14), painter: PlanDeputySwitchedSwatch(on: false)), 'deputy off'),
          ],
          entry(CustomPaint(size: const Size(18, 10), painter: _HatchSwatch()), 'lane waits (dependency)'),
          if (_plan.leftOut != null)
            entry(
              CustomPaint(size: const Size(18, 10), painter: _UntimedPainter(_storyColors.first)),
              'no time (the mark says why)',
            ),
          entry(
            CustomPaint(size: const Size(24, 10), painter: _LineSwatch(dashed: true)),
            'needs a sub-issue (early delivery)',
          ),
          entry(CustomPaint(size: const Size(24, 10), painter: _LineSwatch(dashed: false)), 'needs done'),
          if (_timeline) entry(CustomPaint(size: const Size(12, 12), painter: _BuiltSwatch()), 'story built'),
          if (_plan.placements.any((placed) => placed.start != null && placed.weaker.isNotEmpty))
            entry(
              CustomPaint(size: const Size(16, 16), painter: WeakerProtectionSwatch(theme)),
              'protection weaker or not known',
            ),
        ],
      ),
    );
  }

  Widget _storiesTable(ThemeData theme) {
    final byStory = {for (final story in _plan.stories) story.story: story};
    final issues = <String, List<PlanPlaced>>{};
    for (final p in _plan.placements) {
      issues.putIfAbsent(p.story, () => []).add(p);
    }
    for (final list in issues.values) {
      list.sort((a, b) => (a.start ?? b.start ?? DateTime(0)).compareTo(b.start ?? a.start ?? DateTime(0)));
      // Each sub-issue's step stands right below its parent issue.
      final steps = [
        for (final p in list)
          if (p.answer.parent != null) p,
      ];
      final ordered = <PlanPlaced>[];
      for (final p in list) {
        if (p.answer.parent != null) continue;
        ordered
          ..add(p)
          ..addAll(steps.where((step) => step.answer.parent == p.answer.group));
      }
      ordered.addAll(steps.where((step) => !ordered.contains(step)));
      list
        ..clear()
        ..addAll(ordered);
    }
    final muted = theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    String clock(DateTime? at) => at == null ? '–' : planClock(at);
    Widget line(Widget lead, Widget story, List<Widget> rest, {Key? key}) => Padding(
      key: key,
      padding: const EdgeInsets.symmetric(vertical: 2),
      child: Row(
        children: [
          SizedBox(width: 96, child: lead),
          for (final (index, cell) in [story, ...rest].indexed)
            SizedBox(
              width: _columns[index],
              child: Padding(padding: const EdgeInsets.only(right: 8), child: cell),
            ),
        ],
      ),
    );
    // A heading whose right edge is dragged to make its column wider or narrower.
    Widget heading(int index, String words) => Row(
      children: [
        Expanded(
          child: Text(words, style: muted, overflow: TextOverflow.ellipsis),
        ),
        MouseRegion(
          cursor: SystemMouseCursors.resizeColumn,
          child: GestureDetector(
            key: Key('plan-column-edge $index'),
            behavior: HitTestBehavior.opaque,
            onHorizontalDragUpdate: (drag) =>
                setState(() => _columns[index] = (_columns[index] + drag.delta.dx).clamp(40.0, 1200.0)),
            child: SizedBox(
              width: 8,
              height: 20,
              child: Center(child: Container(width: 1, color: theme.colorScheme.outlineVariant)),
            ),
          ),
        ),
      ],
    );
    return Card(
      key: const Key('plan-stories'),
      margin: const EdgeInsets.all(8),
      child: Padding(
        padding: const EdgeInsets.all(8),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                Text('Stories', style: theme.textTheme.titleMedium),
                const Spacer(),
                Text('Order = priority · times: median', style: muted),
              ],
            ),
            const SizedBox(height: 8),
            SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  line(const SizedBox(), heading(0, 'Story, issue'), [
                    heading(1, 'Size'),
                    heading(2, 'Priority'),
                    heading(3, 'Duration'),
                    heading(4, 'Issues'),
                    heading(5, 'Start'),
                    heading(6, 'Built, end'),
                    heading(7, 'Lane, waits'),
                  ]),
                  for (final (index, story) in _rank.indexed)
                    if (byStory[story] case final end?) ...[
                      line(
                        Row(
                          children: [
                            _arrow(
                              'plan-story-up $story',
                              Icons.arrow_drop_up,
                              'Higher',
                              index == 0 || widget.onOrder == null ? null : () => _rankStory(story, -1),
                            ),
                            _arrow(
                              'plan-story-down $story',
                              Icons.arrow_drop_down,
                              'Lower',
                              index == _rank.length - 1 || widget.onOrder == null ? null : () => _rankStory(story, 1),
                            ),
                          ],
                        ),
                        InkWell(
                          key: Key('plan-story-open $story'),
                          onTap: () => setState(() => _open.contains(story) ? _open.remove(story) : _open.add(story)),
                          child: Row(
                            children: [
                              Icon(_open.contains(story) ? Icons.expand_more : Icons.chevron_right, size: 20),
                              const SizedBox(width: 4),
                              Container(
                                width: 10,
                                height: 10,
                                decoration: BoxDecoration(
                                  color: _colorOf(story),
                                  borderRadius: BorderRadius.circular(2),
                                ),
                              ),
                              const SizedBox(width: 8),
                              Expanded(
                                child: Text(
                                  end.answer.title == null ? story : '${end.short}  ${end.answer.title}',
                                  overflow: TextOverflow.ellipsis,
                                ),
                              ),
                              _linkButton('plan-story-link $story', end.link),
                              _removeButton(
                                'plan-story-remove $story',
                                () => _remove({
                                  for (final p in issues[story] ?? const <PlanPlaced>[])
                                    if (p.answer.parent == null) p.answer.group,
                                }, end.alone ? end.short : 'story ${end.short}'),
                              ),
                            ],
                          ),
                        ),
                        () {
                          final starts = [for (final p in issues[story] ?? const <PlanPlaced>[]) ?p.start];
                          final start = starts.isEmpty ? null : starts.reduce((a, b) => a.isBefore(b) ? a : b);
                          return <Widget>[
                            const Text(''),
                            const Text(''),
                            // A story's duration: from its first issue's start to its last one's end.
                            Text(start == null || end.end == null ? '–' : _duration(end.end!.difference(start))),
                            // Issues alone; a sub-issue's step is a part of its issue.
                            Text('${issues[story]?.where((p) => p.answer.parent == null).length ?? 0}'),
                            Text(clock(start)),
                            Text(clock(end.end)),
                            Text(
                              end.end != null && _plan.partlyEstimated.contains(story) ? 'partly estimated' : '',
                              style: muted,
                              overflow: TextOverflow.ellipsis,
                            ),
                          ];
                        }(),
                      ),
                      if (_open.contains(story))
                        for (final placed in issues[story] ?? const <PlanPlaced>[])
                          line(
                            const SizedBox(),
                            Padding(
                              padding: EdgeInsets.only(left: 38 + (placed.answer.parent == null ? 0 : 20)),
                              child: Row(
                                children: [
                                  Container(width: 10, height: 10, color: _laneColor(placed.answer.lane)),
                                  const SizedBox(width: 8),
                                  Expanded(
                                    child: Text.rich(
                                      TextSpan(
                                        children: [
                                          TextSpan(
                                            text: placed.title,
                                            style: placed.critical
                                                ? const TextStyle(fontWeight: FontWeight.bold)
                                                : null,
                                          ),
                                          TextSpan(text: '  ${placed.answer.title ?? ''}', style: muted),
                                        ],
                                      ),
                                      overflow: TextOverflow.ellipsis,
                                    ),
                                  ),
                                  _linkButton('plan-issue-link ${placed.answer.group}', placed.link),
                                  // A sub-issue's step goes with its issue.
                                  if (placed.answer.parent == null)
                                    _removeButton(
                                      'plan-issue-remove ${placed.answer.group}',
                                      () => _remove({placed.answer.group}, placed.title),
                                    )
                                  else
                                    const SizedBox(width: 28),
                                ],
                              ),
                            ),
                            [
                              Text(placed.answer.parent == null ? placed.answer.size ?? '–' : ''),
                              Text(placed.answer.priority ?? '–'),
                              Text(!placed.untimed ? _duration(placed.end!.difference(placed.start!)) : '–'),
                              const Text(''),
                              Text(clock(placed.untimed ? null : placed.start)),
                              Text(clock(placed.untimed ? null : placed.end)),
                              Text(
                                [
                                  placed.answer.subLane == null
                                      ? placed.answer.lane
                                      : '${placed.answer.lane}, ${placed.answer.subLane}',
                                  if (placed.untimed)
                                    placed.untimedWords
                                  else if (placed.waits)
                                    'waits for ${_needsOf(placed)}',
                                  if (placed.critical) 'critical path',
                                ].join(' · '),
                                style: muted,
                                overflow: TextOverflow.ellipsis,
                              ),
                            ],
                            key: Key('plan-story-issue ${placed.answer.group}'),
                          ),
                    ],
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  /// A duration as minutes below an hour, else hours and minutes.
  static String _duration(Duration span) {
    final minutes = span.inMinutes;
    return minutes < 60 ? '$minutes min' : '${minutes ~/ 60} h ${(minutes % 60).toString().padLeft(2, '0')} min';
  }

  /// A small button that takes a story or an issue out of the plan; none where the plan takes no change, and off while
  /// an analysis runs or a change is sent.
  Widget _removeButton(String key, VoidCallback remove) => widget.onOrder == null
      ? const SizedBox(width: 28)
      : IconButton(
          key: Key(key),
          tooltip: 'Remove from plan',
          visualDensity: VisualDensity.compact,
          padding: EdgeInsets.zero,
          constraints: const BoxConstraints(minWidth: 28, minHeight: 24),
          iconSize: 16,
          onPressed: _analyzing || _sending ? null : remove,
          icon: const Icon(Icons.remove_circle_outline),
        );

  /// A small button that opens [link] on the tracker, or nothing where there is no link or nothing to open it.
  Widget _linkButton(String key, Uri? link) {
    final open = widget.onLink;
    if (link == null || open == null) return const SizedBox(width: 28);
    return IconButton(
      key: Key(key),
      tooltip: 'Open on the tracker',
      visualDensity: VisualDensity.compact,
      padding: EdgeInsets.zero,
      constraints: const BoxConstraints(minWidth: 28, minHeight: 24),
      iconSize: 16,
      onPressed: () => open(link),
      icon: const Icon(Icons.open_in_new),
    );
  }

  /// What [placed] waits for, by the issues it needs.
  String _needsOf(PlanPlaced placed) => placed.needs.isEmpty
      ? placed.answer.reason.code
      : placed.needs.map((need) => _issueOf(_plan.placements, need)).join(', ');

  Widget _arrow(String key, IconData icon, String tooltip, VoidCallback? pressed) => IconButton(
    key: Key(key),
    tooltip: tooltip,
    visualDensity: VisualDensity.compact,
    padding: EdgeInsets.zero,
    constraints: const BoxConstraints(minWidth: 28, minHeight: 28),
    onPressed: pressed,
    icon: Icon(icon),
  );
}

String _issueOf(List<PlanPlaced> groups, String group) =>
    groups.where((p) => p.answer.group == group).map((p) => p.title).firstOrNull ?? group;

/// Asks for the running plan's WIP limit, end and usage, which stand at [end] and [tokens]; answers those the person
/// changed, or null when cancelled.
Future<PlanInputsRequest?> askPlanInputs(
  BuildContext context, {
  required DateTime end,
  required int tokens,
  required PlanSeen seen,
}) => showDialog<PlanInputsRequest>(
  context: context,
  builder: (context) => PlanInputsDialog(end: end, tokens: tokens, seen: seen),
);

/// Asks for the plan's WIP limit, end and usage; answers those the person changed, or null when cancelled.
class PlanInputsDialog extends StatefulWidget {
  /// Asks with the plan's [end] and [tokens] as they stand at the revision [seen].
  const PlanInputsDialog({required this.end, required this.tokens, required this.seen, super.key});

  /// The plan's end as it stands.
  final DateTime end;

  /// The plan's usage as it stands.
  final int tokens;

  /// The plan's revision the inputs are chosen at.
  final PlanSeen seen;

  @override
  State<PlanInputsDialog> createState() => _PlanInputsDialogState();
}

class _PlanInputsDialogState extends State<PlanInputsDialog> {
  late final _wip = TextEditingController();
  late final _end = TextEditingController(text: _local(widget.end));
  late final _tokens = TextEditingController(text: '${widget.tokens}');
  String? _wrong;

  /// [at] in local time as `2026-01-02 07:00`.
  static String _local(DateTime at) {
    final local = at.toLocal();
    String two(int n) => n.toString().padLeft(2, '0');
    return '${local.year}-${two(local.month)}-${two(local.day)} ${two(local.hour)}:${two(local.minute)}';
  }

  @override
  void dispose() {
    _wip.dispose();
    _end.dispose();
    _tokens.dispose();
    super.dispose();
  }

  void _keep() {
    final wipText = _wip.text.trim();
    final endText = _end.text.trim();
    final tokensText = _tokens.text.trim();
    final wip = wipText.isEmpty ? null : int.tryParse(wipText);
    final end = endText.isEmpty ? null : DateTime.tryParse(endText.replaceFirst(' ', 'T'));
    final tokens = tokensText.isEmpty ? null : int.tryParse(tokensText.replaceAll(RegExp(r'[ ,_]'), ''));
    final wrong = [
      if (wipText.isNotEmpty && (wip == null || wip < 1)) 'The WIP limit is a whole number from 1.',
      if (endText.isNotEmpty && end == null) 'The end is a local time as 2026-01-02 07:00.',
      if (tokensText.isNotEmpty && (tokens == null || tokens < 1)) 'The usage is a whole number of tokens from 1.',
    ];
    if (wrong.isNotEmpty) {
      setState(() => _wrong = wrong.join(' '));
      return;
    }
    Navigator.of(context).pop(
      PlanInputsRequest(
        wip: wip,
        end: end == null || endText == _local(widget.end) ? null : planTimeText(end),
        usage: tokens == null || tokens == widget.tokens ? null : PlanTokens(tokens: tokens),
        seen: widget.seen,
      ),
    );
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
    key: const Key('plan-inputs-dialog'),
    title: const Text("The plan's WIP limit, end and usage"),
    content: SizedBox(
      width: 360,
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          TextField(
            key: const Key('plan-inputs-wip'),
            controller: _wip,
            keyboardType: TextInputType.number,
            decoration: const InputDecoration(
              labelText: 'WIP limit: the most tasks at work at once',
              hintText: 'Left as it is while empty',
            ),
          ),
          TextField(
            key: const Key('plan-inputs-end'),
            controller: _end,
            decoration: const InputDecoration(labelText: 'Ends at the latest (local time)'),
          ),
          TextField(
            key: const Key('plan-inputs-tokens'),
            controller: _tokens,
            keyboardType: TextInputType.number,
            decoration: const InputDecoration(labelText: 'Usage: the most tokens in total'),
          ),
          if (_wrong case final wrong?)
            Padding(
              padding: const EdgeInsets.only(top: 8),
              child: Text(
                wrong,
                key: const Key('plan-inputs-wrong'),
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              ),
            ),
        ],
      ),
    ),
    actions: [
      TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('Cancel')),
      FilledButton(key: const Key('plan-inputs-set'), onPressed: _keep, child: const Text('Set')),
    ],
  );
}

/// What a placed group is, line by line: its issue, story, repository, lane, times, what it waits for and why it
/// stands there; [groups] names the groups it needs by their issue.
class PlanPlacedFacts extends StatelessWidget {
  const PlanPlacedFacts(this.placed, {super.key, this.story, this.late});

  final PlanPlaced placed;

  /// How far a running issue passed its size's 80th percentile; null for one within it or not running.
  final PlanLate? late;

  /// The placed group's story, whose title it names.
  final PlanStoryEnd? story;

  @override
  Widget build(BuildContext context) {
    final style = DefaultTextStyle.of(context).style;
    // An issue of no story names its own title above, so its line says only that it stands in no story.
    final storyWords = story?.alone ?? false
        ? 'No story'
        : ['Story ${story?.short ?? placed.story}', ?story?.answer.title].join(' ');
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(placed.answer.title ?? placed.title, style: style.copyWith(fontWeight: FontWeight.bold)),
        if (placed.answer.size != null || placed.answer.priority != null)
          Text(['Size ${placed.answer.size ?? '–'}', 'priority ${placed.answer.priority ?? '–'}'].join(' · ')),
        Text(storyWords),
        if (placed.untimed) ...[
          Text('No time: ${placed.untimedWords}', style: style.copyWith(fontWeight: FontWeight.bold)),
          if (placed.start == null || placed.end == null) Text(placed.answer.reason.text),
        ],
        if (placed.critical) Text('On the critical path', style: style.copyWith(fontWeight: FontWeight.bold)),
        if (late case final late?)
          Text(
            "Running ${planSpan(late.running)}, past its size's 80th percentile of ${planSpan(late.p80)}",
            style: style.copyWith(color: _lateInk, fontWeight: FontWeight.bold),
          ),
        for (final words in placed.weaker) WeakerProtectionLine(words),
      ],
    );
  }
}

/// What is done, line by line: its issue by its number too, which its bar is often too short for, its size, its [story]
/// and when it was built.
class _BuiltFacts extends StatelessWidget {
  const _BuiltFacts(this.built, this.story);

  final PlanBuilt built;
  final PlanStoryEnd? story;

  @override
  Widget build(BuildContext context) {
    final bold = DefaultTextStyle.of(context).style.copyWith(fontWeight: FontWeight.bold);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text([built.name, ?built.answer.title].join('  '), style: bold),
        if (built.answer.size case final size?) Text('Size $size'),
        Text(
          story?.alone ?? false ? 'No story' : ['Story ${story?.short ?? built.story}', ?story?.answer.title].join(' '),
        ),
        Text(
          'Done: built ${planClock(built.start)} to ${planClock(built.end)}, '
          '${planSpan(built.end.difference(built.start))}',
          style: bold,
        ),
      ],
    );
  }
}

class _WaitFacts extends StatelessWidget {
  const _WaitFacts(this.placed, this.from, this.until, this.groups);

  final PlanPlaced placed;
  final DateTime from;
  final DateTime until;
  final List<PlanPlaced> groups;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.start,
    mainAxisSize: MainAxisSize.min,
    children: [
      Text('Lane waits', style: DefaultTextStyle.of(context).style.copyWith(fontWeight: FontWeight.bold)),
      if (placed.needs.isEmpty)
        Text('${placed.title} waits: ${placed.answer.reason.text}')
      else
        for (final need in placed.needs) Text('${placed.title} waits for ${_issueOf(groups, need)}'),
      Text('${planClock(from)} to ${planClock(until)}'),
    ],
  );
}

/// The mark of an issue without a time: hatched in its lane, with its number and why it has none.
class _UntimedMark extends StatelessWidget {
  const _UntimedMark(this.placed, {required this.color, required this.shown});

  final PlanPlaced placed;
  final Color color;

  /// Whether it is drawn in full; another story chosen lets it step back.
  final bool shown;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final style = (theme.textTheme.bodySmall ?? const TextStyle()).copyWith(
      fontSize: 10,
      height: 1.2,
      color: theme.colorScheme.onSurface,
    );
    Widget line(String words, TextStyle style) =>
        Text(words, style: style, maxLines: 1, overflow: TextOverflow.ellipsis, textScaler: TextScaler.noScaling);
    return Opacity(
      key: Key('plan-untimed ${placed.answer.group}'),
      opacity: shown ? 1 : 0.18,
      child: CustomPaint(
        painter: _UntimedPainter(color),
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 5),
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              line(placed.title, style.copyWith(fontWeight: FontWeight.bold)),
              line(placed.untimedWords, style),
            ],
          ),
        ),
      ),
    );
  }
}

/// The ground of the mark of an issue without a time: hatched and edged in its lane's color, so it never reads as a bar.
class _UntimedPainter extends CustomPainter {
  _UntimedPainter(this.color);

  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    final rect = Offset.zero & size;
    _hatched(canvas, rect, color.withValues(alpha: 0.18));
    canvas.drawRect(
      rect.deflate(0.75),
      Paint()
        ..color = color
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.5,
    );
  }

  @override
  bool shouldRepaint(_UntimedPainter old) => old.color != color;
}

class _StoryFacts extends StatelessWidget {
  const _StoryFacts(this.story, this.shift, {required this.partly});

  /// Whether an issue of it has no estimate.
  final bool partly;

  final PlanStoryEnd story;

  /// Its shift against its baseline end; null without a baseline.
  final PlanStoryShift? shift;

  @override
  Widget build(BuildContext context) {
    final style = DefaultTextStyle.of(context).style;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(switch (story.end) {
          final end? => 'Built: ${planClock(end)}',
          null => 'No end forecast',
        }, style: style.copyWith(fontWeight: FontWeight.bold)),
        if (partly && story.end != null) const Text('The end counts only what is estimated.'),
        Text([story.short, ?story.answer.title].join(' ')),
        if (shift case final shift?) ...[
          Text('Planned when it joined: ${planClock(shift.baseline)}'),
          Text(
            planShiftWords(shift),
            style: style.copyWith(color: shift.late ? _lateInk : _earlyInk, fontWeight: FontWeight.bold),
          ),
          if (shift.event case final event?)
            Text(
              'Moved last by r${event.revision}${shift.wide ? ', a change of the whole plan' : ''}: ${event.reason.text}',
            ),
        ],
      ],
    );
  }
}

/// Where everything of the chart stands for a time axis [span] wide.
class _GanttLayout {
  _GanttLayout(
    this.plan,
    this.rows,
    this.now,
    this.span,
    this.order,
    this.line,
    this.shown,
    this.scroll, {
    Map<String, PlanStoryShift> shifts = const {},
    TextStyle? labelStyle,
    required double viewFrom,
    required double viewTo,
  }) {
    final work = [
      for (final placed in plan.placements) ...[?placed.start, ?placed.end],
      for (final built in plan.done) ...[built.start, built.end],
      for (final story in plan.stories) ?story.end,
      now,
      ...?plan.deputy?.times,
      // Where nothing has a time, the axis shows a working day, not the minutes left of this hour.
      if (plan.done.isEmpty && plan.placements.every((placed) => placed.untimed)) now.add(const Duration(hours: 8)),
    ];
    final promised = [for (final story in plan.stories) ?story.baseline];
    final first = [...work, ...promised].reduce((a, b) => a.isBefore(b) ? a : b);
    final last = work.reduce((a, b) => a.isAfter(b) ? a : b);
    planStart = first;
    // The chart starts where the plan does, so nothing empty stands before it however far it is zoomed.
    from = DateTime.utc(first.year, first.month, first.day, first.hour, first.minute);
    // The work alone sets the scale and fills the axis, up to the next five minutes. A promised end may be the plan's
    // time limit, hours after the work: it stands past the axis, where the person scrolls to it.
    until = DateTime.utc(last.year, last.month, last.day, last.hour, last.minute - last.minute % 5 + 5);
    for (final end in promised) {
      width = math.max(width, x(end) + 8);
    }
    for (final (index, row) in rows.indexed) {
      final top = rowTop(index);
      if (row.deputy) {
        _placeDeputy(top);
        continue;
      }
      DateTime? laneFree;
      for (final built in row.done) {
        final (left, right) = (x(built.start), x(built.end));
        final gap = math.min(1.5, (right - left) / 4);
        done.add((built, Rect.fromLTRB(left + gap, top + 5, right - gap, top + PlanGantt.rowHeight - 5)));
        if (laneFree == null || built.end.isAfter(laneFree)) laneFree = built.end;
      }
      for (final placed in row.placements) {
        final start = placed.start;
        final end = placed.end;
        if (placed.untimed || start == null || end == null) continue;
        final left = x(start);
        final right = x(end);
        // A gap on each side, so two bars one after the other stand apart.
        final gap = math.min(1.5, (right - left) / 4);
        final bar = Rect.fromLTRB(left + gap, top + 5, right - gap, top + PlanGantt.rowHeight - 5);
        bars.add((placed, bar));
        barOf[placed] = bar;
        final waitedFrom = laneFree ?? (row.subLane == null ? planStart : start);
        if (placed.waits && start.difference(waitedFrom).inMinutes >= 10) {
          final rect = Rect.fromLTRB(x(waitedFrom), top + 11, left, top + PlanGantt.rowHeight - 11);
          waits.add((placed, waitedFrom, start, rect));
        }
        laneFree = end;
      }
      // What has no time stands after the row's last bar, one after the other, where it covers none.
      var left = laneFree == null ? x(planStart) : x(laneFree) + 4;
      for (final placed in row.placements.where((placed) => placed.untimed)) {
        final rect = Rect.fromLTWH(left, top + 5, untimedWidth, PlanGantt.rowHeight - 10);
        untimed.add((placed, rect));
        barOf[placed] = rect;
        left = rect.right + 4;
        width = math.max(width, left + 4);
      }
    }
    for (final story in line == 0 ? const <PlanStoryEnd>[] : plan.stories) {
      final y = storyY(story.story);
      if (!inTimeline(y)) continue;
      final ends = [x(story.end ?? planStart), if (story.baseline case final baseline?) x(baseline)];
      marks.add((
        story,
        Rect.fromLTRB(ends.reduce(math.min) - 8, y - line / 2, ends.reduce(math.max) + 8, y + line / 2),
      ));
    }
    // Each story's number with its shift, or that it has no end forecast, after its later mark, so a line is read
    // without looking to the left; where it does not fit there, before its earlier mark. Where it fits on neither
    // side, it stands at the chart's right edge over its own line, shortened with an ellipsis where it is wider than
    // the chart. A line outside the timeline's shown band gets none. Where the place before the earlier mark is out of
    // the part of the chart shown but the later mark is in it, it stands just before the later one. Where the place
    // after the later mark is out of that part but the earlier mark is in it, it stands beside the earlier one, or at
    // that part's right edge.
    final seen = viewTo - viewFrom;
    // After zooming out the scroll view moves back to the chart's new end only once this is laid out.
    seenFrom = math.max(0.0, math.min(viewFrom, width - seen));
    seenTo = seenFrom + seen;
    for (final story in line == 0 ? const <PlanStoryEnd>[] : plan.stories) {
      final y = storyY(story.story);
      if (!inTimeline(y)) continue;
      final end = story.end;
      final shift = end == null ? null : shifts[story.story];
      final words = end == null
          ? '${story.short}  no end forecast'
          : [story.short, if (shift != null && shift.minutes != 0) planShiftWords(shift)].join('  ');
      final painter = TextPainter(
        text: TextSpan(text: words, style: labelStyle),
        textDirection: TextDirection.ltr,
        maxLines: 1,
      )..layout();
      final ends = [x(end ?? planStart), if (shift != null) x(shift.baseline)];
      final later = ends.reduce(math.max);
      final after = later + 10;
      final before = ends.reduce(math.min) - 10 - painter.width;
      final shown = math.min(painter.width, width - 4);
      final earlier = ends.reduce(math.min);
      final besideEarlier = after + painter.width > seenTo - 2 && earlier >= seenFrom && earlier <= seenTo;
      final left = besideEarlier && before >= seenFrom + 2
          ? before
          : besideEarlier && later > seenTo
          ? math.max(seenFrom + 2, math.min(earlier + 10, seenTo - 2 - shown))
          : after + painter.width <= width - 2
          ? after
          : before >= 2 && before < seenFrom && later >= seenFrom && later <= seenFrom + seen
          ? math.max(seenFrom + 2, later - 10 - shown)
          : before >= 2
          ? before
          : math.max(2.0, width - 2 - shown);
      labels[story.story] = (words, Rect.fromLTWH(left, y - 7, shown, painter.height));
      painter.dispose();
    }
  }

  /// The stories in the order of the stories' table.
  final List<String> order;

  /// The height of a story's line in the timeline, 0 while it is hidden.
  final double line;

  /// The timeline's shown height and how far its lines are scrolled.
  final double shown;
  final double scroll;

  late final double header = PlanGantt.axisHeight + shown;

  /// Whether [y] lies in the timeline's shown band.
  bool inTimeline(double y) => y >= PlanGantt.axisHeight && y < header;

  /// The middle of a story's line.
  double storyY(String story) {
    final ids = [
      for (final id in order)
        if (plan.stories.any((s) => s.story == id)) id,
      for (final s in plan.stories)
        if (!order.contains(s.story)) s.story,
    ];
    final index = math.max(0, ids.indexOf(story));
    return PlanGantt.axisHeight + 3 + (index + 0.5) * line - scroll;
  }

  final PlanRead plan;
  final List<PlanRow> rows;
  final DateTime now;

  /// The width of the time axis.
  final double span;

  /// The chart's width: its time axis, and past it the marks of issues without a time that need more room.
  late double width = span;

  /// The width of the mark of an issue without a time.
  static const double untimedWidth = 132;

  /// The part of the chart the person sees.
  late final double seenFrom;
  late final double seenTo;

  late final DateTime planStart;
  late final DateTime from;
  late final DateTime until;
  final List<(PlanPlaced, Rect)> bars = [];

  /// The bars of what is done.
  final List<(PlanBuilt, Rect)> done = [];

  /// Each time the plan's deputy ran, with its words, and each of its answers and reports.
  final List<(String, String?, Rect)> deputyBars = [];
  final List<(PlanDeputyMark, Rect)> deputyMarks = [];
  final List<(DateTime, bool, Rect)> deputySwitches = [];

  /// The marks of the issues without a time.
  final List<(PlanPlaced, Rect)> untimed = [];
  final Map<PlanPlaced, Rect> barOf = {};
  final List<(PlanPlaced, DateTime, DateTime, Rect)> waits = [];
  final List<(PlanStoryEnd, Rect)> marks = [];

  /// Each story's number with its shift in the timeline, and where it stands, by story.
  final Map<String, (String, Rect)> labels = {};

  double x(DateTime at) => 4 + (span - 12) * at.difference(from).inSeconds / until.difference(from).inSeconds;

  /// Places the deputy's bars, one for each time it ran, and its marks in the row that begins at [top].
  void _placeDeputy(double top) {
    final deputy = plan.deputy;
    if (deputy == null) return;
    for (final (since, until, weaker) in deputy.ran) {
      deputyBars.add((
        'Deputy, ${planClock(since)} to ${until == null ? 'now' : planClock(until)}',
        weaker,
        Rect.fromLTRB(x(since), top + 5, math.max(x(since) + 3, x(until ?? now)), top + PlanGantt.rowHeight - 5),
      ));
    }
    for (final (at, on) in deputy.switches) {
      deputySwitches.add((
        at,
        on,
        Rect.fromCenter(
          center: Offset(x(at), top + PlanGantt.rowHeight / 2),
          width: 12,
          height: PlanGantt.rowHeight - 4,
        ),
      ));
    }
    for (final mark in deputy.marks) {
      deputyMarks.add((mark, Rect.fromCircle(center: Offset(x(mark.at), top + PlanGantt.rowHeight / 2), radius: 7)));
    }
  }

  double rowTop(int index) => header + index * PlanGantt.rowHeight;

  int? rowAt(double y) {
    final index = ((y - header) / PlanGantt.rowHeight).floor();
    return index >= 0 && index < rows.length ? index : null;
  }

  _Hit? hitAt(Offset point) {
    // Of two marks over each other the later is drawn on top, so it is the one read.
    for (final (mark, rect) in deputyMarks.reversed) {
      if (rect.contains(point)) return _DeputyHit('${planClock(mark.at)} ${mark.words}', issue: mark.issue);
    }
    for (final (at, on, rect) in deputySwitches.reversed) {
      if (rect.contains(point)) return _DeputyHit('${planClock(at)} You switched the deputy ${on ? 'on' : 'off'}');
    }
    for (final (words, weaker, rect) in deputyBars) {
      if (rect.contains(point)) return _DeputyHit(words, weaker: weaker);
    }
    for (final (placed, rect) in [...bars, ...untimed]) {
      if (rect.inflate(1).contains(point)) return _BarHit(placed);
    }
    for (final (built, rect) in done) {
      if (rect.inflate(1).contains(point)) return _DoneHit(built);
    }
    // The sign reaches past its bar, which on a very short one is narrower than the sign.
    for (final (placed, rect) in bars) {
      if (placed.weaker.isNotEmpty && weakerProtectionSpot(rect).contains(point)) return _BarHit(placed);
    }
    for (final (placed, from, until, rect) in waits) {
      if (rect.contains(point)) return _WaitHit(placed, from, until);
    }
    // A story's mark.
    for (final (story, rect) in marks) {
      if (rect.contains(point)) return _StoryHit(story);
    }
    return null;
  }
}

/// The axis, the stories' row, the rows' waits, the dependencies, the bars and the now line.
class _ChartPainter extends CustomPainter {
  _ChartPainter(
    this.layout,
    this.theme, {
    required this.story,
    required this.needs,
    required this.critical,
    required this.colorOf,
    required this.laneColor,
    this.late = const {},
    this.shifts = const {},
    this.unanalyzed = const {},
  });

  /// The groups of running issues past their size's 80th percentile.
  final Set<String> late;

  /// Each story's shift against its baseline end.
  final Map<String, PlanStoryShift> shifts;

  /// The groups not analyzed yet, drawn hatched.
  final Set<String> unanalyzed;

  final _GanttLayout layout;
  final ThemeData theme;
  final String? story;
  final bool needs;
  final bool critical;
  final Color Function(String story) colorOf;
  final Color Function(String lane) laneColor;

  double shown(String of) => story == null || story == of ? 1 : 0.18;

  @override
  void paint(Canvas canvas, Size size) {
    final ink = theme.colorScheme.onSurface;
    final fine = ink.withValues(alpha: 0.07);
    final line = ink.withValues(alpha: 0.14);
    final muted = theme.colorScheme.onSurfaceVariant;
    final small = (theme.textTheme.bodySmall ?? const TextStyle(fontSize: 12)).copyWith(fontSize: 11, color: muted);

    // The axis: a line every hour, or closer where an hour is wide, labels where they have room, midnight heavier.
    final hour = layout.x(layout.from.add(const Duration(hours: 1))) - layout.x(layout.from);
    final every = hour >= 110 ? 1 : (hour >= 55 ? 2 : (hour >= 30 ? 4 : 6));
    // The shortest step whose label has room.
    final step = [5, 10, 15, 30].firstWhere((minutes) => hour * minutes / 60 >= 110, orElse: () => 60);
    final gridEvery = Duration(minutes: step);
    // The first line at a whole step at or after the chart's start.
    final first = layout.from.add(Duration(minutes: (step - layout.from.minute % step) % step));
    // Past the work the lines go on to the last promised end; only those in view are drawn, and a label that the
    // view's right edge would cut is left out.
    final right = math.min(size.width, layout.seenTo);
    for (var at = first; layout.x(at) <= right; at = at.add(gridEvery)) {
      final dx = layout.x(at);
      if (dx < layout.seenFrom - 110) continue;
      final local = at.toLocal();
      final midnight = local.hour == 0 && local.minute == 0;
      canvas.drawLine(
        Offset(dx, 24),
        Offset(dx, size.height),
        Paint()
          ..color = midnight ? line : fine
          ..strokeWidth = midnight ? 1.5 : 1,
      );
      if (local.minute == 0 && local.hour % every == 0 || step < 60) {
        _text(canvas, planClock(at), Offset(dx + 3, 6), small, maxWidth: right - dx - 3, whole: true);
      }
    }
    canvas.drawLine(Offset(0, layout.header), Offset(size.width, layout.header), Paint()..color = line);
    for (final (index, row) in layout.rows.indexed) {
      if (row.subLane == null && index > 0) {
        final top = layout.rowTop(index);
        canvas.drawLine(Offset(0, top), Offset(size.width, top), Paint()..color = line);
      }
    }

    // The stories' rows, a line per story with a dot where it is built.
    final timeline = layout.line == 0 ? const <PlanStoryEnd>[] : layout.plan.stories;
    canvas
      ..save()
      ..clipRect(Rect.fromLTWH(0, PlanGantt.axisHeight, size.width, layout.shown));
    for (final end in timeline) {
      canvas.drawLine(
        Offset(0, layout.storyY(end.story)),
        Offset(size.width, layout.storyY(end.story)),
        Paint()..color = fine.withValues(alpha: 0.2),
      );
    }
    for (final end in timeline) {
      final y = layout.storyY(end.story);
      final alpha = shown(end.story);
      final ends = end.end;
      // The story's number with its shift, or that it has no end forecast, where the layout put it, over its marks;
      // cut with an ellipsis only where it is wider than the chart.
      void label() {
        if (layout.labels[end.story] case (final words, final rect)) {
          _text(
            canvas,
            words,
            rect.topLeft,
            _timelineLabelStyle(theme).copyWith(color: muted.withValues(alpha: alpha)),
            maxWidth: rect.width + 0.5,
          );
        }
      }

      if (ends == null) {
        label();
        continue;
      }
      final built = layout.x(ends);
      // The end the plan promised when the story joined: a hollow mark, joined to the built one by a line colored
      // for late or early.
      if (shifts[end.story] case final shift?) {
        final promised = layout.x(shift.baseline);
        final ink = (shift.late ? _lateInk : _earlyInk).withValues(alpha: alpha);
        canvas.drawLine(
          Offset(promised, y),
          Offset(built, y),
          Paint()
            ..color = ink
            ..strokeWidth = 2,
        );
        canvas.drawCircle(
          Offset(promised, y),
          math.min(3.5, layout.line / 2),
          Paint()..color = theme.colorScheme.surface,
        );
        canvas.drawCircle(
          Offset(promised, y),
          math.min(3.5, layout.line / 2),
          Paint()
            ..color = colorOf(end.story).withValues(alpha: alpha)
            ..style = PaintingStyle.stroke
            ..strokeWidth = 1.5,
        );
        // A label between the marks stands on the plain surface, so the line that joins them strikes no word through.
        final (earlier, later) = (math.min(promised, built), math.max(promised, built));
        if (layout.labels[end.story] case (_, final rect) when rect.right > earlier && rect.right < later) {
          canvas.drawRect(
            Rect.fromLTRB(math.max(rect.left - 3, earlier + 5), rect.top, rect.right + 3, rect.bottom),
            Paint()..color = theme.colorScheme.surface,
          );
        }
      }
      canvas.drawCircle(
        Offset(built, y),
        math.min(3.5, layout.line / 2),
        Paint()..color = colorOf(end.story).withValues(alpha: alpha),
      );
      label();
    }

    canvas.restore();

    // Each lane's waits, hatched.
    for (final (placed, _, _, rect) in layout.waits) {
      _hatched(canvas, rect, _hatch.withValues(alpha: shown(placed.story)));
    }

    // What each group needs, as a curve from the needed group's end to the group's start: dashed where the needed
    // group is a sub-issue (an early delivery), solid for a whole issue; blue and heavier on the critical path.
    if (needs) {
      final byGroup = {
        for (final (placed, rect) in [...layout.bars, ...layout.untimed]) placed.answer.group: (placed, rect),
      };
      for (final (placed, rect) in [...layout.bars, ...layout.untimed]) {
        for (final need in placed.needs) {
          final (source, from) = byGroup[need] ?? (null, null);
          if (source == null || from == null) continue;
          final early = source.answer.parent != null;
          final start = Offset(from.right, from.center.dy);
          final end = Offset(rect.left - 2, rect.center.dy);
          final carries = critical && placed.critical && source.critical;
          final alpha = shown(placed.story) * (carries ? 1 : 0.75);
          final color = (carries ? _accent : _ghost).withValues(alpha: alpha);
          final control = math.max(start.dx + 12, (start.dx + end.dx) / 2);
          final path = Path()
            ..moveTo(start.dx, start.dy)
            ..cubicTo(control, start.dy, math.min(control, end.dx - 12), end.dy, end.dx, end.dy);
          final paint = Paint()
            ..color = color
            ..style = PaintingStyle.stroke
            ..strokeWidth = carries ? 2.2 : 1.2;
          if (early) {
            _dashedPath(canvas, path, paint);
          } else {
            canvas.drawPath(path, paint);
          }
          canvas.drawCircle(start, 2.5, Paint()..color = color);
          final head = Path()
            ..moveTo(end.dx, end.dy)
            ..lineTo(end.dx - 7, end.dy - 4)
            ..lineTo(end.dx - 7, end.dy + 4)
            ..close();
          canvas.drawPath(head, Paint()..color = color);
        }
      }
    }

    // What is done: its agent's color, paler, a check mark before its number.
    for (final (built, bar) in layout.done) {
      _done(canvas, built, bar, small, shown(built.story) * (critical ? 0.55 : 1));
    }

    // The bars: the story's color, the issue in white where it fits, the critical path outlined.
    for (final (placed, bar) in layout.bars) {
      // With the critical path shown, the other bars step back a little.
      final alpha = shown(placed.story) * (critical && !placed.critical ? 0.55 : 1);
      if (critical && placed.critical) {
        canvas.drawRRect(
          RRect.fromRectAndRadius(bar.inflate(4), const Radius.circular(7)),
          Paint()
            ..color = _criticalGlow.withValues(alpha: 0.45 * alpha)
            ..maskFilter = const MaskFilter.blur(BlurStyle.normal, 3),
        );
      }
      final color = laneColor(placed.answer.lane);
      if (placed.answer.parent == null) {
        canvas.drawRRect(
          RRect.fromRectAndRadius(bar, const Radius.circular(4)),
          Paint()..color = color.withValues(alpha: alpha),
        );
      } else {
        // A sub-issue's step: its parent's color, lighter, edged in it, so it reads as a part of the bar after it.
        final shape = RRect.fromRectAndRadius(bar, const Radius.circular(4));
        canvas.drawRRect(shape, Paint()..color = Color.lerp(color, Colors.white, 0.45)!.withValues(alpha: alpha));
        canvas.drawRRect(
          shape.deflate(0.75),
          Paint()
            ..color = color.withValues(alpha: alpha)
            ..style = PaintingStyle.stroke
            ..strokeWidth = 1.5,
        );
      }
      // Not analyzed yet: hatched over its color, its length only its size's rough minutes.
      if (unanalyzed.contains(placed.answer.group)) {
        canvas
          ..save()
          ..clipRRect(RRect.fromRectAndRadius(bar, const Radius.circular(4)));
        _hatched(canvas, bar, Colors.white.withValues(alpha: 0.6 * alpha));
        canvas.restore();
      }
      // A running issue, at work or at its gate, is edged; one past its size's 80th percentile carries a corner mark.
      if (placed.answer.reason.code == 'AT_WORK' || placed.answer.reason.code == 'WAITS_AT_GATE') {
        canvas.drawRRect(
          RRect.fromRectAndRadius(bar, const Radius.circular(4)).deflate(0.75),
          Paint()
            ..color = ink.withValues(alpha: 0.8 * alpha)
            ..style = PaintingStyle.stroke
            ..strokeWidth = 1.5,
        );
      }
      if (late.contains(placed.answer.group)) {
        final corner = Path()
          ..moveTo(bar.right - 12, bar.top)
          ..lineTo(bar.right - 3, bar.top)
          ..quadraticBezierTo(bar.right, bar.top, bar.right, bar.top + 3)
          ..lineTo(bar.right, bar.top + 12)
          ..close();
        canvas.drawPath(corner, Paint()..color = _lateInk.withValues(alpha: alpha));
      }
      if (critical && placed.critical) {
        canvas.drawRRect(
          RRect.fromRectAndRadius(bar.inflate(1.5), const Radius.circular(5)),
          Paint()
            ..color = _criticalInk.withValues(alpha: alpha)
            ..style = PaintingStyle.stroke
            ..strokeWidth = 3,
        );
      }
      // Small marks at the bar's right end: a dot in the priority's color, the size and the planned minutes, each
      // left out, the minutes first, where the bar is too short to keep room for its name.
      final onBar = (placed.answer.parent == null ? Colors.white : ink).withValues(alpha: alpha);
      final marks = small.copyWith(
        fontSize: (small.fontSize ?? 12) - 2,
        color: onBar.withValues(alpha: alpha * 0.9),
      );
      final minutes = placed.start != null && placed.end != null
          ? '${placed.end!.difference(placed.start!).inMinutes}m'
          : null;
      var right = bar.right - 4;
      for (final words in [?minutes, ?placed.answer.size]) {
        final painter = TextPainter(
          text: TextSpan(text: words, style: marks),
          textDirection: TextDirection.ltr,
        )..layout();
        if (right - painter.width - 6 < bar.left + 60) break;
        right -= painter.width;
        painter.paint(canvas, Offset(right, bar.center.dy - painter.height / 2));
        right -= 5;
      }
      if (placed.answer.priority case final priority? when right - 8 >= bar.left + 60) {
        canvas.drawCircle(
          Offset(right - 3, bar.center.dy),
          3.5,
          Paint()..color = _priorityColor(priority).withValues(alpha: alpha),
        );
        canvas.drawCircle(
          Offset(right - 3, bar.center.dy),
          3.5,
          Paint()
            ..color = onBar
            ..style = PaintingStyle.stroke
            ..strokeWidth = 1,
        );
        right -= 10;
      }
      // Its number, and its title after it where the bar is long enough; cut with an ellipsis, none on a bar too
      // short for a few letters.
      if (bar.width > 34 && right - bar.left - 8 >= 12) {
        final words = TextPainter(
          text: TextSpan(
            style: small.copyWith(color: onBar),
            children: [
              TextSpan(
                text: placed.title,
                style: const TextStyle(fontWeight: FontWeight.bold),
              ),
              if (placed.answer.title case final title? when title.isNotEmpty) TextSpan(text: '  $title'),
            ],
          ),
          textDirection: TextDirection.ltr,
          maxLines: 1,
          ellipsis: '…',
        )..layout(maxWidth: right - bar.left - 8);
        words.paint(canvas, Offset(bar.left + 5, bar.center.dy - words.height / 2));
      }
    }

    for (final (_, _, rect) in layout.deputyBars) {
      canvas.drawRRect(RRect.fromRectAndRadius(rect, const Radius.circular(4)), Paint()..color = planDeputyInk);
    }
    for (final (_, on, rect) in layout.deputySwitches) {
      paintPlanDeputySwitched(canvas, rect.center, on: on, height: rect.height);
    }
    for (final (mark, rect) in layout.deputyMarks) {
      paintPlanDeputyMark(canvas, rect.center, report: mark.report);
    }

    // The now line.
    final nowX = layout.x(layout.now);
    canvas.drawLine(
      Offset(nowX, 24),
      Offset(nowX, size.height),
      Paint()
        ..color = theme.colorScheme.error
        ..strokeWidth = 2,
    );

    // The signs of weaker protection last, so neither the now line nor a neighboring bar covers one.
    for (final (placed, bar) in layout.bars) {
      if (placed.weaker.isEmpty) continue;
      paintWeakerProtection(canvas, weakerProtectionSpot(bar), theme, alpha: shown(placed.story));
    }
  }

  /// The bar of the done work [built]: the check mark where it has room, then its number and title, then its minutes.
  void _done(Canvas canvas, PlanBuilt built, Rect bar, TextStyle small, double alpha) {
    canvas.drawRRect(
      RRect.fromRectAndRadius(bar, const Radius.circular(4)),
      Paint()..color = _doneColor(theme, laneColor(built.answer.lane)).withValues(alpha: alpha),
    );
    if (bar.width < 16) return;
    final ink = theme.colorScheme.onSurface.withValues(alpha: alpha);
    _check(canvas, Offset(bar.width > 44 ? bar.left + 10 : bar.center.dx, bar.center.dy), ink);
    if (bar.width <= 44) return;
    var right = bar.right - 4;
    final minutes = TextPainter(
      text: TextSpan(
        text: '${built.end.difference(built.start).inMinutes}m',
        style: small.copyWith(fontSize: (small.fontSize ?? 12) - 2, color: ink),
      ),
      textDirection: TextDirection.ltr,
    )..layout();
    if (right - minutes.width - 6 >= bar.left + 76) {
      right -= minutes.width;
      minutes.paint(canvas, Offset(right, bar.center.dy - minutes.height / 2));
      right -= 5;
    }
    final words = TextPainter(
      text: TextSpan(
        style: small.copyWith(color: ink),
        children: [
          TextSpan(
            text: built.name,
            style: const TextStyle(fontWeight: FontWeight.bold),
          ),
          if (built.answer.title case final title? when title.isNotEmpty) TextSpan(text: '  $title'),
        ],
      ),
      textDirection: TextDirection.ltr,
      maxLines: 1,
      ellipsis: '…',
    )..layout(maxWidth: math.max(0, right - bar.left - 20));
    words.paint(canvas, Offset(bar.left + 18, bar.center.dy - words.height / 2));
  }

  void _dashedPath(Canvas canvas, Path path, Paint paint) {
    for (final metric in path.computeMetrics()) {
      for (var at = 0.0; at < metric.length; at += 8) {
        canvas.drawPath(metric.extractPath(at, math.min(at + 4.5, metric.length)), paint);
      }
    }
  }

  @override
  bool shouldRepaint(_ChartPainter old) =>
      old.layout != layout ||
      old.theme != theme ||
      old.story != story ||
      old.needs != needs ||
      old.critical != critical ||
      !setEquals(old.late, late) ||
      !setEquals(old.unanalyzed, unanalyzed) ||
      !mapEquals(old.shifts, shifts);
}

void _hatched(Canvas canvas, Rect rect, Color color) {
  canvas.save();
  canvas.clipRRect(RRect.fromRectAndRadius(rect, const Radius.circular(3)));
  final paint = Paint()
    ..color = color
    ..strokeWidth = 2.5;
  for (var at = rect.left - rect.height; at < rect.right; at += 6) {
    canvas.drawLine(Offset(at, rect.bottom), Offset(at + rect.height, rect.top), paint);
  }
  canvas.restore();
}

/// An agent's [color] on the bar of a done issue.
Color _doneColor(ThemeData theme, Color color) => Color.lerp(color, theme.colorScheme.surface, 0.65)!;

/// The check mark of a done issue around [center].
void _check(Canvas canvas, Offset center, Color color) => canvas.drawPath(
  Path()
    ..moveTo(center.dx - 4, center.dy)
    ..lineTo(center.dx - 1, center.dy + 3)
    ..lineTo(center.dx + 4, center.dy - 3.5),
  Paint()
    ..color = color
    ..style = PaintingStyle.stroke
    ..strokeWidth = 1.8
    ..strokeCap = StrokeCap.round,
);

class _DoneSwatch extends CustomPainter {
  _DoneSwatch(this.theme, this.color);

  final ThemeData theme;
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    canvas.drawRRect(
      RRect.fromRectAndRadius(Offset.zero & size, const Radius.circular(2)),
      Paint()..color = _doneColor(theme, color),
    );
    _check(canvas, size.center(Offset.zero), theme.colorScheme.onSurface);
  }

  @override
  bool shouldRepaint(_DoneSwatch old) => old.theme != theme || old.color != color;
}

class _BuiltSwatch extends CustomPainter {
  @override
  void paint(Canvas canvas, Size size) => canvas.drawCircle(size.center(Offset.zero), 3.5, Paint()..color = _ghost);

  @override
  bool shouldRepaint(_BuiltSwatch old) => false;
}

class _HatchSwatch extends CustomPainter {
  @override
  void paint(Canvas canvas, Size size) => _hatched(canvas, Offset.zero & size, _hatch);

  @override
  bool shouldRepaint(_HatchSwatch old) => false;
}

class _LineSwatch extends CustomPainter {
  _LineSwatch({required this.dashed});

  final bool dashed;

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()
      ..color = _ghost
      ..strokeWidth = 1.2;
    final y = size.height / 2;
    if (!dashed) {
      canvas.drawLine(Offset(0, y), Offset(size.width, y), paint);
      return;
    }
    for (var at = 0.0; at < size.width; at += 8) {
      canvas.drawLine(Offset(at, y), Offset(math.min(at + 4.5, size.width), y), paint);
    }
  }

  @override
  bool shouldRepaint(_LineSwatch old) => old.dashed != dashed;
}

/// Paints [words] at [at] in one line cut to [maxWidth], or not at all when they do not fit whole and [whole] is set.
/// A priority's dot color, the highest the strongest.
Color _priorityColor(String priority) => switch (priority) {
  'Highest' => const Color(0xFFB71C1C),
  'High' => const Color(0xFFF4511E),
  'Medium' => const Color(0xFFFFC107),
  'Low' => const Color(0xFF8BC34A),
  _ => const Color(0xFFB0BEC5),
};

/// The style of a story's number with its shift in the timeline, without its color.
TextStyle _timelineLabelStyle(ThemeData theme) =>
    (theme.textTheme.bodySmall ?? const TextStyle(fontSize: 12)).copyWith(fontSize: 10);

void _text(
  Canvas canvas,
  String words,
  Offset at,
  TextStyle style, {
  double maxWidth = double.infinity,
  bool whole = false,
}) {
  if (maxWidth < 12) return;
  final painter = TextPainter(
    text: TextSpan(text: words, style: style),
    textDirection: TextDirection.ltr,
    maxLines: 1,
    ellipsis: '…',
  )..layout(maxWidth: maxWidth);
  if (whole && painter.didExceedMaxLines) return;
  painter.paint(canvas, at);
}

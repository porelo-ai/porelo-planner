/// The line above a plan's picture that says what happened while the person was away, and what it unfolds to.
library;

import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show PlanEventKind, PlanMaker, PlanMakerKind, PlanReportEntry, PlanReportEntryGroup, PlanStory;

import '../shared/client.dart';
import '../shared/reading.dart';
import '../shared/ui/style.dart';
import 'plan_events.dart';
import 'plan_gantt.dart';
import 'plan_read.dart';
import 'plan_release.dart' show releaseTokenWords;
import 'plan_report.dart';
import 'planner_source.dart';

/// What happened under [plan] since the person marked it as read: one line, which unfolds to every event in its group.
/// It reads the report itself, anew each time the plan was read anew.
class PlanReportLine extends StatefulWidget {
  /// Takes the source, the plan as read, and the most room the line and its unfolded part may take.
  const PlanReportLine({
    super.key,
    required this.source,
    required this.project,
    required this.plan,
    required this.most,
  });

  /// Where the report is read and marked as read.
  final PlannerSource source;

  /// The plan's project.
  final String project;

  /// The plan, running or ended.
  final PlanRead plan;

  /// The most height the unfolded line takes; what is longer scrolls.
  final double most;

  /// The width below which an event stands on two lines.
  static const double narrow = 720;

  @override
  State<PlanReportLine> createState() => _PlanReportLineState();
}

class _PlanReportLineState extends State<PlanReportLine> {
  PlanReportRead? _report;
  String? _failed;
  String? _notMarked;
  bool _open = false;
  bool _marking = false;

  /// Counts the reads, so an answer a later read overtook is dropped.
  int _reads = 0;

  @override
  void initState() {
    super.initState();
    unawaited(_read());
  }

  @override
  void didUpdateWidget(PlanReportLine old) {
    super.didUpdateWidget(old);
    if (!identical(old.plan, widget.plan)) unawaited(_read());
  }

  static String _why(PlanningRefusal refusal) => refusal.description.isEmpty ? refusal.name : refusal.description;

  Future<void> _read() async {
    final read = ++_reads;
    try {
      final report = await planReportAll(
        (since) => widget.source.readPlanReport(widget.project, widget.plan.answer.id, since: since),
      );
      if (!mounted || read != _reads) return;
      setState(() {
        _report = report;
        _failed = null;
      });
    } on PlanningRefusal catch (refusal) {
      if (!mounted || read != _reads) return;
      setState(() {
        _report = null;
        _failed = _why(refusal);
      });
    } on PlanningUnsupported catch (unsupported) {
      if (!mounted || read != _reads) return;
      setState(() {
        _report = null;
        _failed = unsupported.words;
      });
    }
  }

  /// Marks what is shown as read, never what came to the plan since.
  Future<void> _mark(PlanReportRead shown) async {
    setState(() {
      _marking = true;
      _notMarked = null;
    });
    try {
      await widget.source.markPlanRead(widget.project, widget.plan.answer.id, shown.revision);
      await _read();
    } on PlanningRefusal catch (refusal) {
      if (mounted) setState(() => _notMarked = _why(refusal));
    } finally {
      if (mounted) setState(() => _marking = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final report = _report;
    if (_failed case final why?) {
      return Padding(
        padding: const EdgeInsets.symmetric(horizontal: Space.normal, vertical: Space.tight),
        child: Text(
          'What happened under the plan could not be read: $why',
          key: const Key('plan-report-failed'),
          style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.error),
        ),
      );
    }
    if (report == null) return const SizedBox.shrink();
    final open = _open;
    return ConstrainedBox(
      constraints: BoxConstraints(maxHeight: widget.most),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Material(
            type: MaterialType.transparency,
            child: InkWell(
              key: const Key('plan-report-line'),
              onTap: () => setState(() => _open = !_open),
              child: Padding(
                padding: const EdgeInsets.symmetric(horizontal: Space.normal, vertical: Space.small),
                child: Row(
                  children: [
                    Expanded(
                      child: Text(
                        planReportWords(report),
                        key: const Key('plan-report-words'),
                        style: report.entries.isEmpty
                            ? theme.textTheme.bodyMedium?.copyWith(color: theme.colorScheme.onSurfaceVariant)
                            : theme.textTheme.bodyMedium?.copyWith(fontWeight: FontWeight.w500),
                      ),
                    ),
                    Icon(
                      open ? Icons.expand_less : Icons.expand_more,
                      size: PlanningStyle.rowIcon,
                      semanticLabel: open ? 'Fold' : 'Unfold',
                    ),
                  ],
                ),
              ),
            ),
          ),
          if (open)
            Flexible(
              child: _Unfolded(
                report: report,
                plan: widget.plan,
                marking: _marking,
                notMarked: _notMarked,
                // A report whose beginning is gone says so until it is marked, also with nothing after it.
                onMark: report.entries.isEmpty && !report.cut ? null : () => _mark(report),
              ),
            ),
          const Divider(height: 1),
        ],
      ),
    );
  }
}

/// The report in one line, such as "Since 2026-12-21 22:10: 2 left for you, 5 decisions, 3 landed".
String planReportWords(PlanReportRead report) {
  final since = report.since;
  final counts = [
    for (final MapEntry(key: group, value: entries) in report.groups.entries) _count(group, entries.length),
  ].join(', ');
  if (report.cut) {
    const gone = 'Earlier events are no longer kept';
    return counts.isEmpty ? '$gone. Nothing new after them.' : '$gone. After them: $counts';
  }
  final from = since == null ? 'you read last' : planEndWords(since.toLocal());
  return counts.isEmpty ? 'Nothing new since $from.' : 'Since $from: $counts';
}

String _count(String group, int count) => switch (group) {
  PlanReportEntryGroup.leftForPerson => '$count left for you',
  PlanReportEntryGroup.taskStopped => count == 1 ? '1 task stopped' : '$count tasks stopped',
  PlanReportEntryGroup.decision => count == 1 ? '1 decision' : '$count decisions',
  PlanReportEntryGroup.atGate => '$count at the gate',
  PlanReportEntryGroup.landed => '$count landed',
  PlanReportEntryGroup.issueCreated => count == 1 ? '1 new issue' : '$count new issues',
  PlanReportEntryGroup.forecastMoved => count == 1 ? '1 forecast moved' : '$count forecasts moved',
  PlanReportEntryGroup.usage => '$count about usage',
  PlanReportEntryGroup.plannerAway => count == 1 ? 'planner away once' : 'planner away $count times',
  _ => '$count of $group',
};

String _heading(String group) => switch (group) {
  PlanReportEntryGroup.leftForPerson => 'Left for you',
  PlanReportEntryGroup.taskStopped => 'Tasks stopped',
  PlanReportEntryGroup.decision => 'Decisions',
  PlanReportEntryGroup.atGate => 'At the gate',
  PlanReportEntryGroup.landed => 'Landed',
  PlanReportEntryGroup.issueCreated => 'New issues',
  PlanReportEntryGroup.forecastMoved => 'Forecast moved',
  PlanReportEntryGroup.usage => 'Usage',
  PlanReportEntryGroup.plannerAway => 'Planner away',
  _ => group,
};

String _maker(PlanMaker maker) => switch (maker.kind) {
  PlanMakerKind.person => 'You',
  PlanMakerKind.deputy => 'Deputy',
  PlanMakerKind.assistant => 'Assistant',
  PlanMakerKind.task => switch (maker.role) {
    final role? => 'Task ($role)',
    null => 'Task',
  },
  PlanMakerKind.planner => 'Planner',
  PlanMakerKind.outside => 'Outside the planner',
  final other => other,
};

/// The groups the unfolded report shows: those with an event, and always the usage, which says what the plan used.
List<(String, List<PlanReportEntry>)> _shown(PlanReportRead report) => [
  for (final group in planReportGroups)
    if (report.groups[group] case final entries?)
      (group, entries)
    else if (group == PlanReportEntryGroup.usage)
      (group, const []),
  for (final MapEntry(key: group, value: entries) in report.groups.entries)
    if (!planReportGroups.contains(group)) (group, entries),
];

/// What the plan's tasks used over the whole plan, which is not what they used since the person read last.
String _used(int? tokens) {
  if (tokens == null) return "How many tokens the plan's tasks used so far is not known whole.";
  // From a million on rounded to a tenth of one, since no person reads the last digits.
  final shown = tokens < 1000000 ? tokens : (tokens / 100000).round() * 100000;
  return "The plan's tasks used ${releaseTokenWords(shown)} tokens so far.";
}

/// The unfolded report: each group with its events, how far each story is off, and the mark as read.
class _Unfolded extends StatelessWidget {
  const _Unfolded({
    required this.report,
    required this.plan,
    required this.marking,
    required this.notMarked,
    required this.onMark,
  });

  final PlanReportRead report;
  final PlanRead plan;
  final bool marking;
  final String? notMarked;
  final VoidCallback? onMark;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final stories = {for (final story in report.stories) ?story.story, for (final end in plan.stories) end.story};
    final heading = theme.textTheme.titleSmall;
    return LayoutBuilder(
      builder: (context, box) {
        final narrow = box.maxWidth < PlanReportLine.narrow;
        return Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Flexible(
              child: SingleChildScrollView(
                key: const Key('plan-report-unfolded'),
                padding: const EdgeInsets.fromLTRB(Space.normal, 0, Space.normal, Space.small),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    for (final (group, entries) in _shown(report)) ...[
                      Padding(
                        padding: const EdgeInsets.only(top: Space.small, bottom: Space.tight),
                        child: Text(_heading(group), key: Key('plan-report-group $group'), style: heading),
                      ),
                      if (group == PlanReportEntryGroup.usage)
                        Padding(
                          padding: const EdgeInsets.symmetric(vertical: 3),
                          child: Text(
                            _used(report.tokensUsed),
                            key: const Key('plan-report-used'),
                            style: theme.textTheme.bodySmall,
                          ),
                        ),
                      for (final entry in entries)
                        _Line(entry: entry, stories: stories, planId: plan.answer.id, narrow: narrow),
                    ],
                    if (report.stories.isNotEmpty) ...[
                      Padding(
                        padding: const EdgeInsets.only(top: Space.small, bottom: Space.tight),
                        child: Text('Stories against their plan', style: heading),
                      ),
                      for (final story in report.stories) _StoryOff(story: story),
                    ],
                  ],
                ),
              ),
            ),
            if (onMark != null)
              Padding(
                padding: const EdgeInsets.fromLTRB(Space.normal, Space.tight, Space.normal, Space.small),
                child: Wrap(
                  spacing: Space.normal,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    OutlinedButton(
                      key: const Key('plan-report-mark'),
                      onPressed: marking ? null : onMark,
                      child: const Text('Mark as read'),
                    ),
                    if (notMarked case final why?)
                      Text(
                        'Not marked as read: $why',
                        key: const Key('plan-report-not-marked'),
                        style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.error),
                      ),
                  ],
                ),
              ),
          ],
        );
      },
    );
  }
}

/// One event: its time, what it is about, who made it, why, and the rule it was made under.
class _Line extends StatelessWidget {
  const _Line({required this.entry, required this.stories, required this.planId, required this.narrow});

  final PlanReportEntry entry;
  final Set<String> stories;
  final String planId;
  final bool narrow;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final small = theme.textTheme.bodySmall ?? const TextStyle(fontSize: 12);
    final muted = small.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final event = entry.event;
    final time = Text(planEndWords(event.time.toLocal()), style: muted);
    final about = Text(
      _about(),
      style: small.copyWith(fontWeight: FontWeight.w500),
      maxLines: narrow || _ofOffer ? null : 1,
      overflow: narrow || _ofOffer ? null : TextOverflow.ellipsis,
    );
    final maker = Text(_maker(event.maker), style: muted);
    final why = Text.rich(
      TextSpan(
        children: [
          TextSpan(text: _why()),
          if (_moved() case final moved?) TextSpan(text: ' $moved'),
          if (_away() case final away?) TextSpan(text: ' $away'),
          if (entry.cause case final cause?) TextSpan(text: ' ${_cause(cause.reason.text)}'),
          if (event.rule case final rule?) TextSpan(text: '  Rule: $rule', style: muted),
        ],
      ),
      style: small,
    );
    return Padding(
      key: Key('plan-report-event ${event.revision}'),
      padding: const EdgeInsets.symmetric(vertical: 3),
      child: narrow
          ? Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Wrap(spacing: Space.small, children: [time, about, maker]),
                why,
              ],
            )
          : Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                SizedBox(width: 128, child: time),
                SizedBox(width: 220, child: about),
                const SizedBox(width: Space.small),
                SizedBox(width: 140, child: maker),
                const SizedBox(width: Space.small),
                Expanded(child: why),
              ],
            ),
    );
  }

  /// Whether the event is a task's end or landing, whose subject is its offer.
  bool get _ofOffer =>
      (entry.group == PlanReportEntryGroup.landed || entry.group == PlanReportEntryGroup.taskStopped) &&
      // The stop of the plan's deputy is about the plan.
      entry.event.subject != planId;

  /// What the event is about. An offer's number tells the person nothing, so the story it worked on stands in its place
  /// with the issues the event names; an issue of no story is its own story and stands once.
  String _about() {
    final event = entry.event;
    if (!_ofOffer) return event.about(stories, planId);
    final story = event.storyIn(stories) ?? 'A story the planner does not name';
    final issues = [
      for (final issue in (event.change['issues'] ?? '').split(','))
        if (issue.isNotEmpty && issue != story) issue,
    ];
    return issues.isEmpty ? story : '$story · ${issues.join(', ')}';
  }

  /// Where a story's end or an item's state moved to, which only the event's change names.
  String? _moved() {
    final change = entry.event.change;
    if (entry.group == PlanReportEntryGroup.forecastMoved) {
      final end = DateTime.tryParse(change['endByEstimates'] ?? '');
      return end == null ? null : 'It now ends ${planEndWords(end.toLocal())}.';
    }
    if (entry.event.kind != PlanEventKind.issueMoved) return null;
    return switch ((change['from'], change['to'])) {
      (final from?, final to?) => 'From $from to $to.',
      _ => null,
    };
  }

  /// Why it was; the end of a hold for usage carries the hold's own reason, which would read as if it began again.
  String _why() {
    final event = entry.event;
    if (event.kind != PlanEventKind.planResumed) return event.reason.text;
    return switch (event.reason.code) {
      'USAGE_REACHED' => "The agents' usage limit no longer holds the plan.",
      'PLAN_USAGE_REACHED' => "The plan's usage bound no longer holds the plan.",
      _ => event.reason.text,
    };
  }

  String _cause(String text) => entry.group == PlanReportEntryGroup.forecastMoved ? 'Moved by: $text' : 'Why: $text';

  /// The time the planner was away, which only the event's change names.
  String? _away() {
    if (entry.group != PlanReportEntryGroup.plannerAway) return null;
    final from = DateTime.tryParse(entry.event.change['from'] ?? '');
    final to = DateTime.tryParse(entry.event.change['to'] ?? '');
    return from == null || to == null ? null : 'From ${planEndWords(from.toLocal())} to ${planEndWords(to.toLocal())}.';
  }
}

/// A story, or an issue of no story, with how far it was reached off its planned end.
class _StoryOff extends StatelessWidget {
  const _StoryOff({required this.story});

  final PlanStory story;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final small = theme.textTheme.bodySmall ?? const TextStyle(fontSize: 12);
    final id = story.story ?? story.issue ?? '';
    return Padding(
      key: Key('plan-report-story $id'),
      padding: const EdgeInsets.symmetric(vertical: 3),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Expanded(child: Text([id, ?story.title].join(' '), style: small)),
          const SizedBox(width: Space.normal),
          Text(_off(), style: small.copyWith(fontWeight: FontWeight.w500)),
        ],
      ),
    );
  }

  String _off() {
    if (story.reached == null) return 'not reached yet';
    final off = story.offBy;
    if (off == null) return 'reached, without a planned end';
    final minutes = off.round();
    if (minutes == 0) return 'on time';
    return '${planSpan(Duration(minutes: minutes.abs()))} ${minutes > 0 ? 'late' : 'early'}';
  }
}

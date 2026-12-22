/// The plan's events section: every event the planner keeps, newest first, each with its revision, time, story or
/// the whole plan, why it was made and what it changed.
library;

import 'package:flutter/material.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanEvent;

import 'plan_events.dart';

/// The plan's events as a scrolled list, scrolled to the marked event when it is marked.
class PlanEventsView extends StatefulWidget {
  /// Takes the events read whole, the plan's stories and its id, and the revision a story's shift links to.
  const PlanEventsView({
    super.key,
    required this.events,
    required this.stories,
    required this.planId,
    this.highlighted,
  });

  /// The events and the revision they start at.
  final PlanEventList events;

  /// The plan's stories, to lay each event on its story.
  final Set<String> stories;

  /// The plan's id, which an event about the whole plan names.
  final String planId;

  /// The revision of the event a story's shift links to, marked in the list.
  final int? highlighted;

  /// The height of one event's line: two lines of small text at most.
  static const double line = 40;

  @override
  State<PlanEventsView> createState() => _PlanEventsViewState();
}

class _PlanEventsViewState extends State<PlanEventsView> {
  final _scroller = ScrollController();

  @override
  void initState() {
    super.initState();
    _scrollToMarked();
  }

  @override
  void didUpdateWidget(PlanEventsView old) {
    super.didUpdateWidget(old);
    if (old.highlighted != widget.highlighted || !identical(old.events, widget.events)) _scrollToMarked();
  }

  @override
  void dispose() {
    _scroller.dispose();
    super.dispose();
  }

  /// Brings the marked event into view once the list is laid out.
  void _scrollToMarked() {
    final marked = widget.highlighted;
    if (marked == null) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_scroller.hasClients) return;
      final index = widget.events.events.reversed.toList().indexWhere((event) => event.revision == marked);
      if (index < 0) return;
      final position = _scroller.position;
      final top = index * PlanEventsView.line;
      final shown = top >= position.pixels && top + PlanEventsView.line <= position.pixels + position.viewportDimension;
      if (!shown) _scroller.jumpTo(top.clamp(0.0, position.maxScrollExtent));
    });
  }

  @override
  Widget build(BuildContext context) {
    final events = widget.events;
    final stories = widget.stories;
    final planId = widget.planId;
    final highlighted = widget.highlighted;
    final theme = Theme.of(context);
    final small = theme.textTheme.bodySmall ?? const TextStyle(fontSize: 12);
    final muted = small.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final startsAt = events.startsAt;
    final shown = events.events.reversed.toList();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (startsAt != null)
          Padding(
            padding: const EdgeInsets.fromLTRB(8, 4, 8, 4),
            child: Text(
              "The planner keeps the plan's events from revision $startsAt on.",
              style: muted.copyWith(fontStyle: FontStyle.italic),
            ),
          ),
        if (shown.isEmpty)
          Padding(
            padding: const EdgeInsets.all(8),
            child: Text('No events yet.', style: muted),
          ),
        Expanded(
          child: ListView.builder(
            controller: _scroller,
            itemExtent: PlanEventsView.line,
            itemCount: shown.length,
            itemBuilder: (context, index) {
              final event = shown[index];
              final whole = event.subject == planId;
              return _EventRow(
                event: event,
                story: whole ? null : event.storyIn(stories),
                whole: whole,
                marked: event.revision == highlighted,
                small: small,
                muted: muted,
              );
            },
          ),
        ),
      ],
    );
  }
}

class _EventRow extends StatelessWidget {
  const _EventRow({
    required this.event,
    required this.story,
    required this.whole,
    required this.marked,
    required this.small,
    required this.muted,
  });

  final PlanEvent event;
  final String? story;
  final bool whole;
  final bool marked;
  final TextStyle small;
  final TextStyle muted;

  @override
  Widget build(BuildContext context) {
    final at = event.time.toLocal();
    final time = '${_two(at.hour)}:${_two(at.minute)}';
    final story = this.story;
    final String about;
    if (whole) {
      about = 'Whole plan';
    } else if (story == null || event.subject.startsWith('$story:') || event.subject == story) {
      about = event.subject;
    } else {
      about = '$story · ${event.subject}';
    }
    final change = [for (final MapEntry(:key, :value) in event.change.entries) '$key: $value'].join(', ');
    return Container(
      key: Key('plan-event-${event.revision}${marked ? '-marked' : ''}'),
      color: marked ? Theme.of(context).colorScheme.primaryContainer : null,
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(width: 44, child: Text('r${event.revision}', style: muted)),
          SizedBox(width: 44, child: Text(time, style: muted)),
          SizedBox(
            width: 150,
            child: Text(_kind(event.kind), style: small, maxLines: 1, overflow: TextOverflow.ellipsis),
          ),
          SizedBox(
            width: 200,
            child: Text(
              about,
              style: whole ? small.copyWith(fontWeight: FontWeight.bold) : small,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
            ),
          ),
          Expanded(
            child: Text.rich(
              TextSpan(
                children: [
                  TextSpan(text: event.reason.text, style: small),
                  if (change.isNotEmpty) TextSpan(text: '  $change', style: muted),
                ],
              ),
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
          ),
        ],
      ),
    );
  }

  static String _two(int value) => value.toString().padLeft(2, '0');

  /// A kind such as `TASK_STARTED` in words: "Task started".
  static String _kind(String kind) {
    final words = kind.toLowerCase().split('_').where((word) => word.isNotEmpty).toList();
    if (words.isEmpty) return kind;
    return [words.first[0].toUpperCase() + words.first.substring(1), ...words.skip(1)].join(' ');
  }
}

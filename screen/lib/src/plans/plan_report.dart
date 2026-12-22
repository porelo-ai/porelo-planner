/// What happened under a plan while the person was away, as the planner's getPlanReport answers it, read whole.
library;

import 'package:porelo_contracts_planner/planner.dart'
    show PlanReport, PlanReportEntry, PlanReportEntryGroup, PlanStory;

import '../shared/client.dart';
import 'plan_events.dart';

/// The groups in the order the person reads them: first what waits for the person.
const planReportGroups = [
  PlanReportEntryGroup.leftForPerson,
  PlanReportEntryGroup.taskStopped,
  PlanReportEntryGroup.decision,
  PlanReportEntryGroup.atGate,
  PlanReportEntryGroup.landed,
  PlanReportEntryGroup.issueCreated,
  PlanReportEntryGroup.forecastMoved,
  PlanReportEntryGroup.usage,
  PlanReportEntryGroup.plannerAway,
];

/// A plan's report read whole: every page from where the person read last, or from where the planner still keeps it.
class PlanReportRead {
  /// Takes what the pages answered.
  PlanReportRead({
    required this.since,
    required this.revision,
    required this.entries,
    required this.stories,
    required this.tokensUsed,
    required this.cut,
  });

  /// When the last event before the report was; null where that event is no longer kept.
  final DateTime? since;

  /// The last revision the pages cover, which a mark as read names.
  final int revision;

  /// What happened, oldest first.
  final List<PlanReportEntry> entries;

  /// The plan's stories and issues of no story with how far each is off.
  final List<PlanStory> stories;

  /// The tokens the plan's tasks used so far, over the whole plan; null where that is not known whole.
  final int? tokensUsed;

  /// Whether events the person has not read are no longer kept, so the report starts after them.
  final bool cut;

  /// The entries by their group, in the order of [planReportGroups]; a group this screen does not know stands last.
  late final Map<String, List<PlanReportEntry>> groups = () {
    final found = <String, List<PlanReportEntry>>{for (final group in planReportGroups) group: []};
    for (final entry in entries) {
      found.putIfAbsent(entry.group, () => []).add(entry);
    }
    return found..removeWhere((_, entries) => entries.isEmpty);
  }();
}

/// What the screen reads of a page of the report beyond its members.
extension PlanReportPageView on PlanReport {
  /// When the event before the page was; a [FormatException] where the planner's text is no time.
  DateTime? get sinceTime => switch (sinceAt) {
    final at? => DateTime.tryParse(at)?.toUtc() ?? (throw const FormatException('sinceAt is not a time')),
    null => null,
  };

  /// Throws a [FormatException] where a time to be shown is none.
  void check() {
    sinceTime;
    for (final entry in entries) {
      entry.event.time;
    }
  }
}

/// Reads every page of a plan's report through [page], which answers the page from a revision, and without one the
/// first page after what the person marked as read. An answer RevisionGone starts the report again at the oldest kept
/// revision and says so; a page whose next revision does not move on is refused as `BadAnswer`.
Future<PlanReportRead> planReportAll(Future<PlanReport> Function(int? since) page) async {
  final entries = <PlanReportEntry>[];
  PlanReport? first;
  var cut = false;
  int? since;
  while (true) {
    final PlanReport read;
    try {
      read = await page(since);
    } on PlanningRefusal catch (refusal) {
      final oldest = refusal.parameters['oldest'];
      if (refusal.name != 'RevisionGone' || oldest is! int || cut) rethrow;
      cut = true;
      since = oldest;
      first = null;
      entries.clear();
      continue;
    }
    first ??= read;
    entries.addAll(read.entries);
    final next = read.next;
    if (next == null) {
      return PlanReportRead(
        since: first.sinceTime,
        revision: read.revision,
        entries: List.unmodifiable(entries),
        stories: read.stories ?? const [],
        tokensUsed: read.tokensUsed,
        cut: cut,
      );
    }
    if (next <= read.since || next <= read.revision) {
      throw const PlanningRefusal(
        'BadAnswer',
        {},
        "the planner answered a page of the plan's report that does not move on",
      );
    }
    since = next;
  }
}

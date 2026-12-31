import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart';

import '../shared/planning_machines.dart';

/// The open analyses of one planner's projects, each from its making until it is accepted or ended, the oldest first.
/// The window's menu, a story's card and a task's link all read them here, so they cannot differ.
///
/// The planner's list of projects gives each project's whole set, and the event `analysis` what changes between two
/// lists.
class OpenAnalyses extends ChangeNotifier {
  final _open = <String, List<OpenAnalysis>>{};

  /// When each analysis was told last, as [now] counts.
  final _toldAt = <(String, String), int>{};
  int _now = 0;

  /// The keys of the questions the person has yet to answer, by project and analysis.
  final _questions = <(String, String), Set<String>>{};

  /// The keys of the questions of [analysis] the person has yet to answer, as the planner told it last; null where it
  /// told none of its questions yet.
  Set<String>? questionsOf(String project, String analysis) => _questions[(project, analysis)];

  /// Counts what was told; a list of projects names the count its read began at.
  int get now => _now;

  /// The open analyses of [project], none where the planner told none yet.
  List<OpenAnalysis> of(String project) => _open[project] ?? const [];

  /// The analysis a page of [story] shows: the oldest open one that covers it.
  OpenAnalysis? covering(String project, String story) =>
      of(project).where((each) => each.stories.contains(story)).firstOrNull;

  /// The analysis a run of [story] waits for: the oldest open one that covers it and is no plan's draft's, whose
  /// analysis is never a run's.
  OpenAnalysis? ofRun(String project, String story) =>
      of(project).where((each) => each.plan == null && each.stories.contains(story)).firstOrNull;

  /// Takes [read] as the planner told it last; one without a standing is accepted or ended and stands no longer.
  void told(String project, Analysis read) {
    _toldAt[(project, read.analysis)] = ++_now;
    final held = of(project);
    final at = held.indexWhere((each) => each.analysis == read.analysis);
    final standing = read.standing;
    final next = [...held];
    if (standing != null) {
      final now = OpenAnalysis(
        analysis: read.analysis,
        stories: read.stories,
        standing: standing,
        tasks: [for (final agent in read.agents) ?agent.task],
        // Only the list of projects names the plan.
        plan: at < 0 ? null : held[at].plan,
      );
      at < 0 ? next.add(now) : next[at] = now;
    } else if (at >= 0) {
      next.removeAt(at);
    }
    final key = (project, read.analysis);
    final open = {
      for (final question in read.questions)
        if (question.standing != AnalysisQuestionStanding.answered) question.key,
    };
    final asked = standing == null ? _questions.remove(key) != null : !setEquals(_questions[key], open);
    if (standing != null) _questions[key] = open;
    if (_put(project, next) || asked) notifyListeners();
  }

  /// Takes the planner's list of projects, whose read began when [now] was [since], and answers each analysis it no
  /// longer names. What was told after that stands over the list, which may be older: an analysis ended meanwhile does
  /// not come back, and one made meanwhile stays. A project whose analyses cannot be read keeps what stands.
  List<(String project, String analysis)> listed(List<ProjectRow> rows, int since) {
    final gone = <(String, String)>[];
    var changed = false;
    void put(String project, List<OpenAnalysis> next) {
      final kept = {for (final each in next) each.analysis};
      gone.addAll([
        for (final each in of(project))
          if (!kept.contains(each.analysis)) (project, each.analysis),
      ]);
      changed = _put(project, next) || changed;
    }

    final planned = {
      for (final row in rows)
        if (row.plannedHere) row.name,
    };
    for (final project in [..._open.keys.where((project) => !planned.contains(project))]) {
      put(project, const []);
    }
    for (final row in rows) {
      if (row.analyses case final analyses?) {
        bool later(OpenAnalysis each) => (_toldAt[(row.name, each.analysis)] ?? 0) > since;
        final held = {for (final each in of(row.name)) each.analysis: each};
        put(row.name, [
          for (final each in analyses)
            if (!later(each)) each else ?_withPlan(held[each.analysis], each.plan),
          for (final each in held.values)
            if (later(each) && !analyses.any((row) => row.analysis == each.analysis)) each,
        ]);
      }
    }
    if (changed) notifyListeners();
    return gone;
  }

  /// [told] with the [plan] of the list, which alone names it.
  static OpenAnalysis? _withPlan(OpenAnalysis? told, String? plan) => told == null
      ? null
      : OpenAnalysis(
          analysis: told.analysis,
          stories: told.stories,
          standing: told.standing,
          tasks: told.tasks,
          plan: plan,
        );

  bool _put(String project, List<OpenAnalysis> next) {
    if (jsonEncode(next) == jsonEncode(of(project))) return false;
    next.isEmpty ? _open.remove(project) : _open[project] = List.unmodifiable(next);
    return true;
  }
}

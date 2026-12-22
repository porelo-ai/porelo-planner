import 'package:porelo_contracts_planner/planner.dart' show AnalysisRelease;

import 'plan_release.dart' show PlanRelease, storyWorkWords;

/// The words after `Work on` for an analysis of [stories], each its id and title, in the order analyzed:
/// `analysis of story “<title>”` for one, `analysis of N stories` for several.
String analysisWorkWords(List<(String, String?)> stories) => stories.length == 1
    ? 'analysis of ${storyWorkWords(stories.single.$2 ?? '')}'
    : 'analysis of ${stories.length} stories';

/// The repositories [release] names, sorted by character code, each once.
List<String> analysisReleaseRepositories(AnalysisRelease release) =>
    {for (final each in release.releaseRepositories) each.repository}.toList()..sort();

/// The read-only line above a button that releases keys: [verb] is `Starting`, `Extending` or `Analyzing again`.
String analysisReleaseLine(String verb, AnalysisRelease release, int agents) {
  final names = analysisReleaseRepositories(release);
  final where = switch (names.length) {
    0 => '',
    1 => ' in ${names.single}',
    _ => ' in ${names.sublist(0, names.length - 1).join(', ')} and ${names.last}',
  };
  return '$verb releases keys for $agents agent${agents == 1 ? '' : 's'}$where until the analysis ends.';
}

/// The end of a release: [wanted] kept within [latest], the latest end the window takes; null while the window does
/// not know it, since then nothing can be released.
DateTime? analysisReleaseUntil(DateTime wanted, DateTime? latest) {
  if (latest == null) return null;
  return wanted.isAfter(latest) ? latest : wanted;
}

/// What the person releases for the analysis: the planner's values, passed on unread, with [until] and [work]; its
/// [PlanRelease.workProblem] says where the window would refuse the words.
PlanRelease analysisRelease(AnalysisRelease release, {required String work, required DateTime until}) => PlanRelease(
  work: work,
  repositories: [for (final each in release.releaseRepositories) each.repository],
  wholeProject: release.wholeProject,
  tasks: release.tasksWanted,
  until: until,
);

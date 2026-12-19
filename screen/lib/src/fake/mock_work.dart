import '../plans/run_models.dart';
import '../plans/work_models.dart';

/// The runs of [board], a board as this stand-in keeps it, with its runs' facts on its stories and issues: as the
/// planner tells them beside a board that holds none of them.
WorkRead mockWorkOf(Map<String, dynamic> board) {
  final stories = _records(board['stories']).toList();
  final issues = [for (final story in stories) ..._records(story['issues']), ..._records(board['issues'])];
  return WorkRead(
    revision: board['revision'] as String? ?? '',
    unavailable: board['workUnavailable'] as String?,
    stories: {
      for (final story in stories)
        if (story['work'] case final Map<String, dynamic> work) '${story['id']}': StoryRun.from(work),
    },
    issues: {
      for (final issue in issues)
        if (mockIssueWork(issue) case final work?) '${issue['id']}': IssueWork.from(work),
    },
    resavable: {
      for (final story in stories)
        if (story['resavable'] case final List<dynamic> saves) '${story['id']}': saves.cast<String>(),
    },
    plan: board['plan'] as String?,
    installation: MachineInstallation.from(board['installation']),
  );
}

/// The work record of [issue], an issue as this stand-in keeps it; null where no run ever worked it.
Map<String, dynamic>? mockIssueWork(Map<String, dynamic> issue) {
  const flags = ['atWork', 'needsYou', 'readingStopped', 'noRunHere'];
  const facts = ['rounds', 'roundsMost', 'attention', 'findings'];
  if (!flags.any((flag) => issue[flag] == true) && !facts.any((fact) => issue[fact] != null)) return null;
  return {
    'issue': issue['id'],
    for (final flag in flags) flag: issue[flag] == true,
    for (final fact in facts) fact: ?issue[fact],
  };
}

Iterable<Map<String, dynamic>> _records(Object? listed) =>
    listed is List ? listed.whereType<Map<String, dynamic>>() : const [];

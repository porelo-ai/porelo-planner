import 'package:porelo_contracts_planner/planner.dart' show Installation, IssueWork, PlanWork;

import '../plans/work_models.dart';
import 'roles.dart';
import 'whole_answers.dart';

/// The runs of [board], a board as this stand-in keeps it, with its runs' facts on its stories and issues: as the
/// planner tells them beside a board that holds none of them.
WorkRead mockWorkOf(Map<String, dynamic> board) {
  final stories = _records(board['stories']).toList();
  final issues = [for (final story in stories) ..._records(story['issues']), ..._records(board['issues'])];
  return WorkRead(
    revision: board['revision'] as String? ?? '',
    unavailable: board['workUnavailable'] as String?,
    stories: {
      // An issue of no story has its run under its own id.
      for (final record in [...stories, ..._records(board['issues'])])
        if (record['work'] case final Map<String, dynamic> work) '${record['id']}': PlanWork.fromJson(wholeRun(work)),
    },
    issues: {
      for (final issue in issues)
        if (mockIssueWork(issue) case final work?) '${issue['id']}': IssueWork.fromJson(wholeIssueWork(work)),
    },
    resavable: {
      for (final story in stories)
        if (story['resavable'] case final List<dynamic> saves) '${story['id']}': saves.cast<String>(),
    },
    plan: board['plan'] as String?,
    installation: switch (board['installation']) {
      final Map<String, dynamic> installation => Installation.fromJson(installation),
      _ => null,
    },
  );
}

/// The work record of [issue], an issue as this stand-in keeps it; null where no run ever worked it.
Map<String, dynamic>? mockIssueWork(Map<String, dynamic> issue) {
  const flags = ['atWork', 'needsYou', 'readingStopped', 'noRunHere'];
  const facts = ['rounds', 'roundsMost', 'attention', 'findings', 'answered', 'reported'];
  if (!flags.any((flag) => issue[flag] == true) && !facts.any((fact) => issue[fact] != null)) return null;
  return {
    'issue': issue['id'],
    for (final flag in flags) flag: issue[flag] == true,
    for (final fact in facts) fact: ?issue[fact],
  };
}

Iterable<Map<String, dynamic>> _records(Object? listed) =>
    listed is List ? listed.whereType<Map<String, dynamic>>() : const [];

/// [named] over [missing], the members the contract requires: a member [named] leaves out, or holds null where the
/// contract knows no null, is the one of [missing].
Map<String, dynamic> _whole(Map<String, dynamic> missing, Map<String, dynamic> named) => {
  ...missing,
  for (final MapEntry(:key, :value) in named.entries)
    if (value != null || missing[key] == null) key: value,
};

List<dynamic> _each(Object? listed, Map<String, dynamic> Function(Map<String, dynamic>) whole) => [
  for (final each in listed as List? ?? const []) each is Map<String, dynamic> ? whole(each) : each,
];

/// The run [named] as the planner tells one, with each task, issue and repository of it: this stand-in's board keeps
/// only the members a run is told apart by.
Map<String, dynamic> wholeRun(Map<String, dynamic> named) => {
  ..._whole({
    'run': '00000000-0000-4000-a000-0000000000ff',
    'coordinator': null,
    'since': '',
    'atWork': false,
    'comment': '',
    'readingRounds': 2,
    'issueReadingRounds': <Object>[],
    'starts': <Object>[],
  }, named),
  'tasks': _each(named['tasks'], wholeRunTask),
  'repositories': _each(named['repositories'], wholeRepository),
  'issues': _each(named['issues'], wholeRunIssue),
};

/// What the mock's records say of the protection of its task [number]: the second has a weaker one, of the third nothing
/// is known, and every other is whole.
Map<String, dynamic> mockProtection(int number) => switch (number) {
  2 => {
    'weaker': true,
    'runtime': 'microsandbox',
    'lacks': ['gate'],
  },
  3 => {'weaker': null},
  _ => {'weaker': false, 'runtime': 'standard', 'lacks': <Object>[]},
};

/// The task [named] of a run; its role stays the caller's to name.
Map<String, dynamic> wholeRunTask(Map<String, dynamic> named) {
  final task = _whole({
    'task': '',
    'containerId': '',
    'machine': null,
    'repository': '',
    'issues': <Object>[],
    'state': '',
    'done': '',
    'mode': '',
    'agent': '',
    'model': '',
    'effort': null,
    'readLanded': <Object>[],
    'since': '',
    'atWork': false,
    'ended': null,
    // A caller names `weaker` null for a task nothing is known of, which the answer then leaves out.
    if (!named.containsKey('weaker')) ...mockProtection(1),
  }, named);
  if (task['weaker'] == null) task.remove('weaker');
  if (task['ended'] case final Map<String, dynamic> ended) {
    task['ended'] = _whole({'at': '', 'finished': true, 'why': '', 'answer': '', 'unpushed': 0}, ended);
  }
  return task;
}

/// The repository [named] of a run or a proposal.
Map<String, dynamic> wholeRepository(Map<String, dynamic> named) => _whole({
  'issues': <Object>[],
  'main': {'name': 'main', 'role': mockRole('author'), 'agent': '', 'model': '', 'brief': ''},
}, named);

/// The step [named] of one issue in a run.
Map<String, dynamic> wholeRunIssue(Map<String, dynamic> named) => {
  ..._whole({
    'reason': 'NONE',
    'rounds': 0,
    'roundsMost': 2,
    'atWork': false,
    'needsYou': false,
    'readingStopped': false,
  }, named),
  'findings': _each(named['findings'], wholeFinding),
};

/// The work [named] of one issue.
Map<String, dynamic> wholeIssueWork(Map<String, dynamic> named) => {
  ..._whole({
    'atWork': false,
    'needsYou': false,
    'readingStopped': false,
    'noRunHere': false,
    'attention': 'NONE',
  }, named),
  if (named['findings'] is List) 'findings': _each(named['findings'], wholeFinding),
};

/// The finding [named].
Map<String, dynamic> wholeFinding(Map<String, dynamic> named) => _whole({'severity': '', 'text': ''}, named);

/// The answer [named] of a story's run and the held saves it can save again.
Map<String, dynamic> wholeRunReply(Map<String, dynamic> named) => {
  'resavable': named['resavable'] ?? <Object>[],
  'work': switch (named['work']) {
    final Map<String, dynamic> run => wholeRun(run),
    final other => other,
  },
};

/// The answer [named] of an action on a run: its work, the revision and the tasks it goes on with.
Map<String, dynamic> wholeActionReply(Map<String, dynamic> named) => {
  'revision': '',
  'tasks': <Object>[],
  ...named,
  'work': wholeRun(named['work'] as Map<String, dynamic>),
  if (named['issue'] case final Map<String, dynamic> issue) 'issue': wholeIssue(issue),
};

/// The answer [named] of one issue's work.
Map<String, dynamic> wholeIssueWorkReply(Map<String, dynamic> named) => {
  'revision': '',
  ...named,
  'work': wholeIssueWork(named['work'] as Map<String, dynamic>),
};

/// The proposal [named] of a start.
Map<String, dynamic> wholeProposal(Map<String, dynamic> named) => _whole({
  'manual': <Object>[],
  'held': <Object>[],
  'noModel': <Object>[],
  'releaseRepositories': <Object>[],
  'wholeProject': false,
}, named);

/// The frame [named] of the runs told, each story's run and each issue's work in it whole.
Map<String, dynamic> wholeWorkFrame(Map<String, dynamic> named) => {
  ...named,
  if (named['stories'] is List) 'stories': _each(named['stories'], (told) => {...told, ...wholeRunReply(told)}),
  if (named['issues'] is List) 'issues': _each(named['issues'], wholeIssueWork),
};

/// A stand-in's answers made whole: each part puts in the members the planner's contract requires and a mock board or a
/// test left out, saying nothing by them, and leaves every member that is named as it is.
library;

import 'package:porelo_contracts_planner/planner.dart' show Board, IssueWorker, StoryList, TrackerKind, Workflow;

import '../board/board_models.dart';
import '../board/tracker_source.dart';

/// [value] as [whole] makes each of its records; anything but a list stands as it is.
Object? _each(Object? value, Map<String, dynamic> Function(Map<String, dynamic>) whole) =>
    value is List ? [for (final each in value) each is Map<String, dynamic> ? whole(each) : each] : value;

/// [record] with each of its members in [parts] whose value is a list read by its own part.
Map<String, dynamic> _within(
  Map<String, dynamic> record,
  Map<String, Map<String, dynamic> Function(Map<String, dynamic>)> parts,
) => {
  ...record,
  for (final MapEntry(:key, :value) in parts.entries)
    if (record[key] is List) key: _each(record[key], value),
};

/// The names a mock tracker gives the item with [id]: the key it is sorted by, each number in it filled up with zeros
/// so that text sorts as the numbers do, and its whole id as its short name.
Map<String, dynamic> _names(Object? id) => {
  'sortKey': '$id'.replaceAllMapped(RegExp(r'\d+'), (number) => number.group(0)!.padLeft(10, '0')),
  'shortName': '$id',
};

/// A warning of a story or an issue with the members [named].
Map<String, dynamic> wholeItemWarning(Map<String, dynamic> named) => {
  'kind': '',
  'text': '',
  'holds': false,
  'holdsChange': false,
  'correction': null,
  ...named,
};

/// A wait of an issue with the members [named].
Map<String, dynamic> wholeWait(Map<String, dynamic> named) => {'reference': null, 'done': null, 'link': null, ...named};

/// An issue as the board's lists carry it, with the members [named].
Map<String, dynamic> wholeIssue(Map<String, dynamic> named) => _within(
  {
    'version': '',
    'id': '',
    ..._names(named['id'] ?? ''),
    'repository': '',
    'title': '',
    'state': '',
    'stateSince': null,
    'size': null,
    'labels': <String>[],
    'minutesLeft': null,
    'blockedBy': <String>[],
    'waitsOn': <Object>[],
    'parent': null,
    'link': null,
    'worker': IssueWorker.agent,
    'warnings': <Object>[],
    ...named,
  },
  {'waitsOn': wholeWait, 'warnings': wholeItemWarning},
);

/// The standalone issue with the members [named].
Map<String, dynamic> wholeIssueDetail(Map<String, dynamic> named) => {
  'text': '',
  'textFormat': '',
  'subIssues': <String>[],
  'attachments': <Object>[],
  ...wholeIssue(named),
};

/// A story as the board's lists carry it, with the members [named].
Map<String, dynamic> wholeStory(Map<String, dynamic> named) => _within(
  {
    'version': '',
    'id': '',
    ..._names(named['id'] ?? ''),
    'title': '',
    'state': '',
    'closedAt': null,
    'priority': '',
    'leastPriority': null,
    'size': null,
    'labels': <String>[],
    'link': null,
    'issues': <Object>[],
    'warnings': <Object>[],
    ...named,
  },
  {'issues': wholeIssue, 'warnings': wholeItemWarning},
);

/// The standalone story with the members [named].
Map<String, dynamic> wholeStoryDetail(Map<String, dynamic> named) => {
  'description': '',
  'descriptionFormat': '',
  'attachments': <Object>[],
  ...wholeStory(named),
};

/// A story's read with the members [named].
Map<String, dynamic> wholeStoryReply(Map<String, dynamic> named) => {
  'revision': '',
  ...named,
  if (named['story'] case final Map<String, dynamic> story) 'story': wholeStoryDetail(story),
};

/// An issue's read with the members [named].
Map<String, dynamic> wholeIssueReply(Map<String, dynamic> named) => {
  'revision': '',
  ...named,
  if (named['issue'] case final Map<String, dynamic> issue) 'issue': wholeIssueDetail(issue),
};

/// A read of a list of issues with the members [named].
Map<String, dynamic> wholeIssueList(Map<String, dynamic> named) =>
    _within({'revision': '', 'next': null, ...named}, {'issues': wholeIssue});

/// A state of the workflow with the members [named].
Map<String, dynamic> wholeState(Map<String, dynamic> named) => {'name': '', 'kind': '', 'measured': false, ...named};

/// A phase of the workflow with the members [named].
Map<String, dynamic> wholePhase(Map<String, dynamic> named) => {'name': '', 'states': <String>[], ...named};

/// A change of a save with the members [named].
Map<String, dynamic> wholeHeldChange(Map<String, dynamic> named) => {'target': '', 'field': '', ...named};

/// A save of the planner's queue with the members [named].
Map<String, dynamic> wholePendingSave(Map<String, dynamic> named) =>
    _within({'id': '', 'state': '', 'changes': <Object>[], ...named}, {'changes': wholeHeldChange});

/// An issue outside the project with the members [named].
Map<String, dynamic> wholeUnlisted(Map<String, dynamic> named) => {
  'version': '',
  'id': '',
  'repository': '',
  'title': '',
  'kind': 'issue',
  'link': '',
  ...named,
};

/// A warning of a repository with the members [named].
Map<String, dynamic> wholeRepositoryWarning(Map<String, dynamic> named) => {
  'repository': '',
  'kind': '',
  'missing': <String>[],
  'defaults': <String>[],
  'differing': <String>[],
  'correction': null,
  ...named,
};

/// A breach of the stories' rules with the members [named].
Map<String, dynamic> wholeRuleBreach(Map<String, dynamic> named) => {'item': '', 'rule': '', 'words': '', ...named};

/// The workflow with the members [named]; without a time in them it says nothing of when the board was confirmed.
Map<String, dynamic> wholeWorkflow(Map<String, dynamic> named) => _within(
  {
    'revision': '',
    'confirmedAt': '',
    'tracker': {'kind': TrackerKind.adapter, 'adapter': 'mock', 'displayName': 'Mock tracker'},
    'states': <Object>[],
    'phases': <Object>[],
    'faults': <String>[],
    'reasons': false,
    ...named,
  },
  {'states': wholeState, 'phases': wholePhase},
);

/// A whole board with the members [named], as [wholeWorkflow] makes its workflow.
Map<String, dynamic> wholeBoard(Map<String, dynamic> named) => _within(
  {
    'priorities': planningPriorities,
    'attachments': null,
    'repositories': <String>[],
    'repositoryWarnings': <Object>[],
    'stories': <Object>[],
    'pendingSaves': <Object>[],
    'noStory': <Object>[],
    ...wholeWorkflow(named),
  },
  {
    'repositoryWarnings': wholeRepositoryWarning,
    'stories': wholeStory,
    'rules': wholeRuleBreach,
    'unlisted': wholeUnlisted,
    'pendingSaves': wholePendingSave,
    'noStory': wholeIssue,
  },
);

/// A plan's answer whose placements name their issue where a mock left it out: the one its group names last, for a step
/// the one it is a step of.
Map<String, dynamic> wholePlacements(Map<String, dynamic> plan) => _within(plan, {
  'placements': (placed) => {
    'issue': ((placed['parent'] ?? placed['group']) as String).split(':').last.split('@').first,
    ...placed,
  },
});

/// The board a source answers with the members [named]: a whole board where it names states and stories, the workflow
/// alone where it names no stories, and a list of stories where it names no states.
BoardSnapshot boardRead(Map<String, dynamic> named) {
  if (named['stories'] == null) return BoardSnapshot.workflow(Workflow.fromJson(wholeWorkflow(named)));
  if (named['states'] == null) {
    return BoardSnapshot.list(
      StoryList.fromJson(_within({'revision': '', 'next': null, ...named}, {'stories': wholeStory})),
    );
  }
  return BoardSnapshot.of(Board.fromJson(wholeBoard(named)));
}

/// Porelo's own workflow, as the planner serves it: the states of porelo-project's `stories/workflow.yml`, each with
/// the kind the planner gives it, and the work rules a tracked project runs, which porelo-project keeps no file of.
/// Analysis ends in Analyzed, estimation in Estimated, and building, reading and rework all in Review.
library;

/// The states in workflow order; a state the workflow marks working is WORKING, the one it marks review REVIEW,
/// a closed one CLOSED, every other WAITING.
const poreloStates = [
  {'name': 'New', 'kind': 'WAITING'},
  {'name': 'Accepted', 'kind': 'WAITING', 'box': 'Accept'},
  {'name': 'In analysis', 'kind': 'WORKING'},
  {'name': 'Analyzed', 'kind': 'WAITING'},
  {'name': 'Under estimation', 'kind': 'WORKING'},
  {'name': 'Estimated', 'kind': 'WAITING'},
  {'name': 'Backlog', 'kind': 'WAITING', 'box': 'Straight to Backlog'},
  {'name': 'Implementing', 'kind': 'WORKING'},
  {'name': 'Reading', 'kind': 'WORKING'},
  {'name': 'Reworking', 'kind': 'WORKING'},
  {'name': 'Review', 'kind': 'REVIEW'},
  {'name': 'Finishing', 'kind': 'WAITING'},
  {'name': 'Finished', 'kind': 'CLOSED', 'box': 'Prepare finished'},
  {'name': 'Rejected', 'kind': 'CLOSED', 'box': 'Prepare rejection'},
];

Map<String, dynamic> _rule(
  String state,
  List<String> from,
  String done, {
  String? then,
  String? blocked,
  String? result,
}) => {
  'state': state,
  'from': from,
  'done': done,
  'then': ?then,
  'blocked': ?blocked,
  'per': 'REPOSITORY',
  'modes': ['UNATTENDED'],
  'order': '',
  'result': ?result,
};

/// The work rules, as the planner serves them.
final poreloWork = [
  _rule('In analysis', ['New', 'Accepted'], 'Analyzed', result: 'ANALYSIS'),
  _rule('Under estimation', ['Analyzed'], 'Estimated', result: 'ESTIMATE'),
  _rule('Implementing', ['Backlog'], 'Review', then: 'Reading'),
  _rule('Reading', ['Implementing', 'Reworking', 'Review'], 'Review', blocked: 'Reworking'),
  _rule('Reworking', ['Reading', 'Review'], 'Review', then: 'Reading'),
];

/// A board of [stories] under Porelo's own workflow.
Map<String, dynamic> poreloBoard(List<Map<String, dynamic>> stories) => {
  'revision': 'r1',
  'states': poreloStates,
  'phases': [
    {'name': 'All', 'states': poreloStates.map((state) => state['name']).toList()},
  ],
  'work': poreloWork,
  'faults': <Object>[],
  'stories': stories,
};

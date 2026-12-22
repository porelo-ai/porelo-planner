/// Start orders and the roles of their tasks, as a planner serves them to the tests of its starts.
library;

import 'package:porelo_contracts_planner/planner.dart' show PlanningStartTask;
import 'package:porelo_planning/planning_fake.dart' show MockPlanningSource;
import 'package:porelo_planning/src/plans.dart';

import 'read_work.dart';

/// A role as a project's work rules define it: its [name], how its task ends and the parts of a start.
Map<String, dynamic> plannedRole(
  String name,
  String endKind,
  String workspace,
  List<String> rights, {
  bool readLanded = false,
  bool projectServices = true,
}) => <String, dynamic>{
  'name': name,
  'endKind': endKind,
  'workspace': workspace,
  'readLanded': readLanded,
  'projectServices': projectServices,
  'rights': rights,
};

/// A role that builds on its own work and pushes it.
final authorRole = plannedRole('author', 'PUSHES_WORK', 'own', ['push', 'reply']);

/// A second role that builds, named as a project might name a helper.
final builderRole = plannedRole('builder', 'PUSHES_WORK', 'own', ['push', 'reply']);

/// A role of a planned stage: one repository read only, a result file handed back.
final stageRole = plannedRole('analyst', 'HANDS_BACK_RESULT', 'readOnly', ['report']);

/// A role that reads another task's work at its place and gives points there.
final reviewerRole = plannedRole('reviewer', 'GIVES_POINTS', 'foreign', [
  'reply',
  'openThreads',
], projectServices: false);

/// A role that reads the landed work of other tasks and reports what it found.
final readerRole = plannedRole('reader', 'REPORTS_FINDINGS', 'own', ['report'], readLanded: true);

/// A work order of [role], its parts written out as Start is handed them, with [members] beside or over them.
Map<String, dynamic> workOrder(Map<String, dynamic> role, Map<String, dynamic> members) => <String, dynamic>{
  'kind': 'work',
  'role': role,
  'rights': role['rights'],
  'readLanded': <String>[],
  'projectServices': role['projectServices'],
  'screenGiven': true,
  // As the planner does: a task at another task's work is started under a name of its own.
  if (role['workspace'] == 'foreign') 'ownTask': true,
  // As the planner does: a task at another task's work names that work's place, here one a test may replace.
  if (role['workspace'] == 'foreign')
    'place': <String, dynamic>{
      'gatePush': <String, dynamic>{'name': 'the-work'},
    },
  if (role['workspace'] == 'readOnly' || role['workspace'] == 'allRepositories') 'readOnly': true,
  if (role['workspace'] == 'allRepositories') 'allRepositories': true,
  if (role['workspace'] == 'none') 'noGate': true,
  ...members,
};

/// A discussion's order: no role, every repository read only, its idea reported back, with [members] beside them.
Map<String, dynamic> discussionOrderOf(Map<String, dynamic> members) => <String, dynamic>{
  'kind': 'discussion',
  'rights': <String>['report'],
  'readLanded': <String>[],
  'projectServices': true,
  'screenGiven': true,
  'readOnly': true,
  'allRepositories': true,
  ...members,
};

/// A planner's order to discuss an idea: no repository, no issue, the person driving it, a result file to hand back.
PlanningStartTask discussionOrder({String offer = '00000000-0000-4000-8000-00000000d15c'}) => readTask(
  discussionOrderOf({
    'offer': offer,
    'issues': <String>[],
    'agent': 'codex',
    'model': 'mock-model',
    'mode': 'AGENT',
    'prompt': 'Discuss this idea with the person, change nothing, and once they agree report it as an idea.',
  }),
);

/// The tasks a planner orders for ST291's analysis, each with an offer and a prompt of its own.
Future<List<PlanningStartTask>> plannedOrders() async {
  final source = MockPlanningSource('planner');
  final proposal = await source.proposeStoryWork('demo', 'ST291', 'In analysis');
  final board = await source.watchStories('demo').first;
  final request = chosenRequest(
    project: 'demo',
    story: 'ST291',
    to: 'In analysis',
    mode: proposal.modes.first,
    seen: board.versionsOf({'ST291'}),
    subAgents: [
      for (final repo in proposal.repositories)
        for (final sub in repo.subAgents) StoryWorkChoice(repository: repo.repository, name: sub.id, choice: 'DROP'),
    ],
    repositories: [
      for (final repo in proposal.repositories)
        StoryWorkMainAgent(repository: repo.repository, agent: repo.agent, model: repo.model),
    ],
    proposedRepositories: proposal.repositories,
    comment: 'Only the main agents work on it.',
    readingRounds: proposal.readingRounds,
  );
  final served = await source.startStoryWork(request);
  return readOrder(
    {
      'revision': served.revision,
      'tasks': [
        for (final (index, task) in served.tasks.indexed)
          workOrder(task.role!.toJson(), {
            'offer': '00000000-0000-4000-8000-${'$index'.padLeft(12, '0')}',
            'repository': task.repository,
            'issues': task.issues,
            'agent': task.agent,
            'model': task.model,
            'mode': task.mode,
            'prompt': '  Work on ${task.repository}.\n',
          }),
      ],
    },
    request: request,
    proposal: proposal,
  ).tasks;
}

/// A planner's answer to a report, ordering [followUps].
Map<String, dynamic> answerOf(List<Map<String, dynamic>> followUps) => {
  'revision': 'r1',
  'tasks': followUps,
  'work': {
    'atWork': true,
    'coordinator': null,
    'since': 'then',
    'comment': '',
    'readingRounds': 2,
    'tasks': [
      {
        'task': 'main',
        'containerId': 'porelo-demo-main',
        'machine': 'laptop',
        'ended': null,
        'atWork': true,
        'repository': 'porelo',
        'issues': ['B540'],
        'state': 'Implementing',
        'done': '',
        'mode': 'UNATTENDED',
        'agent': 'codex',
        'model': 'a-model',
        'role': authorRole,
        'readLanded': <String>[],
        'since': 'then',
      },
    ],
    'repositories': [
      for (final repository in ['porelo', 'builder-one', 'builder-two'])
        {
          'repository': repository,
          'issues': ['B540'],
        },
    ],
    'issues': <Object>[],
    'issueReadingRounds': <Object>[],
  },
};

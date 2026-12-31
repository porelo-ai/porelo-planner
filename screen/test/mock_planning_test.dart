import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        IssueAdded,
        IssueWorker,
        Move,
        Moves,
        PlanningStartTask,
        StartedTaskState,
        StoryWorkOrder,
        StoryWorkReply,
        TaskEventKind,
        TaskEventReply,
        Tracker,
        TrackerKind;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/fake_planning.dart';
import 'support/read_work.dart';
import 'support/served_story_work.dart';

/// A stand-in that notes the tasks a stop ends.
class _EndsTasks extends MockPlanningSource {
  final endedTasks = <String>[];

  @override
  void endTask(String project, String story, String task, String container) =>
      endedTasks.add('$project $story $task $container');
}

void main() {
  // Harm: appending an issue refuses a story's existing tracker sub-issues instead of preserving them.
  test('a mock story keeps an existing parented issue when another issue is appended', () async {
    final source = MockPlanningSource();
    addTearDown(source.end);
    final data = smallBoard();
    ((data['stories'] as List).first['issues'] as List).first['parent'] = 'S1';
    source.boards['demo'] = {
      ...data,
      'issues': [
        {'id': 'B900', 'state': 'Backlog'},
      ],
    };
    await source.setStoryIssues('demo', 'S1', ['I1', 'B900'], seenOn(source.board('demo')));
    final story = mockPlanningStory(source.board('demo'), 'S1')!;
    expect((story['issues'] as List).map((dynamic issue) => (issue as Map)['id']), ['I1', 'B900']);
  });

  // Harm: the window's tests run against a board the planner never answers: an issue above its story joins the
  // story and the mock leaves the story below it, with no least priority told.
  test('a mock story is raised and its least priority named when an issue above it joins', () async {
    final source = MockPlanningSource();
    addTearDown(source.end);
    final data = smallBoard();
    (data['stories'] as List)[1]['priority'] = 'Low';
    (data['stories'] as List)[1]['state'] = 'Backlog';
    ((data['stories'] as List)[1]['issues'] as List).first['state'] = 'Backlog';
    source.boards['demo'] = {
      ...data,
      'issues': [
        {'id': 'B900', 'state': 'Backlog', 'priority': 'High'},
      ],
    };

    await source.setStoryIssues('demo', 'S2', ['I2', 'B900'], seenOn(source.board('demo')));

    final story = mockPlanningStory(source.board('demo'), 'S2')!;
    expect(story['priority'], 'High', reason: 'raised to the issue that joined');
    expect(story['leastPriority'], 'High', reason: 'the least it may be set to now');
  });

  // Harm: finished work asks its story for nothing, as the planner reads it.
  test('a mock story is not raised by a closed issue', () async {
    final source = MockPlanningSource();
    addTearDown(source.end);
    final data = smallBoard();
    (data['stories'] as List)[1]['priority'] = 'Low';
    source.boards['demo'] = {
      ...data,
      'issues': [
        {'id': 'B901', 'state': 'Finished', 'priority': 'Highest'},
      ],
    };

    await source.setStoryIssues('demo', 'S2', ['I2', 'B901'], seenOn(source.board('demo')));

    final story = mockPlanningStory(source.board('demo'), 'S2')!;
    expect(story['priority'], 'Low');
    expect(story['leastPriority'], isNull);
  });

  // Harm: an unchanged list advances the revision and emits a misleading change event.
  test('setting the same mock story list keeps the revision and emits no event', () async {
    final source = MockPlanningSource();
    source.boards['demo'] = smallBoard();
    final seen = <BoardSnapshot>[];
    final watch = source.watchStories('demo').listen(seen.add);
    addTearDown(() async {
      await watch.cancel();
      await source.end();
    });
    await pumpEventQueue();
    expect(await source.setStoryIssues('demo', 'S1', ['I1'], seenOn(source.board('demo'))), 'r1');
    await pumpEventQueue();
    expect(source.board('demo')['revision'], 'r1');
    expect(seen.map((reply) => reply.revision), ['r1']);
  });

  // Harm: a mock refusal omits the field the window needs to explain a refused edit, or the mock refuses a change the
  // planner makes.
  test('a mock story list refusal names the issues field, and an issue at work leaves its story', () async {
    final source = MockPlanningSource();
    addTearDown(source.end);
    final data = smallBoard();
    source.boards['demo'] = {
      ...data,
      'issues': [
        {'id': 'B900', 'parent': 'B899', 'state': 'Backlog'},
      ],
    };
    await expectLater(
      source.setStoryIssues('demo', 'S1', ['I1', 'B900'], seenOn(source.board('demo'))),
      throwsA(
        isA<PlanningRefusal>()
            .having((error) => error.name, 'name', 'EditNotAllowed')
            .having((error) => error.parameters['field'], 'field', 'issues'),
      ),
    );
    ((data['stories'] as List).first['issues'] as List).first['atWork'] = true;
    await source.setStoryIssues('demo', 'S1', [], seenOn(source.board('demo')));
    expect(((source.board('demo')['stories'] as List).first as Map)['issues'], isEmpty);
  });

  // Harm: the standalone mock issue opens without its criteria or leaks detail-only fields into list replies.
  test('the mock standalone issue has full details and its list answer contains only board fields', () async {
    final source = MockPlanningSource();
    addTearDown(source.end);
    final detail = await source.getIssue('demo', 'B900');
    expect(detail.issue.whatMustBeTrue, 'The work meets the issue description.');
    expect(detail.issue.subIssues, isEmpty);
    final listed = (await source.watchStories('demo').first).noStory.single;
    expect(listed.id, 'B900');
    final raw = mockPlanningNoStoryIssues(source.board('demo')).single;
    expect(raw.keys.where((key) => ['text', 'textFormat', 'whatMustBeTrue', 'subIssues'].contains(key)), isEmpty);
  });

  // Harm: creating an issue reuses a standalone issue's reference or loses the new issue from the board.
  test('a mock new issue is numbered after standalone issues and is listed with its saved fields', () async {
    final source = MockPlanningSource();
    addTearDown(source.end);
    final added = await source.createIssue(
      'demo',
      'porelo',
      'New idea',
      'It works.',
      'M',
      const {},
      worker: IssueWorker.manual,
    );
    expect(added.id, 'B901');
    final issues = (await source.watchStories('demo').first).noStory;
    expect(issues.map((issue) => issue.id), containsAll(['B900', 'B901']));
    final created = issues.singleWhere((issue) => issue.id == added.id);
    expect(created.title, 'New idea');
    expect(created.state, 'New');
    expect(created.size, 'M');
    expect(created.worker, IssueWorker.manual);
    expect((await source.getIssue('demo', added.id)).issue.whatMustBeTrue, 'It works.');
  });

  // Harm: an order whose starts Porelo holds reports running work or changes the board before a task starts.
  test('a mock order whose starts are held starts nothing and changes no planning state or revision', () async {
    final source = MockPlanningSource()..work.holdStarts = true;
    addTearDown(source.end);
    final before = jsonEncode(source.board('demo'));
    final starts = <String>[];
    source.onStarted = (project, work) => starts.add(project);
    final proposal = await source.proposeStoryWork('demo', 'ST291', 'Implementing');
    final order = await source.startStoryWork(
      chosenRequest(
        project: 'demo',
        story: 'ST291',
        to: 'Implementing',
        mode: 'AGENT',
        seen: seenOn(source.board('demo')),
        proposedRepositories: proposal.repositories,
      ),
    );
    expect(order.tasks, isNotEmpty);
    expect(order.tasks.map((task) => task.role?.pushesWork), everyElement(isTrue), reason: 'every task builds');
    expect(order.tasks.every((task) => task.prompt.isNotEmpty), isTrue);
    expect(order.revision, proposal.revision);
    expect(jsonEncode(source.board('demo')), before);
    expect(starts, isEmpty);
  });
  // Harm: the stand-in names a refusal differently from the daemon, so the screen's words differ in tests alone.
  test('a stand-in refusal is worded as the daemon words it', () {
    final refusal = mockRefusal('org.fuin.porelo.Tasks1.ItemChanged', {
      'changed': ['S1'],
    });

    expect(refusal.name, 'ItemChanged');
    expect(refusal.parameters, {
      'changed': ['S1'],
    });
    expect(refusal.toString(), 'org.fuin.porelo.Tasks1.ItemChanged {changed: [S1]}');
    expect(refusal.notOffered, isFalse);
    expect(mockRefusal('org.varlink.service.MethodNotFound').notOffered, isTrue);
  });

  // Harm: the stand-in's board drifts from what the screen is shown, and every test reads a board nobody sees.
  test('the board shows the stored board and every replacement of it', () async {
    final source = MockPlanningSource();
    final seen = <BoardSnapshot>[];
    final watch = source.watchStories('demo').listen(seen.add);
    addTearDown(watch.cancel);
    await pumpEventQueue();
    expect(source.watchers, 1);
    expect(seen.single.revision, source.boards['demo']!['revision']);

    source.push('demo', mockPlanningBoard()..['revision'] = 'changed');
    source.push('other', mockPlanningBoard()..['revision'] = 'elsewhere');
    await pumpEventQueue();

    expect(seen.map((board) => board.revision), [isNot('changed'), 'changed']);
  });

  // Harm: the window's planning tests never see a held save because the stand-in cannot list them.
  test('a held save is read separately from the mock board', () async {
    const save = '11111111-1111-4111-8111-111111111111';
    final source = MockPlanningSource();
    addTearDown(source.end);
    final seen = <BoardSnapshot>[];
    final watch = source.watchStories('demo').listen(seen.add);
    addTearDown(watch.cancel);
    await pumpEventQueue();

    source.push(
      'demo',
      mockPlanningBoard()
        ..['revision'] = 'held'
        ..['heldSaves'] = [
          {
            'id': save,
            'saves': [save],
            'settledByMaker': false,
            'earlier': false,
            'resendable': true,
            'reason': 'S1 was changed elsewhere since it was read.',
            'changes': [
              {'target': 'S1', 'field': 'state', 'now': 'Ready', 'nowAt': '2026-05-06T07:08:09Z', 'saved': 'Building'},
            ],
            'tries': [
              {
                'at': '2026-05-06T07:10:00Z',
                'result': 'REFUSED',
                'reason': 'S1 was changed elsewhere since it was read.',
              },
            ],
            'commands': [
              {
                'id': '$save/0',
                'kind': 'WRITE',
                'target': 'S1',
                'state': 'REFUSED',
                'reason': 'Changed',
                'subject': 'S1',
              },
            ],
          },
        ],
    );
    await pumpEventQueue();

    expect(seen.last.revision, 'held', reason: 'the stream keeps following the board');
    expect((await source.listHeldSaves('demo')).map((held) => held.id), [save], reason: 'the separate read holds it');
  });

  // Harm: the window's tests open a Reworking dialog that cannot rework, over rules the planner never serves.
  test('every work rule the stand-in serves names an agent and its model, as the planner\'s do', () async {
    final source = MockPlanningSource();
    addTearDown(source.end);

    final watching = source.watchStories('demo').listen((_) {});
    addTearDown(watching.cancel);
    await pumpEventQueue();
    final rules = source.watchRules('demo').value!.rules!.rules;

    expect(rules.map((rule) => rule.state), [
      'In analysis',
      'Under estimation',
      'Implementing',
      'Reading',
      'Reworking',
      'Finishing',
    ], reason: 'the working states the stand-in has rules for');
    expect(
      rules.where((rule) => rule.models.isEmpty).map((rule) => rule.state),
      isEmpty,
      reason: 'a planner\'s rule names the agents that may work under it',
    );
  });

  // Harm: the window's tests drive a start into an analysis through the steps of tasks, which no planner proposes.
  test('the stand-in proposes an analysis toward a state whose rule makes one, and tasks toward the others', () async {
    final source = MockPlanningSource();
    addTearDown(source.end);
    for (final (to, analyzes) in [('In analysis', true), ('Under estimation', true), ('Implementing', false)]) {
      final proposal = await source.proposeStoryWork('demo', 'ST291', to);
      proposal.check();
      expect(proposal.analysis != null, analyzes, reason: to);
      expect(proposal.repositories.isEmpty, analyzes, reason: to);
    }
  });

  // Harm: a rule changed on the stand-in never reaches the screen, so the window's tests pass over the old rules.
  test('a rule changed in a board the stand-in pushes reaches the screen\'s board', () async {
    final source = MockPlanningSource();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(() async {
      board.dispose();
      await source.end();
    });
    await pumpEventQueue();
    final changed = mockPlanningBoard()..['revision'] = 'changed';
    final reworking = (changed['work'] as List).cast<Map<String, dynamic>>().firstWhere(
      (rule) => rule['state'] == 'Reworking',
    );
    reworking['models'] = {'codex': 'changed-model'};

    source.push('demo', changed);
    await pumpEventQueue();

    expect(board.snapshot?.revision, 'changed', reason: 'the pushed board is shown');
    expect(board.runs.rules?.of('Reworking')?.models, {
      'codex': 'changed-model',
    }, reason: 'the pushed board brings its own rules, as a planner\'s does');
  });

  // Harm: a save goes through although its story is refused, and a scenario of a refusal proves nothing.
  test('a refused story stops the whole save and leaves the board as it was', () async {
    final source = MockPlanningSource()
      ..refusedStory = 'ST291'
      ..refusalDetail = 'not now';
    final before = source.board('demo')['revision'] as String;
    const moves = [Move(story: 'ST291', to: 'Rejected')];
    final preview = await source.previewMoves('demo', moves);

    await expectLater(
      source.saveMoves('demo', moves, preview.targets.versions, digest: preview.digest),
      throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'WorkNotAllowed')),
    );
    expect(source.moveCalls.single['seen'], preview.targets.versions);
    expect(source.board('demo')['revision'], before);
  });

  // Harm: a scenario sees a run stopped for a move the planner would refuse, or tasks stopped it never showed.
  test('the mock answers the runs over a move, and stops one only as shown and for a move it takes', () async {
    final source = _EndsTasks();
    final board = source.board('demo');
    final story = (board['stories'] as List).cast<Map<String, dynamic>>().firstWhere((each) => each['id'] == 'ST291');
    story['work'] = {
      ...servedWork(),
      'tasks': [servedRunTask(task: 'build'), servedRunTask(task: 'done', active: false)],
    };
    const moves = [Move(story: 'ST291', to: 'Rejected')];
    final preview = await source.previewMoves('demo', moves);
    final batch = Moves(moves: moves, seen: preview.targets.versions, digest: preview.digest, confirm: true);

    final over = (await source.movesOverWork('demo', moves)).single;
    expect((over.story, over.to, over.run), ('ST291', 'Rejected', servedWork()['run']));
    expect(over.tasks, ['build'], reason: 'only what works now');
    final issue = (story['issues'] as List).first['id'] as String;
    expect((await source.movesOverWork('demo', [Move(issue: issue, to: 'Rejected')])).single.to, '');

    Future<StoryWorkReply> stop(List<String> tasks, [Moves? move]) =>
        source.stopStoryWork('demo', 'ST291', run: over.run, tasks: tasks, offers: const [], move: move ?? batch);
    Matcher refused(String name) => throwsA(isA<PlanningRefusal>().having((error) => error.name, 'name', name));
    await expectLater(stop(['other']), refused('RunChanged'));
    await expectLater(
      stop(['build'], Moves(moves: moves, seen: preview.targets.versions, digest: 'f' * 64)),
      refused('PreviewChanged'),
    );
    source.refusedStory = 'ST291';
    await expectLater(stop(['build']), refused('WorkNotAllowed'));
    source.refusedStory = null;
    expect(source.endedTasks, isEmpty, reason: 'a refused stop ends no task');
    expect(await source.movesOverWork('demo', moves), hasLength(1));

    await stop(['build']);
    expect(source.endedTasks, ['demo ST291 build container-build']);
    expect(await source.movesOverWork('demo', moves), isEmpty);
    await source.saveMoves('demo', moves, batch.seen, digest: batch.digest!, confirm: true);
    expect(mockPlanningStory(source.board('demo'), 'ST291')!['state'], 'Rejected', reason: 'the same batch is saved');
  });

  // Harm: the window's tests move an open story between open states against a mock that lets it, where the planner
  // refuses it, or reject a story whose open issues stay open.
  test('an open story moved to an open state is refused, and rejected it closes its open issues', () async {
    final source = MockPlanningSource();
    final before = source.board('demo')['revision'] as String;

    await expectLater(
      source.previewMoves('demo', const [Move(story: 'ST295', to: 'Review')]),
      throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'MoveNotAllowed')),
    );
    expect(source.board('demo')['revision'], before, reason: 'the refused move wrote nothing');

    const moves = [Move(story: 'ST295', to: 'Rejected')];
    final preview = await source.previewMoves('demo', moves);
    await source.saveMoves('demo', moves, preview.targets.versions, digest: preview.digest);
    final story = mockPlanningStory(source.board('demo'), 'ST295')!;
    expect(story['state'], 'Rejected', reason: 'the story is closed');
    expect([for (final issue in story['issues'] as List) issue['state']], everyElement('Rejected'));
  });

  // Harm: a provider without planning answers anyway, and the screen never shows that it has none.
  test('a provider without planning says so on every read', () async {
    final source = MockPlanningSource()..unsupported = true;

    await expectLater(source.watchStories('demo').first, throwsA(isA<PlanningUnsupported>()));
    expect(planningUnsupported(const PlanningUnsupported('this backend has no planning')), isTrue);
  });

  // Harm: the mock's planner answers an order it did not start, so the window's tests see a start no run shows.
  test('an order the mock takes starts its tasks itself and tells who listens each one', () async {
    final source = MockPlanningSource();
    final board = source.board('demo');
    final told = <(String, Map<String, dynamic>)>[];
    source.onStarted = (project, work) => told.add((project, work));
    final story = (board['stories'] as List).cast<Map<String, dynamic>>().firstWhere(
      (story) => (story['issues'] as List? ?? const []).isNotEmpty && story['work'] == null,
    );
    final working = (board['states'] as List).cast<Map<String, dynamic>>().firstWhere(
      (state) => state['name'] == 'Implementing',
    );

    final order = await source.startStoryWork(
      chosenRequest(
        project: 'demo',
        story: story['id'] as String,
        to: working['name'] as String,
        mode: 'AGENT',
        seen: seenOn(board),
      ),
    );

    expect(order.starts, hasLength(order.tasks.length));
    expect(told, hasLength(order.tasks.length));
    expect(told.last.$1, 'demo');
    expect(told.last.$2['atWork'], isTrue);
    final containers = [
      for (final task in (told.last.$2['tasks'] as List).cast<Map<String, dynamic>>()) task['containerId'],
    ];
    expect([for (final start in order.starts) start.container], containers);
    expect(order.starts.every((start) => start.state == StartedTaskState.started), isTrue);
    expect(source.work.calls.where((call) => call.$1 == 'StartStoryWork'), hasLength(1));
  });

  /// A demo story with issues in more than one repository and no run, its order of work taken, and a way to refuse an
  /// offer by name.
  Future<
    ({
      MockPlanningSource source,
      Map<String, dynamic> story,
      PlanningStartTask offer,
      Future<TaskEventReply> Function(String offer, String name) refuse,
      Future<PlanningStartTask> Function() orderAgain,
    })
  >
  ordered() async {
    final source = MockPlanningSource()..work.holdStarts = true;
    final board = source.board('demo');
    final story = (board['stories'] as List).cast<Map<String, dynamic>>().firstWhere(
      (story) =>
          story['work'] == null &&
          (story['issues'] as List? ?? const [])
                  .cast<Map<dynamic, dynamic>>()
                  .map((i) => i['repository'])
                  .toSet()
                  .length >
              1,
    );
    final working = (board['states'] as List).cast<Map<String, dynamic>>().firstWhere(
      (state) => state['name'] == 'Implementing',
    );
    Future<StoryWorkOrder> order(Map<String, dynamic> board) => source.startStoryWork(
      chosenRequest(
        project: 'demo',
        story: story['id'] as String,
        to: working['name'] as String,
        mode: 'AGENT',
        seen: seenOn(board),
      ),
    );
    final first = await order(board);
    return (
      source: source,
      story: story,
      offer: first.tasks.first,
      orderAgain: () async => (await order(source.board('demo'))).tasks.first,
      refuse: (String offer, String name) => source.taskEvent(
        'demo',
        'task',
        TaskEventKind.refused,
        offer: offer,
        container: '',
        machine: 'Machine',
        refusal: taskRefusal(name: name, parameters: const {}, detail: 'Porelo refused.'),
      ),
    );
  }

  /// An issue of a run as the planner answers it, with the reason given.
  Map<String, dynamic> runIssue(String issue, String reason, bool needsYou) => {
    'issue': issue,
    'rounds': 0,
    'roundsMost': 2,
    'atWork': false,
    'needsYou': needsYou,
    'readingStopped': false,
    'findings': <Map<String, dynamic>>[],
    'reason': reason,
  };

  /// The issue's reason and whether it asks the person, as the answer gives them.
  (String, bool?) reasonIn(TaskEventReply answer, String issue) {
    final item = answer.work.issues.singleWhere((each) => each.issue == issue);
    return (item.reason, item.needsYou);
  }

  // Harm: the stand-in shows a rework refused at its kept place as a plain refusal, or any other refusal as a changed
  // place, otherwise than the planner, so the window rehearses a reason the planner never gives.
  test('a rework at its kept place refused for its push says its place changed, any other a plain refusal', () async {
    const place = {
      'gatePush': {'name': 'task'},
    };
    for (final (name, kept, reason) in [
      ('NotTheTasksPush', null, 'PLACE_CHANGED'),
      ('StartRuleBroken', null, 'START_REFUSED'),
      ('UnknownForge', null, 'START_REFUSED'),
      (
        'NotTheTasksPush',
        {
          'gatePush': {'name': 'other'},
        },
        'START_REFUSED',
      ),
    ]) {
      final (:source, :story, :offer, :refuse, orderAgain: _) = await ordered();
      final issue = offer.issues.first;
      final rework = source.work.offerRework('demo', story['id'] as String, [issue], place, kept: kept);

      expect(reasonIn(await refuse(rework, name), issue), (reason, true), reason: '$name, kept at ${kept ?? place}');
    }
    final (:source, :story, :offer, :refuse, orderAgain: _) = await ordered();
    expect(reasonIn(await refuse(offer.offer, 'NotTheTasksPush'), offer.issues.first), (
      'START_REFUSED',
      true,
    ), reason: 'the same name on an offer at no kept place');
  });

  // Harm: the stand-in serves an author's rework as a new task, so the window's tests never see an order for the
  // task it runs again.
  test('a rework order names the task it runs again, at the gate push and at its own pull request', () async {
    final (:source, :story, :offer, refuse: _, orderAgain: _) = await ordered();
    final issue = offer.issues.first;
    final atPush = source.work.offerRework(
      'demo',
      story['id'] as String,
      [issue],
      {
        'gatePush': {'name': 'demo-author-task'},
      },
    );
    final atPull = source.work.offerRework('demo', story['id'] as String, [issue], {'ownPullRequest': true});
    final pushed = readTask(source.work.reworkOrder(atPush, offer.repository!));
    final pulled = readTask(source.work.reworkOrder(atPull, offer.repository!, task: 'demo-author-task'));

    expect([pushed.task, pulled.task], ['demo-author-task', 'demo-author-task']);
  });

  // Harm: the stand-in serves a reading at another task's work or a held-back build under a task's own name, so the
  // window's tests never see an order for a task name of its own.
  test('a reading at another task\'s work and a held-back build are asked under a name of the window\'s own', () async {
    final (:source, :story, :offer, refuse: _, orderAgain: _) = await ordered();
    final issue = offer.issues.first;
    final reading = readTask(
      source.work.offerReading(
        'demo',
        story['id'] as String,
        [issue],
        offer.repository!,
        {'pullRequest': 'https://github.com/acme/shop/pull/12'},
        role: 'screener',
      ),
    );
    final held = readTask(source.work.offerHeldBack('demo', story['id'] as String, issue, offer.repository!));

    expect([reading.ownTask, reading.task, reading.readLanded], [true, null, <String>[]]);
    expect(reading.rights, contains('reject'));
    expect([held.ownTask, held.task, held.place], [true, null, null]);
  });

  // Harm: the stand-in replaces a reason an issue asks for with the refusal, or wipes the reasons of the story's other
  // issues, so the window's tests never see a refusal beside another reason as the planner shows it.
  test(
    'a refusal and the Start after it leave an issue that asks already and every other issue with its reason',
    () async {
      final (:source, :story, :offer, :refuse, orderAgain: _) = await ordered();
      final live = (source.board('demo')['stories'] as List).cast<Map<String, dynamic>>().singleWhere(
        (each) => each['id'] == story['id'],
      );
      final items = (live['issues'] as List).cast<Map<String, dynamic>>();
      expect(
        (offer.issues.length > 1, items.length > offer.issues.length),
        (true, true),
        reason: 'the offer has an issue besides the one asking, and the story one outside the offer',
      );
      final asking = items.firstWhere((item) => offer.issues.contains(item['id']));
      asking['needsYou'] = true;
      asking['attention'] = 'FAILED';
      live['work'] = {
        'issues': [
          for (final item in items)
            runIssue(item['id'] as String, item == asking ? 'FAILED' : 'STOPPED', item == asking),
        ],
      };

      final answered = await refuse(offer.offer, 'UnknownForge');

      for (final item in items) {
        final id = item['id'] as String;
        expect(
          reasonIn(answered, id).$1,
          item == asking
              ? 'FAILED'
              : offer.issues.contains(id)
              ? 'START_REFUSED'
              : 'STOPPED',
          reason: id,
        );
      }
      expect(
        answered.work.issues.singleWhere((each) => each.issue == asking['id']).startRefusal,
        isNull,
        reason: 'no refusal is served where another reason stands',
      );

      source.work.startTask('demo', story['id'] as String, offer);

      final after = (source.board('demo')['stories'] as List).cast<Map<String, dynamic>>().singleWhere(
        (each) => each['id'] == story['id'],
      );
      final reasons = {
        for (final item in ((after['work'] as Map)['issues'] as List).cast<Map<String, dynamic>>())
          item['issue']: item['reason'],
      };
      for (final item in items) {
        final id = item['id'] as String;
        expect(
          reasons[id],
          item == asking
              ? 'FAILED'
              : offer.issues.contains(id)
              ? 'NONE'
              : 'STOPPED',
          reason: 'the Start clears only the refusal\'s own reason: $id',
        );
      }
    },
  );

  // Harm: a refusal on issues that all ask already stands on its offer, so the offer's refusal once its issues ask no
  // more is answered as a resend and raises nothing, otherwise than the planner, which keeps nothing of the first.
  test('a refusal on issues that all ask already keeps nothing, so a later one is judged afresh', () async {
    final (:source, :story, :offer, :refuse, orderAgain: _) = await ordered();
    final live = (source.board('demo')['stories'] as List).cast<Map<String, dynamic>>().singleWhere(
      (each) => each['id'] == story['id'],
    );
    final items = (live['issues'] as List).cast<Map<String, dynamic>>();
    for (final item in items) {
      item['needsYou'] = true;
      item['attention'] = 'FAILED';
    }
    live['work'] = {
      'issues': [for (final item in items) runIssue(item['id'] as String, 'FAILED', true)],
    };

    final answered = await refuse(offer.offer, 'UnknownForge');

    expect(answered.work.issues.map((each) => each.startRefusal), everyElement(isNull), reason: 'nothing stands');
    final now = (source.board('demo')['stories'] as List).cast<Map<String, dynamic>>().singleWhere(
      (each) => each['id'] == story['id'],
    );
    final settled = (now['issues'] as List).cast<Map<String, dynamic>>();
    for (final item in settled) {
      item['needsYou'] = false;
      item['attention'] = 'NONE';
    }
    now['work'] = {
      'issues': [for (final item in settled) runIssue(item['id'] as String, 'NONE', false)],
    };

    final again = await refuse(offer.offer, 'AdapterNotInstalled');

    expect(
      [for (final issue in offer.issues) reasonIn(again, issue)],
      everyElement(('START_REFUSED', true)),
      reason: 'once its issues ask no more, the offer\'s refusal raises them',
    );
  });

  // Harm: the stand-in serves the refusal of an offer whose run a new order replaced, so the person reads why an
  // earlier Start failed, not the one that just did, otherwise than the planner, which serves the current run's alone.
  test('a refusal of a replaced run is not served once the story is ordered again and refused anew', () async {
    final (:source, story: _, :offer, :refuse, :orderAgain) = await ordered();
    await refuse(offer.offer, 'UnknownForge');

    final next = await orderAgain();
    final answered = await refuse(next.offer, 'AdapterNotInstalled');

    expect(
      [
        for (final issue in next.issues)
          answered.work.issues.singleWhere((each) => each.issue == issue).startRefusal?.name,
      ],
      everyElement('AdapterNotInstalled'),
      reason: 'the new run\'s refusal is served',
    );
  });

  // Harm: the stand-in fails on a refusal for an offer whose story left the board, where the planner answers it as a
  // resend.
  test('a refusal for an offer whose story left the board is answered and raises nothing', () async {
    final (:source, :story, :offer, :refuse, orderAgain: _) = await ordered();
    (source.board('demo')['stories'] as List).removeWhere((each) => (each as Map)['id'] == story['id']);

    final answered = await refuse(offer.offer, 'UnknownForge');

    expect(answered.work.issues, isEmpty, reason: 'no issue asks');
  });

  // Harm: the stand-in raises a refusal on an issue moved out of its story by hand, which the planner never does.
  test('a refusal for an offer whose issue left its story raises nothing', () async {
    final (:source, :story, :offer, :refuse, orderAgain: _) = await ordered();
    final live = (source.board('demo')['stories'] as List).cast<Map<String, dynamic>>().singleWhere(
      (each) => each['id'] == story['id'],
    );
    (live['issues'] as List).removeWhere((item) => (item as Map)['id'] == offer.issues.first);

    final answered = await refuse(offer.offer, 'UnknownForge');

    expect(
      answered.work.issues.where((each) => each.needsYou == true || each.startRefusal != null),
      isEmpty,
      reason: 'no issue asks and no refusal stands',
    );
  });

  // Harm: the stand-in answers a refused Start otherwise than the planner, so the window's planning tests rehearse a
  // refusal the real planner never shows.
  test('a refused Start stands on its issues as the planner shows it, and a later Start clears it', () async {
    final source = MockPlanningSource()..work.holdStarts = true;
    final board = source.board('demo');
    final story = (board['stories'] as List).cast<Map<String, dynamic>>().firstWhere(
      (story) => (story['issues'] as List? ?? const []).isNotEmpty && story['work'] == null,
    );
    final working = (board['states'] as List).cast<Map<String, dynamic>>().firstWhere(
      (state) => state['name'] == 'Implementing',
    );
    final order = await source.startStoryWork(
      chosenRequest(
        project: 'demo',
        story: story['id'] as String,
        to: working['name'] as String,
        mode: 'AGENT',
        seen: seenOn(board),
      ),
    );
    final offer = order.tasks.first;
    final refusal = taskRefusal(name: 'NoPullRequest', parameters: {'branch': 'x'}, detail: 'None open.');
    Future<TaskEventReply> refused([String name = 'NoPullRequest']) => source.taskEvent(
      'demo',
      'task',
      TaskEventKind.refused,
      offer: offer.offer,
      container: '',
      machine: 'Machine',
      refusal: taskRefusal(name: name, parameters: refusal.parameters, detail: refusal.detail),
    );

    final calls = source.work.calls.length;
    await expectLater(
      refused('a-b'),
      throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'InvalidSettings')),
      reason: 'a name the planner refuses is never taken, and refused as the planner answers it',
    );
    expect(source.work.calls, hasLength(calls), reason: 'nor reaches the stand-in');

    final answered = await refused();

    final raised = answered.work.issues.where((issue) => offer.issues.contains(issue.issue));
    expect(raised.map((issue) => (issue.reason, issue.needsYou)), everyElement(('START_REFUSED', true)));
    expect(raised.first.startRefusal!.name, 'NoPullRequest');
    expect(answered.work.tasks, isEmpty, reason: 'no task started');
    expect(
      (await refused('Other')).work.issues.first.startRefusal!.name,
      'NoPullRequest',
      reason: 'a resend is answered with what stands',
    );

    source.work.startTask('demo', story['id'] as String, offer);

    final after = (source.board('demo')['stories'] as List).cast<Map<String, dynamic>>().firstWhere(
      (each) => each['id'] == story['id'],
    );
    final started = (after['work'] as Map)['issues'] as List;
    expect(
      started.cast<Map<String, dynamic>>().map((issue) => issue['reason']),
      everyElement('NONE'),
      reason: 'the Start that went through clears the refusal',
    );
    final cleared = (after['issues'] as List).cast<Map<String, dynamic>>().where(
      (issue) => offer.issues.contains(issue['id']),
    );
    expect(
      cleared.map((issue) => (issue['needsYou'], issue['attention'])),
      everyElement((false, 'NONE')),
      reason: 'and the issues ask the person for nothing',
    );
    await expectLater(refused(), throwsA(isA<PlanningRefusal>()), reason: 'a refusal for a started offer conflicts');
  });

  // Harm: the window's own choices of provider and project are lost on the way to the screen.
  test('a client of one source answers it as the current provider', () {
    final source = MockPlanningSource();
    final client = MockPlanningClient.of(source);
    addTearDown(client.dispose);

    expect(client.currentProvider, 'mock');
    expect(client.providers.single.tracker, same(source));
    expect(client.providers.single.projects, ['demo']);
  });

  // Harm: the window's planning tests rehearse a directory choice the mock neither keeps nor refuses as the planner.
  test(
    'the mock keeps a local project\'s directory, refuses one it is told to, and offers none to GitHub\'s',
    () async {
      final source = MockPlanningSource();
      addTearDown(source.end);
      source.boards['demo'] = {
        ...smallBoard(),
        'tracker': {'kind': 'local', 'items': '/home/mock/planning', 'default': source.defaultItemsDirectory},
      };
      source.refusedDirectories['/home/mock/gone'] = 'The directory does not exist.';

      final other = Tracker(kind: TrackerKind.local, items: '/home/mock/other', default_: source.defaultItemsDirectory);
      expect((await source.setItemsDirectory('demo', '/home/mock/other', const {})).toJson(), other.toJson());
      expect((await source.planningWorkflow('demo')).tracker?.toJson(), other.toJson());
      expect(other.awayFromDefault, isTrue);
      expect(
        (await source.setItemsDirectory('demo', null, const {})).awayFromDefault,
        isFalse,
        reason: 'null goes back to the default',
      );
      await source.setItemsDirectory('demo', '/home/mock/other', const {});
      final gone = await source
          .setItemsDirectory('demo', '/home/mock/gone', const {})
          .then<Object?>((_) => null, onError: (Object error) => error);
      expect(ItemsDirectoryHeader.refusedOf(gone as PlanningRefusal?), (
        directory: '/home/mock/gone',
        words: 'The directory does not exist.',
      ));
      expect(
        (await source.planningWorkflow('demo')).tracker?.items,
        '/home/mock/other',
        reason: 'nothing kept on a refusal',
      );

      source.boards['other'] = smallBoard()
        ..['tracker'] = {'kind': 'adapter', 'adapter': 'github', 'displayName': 'GitHub'};
      final github = await source
          .setItemsDirectory('other', '/home/mock/other', const {})
          .then<Object?>((_) => null, onError: (Object error) => error);
      expect(planningUnsupported(github!), isTrue, reason: 'not offered for GitHub');
    },
  );

  // Harm: the window's tests of a lost answer run against a stand-in that writes a save sent again twice, or tells a
  // save that stands as one that never came.
  group('a save sent with a key', () {
    late MockPlanningSource source;

    setUp(() {
      source = MockPlanningSource();
      addTearDown(source.end);
    });

    Future<IssueAdded> create(String title) =>
        source.createIssue('demo', 'porelo', title, 'It works.', 'M', const {}, requestKey: 'one-press');

    Future<String?> refused(Future<Object?> call) =>
        call.then<String?>((_) => null, onError: (Object error) => (error as PlanningRefusal).name);

    test('stands once though its answer was lost, and is told by its key', () async {
      source.losesNextAnswer = true;
      expect(await refused(create('New idea')), 'TimedOut');

      expect((await source.readSave('demo', 'one-press')).state, 'SAVED');
      final again = await create('New idea');
      expect(source.issueCalls, hasLength(1), reason: 'the issues made');
      expect(again.id, isNotEmpty, reason: 'the first answer, given again');
      expect(source.savesAsked, [('createIssue', 'one-press'), ('createIssue', 'one-press')]);
    });

    test('is refused with other content, and one never sent is told so', () async {
      await create('New idea');

      expect(await refused(create('Another idea')), 'RequestKeyReused');
      expect(await refused(source.readSave('demo', 'never-sent')), 'NeverTaken');
      expect(source.issueCalls, hasLength(1));
    });

    test('may be sent again once it was refused, since nothing of it was written', () async {
      source.moveFailure = const PlanningRefusal('Busy');
      expect(await refused(create('New idea')), 'Busy');
      source.moveFailure = null;

      expect((await create('New idea')).id, isNotEmpty);
    });
  });
}

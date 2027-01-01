import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show IssueWorkReply, Moves, ReadingReply, StoryWorkOrder, StoryWorkProposal, StoryWorkReply, StoryWorkRequest;
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/fake_planning.dart';
import 'support/read_work.dart';
import 'support/served_story_work.dart';
import 'support/story_work_support.dart';

class _Source extends FakePlanningSource {
  _Source()
    : super({
        ...smallBoard(),
        'stories': [
          {
            'id': 'ST1',
            'state': 'Backlog',
            'issues': [servedReadingIssue(stopped: false)],
          },
        ],
      });

  final decisions = <Map<String, dynamic>>[];
  Map<String, dynamic> reply = {'revision': 'r1', 'work': servedContinuationWork(), 'tasks': <dynamic>[]};
  Completer<StoryWorkOrder>? orderGate;
  final reads = <Completer<IssueWorkReply>>[];
  bool holdReads = false;
  Object? decisionError;
  Object? stopError;
  int stops = 0;

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async =>
      readProposal(servedProposal());

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async =>
      orderGate?.future ?? readOrder(servedOrder(), request: request, proposal: readProposal(servedProposal()));

  @override
  Future<StoryWorkReply> stopStoryWork(
    String project,
    String story, {
    String? run,
    List<String>? tasks,
    List<String>? offers,
    Moves? move,
  }) async {
    stops++;
    if (stopError case final error?) throw error;
    return readRunReply({
      'work': servedWork()
        ..['tasks'] = [servedRunTask()]
        ..['issues'] = [_reason('STOPPED')],
    });
  }

  @override
  Future<IssueWorkReply> getPlanningIssue(String project, String issue) async {
    if (holdReads) {
      final gate = Completer<IssueWorkReply>();
      reads.add(gate);
      return gate.future;
    }
    return readIssueReply({'revision': board['revision'], 'work': servedReadingWork()});
  }

  @override
  Future<ReadingReply> resolveIssueReading(
    String project,
    String story,
    String issue,
    int round,
    String choice,
    Map<String, String> seen, {
    String? comment,
    PlanningRework? rework,
  }) async {
    decisions.add({
      'project': project,
      'story': story,
      'issue': issue,
      'round': round,
      'choice': choice,
      'seen': seen,
      'comment': comment,
      'rework': rework,
    });
    if (decisionError case final error?) throw error;
    return readReadingReply({...reply, 'issue': servedReadingIssue(stopped: false)});
  }

  void showWork(Map<String, dynamic>? work, {bool stopped = false, String revision = 'r1'}) => replace({
    ...board,
    'revision': revision,
    'stories': [
      {
        'id': 'ST1',
        'state': 'Building',
        'work': work,
        'issues': [servedReadingIssue(stopped: stopped)],
      },
    ],
  });
}

Map<String, dynamic> _follow(int number) => servedFollowUp(number);

Map<String, dynamic> _reason(String reason, {bool stopped = false}) => {
  'issue': 'PR1',
  'reason': reason,
  'rounds': 12,
  'roundsMost': 13,
  'atWork': false,
  'needsYou': true,
  'readingStopped': stopped,
  'findings': <dynamic>[],
};

void main() {
  late _Source source;
  late ProjectBoard board;
  late FakePlanningClient client;

  setUp(() async {
    source = _Source();
    client = FakePlanningClient([provider('origin', source)]);
    board = ProjectBoard(source, 'demo')
      ..runs.planner = source
      ..runs.taskChanges = const NoTasks();
    await pumpEventQueue();
  });
  tearDown(() async {
    board.dispose();
    client.dispose();
    await source.close();
  });

  Future<StoryWork> form() async {
    final work = StoryWork(board, board.stories.single, 'Building', agentChoices: FakeAgents());
    addTearDown(work.dispose);
    await work.load();
    return work;
  }

  Future<ReadingDecision> reading() async {
    source.showWork(servedWork(atWork: false), stopped: true);
    await pumpEventQueue();
    final decision = ReadingDecision(
      PlanningAttention(board, board.stories.single, issue: raisedOf(board, board.stories.single.issues.single)),
    );
    addTearDown(decision.dispose);
    await decision.load();
    return decision;
  }

  // Harm: a same-revision run update, which the planner's own start of the order causes, reads the order as failed, so
  // the board offers a second start beside the running tasks.
  test('a run reported while an initial order was out leaves the order taken', () async {
    final work = await form();
    source.orderGate = Completer<StoryWorkOrder>();
    final pending = work.start();
    source.showWork(servedWork()..['tasks'] = [servedRunTask()]);
    await pumpEventQueue();
    source.orderGate!.complete(
      readOrder(servedOrder(), request: servedRequest(), proposal: readProposal(servedProposal())),
    );
    expect(await pending, isTrue, reason: 'the planner took the order');
    expect(work.tasks, hasLength(2), reason: 'an order the planner answered is shown as taken');
  });

  // Harm: a halted or lost record permits new work or a planning state invents activity.
  test('start permission and activity use runtime records independently of planning states', () async {
    source.showWork(null);
    await pumpEventQueue();
    expect(board.runs.startUnavailable(board.stories.single), isNotNull);
    expect(board.runs.workingCount, isNull);
    source.showWork(servedWork(atWork: false));
    await pumpEventQueue();
    expect(board.runs.workingCount, 0);
    expect(board.runs.startUnavailable(board.stories.single), isNull);
    source.showWork(
      servedWork(atWork: false)
        ..['tasks'] = [
          servedRunTask(
            active: false,
            ended: {'at': '', 'finished': false, 'why': 'Need access', 'answer': 'raw', 'unpushed': 0},
          ),
        ],
    );
    await pumpEventQueue();
    expect(board.runs.startUnavailable(board.stories.single), isNotNull);
    source.showWork(
      servedWork(atWork: false)
        ..['tasks'] = [
          servedRunTask(
            active: false,
            ended: {'at': '', 'finished': true, 'why': 'Unpushed work', 'answer': 'raw', 'unpushed': 1},
          ),
        ],
    );
    await pumpEventQueue();
    expect(board.runs.startUnavailable(board.stories.single), isNotNull);
    source.showWork(servedWork(atWork: false)..['issues'] = [_reason('SAVE_REFUSED')]);
    await pumpEventQueue();
    expect(board.runs.startUnavailable(board.stories.single), isNotNull);
    source.showWork(servedWork()..['tasks'] = [servedRunTask()]);
    await pumpEventQueue();
    expect(board.runs.workingCount, 1);
  });

  // Harm: successful readers with invalid findings or refused saves disappear from Needs you with their raw answers.
  test('every durable issue reason remains in Needs you with the matching raw task answer', () async {
    final plans = MachinePlans(client);
    addTearDown(plans.dispose);
    for (final reason in [
      'ROUND_LIMIT',
      'UNPUSHED',
      'FAILED',
      'STOPPED',
      'INVALID_FINDINGS',
      'SAVE_REFUSED',
      'NEXT_STEP_UNAVAILABLE',
    ]) {
      source.showWork(
        servedWork(atWork: false)
          ..['tasks'] = [
            servedRunTask(
              active: false,
              ended: {'at': '', 'finished': true, 'why': 'raw why', 'answer': 'raw answer', 'unpushed': 0},
            ),
          ]
          ..['issues'] = [_reason(reason)],
      );
      await pumpEventQueue();
      final row = plans.needsYou.single.attention;
      expect(row.reason, reason);
      expect(row.ended!.finished, isTrue);
      expect(row.ended!.answer, 'raw answer');
      expect(row.issue!.roundsMost, 13);
    }
  });

  // Harm: a choice based on stale or mismatched findings accepts another revision, issue or completed round.
  test('reading load generations and exact source facts gate decisions', () async {
    final decision = await reading();
    expect(decision.canResolve, isTrue);
    source.holdReads = true;
    final old = decision.load();
    final fresh = decision.load();
    source.reads.last.complete(readIssueReply({'revision': 'r1', 'work': servedReadingWork()}));
    await fresh;
    source.reads.first.complete(readIssueReply({'revision': 'r0', 'work': servedReadingWork(round: 1)}));
    await old;
    expect(decision.detail!.revision, 'r1');
    expect(decision.canResolve, isTrue);
    for (final answer in [
      {'revision': 'r0', 'work': servedReadingWork()},
      {'revision': 'r1', 'work': servedReadingWork()..['issue'] = 'PR2'},
      {'revision': 'r1', 'work': servedReadingWork(round: 1)},
      {'revision': 'r1', 'work': servedReadingWork(stopped: false)},
    ]) {
      final pending = decision.load();
      source.reads.last.complete(readIssueReply(answer));
      await pending;
      expect(decision.canResolve, isFalse);
    }
  });

  // Harm: a follow-up is lost after the reading choice is accepted.
  test('reading decisions track only returned follow-ups before submission', () async {
    final decision = await reading();
    source.reply['tasks'] = [servedFollowUp(10, role: 'author')];
    await decision.resolve('REWORK', comment: '  Keep the key inside.\n');
    expect(source.decisions.single, {
      'project': 'demo',
      'story': 'ST1',
      'issue': 'PR1',
      'round': 2,
      'choice': 'REWORK',
      'seen': allOf(containsPair('ST1', isA<String>()), containsPair('PR1', isA<String>())),
      'comment': '  Keep the key inside.\n',
      'rework': null,
    });
    expect(decision.submitted, isTrue);
  });

  // Harm: a reading choice starts the wrong role or another issue, or starts work after choosing review.
  test('reading decision mismatches never reach Start', () async {
    final decision = await reading();
    source.reply['work'] = servedContinuationWork(anotherAtWork: true);
    for (final (choice, task) in [
      ('ONE_MORE_ROUND', _follow(10)..['issues'] = ['PR1.1']),
      ('REWORK', _follow(10)),
      ('REWORK', servedFollowUp(10, role: 'author')..['issues'] = ['PR1.1']),
      ('REVIEW_ANYWAY', _follow(10)),
    ]) {
      source.reply['tasks'] = [task];
      await decision.resolve(choice, comment: choice == 'REWORK' ? 'Fix the finding.' : null);
      expect(decision.submitted, isFalse, reason: '$choice $task');
      expect(decision.problem, isNotNull, reason: '$choice $task');
      await decision.load();
    }
    source.reply['tasks'] = [_follow(10)];
    await decision.resolve('ONE_MORE_ROUND');
    expect(decision.submitted, isTrue);
  });

  // Harm: the rework one more round begins with is refused as an answer nobody asked for.
  test('one more round may begin with a rework', () async {
    final decision = await reading();
    source.reply['work'] = servedContinuationWork(anotherAtWork: true);
    source.reply['tasks'] = [servedFollowUp(10, role: 'author')];
    await decision.resolve('ONE_MORE_ROUND');
    expect(decision.problem, isNull);
    expect(decision.submitted, isTrue);
  });

  // Harm: unsupported choices remain actionable.
  test('an unsupported reading decision is no longer offered', () async {
    final decision = await reading();
    source.decisionError = const PlanningRefusal('NotOffered', {}, '', true);
    await decision.resolve('ONE_MORE_ROUND');
    expect(board.unavailableActions, contains('ResolveIssueReading'));
  });

  // Harm: controls or directional characters hide findings while reported machine and answer fields are rewritten.
  test('display filtering preserves raw records and granted rounds remain known above ten', () {
    final task = readRunTask(
      servedRunTask(ended: {'at': '', 'finished': true, 'why': 'a\u202eb', 'answer': 'x\u0000y\n\tz', 'unpushed': 0}),
    );
    expect(task.machine, 'Machine 🚀');
    expect(task.ended!.why, 'a\u202eb');
    expect(planningShown(task.ended!.why), 'ab');
    expect(planningShown(task.ended!.answer), 'xy\n\tz');
    expect(readIssueWork(servedReadingWork()).roundsAllowed, 12);
    expect(readIssueWork(servedReadingWork()..['rounds'] = -1).roundsDone, isNull);
    expect(readRunIssue(_reason('ROUND_LIMIT')..['roundsMost'] = 0).roundsAllowed, isNull);
  });

  // Harm: issue failures unrelated to a stopped reading offer reading choices that cannot apply.
  testWidgets('only stopped readings expose the three decision actions', (tester) async {
    tester.view.physicalSize = const Size(1280, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    for (final stopped in [false, true, false]) {
      // The watch was subscribed in setUp, outside the widget test's fake async zone.
      await tester.runAsync(() async {
        source.showWork(servedWork(atWork: false), stopped: stopped);
        await pumpEventQueue();
      });
      final story = board.stories.single;
      expect(board.runs.issueWork('PR1').readingStopped, stopped);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: StoryWorkAttentionView(
              row: PlanningAttention(board, story, issue: raisedOf(board, story.issues.single)),
              resolved: false,
              machine: 'origin',
            ),
          ),
        ),
      );
      await tester.pump();
      for (final choice in ['REVIEW_ANYWAY', 'ONE_MORE_ROUND', 'REWORK']) {
        expect(find.byKey(Key('reading-resolve PR1 $choice')), stopped ? findsOneWidget : findsNothing);
      }
    }
    await tester.pumpWidget(const SizedBox.shrink());
  });
}

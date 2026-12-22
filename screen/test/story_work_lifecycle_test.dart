import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show IssueWorkReply, StoryWorkOrder, StoryWorkProposal, StoryWorkRequest;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/read_work.dart';
import 'support/story_work_support.dart';
import 'support/fake_planning.dart';
import 'support/served_story_work.dart';

class _Delayed extends MockPlanningSource {
  _Delayed();
  final proposal = Completer<StoryWorkProposal>();
  final ordered = Completer<void>();
  var findings = Completer<IssueWorkReply>();
  bool delayProposal = true;
  int storyStarts = 0;
  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) =>
      delayProposal ? proposal.future : super.proposeStoryWork(project, story, to, issues: issues);
  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    storyStarts++;
    await ordered.future;
    return super.startStoryWork(request);
  }

  @override
  Future<IssueWorkReply> getPlanningIssue(String project, String issue) => findings.future;
}

void main() {
  // Harm: a closing dialog is notified or receives stale proposal state after disposal.
  test('a late proposal does not notify a disposed form', () async {
    final backend = _Delayed();
    final board = ProjectBoard(backend, 'checkout')..runs.planner = backend;
    await Future<void>.delayed(Duration.zero);
    final work = planningStoryWork(board, board.stories.first, 'In analysis');
    var notifications = 0;
    work.addListener(() => notifications++);
    final loading = work.load();
    final before = notifications;
    work.dispose();
    backend.proposal.complete(
      StoryWorkProposal.fromJson({
        ...servedProposal(),
        'modes': ['UNATTENDED'],
        'readingRounds': 3,
      }),
    );
    await loading;
    expect(notifications, before);
    expect(work.proposal, isNull);
    board.dispose();
    await backend.end();
  });

  // Harm: repeated presses create duplicate work and a late start notifies a disposed dialog.
  test('only one pending start is sent and late completion is quiet', () async {
    final backend = _Delayed()..delayProposal = false;
    final board = ProjectBoard(backend, 'checkout')..runs.planner = backend;
    await Future<void>.delayed(Duration.zero);
    final work = planningStoryWork(board, board.stories.firstWhere((story) => story.id == 'ST292'), 'Implementing');
    await work.load();
    var notifications = 0;
    work.addListener(() => notifications++);
    final starting = work.start();
    await pumpEventQueue();
    expect(await work.start(), isFalse);
    expect(backend.storyStarts, 1);
    final before = notifications;
    work.dispose();
    backend.ordered.complete();
    expect(await starting, isTrue, reason: 'the first start had been asked before the form closed');
    expect(notifications, before);
    board.dispose();
    await backend.end();
  });

  // Harm: missing findings authorize approval, or their late arrival updates a disposed row.
  test('incomplete findings disable approval and a late read is quiet', () async {
    final backend = _Delayed();
    final snapshot = mockPlanningBoard();
    final storyMap = (snapshot['stories'] as List).cast<Map<String, dynamic>>().firstWhere(
      (story) => story['id'] == 'ST292',
    );
    ((storyMap['issues'] as List).first as Map<String, dynamic>).addAll({'readingStopped': true, 'rounds': 3});
    backend.boards['checkout'] = snapshot;
    final board = ProjectBoard(backend, 'checkout')..runs.planner = backend;
    await Future<void>.delayed(Duration.zero);
    final story = board.stories.firstWhere((story) => story.id == 'ST292');
    final reading = ReadingDecision(PlanningAttention(board, story, issue: raisedOf(board, story.issues.first)));
    final loading = reading.load();
    backend.findings.complete(readIssueReply({'work': servedReadingWork()..remove('findings')}));
    await loading;
    expect(reading.canResolve, isFalse);
    expect(reading.problem, isNotNull);
    reading.dispose();
    backend.findings = Completer<IssueWorkReply>();
    final late = ReadingDecision(PlanningAttention(board, story, issue: raisedOf(board, story.issues.first)));
    var notifications = 0;
    late.addListener(() => notifications++);
    final pending = late.load();
    final before = notifications;
    late.dispose();
    backend.findings.complete(readIssueReply({'work': servedReadingWork()..['findings'] = <Map<String, dynamic>>[]}));
    await pending;
    expect(late.detail, isNull);
    expect(notifications, before);
    board.dispose();
    await backend.end();
  });

  // Harm: ordinary task commits prevent stopping a run because the confirmation captured an older revision.
  test('stop remains available when only the revision changes during confirmation', () async {
    final backend = MockPlanningSource();
    final board = ProjectBoard(backend, 'checkout')
      ..runs.planner = backend
      ..runs.taskChanges = const NoTasks();
    await Future<void>.delayed(Duration.zero);
    final revision = board.snapshot!.revision;
    final replacement = mockPlanningBoard()..['revision'] = 'replacement-run';
    final story = (replacement['stories'] as List).cast<Map<String, dynamic>>().firstWhere(
      (story) => story['id'] == 'ST292',
    );
    story['work'] = {
      'atWork': true,
      'tasks': [
        {'task': 'new-run', 'role': mockRole('author'), 'atWork': true},
      ],
    };
    backend.push('checkout', replacement);
    await Future<void>.delayed(Duration.zero);
    await board.runs.stopWork(
      'ST292',
      run: board.runs.workOf(board.stories.firstWhere((each) => each.id == 'ST292'))?.run,
      revision: revision,
      source: backend,
      sourceProject: 'checkout',
    );
    expect(backend.work.calls.where((call) => call.$1 == 'StopStoryWork'), hasLength(1));
    expect(
      board.runs.workOf(board.stories.firstWhere((story) => story.id == 'ST292'))!.tasks.map((task) => task.task),
      ['new-run'],
    );
    board.dispose();
    await backend.end();
  });
}

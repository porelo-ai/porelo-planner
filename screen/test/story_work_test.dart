import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/story_work_support.dart';

Future<void> _turn() => Future<void>.delayed(Duration.zero);

void main() {
  late MockPlanningSource backend;
  late ProjectBoard board;
  late StoryWork work;
  setUp(() async {
    backend = MockPlanningSource();
    board = ProjectBoard(backend, 'checkout')..runs.planner = backend;
    await _turn();
    work = planningStoryWork(board, board.stories.firstWhere((story) => story.id == 'ST292'), 'Implementing');
    await work.load();
  });
  tearDown(() async {
    work.dispose();
    board.dispose();
    await backend.end();
  });

  // Harm: a start runs in a mode the project does not allow.
  test('only allowed modes can start', () async {
    final proposal = backend.work.call('ProposeStoryWork', {
      'project': 'checkout',
      'story': 'ST292',
      'to': 'Implementing',
    });
    backend.work.proposals['ST292'] = {
      ...proposal,
      'modes': ['UNATTENDED'],
    };
    await work.load();
    work.chooseMode('AGENT');
    expect(await work.start(), isFalse);
    expect(backend.work.calls.where((call) => call.$1 == 'StartStoryWork'), isEmpty);
    work.chooseMode('UNATTENDED');
    expect(await work.start(), isTrue);
    expect(backend.work.calls.where((call) => call.$1 == 'StartStoryWork').single.$2['mode'], 'UNATTENDED');
  });

  // Harm: dropping a builder silently discards its assigned work.
  test('drop requires a comment and sends no replacement agent', () async {
    final repo = work.proposal!.repositories.first;
    final reader = repo.subAgents.firstWhere((sub) => sub.isHelper);
    work.choose(repo.repository, reader, 'DROP');
    expect(work.canStart, isFalse);
    expect(await work.start(), isFalse);
    expect(backend.work.calls.where((call) => call.$1 == 'StartStoryWork'), isEmpty);
    work.setComment('Use the repository review outside this run.');
    expect(await work.start(), isTrue);
    final request = backend.work.calls.where((call) => call.$1 == 'StartStoryWork').single.$2;
    final sent =
        (((request['repositories'] as List).cast<Map<String, dynamic>>().firstWhere(
                  (item) => item['repository'] == repo.repository,
                ))['subAgents']
                as List)
            .cast<Map<String, dynamic>>()
            .firstWhere((item) => item['id'] == reader.id);
    expect(sent['choice'], 'DROP');
    expect(sent['brief'], reader.brief);
    expect(sent['agent'], reader.agent);
    expect(request['comment'], 'Use the repository review outside this run.');
  });

  // Harm: a changed participant or limit is ignored by the actual start request.
  test('a changed builder and per issue rounds reach start exactly', () async {
    final repo = work.proposal!.repositories.first;
    final sub = repo.subAgents.firstWhere((sub) => sub.isHelper);
    final issue = work.proposal!.issues.first.id;
    work.choose(repo.repository, sub, 'CHANGE', agent: 'claude-code', model: 'chosen-model');
    work.setComment('Use a different participant.');
    work.setRounds('5');
    work.setRounds('7', issue);
    expect(await work.start(), isTrue);
    final request = backend.work.calls.where((call) => call.$1 == 'StartStoryWork').single.$2;
    expect(request['readingRounds'], 5);
    expect(request['issueReadingRounds'], [
      {'issue': issue, 'rounds': 7},
    ]);
    final selected =
        (((request['repositories'] as List).cast<Map<String, dynamic>>().firstWhere(
                  (item) => item['repository'] == repo.repository,
                ))['subAgents']
                as List)
            .cast<Map<String, dynamic>>()
            .firstWhere((item) => item['id'] == sub.id);
    expect(selected['choice'], 'CHANGE');
    expect(selected['agent'], 'claude-code');
    expect(selected['model'], 'chosen-model');
  });

  // Harm: the rule's effort dropped, or the person's replaced, before the window's Start.
  test('the rule\'s effort is proposed selected and a changed one is the one sent', () async {
    final repo = work.proposal!.repositories.first;
    expect(work.repositories[repo.repository]!.effort, repo.main.effort, reason: 'the rule\'s effort is selected');
    expect(repo.main.effort, isNotNull, reason: 'the fake proposes an effort, so the choice below is a change');
    work.chooseMain(repo.repository, effort: 'low');
    expect(await work.start(), isTrue);
    final request = backend.work.calls.where((call) => call.$1 == 'StartStoryWork').single.$2;
    final main =
        ((request['repositories'] as List).cast<Map<String, dynamic>>().firstWhere(
              (item) => item['repository'] == repo.repository,
            ))['main']
            as Map<String, dynamic>;
    expect(main['effort'], 'low', reason: 'the changed effort is sent back');
  });

  // Harm: invalid limits disable reading or send a different value from the one entered.
  test('invalid reading limits prevent any start', () async {
    for (final value in ['', '0', '-1', '1.5', '11', 'many']) {
      work.setRounds(value);
      expect(work.canStart, isFalse, reason: value);
      expect(await work.start(), isFalse, reason: value);
    }
    work.setRounds('3');
    work.setRounds('0', work.proposal!.issues.first.id);
    expect(await work.start(), isFalse);
    expect(backend.work.calls.where((call) => call.$1 == 'StartStoryWork'), isEmpty);
  });

  // Harm: a refusal moves a card locally and hides the machine's explanation.
  test('refusal keeps the board and exposes detail', () async {
    backend.work.refusal = 'This repository cannot start on this machine.';
    expect(await work.start(), isFalse);
    expect(work.problem, 'This repository cannot start on this machine.');
    expect(board.stories.firstWhere((story) => story.id == 'ST292').state, 'Backlog');
  });

  // Harm: work is sent with an obsolete proposal after another board revision arrives.
  test('a stale proposal cannot start', () async {
    final snapshot = Map<String, dynamic>.of(backend.boards['checkout']!)..['revision'] = 'new';
    backend.push('checkout', snapshot);
    await _turn();
    expect(await work.start(), isFalse);
    expect(backend.work.calls.where((call) => call.$1 == 'StartStoryWork'), isEmpty);
  });

  // Harm: an unversioned board lets work start without detecting concurrent changes.
  test('a board without a revision cannot authorize a start', () async {
    backend.push('checkout', {...backend.boards['checkout']!, 'revision': ''});
    await _turn();
    work.dispose();
    work = planningStoryWork(board, board.stories.firstWhere((story) => story.id == 'ST292'), 'Implementing');
    await work.load();
    expect(await work.start(), isFalse);
    expect(backend.work.calls.where((call) => call.$1 == 'StartStoryWork'), isEmpty);
  });

  // Harm: a successful response fabricates a state before the daemon's board echo.
  test('start waits for the board echo', () async {
    backend.work.deferEcho = true;
    expect(await work.start(), isTrue);
    expect(board.stories.firstWhere((story) => story.id == 'ST292').state, 'Backlog');
  });
}

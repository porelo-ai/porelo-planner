import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanningStartTask, ProjectWorkReply, ReleaseRepository;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/block_key_certifier.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/served_story_work.dart';
import 'support/story_work_support.dart';
import 'support/whole_work.dart';

final _now = DateTime(2030, 1, 15, 9, 7);
final _end = DateTime(2030, 1, 15, 18, 30);

/// The source every plan of these tests is planned on, unless a test says another.
final _src = MockPlanningSource();

PlanKeys _keys(KeyCertifier certifier, {String? machine = 'laptop'}) =>
    PlanKeys(certifier, machineOf: (_, _) => machine, now: () => _now);

Duration _silence() => const Duration(seconds: 5);

/// A run r2 with its own stock whose three tasks in `repo` find no key left.
const _waitingRead = PlanRunKeys(
  run: 'r2',
  keysWanted: 3,
  keysLeft: 0,
  releaseRepositories: [ReleaseRepository(repository: 'repo', wanted: 3, left: 0)],
  wholeProject: false,
);

/// What the person released for ST1: [tasks] tasks in `repo` until [_end].
PlanRelease _rel({int tasks = 4, DateTime? until}) => PlanRelease(
  work: 'story “A story”',
  repositories: ['repo'],
  wholeProject: false,
  tasks: tasks,
  until: until ?? _end,
);

/// A release the planner took for ST1, whose next read names run [run] with [wanted] keys wanted.
void _taken(PlanKeys keys, {PlannerSource? source, String run = 'r2', int? wanted = 3, int tasks = 4}) {
  final on = source ?? _src;
  keys.released(
    source: on,
    project: 'demo',
    story: 'ST1',
    release: _rel(tasks: tasks),
    replaces: null,
  );
  keys.workSeen(on, 'demo', 'ST1', run);
  keys.keysRead(on, 'demo', PlanRunKeys(run: run, keysWanted: wanted, keysLeft: wanted));
}

Map<String, dynamic> _board() => {
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Implementing', 'kind': 'WORKING'},
    {'name': 'Finished', 'kind': 'CLOSED'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog', 'Implementing', 'Finished'],
    },
  ],
  'work': [
    wholeWorkRule({
      'state': 'Implementing',
      'from': ['Backlog'],
      'done': 'Finished',
      'then': 'Reading',
      'per': 'REPOSITORY',
      'modes': ['UNATTENDED', 'AGENT'],
    }),
  ],
  'faults': <dynamic>[],
  'stories': [
    {
      'id': 'ST1',
      'title': 'A story',
      'state': 'Backlog',
      'priority': 'High',
      'link': 'https://example.org/stories/ST1',
      'issues': [
        {
          'id': 'AA1',
          'repository': 'repo',
          'title': 'Issue AA1',
          'state': 'Backlog',
          'size': 'S',
          'blockedBy': <String>[],
          'parent': null,
          'link': 'https://example.org/issues/AA1',
          'worker': 'AGENT',
          'atWork': false,
          'needsYou': false,
          'readingStopped': false,
          'findings': <Map<String, dynamic>>[],
          'minutesLeft': 30,
        },
        {
          'id': 'AA2',
          'repository': 'repo',
          'title': 'A part of AA1',
          'state': 'Backlog',
          'size': 'S',
          'blockedBy': <String>[],
          'parent': 'AA1',
          'link': 'https://example.org/issues/AA2',
          'worker': 'AGENT',
          'atWork': false,
          'needsYou': false,
          'readingStopped': false,
          'findings': <Map<String, dynamic>>[],
          'minutesLeft': 20,
        },
      ],
    },
  ],
  'revision': 'r1',
  'repositories': ['repo'],
};

Future<(MockPlanningSource, ProjectBoard)> _open(
  WidgetTester tester, {
  bool minutes = true,
  Map<String, dynamic>? of,
}) async {
  final board0 = of ?? _board();
  if (!minutes) {
    for (final story in (board0['stories'] as List).cast<Map<String, dynamic>>()) {
      for (final issue in (story['issues'] as List).cast<Map<String, dynamic>>()) {
        issue.remove('minutesLeft');
      }
    }
  }
  final source = MockPlanningSource()..boards['demo'] = board0;
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  return (source, board);
}

void main() {
  // Prevents keys made for a plan the planner did not take, or made twice for one.
  group('a plan taken by the planner', () {
    test('certifies once for its run with the tasks the person released, valid until the chosen end', () async {
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      _taken(keys);
      await Future<void>.delayed(Duration.zero);
      expect(certifier.calls, hasLength(1), reason: 'the release is certified once');
      expect(certifier.calls.single.purpose, 'planner/r2', reason: 'the stock is the plan alone, by its run');
      expect(certifier.calls.single.count, 4, reason: 'the tasks the person released');
      expect(certifier.calls.single.until, _end, reason: 'the keys hold until the end the person chose');
      expect(certifier.calls.single.machine, 'laptop', reason: 'the keys are made where the planner runs');
    });

    test('calls nothing again on a read that changes nothing, a raised number or a reconnect', () async {
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      _taken(keys);
      keys.workSeen(_src, 'demo', 'ST1', 'r2');
      keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'r2', keysWanted: 3, keysLeft: 3));
      keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'r2', keysWanted: 9, keysLeft: 3));
      await Future<void>.delayed(Duration.zero);
      expect(certifier.calls, hasLength(1), reason: 'a read, even of a raised number, certifies nothing');
    });

    // Harm: the window signs a number or a repository the person never read, because the planner's read after the
    // press named more.
    test(
      'hands the window the four values of the sentence though the read names more tasks and a repository',
      () async {
        final certifier = FakeKeyCertifier();
        final keys = _keys(certifier);
        final release = _rel(tasks: 5);
        keys.released(source: _src, project: 'demo', story: 'ST1', release: release, replaces: null);
        keys.workSeen(_src, 'demo', 'ST1', 'r2');
        keys.keysRead(
          _src,
          'demo',
          const PlanRunKeys(
            run: 'r2',
            keysWanted: 9,
            keysLeft: 0,
            releaseRepositories: [
              ReleaseRepository(repository: 'repo', wanted: 5),
              ReleaseRepository(repository: 'other', wanted: 4),
            ],
          ),
        );
        await Future<void>.delayed(Duration.zero);
        final call = certifier.calls.single;
        expect(call.release.work, release.work, reason: 'the words the sentence showed');
        expect(call.release.tasks, 5, reason: 'the number the sentence showed, not the 9 read later');
        expect(call.release.repositories, ['repo'], reason: 'the repositories the sentence named, no further one');
        expect(call.release.until, _end, reason: 'the end the sentence showed');
        expect(call.release.purpose, 'planner/r2', reason: 'the run\'s own stock');
        expect((call.count, call.until, call.purpose), (5, _end, 'planner/r2'), reason: 'beside it, equal to it');
      },
    );

    test('waits for a read of its run, which says whether it draws on a plan\'s stock', () async {
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      keys.released(source: _src, project: 'demo', story: 'ST1', release: _rel(), replaces: null);
      keys.workSeen(_src, 'demo', 'ST1', 'r2');
      await Future<void>.delayed(Duration.zero);
      expect(certifier.calls, isEmpty, reason: 'no read of the run yet');
      keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'r2', plan: 'p1'));
      await Future<void>.delayed(Duration.zero);
      expect(certifier.calls, isEmpty, reason: 'a run of a plan draws on the plan\'s stock');
    });

    test('is not taken for the run it replaces', () async {
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      keys.workSeen(_src, 'demo', 'ST1', 'r1');
      keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'r1', keysWanted: 2, keysLeft: 2));
      keys.released(source: _src, project: 'demo', story: 'ST1', release: _rel(), replaces: 'r1');
      keys.workSeen(_src, 'demo', 'ST1', 'r1');
      await Future<void>.delayed(Duration.zero);
      expect(certifier.calls, isEmpty, reason: 'a read that still names the old run shows no new plan');
    });

    // Harm: a board read that names the new run before the order's answer arrives makes the new run the one replaced,
    // so the plan is never certified.
    test(
      'is taken though a read named its run before the release came, for it replaces the run the request named',
      () async {
        final certifier = FakeKeyCertifier();
        final keys = _keys(certifier);
        keys.workSeen(_src, 'demo', 'ST1', 'r2');
        keys.released(source: _src, project: 'demo', story: 'ST1', release: _rel(), replaces: 'r1');
        keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'r2', keysWanted: 3, keysLeft: 0));
        await Future<void>.delayed(Duration.zero);
        expect(certifier.calls.map((call) => call.count), [4], reason: 'one certify, for the new run');
      },
    );

    // Harm: two machines that plan one project share one plan, so a release on one settles against the other's run.
    test('keeps each source\'s plans apart though they plan the same project and story', () async {
      final other = MockPlanningSource('other');
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      keys.released(source: _src, project: 'demo', story: 'ST1', release: _rel(), replaces: null);
      keys.workSeen(other, 'demo', 'ST1', 'rB');
      keys.keysRead(other, 'demo', const PlanRunKeys(run: 'rB', keysWanted: 2, keysLeft: 0));
      await Future<void>.delayed(Duration.zero);
      expect(certifier.calls, isEmpty, reason: 'the other source\'s run is no plan of this release');
      expect(keys.keysOf(_src, 'demo', 'rB'), isNull, reason: 'what one source reads is not another\'s');
      keys.workSeen(_src, 'demo', 'ST1', 'rA');
      keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'rA', keysWanted: 1, keysLeft: 0));
      await Future<void>.delayed(Duration.zero);
      expect(certifier.calls.map((call) => call.purpose), ['planner/rA'], reason: 'the release settled on its own run');
    });

    // Harm: a second press of Certify more while one is out asks the person twice for one stock.
    test('asks for one certify of a plan at a time', () async {
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      _taken(keys);
      keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'r2', keysWanted: 3, keysLeft: 0));
      await Future<void>.delayed(Duration.zero);
      final before = certifier.calls.length;
      final first = keys.certifyMore(source: _src, project: 'demo', run: 'r2', release: _rel(tasks: 3));
      final second = keys.certifyMore(source: _src, project: 'demo', run: 'r2', release: _rel(tasks: 3));
      await Future.wait([first, second]);
      expect(certifier.calls.length - before, 1, reason: 'the second press came while the first was out');
    });

    test('keeps its release when the window refuses, and says the window\'s words', () async {
      final certifier = FakeKeyCertifier()..refuses = StateError('no key can be made');
      final keys = _keys(certifier);
      _taken(keys);
      await Future<void>.delayed(Duration.zero);
      expect(keys.planOf(_src, 'demo', 'r2')?.refusal, contains('no key can be made'), reason: 'the refusal is shown');
      expect(keys.planOf(_src, 'demo', 'r2')?.until, _end, reason: 'the release stands with its end');
    });

    // Harm: after a refused release Needs you says the story started all the tasks released, though none was.
    test('counts a release the window refused as none released', () async {
      final certifier = FakeKeyCertifier()..refuses = StateError('no key can be made');
      final keys = _keys(certifier);
      _taken(keys);
      await Future<void>.delayed(Duration.zero);
      expect(keys.planOf(_src, 'demo', 'r2')?.release, isNotNull, reason: 'the refused release is kept for the press');
      expect(
        releaseNeedOf(keys, _src, 'demo', 'r2', 'NO_CERTIFIED_KEY'),
        ReleaseNeed.nothing,
        reason: 'the window released nothing, so nothing is released for this story yet',
      );
    });
  });

  // Prevents a plan that lacks keys from running on as though it had them, or a number alone from certifying.
  group('a plan whose keys left fall below its keys wanted', () {
    test('waits, and Certify more calls once with the target and the kept end', () async {
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      _taken(keys);
      await Future<void>.delayed(Duration.zero);
      keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'r2', keysWanted: 3, keysLeft: 1));
      expect(keys.waiting(_src, 'demo', 'r2'), isTrue, reason: 'fewer keys are left than wanted');
      await keys.certifyMore(
        source: _src,
        project: 'demo',
        run: 'r2',
        release: _rel(tasks: 3, until: keys.endOf(_src, 'demo', 'r2')),
      );
      expect(certifier.calls, hasLength(2), reason: 'the release and the press of Certify more, nothing else');
      expect(certifier.calls.last.count, 3, reason: 'the tasks of the release handed');
      expect(certifier.calls.last.until, _end, reason: 'the kept end stands');
    });

    test('is not waiting where the planner could not read the keys left', () {
      final keys = _keys(FakeKeyCertifier());
      keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'r2', keysWanted: 3));
      expect(keys.waiting(_src, 'demo', 'r2'), isFalse, reason: 'an unreadable number is neither none nor enough');
    });

    test('asks the end anew after a restart of the window and for an end that has passed', () async {
      final keys = _keys(FakeKeyCertifier());
      expect(keys.endOf(_src, 'demo', 'r2'), isNull, reason: 'a window that restarted keeps no end');
      final late = PlanKeys(
        FakeKeyCertifier(),
        machineOf: (_, _) => 'laptop',
        now: () => _end.add(const Duration(minutes: 1)),
      );
      late.released(source: _src, project: 'demo', story: 'ST1', release: _rel(), replaces: null);
      late.workSeen(_src, 'demo', 'ST1', 'r2');
      late.keysRead(_src, 'demo', const PlanRunKeys(run: 'r2', keysWanted: 1, keysLeft: 1));
      await Future<void>.delayed(Duration.zero);
      expect(late.endOf(_src, 'demo', 'r2'), isNull, reason: 'an end in the past is no end to keep');
    });
  });

  group('the latest end proposed', () {
    test('is now plus the minutes left, rounded up to the next quarter hour', () {
      expect(_keys(FakeKeyCertifier()).proposedEnd(50), DateTime(2030, 1, 15, 10, 0), reason: '9:07 and 50 minutes');
      expect(_keys(FakeKeyCertifier()).proposedEnd(8), DateTime(2030, 1, 15, 9, 15), reason: 'exact quarters stay');
    });

    test('is none where the minutes are not known', () {
      expect(_keys(FakeKeyCertifier()).proposedEnd(null), isNull, reason: 'the person sets it');
    });

    // Harm: the person releases until an end the planner refuses, for a certificate that holds longer than a plan may.
    test('is never past 168 hours from now, less the minute until it arrives, however long the certificate holds', () {
      final certifier = FakeKeyCertifier()..latestEnd = _now.add(const Duration(days: 30));
      final keys = _keys(certifier);
      final latest = DateTime(2030, 1, 22, 9, 6);
      expect(keys.releaseEndProblem(latest), isNull);
      expect(
        keys.releaseEndProblem(latest.add(const Duration(minutes: 1))),
        'The latest end can be 2030-01-22 09:06 at most.',
      );
      expect(keys.proposedEnd(200 * 60), latest, reason: 'the end proposed keeps the bound too');
      certifier.latestEnd = _end;
      expect(keys.latestEnd(), _end, reason: 'an earlier end of the certificate stands');
    });

    test('refuses an end that is not later than now', () {
      final keys = _keys(FakeKeyCertifier());
      expect(keys.endProblem(_now), isNotNull, reason: 'the keys would hold for no time');
      expect(keys.endProblem(_end), isNull, reason: 'a later end is fine');
    });
  });

  testWidgets('the order wizard proposes the end, takes the person\'s own, and certifies it once the order is taken', (
    tester,
  ) async {
    final (source, board) = await _open(tester);
    final certifier = FakeKeyCertifier();
    final keys = _keys(certifier);
    final work = StoryWork(
      board,
      board.stories.single,
      'Implementing',
      press: null,
      agentChoices: FakeAgents(),
      keys: keys,
    );
    addTearDown(work.dispose);
    await tester.runAsync(work.load);
    expect(
      work.untilText,
      '2030-01-15 17:15',
      reason: '8 hours from now, as the 50 minutes left are too short for the readings and reworks after the building',
    );
    expect(work.canStart, isTrue, reason: 'the proposed end is a good one');
    work.setTasks('3');
    work.setUntil('2030-01-15 09:00');
    expect(work.canStart, isFalse, reason: 'an end not later than now is refused');
    work.setUntil('2030-01-15 18:30');
    expect(work.until, _end, reason: 'the typed end is read as local time');
    final started = await tester.runAsync(work.start);
    expect(started, isTrue, reason: 'the planner took the order');
    expect(certifier.calls, isEmpty, reason: 'nothing is certified before the planner names the plan');
    keys.workSeen(source, 'demo', 'ST1', 'r9');
    keys.keysRead(source, 'demo', const PlanRunKeys(run: 'r9', keysWanted: 1, keysLeft: 0));
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    expect(certifier.calls, hasLength(1), reason: 'one certify for the taken order');
    expect(certifier.calls.single.count, 3, reason: 'the most tasks the person typed');
    expect(certifier.calls.single.until, _end, reason: 'the chosen end is the keys\' end');
    await tester.runAsync(source.end);
  });

  group('the step Limits', () {
    Future<(MockPlanningSource, StoryWork, FakeKeyCertifier, PlanKeys)> opened(
      WidgetTester tester, {
      bool minutes = true,
    }) async {
      final (source, board) = await _open(tester, minutes: minutes);
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      final work = StoryWork(
        board,
        board.stories.single,
        'Implementing',
        press: null,
        agentChoices: FakeAgents(),
        keys: keys,
      );
      addTearDown(work.dispose);
      await tester.runAsync(work.load);
      return (source, work, certifier, keys);
    }

    // Harm: the window signs a number, an end or a repository the person never read.
    testWidgets('hands the window exactly the sentence the person read, though the planner later names more', (
      tester,
    ) async {
      final (source, work, certifier, keys) = await opened(tester);
      final read = work.release!;
      expect(read.sentence(), startsWith('Work on story “A story” may start at most '), reason: 'the story\'s words');
      expect(read.tasks, work.tasksProposed!.tasks, reason: 'the proposal stands until a number is typed');
      expect(await tester.runAsync(work.start), isTrue);
      keys.workSeen(source, 'demo', 'ST1', 'r9');
      keys.keysRead(
        source,
        'demo',
        const PlanRunKeys(
          run: 'r9',
          keysWanted: 99,
          keysLeft: 0,
          releaseRepositories: [
            ReleaseRepository(repository: 'repo', wanted: 50),
            ReleaseRepository(repository: 'further', wanted: 49),
          ],
        ),
      );
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      final release = certifier.calls.single.release;
      expect(
        (release.work, release.tasks, release.until, release.wholeProject),
        (read.work, read.tasks, read.until, read.wholeProject),
        reason: 'the values of the sentence, and the words before them',
      );
      expect(release.repositories, read.repositories, reason: 'and its repositories, no further one');
      expect(certifier.calls.single.count, read.tasks, reason: 'the count beside it equals it');
      await tester.runAsync(source.end);
    });

    testWidgets('names the one issue a start at it serves alone', (tester) async {
      final (source, board) = await _open(tester);
      final work = StoryWork(
        board,
        board.stories.single,
        'Implementing',
        press: null,
        agentChoices: FakeAgents(),
        keys: _keys(FakeKeyCertifier()),
        issues: const ['AA1'],
      );
      addTearDown(work.dispose);
      await tester.runAsync(work.load);
      expect(work.release!.work, 'issue AA1 “Issue AA1”', reason: 'the planner says the stock serves AA1 alone');
      await tester.runAsync(source.end);
    });

    testWidgets('proposes the number from the rounds until the person types one, from 1 to 1000', (tester) async {
      final (source, work, _, _) = await opened(tester);
      final before = work.tasksProposed!.tasks;
      work.setRounds('3');
      expect(work.tasksMost, greaterThan(before), reason: 'the proposal follows the rounds');
      work.setTasks('7');
      work.setRounds('1');
      expect(work.tasksMost, 7, reason: 'a typed number stands');
      work.setTasks('0');
      expect(work.untilProblem, contains('from 1 to 1000'));
      work.setTasks('1001');
      expect(work.untilProblem, contains('from 1 to 1000'));
      work.setTasks('1000');
      expect(work.untilProblem, isNull);
      await tester.runAsync(source.end);
    });

    // Harm: the person sets the limits without reading what they release, as the box goes while the number is wrong.
    testWidgets('keeps the box You release while the number typed is no number of tasks', (tester) async {
      final (source, work, _, _) = await opened(tester);
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
      await settle(tester);
      while (find.byKey(const Key('story-work-until-date')).evaluate().isEmpty) {
        await tester.tap(find.byKey(const Key('story-work-next')));
        await settle(tester);
      }
      await tester.enterText(find.byKey(const Key('story-work-tasks')), 'x');
      await settle(tester);
      final box = find.byKey(const Key('release-sentence'));
      expect(box, findsOneWidget, reason: 'the box stands while the number is wrong');
      final spans = <TextSpan>[];
      tester.widget<RichText>(find.descendant(of: box, matching: find.byType(RichText))).text.visitChildren((span) {
        if (span is TextSpan) spans.add(span);
        return true;
      });
      final placeholder = spans.singleWhere((span) => span.text == 'the number of tasks you set');
      expect(placeholder.style?.fontWeight, FontWeight.bold, reason: 'it stands out as a value does');
      await tester.runAsync(source.end);
    });

    // Harm: the window shortens a later end silently, so the person reads an end that does not hold.
    testWidgets('refuses an end later than the window\'s latest end, and any while it is not known', (tester) async {
      final (source, work, certifier, _) = await opened(tester);
      certifier.latestEnd = DateTime(2030, 1, 15, 12);
      work.setUntil('2030-01-15 18:30');
      expect(work.untilProblem, 'The latest end can be 2030-01-15 12:00 at most.');
      expect(work.canStart, isFalse);
      certifier.latestEnd = null;
      expect(work.untilProblem, 'This window does not know how long a release may hold, so nothing can be released.');
      certifier.latestEnd = DateTime(2030, 1, 16);
      expect(work.untilProblem, isNull);
      await tester.runAsync(source.end);
    });

    // Harm: the person releases 35 keys that no work ever needs.
    for (final (then, tasks) in [(null, 1), ('Reading', 36)]) {
      testWidgets('proposes $tasks for 7 issues where ${then ?? 'no reading'} follows', (tester) async {
        final of = _board();
        final story = (of['stories'] as List).single as Map<String, dynamic>;
        final issue = (story['issues'] as List).first as Map<String, dynamic>;
        story['issues'] = [
          for (var each = 1; each <= 7; each++) {...issue, 'id': 'AA$each'},
        ];
        ((of['work'] as List).single as Map<String, dynamic>)['then'] = then;
        final (source, board) = await _open(tester, of: of);
        final work = planningStoryWork(board, board.stories.single, 'Implementing', keys: _keys(FakeKeyCertifier()));
        addTearDown(work.dispose);
        await tester.runAsync(work.load);
        expect(work.tasksProposed!.tasks, tasks);
        expect(await tester.runAsync(work.start), isTrue);
        final sent = source.work.calls.where((call) => call.$1 == 'StartStoryWork').single.$2;
        expect(
          sent['readingRounds'],
          then == null ? isNull : 2,
          reason: 'rounds are sent only where a reading follows',
        );
        await tester.runAsync(source.end);
      });
    }

    // Harm: a story without an estimate cannot be started before the person works out an end.
    testWidgets('proposes an end 8 hours from now where the story has no minutes left', (tester) async {
      final (source, work, _, _) = await opened(tester, minutes: false);
      expect(work.untilText, '2030-01-15 17:15', reason: '9:07 and 8 hours, to the quarter hour');
      expect(work.canStart, isTrue);
      await tester.runAsync(source.end);
    });

    // Harm: the step says 8 hours from now beside an end the latest end of a release cut, or says nothing where none did.
    test('an end is cut only where the latest end comes first, on a clock that goes on', () {
      var now = _now;
      final certifier = FakeKeyCertifier()..latestEnd = _now.add(const Duration(days: 3));
      final keys = PlanKeys(
        certifier,
        machineOf: (_, _) => 'laptop',
        now: () => now = now.add(const Duration(milliseconds: 1)),
      );
      expect(keys.endCut(480), isFalse);
      certifier.latestEnd = _now.add(const Duration(hours: 7));
      expect(keys.endCut(480), isTrue);
    });

    // Harm: the person sets the limits without reading what they release, as the box stands only once an end does.
    testWidgets('keeps the box You release while no end is typed, and does not go on', (tester) async {
      final (source, work, _, _) = await opened(tester);
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
      await settle(tester);
      await nextUntil(tester, find.byKey(const Key('story-work-until-date')));
      await tester.enterText(find.byKey(const Key('story-work-until-date')), '');
      await settle(tester);
      expect(
        tester.widget<FilledButton>(find.byKey(const Key('story-work-next'))).onPressed,
        isNull,
        reason: 'Next waits for an end',
      );
      expect(
        find.descendant(
          of: find.byKey(const Key('release-sentence')),
          matching: find.textContaining('a latest end you set', findRichText: true),
        ),
        findsOneWidget,
        reason: 'the box You release stands without an end',
      );
      await tester.runAsync(source.end);
    });

    // Harm: the end released is another one than the field shows, as 12:99 rolled over to 13:39.
    test('takes no time of day that does not exist', () {
      expect(planEndFrom('2030-01-15 12:59'), DateTime(2030, 1, 15, 12, 59));
      expect(planEndFrom('2030-01-15 12:99'), isNull);
    });

    // Harm: the calendar crashes on a date beyond its last day, or what is chosen in it is not what is released.
    testWidgets('releases the date chosen from the calendar, opened from a date beyond its last day', (tester) async {
      final (source, work, _, _) = await opened(tester);
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
      await settle(tester);
      await nextUntil(tester, find.byKey(const Key('story-work-until-date')));
      await enterEnd(tester, 'story-work-until', '2999-01-01 18:30');
      await tester.tap(find.byKey(const Key('story-work-until-date-choose')));
      await settle(tester);
      await tester.tap(find.text('OK'));
      await settle(tester);
      final date = tester.widget<TextField>(find.byKey(const Key('story-work-until-date'))).controller!.text;
      expect(date, isNot('2999-01-01'), reason: 'the calendar offers its last day instead');
      expect(work.untilText, '$date 18:30');
      await tester.runAsync(source.end);
    });
  });

  testWidgets('a press of With you or an assistant certifies one key for the start the planner draws', (tester) async {
    final (source, board) = await _open(tester);
    final certifier = FakeKeyCertifier();
    final keys = _keys(certifier);
    final work = planningStoryWork(board, board.stories.single, 'Implementing');
    addTearDown(work.dispose);
    await tester.runAsync(work.load);
    final order = work.proposal!.repositories.length; // the proposal is whole
    expect(order, 1, reason: 'one repository is proposed');
    final press = keys.pressing(runLength: (_) => const Duration(hours: 2));
    await tester.runAsync(work.start);
    final task = work.tasks.first.order;
    await tester.runAsync(() => press(source, 'demo', '', task));
    expect(certifier.calls, hasLength(1), reason: 'an assistant belongs to no run and draws its own key');
    expect(certifier.calls.single.purpose, 'planner/press/${task.offer}', reason: 'the stock is the offer\'s alone');
    expect(certifier.calls.single.count, 1, reason: 'one key for one start');
    expect(certifier.calls.single.until, _now.add(const Duration(hours: 2)), reason: 'now plus the run length');
    certifier.refuses = StateError('no key');
    final refused = await tester.runAsync<Object?>(() async {
      try {
        await press(source, 'demo', '', task);
        return null;
      } on PlanningRefusal catch (refusal) {
        return refusal;
      }
    });
    expect(refused.toString(), contains('Not certified'), reason: 'the press is shown as not certified');
    await tester.runAsync(source.end);
  });

  test(
    'a pressed start is released for the key project.yml gives its repository, never for the name at the forge',
    () async {
      final certifier = FakeKeyCertifier();
      final press = _keys(certifier).pressing(runLength: (_) => const Duration(hours: 2));
      PlanningStartTask order(String? key) => PlanningStartTask.fromJson({
        ...servedStart('author'),
        'offer': servedOffer(1),
        'repository': 'cart',
        'repositoryKey': ?key,
        'issues': ['PR1'],
        'agent': 'codex',
        'model': 'main-model',
        'mode': 'AGENT',
        'prompt': 'Build.',
      });
      await press(_src, 'demo', 'ST1', order('shop'));
      expect(certifier.calls.single.release.repositories, ['shop'], reason: 'the name Porelo compares the start by');
      await expectLater(
        press(_src, 'demo', 'ST1', order(null)),
        throwsA(isA<PlanningRefusal>()),
        reason: 'a repository Porelo does not know is never asked for by its name at the forge',
      );
      expect(certifier.calls, hasLength(1), reason: 'and nothing is certified for it');
    },
  );

  // Harm: a key the window can never certify is offered again, or one the person declined is not.
  for (final (failure, name, todo) in [
    (BlockCertifyFailure.tooLong, PlanningRefusal.neverCertified, 'task.certificate_days'),
    (BlockCertifyFailure.wrongUse, PlanningRefusal.neverCertified, 'Start it again'),
    (BlockCertifyFailure.declined, 'NotCertified', 'The window\'s words.'),
  ]) {
    test('a press refused as ${failure.name} is named $name and says what to do', () async {
      final certifier = FakeKeyCertifier()
        ..refuses = BlockCertifyRefused(failure, failure.name, 'The window\'s words.');
      final order = PlanningStartTask.fromJson({
        ...servedStart('author'),
        'offer': servedOffer(1),
        'repository': 'cart',
        'repositoryKey': 'shop',
        'issues': ['PR1'],
        'agent': 'codex',
        'model': 'main-model',
        'mode': 'AGENT',
        'prompt': 'Build.',
      });
      final press = _keys(certifier).pressing(runLength: (_) => const Duration(hours: 2));
      await expectLater(
        press(_src, 'demo', 'ST1', order),
        throwsA(
          isA<PlanningRefusal>()
              .having((refusal) => refusal.name, 'name', name)
              .having(
                (refusal) => refusal.description,
                'words',
                allOf(contains('The window\'s words.'), contains(todo)),
              ),
        ),
      );
    });
  }

  testWidgets('a waiting run says so and offers its release, which asks the end again after a restart', (tester) async {
    final (source, board) = await _open(tester);
    final certifier = FakeKeyCertifier();
    final keys = _keys(certifier);
    board.runs.keys = keys;
    keys.keysRead(
      source,
      'demo',
      const PlanRunKeys(
        run: 'r2',
        keysWanted: 3,
        keysLeft: 1,
        releaseRepositories: [ReleaseRepository(repository: 'repo', wanted: 3, left: 1)],
        wholeProject: false,
      ),
    );
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanKeysNotice(board: board, run: 'r2', story: board.stories.single),
        ),
      ),
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('plan-keys-waiting'))).data,
      'nothing is released for this story yet',
      reason: 'no release was seen for the run',
    );
    expect(
      tester.widget<Text>(find.byKey(const Key('plan-release-sentence'))).data,
      'Work on story “A story” may start at most 3 tasks until …, in repo.',
      reason: 'the sentence beside the button, its end still to be asked',
    );
    await tester.tap(find.byKey(const Key('plan-certify-more')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('plan-keys-end')), findsOneWidget, reason: 'no end is kept, so it is asked');
    await tester.enterText(find.byKey(const Key('plan-keys-end')), '2030-01-16 12:00');
    await tester.pump();
    await tester.tap(find.byKey(const Key('plan-keys-certify')));
    await tester.pumpAndSettle();
    expect(certifier.calls, hasLength(1), reason: 'one call for one press');
    expect(certifier.calls.single.count, 3, reason: 'the tasks the sentence said');
    expect(certifier.calls.single.release.repositories, ['repo'], reason: 'and its repository');
    await tester.runAsync(source.end);
  });

  // Prevents a line of keys and stocks from standing on after the release ended.
  testWidgets('a release that ended leaves no line behind', (tester) async {
    final (source, board) = await _open(tester);
    final keys = _keys(FakeKeyCertifier());
    board.runs.keys = keys;
    _taken(keys, source: source);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanKeysNotice(board: board, run: 'r2', story: board.stories.single),
        ),
      ),
    );
    await tester.pump();
    expect(find.byKey(const Key('plan-keys-certified')), findsNothing, reason: 'the line after it ended goes');
    expect(find.byKey(const Key('plan-keys-certifying')), findsNothing, reason: 'nothing is under way');
    await tester.runAsync(source.end);
  });

  testWidgets('a refusal of the window is shown beside the plan', (tester) async {
    final (source, board) = await _open(tester);
    final certifier = FakeKeyCertifier()..refuses = StateError('the window cannot make keys');
    final keys = _keys(certifier);
    board.runs.keys = keys;
    _taken(keys, source: source);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanKeysNotice(board: board, run: 'r2', story: board.stories.single),
        ),
      ),
    );
    await tester.pump();
    expect(find.byKey(const Key('plan-keys-refusal')), findsOneWidget, reason: 'the person sees the refusal');
    expect(find.textContaining('the window cannot make keys'), findsOneWidget, reason: 'in the window\'s words');
    await tester.runAsync(source.end);
  });

  // Prevents a window's certify from being asked for no keys, which it refuses as wrong use.
  test('asks the window for no keys where the release names no task', () async {
    final certifier = FakeKeyCertifier();
    final keys = _keys(certifier);
    _taken(keys, wanted: 0, tasks: 0);
    await Future<void>.delayed(Duration.zero);
    expect(certifier.calls, isEmpty, reason: 'a count below one is wrong use, so nothing is asked');
    expect(keys.planOf(_src, 'demo', 'r2')?.refusal, isNull, reason: 'nothing to make is no refusal');
  });

  group('over the window\'s certify', () {
    test('tops the plan\'s stock up to the target once and makes nothing for the same target again', () async {
      final stock = FakeKeyStock();
      final host = FakeBlockHost()..certifying = stock.certify;
      final keys = _keys(BlockKeyCertifier(host, silence: _silence), machine: 'm1');
      _taken(keys);
      await Future<void>.delayed(Duration.zero);
      expect(stock.held('m1', 'demo', 'planner/r2'), 4, reason: 'the four tasks released');
      await keys.certifyMore(source: _src, project: 'demo', run: 'r2', release: _rel(tasks: 3));
      expect(stock.held('m1', 'demo', 'planner/r2'), 4, reason: 'the same count again makes nothing');
      expect(keys.planOf(_src, 'demo', 'r2')?.refusal, isNull, reason: 'the window made the keys');
    });

    // Prevents a person from being left without a word of how far the window's certify got, or of what it made.
    test('follows the window\'s progress key by key and keeps what it made', () async {
      final stock = FakeKeyStock();
      final host = FakeBlockHost()..certifying = stock.certify;
      final keys = _keys(BlockKeyCertifier(host, silence: _silence), machine: 'm1');
      final seen = <String>[];
      keys.addListener(() {
        final plan = keys.planOf(_src, 'demo', 'r2');
        if (plan?.progress case (final done, final count)) seen.add('$done of $count');
      });
      _taken(keys);
      await Future<void>.delayed(Duration.zero);
      await pumpEventQueue();
      expect(seen.toSet().toList(), ['1 of 4', '2 of 4', '3 of 4', '4 of 4'], reason: 'each step the window said');
      final plan = keys.planOf(_src, 'demo', 'r2')!;
      expect([plan.certified?.made, plan.certified?.count], [4, 4], reason: 'what the window made, and its stock');
      expect(plan.progress, isNull, reason: 'no certify is out');
    });

    test('says the window\'s own words where the person declined', () async {
      final stock = FakeKeyStock()..refusing = BlockCertifyFailure.declined;
      final host = FakeBlockHost()..certifying = stock.certify;
      final keys = _keys(BlockKeyCertifier(host, silence: _silence), machine: 'm1');
      _taken(keys);
      await Future<void>.delayed(Duration.zero);
      expect(
        keys.planOf(_src, 'demo', 'r2')?.refusal,
        'The person did not certify the keys.',
        reason: 'the window\'s words',
      );
    });

    test('refuses a project no machine carries, before the window is asked', () async {
      final host = FakeBlockHost();
      final keys = _keys(BlockKeyCertifier(host, silence: _silence), machine: null);
      _taken(keys);
      await Future<void>.delayed(Duration.zero);
      expect(keys.planOf(_src, 'demo', 'r2')?.refusal, contains('knows no machine that carries demo'), reason: 'said');
    });

    Future<void> standing(PlanKeys keys) => keys.certifyTasks(
      source: _src,
      project: 'demo',
      tasks: const ['build', 'build-2'],
      until: _end,
      wanted: () => true,
    );

    // Harm: the window is asked for a task of another machine or project, or for a shorter time than the person chose.
    test('asks for each standing task by its machine, its project and its container', () async {
      final host = FakeBlockHost()..certifyingTask = (_, _) async {};
      await standing(_keys(BlockKeyCertifier(host, silence: _silence), machine: 'm1'));
      expect(host.certifiedTasks, [
        for (final name in ['build', 'build-2']) (BlockTask(machine: 'm1', project: 'demo', name: name), _end),
      ], reason: 'both tasks, in their order, until the end chosen');
    });

    // Harm: the person is told that nothing started and not why, or the form waits for the window for good.
    test('says which standing task was not certified and why', () async {
      Future<String> refusal(
        FakeBlockHost host, {
        String? machine = 'm1',
        Duration Function() silence = _silence,
      }) async {
        try {
          await standing(_keys(BlockKeyCertifier(host, silence: silence), machine: machine));
        } on PlanningRefusal catch (refused) {
          return planningFailureWords(refused);
        }
        return 'certified';
      }

      expect(
        await refusal(
          FakeBlockHost()
            ..certifyingTask = (task, _) async {
              if (task.name == 'build-2') throw const BlockRefusal('TooLong', 'The end is too late.');
            },
        ),
        'Task build-2 was not certified: The end is too late.',
        reason: 'the window\'s words',
      );
      expect(
        await refusal(FakeBlockHost()),
        startsWith('Task build was not certified: This window does not offer'),
        reason: 'a window that certifies no standing task',
      );
      expect(
        await refusal(FakeBlockHost(), machine: null),
        contains('knows no machine that carries demo'),
        reason: 'no machine',
      );
      expect(
        await refusal(
          FakeBlockHost()..certifyingTask = (_, _) => Completer<void>().future,
          silence: () => const Duration(milliseconds: 20),
        ),
        contains('did not answer'),
        reason: 'no answer in time',
      );
    });

    // Harm: a window that never ends its certify leaves Certify more off for good.
    test('counts a window that sends no step in time as not having answered, and lets the person try again', () async {
      final host = FakeBlockHost();
      final keys = _keys(BlockKeyCertifier(host, silence: () => const Duration(milliseconds: 20)), machine: 'm1');
      host.certifying = (machine, project, purpose, count, until, release) =>
          StreamController<BlockCertifyEvent>().stream;
      _taken(keys);
      await Future<void>.delayed(const Duration(milliseconds: 200));
      final plan = keys.planOf(_src, 'demo', 'r2')!;
      expect(plan.certifying, isFalse, reason: 'the certify is no longer out');
      expect(plan.refusal, contains('did not answer'), reason: 'the person is told');
      final stock = FakeKeyStock();
      host.certifying = stock.certify;
      await keys.certifyMore(source: _src, project: 'demo', run: 'r2', release: _rel(tasks: 3));
      expect(stock.held('m1', 'demo', 'planner/r2'), 3, reason: 'certifying again is possible');
      expect(plan.refusal, isNull, reason: 'the answer clears the refusal');
    });
  });

  // Prevents an unread number from being taken for none, which would show a plan as short of keys or as fine.
  test('reads each run\'s keys from the project\'s work, an unreadable number as unread', () {
    final read = ProjectWorkReply.fromJson(
      wholeProjectWork({
        'runs': [
          {'story': 'ST1', 'run': 'r1', 'keysWanted': 2, 'keysLeft': 0},
          {'story': 'ST2', 'run': 'r2', 'keysWanted': 1},
          {'story': 'ST3', 'run': 'r3', 'keysWanted': -1, 'keysLeft': -2},
        ],
      }),
    ).keys;
    expect(read.map((each) => each.run), ['r1', 'r2', 'r3']);
    expect([read[0].keysWanted, read[0].keysLeft], [2, 0], reason: 'no keys left is a number');
    expect(read[1].keysLeft, isNull, reason: 'an absent number is unread');
    expect([read[2].keysWanted, read[2].keysLeft], [null, null], reason: 'a bad number is unread');
    expect(read[0].waiting, isTrue, reason: 'fewer left than wanted');
    expect(read[1].waiting, isFalse, reason: 'with none left unread the plan does not wait');
  });

  group('an issue whose offer found no certified key left', () {
    Map<String, dynamic> served(String reason) {
      final data = _board();
      final story = (data['stories'] as List).single as Map<String, dynamic>;
      story['work'] = {
        'run': 'r2',
        'atWork': false,
        'tasks': <Map<String, dynamic>>[],
        'issues': [
          {
            'issue': 'AA1',
            'rounds': 0,
            'roundsMost': 2,
            'atWork': false,
            'needsYou': true,
            'readingStopped': false,
            'findings': <Map<String, dynamic>>[],
            'reason': reason,
          },
        ],
      };
      return data;
    }

    // Prevents a plan that waits for a key nobody certifies from showing the person nothing to do about it.
    testWidgets('the Needs you row says no key is left and Certify more certifies the stock of its plan', (
      tester,
    ) async {
      final source = MockPlanningSource()..boards['demo'] = served('NO_CERTIFIED_KEY');
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      addTearDown(() async {
        board.dispose();
        await tester.runAsync(source.end);
      });
      final certifier = FakeKeyCertifier();
      final keys = board.runs.keys = _keys(certifier);
      keys.keysRead(source, 'demo', _waitingRead);
      final row = board.runs.storyAttention(board.stories.single).firstWhere((row) => row.issue != null);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(
              child: StoryWorkAttentionView(row: row, resolved: false, machine: 'local'),
            ),
          ),
        ),
      );

      expect(find.text('nothing is released for this story yet'), findsOneWidget, reason: 'no release was seen for it');
      await tester.tap(find.byKey(const Key('plan-certify-more')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('plan-keys-end')), '2030-01-16 12:00');
      await tester.pump();
      await tester.tap(find.byKey(const Key('plan-keys-certify')));
      await tester.pumpAndSettle();
      expect(certifier.calls, hasLength(1), reason: 'Certify more certifies for the plan');
      expect(certifier.calls.single.purpose, 'planner/r2', reason: 'the stock of the issue\'s own run');
    });

    // Harm: the person releases the issue's repository by the name the board shows, which Porelo knows as another
    // repository or not at all, so the work never starts.
    testWidgets('a missing repository is released by the name the planner answers, never by the issue\'s', (
      tester,
    ) async {
      final data = served('NOT_RELEASED');
      for (final story in (data['stories'] as List).cast<Map<String, dynamic>>()) {
        for (final issue in (story['issues'] as List).cast<Map<String, dynamic>>()) {
          issue['repository'] = 'porelo';
        }
      }
      data['repositories'] = ['porelo'];
      final source = MockPlanningSource()..boards['demo'] = data;
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      final keys = board.runs.keys = _keys(FakeKeyCertifier());
      final detail = ItemDetail(board, 'ST1', 'AA1');
      addTearDown(() async {
        detail.dispose();
        board.dispose();
        await tester.runAsync(source.end);
      });
      final row = board.runs.storyAttention(board.stories.single).firstWhere((row) => row.issue != null);
      final views = {
        'the row': StoryWorkAttentionView(row: row, resolved: false, machine: 'local'),
        'the issue page': ListenableBuilder(
          listenable: detail,
          builder: (_, _) => BoardIssueView(
            detail: detail,
            onStory: (_) {},
            onIssue: (_) {},
            places: runPlaces(detail.board),
            openLink: (_) async {},
          ),
        ),
      };
      for (final MapEntry(key: where, value: view) in views.entries) {
        keys.keysRead(
          source,
          'demo',
          const PlanRunKeys(
            run: 'r2',
            keysWanted: 3,
            keysLeft: 3,
            releaseRepositories: [
              ReleaseRepository(repository: 'core', wanted: 2, left: 0),
              ReleaseRepository(repository: 'frontend', wanted: 1, left: 1),
            ],
            wholeProject: false,
          ),
        );
        await tester.pumpWidget(
          MaterialApp(
            home: Scaffold(body: SingleChildScrollView(child: view)),
          ),
        );
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
        await tester.pump();
        expect(find.textContaining('core is not released for this story'), findsOneWidget, reason: where);
        expect(find.widgetWithText(TextButton, 'Release core'), findsOneWidget, reason: where);
        expect(find.text('Release porelo'), findsNothing, reason: where);

        keys.keysRead(
          source,
          'demo',
          const PlanRunKeys(
            run: 'r2',
            keysWanted: 3,
            keysLeft: 3,
            releaseRepositories: [
              ReleaseRepository(repository: 'core', wanted: 2, left: 0),
              ReleaseRepository(repository: 'frontend', wanted: 1, left: 0),
            ],
            wholeProject: false,
          ),
        );
        await tester.pump();
        expect(find.widgetWithText(TextButton, 'Release'), findsOneWidget, reason: '$where: the whole list');
        expect(find.textContaining('in core and frontend'), findsOneWidget, reason: '$where: the whole list');
      }
    });

    // Prevents a result that waits for forge access from offering a key nobody needs.
    testWidgets('a result that waits for the forge is said in one sentence with no Certify more', (tester) async {
      final source = MockPlanningSource()..boards['demo'] = served('RESULT_WAITS');
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      addTearDown(() async {
        board.dispose();
        await tester.runAsync(source.end);
      });
      board.runs.keys = _keys(FakeKeyCertifier());
      final row = board.runs.storyAttention(board.stories.single).firstWhere((row) => row.issue != null);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(
              child: StoryWorkAttentionView(row: row, resolved: false, machine: 'local'),
            ),
          ),
        ),
      );

      expect(
        find.text('its result waits until the planner may reach the forge'),
        findsOneWidget,
        reason: 'the reason in one plain sentence',
      );
      expect(find.byKey(const Key('plan-certify-more')), findsNothing, reason: 'a key does not help here');
    });

    // Harm: a person told that all released tasks started, where the window's end cut off the signing.
    testWidgets('the row says all released tasks started only once a release was seen for the run', (tester) async {
      final source = MockPlanningSource()..boards['demo'] = served('NO_CERTIFIED_KEY');
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      addTearDown(() async {
        board.dispose();
        await tester.runAsync(source.end);
      });
      final keys = board.runs.keys = _keys(FakeKeyCertifier());
      keys.keysRead(
        source,
        'demo',
        PlanRunKeys(
          run: 'r2',
          keysWanted: 3,
          keysLeft: 0,
          releaseRepositories: const [ReleaseRepository(repository: 'repo', wanted: 3, left: 0)],
          wholeProject: false,
          lastReleaseEnd: DateTime.utc(2030, 1, 15, 8),
        ),
      );
      final row = board.runs.storyAttention(board.stories.single).firstWhere((row) => row.issue != null);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: StoryWorkAttentionView(row: row, resolved: false, machine: 'local'),
          ),
        ),
      );
      expect(find.text('this story has started all the tasks you released'), findsOneWidget);
      expect(
        find.text('Agents may start 3 more tasks, 3 in all, until …, in repo.'),
        findsOneWidget,
        reason: 'the sentence with more, beside the button',
      );
      expect(find.widgetWithText(TextButton, 'Release'), findsOneWidget);
    });

    // Prevents the issue's own page from showing the person nothing of why its work stands.
    testWidgets('the issue page says no key is left and shows Certify more for its plan', (tester) async {
      final source = MockPlanningSource()..boards['demo'] = served('NO_CERTIFIED_KEY');
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      board.runs.keys = _keys(FakeKeyCertifier())..keysRead(source, 'demo', _waitingRead);
      final detail = ItemDetail(board, 'ST1', 'AA1');
      addTearDown(() async {
        detail.dispose();
        board.dispose();
        await tester.runAsync(source.end);
      });
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(
              child: ListenableBuilder(
                listenable: detail,
                builder: (_, _) => BoardIssueView(
                  detail: detail,
                  onStory: (_) {},
                  onIssue: (_) {},
                  places: runPlaces(detail.board),
                  openLink: (_) async {},
                ),
              ),
            ),
          ),
        ),
      );
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump();

      expect(
        find.byKey(const Key('planning-attention-reason AA1')),
        findsOneWidget,
        reason: 'the reason in words on the issue',
      );
      expect(find.byKey(const Key('plan-certify-more')), findsOneWidget, reason: 'Certify more for its plan');
    });

    testWidgets('the issue page says a result that waits for the forge, with no Certify more', (tester) async {
      final source = MockPlanningSource()..boards['demo'] = served('RESULT_WAITS');
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      board.runs.keys = _keys(FakeKeyCertifier())..keysRead(source, 'demo', _waitingRead);
      final detail = ItemDetail(board, 'ST1', 'AA1');
      addTearDown(() async {
        detail.dispose();
        board.dispose();
        await tester.runAsync(source.end);
      });
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(
              child: ListenableBuilder(
                listenable: detail,
                builder: (_, _) => BoardIssueView(
                  detail: detail,
                  onStory: (_) {},
                  onIssue: (_) {},
                  places: runPlaces(detail.board),
                  openLink: (_) async {},
                ),
              ),
            ),
          ),
        ),
      );
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump();

      final reason = find.byKey(const Key('planning-attention-reason AA1'));
      expect(reason, findsOneWidget, reason: 'the reason in words on the issue');
      expect(
        tester.widget<Text>(reason).data,
        contains('waits until the planner may reach the forge'),
        reason: 'it says why the result waits',
      );
      expect(find.byKey(const Key('plan-certify-more')), findsNothing, reason: 'no key is missing, so no Certify more');
    });

    // Prevents the same Certify more from proposing an end on the Needs you row and none on the issue's page.
    testWidgets('the issue page\'s Certify more proposes the end the story\'s minutes need, as the row does', (
      tester,
    ) async {
      final source = MockPlanningSource()..boards['demo'] = served('NO_CERTIFIED_KEY');
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      board.runs.keys = _keys(FakeKeyCertifier())..keysRead(source, 'demo', _waitingRead);
      final detail = ItemDetail(board, 'ST1', 'AA1');
      addTearDown(() async {
        detail.dispose();
        board.dispose();
        await tester.runAsync(source.end);
      });
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(
              child: ListenableBuilder(
                listenable: detail,
                builder: (_, _) => BoardIssueView(
                  detail: detail,
                  onStory: (_) {},
                  onIssue: (_) {},
                  places: runPlaces(detail.board),
                  openLink: (_) async {},
                ),
              ),
            ),
          ),
        ),
      );
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump();

      await tester.ensureVisible(find.byKey(const Key('plan-certify-more')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('plan-certify-more')));
      await tester.pumpAndSettle();

      expect(
        tester.widget<TextField>(find.byKey(const Key('plan-keys-end'))).controller!.text,
        '2030-01-15 10:00',
        reason: 'the 50 minutes left from now, to the quarter hour',
      );
    });

    // Prevents a button that can do nothing where the window certifies no keys.
    testWidgets('no Certify more is shown on the row or the issue page where the window certifies no keys', (
      tester,
    ) async {
      final source = MockPlanningSource()..boards['demo'] = served('NO_CERTIFIED_KEY');
      final board = ProjectBoard(source, 'demo')..runs.planner = source;
      await tester.runAsync(() => Future<void>.delayed(Duration.zero));
      final detail = ItemDetail(board, 'ST1', 'AA1');
      addTearDown(() async {
        detail.dispose();
        board.dispose();
        await tester.runAsync(source.end);
      });
      expect(board.runs.keys, isNull, reason: 'this window certifies no keys');
      final row = board.runs.storyAttention(board.stories.single).firstWhere((row) => row.issue != null);
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(
              child: Column(
                children: [
                  StoryWorkAttentionView(row: row, resolved: false, machine: 'local'),
                  ListenableBuilder(
                    listenable: detail,
                    builder: (_, _) => BoardIssueView(
                      detail: detail,
                      onStory: (_) {},
                      onIssue: (_) {},
                      places: runPlaces(detail.board),
                      openLink: (_) async {},
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      );
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pump();

      expect(find.text('it has started all the tasks you released'), findsWidgets, reason: 'the reason is still said');
      expect(find.byKey(const Key('plan-certify-more')), findsNothing, reason: 'there is nothing to certify with');
    });

    // Prevents the story page's lowercase list of causes from reading as a capitalized sentence among fragments.
    test('the reasons read as fragments in the list of causes of a story page', () {
      expect(const PlanningIssueAttention('AA1', reason: 'NO_CERTIFIED_KEY', needsYou: true).causes, [
        'it has started all the tasks you released',
        'it needs you',
      ]);
      expect(const PlanningIssueAttention('AA1', reason: 'NOT_RELEASED', needsYou: true).causes, [
        'its repository is not released',
        'it needs you',
      ]);
      expect(const PlanningIssueAttention('AA1', reason: 'RESULT_WAITS', needsYou: true).causes, [
        'its result waits until the planner may reach the forge',
        'it needs you',
      ]);
    });
  });
}

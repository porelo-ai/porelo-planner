import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/block_key_certifier.dart';
import 'package:porelo_planning/src/planning.dart';

import 'support/story_work_support.dart';

final _now = DateTime(2030, 1, 15, 9, 7);
final _end = DateTime(2030, 1, 15, 18, 30);

/// The source every plan of these tests is planned on, unless a test says another.
final _src = MockPlanningSource();

PlanKeys _keys(KeyCertifier certifier, {String? machine = 'laptop'}) =>
    PlanKeys(certifier, machineOf: (_, _) => machine, now: () => _now);

Duration _silence() => const Duration(seconds: 5);

/// A release the planner took for ST1, whose next read names run [run] with [wanted] keys wanted.
void _taken(PlanKeys keys, {PlanningSource? source, String run = 'r2', int? wanted = 3, int reserve = 1}) {
  final on = source ?? _src;
  keys.released(source: on, project: 'demo', story: 'ST1', until: _end, reserve: reserve, replaces: null);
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
  'work': <dynamic>[],
  'faults': <dynamic>[],
  'stories': [
    {
      'id': 'ST1',
      'title': 'A story',
      'state': 'Backlog',
      'priority': 'High',
      'link': 'https://example.org/stories/ST1',
      'open': {
        'states': [
          {'name': 'Backlog', 'issues': 1},
        ],
        'blocked': 0,
        'sizes': [
          {'name': 'S', 'issues': 1},
        ],
        'unsized': 0,
        'left': 1,
        'minutes': 50,
        'unestimated': 0,
        'review': 0,
      },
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
        },
      ],
    },
  ],
  'revision': 'r1',
  'repositories': ['repo'],
};

Future<(MockPlanningSource, PlanningBoard)> _open(WidgetTester tester) async {
  final source = MockPlanningSource()..boards['demo'] = _board();
  final board = PlanningBoard(source, 'demo');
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
    test('certifies once for its run with the keys wanted plus the reserve, valid until the chosen end', () async {
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      _taken(keys);
      await Future<void>.delayed(Duration.zero);
      expect(certifier.calls, hasLength(1), reason: 'the release is certified once');
      expect(certifier.calls.single.purpose, 'planner/r2', reason: 'the stock is the plan alone, by its run');
      expect(certifier.calls.single.count, 4, reason: 'three keys wanted plus a reserve of one');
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

    test('waits for a keys wanted the planner could read, never taking an unread number for none', () async {
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      _taken(keys, wanted: null);
      await Future<void>.delayed(Duration.zero);
      expect(certifier.calls, isEmpty, reason: 'an unreadable number is not zero keys');
      keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'r2', keysWanted: 2, keysLeft: 0));
      await Future<void>.delayed(Duration.zero);
      expect(certifier.calls.map((call) => call.count), [3], reason: 'the number read later is certified once');
    });

    test('is not taken for the run it replaces', () async {
      final certifier = FakeKeyCertifier();
      final keys = _keys(certifier);
      keys.workSeen(_src, 'demo', 'ST1', 'r1');
      keys.keysRead(_src, 'demo', const PlanRunKeys(run: 'r1', keysWanted: 2, keysLeft: 2));
      keys.released(source: _src, project: 'demo', story: 'ST1', until: _end, reserve: 0, replaces: 'r1');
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
        keys.released(source: _src, project: 'demo', story: 'ST1', until: _end, reserve: 1, replaces: 'r1');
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
      keys.released(source: _src, project: 'demo', story: 'ST1', until: _end, reserve: 0, replaces: null);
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
      final first = keys.certifyMore(source: _src, project: 'demo', run: 'r2', until: _end);
      final second = keys.certifyMore(source: _src, project: 'demo', run: 'r2', until: _end);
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
      await keys.certifyMore(source: _src, project: 'demo', run: 'r2', until: keys.endOf(_src, 'demo', 'r2')!);
      expect(certifier.calls, hasLength(2), reason: 'the release and the press of Certify more, nothing else');
      expect(
        certifier.calls.last.count,
        4,
        reason: 'the target is the keys wanted plus the reserve, never a difference',
      );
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
      late.released(source: _src, project: 'demo', story: 'ST1', until: _end, reserve: 0, replaces: null);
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
    expect(work.untilText, '2030-01-15 10:00', reason: 'now plus the 50 minutes left, to the quarter hour');
    expect(work.canStart, isTrue, reason: 'the proposed end is a good one');
    work.setReserve('2');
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
    expect(certifier.calls.single.count, 3, reason: 'one key wanted plus the reserve of two');
    expect(certifier.calls.single.until, _end, reason: 'the chosen end is the keys\' end');
    await tester.runAsync(source.end);
  });

  testWidgets('a press of With you or a discussion certifies one key for the start the planner draws', (tester) async {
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
    expect(certifier.calls, hasLength(1), reason: 'a discussion belongs to no run and draws its own key');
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

  testWidgets('a waiting plan says so and offers Certify more, which asks the end again after a restart', (
    tester,
  ) async {
    final (source, board) = await _open(tester);
    final certifier = FakeKeyCertifier();
    final keys = _keys(certifier);
    board.keys = keys;
    keys.keysRead(source, 'demo', const PlanRunKeys(run: 'r2', keysWanted: 3, keysLeft: 1));
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanKeysNotice(board: board, run: 'r2', minutes: 50),
        ),
      ),
    );
    expect(find.byKey(const Key('plan-keys-waiting')), findsOneWidget, reason: 'the plan waits for keys');
    expect(find.textContaining('1 left of 3 wanted'), findsOneWidget, reason: 'it says how many of how many');
    await tester.tap(find.byKey(const Key('plan-keys-more')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('plan-keys-end')), findsOneWidget, reason: 'no end is kept, so it is asked');
    await tester.enterText(find.byKey(const Key('plan-keys-end')), '2099-01-01 12:00');
    await tester.pump();
    await tester.tap(find.byKey(const Key('plan-keys-certify')));
    await tester.pumpAndSettle();
    expect(certifier.calls, hasLength(1), reason: 'one call for one press');
    expect(certifier.calls.single.count, 3, reason: 'the target, with no reserve kept');
    await tester.runAsync(source.end);
  });

  // Prevents a person from not knowing how many keys a release made.
  testWidgets('a certify that ended says how many keys it made and how many the stock holds', (tester) async {
    final (source, board) = await _open(tester);
    final keys = _keys(FakeKeyCertifier());
    board.keys = keys;
    _taken(keys, source: source);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanKeysNotice(board: board, run: 'r2', minutes: 50),
        ),
      ),
    );
    await tester.pump();
    expect(
      tester.widget<Text>(find.byKey(const Key('plan-keys-certified'))).data,
      'Made 4 keys; the stock held 4 then',
      reason: 'the window\'s answer, in numbers',
    );
    await tester.runAsync(source.end);
  });

  testWidgets('a refusal of the window is shown beside the plan', (tester) async {
    final (source, board) = await _open(tester);
    final certifier = FakeKeyCertifier()..refuses = StateError('the window cannot make keys');
    final keys = _keys(certifier);
    board.keys = keys;
    _taken(keys, source: source);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanKeysNotice(board: board, run: 'r2', minutes: 50),
        ),
      ),
    );
    await tester.pump();
    expect(find.byKey(const Key('plan-keys-refusal')), findsOneWidget, reason: 'the person sees the refusal');
    expect(find.textContaining('the window cannot make keys'), findsOneWidget, reason: 'in the window\'s words');
    await tester.runAsync(source.end);
  });

  // Prevents a window's certify from being asked for no keys, which it refuses as wrong use.
  test('asks the window for no keys where no offer wants one and no reserve is kept', () async {
    final certifier = FakeKeyCertifier();
    final keys = _keys(certifier);
    _taken(keys, wanted: 0, reserve: 0);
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
      expect(stock.held('m1', 'demo', 'planner/r2'), 4, reason: 'three wanted plus one reserve');
      await keys.certifyMore(source: _src, project: 'demo', run: 'r2', until: _end);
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

    // Harm: a window that never ends its certify leaves Certify more off for good.
    test('counts a window that sends no step in time as not having answered, and lets the person try again', () async {
      final host = FakeBlockHost();
      final keys = _keys(BlockKeyCertifier(host, silence: () => const Duration(milliseconds: 20)), machine: 'm1');
      host.certifying = (machine, project, purpose, count, until) => StreamController<BlockCertifyEvent>().stream;
      _taken(keys);
      await Future<void>.delayed(const Duration(milliseconds: 200));
      final plan = keys.planOf(_src, 'demo', 'r2')!;
      expect(plan.certifying, isFalse, reason: 'the certify is no longer out');
      expect(plan.refusal, contains('did not answer'), reason: 'the person is told');
      final stock = FakeKeyStock();
      host.certifying = stock.certify;
      await keys.certifyMore(source: _src, project: 'demo', run: 'r2', until: _end);
      expect(stock.held('m1', 'demo', 'planner/r2'), 4, reason: 'certifying again is possible');
      expect(plan.refusal, isNull, reason: 'the answer clears the refusal');
    });
  });

  // Prevents an unread number from being taken for none, which would show a plan as short of keys or as fine.
  test('reads each run\'s keys from the project\'s work, an unreadable number as unread', () {
    final read = planRunKeysOf({
      'runs': [
        {'story': 'ST1', 'run': 'r1', 'keysWanted': 2, 'keysLeft': 0},
        {'story': 'ST2', 'run': 'r2', 'keysWanted': 1},
        {'story': 'ST3', 'run': 'r3', 'keysWanted': -1, 'keysLeft': 'many'},
        {'story': 'ST4', 'keysWanted': 1},
      ],
    });
    expect(read.map((each) => each.run), ['r1', 'r2', 'r3'], reason: 'a run without an id is left out');
    expect([read[0].keysWanted, read[0].keysLeft], [2, 0], reason: 'no keys left is a number');
    expect(read[1].keysLeft, isNull, reason: 'an absent number is unread');
    expect([read[2].keysWanted, read[2].keysLeft], [null, null], reason: 'a bad number is unread');
    expect(read[0].waiting, isTrue, reason: 'fewer left than wanted');
    expect(read[1].waiting, isFalse, reason: 'with none left unread the plan does not wait');
  });

  testWidgets('a board tells the keys what the source says of its runs at each read', (tester) async {
    final source = _KeysSource()..boards['demo'] = _board();
    final keys = _keys(FakeKeyCertifier());
    final board = PlanningBoard(source, 'demo')..keys = keys;
    addTearDown(() async {
      board.dispose();
      await tester.runAsync(source.end);
    });
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
    source.push('demo', _board()..['revision'] = 'r2');
    await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
    expect(keys.keysOf(source, 'demo', 'r2')?.keysWanted, 3, reason: 'the planner said three keys wanted');
    expect(keys.waiting(source, 'demo', 'r2'), isTrue, reason: 'one left of three wanted');
  });
}

/// A source that also tells a project's work.
class _KeysSource extends MockPlanningSource {
  _KeysSource() {
    projectWork['demo'] = {
      'runs': [
        {
          'story': 'ST1',
          'run': 'r2',
          'since': '2026-12-07T19:00:00Z',
          'tasks': <dynamic>[],
          'keysWanted': 3,
          'keysLeft': 1,
        },
      ],
      'needsYou': <dynamic>[],
    };
  }
}

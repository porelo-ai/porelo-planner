import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/block/block_place.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_service.dart';
import 'package:porelo_planning/src/planning.dart';

import 'support/own_planner.dart';

BlockMachine _machine(String id, {bool here = false, bool watched = true}) => BlockMachine(
  id: id,
  name: id,
  kind: here ? 'local' : 'host',
  isThisComputer: here,
  current: here,
  watched: watched,
  reached: watched,
  reach: '',
);

List<Map<String, Object?>> _rows(int first, [int second = 0]) => [
  {'name': 'demo', 'state': 'open', 'needsYou': first},
  {'name': 'other', 'state': 'open', 'needsYou': second},
  {'name': 'far', 'state': 'elsewhere', 'host': 'build'},
];

Future<void> _until(bool Function() done, [String what = 'the condition']) async {
  for (var wait = 0; wait < 200; wait++) {
    if (done()) return;
    await Future<void>.delayed(const Duration(milliseconds: 25));
  }
  fail('$what did not come within 5 s');
}

void main() {
  late PlannerPlace here;
  late FakeBlockHost host;
  final planners = <OwnPlanner>[];
  final disposables = <void Function()>[];

  setUp(() {
    here = PlannerPlace();
    host = FakeBlockHost();
  });

  tearDown(() async {
    for (final dispose in disposables) {
      dispose();
    }
    disposables.clear();
    host.dispose();
    for (final planner in planners) {
      await planner.server.close(force: true);
    }
    planners.clear();
  });

  Future<OwnPlanner> serving(Object? rows) async {
    final made = await OwnPlanner.start((method, path, _) {
      if (method == 'GET' && path == '/projects') return (HttpStatus.ok, jsonEncode(rows));
      return (HttpStatus.ok, jsonEncode({'revision': 'r1', 'stories': <Object>[]}));
    });
    planners.add(made);
    return made;
  }

  PlanningBlock block() {
    final local = LocalPlanner(
      service: PlannerService(run: UserService(UserService.missing).run, osRelease: () async => null),
      packagesChangedAt: () async => null,
      connect: here.connect,
      listPeriod: const Duration(milliseconds: 30),
      wait: const Duration(seconds: 5),
      poll: const Duration(milliseconds: 20),
      follow: const Duration(milliseconds: 40),
    );
    final made = PlanningBlock(host, client: local);
    disposables
      ..add(made.dispose)
      ..add(local.dispose);
    unawaited(local.reach());
    return made;
  }

  Map<String, (int?, String?)> rows(PlanningBlock block, String? machine) => {
    for (final entry in block.entries(machine).value) entry.id: (entry.count, entry.countWords),
  };

  // Harm: the rail shows planning at its top, where no machine's planner stands behind it, and none under a machine.
  test('answers Planning, Board, Open work and Plans under each watched machine and none for no machine', () async {
    here.serve(await serving(_rows(2, 3)));
    final remote = await serving(_rows(1));
    host.connecting = (machine, service) async => PlannerWay(remote);
    host.machines.value = [_machine('laptop', here: true), _machine('build'), _machine('asleep', watched: false)];
    final planning = block();

    await _until(() => rows(planning, 'laptop')['planning']?.$1 != null, 'this computer\'s count');
    await _until(() => rows(planning, 'build')['planning']?.$1 != null, 'the other machine\'s count');

    expect(rows(planning, 'laptop').keys, [
      'planning',
      'board',
      'openWork',
      'plans',
    ], reason: 'the four rows, in order');
    expect(rows(planning, 'laptop')['planning'], (5, '5 items need you'), reason: 'the sum of its rows');
    expect(rows(planning, 'build')['planning'], (1, '1 item needs you'), reason: 'its own planner\'s sum');
    expect(rows(planning, 'laptop')['board'], (5, '5 items need you'), reason: 'each of the rows carries it');
    expect(rows(planning, 'build')['openWork'], (1, '1 item needs you'), reason: 'Open work carries it as well');
    expect(planning.entries(null).value, isEmpty, reason: 'nothing of planning stands at the top of the tree');
    expect(planning.entries('asleep').value, isEmpty, reason: 'a machine that is not watched has none');
    expect(planning.entries('unknown').value, isEmpty, reason: 'a machine the window does not list has none');
  });

  // Harm: a planner that does not answer shows 0 needing the person, or hides the rows.
  test('shows the rows without a count for a machine whose planner does not answer', () async {
    here.serve(await serving(_rows(2)));
    host.connecting = (machine, service) async =>
        throw const BlockConnectRefused(BlockConnectFailure.unreachable, 'unreachable', 'The machine does not answer.');
    host.machines.value = [_machine('laptop', here: true), _machine('build')];
    final planning = block();

    await _until(() => rows(planning, 'laptop')['planning']?.$1 != null, 'this computer\'s count');
    await Future<void>.delayed(const Duration(milliseconds: 200));

    expect(rows(planning, 'build').keys, [
      'planning',
      'board',
      'openWork',
      'plans',
    ], reason: 'the rows stand all the same');
    expect(rows(planning, 'build')['planning'], (null, null), reason: 'unknown is no count, never 0');
  });

  // Harm: a count that stays as it was when the person's items change at the planner.
  test('follows the machine\'s planner when its list is read again', () async {
    final served = await serving(_rows(2));
    here.serve(served);
    host.machines.value = [_machine('laptop', here: true)];
    final planning = block();
    await _until(() => rows(planning, 'laptop')['planning']?.$1 == 2, 'the first count');

    served.answer = (method, path, _) => (HttpStatus.ok, jsonEncode(_rows(7)));
    (planning.client as LocalPlanner).projectList.renew();
    await _until(() => rows(planning, 'laptop')['planning']?.$1 == 7, 'the new count');

    expect(rows(planning, 'laptop')['planning'], (7, '7 items need you'), reason: 'the words follow the count');
  });

  // Harm: two rows of one machine with one place, of which the window leaves the second out.
  test('no two rows of one machine share a place, the story row included', () async {
    here.serve(await serving(_rows(2)));
    final remote = await serving(_rows(1));
    host.connecting = (machine, service) async => PlannerWay(remote);
    host.machines.value = [_machine('laptop', here: true), _machine('build')];
    final planning = block();
    for (final view in PlanningView.values) {
      host.go(
        BlockPlace(
          place: planningPlaceWritten(PlanningPlace(project: 'demo', story: 'ST1', view: view)),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 100));

      for (final machine in ['laptop', 'build']) {
        final places = [for (final entry in planning.entries(machine).value) entry.place];
        expect(places.toSet(), hasLength(places.length), reason: '$machine under $view: $places');
      }
      expect(
        planning.entries('laptop').value.map((entry) => entry.id),
        contains('story'),
        reason: 'the open story has its row on this computer, so the check covers it',
      );
    }
  });

  // Harm: the window keeps a way to another machine's planner that nothing reads any more.
  group('the way to another machine\'s planner', () {
    late List<PlannerWay> ways;
    PlannerWay made(PlannerWay way) {
      ways.add(way);
      return way;
    }

    Future<void> counting(OwnPlanner remote) async {
      ways = [];
      host.connecting = (machine, service) async => made(PlannerWay(remote));
    }

    test('is let go when the machine leaves the watched list', () async {
      here.serve(await serving(_rows(2)));
      await counting(await serving(_rows(1)));
      host.machines.value = [_machine('laptop', here: true), _machine('build')];
      final planning = block();
      await _until(() => rows(planning, 'build')['planning']?.$1 != null, 'the other machine\'s count');

      host.machines.value = [_machine('laptop', here: true), _machine('build', watched: false)];

      await _until(() => ways.every((way) => way.closed), 'the way let go');
      expect(ways, isNotEmpty, reason: 'a way was made');
      expect(rows(planning, 'build'), isEmpty, reason: 'an unwatched machine has no rows');
    });

    test('is let go when the machine is dropped from the window', () async {
      here.serve(await serving(_rows(2)));
      await counting(await serving(_rows(1)));
      host.machines.value = [_machine('laptop', here: true), _machine('build')];
      final planning = block();
      await _until(() => rows(planning, 'build')['planning']?.$1 != null, 'the other machine\'s count');

      host.machines.value = [_machine('laptop', here: true)];

      await _until(() => ways.every((way) => way.closed), 'the way let go');
      expect(rows(planning, 'build'), isEmpty, reason: 'a machine the window dropped has no rows');
    });

    // Harm: a failed read of the list drops the way the machine's boards use as well.
    test('is kept when a read of the list fails, the count unknown', () async {
      here.serve(await serving(_rows(2)));
      final remote = await serving(_rows(1));
      await counting(remote);
      remote.answer = (method, path, _) => (HttpStatus.internalServerError, '{"title":"broken"}');
      host.machines.value = [_machine('laptop', here: true), _machine('build')];
      final planning = block();
      await _until(() => remote.calls.any((call) => call.$2 == '/projects'), 'the failed read');
      await Future<void>.delayed(const Duration(milliseconds: 100));

      expect(rows(planning, 'build')['planning'], (null, null), reason: 'a failed read is no count');
      expect(ways.every((way) => !way.closed), isTrue, reason: 'the planner holds its way while the window keeps it');
    });

    test('is let go when the block is disposed', () async {
      here.serve(await serving(_rows(2)));
      await counting(await serving(_rows(1)));
      host.machines.value = [_machine('laptop', here: true), _machine('build')];
      final planning = block();
      await _until(() => rows(planning, 'build')['planning']?.$1 != null, 'the other machine\'s count');
      expect(ways.any((way) => !way.closed), isTrue, reason: 'a way is held while the machine is followed');

      planning.dispose();

      expect(ways.every((way) => way.closed), isTrue, reason: 'every way the block made is let go');
    });
  });

  // Harm: a changed place text breaks the steps of a walk that opens the rail's rows by the place they name.
  test('the rows stand at exactly the places the rail opens', () async {
    here.serve(await serving(_rows(2)));
    final remote = await serving(_rows(1));
    host.connecting = (machine, service) async => PlannerWay(remote);
    host.machines.value = [_machine('laptop', here: true), _machine('build')];
    final planning = block();
    await _until(() => rows(planning, 'build')['planning']?.$1 != null, 'the other machine\'s count');
    Map<String, String> places(String machine) => {
      for (final entry in planning.entries(machine).value) entry.id: entry.place,
    };

    expect(places('laptop'), {
      'planning': '1?view=board',
      'board': '1',
      'openWork': '1?view=openWork',
      'plans': '1?view=plans',
    }, reason: 'this computer with no project chosen and no reviews waiting');
    expect(places('build'), {
      'planning': '1?view=board',
      'board': '1',
      'openWork': '1?view=openWork',
      'plans': '1?view=plans',
    }, reason: 'another machine opens its own boards, with no project chosen');

    host.go(const BlockPlace(place: '1?project=demo&source=local'));
    await _until(() => places('laptop')['board'] == '1?project=demo&source=local', 'the project shown');

    expect(places('laptop'), {
      'planning': '1?view=board',
      'board': '1?project=demo&source=local',
      'openWork': '1?project=demo&source=local&view=openWork',
      'plans': '1?view=plans',
    }, reason: 'this computer\'s rows follow the project shown');
    expect(places('build'), {
      'planning': '1?view=board',
      'board': '1',
      'openWork': '1?view=openWork',
      'plans': '1?view=plans',
    }, reason: 'another machine\'s rows never take this computer\'s project');
  });
}

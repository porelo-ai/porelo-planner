import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectRow, ProjectRowState, ProjectWorkReply;
import 'package:porelo_planning/src/block/needs_you_runs.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/fake_planning.dart';
import 'support/own_planner.dart';
import 'support/both_blocks.dart';
import 'support/whole_work.dart';

class _HttpSource extends HttpTrackerSource {
  _HttpSource(super.connection);

  final closed = <String>[];

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    final stream = super.watchStories(project);
    StreamSubscription<BoardSnapshot>? subscription;
    late final StreamController<BoardSnapshot> controller;
    controller = StreamController<BoardSnapshot>(
      onListen: () {
        subscription = stream.listen(controller.add, onError: controller.addError, onDone: controller.close);
      },
      onCancel: () async {
        await subscription?.cancel();
        closed.add(project);
      },
    );
    return controller.stream;
  }
}

Future<void> _until(bool Function() done) async {
  for (var turn = 0; turn < 200; turn++) {
    if (done()) return;
    await Future<void>.delayed(const Duration(milliseconds: 10));
  }
  fail('The planner did not receive the expected requests.');
}

class _Source extends FakePlanningSource {
  _Source() : super(smallBoard());

  final requests = <String>[];

  /// The streams opened and let go, in order.
  final order = <String>[];
  final closed = <String>[];
  final refreshed = <String>[];
  final workReads = <String>[];
  final watches = <String, StreamController<BoardSnapshot>>{};
  final needs = <String, List<Map<String, String>>>{};
  Completer<void>? cancelHeld;

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    requests.add('GET /projects/$project/events');
    order.add('GET /projects/$project/events');
    final controller = StreamController<BoardSnapshot>(
      onCancel: () async {
        order.add('let go of /projects/$project/events');
        if (cancelHeld case final held?) await held.future;
        closed.add(project);
      },
    );
    watches[project] = controller;
    controller.add(versioned(board));
    return controller.stream;
  }

  @override
  Future<String?> refreshProject(String project) async {
    refreshed.add(project);
    return super.refreshProject(project);
  }

  @override
  Future<ProjectWorkReply> readProjectWork(String project) async {
    workReads.add(project);
    return ProjectWorkReply.fromJson(wholeProjectWork({'runs': <Object>[], 'needsYou': needs[project] ?? <Object>[]}));
  }
}

PlanningProvider _listed(_Source source, {int? first = 0, int? second = 2, int? atWork = 3}) => PlanningProvider(
  name: 'local',
  connected: true,
  projects: ['first', 'second'],
  tracker: source,
  planner: source,
  projectEntries: [
    ProjectRow(name: 'first', state: ProjectRowState.open, needsYou: first, atWork: 0),
    ProjectRow(name: 'second', state: ProjectRowState.open, needsYou: second, atWork: atWork),
  ],
);

void main() {
  // Harm: opening streams for hidden projects makes the planner read and poll every project's tracker.
  test('only the selected project watches and selecting another closes the first stream', () async {
    // The widget binding answers every HTTP request 400; the planner of this test is real.
    HttpOverrides.global = null;
    final board = jsonEncode(jsonDecode(File('test/served/mock/board-event.json').readAsStringSync()));
    final planner = await OwnPlanner.start((method, path, _) {
      if (path == '/projects') {
        return (
          HttpStatus.ok,
          jsonEncode([
            {'name': 'first', 'state': 'open', 'needsYou': 0, 'atWork': 0},
            {'name': 'second', 'state': 'open', 'needsYou': 0, 'atWork': 0},
          ]),
        );
      }
      if (path.endsWith('/events')) return (HttpStatus.ok, 'event: board\ndata: $board\n\n');
      if (path.endsWith('/work')) return (HttpStatus.ok, jsonEncode({'runs': <Object>[], 'needsYou': <Object>[]}));
      return (
        HttpStatus.ok,
        jsonEncode(
          path.endsWith('/workflow')
              ? {
                  'revision': 'r1',
                  'states': <Object>[],
                  'phases': <Object>[],
                  'tracker': {'kind': 'adapter', 'adapter': 'github', 'displayName': 'GitHub'},
                }
              : {'revision': 'r1', 'stories': <Object>[]},
        ),
      );
    });
    planner.streamed.addAll(['/projects/first/events', '/projects/second/events']);
    final connection = PlannerConnection(planner.open);
    final source = _HttpSource(connection);
    final listed = await connection.listProjects();
    final client = FakePlanningClient([
      PlanningProvider(
        name: 'local',
        connected: true,
        projects: listed.map((row) => row.name).toList(),
        projectEntries: listed,
        tracker: source,
        planner: HttpPlannerSource(connection),
      ),
    ])..chosenProject = 'first';
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      connection.close();
      await planner.server.close(force: true);
    });
    List<String> requests() =>
        planner.calls.where((call) => call.$2.endsWith('/events')).map((call) => '${call.$1} ${call.$2}').toList();
    await _until(() => plans.boards.selected?.live == true);

    expect(plans.boards.selected?.project, 'first');
    expect(requests(), ['GET /projects/first/events']);
    plans.boards.select('second');
    await _until(() => plans.boards.selected?.live == true);

    expect(requests(), ['GET /projects/first/events', 'GET /projects/second/events']);
    await _until(() => source.closed.isNotEmpty);
    expect(source.closed, ['first']);
    expect(plans.boards.at('local', 'first')?.live, isFalse);
    expect(plans.boards.selected?.project, 'second');
  });

  // Harm: switching boards quickly leaves the streams of earlier projects open, so the planner keeps polling them; or
  // a close that is slow to end holds the next board back.
  test('lets go of the old stream before it opens the selected project, without waiting for its close', () async {
    final source = _Source();
    final client = FakePlanningClient([_listed(source)]);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await source.close();
    });
    await pumpEventQueue();
    source.cancelHeld = Completer<void>();
    plans.boards.select('second');
    expect(source.order, [
      'GET /projects/first/events',
      'let go of /projects/first/events',
      'GET /projects/second/events',
    ], reason: 'the first stream is let go before the second opens, at once');
    plans.boards.select('first');
    plans.boards.select('second');
    expect(source.requests, hasLength(4));
    expect(source.order.where((each) => each.startsWith('let go')), hasLength(3));
    source.cancelHeld!.complete();
    await pumpEventQueue();
    expect(source.closed, ['first', 'second', 'first']);
    expect(plans.boards.selected?.project, 'second');
  });

  // Harm: window Refresh fetches every hidden project's tracker instead of the board the person is reading.
  test('window Refresh reloads only the selected board', () async {
    final source = _Source();
    final client = FakePlanningClient([_listed(source)]);
    final host = FakeBlockHost();
    final block = BothBlocks(host, client: client);
    addTearDown(() async {
      block.dispose();
      host.dispose();
      client.dispose();
      await source.close();
    });
    await pumpEventQueue();
    await block.refresh();
    expect(source.refreshed, ['first']);
    expect(source.requests, ['GET /projects/first/events'], reason: 'the board is the stream\'s; nothing else is read');

    block.boards.select('second');
    await pumpEventQueue();
    await block.refresh();
    expect(source.refreshed, ['first', 'second']);
    expect(source.requests, [
      'GET /projects/first/events',
      'GET /projects/second/events',
    ], reason: 'the board is the stream of the project shown; no hidden board is read');
  });

  // Harm: opening another project's story reads the current project's story with the same id.
  test('a story destination selects its own project and stream first', () async {
    final source = _Source();
    final client = FakePlanningClient([_listed(source)]);
    final host = FakeBlockHost();
    final block = BothBlocks(host, client: client);
    addTearDown(() async {
      block.dispose();
      host.dispose();
      client.dispose();
      await source.close();
    });
    await pumpEventQueue();
    host.go(
      BlockPlace(
        place: const BoardPlace(project: 'second', source: 'local', story: 'S1').written,
      ),
    );
    await pumpEventQueue();
    expect(block.boards.selected?.project, 'second');
    expect(block.boards.selected, same(block.boards.at('local', 'second')));
    expect(source.closed, ['first']);
    expect(source.requests, ['GET /projects/first/events', 'GET /projects/second/events']);
  });

  // Harm: a project not shown loses its Needs-you rows and its running tasks, or its work is read on every list the
  // screen asks for, so the planner reads its record again and again for nothing that changed.
  test('a project not shown takes its counts from the list and reads its work only when a count changed', () async {
    final source = _Source()
      ..needs['second'] = [
        {'issue': 'I9', 'story': 'S9', 'reason': 'NEEDS_REVIEW'},
      ];
    final client = FakePlanningClient([_listed(source)]);
    final host = FakeBlockHost();
    final block = BothBlocks(host, client: client);
    addTearDown(() async {
      block.dispose();
      host.dispose();
      client.dispose();
      await source.close();
    });
    Iterable<String> secondReads() => source.workReads.where((project) => project == 'second');
    await pumpEventQueue();
    expect(block.plans.workingCount, 3, reason: 'the shown board says 0 and the project not shown lists 3');
    expect(block.plans.needsCount(block.boards.selected!), 0, reason: 'the shown board supplies its own count');
    expect(block.plans.needsCount(block.boards.at('local', 'second')!), 2);
    expect(source.workReads.where((project) => project == 'first'), hasLength(1), reason: 'read once on its board');
    expect(secondReads(), hasLength(1));
    expect(block.panels.value.whereType<NeedsYouProjectItem>().map((row) => row.item.issue), ['I9']);

    client.providers = [_listed(source, first: 20)];
    await pumpEventQueue();
    expect(block.plans.needsCount(block.boards.selected!), 0, reason: 'the list cannot replace the shown board');
    expect(secondReads(), hasLength(1), reason: 'counts of the project not shown that stayed read nothing');

    client.providers = [_listed(source, atWork: 4)];
    await pumpEventQueue();
    expect(block.plans.workingCount, 4, reason: 'the listed atWork of the project not shown counts');
    expect(secondReads(), hasLength(2), reason: 'a run started, so the tasks of its work are read');

    source.needs['second'] = [
      {'issue': 'I8', 'story': 'S8', 'reason': 'INVALID_FINDINGS'},
    ];
    client.providers = [_listed(source, second: 1, atWork: 4)];
    await pumpEventQueue();
    expect(secondReads(), hasLength(3), reason: 'its Needs-you count changed');
    expect(block.panels.value.whereType<NeedsYouProjectItem>().map((row) => row.item.issue), ['I8']);
    expect(source.requests, [
      'GET /projects/first/events',
    ], reason: 'the project not shown holds no stream, so its board is not read');

    client.providers = [_listed(source, second: 0, atWork: null)];
    await pumpEventQueue();
    expect(block.plans.workingCount, isNull, reason: 'an absent count is unknown');
    expect(block.panels.value.whereType<NeedsYouProjectItem>(), isEmpty);
    expect(secondReads(), hasLength(4), reason: 'the work says whether a deputy answered the last item');
  });

  // Harm: "Open" on an issue of no story leads to a story the board does not hold, an empty page.
  test('an issue of no story opens from Needs you as the issue alone, one of a story under its story', () async {
    final source = _Source()
      ..needs['second'] = [
        {'issue': 'I9', 'story': 'I9', 'reason': 'NEEDS_REVIEW'},
        {'issue': 'I8', 'story': 'S8', 'reason': 'NEEDS_REVIEW'},
      ];
    final client = FakePlanningClient([_listed(source)]);
    final host = FakeBlockHost();
    final block = BothBlocks(host, client: client);
    addTearDown(() async {
      block.dispose();
      host.dispose();
      client.dispose();
      await source.close();
    });
    await pumpEventQueue();
    final opened = <String?, String?>{};
    for (final row in block.panels.value.whereType<NeedsYouProjectItem>()) {
      row.open();
      final place = PlansPlace.of(host.place!.place);
      opened[place.issue] = place.story;
    }
    expect(opened, {'I9': '', 'I8': 'S8'});
  });
}

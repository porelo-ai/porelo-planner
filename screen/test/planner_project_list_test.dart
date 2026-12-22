import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectRow, ProjectRowState;
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/planner_project_list.dart';
import 'package:porelo_planning/src/block/planner_service.dart';
import 'package:porelo_planning/src/shared/client.dart';
import 'package:porelo_planning/src/shared/planning_machines.dart';

import 'support/own_planner.dart';
import 'support/read_work.dart';

const _rows = [
  {'name': 'demo', 'state': 'open', 'needsYou': 2},
  {'name': 'far', 'state': 'elsewhere', 'host': 'build'},
];

ProjectRow _entry(String name, int needsYou) => ProjectRow(name: name, state: ProjectRowState.open, needsYou: needsYou);

/// What [list] holds, as the planner would write it.
List<Object?>? _rowsOf(PlannerProjectList list) => list.value?.map((row) => row.toJson()).toList();

Future<void> _until(bool Function() done, [String what = 'the condition']) async {
  for (var wait = 0; wait < 200; wait++) {
    if (done()) return;
    await Future<void>.delayed(const Duration(milliseconds: 25));
  }
  fail('$what did not come within 5 s');
}

void main() {
  // Harm: a malformed working count is shown as a real count, or a count-only list change is never published.
  test('reads optional atWork counts and publishes their changes', () async {
    final first = ProjectRow.fromJson({'name': 'demo', 'state': 'open', 'atWork': 3});
    final next = ProjectRow.fromJson({'name': 'demo', 'state': 'open', 'atWork': 4});
    expect(first.atWork, 3);
    expect(ProjectRow.fromJson({'name': 'demo', 'state': 'open'}).atWork, isNull);
    for (final invalid in [-1, 1.5, '3']) {
      expect(() => readProjectRow({'name': 'demo', 'state': 'open', 'atWork': invalid}), throwsNoAnswer);
    }
    expect(() => readProjectRow({'name': 'far', 'state': 'elsewhere', 'host': 'build', 'atWork': 1}), throwsNoAnswer);
    final list = PlannerProjectList(period: () => Duration.zero);
    addTearDown(list.dispose);
    var entry = first;
    list.use(() async => [entry]);
    await _until(() => list.value != null);
    entry = next;
    list.renew();
    await _until(() => list.value?.single.atWork == 4);
    expect(list.value, [next]);
  });

  group('the list of one planner', () {
    // Harm: each read of an unchanged list redraws the header and makes every board look for its project again.
    test('read again with the same rows tells nobody, and with another count does', () async {
      final list = PlannerProjectList(period: () => Duration.zero);
      addTearDown(list.dispose);
      var count = 1;
      var reads = 0;
      var told = 0;
      list.addListener(() => told++);
      list.use(() async {
        reads++;
        return [readProjectRow(_entry('demo', count).toJson())];
      });
      await _until(() => list.value != null, 'the first list');
      final first = told;
      list.renew();
      await _until(() => reads == 2, 'the second read');
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(told, first, reason: 'the planner listed the same');
      count = 2;
      list.renew();
      await _until(() => list.value?.single.needsYou == 2, 'the new count');
      expect(told, first + 1, reason: 'a new count is told');
    });

    // Harm: a planner not reached shows as one that lists no project, and the header says nothing is planned.
    test('is null until a planner answers, and null again when it is let go or fails', () async {
      final list = PlannerProjectList(period: () => Duration.zero);
      addTearDown(list.dispose);
      expect(list.value, isNull, reason: 'no planner is reached yet');

      list.use(() async => [_entry('demo', 1)]);
      await _until(() => list.value != null, 'the first list');
      expect(_rowsOf(list), [_entry('demo', 1).toJson()], reason: 'what the planner listed');

      list.use(() async => throw StateError('the planner is gone'));
      await _until(() => list.value == null, 'the lost list');
      expect(list.value, isNull, reason: 'a failed read is no empty list');

      list.use(() async => [_entry('demo', 1)]);
      await _until(() => list.value != null, 'the list again');
      list.use(null);
      expect(list.value, isNull, reason: 'no planner is reached any more');
    });

    // Harm: one lost read over a tunnel empties the list, and every board of the planner closes with its queued moves.
    test(
      'keeps the last good list when a later read of the same planner fails, until a good read changes it',
      () async {
        var fail = false;
        var reads = 0;
        final list = PlannerProjectList(period: () => Duration.zero);
        addTearDown(list.dispose);
        list.use(() async {
          reads++;
          if (fail) throw StateError('the read was lost');
          return [_entry('demo', 1)];
        });
        await _until(() => list.value != null, 'the first list');
        fail = true;
        final before = reads;
        list.renew();
        await _until(() => reads > before, 'the failed read');
        await Future<void>.delayed(const Duration(milliseconds: 50));
        expect(_rowsOf(list), [
          _entry('demo', 1).toJson(),
        ], reason: 'a failed read of the same planner keeps what was read');

        fail = false;
        list.renew();
        await _until(() => reads > before + 1, 'the good read after it');
        expect(_rowsOf(list), [_entry('demo', 1).toJson()], reason: 'a good read gives the list again');
      },
    );

    // Harm: a planner Porelo has not told its projects yet reads as one that does not answer, or as a person with no
    // project, and the list is never asked again.
    test('says it is being read while the planner answers that Porelo has not listed yet, and asks again', () async {
      var reads = 0;
      final third = Completer<List<ProjectRow>>();
      final list = PlannerProjectList(period: () => Duration.zero);
      addTearDown(list.dispose);
      list.use(() async {
        if (++reads < 3) throw const PlanningRefusal('ProjectsNotAnswered', {}, 'Porelo has not listed yet.');
        return third.future;
      });
      await _until(() => reads == 3, 'the third read, after two refused ones');
      expect(list.value, isNull, reason: 'no list is known yet');
      expect(list.gap, PlanningProjectsGap.notRead, reason: 'it is being read, not silent');

      third.complete(const []);
      await _until(() => list.value != null, 'the list once Porelo answered');
      expect(list.value, isEmpty, reason: 'then the person has no project');
    });

    // Harm: a planner Porelo lists to a moment after its start is asked again only after the whole period, while it
    // already reads each board, so the person sees a page with no board in place of the read's progress.
    test('asks a planner Porelo has not listed to yet again soon, not after its whole period', () async {
      var reads = 0;
      final list = PlannerProjectList(
        period: () => const Duration(minutes: 1),
        unlisted: () => const Duration(milliseconds: 100),
      );
      addTearDown(list.dispose);
      list.use(() async {
        if (++reads < 2) throw const PlanningRefusal('ProjectsNotAnswered', {}, 'Porelo has not listed yet.');
        return [_entry('demo', 0)];
      });
      await _until(() => list.value != null, 'the list once Porelo answered');

      expect(reads, 2, reason: 'asked again after the short wait');
      expect(_rowsOf(list), [_entry('demo', 0).toJson()], reason: 'the list Porelo gave');
    });

    // Harm: an empty answer of a planner that lists nothing is taken for one not reached.
    test('is empty, not null, where the planner answers with no project', () async {
      final list = PlannerProjectList(period: () => Duration.zero);
      addTearDown(list.dispose);
      list.use(() async => const []);
      await _until(() => list.value != null, 'the empty list');
      expect(list.value, isEmpty, reason: 'an answer without a project');
    });

    // Harm: every change event of a busy planner makes a read, which loads the planner it listens to.
    test('is read at once and then at most once for all the asks made within one period', () async {
      var reads = 0;
      final list = PlannerProjectList(period: () => const Duration(milliseconds: 300));
      addTearDown(list.dispose);
      list.use(() async => [_entry('demo', ++reads)]);
      await _until(() => list.value != null, 'the first list');
      for (var ask = 0; ask < 6; ask++) {
        list.renew();
      }
      await Future<void>.delayed(const Duration(milliseconds: 100));
      expect(reads, 1, reason: 'asks within the period wait for its end');
      await _until(() => reads == 2, 'the read at the period\'s end');
      await Future<void>.delayed(const Duration(milliseconds: 150));
      expect(reads, 2, reason: 'six asks made one read');
      expect(_rowsOf(list), [_entry('demo', 2).toJson()], reason: 'the later list stands');
    });

    // Harm: the answer of a planner already let go overwrites the list of the one reached now.
    test('drops the answer of a planner it no longer reads', () async {
      final slow = Completer<List<ProjectRow>>();
      final list = PlannerProjectList(period: () => Duration.zero);
      addTearDown(list.dispose);
      list.use(() => slow.future);
      list.use(() async => [_entry('new', 1)]);
      await _until(() => list.value != null, 'the new list');
      slow.complete([_entry('old', 9)]);
      await Future<void>.delayed(const Duration(milliseconds: 50));
      expect(_rowsOf(list), [_entry('new', 1).toJson()], reason: 'the old planner no longer speaks for the list');
    });
  });

  group('the list of this computer\'s planner', () {
    late PlannerPlace here;
    final planners = <OwnPlanner>[];
    final clients = <LocalPlanner>[];

    setUp(() => here = PlannerPlace());
    tearDown(() async {
      for (final client in clients) {
        client.dispose();
      }
      clients.clear();
      for (final planner in planners) {
        await planner.server.close(force: true);
      }
      planners.clear();
    });

    Future<OwnPlanner> planner(Object? rows) async {
      final made = await OwnPlanner.start((method, path, _) {
        if (method == 'GET' && path == '/projects') return (HttpStatus.ok, jsonEncode(rows));
        return (HttpStatus.ok, jsonEncode({'revision': 'r1', 'stories': <Object>[]}));
      });
      planners.add(made);
      return made;
    }

    LocalPlanner client({Duration period = const Duration(milliseconds: 30)}) {
      final made = LocalPlanner(
        service: PlannerService(run: UserService(UserService.missing).run, osRelease: () async => null),
        packagesChangedAt: () async => null,
        connect: here.connect,
        listPeriod: period,
        wait: const Duration(seconds: 5),
        poll: const Duration(milliseconds: 20),
        follow: const Duration(milliseconds: 40),
      );
      clients.add(made);
      return made;
    }

    // Harm: the header names no project of the planner it asked, or shows rows the planner did not list.
    test('reaches the header as the planner listed it, each row with its state, count and host', () async {
      here.serve(await planner(_rows));
      final local = client();
      await local.reach();
      await _until(() => local.projectList.value != null, 'the list');

      expect(_rowsOf(local.projectList), [
        {'name': 'demo', 'state': 'open', 'needsYou': 2},
        {'name': 'far', 'state': 'elsewhere', 'host': 'build'},
      ], reason: 'the rows in the planner\'s order');
    });

    // Harm: the header goes on showing the projects of a planner that is gone, or an empty list for it.
    test('is null where the planner is lost', () async {
      final served = await planner(_rows);
      here.serve(served);
      final local = client();
      await local.reach();
      await _until(() => local.projectList.value != null, 'the list');

      here.drop();
      await _until(() => local.projectList.value == null, 'the list of the lost planner');

      expect(local.projectList.value, isNull, reason: 'a planner not reached lists nothing, not even an empty list');
    });

    // Harm: a planner that restarted, or answered no list at first, never shows its projects until the window restarts.
    test('is read again at each reach of the planner', () async {
      final served = await planner(_rows);
      here.serve(served);
      final local = client();
      await local.reach();
      await _until(() => local.projectList.value != null, 'the first list');
      final before = served.calls.where((call) => call.$2 == '/projects').length;

      here.drop();
      await _until(() => local.projectList.value == null, 'the lost planner');
      here.serve(served);
      await _until(
        () => served.calls.where((call) => call.$2 == '/projects').length > before && local.projectList.value != null,
        'the list read at the new reach',
      );

      expect(local.projectList.value, hasLength(2), reason: 'the list of the planner reached again');
    });

    // Harm: a planner whose list cannot be read is shown with a list of rows the screen invented.
    test('is null where the planner answers rows it cannot read', () async {
      here.serve(
        await planner([
          {'name': 'demo', 'state': 'nonsense'},
        ]),
      );
      final local = client();
      await local.reach();
      await Future<void>.delayed(const Duration(milliseconds: 200));

      expect(local.projectList.value, isNull, reason: 'a state this screen does not know makes no list');
    });
  });
}

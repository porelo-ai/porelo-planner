import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/shared/client.dart';
import 'package:porelo_planning/src/plans/project_work.dart';

Map<String, dynamic> _board(String revision) => {
  'revision': revision,
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Implementing', 'kind': 'WORKING'},
  ],
  'phases': [
    {
      'name': 'All',
      'states': ['Backlog', 'Implementing'],
    },
  ],
  'work': <dynamic>[],
  'faults': <dynamic>[],
  'stories': <dynamic>[],
  'issues': <dynamic>[],
};

Map<String, dynamic> _task(String key, {String task = 'pi', List<String> issues = const ['repo#7']}) => {
  'key': key,
  'task': task,
  'issues': issues,
  'role': 'author',
  'state': 'Implementing',
  'since': '2026-12-07T20:00:00Z',
  'atWork': true,
};

Map<String, dynamic> _work(List<Map<String, dynamic>> tasks, {String story = 'ST1', String run = 'r1'}) => {
  'runs': [
    {'story': story, 'run': run, 'since': '2026-12-07T19:00:00Z', 'tasks': tasks, 'keysWanted': 2, 'keysLeft': 1},
  ],
  'needsYou': [
    {'issue': 'repo#8', 'story': story, 'reason': 'FAILED', 'since': '2026-12-07T19:30:00Z'},
  ],
};

/// A source whose work is served as set, refused as set, or held until the test answers it.
class _WorkSource extends MockPlanningSource implements PlanningProjectWork {
  Map<String, dynamic> answer = _work([]);
  Object? refusal;
  int reads = 0;

  /// While set, each read waits for the test to answer it, in the order they were asked.
  bool gated = false;
  final pending = <Completer<Map<String, dynamic>>>[];

  @override
  Future<ProjectWorkRead> readProjectWork(String project) async {
    reads++;
    if (gated) {
      final held = Completer<Map<String, dynamic>>();
      pending.add(held);
      return ProjectWorkRead.from(await held.future);
    }
    if (refusal case final refused?) throw refused;
    return ProjectWorkRead.from(answer);
  }
}

/// A source that offers no read of running work.
class _NoWorkSource implements PlanningSource {
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

Future<void> _settle() => Future<void>.delayed(const Duration(milliseconds: 40));

void main() {
  late _WorkSource source;

  setUp(() {
    source = _WorkSource()..push('demo', _board('r1'));
  });

  /// The running work of the demo project, read once.
  ProjectWork read() {
    final work = ProjectWork(source, 'demo')..renew();
    addTearDown(work.dispose);
    return work;
  }

  group('the running work of a project', () {
    // Harm: a planner that answers no work reads the same as one that cannot be asked.
    test('an empty answer is known and empty, never unknown', () async {
      source.answer = {'runs': <dynamic>[], 'needsYou': <dynamic>[]};
      final work = read();
      await _settle();
      final known = work.value as ProjectWorkKnown;
      expect(known.read.tasks, isEmpty);
    });

    // Harm: a planner still loading, a window that offers no connection, or a refused one shows no work.
    for (final (what, refusal) in [
      ('the board still loading', const PlanningRefusal('BoardLoading', {}, 'The board is read.')),
      ('a connect not offered', const PlanningRefusal('PlannerUnreachable', {}, 'Not offered here.', true)),
      ('a connect refused', const PlanningRefusal('PlannerRefused', {}, 'The window refused.')),
    ]) {
      test('$what is unknown, in its words', () async {
        source.refusal = refusal;
        final work = read();
        await _settle();
        expect((work.value as ProjectWorkUnknown).why, contains(refusal.description));
      });
    }

    // Harm: a planner that serves no running work is shown as one that has none.
    test('a planner that serves no running work is unknown', () async {
      final plain = MockPlanningSource()..push('demo', _board('r1'));
      final work = ProjectWork(plain, 'demo')..renew();
      addTearDown(work.dispose);
      await _settle();
      expect(work.value, isA<ProjectWorkUnknown>());
    });
  });

  group('the running work of a project, under the races of its reads', () {
    // Harm: an older read answering last shows work the planner no longer names.
    test('an older read that answers after a newer one is dropped', () async {
      source.gated = true;
      final work = read();
      work.renew();
      await _settle();
      expect(source.pending, hasLength(2), reason: 'each renewal began a read');

      source.pending[1].complete(_work([_task('k2')]));
      await _settle();
      source.pending[0].complete(_work([_task('k1')]));
      await _settle();

      final known = (work.value as ProjectWorkKnown).read;
      expect(known.taskOf('k2'), isNotNull, reason: 'the newer read stands');
      expect(known.taskOf('k1'), isNull, reason: 'the older one is not shown');
    });

    // Harm: a read answering after the class is closed tells a listener that is gone, or throws.
    test('a read answered after dispose tells nobody', () async {
      source.gated = true;
      final work = ProjectWork(source, 'demo')..renew();
      var told = 0;
      work.addListener(() => told++);
      await _settle();
      work.dispose();

      source.pending.first.complete(_work([_task('k1')]));
      await _settle();

      expect(told, 0, reason: 'a closed class says nothing');
    });

    // Harm: work the planner no longer answers stays shown.
    test('known work followed by a refused read is unknown', () async {
      source.answer = _work([_task('k1')]);
      final work = read();
      await _settle();
      expect(work.value, isA<ProjectWorkKnown>());

      source.refusal = const PlanningRefusal('BoardLoading', {}, 'The board is read.');
      work.renew();
      await _settle();

      expect(work.value, isA<ProjectWorkUnknown>(), reason: 'the refused read is not the old work');
    });

    // Harm: an error nobody foresaw leaves the old work shown as if it still held.
    test('a read that fails in a way nobody foresaw is unknown, in its words', () async {
      source.answer = _work([_task('k1')]);
      final work = read();
      await _settle();
      source.refusal = StateError('the window broke');
      work.renew();
      await _settle();

      expect((work.value as ProjectWorkUnknown).why, contains('the window broke'));
    });

    // Harm: the window's build is told of a change while it builds.
    test('a planner that reads no work is unknown without telling a listener', () {
      var told = 0;
      final work = ProjectWork(_NoWorkSource(), 'demo')
        ..addListener(() => told++)
        ..renew();
      addTearDown(work.dispose);

      expect((work.value as ProjectWorkUnknown).why, contains('reads no running work'));
      expect(told, 0, reason: 'it was unknown already, so nothing changed');
    });
  });
}

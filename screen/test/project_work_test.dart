import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/client.dart';
import 'package:porelo_planning/src/models.dart';
import 'package:porelo_planning/src/project_work.dart';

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

/// A source whose board changes are pushed, whose work is served as set, and whose stream can be lost.
class _WorkSource extends MockPlanningSource implements PlanningProjectWork {
  Map<String, dynamic> answer = _work([]);
  Object? refusal;
  int reads = 0;
  final _lost = StreamController<void>.broadcast();

  @override
  Future<ProjectWorkRead> readProjectWork(String project) async {
    reads++;
    if (refusal case final refused?) throw refused;
    return ProjectWorkRead.from(answer);
  }

  @override
  Stream<PlanningSnapshot> watchStories(String project) {
    final out = StreamController<PlanningSnapshot>();
    StreamSubscription<PlanningSnapshot>? inner;
    StreamSubscription<void>? lost;
    out.onListen = () {
      inner = super.watchStories(project).listen(out.add, onError: out.addError);
      lost = _lost.stream.listen(
        (_) => out.addError(const PlanningRefusal('PlannerUnreachable', {}, 'the stream was lost')),
      );
    };
    out.onCancel = () async {
      await inner?.cancel();
      await lost?.cancel();
    };
    return out.stream;
  }

  void lose() => _lost.add(null);
}

Future<void> _settle() => Future<void>.delayed(const Duration(milliseconds: 40));

void main() {
  late _WorkSource source;

  setUp(() {
    source = _WorkSource()..push('demo', _board('r1'));
  });

  ProjectWork follow() {
    final work = ProjectWork(source, 'demo', again: const Duration(milliseconds: 60))..start();
    addTearDown(work.dispose);
    return work;
  }

  group('a read of a project\'s running work', () {
    // Harm: a task the planner names shows no story, issue, role or plan; one of another machine with the same name
    // is taken for it.
    test('finds a task by its key with its story, issues, role and plan, and none by another key', () {
      final read = ProjectWorkRead.from(
        _work(
          [
            _task('k1', issues: ['repo#7', 'repo#9']),
          ],
          story: 'ST4',
          run: 'r9',
        ),
      );

      final task = read.taskOf('k1');
      expect(task?.key, 'k1');
      expect(task?.task, 'pi');
      expect(task?.story, 'ST4');
      expect(task?.run, 'r9');
      expect(task?.issues, ['repo#7', 'repo#9']);
      expect(task?.role, 'author');
      expect(read.taskOf('k2'), isNull, reason: 'another key is another task');
      expect(read.taskOf(''), isNull, reason: 'a task started without a key is none of the planner\'s');
      expect(read.needsYou.single.issue, 'repo#8');
      expect(read.keys.single.keysLeft, 1);
    });

    // Harm: an answer the screen cannot read shows as no work.
    test('an answer without its lists, or a task without its key, is no answer', () {
      expect(() => ProjectWorkRead.from({'runs': <dynamic>[]}), throwsFormatException);
      expect(
        () => ProjectWorkRead.from(
          _work([
            {..._task('k1')}..remove('key'),
          ]),
        ),
        throwsFormatException,
      );
    });
  });

  group('the running work of a project', () {
    // Harm: the screen shows work the planner no longer names, or asks the planner on a timer.
    test('is read when the change stream tells of a change, and never between', () async {
      source.answer = _work([_task('k1')]);
      final work = follow();
      final told = <ProjectWorkState>[];
      work.addListener(() => told.add(work.value));
      await _settle();
      expect((work.value as ProjectWorkKnown).read.taskOf('k1'), isNotNull);

      source.answer = _work([_task('k2', task: 'pa')]);
      source.push('demo', _board('r2'));
      await _settle();
      expect((work.value as ProjectWorkKnown).read.taskOf('k2')?.task, 'pa');
      expect(told, hasLength(2));

      final reads = source.reads;
      await Future<void>.delayed(const Duration(milliseconds: 200));
      expect(source.reads, reads, reason: 'no change, no read');
    });

    // Harm: a planner that answers no work reads the same as one that cannot be asked.
    test('an empty answer is known and empty, never unknown', () async {
      source.answer = {'runs': <dynamic>[], 'needsYou': <dynamic>[]};
      final work = follow();
      await _settle();
      final known = work.value as ProjectWorkKnown;
      expect(known.read.tasks, isEmpty);
    });

    // Harm: a lost stream keeps showing old work, or shows none, as if the planner said so.
    test('a lost stream is unknown, and the stream is opened again', () async {
      source.answer = _work([_task('k1')]);
      final work = follow();
      await _settle();
      expect(work.value, isA<ProjectWorkKnown>());

      source.lose();
      await _settle();
      expect(work.value, isA<ProjectWorkUnknown>());

      await Future<void>.delayed(const Duration(milliseconds: 150));
      expect(work.value, isA<ProjectWorkKnown>(), reason: 'opened again, it answers at once');
    });

    // Harm: a planner still loading, a window that offers no connection, or a refused one shows no work.
    for (final (what, refusal) in [
      ('the board still loading', const PlanningRefusal('BoardLoading', {}, 'The board is read.')),
      ('a connect not offered', const PlanningRefusal('PlannerUnreachable', {}, 'Not offered here.', true)),
      ('a connect refused', const PlanningRefusal('PlannerRefused', {}, 'The window refused.')),
    ]) {
      test('$what is unknown, in its words', () async {
        source.refusal = refusal;
        final work = follow();
        await _settle();
        expect((work.value as ProjectWorkUnknown).why, contains(refusal.description));
      });
    }

    // Harm: a planner that serves no running work is shown as one that has none.
    test('a planner that serves no running work is unknown', () async {
      final plain = MockPlanningSource()..push('demo', _board('r1'));
      final work = ProjectWork(plain, 'demo')..start();
      addTearDown(work.dispose);
      await _settle();
      expect(work.value, isA<ProjectWorkUnknown>());
    });
  });
}

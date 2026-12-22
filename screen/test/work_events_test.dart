import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';

import 'support/http_planner.dart';
import 'support/served_story_work.dart';

List<int> _event(Map<String, dynamic> frame) =>
    utf8.encode('event:work\nid:${frame['revision']}\ndata:${jsonEncode(frame)}\n\n');

const _idle = {
  'issue': 'PR1',
  'atWork': false,
  'needsYou': false,
  'readingStopped': false,
  'noRunHere': false,
  'attention': 'NONE',
};

Map<String, dynamic> _running({int frame = 0, String revision = 'r1'}) => {
  'frame': frame,
  'revision': revision,
  'generation': 1,
  'stories': [
    {
      'story': 'ST1',
      'work': servedWork()..['tasks'] = [servedRunTask()],
      'resavable': <String>[],
    },
  ],
  'issues': [
    {..._idle, 'atWork': true},
  ],
  'plan': 'plan-1',
};

void main() {
  // Harm: the runs told beside the board never reach it, or a change of one story's run drops the others.
  test('the runs come on the board\'s own stream, whole first and then what changed', () async {
    final (planner, source) = await startedSources(backoff: const Duration(milliseconds: 20));
    final streams = HttpStreams(planner);
    final told = source.planner.watchWork('demo');
    final watching = source.tracker.watchStories('demo').listen((_) {});
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    expect(told.value, isNull, reason: 'nothing is known before the first word');
    streams.opened.last.add(_event(_running()));
    await untilHolds(() => told.value != null, 'the first work');
    expect(told.value!.stories['ST1']!.tasks.single.atWork, isTrue);
    expect(told.value!.of('PR1').atWork, isTrue);
    expect(told.value!.of('PR9').atWork, isFalse, reason: 'an issue left out has no work');
    expect(told.value!.plan, 'plan-1');

    streams.opened.last.add(
      _event({
        'frame': 1,
        'revision': 'r2',
        'removedIssues': ['PR1'],
      }),
    );
    await untilHolds(() => told.value!.revision == 'r2', 'the change');
    expect(told.value!.of('PR1').atWork, isFalse);
    expect(told.value!.stories.keys, ['ST1'], reason: 'what a frame leaves out stays as it was');
    expect(told.value!.plan, 'plan-1');
    expect(streams.opened, hasLength(1), reason: 'the runs open no stream of their own');
  });

  // Harm: after a frame was lost the screen joins a change to the wrong state and offers a start beside a running task.
  test('a frame that does not follow leaves the runs not known and asks for them whole', () async {
    final (planner, source) = await startedSources(backoff: const Duration(milliseconds: 20));
    final streams = HttpStreams(planner);
    final told = source.planner.watchWork('demo');
    final watching = source.tracker.watchStories('demo').listen((_) {});
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(_event(_running()));
    await untilHolds(() => told.value != null, 'the first work');

    streams.opened.last.add(_event({'frame': 2, 'revision': 'r2'}));
    await untilHolds(() => told.value == null, 'the runs no longer known');
    await untilHolds(() => streams.opened.length == 2, 'a stream opened again');
    streams.opened.last.add(_event(_running(revision: 'r3')));
    await untilHolds(() => told.value?.revision == 'r3', 'the runs whole again');

    await streams.end();
    await untilHolds(() => streams.opened.length == 3, 'the next connection');
    streams.opened.last.add(_event(_running(frame: 1, revision: 'r4')));
    await untilHolds(() => told.value == null, 'a change on a new connection, which follows nothing');
  });

  // Harm: work the planner cannot read, or this screen cannot, reads as none, so running tasks vanish without a word;
  // or the screen opens the stream over and over.
  test('work that cannot be read says why and is told again by the next whole frame', () async {
    final (planner, source) = await startedSources(backoff: const Duration(milliseconds: 20));
    final streams = HttpStreams(planner);
    final told = source.planner.watchWork('demo');
    final watching = source.tracker.watchStories('demo').listen((_) {});
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(_event({'frame': 0, 'revision': 'r1', 'unavailable': 'The work record is closed.'}));
    await untilHolds(() => told.value?.unavailable == 'The work record is closed.', 'the planner\'s reason');
    for (final wrong in <Map<String, dynamic>>[
      {'frame': 0, 'revision': 'r1', 'stories': 'none'},
      {
        'frame': 0,
        'revision': 'r1',
        'issues': [
          {'issue': 'PR1'},
        ],
      },
      {'frame': '0', 'revision': 'r1'},
    ]) {
      streams.opened.last.add(_event(_running()));
      await untilHolds(() => told.value!.unavailable == null, 'readable work');
      streams.opened.last.add(_event(wrong));
      await untilHolds(() => told.value!.unavailable != null, '$wrong');
      expect(told.value!.unavailable, contains('cannot be read'));
      expect(told.value!.stories, isEmpty);
    }
    expect(streams.opened, hasLength(1), reason: 'the same answer would come again');
  });

  // Harm: a project's runs show on another project's board.
  test('each project has its runs alone', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner);
    final watching = source.tracker.watchStories('demo').listen((_) {});
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(_event(_running()));
    await untilHolds(() => source.planner.watchWork('demo').value != null, 'the work');
    expect(source.planner.watchWork('other').value, isNull);
  });

  // Harm: a save a run made is offered to be saved again after its run no longer takes it, or never offered.
  test('the saves a run saves again come with its work and go with it', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner);
    final told = source.planner.watchWork('demo');
    final watching = source.tracker.watchStories('demo').listen((_) {});
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(
      _event({
        'frame': 0,
        'revision': 'r1',
        'stories': [
          for (final story in ['ST1', 'ST2'])
            {
              'story': story,
              'work': servedWork(),
              'resavable': ['save-$story'],
            },
        ],
      }),
    );
    await untilHolds(() => told.value != null, 'the first work');
    expect(told.value!.resavable, {
      'ST1': ['save-ST1'],
      'ST2': ['save-ST2'],
    });

    streams.opened.last.add(
      _event({
        'frame': 1,
        'revision': 'r1',
        'stories': [
          {'story': 'ST1', 'work': servedWork(), 'resavable': <String>[]},
        ],
        'removedStories': ['ST2'],
      }),
    );
    await untilHolds(() => told.value!.frame == 1, 'the change');
    expect(told.value!.resavable, {'ST1': <String>[]});
  });
}

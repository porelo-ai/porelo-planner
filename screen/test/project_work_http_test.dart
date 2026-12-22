import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plans/project_work.dart';
import 'package:porelo_planning/src/shared/client.dart';

import 'support/own_planner.dart';
import 'support/http_sources.dart';

/// What the planner's description gives `ProjectWorkReply`: runs and needsYou, and no revision.
const _described = {
  'runs': [
    {
      'story': 'ST1',
      'run': 'r1',
      'since': '2026-12-07T19:00:00Z',
      'tasks': [
        {
          'key': 'k1',
          'task': 'pi',
          'issues': ['repo#7'],
          'role': 'author',
          'state': 'Implementing',
          'since': '2026-12-07T19:10:00Z',
          'atWork': true,
        },
      ],
      'keysWanted': 2,
      'keysLeft': 1,
    },
  ],
  'needsYou': [
    {'issue': 'repo#8', 'story': 'ST1', 'reason': 'FAILED', 'since': '2026-12-07T19:30:00Z'},
  ],
};

void main() {
  // The widget binding answers every HTTP request 400; the planner of this test is real.
  setUp(() => HttpOverrides.global = null);

  Future<(OwnPlanner, HttpSources)> served(Object body) async {
    final planner = await OwnPlanner.start((method, path, _) => (HttpStatus.ok, jsonEncode(body)));
    addTearDown(() => planner.server.close(force: true));
    final source = HttpSources(planner.open);
    addTearDown(source.close);
    return (planner, source);
  }

  // Harm: every real answer of the planner is refused for a revision the description does not give it, so the work
  // stays unknown for good.
  test('reads the running work as the description gives it, without a revision', () async {
    final (planner, source) = await served(_described);

    final read = await source.planner.readProjectWork('demo');

    expect(planner.calls.single.$1, 'GET', reason: 'a read');
    expect(planner.calls.single.$2, '/projects/demo/work', reason: 'the work of the project');
    expect(read.taskOf('k1')?.run.story, 'ST1', reason: 'the task is found by its key');
    expect(read.keys.single.keysLeft, 1, reason: 'the run\'s keys are read');
    expect(read.needsYou.single.issue, 'repo#8', reason: 'the item that asks the person is read');
  });

  // Harm: an answer the screen cannot read shows as no work.
  test('an answer that cannot be read is the planner\'s BadAnswer', () async {
    final (_, source) = await served({'runs': 'none', 'needsYou': <dynamic>[]});

    await expectLater(
      source.planner.readProjectWork('demo'),
      throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'BadAnswer')),
    );
  });
}

import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/shared/client.dart';
import 'package:porelo_planning/src/shared/http/planner_source.dart';

import 'support/own_planner.dart';

void main() {
  late OwnPlanner planner;
  late HttpPlanningSource source;

  Future<void> answering(Object? rows) async {
    planner = await OwnPlanner.start((method, path, _) => (HttpStatus.ok, jsonEncode(rows)));
    source = HttpPlanningSource(PlannerWay(planner).open);
  }

  tearDown(() async {
    source.close();
    await planner.server.close(force: true);
  });

  // Harm: an answer of the wrong type escapes as a raw error, and the screen reads it as a planner that is silent.
  for (final (why, row) in <(String, Object)>[
    ('a count that is a text', {'name': 'demo', 'state': 'open', 'needsYou': '2'}),
    ('a count that is a fraction', {'name': 'demo', 'state': 'open', 'needsYou': 2.5}),
    ('a count below none', {'name': 'demo', 'state': 'open', 'needsYou': -3}),
    ('a host that is a number', {'name': 'far', 'state': 'elsewhere', 'host': 7}),
  ]) {
    test('the projects of $why are refused as an answer that cannot be read', () async {
      await answering([row]);

      Object? error;
      try {
        await source.listProjects();
      } on Object catch (caught) {
        error = caught;
      }

      expect(error, isA<PlanningRefusal>(), reason: 'a refusal of the planner\'s answer, never a raw $error');
      expect((error! as PlanningRefusal).name, 'BadAnswer', reason: 'the planner answered what cannot be read');
    });
  }

  test('the projects a planner lists read as they were answered', () async {
    await answering([
      {'name': 'demo', 'state': 'open', 'needsYou': 0},
      {'name': 'far', 'state': 'elsewhere', 'host': 'build'},
    ]);

    final listed = await source.listProjects();

    expect(listed.map((entry) => (entry.name, entry.needsYou, entry.host)), [
      ('demo', 0, null),
      ('far', null, 'build'),
    ]);
  });
}

import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/fake/story_state.dart';

/// The planner's mock mode as recorded by the planner's own test, which fails when the mock answers otherwise.
const _served = 'test/served/mock';

Map<String, dynamic> _read(String name) =>
    jsonDecode(File('$_served/$name').readAsStringSync()) as Map<String, dynamic>;

/// Every recorded page of the stories, in the order served.
List<Map<String, dynamic>> _stories() {
  final stories = <Map<String, dynamic>>[];
  var page = _read('stories.json');
  var count = 1;
  while (true) {
    stories.addAll((page['stories'] as List<dynamic>).cast<Map<String, dynamic>>());
    if (page['next'] == null) return stories;
    page = _read('stories-${++count}.json');
  }
}

void main() {
  final states = (_read('workflow.json')['states'] as List<dynamic>).cast<Map<String, dynamic>>();
  final phases = (_read('workflow.json')['phases'] as List<dynamic>).cast<Map<String, dynamic>>();
  final rule = PlanningStoryRule.of(states, phases)!;

  // Harm: the stand-in names a story's issues behind it, or words the warning, otherwise than the planner does, so the
  // window's tests pass on a board the planner never serves.
  test('the stand-in names the issues behind a story and words the warning as the planner serves it', () {
    var compared = 0;
    var warned = 0;
    for (final story in _stories()) {
      final issues = (story['issues'] as List<dynamic>).cast<Map<String, dynamic>>();
      final behind = rule.behind(
        story['state'] as String,
        [for (final issue in issues) issue['id'] as String],
        [for (final issue in issues) issue['state'] as String],
      );
      final served = [
        for (final warning in (story['warnings'] as List<dynamic>).cast<Map<String, dynamic>>())
          if (warning['kind'] == PlanningStoryRule.behindKind) warning['text'],
      ];
      compared++;
      if (behind.isEmpty) {
        expect(served, isEmpty, reason: '${story['id']} is served a warning the stand-in does not name');
      } else {
        warned++;
        expect(
          [PlanningStoryRule.warning(behind, story['state'] as String)['text']],
          served,
          reason: '${story['id']}: the issues behind it and the words',
        );
      }
    }
    expect(compared, greaterThan(1), reason: 'the recorded stories');
    expect(warned, greaterThan(0), reason: 'a recorded story with issues behind it, or the check proves nothing');
  });

  // Harm: the stand-in settles a story in another state than the planner serves for the same issues, so the window's
  // tests show a board the planner never serves.
  test('the stand-in settles an open story with issues in the state the planner serves', () {
    final closed = {
      for (final state in states)
        if (state['kind'] == 'CLOSED') state['name'],
    };
    var compared = 0;
    for (final story in _stories()) {
      final issues = (story['issues'] as List<dynamic>).cast<Map<String, dynamic>>();
      if (issues.isEmpty || closed.contains(story['state'])) continue;
      compared++;
      expect(
        rule.state([for (final issue in issues) issue['state'] as String]),
        story['state'],
        reason: '${story['id']} stands where its issues put it',
      );
    }
    expect(compared, greaterThan(0), reason: 'a recorded open story with issues, or the check proves nothing');
  });
}

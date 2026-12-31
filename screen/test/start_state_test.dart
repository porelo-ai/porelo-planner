import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/porelo_workflow.dart';
import 'support/story_work_support.dart';
import 'support/whole_work.dart';

Map<String, dynamic> _story(String state) => {
  'id': 'ST1',
  'title': 'A story',
  'state': state,
  'issues': [
    {'id': 'I1', 'repository': 'repo', 'title': 'An issue', 'state': state, 'worker': 'AGENT'},
  ],
};

/// A board of Porelo's own rules with one story in [state].
Map<String, dynamic> _board(String state) => {
  ...poreloBoard([_story(state)]),
  'work': [for (final rule in poreloWork) wholeWorkRule(rule)],
};

void main() {
  Future<ProjectBoard> boardOf(Map<String, dynamic> served) async {
    final source = MockPlanningSource()..boards['demo'] = served;
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(() async {
      board.dispose();
      await source.end();
    });
    await pumpEventQueue();
    return board;
  }

  // Harm: a story ready to be built is sent into an analysis, which no rule of the project lets it start.
  for (final (state, first) in const [
    ('New', 'In analysis'),
    ('Analyzed', 'Under estimation'),
    ('Backlog', 'Implementing'),
    ('Review', 'Reading'),
    // No rule takes it, so the first working state stands.
    ('Finished', 'In analysis'),
  ]) {
    testWidgets('Start work on a story in $state goes first toward $first', (tester) async {
      final board = (await tester.runAsync(() => boardOf(_board(state))))!;
      final host = TestHost();
      addTearDown(host.dispose);
      final wizards = MockWizards();
      final places = RunPlaces(
        board,
        hooks: PlanningStartHooks(
          agents: FakeAgents(),
          machines: (board) => {board: 'laptop'},
          unavailableMachines: (_) => const [],
          wizards: wizards,
        ),
        host: host,
        machine: 'local',
        work: null,
      );
      await tester.pumpWidget(const MaterialApp(home: SizedBox()));
      unawaited(places.start(tester.element(find.byType(SizedBox)), board.stories.single));
      await settle(tester);
      expect(wizards.head, endsWith('$state to $first'));
      await tester.pumpWidget(const SizedBox());
    });
  }

  // Harm: the machine chosen lacks the state chosen before, and its story is sent into an analysis.
  test('a machine without the state chosen starts in the one its own rules take the story to', () async {
    final first = await boardOf({
      ..._board('Backlog'),
      'states': [
        {'name': 'Backlog', 'kind': 'WAITING'},
        {'name': 'Digging', 'kind': 'WORKING'},
      ],
      'work': <Object>[],
    });
    final other = await boardOf(_board('Backlog'));
    final work = planningStoryWork(first, first.stories.single, 'Digging', machines: {first: 'one', other: 'two'});
    addTearDown(work.dispose);
    work.changeMachine(other);
    await pumpEventQueue();
    expect(work.to, 'Implementing');
  });
}

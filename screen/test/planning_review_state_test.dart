import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/planning.dart';

import 'support/porelo_workflow.dart';

void main() {
  final snapshot = PlanningSnapshot.from(
    poreloBoard([
      {
        'id': 'SA',
        'title': 'Analyzed only',
        'state': 'Analyzed',
        'priority': 'High',
        'issues': [
          {'id': 'A1', 'repository': 'repo', 'title': 'An issue', 'state': 'Analyzed', 'blockedBy': <String>[]},
        ],
      },
      {
        'id': 'SR',
        'title': 'In review',
        'state': 'Review',
        'priority': 'High',
        'issues': [
          {'id': 'R1', 'repository': 'repo', 'title': 'An issue', 'state': 'Review', 'blockedBy': <String>[]},
        ],
      },
    ]),
  );
  final stories = {for (final story in snapshot.stories) story.id: story};

  // Harm: work waiting for the person's own next step, an analysis or an estimate, marked as waiting for their review,
  // so the board asks the person to review what holds nothing to review.
  test('under Porelo\'s own rules only Review is review, and an analysis or estimate end shows by its own kind', () {
    final review = planningReviewStates(snapshot);
    expect(review, {'Review'}, reason: 'building, reading and rework end in Review, the latest end');
    final kinds = {for (final state in snapshot.states) state.name: planningStateKind(state, review)};
    expect(kinds['Analyzed'], PlanningStateKind.analysis, reason: 'Analyzed shows by its state');
    expect(kinds['Estimated'], isNot(PlanningStateKind.review), reason: 'nor is an estimate review');
    expect(planningStoryReviewState(snapshot), 'Review', reason: 'the review count keeps its state');
  });

  // Harm: the board takes the state the last work ends in for the review, though the project marks another, so the
  // Review filter and the count ask the person to review what is not ready.
  test('the state the project marks is review, wherever its work rules end', () {
    final board = poreloBoard(const []);
    board['states'] = [
      for (final state in poreloStates)
        {
          ...state,
          'kind': switch (state['name']) {
            'Review' => 'WAITING',
            'Finishing' => 'REVIEW',
            _ => state['kind'],
          },
        },
    ];
    expect(planningStoryReviewState(PlanningSnapshot.from(board)), 'Finishing');
    board['work'] = <Object>[];
    expect(planningStoryReviewState(PlanningSnapshot.from(board)), 'Finishing', reason: 'without a rule too');
  });

  // Harm: the Review filter keeps a story whose analysis waits for the person's next step.
  test('the board keeps an analyzed story under In analysis and never under Review', () {
    final filter = PlanningBoardFilter(
      snapshot.states,
      planningReviewStates(snapshot),
      storyReview: planningStoryReviewState(snapshot),
    );
    expect(filter.states(PlanningFilter.review), ['Review'], reason: 'only the last work\'s end');
    expect(filter.matches(stories['SA']!, PlanningFilter.analysis), isTrue);
    expect(filter.matches(stories['SA']!, PlanningFilter.review), isFalse, reason: 'it waits for no review');
    expect(filter.matches(stories['SR']!, PlanningFilter.review), isTrue);
  });
}

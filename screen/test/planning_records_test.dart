import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show IssueWork, State, Story;
import 'package:porelo_planning/src/plans.dart';

import 'support/whole_answers.dart';
import 'support/read_work.dart';

void main() {
  // Harm: omitted fields manufacture low priority, stopped work, or completed progress.
  test('missing and unknown planning fields remain unsaid', () {
    final story = Story.fromJson(wholeStory({}));
    expect(story.id, isEmpty);
    expect(story.state, isEmpty);
    expect(
      Story.fromJson(
        wholeStory({
          'issues': [
            {'id': 'A'},
          ],
        }),
      ).completedIssues,
      isNull,
    );
    expect(State.fromJson(wholeState({'kind': 'LATER'})).kind, 'LATER');
    expect(Story.fromJson(wholeStory({'priority': 'Urgent'})).priority, 'Urgent');
    expect(Story.fromJson(wholeStory({'issues': <Map<String, dynamic>>[]})).completedIssues, 0);
    final snapshot = boardRead({'revision': 'r1'});
    expect(snapshot.complete, isFalse);
    expect(snapshot.states, isEmpty);
    expect(snapshot.stories, isEmpty);
  });

  // Harm: missing reading metadata becomes an invented round or a false stop signal.
  test('reading metadata preserves reported values and keeps absent fields unsaid', () {
    const none = {
      'issue': 'A',
      'atWork': false,
      'needsYou': false,
      'readingStopped': false,
      'noRunHere': false,
      'attention': 'NONE',
    };
    expect(IssueWork.fromJson(none).roundsDone, isNull);
    expect(IssueWork.fromJson(none).roundsAllowed, isNull);
    for (final flag in ['atWork', 'needsYou', 'readingStopped', 'noRunHere']) {
      expect(() => IssueWork.fromJson({...none, flag: 'false'}), throwsNoAnswer, reason: flag);
      expect(() => IssueWork.fromJson({...none}..remove(flag)), throwsNoAnswer, reason: 'no $flag');
    }
    final reported = IssueWork.fromJson({...none, 'rounds': 2, 'roundsMost': 5, 'readingStopped': true});
    expect(reported.roundsDone, 2);
    expect(reported.roundsAllowed, 5);
    expect(reported.readingStopped, isTrue);
    final zero = IssueWork.fromJson({...none, 'rounds': 0, 'roundsMost': 0});
    expect(zero.roundsDone, 0);
    expect(zero.roundsAllowed, isNull); // The allowance has a minimum of one; completed rounds can be zero.
  });
}

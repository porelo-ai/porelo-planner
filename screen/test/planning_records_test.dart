import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plans.dart';

void main() {
  // Harm: omitted fields manufacture low priority, stopped work, or completed progress.
  test('missing and unknown planning fields remain unsaid', () {
    final story = BoardStory.from({});
    expect(story.id, isEmpty);
    expect(story.state, isEmpty);
    expect(story.priority, isNull);
    expect(story.issuesReported, isFalse);
    expect(story.completedIssues, isNull);
    expect(StoryRun.from({}).atWork, isNull);
    expect(
      BoardStory.from({
        'issues': [
          {'id': 'A'},
        ],
      }).completedIssues,
      isNull,
    );
    expect(BoardState.from({'kind': 'LATER'}).kind, 'LATER');
    expect(BoardStory.from({'priority': 'Urgent'}).priority, 'Urgent');
    expect(BoardStory.from({'issues': <Map<String, dynamic>>[]}).completedIssues, 0);
    expect(StoryRun.from({'atWork': false}).atWork, isFalse);
    final snapshot = BoardSnapshot.from({'states': 'wrong', 'phases': null, 'stories': false});
    expect(snapshot.complete, isFalse);
    expect(snapshot.states, isEmpty);
    expect(snapshot.stories, isEmpty);
  });

  // Harm: missing or malformed reading metadata becomes an invented round or a false stop signal.
  test('reading metadata preserves reported values and keeps absent fields unsaid', () {
    const none = {
      'issue': 'A',
      'atWork': false,
      'needsYou': false,
      'readingStopped': false,
      'noRunHere': false,
      'attention': 'NONE',
    };
    expect(IssueWork.from(none).rounds, isNull);
    expect(IssueWork.from(none).roundsMost, isNull);
    for (final flag in ['atWork', 'needsYou', 'readingStopped', 'noRunHere']) {
      expect(() => IssueWork.from({...none, flag: 'false'}), throwsFormatException, reason: flag);
      expect(() => IssueWork.from({...none}..remove(flag)), throwsFormatException, reason: 'no $flag');
    }
    final malformed = IssueWork.from({...none, 'rounds': '2', 'roundsMost': 4.5});
    expect(malformed.rounds, isNull);
    expect(malformed.roundsMost, isNull);
    final reported = IssueWork.from({...none, 'rounds': 2, 'roundsMost': 5, 'readingStopped': true});
    expect(reported.rounds, 2);
    expect(reported.roundsMost, 5);
    expect(reported.readingStopped, isTrue);
    final zero = IssueWork.from({...none, 'rounds': 0, 'roundsMost': 0});
    expect(zero.rounds, 0);
    expect(zero.roundsMost, isNull); // The allowance has a minimum of one; completed rounds can be zero.
  });
}

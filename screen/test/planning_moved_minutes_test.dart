import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/whole_answers.dart';

void main() {
  // Harm: a moved issue still showing minutes left, which its new state may not have.
  test('a saved move drops the moved issue\'s minutes until the next read', () {
    final board = smallBoard();
    final stories = (board['stories'] as List).cast<Map<String, dynamic>>();
    final first = stories.first;
    final issue = (first['issues'] as List).first as Map<String, dynamic>;
    issue['minutesLeft'] = 30;
    final read = boardRead(board);
    expect(read.stories.first.issues.first.minutesLeft, 30, reason: 'the minutes as read');

    final saved = BoardSnapshot.saved(read, 'r2', {issue['id'] as String: 'Finished'}, const {});

    expect(saved.stories.first.issues.first.minutesLeft, isNull, reason: 'the moved issue');
  });
}

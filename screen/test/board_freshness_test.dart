import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/models.dart';
import 'package:porelo_planning/src/ui/board_freshness.dart';

/// The board's freshness line: a look that failed keeps the board and says so beside it, and a board shown from the
/// planner's last run says it is not yet confirmed; a confirmed board says nothing.
void main() {
  final now = DateTime.utc(2026, 12, 9, 14, 30);

  PlanBoardFreshness freshness(Map<String, dynamic> board) => PlanBoardFreshness.from(board);

  test('a board confirmed and looked at without failure shows no line', () {
    expect(planningFreshnessWords(freshness({'confirmedAt': '2026-12-09T14:29:00Z'}), now), isNull);
  });

  test('a planner that says nothing of freshness shows no line', () {
    expect(planningFreshnessWords(freshness({}), now), isNull, reason: 'an older planner must not show unconfirmed');
  });

  test('a board shown from the last run says it is not yet confirmed', () {
    expect(
      planningFreshnessWords(freshness({'confirmedAt': null}), now),
      'Shown from the planner’s last run; not yet confirmed by the tracker.',
    );
  });

  test('a rate limit names the time the board was confirmed and the next look', () {
    final words = planningFreshnessWords(
      freshness({
        'confirmedAt': '2026-12-09T14:02:00Z',
        'lookFailure': {'kind': 'RateLimited', 'message': 'API rate limit exceeded', 'retryAt': '2026-12-09T14:35:00Z'},
      }),
      now,
    )!;
    final confirmed = DateTime.utc(2026, 12, 9, 14, 2).toLocal();
    final next = DateTime.utc(2026, 12, 9, 14, 35).toLocal();
    String two(int value) => value.toString().padLeft(2, '0');
    expect(words, contains('API rate limit exceeded'), reason: 'the tracker’s own words');
    expect(words, contains('confirmed at ${two(confirmed.hour)}:${two(confirmed.minute)}'), reason: 'the board stands');
    expect(
      words,
      contains('Next look at ${two(next.hour)}:${two(next.minute)}'),
      reason: 'when the planner asks again',
    );
  });

  test('an unreachable tracker keeps the board and says the planner looks again', () {
    final words = planningFreshnessWords(
      freshness({
        'confirmedAt': '2026-12-09T14:02:00Z',
        'lookFailure': {'kind': 'Unreachable', 'message': 'connection reset'},
      }),
      now,
    )!;
    expect(words, startsWith('The tracker cannot be reached (connection reset); the board stands as confirmed at'));
  });

  test('a whole board without the keys keeps the freshness the planner said before', () {
    final said = PlanningSnapshot.from({
      'confirmedAt': '2026-12-09T14:02:00Z',
      'lookFailure': {'kind': 'Unreachable', 'message': 'down'},
    });
    final silent = PlanningSnapshot.from({'revision': 'r2'});

    final kept = PlanningSnapshot.keeping(silent, said);

    expect(kept.freshness.failure?.kind, 'Unreachable', reason: 'a list read does not clear a failed look');
  });

  test('a whole board that says it is confirmed with no failure clears a failure said before', () {
    final failed = PlanningSnapshot.from({
      'confirmedAt': '2026-12-09T14:02:00Z',
      'lookFailure': {'kind': 'Unreachable', 'message': 'down'},
    });
    final answered = PlanningSnapshot.from({'confirmedAt': '2026-12-09T14:29:00Z'});

    final kept = PlanningSnapshot.keeping(answered, failed);

    expect(kept.freshness.failure, isNull, reason: 'a look that answered ends the failure line');
    expect(planningFreshnessWords(kept.freshness, now), isNull);
  });

  test('a garbled confirmed time says nothing rather than that the board is unconfirmed', () {
    expect(planningFreshnessWords(freshness({'confirmedAt': 'garbage'}), now), isNull);
  });

  test('a confirmed time of another day names its date', () {
    final words = planningFreshnessWords(
      freshness({
        'confirmedAt': '2026-12-07T12:00:00Z',
        'lookFailure': {'kind': 'Unreachable', 'message': 'down'},
      }),
      now,
    )!;
    expect(words, contains('confirmed at 2026-12-07 '), reason: 'a time alone would read as today');
  });

  test('a rate limit whose wait has passed names no next look in the past', () {
    final words = planningFreshnessWords(
      freshness({
        'confirmedAt': '2026-12-09T14:02:00Z',
        'lookFailure': {'kind': 'RateLimited', 'message': 'limit', 'retryAt': '2026-12-09T14:10:00Z'},
      }),
      now,
    )!;
    expect(words, isNot(contains('Next look at')));
  });

  testWidgets('a failed look shows as a line, never as a dialog', (tester) async {
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: BoardFreshnessLine(
            now: now,
            freshness: freshness({
              'confirmedAt': '2026-12-09T14:02:00Z',
              'lookFailure': {'kind': 'Refused', 'message': 'Resource not accessible by integration'},
            }),
          ),
        ),
      ),
    );

    expect(find.byKey(const Key('planning-look-failure')), findsOneWidget, reason: 'the line beside the board');
    expect(find.byType(Dialog), findsNothing, reason: 'the board stays usable');
  });
}

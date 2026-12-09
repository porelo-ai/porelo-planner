import 'package:flutter/material.dart';

import '../models.dart';
import '../plan_keys.dart';
import 'board_problems.dart';

/// The board's freshness as one line beside it, never as a dialog: why the planner's last look at the tracker failed,
/// with the board standing as it was confirmed, or that the board is the planner's picture from its last run.
class BoardFreshnessLine extends StatelessWidget {
  /// Takes what the planner said of the board's freshness, and the time now for the words' clock.
  const BoardFreshnessLine({required this.freshness, this.now, super.key});

  /// What the planner said.
  final PlanBoardFreshness freshness;

  /// The time the words are said at; the system's when null.
  final DateTime? now;

  @override
  Widget build(BuildContext context) {
    final words = planningFreshnessWords(freshness, now ?? DateTime.now());
    if (words == null) return const SizedBox.shrink();
    return freshness.failure == null
        ? Text(words, key: const Key('planning-unconfirmed'))
        : FailureLine(words, textKey: const Key('planning-look-failure'));
  }
}

/// What the line says of [freshness] at [now], or null where the board is confirmed and its last look worked.
String? planningFreshnessWords(PlanBoardFreshness freshness, DateTime now) {
  if (!freshness.reported) return null;
  final confirmed = freshness.confirmedAt;
  final standing = confirmed == null
      ? 'the board stands as last shown, not yet confirmed'
      : 'the board stands as confirmed at ${_clock(confirmed, now)}';
  final failure = freshness.failure;
  if (failure == null) {
    return confirmed == null ? 'Shown from the planner’s last run; not yet confirmed by the tracker.' : null;
  }
  final said = failure.message.isEmpty ? '' : ' (${failure.message})';
  return switch (failure.kind) {
    'RateLimited' =>
      'The tracker’s rate limit is reached$said; $standing. '
          '${failure.retryAt == null || !failure.retryAt!.isAfter(now) ? 'The planner looks again when the limit allows.' : 'Next look at ${_clock(failure.retryAt!, now)}.'}',
    'Unreachable' => 'The tracker cannot be reached$said; $standing. The planner looks again.',
    _ => 'The tracker refused the look$said; $standing.',
  };
}

/// [at] in local time: its hour and minute on [now]'s day, else its date too.
String _clock(DateTime at, DateTime now) {
  final local = at.toLocal();
  final today = now.toLocal();
  final words = planEndWords(local);
  return local.year == today.year && local.month == today.month && local.day == today.day ? words.substring(11) : words;
}

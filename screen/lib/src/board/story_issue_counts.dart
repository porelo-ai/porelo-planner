import 'package:porelo_contracts_planner/planner.dart' show Issue, State, Story;

import 'board_models.dart';

/// A story's issues counted by where they stand, each once: what is left to build of them, and what holds it back.
class StoryIssueCounts {
  StoryIssueCounts._(this.states, this.blocked, this.sizes, this.unsized, this.left, this.minutes, this.unestimated);

  /// Each state of the workflow with its issues that are not blocked; one in a state the workflow lacks is in none.
  final Map<String, int> states;

  /// The issues left to build that an open blocker or a wait holds back.
  final int blocked;

  /// Each size of the issues left to build, smallest first, only those that occur.
  final Map<String, int> sizes;

  /// The issues left to build without a size.
  final int unsized;

  /// The issues left to build, neither closed nor in review, the blocked ones included.
  final int left;

  /// The minutes left over the issues left to build that have them; null when none has.
  final double? minutes;

  /// The issues left to build without minutes.
  final int unestimated;
}

/// Counts the issues of a board's stories from the issues themselves, reading the board's blockers once.
class StoryIssueCounter {
  /// Reads the workflow's [states], the states in [review] and, of [issues], every issue the board holds, those that
  /// hold another back.
  StoryIssueCounter(List<State> states, this.review, Iterable<Issue> issues)
    : _states = [for (final state in states) state.name],
      _closed = {
        for (final state in states)
          if (state.kind == 'CLOSED') state.name,
      } {
    for (final issue in issues) {
      if (_building(issue)) _holding.add(issue.id);
    }
  }

  static const _sizes = ['XS', 'S', 'M', 'L', 'XL'];

  /// The states that wait for the person's review.
  final Set<String> review;

  final List<String> _states;
  final Set<String> _closed;
  final Set<String> _holding = {};
  final Map<Story, StoryIssueCounts?> _counted = Map.identity();

  bool _building(Issue issue) => !_closed.contains(issue.state) && !review.contains(issue.state);

  /// The counts of [story]'s issues; null when the board does not hold them whole, so no part is told as the whole.
  StoryIssueCounts? story(Story story) =>
      _counted.putIfAbsent(story, () => story.issuesWhole ? count(story.issues) : null);

  /// The counts of [issues], each id once.
  StoryIssueCounts count(List<Issue> issues) {
    final states = {for (final state in _states) state: 0};
    final sizes = <String, int>{};
    var (blocked, left, unsized, unestimated) = (0, 0, 0, 0);
    double? minutes;
    for (final issue in _once(issues)) {
      final building = _building(issue);
      // An issue in review or closed is built, so nothing holds it back any more.
      if (building && (issue.blockedBy.any(_holding.contains) || issue.waitsHolding.isNotEmpty)) {
        blocked++;
      } else if (states[issue.state] case final count?) {
        states[issue.state] = count + 1;
      }
      if (!building) continue;
      left++;
      if (_sizes.contains(issue.sizeName)) {
        sizes[issue.sizeName] = (sizes[issue.sizeName] ?? 0) + 1;
      } else {
        unsized++;
      }
      if (issue.minutesOpen case final own?) {
        minutes = (minutes ?? 0) + own;
      } else {
        unestimated++;
      }
    }
    return StoryIssueCounts._(
      states,
      blocked,
      {for (final size in _sizes) size: ?sizes[size]},
      unsized,
      left,
      minutes,
      unestimated,
    );
  }
}

Iterable<Issue> _once(List<Issue> issues) => {for (final issue in issues) issue.id: issue}.values;

/// The minutes left of [story]'s issues, its sub-issues among them, each once, from which the end of its work is
/// proposed; null when none has any or the board does not hold its issues whole. Only an issue left to build has
/// minutes left.
double? storyMinutesLeft(Story? story) {
  if (story == null || !story.issuesWhole) return null;
  final minutes = _once(story.issues).map((issue) => issue.minutesOpen).nonNulls;
  return minutes.isEmpty ? null : minutes.reduce((sum, own) => sum + own);
}

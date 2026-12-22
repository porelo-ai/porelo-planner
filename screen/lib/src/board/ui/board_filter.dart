import 'package:porelo_contracts_planner/planner.dart' show Issue, State, Story;

import '../story_issue_counts.dart';
import 'planning_state_kind.dart';
import '../board_place.dart';

/// The state group a filter keeps, or null for a filter that is not one state group.
StateGroup? _group(PlanningFilter filter) => switch (filter) {
  PlanningFilter.implementing => StateGroup.implementing,
  PlanningFilter.analysis => StateGroup.analysis,
  PlanningFilter.backlog => StateGroup.backlog,
  PlanningFilter.estimated => StateGroup.estimated,
  PlanningFilter.idea => StateGroup.idea,
  PlanningFilter.blocked || PlanningFilter.review => null,
};

/// The board's filters over one workflow: which it can use, which states each keeps, and which stories match.
class WorkflowFilter {
  /// Reads the workflow's [states] with [review] the states that wait for the person's review, and [storyReview]
  /// the state a story waits in for it; [issues] are every issue the board holds, whose states tell what is blocked.
  WorkflowFilter(List<State> states, this.review, {this.storyReview, Iterable<Issue> issues = const []})
    : _kinds = {for (final state in states) state.name: planningStateKind(state, review)},
      _counter = StoryIssueCounter(states, review, issues);

  /// The states that wait for the person's review.
  final Set<String> review;

  /// The state a story waits in for the person's review, or null when the workflow has none.
  final String? storyReview;

  final Map<String, StateGroup> _kinds;
  final StoryIssueCounter _counter;

  /// The workflow's states [filter] keeps, in workflow order; for Blocked none, since a
  /// blocked issue is told by its blockers and not by its state.
  List<String> states(PlanningFilter filter) {
    final group = _group(filter);
    return [
      for (final MapEntry(key: name, value: kind) in _kinds.entries)
        if (switch (filter) {
          PlanningFilter.review => review.contains(name),
          PlanningFilter.blocked => false,
          _ => kind == group,
        })
          name,
    ];
  }

  /// Whether the board can use [filter]: a state group needs a state of the workflow in it.
  bool usable(PlanningFilter filter) =>
      filter == PlanningFilter.review ? storyReview != null : _group(filter) == null || states(filter).isNotEmpty;

  /// The filters the board can use, in the order the filter row shows them.
  List<PlanningFilter> get filters => [
    for (final filter in PlanningFilter.values)
      if (usable(filter)) filter,
  ];

  /// The counts of [story]'s issues; null when they are not all known.
  StoryIssueCounts? countsOf(Story story) => _counter.story(story);

  /// Whether [story] has an issue [filter] keeps, counted from its issues; null when they are not all known.
  bool? matches(Story story, PlanningFilter filter) {
    // Only a story as a whole is reviewed, so the filter keeps the stories standing in the review state, which
    // needs none of its issues.
    if (filter == PlanningFilter.review) return storyReview != null && story.state == storyReview;
    final counts = _counter.story(story);
    if (counts == null) return null;
    return filter == PlanningFilter.blocked
        ? counts.blocked > 0
        : states(filter).any((state) => (counts.states[state] ?? 0) > 0);
  }

  /// Whether [story] stays on a board filtered by [filter]: one whose issues are not all known stays under none that
  /// asks for them.
  bool keeps(Story story, PlanningFilter? filter) => filter == null || (matches(story, filter) ?? false);

  /// How many of [stories] have issues that are not all known.
  int unknown(Iterable<Story> stories) => stories.where((story) => _counter.story(story) == null).length;

  /// How many of [stories] each usable filter keeps; partial when some stories' issues are not all known, so the count
  /// is the least.
  Map<PlanningFilter, FilterCount> counts(Iterable<Story> stories) {
    final listed = stories.toList();
    final unknown = this.unknown(listed);
    return {
      for (final filter in filters)
        filter: FilterCount(
          listed.where((story) => matches(story, filter) == true).length,
          filter == PlanningFilter.review ? 0 : unknown,
        ),
    };
  }
}

/// How many stories a filter keeps, and how many it could not tell.
class FilterCount {
  /// Takes the stories counted and those whose issues are not all known.
  const FilterCount(this.stories, this.unknown);

  /// The stories that have an issue of the filter.
  final int stories;

  /// The stories whose issues are not all known, in no count.
  final int unknown;

  /// Whether [stories] is only the least, since some issues are unknown.
  bool get partial => unknown > 0;
}

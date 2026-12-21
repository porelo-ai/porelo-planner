import 'package:flutter/foundation.dart';

import '../shared/hooks.dart';
import '../shared/place_text.dart';

/// Which stories the board shows by where their issues stand; each value keeps the stories with at least one issue of
/// it.
///
/// A state group gathers the workflow's states by what they mean, since a workflow names its states itself; a group
/// the workflow has no state for cannot be used, and the screen then falls back to no filter.
enum PlanningFilter {
  /// Stories with issues being built, in a working state of building.
  implementing,

  /// Stories with issues in analysis or estimation.
  analysis,

  /// Stories with issues an open issue blocks.
  blocked,

  /// Stories with issues waiting for the person's review, as the work rules define review.
  review,

  /// Stories with issues in the backlog.
  backlog,

  /// Stories with estimated issues.
  estimated,

  /// Stories with issues that are ideas.
  idea,
}

/// Where the board's pages stand: the board with its filter, or a story or an issue opened from it, or an analysis
/// opened from the board or from a story.
@immutable
class BoardPlace extends PlanningPlace {
  /// Takes the place; all absent is the board of the chosen project, unfiltered.
  const BoardPlace({super.project, super.source, super.story, super.issue, this.filter, this.analysis});

  /// The place [text] names; the board for a text of another version or one that names none.
  factory BoardPlace.of(String? text) {
    final parts = placeParts(text);
    final story = parts['story'];
    return BoardPlace(
      project: parts['project'],
      source: parts['source'],
      story: story,
      issue: story == null ? null : parts['issue'],
      filter: PlanningFilter.values.where((each) => each.name == parts['filter']).firstOrNull,
      analysis: parts['analysis'],
    );
  }

  @override
  String get written => placeText({
    'project': ?project,
    'source': ?source,
    'story': ?story,
    'issue': ?issue,
    'filter': ?filter?.name,
    'analysis': ?analysis,
  });

  /// The board's filter, or null to show every story; kept on a story or an issue for the way back.
  final PlanningFilter? filter;

  /// The analysis opened, over the story or the board it was opened from, to which its way back returns; null for none.
  final String? analysis;

  /// This place with [analysis] opened over it.
  BoardPlace analyzing(String analysis) =>
      BoardPlace(project: project, source: source, story: story, issue: issue, filter: filter, analysis: analysis);

  /// The place the analysis was opened from.
  BoardPlace get beneath => BoardPlace(project: project, source: source, story: story, issue: issue, filter: filter);

  /// The board as it stands, showing the stories [filter] keeps, or every story.
  BoardPlace filtered(PlanningFilter? filter) =>
      BoardPlace(project: project, source: source, story: story, issue: issue, filter: filter);

  @override
  BoardPlace to({String? project, String? source, String? story, String? issue}) =>
      BoardPlace(project: project, source: source, story: story, issue: issue, filter: filter);

  @override
  bool operator ==(Object other) =>
      other is BoardPlace &&
      other.project == project &&
      other.source == source &&
      other.story == story &&
      other.issue == issue &&
      other.filter == filter &&
      other.analysis == analysis;

  @override
  int get hashCode => Object.hash(project, source, story, issue, filter, analysis);

  @override
  String toString() =>
      'BoardPlace(project: $project, source: $source, story: $story, issue: $issue, filter: ${filter?.name}, '
      'analysis: $analysis)';
}

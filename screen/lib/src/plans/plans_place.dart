import 'package:flutter/foundation.dart';

import '../shared/hooks.dart';
import '../shared/place_text.dart';

/// What the plans' pages show.
enum PlansView {
  /// Every plan the machine's planner keeps, of every project it plans, from which a plan is opened.
  plans,

  /// One plan: each agent's lane over time, with the issues placed on it.
  plan,
}

/// Where the plans' pages stand: every plan of the machine, one plan of a project, or a story or an issue opened from
/// that plan.
@immutable
class PlansPlace extends PlanningPlace {
  /// Takes the place; all absent is every plan the machine's planner keeps.
  const PlansPlace({super.project, super.source, super.story, super.issue, this.view = PlansView.plans, this.plan});

  /// The place [text] names; the machine's plans for a text of another version or one that names none.
  factory PlansPlace.of(String? text) {
    final parts = placeParts(text);
    final story = parts['story'];
    return PlansPlace(
      project: parts['project'],
      source: parts['source'],
      story: story,
      issue: story == null ? null : parts['issue'],
      view: PlansView.values.where((each) => each.name == parts['view']).firstOrNull ?? PlansView.plans,
      plan: parts['plan'],
    );
  }

  @override
  String get written => placeText({
    'project': ?project,
    'source': ?source,
    'story': ?story,
    'issue': ?issue,
    'view': view.name,
    'plan': ?plan,
  });

  /// The view shown; on a story or an issue, the view it was opened from.
  final PlansView view;

  /// The plan opened, by its id, or null for the project's plan not named.
  final String? plan;

  @override
  PlansPlace to({String? project, String? source, String? story, String? issue}) =>
      PlansPlace(project: project, source: source, story: story, issue: issue, view: view, plan: plan);

  @override
  bool operator ==(Object other) =>
      other is PlansPlace &&
      other.project == project &&
      other.source == source &&
      other.story == story &&
      other.issue == issue &&
      other.view == view &&
      other.plan == plan;

  @override
  int get hashCode => Object.hash(project, source, story, issue, view, plan);

  @override
  String toString() =>
      'PlansPlace(project: $project, source: $source, story: $story, issue: $issue, view: ${view.name}, plan: $plan)';
}

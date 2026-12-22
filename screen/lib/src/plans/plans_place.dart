import 'package:flutter/foundation.dart';

import '../shared/hooks.dart';
import '../shared/place_text.dart';

/// What the plans' pages show.
enum PlansView {
  /// Every plan the machine's planner keeps, of every project it plans, from which a plan is opened.
  plans,

  /// One plan: each agent's lane over time, with the issues placed on it.
  plan,

  /// The analysis of a plan's draft.
  analysis,

  /// The variants of one plan's inputs, kept by the person and compared by each story's ends.
  variants,
}

/// Where the plans' pages stand: every plan of the machine, one plan of a project, or a story or an issue opened from
/// that plan.
@immutable
class PlansPlace extends PlanningPlace {
  /// Takes the place; all absent is every plan the machine's planner keeps.
  const PlansPlace({
    super.project,
    super.source,
    super.story,
    super.issue,
    this.view = PlansView.plans,
    this.plan,
    this.analysis,
  });

  /// The place [text] names; the machine's plans for a text of another version, one that names none or one that names
  /// variants of no plan.
  factory PlansPlace.of(String? text) {
    final parts = placeParts(text);
    final story = parts['story'];
    final view = PlansView.values.where((each) => each.name == parts['view']).firstOrNull ?? PlansView.plans;
    return PlansPlace(
      project: parts['project'],
      source: parts['source'],
      story: story,
      issue: story == null ? null : parts['issue'],
      view: view == PlansView.variants && parts['plan'] == null ? PlansView.plans : view,
      plan: parts['plan'],
      analysis: parts['analysis'],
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
    'analysis': ?analysis,
  });

  /// The view shown; on a story or an issue, the view it was opened from.
  final PlansView view;

  /// The plan opened, by its id, or null for the project's plan not named; always named in the view
  /// [PlansView.variants], whose variants are that plan's alone.
  final String? plan;

  /// The analysis of [plan]'s draft, by its id: shown in the view [PlansView.analysis], and the one its plan's page
  /// returns to in the view [PlansView.plan], kept through [PlansView.variants]; null for none.
  final String? analysis;

  /// The page of [plan] itself, with the way back to its [analysis] kept.
  PlansPlace get asPlan =>
      PlansPlace(project: project, source: source, view: PlansView.plan, plan: plan, analysis: analysis);

  @override
  PlansPlace to({String? project, String? source, String? story, String? issue}) => PlansPlace(
    project: project,
    source: source,
    story: story,
    issue: issue,
    view: view,
    plan: plan,
    analysis: analysis,
  );

  @override
  bool operator ==(Object other) =>
      other is PlansPlace &&
      other.project == project &&
      other.source == source &&
      other.story == story &&
      other.issue == issue &&
      other.view == view &&
      other.plan == plan &&
      other.analysis == analysis;

  @override
  int get hashCode => Object.hash(project, source, story, issue, view, plan, analysis);

  @override
  String toString() =>
      'PlansPlace(project: $project, source: $source, story: $story, issue: $issue, view: ${view.name}, plan: $plan, '
      'analysis: $analysis)';
}

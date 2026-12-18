import '../board/board_place.dart';
import '../plans/plans_place.dart';
import '../shared/hooks.dart';

/// The version the text of a place starts with; a text of another version opens the board.
const _version = '1';

/// [place] as the block's own text, which the window keeps and never reads.
String planningPlaceWritten(PlanningPlace place) {
  final parts = {
    'project': ?place.project,
    'source': ?place.source,
    'story': ?place.story,
    'issue': ?place.issue,
    ...switch (place) {
      PlansPlace(:final view, :final plan) => {'view': view.name, 'plan': ?plan},
      BoardPlace(:final filter) => {'filter': ?filter?.name},
      _ => const <String, String>{},
    },
  };
  return parts.isEmpty ? _version : '$_version?${Uri(queryParameters: parts).query}';
}

/// The place [text] names; the board for a text of another version or one that names none.
PlanningPlace planningPlaceOf(String? text) {
  if (text == null) return const BoardPlace();
  final cut = text.indexOf('?');
  if ((cut < 0 ? text : text.substring(0, cut)) != _version) return const BoardPlace();
  final Map<String, String> parts;
  try {
    parts = cut < 0 ? const {} : Uri.splitQueryString(text.substring(cut + 1));
  } on Object catch (_) {
    // A broken percent-escape throws an ArgumentError, broken UTF-8 a FormatException: neither names a place.
    return const BoardPlace();
  }
  final story = parts['story'];
  final issue = story == null ? null : parts['issue'];
  final (project, source) = (parts['project'], parts['source']);
  return switch (parts['view']) {
    'plan' || 'plans' => PlansPlace(
      project: project,
      source: source,
      story: story,
      issue: issue,
      view: parts['view'] == 'plan' ? PlansView.plan : PlansView.plans,
      plan: parts['plan'],
    ),
    _ => BoardPlace(
      project: project,
      source: source,
      story: story,
      issue: issue,
      filter: PlanningFilter.values.where((each) => each.name == parts['filter']).firstOrNull,
    ),
  };
}

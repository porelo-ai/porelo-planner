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
    if (place.view != PlanningView.board) 'view': place.view.name,
    'filter': ?place.filter?.name,
    'plan': ?place.plan,
  };
  return parts.isEmpty ? _version : '$_version?${Uri(queryParameters: parts).query}';
}

/// The place [text] names; the board for a text of another version or one that names none.
PlanningPlace planningPlaceOf(String? text) {
  if (text == null) return const PlanningPlace();
  final cut = text.indexOf('?');
  if ((cut < 0 ? text : text.substring(0, cut)) != _version) return const PlanningPlace();
  final Map<String, String> parts;
  try {
    parts = cut < 0 ? const {} : Uri.splitQueryString(text.substring(cut + 1));
  } on Object catch (_) {
    // A broken percent-escape throws an ArgumentError, broken UTF-8 a FormatException: neither names a place.
    return const PlanningPlace();
  }
  final view = PlanningView.values.where((each) => each.name == parts['view']).firstOrNull;
  final story = parts['story'];
  return PlanningPlace(
    project: parts['project'],
    source: parts['source'],
    story: story,
    issue: story == null ? null : parts['issue'],
    view: view ?? PlanningView.board,
    filter: PlanningFilter.values.where((each) => each.name == parts['filter']).firstOrNull,
    plan: parts['plan'],
  );
}

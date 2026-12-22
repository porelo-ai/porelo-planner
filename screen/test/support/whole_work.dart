/// The planner's answers about work made whole for a test that names only the members it is about: each helper puts in
/// the members the contract requires and the test left out, and leaves every member the test names as it is.
library;

export 'package:porelo_planning/src/fake/mock_work.dart' hide mockIssueWork, mockWorkOf;

/// A work rule with the members [named].
Map<String, dynamic> wholeWorkRule(Map<String, dynamic> named) => {
  'from': <String>[],
  'then': null,
  'blocked': null,
  'per': 'story',
  'modes': <String>[],
  'order': '',
  'models': <String, dynamic>{},
  ...named,
};

/// A project's running work with the members [named], each run, item and stock in it made whole.
Map<String, dynamic> wholeProjectWork(Map<String, dynamic> named) {
  List<Map<String, dynamic>> records(String field, Map<String, dynamic> missing) => [
    for (final each in ((named[field] ?? <Object>[]) as List).cast<Map<String, dynamic>>()) {...missing, ...each},
  ];
  return {
    ...named,
    'needsYou': records('needsYou', {'since': '2026-12-07T19:00:00Z'}),
    'runs': records('runs', {'since': '2026-12-07T19:00:00Z', 'tasks': <Object>[], 'keysWanted': 0}),
    if (named.containsKey('planStocks')) 'planStocks': records('planStocks', {'needsYou': false}),
  };
}

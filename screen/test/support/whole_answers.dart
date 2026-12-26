/// The planner's answers made whole for a test that names only the members it is about: each helper puts in the members
/// the contract requires and the test left out, and leaves every member the test names as it is.
library;

import 'package:porelo_contracts_planner/planner.dart' show Plan;
import 'package:porelo_planning/src/plans/plan_read.dart';
import 'package:porelo_planning/src/fake/whole_answers.dart';

export 'package:porelo_planning/src/fake/whole_answers.dart';

/// A tracker behind the adapter `github`, whose product has a name to show.
const gitHubTracker = <String, dynamic>{'kind': 'adapter', 'adapter': 'github', 'displayName': 'GitHub'};

/// A held save with the members [named].
Map<String, dynamic> wholeHeldSave(Map<String, dynamic> named) => {
  'saves': [named['id']],
  'reason': '',
  'changes': <Object>[],
  'tries': <Object>[],
  'settledByMaker': false,
  'earlier': false,
  'resendable': false,
  'commands': <Object>[],
  ...named,
};

/// The answer of a queued save with the members [named].
Map<String, dynamic> wholeSaveQueued(Map<String, dynamic> named) => {'items': <Object>[], ...named};

/// The preview of a move with the members [named].
Map<String, dynamic> wholeMovePreview(Map<String, dynamic> named) => {
  'revision': '',
  'digest': '',
  'targets': <Object>[],
  'issues': <Object>[],
  'stories': <Object>[],
  ...named,
  'warnings': [
    for (final warning in (named['warnings'] as List? ?? const []).cast<Map<String, dynamic>>())
      {'item': '', 'from': '', 'to': '', 'issues': <Object>[], 'skipped': <String>[], ...warning},
  ],
};

/// The preview of a correction with the members [named].
Map<String, dynamic> wholeCorrectionPreview(Map<String, dynamic> named) => {
  'revision': '',
  'digest': '',
  'targets': <Object>[],
  'story': null,
  'issue': null,
  'repository': null,
  'warning': '',
  'from': '',
  'to': '',
  'calls': <Object>[],
  ...named,
};

/// A plan, as getPlan or a draft names it, with the members [named]; a story that names no baseline was promised the
/// end it has.
Map<String, dynamic> wholePlan(Map<String, dynamic> named) => wholePlacements({
  'held': <Object>[],
  'calibration': {'factor': 1, 'source': 'NONE', 'stories': 0, 'plans': 0},
  ...named,
  'bounds': wholePlanBounds(named['bounds'] as Map<String, dynamic>?),
  'stories': [
    for (final story in (named['stories'] as List).cast<Map<String, dynamic>>())
      <String, dynamic>{
        'baseline': {'at': story['endByEstimates'], 'end': story['endByEstimates']},
        'milestones': <String>[],
        ...story,
      },
  ],
});

/// A plan's bounds with the members [named].
Map<String, dynamic> wholePlanBounds([Map<String, dynamic>? named]) => {
  'end': '2026-01-02T06:00:00Z',
  'tokens': 600000000,
  ...?named,
};

/// A plan's draft with the members [named], its plan whole.
Map<String, dynamic> wholePlanDraft(Map<String, dynamic> named) => {
  'made': '2026-01-01T08:00:00Z',
  ...named,
  'plan': wholePlan(named['plan'] as Map<String, dynamic>),
};

/// The plan [named], made whole, as its picture draws it.
PlanRead planRead(Map<String, dynamic> named) => PlanRead(Plan.fromJson(wholePlan(named)));

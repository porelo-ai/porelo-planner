/// A small plan for the plan picture's tests: one lane, an issue of no story first and an issue of a story after it.
library;

import 'whole_answers.dart';

/// The plan as getPlan answers it: the lane Core holds `B900` of no story from 08:00 to 09:00 and `ST9:A1` from 09:00
/// to 10:00; [mostSubAgents] names the lane's most sub-agents from an analysis, none before one; [notAnalyzed] marks
/// `ST9:A1` as placed before an analysis.
Map<String, dynamic> smallPlanJson({int? mostSubAgents, bool notAnalyzed = false}) => wholePlan({
  'id': 'small',
  'name': 'The small round',
  'state': 'RUNNING',
  'revision': 3,
  'bounds': {'end': '2026-01-02T06:00:00Z', 'tokens': 1000000},
  'held': <Object>[],
  'stories': [
    {
      'story': 'ST9',
      'endByEstimates': '2026-01-01T10:00:00Z',
      'title': 'A story of the plan',
      'milestones': <String>[],
    },
    {'issue': 'B900', 'endByEstimates': '2026-01-01T09:00:00Z', 'title': 'Work of no story', 'milestones': <String>[]},
  ],
  'placements': [
    {
      'group': 'B900',
      'lane': 'Core',
      'repository': 'porelo',
      'kind': 'GROUP',
      'order': 0,
      'reason': {'code': 'LANE_FREE', 'text': 'Its lane is free.'},
      'start': '2026-01-01T08:00:00Z',
      'end': '2026-01-01T09:00:00Z',
      'title': 'Work of no story',
    },
    {
      'group': 'ST9:A1',
      'lane': 'Core',
      'repository': 'porelo',
      'kind': 'GROUP',
      'order': 1,
      'reason': notAnalyzed
          ? {'code': 'NOT_ANALYZED', 'text': 'Not analyzed yet.'}
          : {'code': 'LANE_FREE', 'text': 'Its lane is free.'},
      'start': '2026-01-01T09:00:00Z',
      'end': '2026-01-01T10:00:00Z',
      'title': 'An issue of the story',
    },
  ],
  if (mostSubAgents != null)
    'lanes': [
      {'lane': 'Core', 'subAgentsMost': mostSubAgents},
    ],
});

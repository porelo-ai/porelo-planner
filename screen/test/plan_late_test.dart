import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanEvent, PlanPlacement;
import 'package:porelo_planning/src/plans/plan_durations.dart';
import 'package:porelo_planning/src/plans/plan_late.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';

final _now = DateTime.utc(2026, 1, 1, 16);
final _durations = PlanDurations.fromRows([
  ['porelo', 'M', 60],
]);

PlanPlaced _placed(String reason, {String? start, String size = 'M'}) => PlanPlaced(
  PlanPlacement.fromJson({
    'group': 'ST1:IS1',
    'issue': 'IS1',
    'lane': 'Agent Core',
    'repository': 'porelo',
    'kind': 'GROUP',
    'order': 1,
    'reason': {'code': reason, 'text': 'Why.'},
    'start': ?start,
    'size': size,
  }),
);

PlanEvent _placedEvent(String? start, {String reason = 'AT_WORK', String at = '2026-01-01T14:00:00Z'}) =>
    PlanEvent.fromJson({
      'revision': 3,
      'at': at,
      'kind': 'PLACED',
      'maker': {'kind': 'PLANNER'},
      'reason': {'code': reason, 'text': 'Why.'},
      'subject': 'ST1:IS1',
      'change': {'start': ?start},
    });

void main() {
  test('a running issue past its size\'s 80th percentile is marked, one within it is not', () {
    // Harm: the person misses an issue that runs far over what its size takes, or is warned of one on time.
    final over = planLate(_placed('AT_WORK', start: '2026-01-01T14:30:00Z'), const [], _durations, _now)!;
    expect(over.p80, const Duration(minutes: 60));
    expect(over.running, const Duration(minutes: 90));
    expect(planLate(_placed('AT_WORK', start: '2026-01-01T15:30:00Z'), const [], _durations, _now), isNull);
  });

  test('an issue at its gate keeps its mark from the start its placement had while at work', () {
    // Harm: the mark goes the moment the issue is pushed, while its Build still runs late.
    final events = [_placedEvent('2026-01-01T14:30:00Z')];
    expect(planLate(_placed('WAITS_AT_GATE'), events, _durations, _now)?.running, const Duration(minutes: 90));
  });

  test('an issue placed from now while at work is timed from the first placement of its stretch at work', () {
    // Harm: the planner places an issue whose estimate counts only what is left from now, so its placement's start
    // moves on with every reading and the mark never comes.
    final events = [
      _placedEvent('2026-01-01T12:00:00Z', reason: 'LANE_BUSY'),
      _placedEvent('2026-01-01T14:20:00Z', at: '2026-01-01T14:20:00Z'),
      _placedEvent('2026-01-01T15:50:00Z', at: '2026-01-01T15:50:00Z'),
    ];
    final late = planLate(_placed('AT_WORK', start: '2026-01-01T15:50:00Z'), events, _durations, _now)!;
    expect(late.running, const Duration(minutes: 100));
    final again = [...events, _placedEvent(null, reason: 'LANE_BUSY'), _placedEvent('2026-01-01T15:30:00Z')];
    expect(
      planLate(_placed('AT_WORK', start: '2026-01-01T15:50:00Z'), again, _durations, _now),
      isNull,
      reason: 'a new stretch at work starts its time anew',
    );
  });

  test('an issue whose stretch at work lies before the kept events is timed at least from the first kept one', () {
    // Harm: the planner no longer keeps the event its work started at, so an issue running far over is never marked.
    final late = planLate(
      _placed('WAITS_AT_GATE'),
      const [],
      _durations,
      _now,
      keptFrom: DateTime.utc(2026, 1, 1, 14),
    )!;
    expect(late.running, const Duration(hours: 2));
    final placedSince = [_placedEvent(null, reason: 'LANE_BUSY', at: '2026-01-01T15:30:00Z')];
    expect(
      planLate(_placed('WAITS_AT_GATE'), placedSince, _durations, _now, keptFrom: DateTime.utc(2026, 1, 1, 14)),
      isNull,
      reason: 'a kept placement not at work ends the stretch the bound stands for',
    );
  });

  test('an issue to come, done or of a size never measured carries no mark', () {
    // Harm: a waiting issue whose forecast start lies in the past, or an unmeasured size, is marked late.
    expect(planLate(_placed('LANE_BUSY', start: '2026-01-01T12:00:00Z'), const [], _durations, _now), isNull);
    expect(planLate(_placed('AT_WORK', start: '2026-01-01T12:00:00Z', size: 'XL'), const [], _durations, _now), isNull);
    expect(planLate(_placed('WAITS_AT_GATE'), const [], _durations, _now), isNull, reason: 'no start known');
  });
}

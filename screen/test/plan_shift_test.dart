import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanBaseline, PlanEvent, PlanStory;
import 'package:porelo_planning/src/plans/plan_read.dart';
import 'package:porelo_planning/src/plans/plan_shift.dart';

PlanEvent _event(int revision, String kind, String subject, [Map<String, String> change = const {}]) =>
    PlanEvent.fromJson({
      'revision': revision,
      'at': '2026-01-01T14:00:00Z',
      'kind': kind,
      'maker': {'kind': 'PERSON'},
      'reason': {'code': 'X', 'text': 'Why $revision.'},
      'subject': subject,
      'change': change,
    });

/// The story [id] built at [end] against its [baseline]; none where no baseline is shown.
PlanStoryEnd _story(String id, {String? baseline, String end = '2026-01-01T18:00:00Z'}) => PlanStoryEnd(
  PlanStory(
    story: id,
    endByEstimates: end,
    baseline: PlanBaseline(at: '2026-01-01T12:00:00Z', end: baseline ?? end),
    milestones: const [],
  ),
  end: DateTime.parse(end),
  baseline: baseline == null ? null : DateTime.parse(baseline),
);

void main() {
  test('a story built after its baseline end is late by the difference, and one before it is early', () {
    // Harm: the story timeline shows a late story as on time, or the difference with the wrong sign.
    final late = planStoryShift(_story('ST1', baseline: '2026-01-01T16:30:00Z'), const [], const {'ST1'}, 'P1')!;
    expect(late.difference, const Duration(minutes: 90));
    expect(late.late, isTrue);
    final early = planStoryShift(_story('ST2', baseline: '2026-01-01T18:45:00Z'), const [], const {'ST2'}, 'P1')!;
    expect(early.difference, const Duration(minutes: -45));
    expect(early.late, isFalse);
    expect(planStoryShift(_story('ST3'), const [], const {'ST3'}, 'P1'), isNull, reason: 'no baseline, no shift');
    final seconds = planStoryShift(_story('ST4', baseline: '2026-01-01T17:59:40Z'), const [], const {'ST4'}, 'P1')!;
    expect(seconds.late, isFalse, reason: 'twenty seconds are on time, as its words say');
    expect(seconds.minutes, 0);
  });

  test(
    'a story\'s shift names the last event of its own issues, steps, old groups or tasks, never another story\'s',
    () {
      // Harm: the person sees a story moved, but not which change moved it.
      final events = [
        _event(3, 'PLACED', 'ST1:IS1'),
        _event(4, 'PLACED', 'ST2:IS2'),
        _event(5, 'PLACED', 'ST1:IS1:IS1.1'),
        _event(6, 'PLACED', 'ST2:porelo:work'),
        _event(7, 'TASK_STARTED', 'offer-1', {'story': 'ST1', 'run': 'R1'}),
        _event(8, 'WORK_AT_GATE', 'porelo#77', {'story': 'ST2', 'run': 'R2'}),
        _event(9, 'TASK_STARTED', 'offer-2', {'story': 'ST9', 'run': 'R9'}),
      ];
      final stories = {'ST1', 'ST2'};
      expect(
        planStoryShift(_story('ST1', baseline: '2026-01-01T17:00:00Z'), events, stories, 'P1')!.event?.revision,
        7,
      );
      expect(
        planStoryShift(_story('ST2', baseline: '2026-01-01T17:00:00Z'), events, stories, 'P1')!.event?.revision,
        8,
      );
    },
  );

  test('an event that moves every story is the shift\'s event, marked as the plan\'s, and listed once', () {
    // Harm: a story order change is repeated on every story, or its shift names an older event of its own.
    final events = [
      _event(3, 'PLACED', 'ST1:IS1'),
      _event(4, 'INPUT_CHANGED', 'P1', {'storyOrder': 'ST2 ST1 ST3'}),
      _event(5, 'TASK_STARTED', 'offer-3', {'story': 'ST9'}),
    ];
    final stories = {'ST1', 'ST2', 'ST3'};
    for (final id in stories) {
      final shift = planStoryShift(_story(id, baseline: '2026-01-01T17:00:00Z'), events, stories, 'P1')!;
      expect(shift.event?.revision, 4, reason: id);
      expect(shift.wide, isTrue, reason: id);
    }
    expect(planWideEvents(events, 'P1').map((e) => e.revision), [4]);
  });
}

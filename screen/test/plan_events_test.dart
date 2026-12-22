import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanEvent, PlanEvents;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/shared/client.dart';
import 'package:porelo_planning/src/plans/plan_events.dart';

Map<String, dynamic> _event(int revision, String subject, {String kind = 'PLACED'}) => {
  'revision': revision,
  'at': '2026-01-01T14:${revision.toString().padLeft(2, '0')}:00Z',
  'kind': kind,
  'maker': {'kind': 'PLANNER'},
  'reason': {'code': 'LANE_FREE', 'text': 'No other group could start.'},
  'subject': subject,
  'change': {'end': '2026-01-01T18:00:00Z'},
};

void main() {
  group('an event\'s story', () {
    test('is the first part of an issue\'s group, a step\'s group and an old repository group', () {
      // Harm: a story's shift names no event, or another story's, because the event named a step or an old group.
      expect(planEventStory('ST1:IS1'), 'ST1');
      expect(planEventStory('ST1:IS1:IS1.1'), 'ST1');
      expect(planEventStory('ST1:porelo:work'), 'ST1');
      expect(planEventStory('ST1'), 'ST1');
      expect(planEventStory(''), isNull);
    });

    test('is the story its change names before what its subject names, and none for a thing of no story', () {
      // Harm: a task's start, whose subject is its offer, is taken for a story of that name or for the whole plan.
      final started = PlanEvent.fromJson({
        ..._event(4, 'offer-1', kind: 'TASK_STARTED'),
        'change': {'story': 'ST2'},
      });
      expect(started.storyIn(const {'ST1', 'ST2'}), 'ST2');
      final joined = PlanEvent.fromJson(_event(5, 'ST1', kind: 'SCOPE_CHANGED'));
      expect(joined.storyIn(const {'ST1'}), 'ST1');
      final unknown = PlanEvent.fromJson(_event(6, 'save-9', kind: 'ISSUE_MOVED'));
      expect(unknown.storyIn(const {'ST1'}), isNull);
    });
  });

  group('the plan\'s events', () {
    test('are read whole through their pages, in order', () async {
      // Harm: the events section shows only the first page, so the event that moved a story is missing.
      final asked = <int>[];
      final read = await planEventsAll((since) async {
        asked.add(since);
        return switch (since) {
          1 => PlanEvents.fromJson({
            'events': [_event(1, 'ST1:B1'), _event(2, 'ST1:B2')],
            'next': 3,
          }),
          3 => PlanEvents.fromJson({
            'events': [_event(3, 'ST2:B3')],
          }),
          _ => throw StateError('asked $since'),
        };
      });
      expect(asked, [1, 3], reason: 'the planner takes no read without a revision; the first is 1');
      expect(read.events.map((e) => e.revision), [1, 2, 3]);
      expect(read.startsAt, isNull, reason: 'nothing was given up');
      expect(read.events.last.storyIn(const {'ST1', 'ST2'}), 'ST2');
      expect(read.events.first.time, DateTime.utc(2026, 1, 1, 14, 1));
    });

    test('start at the oldest kept revision when the planner keeps the first ones no longer, and say so', () async {
      // Harm: a list that starts late looks whole, or an answer RevisionGone shows no events at all.
      final read = await planEventsAll((since) async {
        if (since < 7) throw const PlanningRefusal('RevisionGone', {'oldest': 7});
        return PlanEvents.fromJson({
          'events': [_event(7, 'ST1:B1'), _event(8, 'ST1:B2')],
        });
      });
      expect(read.events.map((e) => e.revision), [7, 8]);
      expect(read.startsAt, 7);
    });

    test('stop with a refusal when a page does not move on', () async {
      // Harm: a planner answering the same page again holds the screen in a loop for ever.
      expect(
        () => planEventsAll(
          (since) async => PlanEvents.fromJson({
            'events': [_event(1, 'ST1:B1')],
            'next': 1,
          }),
        ),
        throwsA(isA<PlanningRefusal>().having((r) => r.name, 'name', 'BadAnswer')),
      );
    });

    test('of the stand-in are paged as the planner pages them, from its oldest kept revision', () async {
      // Harm: the window's tests of the events section never meet a second page or a list that starts late.
      final source = MockPlanningSource()
        ..planEvents['any'] = [for (var r = 3; r <= 7; r++) _event(r, 'ST1:B$r')]
        ..planEventsOldest['any'] = 3
        ..planEventsPage = 2;
      final late = await planEventsAll((since) => source.readPlanEvents('any', 'mock-plan', since: since));
      expect(late.events.map((e) => e.revision), [3, 4, 5, 6, 7]);
      expect(late.startsAt, 3);
    });

    test('refuse an event with a time no one can read', () {
      // Harm: an event without its time is drawn at a wrong place, or breaks the page while it is drawn.
      final page = PlanEvents.fromJson({
        'events': [
          {..._event(1, 'ST1:B1'), 'at': 'soon'},
        ],
      });
      expect(page.check, throwsFormatException);
    });
  });
}

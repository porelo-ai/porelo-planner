import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plans/plan_durations.dart';
import 'package:porelo_planning/src/plans/plan_events.dart';
import 'package:porelo_planning/src/plans/plan_gantt.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';

final _now = DateTime.utc(2026, 1, 1, 16);

/// A plan of two stories: ST1 built 90 minutes after its baseline end, ST2 45 minutes before; ST1's issue B1 has run
/// since 14:20, past its M's 80th percentile of 60 minutes, and ST2's B2 is still to come.
PlanRead _plan() => PlanRead.from({
  'id': 'P1',
  'state': 'RUNNING',
  'revision': 9,
  'bounds': <String, dynamic>{},
  'held': <dynamic>[],
  'stories': [
    {
      'story': 'ST1',
      'title': 'Story one',
      'endByEstimates': '2026-01-01T18:00:00Z',
      'baseline': {'at': '2026-01-01T12:00:00Z', 'end': '2026-01-01T16:30:00Z'},
    },
    {
      'story': 'ST2',
      'title': 'Story two',
      'endByEstimates': '2026-01-01T19:00:00Z',
      'baseline': {'at': '2026-01-01T12:00:00Z', 'end': '2026-01-01T19:45:00Z'},
    },
  ],
  'placements': [
    {
      'group': 'ST1:B1',
      'lane': 'Agent Core',
      'repository': 'porelo',
      'kind': 'GROUP',
      'order': 1,
      'reason': {'code': 'AT_WORK', 'text': 'Its task is at work.'},
      'start': '2026-01-01T14:20:00Z',
      'end': '2026-01-01T18:00:00Z',
      'size': 'M',
      'title': 'Issue one',
    },
    {
      'group': 'ST2:B2',
      'lane': 'Agent Core',
      'repository': 'porelo',
      'kind': 'GROUP',
      'order': 2,
      'reason': {'code': 'LANE_BUSY', 'text': 'Its lane is busy.'},
      'start': '2026-01-01T18:00:00Z',
      'end': '2026-01-01T19:00:00Z',
      'size': 'M',
      'title': 'Issue two',
    },
  ],
});

PlanEventRead _event(
  int revision,
  String kind,
  String subject,
  String reason, [
  Map<String, String> change = const {},
]) => PlanEventRead.from({
  'revision': revision,
  'at': '2026-01-01T15:0$revision:00Z',
  'kind': kind,
  'maker': {'kind': 'PERSON'},
  'reason': {'code': 'X', 'text': reason},
  'subject': subject,
  'change': change,
});

final _events = PlanEventList([
  _event(1, 'PLACED', 'ST1:B1', 'B1 took longer.'),
  _event(2, 'INPUT_CHANGED', 'P1', 'The person changed the story order.', {'storyOrder': 'ST2 ST1'}),
], null);

final _durations = PlanDurations.fromRows([
  ['porelo', 'M', 60],
]);

Future<void> _pump(WidgetTester tester, {PlanEventList? events, PlanDurations? durations}) async {
  tester.view
    ..physicalSize = const Size(1600, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanGantt(plan: _plan(), now: _now, events: events ?? _events, durations: durations ?? _durations),
      ),
    ),
  );
  await tester.pumpAndSettle();
}

Future<void> _hover(WidgetTester tester, Offset at) async {
  final mouse = await tester.createGesture(kind: PointerDeviceKind.mouse);
  await mouse.addPointer(location: at);
  addTearDown(mouse.removePointer);
  await mouse.moveTo(at);
  await tester.pumpAndSettle();
}

void main() {
  testWidgets('each story\'s line names its difference to its baseline end, late or early', (tester) async {
    // Harm: the person sees where a story is built now, but not that it slipped against what the plan promised.
    await _pump(tester);
    await tester.tap(find.byKey(const Key('plan-show-timeline')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('plan-story-shift ST1')), findsOneWidget);
    expect(find.text('1h 30m late'), findsOneWidget);
    expect(find.text('45m early'), findsOneWidget);
  });

  testWidgets('a story\'s shift links to the event behind it, an event moving every story listed once', (tester) async {
    // Harm: the person cannot find what moved a story, or finds the story order change once per story.
    await _pump(tester);
    expect(find.byKey(const Key('plan-events')), findsNothing, reason: 'the events are off by default');
    await tester.tap(find.byKey(const Key('plan-show-timeline')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('plan-story-shift ST1')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('plan-events')), findsOneWidget, reason: 'the link shows the events');
    expect(find.byKey(const Key('plan-event-2-marked')), findsOneWidget);
    expect(find.textContaining('The person changed the story order.'), findsOneWidget);
  });

  testWidgets('the checkbox Plan events shows and hides the events section', (tester) async {
    // Harm: the events cannot be looked at without a late story to follow.
    await _pump(tester);
    await tester.tap(find.byKey(const Key('plan-show-events')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('plan-events')), findsOneWidget);
    expect(find.text('r1'), findsOneWidget);
    await tester.tap(find.byKey(const Key('plan-show-events')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('plan-events')), findsNothing);
  });

  testWidgets('a running issue past its size\'s 80th percentile says so in its tip, one to come does not', (
    tester,
  ) async {
    // Harm: the person misses an issue running far over its size, or reads a warning on one not started.
    await _pump(tester);
    expect(find.byKey(const Key('plan-late ST1:B1')), findsOneWidget);
    expect(find.byKey(const Key('plan-late ST2:B2')), findsNothing);
    await _hover(tester, tester.getCenter(find.byKey(const Key('plan-late ST1:B1'))));
    expect(find.textContaining("past its size's 80th percentile of 1h"), findsOneWidget);
  });

  testWidgets('a story\'s tip names its baseline end, its built end, the difference and the event', (tester) async {
    // Harm: the timeline's marks show a shift the person cannot read in words.
    await _pump(tester);
    await tester.tap(find.byKey(const Key('plan-show-timeline')));
    await tester.pumpAndSettle();
    await _hover(tester, tester.getCenter(find.byKey(const Key('plan-story-mark ST1'))));
    expect(find.textContaining('Planned when it joined:'), findsOneWidget);
    expect(find.textContaining('1h 30m late'), findsWidgets);
    expect(find.textContaining('The person changed the story order.'), findsOneWidget);
  });
}

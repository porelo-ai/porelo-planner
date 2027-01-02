import 'package:flutter/gestures.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanEvent;
import 'package:porelo_planning/src/plans/plan_durations.dart';
import 'package:porelo_planning/src/plans/plan_events.dart';
import 'package:porelo_planning/src/plans/plan_gantt.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';

import 'support/whole_answers.dart';

final _now = DateTime.utc(2026, 1, 1, 16);

/// A plan of two stories: ST1 built 90 minutes after its baseline end, ST2 45 minutes before; ST1's issue B1 has run
/// since 14:20, past its M's 80th percentile of 60 minutes, and ST2's B2 is still to come.
PlanRead _plan() => planRead(_json());

Map<String, dynamic> _json() => {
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
};

PlanEvent _event(int revision, String kind, String subject, String reason, [Map<String, String> change = const {}]) =>
    PlanEvent.fromJson({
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

Future<void> _pump(
  WidgetTester tester, {
  PlanRead? plan,
  double width = 1600,
  PlanEventList? events,
  PlanDurations? durations,
}) async {
  tester.view
    ..physicalSize = Size(width, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanGantt(
          plan: plan ?? _plan(),
          now: _now,
          events: events ?? _events,
          durations: durations ?? _durations,
        ),
      ),
    ),
  );
  await tester.pumpAndSettle();
}

/// Where [story]'s label stands: after its later mark, before its earlier one, at the [chart]'s right edge over its
/// marks, or none of these.
String _side(WidgetTester tester, String story, Rect chart) {
  final label = tester.getRect(find.byKey(Key('plan-story-label $story')));
  final mark = tester.getRect(find.byKey(Key('plan-story-mark $story')));
  if (label.left > mark.right) return 'after';
  if (label.right < mark.left) return 'before';
  if ((label.right - (chart.right - 2)).abs() < 0.01) return 'edge';
  return 'none';
}

/// The plan with ST3 beside it, built at the chart's end long after its baseline end.
PlanRead _builtLast() {
  final json = _json();
  json['stories'] = [
    ...json['stories'] as List<dynamic>,
    {
      'story': 'ST3',
      'title': 'Story three, built last',
      'endByEstimates': '2026-01-01T19:59:00Z',
      'baseline': {'at': '2026-01-01T12:00:00Z', 'end': '2026-01-01T18:00:00Z'},
    },
  ];
  return planRead(json);
}

Finder _chartScroll() =>
    find.ancestor(of: find.byKey(const Key('plan-gantt')), matching: find.byType(Scrollable)).first;

/// How far the chart is scrolled across.
ScrollPosition _across(WidgetTester tester) => tester.state<ScrollableState>(_chartScroll()).position;

/// The part of the chart the person sees.
Rect _view(WidgetTester tester) => tester.getRect(_chartScroll());

/// Where ST3's later mark, its built end, stands across: the key's box reaches 8 past it.
double _laterMark(WidgetTester tester) => tester.getRect(find.byKey(const Key('plan-story-mark ST3'))).right - 8;

void _expectBesideLaterMark(WidgetTester tester, String at) {
  final label = tester.getRect(find.byKey(const Key('plan-story-label ST3')));
  expect(label.left, greaterThanOrEqualTo(_view(tester).left), reason: '$at: the label is not cut');
  expect(_laterMark(tester) - label.right, closeTo(10, 0.01), reason: '$at: the label ends just before the mark');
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

  testWidgets('a story\'s number and shift at the chart\'s right edge stand whole inside it, at every zoom', (
    tester,
  ) async {
    // Harm: the person reads a story's number and shift cut at the right edge, where the stories built last end.
    final json = _json();
    json['stories'] = [
      ...json['stories'] as List<dynamic>,
      {
        'story': 'ST3',
        'title': 'Story three, built last',
        'endByEstimates': '2026-01-01T19:59:00Z',
        'baseline': {'at': '2026-01-01T12:00:00Z', 'end': '2026-01-01T18:00:00Z'},
      },
      {'story': 'ST4', 'title': 'Story four, no baseline', 'endByEstimates': '2026-01-01T19:59:00Z'},
    ];
    final plan = planRead(json);
    for (final width in [560.0, 1600.0]) {
      // A chart of its own at each width, its timeline hidden as at the start.
      await tester.pumpWidget(const SizedBox());
      await _pump(tester, plan: plan, width: width);
      await tester.tap(find.byKey(const Key('plan-show-timeline')));
      await tester.pumpAndSettle();
      for (final zoom in [1.0, PlanGantt.mostZoom]) {
        tester.widget<Slider>(find.byKey(const Key('plan-zoom'))).onChanged!(zoom);
        await tester.pumpAndSettle();
        final chart = tester.getRect(find.byKey(const Key('plan-gantt')));
        for (final story in ['ST1', 'ST2', 'ST3', 'ST4']) {
          final label = tester.getRect(find.byKey(Key('plan-story-label $story')));
          final at = 'at $width wide, zoom $zoom, $story';
          expect(label.left, greaterThanOrEqualTo(chart.left), reason: at);
          expect(label.right, lessThanOrEqualTo(chart.right), reason: at);
          // After the later mark, before the earlier one, or where it fits on neither side at the right edge.
          final side = _side(tester, story, chart);
          expect(side, isNot('none'), reason: at);
          if ((width, zoom, story) == (1600.0, 1.0, 'ST1')) expect(side, 'after', reason: at);
          if ((width, zoom, story) == (1600.0, 1.0, 'ST3')) expect(side, 'before', reason: at);
          if ((width, zoom, story) == (560.0, 1.0, 'ST1')) expect(side, 'edge', reason: at);
        }
        expect(find.text('1h 59m late'), findsOneWidget, reason: "the names' column gives ST3's shift");
      }
    }
  });

  testWidgets('a story without an end, one on time and one wider than the chart each stand inside it', (tester) async {
    // Harm: the person reads a story's label cut at the chart's edge, or a shift of no minutes as a shift.
    final json = _json();
    json['stories'] = [
      ...json['stories'] as List<dynamic>,
      {
        'story': 'ST5',
        'title': 'Story five, not estimated',
        'endByEstimates': '2026-01-01T15:00:00Z',
        'baseline': {'at': '2026-01-01T12:00:00Z', 'end': '2026-01-01T14:20:00Z'},
      },
      {
        'story': 'ST6',
        'title': 'Story six, on time',
        'endByEstimates': '2026-01-01T15:00:00Z',
        'baseline': {'at': '2026-01-01T12:00:00Z', 'end': '2026-01-01T15:00:00Z'},
      },
      {
        'story': 'ST0123456789012345678901',
        'title': 'A story whose number is longer than the chart',
        'endByEstimates': '2026-01-01T19:59:00Z',
        'baseline': {'at': '2026-01-01T12:00:00Z', 'end': '2026-01-01T15:00:00Z'},
      },
    ];
    json['placements'] = [
      ...json['placements'] as List<dynamic>,
      {
        'group': 'ST5:B5',
        'lane': 'Agent Core',
        'repository': 'porelo',
        'kind': 'GROUP',
        'order': 3,
        'reason': {'code': 'LANE_BUSY', 'text': 'Its lane is busy.'},
        'start': '2026-01-01T19:00:00Z',
        'end': '2026-01-01T19:30:00Z',
        'unestimated': true,
        'title': 'Issue five',
      },
    ];
    final plan = planRead(json);
    expect(plan.stories.singleWhere((story) => story.story == 'ST5').end, isNull, reason: 'no end forecast');
    // The narrowest chart: below 560 the plan is a list.
    await _pump(tester, plan: plan, width: PlanGantt.narrow);
    await tester.tap(find.byKey(const Key('plan-show-timeline')));
    await tester.pumpAndSettle();
    final chart = tester.getRect(find.byKey(const Key('plan-gantt')));
    for (final story in ['ST5', 'ST6', 'ST0123456789012345678901']) {
      final label = tester.getRect(find.byKey(Key('plan-story-label $story')));
      expect(label.left, greaterThanOrEqualTo(chart.left), reason: story);
      expect(label.right, lessThanOrEqualTo(chart.right), reason: story);
    }
    // The words' width as the timeline sets them.
    final style = Theme.of(tester.element(find.byType(PlanGantt))).textTheme.bodySmall!.copyWith(fontSize: 10);
    double wide(String words) {
      final painter = TextPainter(
        text: TextSpan(text: words, style: style),
        textDirection: TextDirection.ltr,
      )..layout();
      addTearDown(painter.dispose);
      return painter.width;
    }

    expect(tester.getSize(find.byKey(const Key('plan-story-label ST5'))).width, wide('ST5  no end forecast'));
    expect(_side(tester, 'ST5', chart), 'after');
    expect(tester.getSize(find.byKey(const Key('plan-story-label ST6'))).width, wide('ST6'), reason: 'no shift words');
    expect(_side(tester, 'ST6', chart), 'after');
    expect(wide('ST0123456789012345678901  4h 59m late'), greaterThan(chart.width), reason: 'wider than the chart');
    expect(
      tester.getSize(find.byKey(const Key('plan-story-label ST0123456789012345678901'))).width,
      chart.width - 4,
      reason: 'shortened to the chart',
    );
  });

  testWidgets('the work fills the chart however late the plan\'s time limit, which is found by scrolling', (
    tester,
  ) async {
    // Harm: a plan of minutes released with hours of time opens with bars too small for their titles.
    final bars = <double>[];
    for (final limit in ['2026-01-01T16:30:00Z', '2026-01-01T18:00:00Z', '2026-01-08T15:10:00Z']) {
      final json = _json();
      json['stories'] = [
        {
          'story': 'ST1',
          'title': 'Story one',
          'endByEstimates': '2026-01-01T16:18:00Z',
          // On release the planner sets the plan's time limit as the end each story was promised.
          'baseline': {'at': '2026-01-01T16:00:00Z', 'end': limit},
        },
      ];
      json['placements'] = [
        {
          ...(json['placements'] as List<dynamic>).first as Map<String, dynamic>,
          'start': '2026-01-01T16:00:00Z',
          'end': '2026-01-01T16:18:00Z',
        },
      ];
      await tester.pumpWidget(const SizedBox());
      await _pump(tester, plan: planRead(json));
      await tester.tap(find.byKey(const Key('plan-show-timeline')));
      await tester.pumpAndSettle();
      final mark = tester.getRect(find.byKey(const Key('plan-story-mark ST1')));
      final view = _view(tester);
      bars.add((mark.left + 8 - view.left) / view.width);
      final label = tester.getRect(find.byKey(const Key('plan-story-label ST1')));
      expect(label.left, greaterThanOrEqualTo(view.left), reason: limit);
      expect(label.right, lessThanOrEqualTo(view.right), reason: limit);
      expect(mark.right, greaterThan(view.right), reason: 'the limit $limit stands past the work');
      _across(tester).jumpTo(_across(tester).maxScrollExtent);
      await tester.pumpAndSettle();
      final limitMark = tester.getRect(find.byKey(const Key('plan-story-mark ST1'))).right;
      expect(limitMark, lessThanOrEqualTo(_view(tester).right + 0.01), reason: 'scrolled to the limit $limit');
    }
    expect(bars, everyElement(greaterThan(0.85)), reason: "the work's share of the width");
  });

  /// A plan whose ST1 is built at [end] and ST2 at 16:18, each promised [limit], the time limit of the plan.
  PlanRead released(String end, String limit) {
    final json = _json();
    for (final (index, (from, to)) in [('16:00', end), (end, '16:18')].indexed) {
      ((json['stories'] as List<dynamic>)[index] as Map<String, dynamic>)
        ..['endByEstimates'] = '2026-01-01T$to:00Z'
        ..['baseline'] = {'at': '2026-01-01T16:00:00Z', 'end': limit};
      ((json['placements'] as List<dynamic>)[index] as Map<String, dynamic>)
        ..['start'] = '2026-01-01T$from:00Z'
        ..['end'] = '2026-01-01T$to:00Z';
    }
    return planRead(json);
  }

  testWidgets('a label with room on neither side of its mark stays in a narrow view while the limit is out of it', (
    tester,
  ) async {
    // Harm: the mark of a story's end stands without its number, which is screens away at the time limit.
    await _pump(tester, plan: released('16:10', '2026-01-01T18:00:00Z'), width: PlanGantt.narrow);
    await tester.tap(find.byKey(const Key('plan-show-timeline')));
    await tester.pumpAndSettle();
    final label = tester.getRect(find.byKey(const Key('plan-story-label ST1')));
    expect(label.left, greaterThanOrEqualTo(_view(tester).left));
    expect(label.right, lessThanOrEqualTo(_view(tester).right));
  });

  testWidgets('a zoom far right of the work keeps the time at the left edge', (tester) async {
    // Harm: the person zooms at a far time limit and it jumps out of view.
    await _pump(tester, plan: released('16:10', '2026-01-08T15:10:00Z'));
    await tester.tap(find.byKey(const Key('plan-show-timeline')));
    await tester.pumpAndSettle();
    _across(tester).jumpTo(_across(tester).maxScrollExtent);
    await tester.pumpAndSettle();
    double limit() => tester.getRect(find.byKey(const Key('plan-story-mark ST1'))).right - 8 - _view(tester).left;
    final before = limit();
    tester.widget<Slider>(find.byKey(const Key('plan-zoom'))).onChanged!(1.25);
    await tester.pumpAndSettle();
    expect(limit(), closeTo(before * 1.25, 10));
  });

  testWidgets('the work fills the chart of a plan whose work is all done', (tester) async {
    // Harm: what was built is squeezed beside eight empty hours.
    final json = _json();
    json['placements'] = <dynamic>[];
    json['stories'] = [
      {
        'story': 'ST1',
        'title': 'Story one',
        'endByEstimates': '2026-01-01T16:00:00Z',
        'baseline': {'at': '2026-01-01T15:00:00Z', 'end': '2026-01-01T18:00:00Z'},
      },
    ];
    json['done'] = [
      {
        'group': 'ST1:B1',
        'issue': 'B1',
        'lane': 'Agent Core',
        'repository': 'porelo',
        'title': 'Issue one',
        'start': '2026-01-01T15:00:00Z',
        'end': '2026-01-01T16:00:00Z',
      },
    ];
    await _pump(tester, plan: planRead(json));
    await tester.tap(find.byKey(const Key('plan-show-timeline')));
    await tester.pumpAndSettle();
    final mark = tester.getRect(find.byKey(const Key('plan-story-mark ST1')));
    expect((mark.left + 8 - _view(tester).left) / _view(tester).width, greaterThan(0.85));
  });

  testWidgets('a story\'s label stands in view just left of its later mark at the right end of the widest zoom', (
    tester,
  ) async {
    // Harm: the person scrolls to the stories built last and finds a mark without a number, its label screens away.
    for (final width in [560.0, 1600.0]) {
      await tester.pumpWidget(const SizedBox());
      await _pump(tester, plan: _builtLast(), width: width);
      await tester.tap(find.byKey(const Key('plan-show-timeline')));
      await tester.pumpAndSettle();
      // Zooming back out moves the right end under the person, who stays at it.
      for (final zoom in [PlanGantt.mostZoom, PlanGantt.mostZoom / 2]) {
        tester.widget<Slider>(find.byKey(const Key('plan-zoom'))).onChanged!(zoom);
        await tester.pumpAndSettle();
        if (zoom == PlanGantt.mostZoom) _across(tester).jumpTo(_across(tester).maxScrollExtent);
        await tester.pumpAndSettle();
        expect(_across(tester).extentAfter, 0, reason: 'at $width wide, zoom $zoom, the right end is shown');
        _expectBesideLaterMark(tester, 'at $width wide, zoom $zoom');
      }
      await tester.tapAt(tester.getCenter(find.byKey(const Key('plan-story-label ST3'))));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('plan-story-clear')), findsOneWidget, reason: 'a click on the label opens ST3');
    }
  });

  testWidgets('a story\'s label stays in view while its later mark is, and stands before the earlier one past it', (
    tester,
  ) async {
    // Harm: the label leaves the view, or jumps to a mark that is not shown, while the person scrolls.
    for (final width in [560.0, 1600.0]) {
      await tester.pumpWidget(const SizedBox());
      await _pump(tester, plan: _builtLast(), width: width);
      await tester.tap(find.byKey(const Key('plan-show-timeline')));
      await tester.pumpAndSettle();
      tester.widget<Slider>(find.byKey(const Key('plan-zoom'))).onChanged!(PlanGantt.mostZoom);
      await tester.pumpAndSettle();
      final across = _across(tester)..jumpTo(_across(tester).maxScrollExtent);
      await tester.pumpAndSettle();
      // As far back as the later mark is still seen.
      across.jumpTo(across.pixels - (_view(tester).right - _laterMark(tester) - 1));
      await tester.pumpAndSettle();
      _expectBesideLaterMark(tester, 'at $width wide, the later mark at the right edge');
      across.jumpTo(across.maxScrollExtent / 2);
      await tester.pumpAndSettle();
      expect(_laterMark(tester), greaterThan(_view(tester).right), reason: 'the later mark is out of view');
      expect(_side(tester, 'ST3', tester.getRect(find.byKey(const Key('plan-gantt')))), 'before');
    }
  });
}

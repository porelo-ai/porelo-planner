import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanEvent;
import 'package:porelo_planning/src/plans/plan_events.dart';
import 'package:porelo_planning/src/plans/plan_events_view.dart';

PlanEvent _event(int revision, String kind, String subject, String reason, [Map<String, String> change = const {}]) =>
    PlanEvent.fromJson({
      'revision': revision,
      'at': '2026-01-01T14:${(revision % 60).toString().padLeft(2, '0')}:00Z',
      'kind': kind,
      'maker': {'kind': 'PERSON'},
      'reason': {'code': 'X', 'text': reason},
      'subject': subject,
      'change': change,
    });

Future<void> _pump(WidgetTester tester, PlanEventList list) => tester.pumpWidget(
  MaterialApp(
    home: Scaffold(
      body: PlanEventsView(events: list, stories: const {'ST1', 'ST2'}, planId: 'P1', highlighted: 2),
    ),
  ),
);

void main() {
  testWidgets('each event shows its revision, its story or the whole plan, and why', (tester) async {
    // Harm: the person cannot tell which change moved which story.
    await _pump(
      tester,
      PlanEventList([
        _event(1, 'PLACED', 'ST1:IS1', 'No other group could start.'),
        _event(2, 'INPUT_CHANGED', 'P1', 'The person changed the story order.', {'storyOrder': 'ST2 ST1'}),
        _event(3, 'TASK_STARTED', 'offer-1', 'A task started.', {'story': 'ST2'}),
      ], null),
    );
    expect(find.text('r1'), findsOneWidget);
    expect(find.textContaining('ST1:IS1'), findsOneWidget);
    expect(find.textContaining('Whole plan'), findsOneWidget);
    expect(find.textContaining('The person changed the story order.'), findsOneWidget);
    expect(find.textContaining('storyOrder: ST2 ST1'), findsOneWidget);
    expect(find.textContaining('ST2'), findsWidgets);
    expect(find.textContaining('The planner keeps'), findsNothing);
  });

  testWidgets('a list that starts late says from which revision', (tester) async {
    // Harm: a list missing its first events looks whole.
    await _pump(tester, PlanEventList([_event(7, 'PLACED', 'ST1:B1', 'Why.')], 7));
    expect(find.textContaining('The planner keeps the plan\'s events from revision 7 on.'), findsOneWidget);
  });

  testWidgets('the event a story\'s shift links to is marked', (tester) async {
    // Harm: the link from a story's shift lands on a list where the event cannot be found.
    await _pump(
      tester,
      PlanEventList([_event(1, 'PLACED', 'ST1:IS1', 'One.'), _event(2, 'INPUT_CHANGED', 'P1', 'Two.')], null),
    );
    expect(find.byKey(const Key('plan-event-2-marked')), findsOneWidget);
    expect(find.byKey(const Key('plan-event-1-marked')), findsNothing);
  });

  testWidgets('the marked event is scrolled into view, an old one too', (tester) async {
    // Harm: a story's link marks an event far down the list, and the person sees nothing change.
    final events = PlanEventList([for (var r = 1; r <= 80; r++) _event(r, 'PLACED', 'ST1:B$r', 'Event $r.')], null);
    Future<void> show(int? marked) => tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SizedBox(
            height: 200,
            child: PlanEventsView(events: events, stories: const {'ST1'}, planId: 'P1', highlighted: marked),
          ),
        ),
      ),
    );
    await show(null);
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('plan-event-80')), findsOneWidget, reason: 'newest first');
    await show(3);
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('plan-event-3-marked')), findsOneWidget);
  });
}

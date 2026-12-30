import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning_app/src/app.dart';

Future<void> settle(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 350));
  await tester.pump(const Duration(milliseconds: 350));
}

Future<WindowStandIn> showApp(WidgetTester tester) async {
  tester.view
    ..physicalSize = const Size(1800, 1200)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final window = WindowStandIn(clock: () => DateTime.utc(2026));
  await tester.pumpWidget(PlanningTestApp(window: window));
  await settle(tester);
  addTearDown(() => window.fake.end());
  return window;
}

Future<void> openLog(WidgetTester tester) async {
  await tester.tap(find.byKey(const Key('app-tab-log')));
  await settle(tester);
}

void main() {
  // Harm: an assistant that the window starts beside the planner leaves the screen's order of asking untried.
  testWidgets('an assistant goes through its steps and the window starts nothing', (tester) async {
    final window = await showApp(tester);
    // The agent the stand-in planner's work rules offer.
    window.agents = const ['claude'];
    await tester.tap(find.byKey(const Key('planning-start-assistant')));
    await settle(tester);
    await tester.enterText(find.byKey(const Key('assistant-words')), 'A board that remembers.');
    await settle(tester);
    await tester.tap(find.byKey(const Key('mock-wizard-next')));
    await settle(tester);
    await tester.enterText(find.byKey(const Key('assistant-model')), 'a-model');
    await settle(tester);
    await tester.tap(find.byKey(const Key('mock-wizard-next')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('mock-wizard-start')));
    await settle(tester);

    expect(window.fake.assistants, [('demo', 'A board that remembers.')]);
    expect(
      window.log.calls.where((HookCall call) => call.hook == 'press'),
      isEmpty,
      reason: 'the planner started the assistant itself',
    );
    expect(find.byKey(const Key('planning-action-error')), findsNothing);
    await openLog(tester);
    expect(find.textContaining('agents.assistantOn'), findsOneWidget, reason: 'the log shows the call');
  });

  // Harm: an end Porelo reports to the planner that does not reach the board leaves the screen's handling of a
  // failed task untried.
  testWidgets('an unfinished end fired for a task the planner started raises it, and Needs you is logged', (
    tester,
  ) async {
    final window = await showApp(tester);
    await tester.tap(find.byKey(const Key('planning-menu ST15')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('planning-start ST15')), warnIfMissed: false);
    await settle(tester);
    for (var step = 0; step < 5 && find.byKey(const Key('mock-wizard-start')).evaluate().isEmpty; step++) {
      await tester.tap(find.byKey(const Key('mock-wizard-next')));
      await settle(tester);
    }
    await tester.tap(find.byKey(const Key('mock-wizard-start')));
    await settle(tester);
    expect(window.started, isNotEmpty, reason: 'the planner started the tasks itself');
    expect(
      window.log.calls.map((HookCall call) => call.hook),
      containsAllInOrder(['agents.on', 'planner started']),
      reason: 'the start went through the planner, each step logged',
    );
    expect(
      window.log.calls.where((HookCall call) => call.hook == 'press'),
      isEmpty,
      reason: 'nothing waited for the person\'s key',
    );

    await tester.tap(find.byKey(const Key('app-tab-events')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('app-ended-finished')));
    await settle(tester);
    await tester.tap(find.byKey(const Key('app-event-ended')));
    await settle(tester);
    expect(
      window.log.calls.where((HookCall call) => call.hook == 'planner.taskEvent refused'),
      isEmpty,
      reason: 'the planner took the end',
    );

    await tester.tap(find.byKey(const Key('planning-warning ST15')));
    await settle(tester);
    expect(
      window.log.calls.where((HookCall call) => call.hook == 'host.openNeedsYou'),
      hasLength(1),
      reason: 'the raised card leads to Needs you, as the window is asked',
    );
  });
}

import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board/planning_board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';
import 'package:porelo_planning/src/plans/plan_view.dart';

import 'support/both_blocks.dart';
import 'support/story_work_support.dart';

/// The planner's mock plan with [change].
Map<String, dynamic> _plan([Map<String, dynamic> change = const {}]) => {
  ...jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>,
  ...change,
};

/// A window that opens chats, recording each it was asked for.
class _Window extends Fake implements PlanningHost, PlanningConversation {
  final opened = <(String, String, String)>[];

  /// Why it opens none, or null while it opens each.
  Object? refusal;

  /// What the next openings wait for, or null while each is answered at once.
  Completer<void>? answer;

  @override
  Future<void> openConversation({
    required String provider,
    required String project,
    required String conversation,
  }) async {
    opened.add((provider, project, conversation));
    await answer?.future;
    if (refusal case final refusal?) throw refusal;
  }
}

/// A window that opens no chat.
class _PlainWindow extends Fake implements PlanningHost {}

const _chat = Key('plan-chat');

BlockMachine _machine(String id, String name, {bool here = false}) => BlockMachine(
  id: id,
  name: name,
  kind: 'host',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
  projects: const [BlockProject('demo')],
);

Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
  await settle(tester);
}

/// Draws [plan] and answers the planner it is read from.
Future<MockPlanningSource> _show(
  WidgetTester tester,
  PlanningHost host,
  Map<String, dynamic> plan, {
  double width = 1600,
  String provider = 'workstation',
}) async {
  final source = MockPlanningSource();
  source.boards['demo'] = mockPlanningBoard();
  source.plans['demo'] = plan;
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  tester.view
    ..physicalSize = Size(width, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final start = PlanRead.from(_plan()).placements.first.start!;
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningPlanView(
          board: board,
          now: () => start.add(const Duration(minutes: 90)),
          host: host,
          provider: provider,
        ),
      ),
    ),
  );
  await _answered(tester);
  expect(
    plan['state'] == 'DRAFT' ? find.byKey(const Key('plan-draft')) : find.text(plan['name'] as String),
    findsOne,
    reason: 'the plan is drawn',
  );
  return source;
}

void main() {
  for (final width in [1600.0, 390.0]) {
    // Harm: the person cannot follow what the plan's agents agree on, or lands in another plan's chat.
    testWidgets('the plan\'s chat stands by its name and is opened once, at width $width', (tester) async {
      final window = _Window();
      await _show(tester, window, _plan(), width: width);

      expect(find.descendant(of: find.byKey(_chat), matching: find.text('Open chat')), findsOne);
      await tester.tap(find.byKey(_chat));
      await _answered(tester);

      expect(window.opened, [('workstation', 'demo', 'plan-mock-plan')]);
      expect(find.byKey(const Key('plan-chat-refused')), findsNothing);
    });

    // Harm: the person presses a link that can do nothing.
    testWidgets('no chat is shown in a window that opens none, at width $width', (tester) async {
      await _show(tester, _PlainWindow(), _plan(), width: width);
      expect(find.byKey(_chat), findsNothing);
      expect(find.text('Open chat'), findsNothing);
    });

    // Harm: a chat nobody made is offered for a plan that did not start.
    testWidgets('a draft shows no chat, at width $width', (tester) async {
      await _show(tester, _Window(), _plan({'state': 'DRAFT'}), width: width);
      expect(find.byKey(_chat), findsNothing);
    });

    testWidgets('a plan answered without a chat shows none, at width $width', (tester) async {
      await _show(tester, _Window(), _plan()..remove('conversation'), width: width);
      expect(find.byKey(_chat), findsNothing);
    });
  }

  // Harm: the window refuses the call and nothing happens on the press.
  testWidgets('a refusal of the call is shown beside the link', (tester) async {
    final window = _Window()..refusal = const PlanningRefusal('ConversationNotOpened', {}, 'No client is installed.');
    await _show(tester, window, _plan());
    await tester.tap(find.byKey(_chat));
    await _answered(tester);
    expect(find.text('No client is installed.'), findsOne);

    window.refusal = null;
    await tester.tap(find.byKey(_chat));
    await _answered(tester);
    expect(find.text('No client is installed.'), findsNothing, reason: 'the next press opened it');
  });

  // Harm: a refusal with no words, or a window that lacks the call, is told as a name of the code.
  for (final (refusal, words) in [
    (const PlanningRefusal('ConversationNotOpened', {}, ''), 'The chat was not opened: ConversationNotOpened'),
    (const PlanningUnsupported('This service opens no chat.'), 'This service opens no chat.'),
  ]) {
    testWidgets('a $refusal is told as "$words"', (tester) async {
      await _show(tester, _Window()..refusal = refusal, _plan());
      await tester.tap(find.byKey(_chat));
      await _answered(tester);
      expect(find.text(words), findsOne);
    });
  }

  // Harm: the link is missing in the real window, or opens the chat on another machine than the plan's.
  for (final (of, machineId, provider, asked) in [
    ('this computer', null, 'workstation', 'a-id'),
    ('another machine', 'b-id', 'Planner of the build box', 'b-id'),
  ]) {
    testWidgets('the real window opens the chat of a plan of $of there', (tester) async {
      final window = FakeBlockHost()..conversing = (machine, project, conversation) async {};
      addTearDown(window.dispose);
      window.machines.value = [_machine('a-id', 'Laptop', here: true), _machine('b-id', 'Build box')];
      final host = boardWindow(window, planner: 'workstation', machineId: machineId);
      await _show(tester, host, _plan(), provider: provider);
      await tester.tap(find.byKey(_chat));
      await _answered(tester);
      expect(window.conversations, [(asked, 'demo', 'plan-mock-plan')]);
      expect(find.byKey(const Key('plan-chat-refused')), findsNothing);

      window.conversing = (machine, project, conversation) async => throw BlockRefusal('wrongUse', 'No such name.');
      await tester.tap(find.byKey(_chat));
      await _answered(tester);
      expect(find.text('No such name.'), findsOne);
    });
  }

  // Harm: the chat is asked of a machine the window does not know, or nothing happens on the press.
  testWidgets('a plan of a machine the window does not list says so', (tester) async {
    final window = FakeBlockHost()..conversing = (machine, project, conversation) async {};
    addTearDown(window.dispose);
    await _show(tester, boardWindow(window, planner: null), _plan());
    await tester.tap(find.byKey(_chat));
    await _answered(tester);
    expect(window.conversations, isEmpty);
    expect(find.text('This window does not list the machine "workstation".'), findsOne);
  });

  // Harm: a double tap opens the person's client twice.
  testWidgets('a second tap while the chat opens asks nothing more', (tester) async {
    final window = _Window()..answer = Completer<void>();
    await _show(tester, window, _plan());
    await tester.tap(find.byKey(_chat));
    await tester.tap(find.byKey(_chat));
    await tester.pump();
    await tester.tap(find.byKey(_chat), warnIfMissed: false);
    expect(window.opened, hasLength(1));

    window.answer!.complete();
    await _answered(tester);
    await tester.tap(find.byKey(_chat));
    await _answered(tester);
    expect(window.opened, hasLength(2), reason: 'opened, it can be opened again');
  });

  // Harm: the next plan's chat cannot be opened, or is told the refusal of the plan left.
  testWidgets('a plan switched to while a chat opens has its own link', (tester) async {
    final window = _Window()..answer = Completer<void>();
    final left = window.answer!;
    final source = await _show(tester, window, _plan());
    await tester.tap(find.byKey(_chat));
    await tester.pump();

    source.plans['demo'] = _plan({'id': 'next', 'conversation': 'plan-next'});
    await tester.tap(find.byKey(const Key('plan-read-again')));
    await _answered(tester);
    left.completeError(const PlanningRefusal('ConversationNotOpened', {}, 'The plan left said no.'));
    await _answered(tester);
    expect(find.text('The plan left said no.'), findsNothing);

    window.answer = null;
    await tester.tap(find.byKey(_chat));
    await _answered(tester);
    expect(window.opened.last, ('workstation', 'demo', 'plan-next'));
  });

  // Harm: a renamed plan loses its chat, or its link leads to one by the new name.
  testWidgets('a renamed plan keeps its chat', (tester) async {
    final window = _Window();
    await _show(tester, window, _plan());
    await tester.tap(find.byKey(const Key('plan-name-edit')));
    await settle(tester);
    await tester.enterText(find.byKey(const Key('plan-name-field')), 'Another name');
    await tester.testTextInput.receiveAction(TextInputAction.done);
    await _answered(tester);
    expect(find.text('Another name'), findsOne);

    await tester.tap(find.byKey(_chat));
    await _answered(tester);
    expect(window.opened, [('workstation', 'demo', 'plan-mock-plan')]);
  });
}

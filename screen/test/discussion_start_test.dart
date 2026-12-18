import 'dart:async';
import 'dart:io' show SocketException;

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/block/discussion_start_dialog.dart';

void main() {
  BlockAgent agent(String name) => BlockAgent(name, choice: Text(name, key: ValueKey('start-agent-choice $name')));

  Future<BlockAgents> listed({Map<String, String> failures = const {}}) async =>
      BlockAgents([agent('pi'), agent('codex')], failures);

  Future<Future<PlanningDiscussionChoice?>> show(
    WidgetTester tester,
    Future<BlockAgents> Function() agents, {
    Future<String?> Function()? whyNot,
  }) async {
    late Future<PlanningDiscussionChoice?> chosen;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => TextButton(
            onPressed: () => chosen = showDialog<PlanningDiscussionChoice>(
              context: context,
              builder: (_) => DiscussionStartDialog(
                machine: 'laptop',
                project: 'demo',
                agents: agents,
                whyNot: whyNot ?? () async => null,
              ),
            ),
            child: const Text('open'),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    return chosen;
  }

  // Harm: the person picks an agent and a model for a discussion the machine cannot start, and learns it only after.
  testWidgets('a machine that cannot read every repository says so, and offers no Start', (tester) async {
    const words =
        "laptop's Porelo cannot read every repository of a project for a discussion; it needs a newer Porelo.";
    await show(tester, listed, whyNot: () async => words);

    expect(find.text(words), findsOneWidget);
    expect(tester.widget<FilledButton>(find.byKey(const Key('discussion-start'))).onPressed, isNull);
  });

  // Harm: Start is pressed before the machine said it cannot, and the person learns it only after choosing.
  testWidgets('Start waits until the machine said whether it can start a discussion', (tester) async {
    final answer = Completer<String?>();
    await show(tester, listed, whyNot: () => answer.future);

    expect(tester.widget<FilledButton>(find.byKey(const Key('discussion-start'))).onPressed, isNull);
    answer.complete(null);
    await tester.pumpAndSettle();
    expect(tester.widget<FilledButton>(find.byKey(const Key('discussion-start'))).onPressed, isNotNull);
  });

  // Harm: a check that failed - even at once - breaks the form, or lets Start go ahead unknowing.
  testWidgets('a machine that could not say whether it can is said, and offers no Start', (tester) async {
    await show(tester, listed, whyNot: () => throw const SocketException('socket gone'));

    expect(find.textContaining('could not be read: SocketException: socket gone'), findsOneWidget);
    expect(tester.widget<FilledButton>(find.byKey(const Key('discussion-start'))).onPressed, isNull);
  });

  // Harm: the person cannot tell that the agent reads the whole project and changes nothing.
  testWidgets('it says the project, every repository read only, and that the idea goes back as a report', (
    tester,
  ) async {
    await show(tester, listed);

    expect(find.textContaining('demo'), findsWidgets);
    expect(find.textContaining('every repository of the project, read only'), findsOneWidget);
    expect(find.textContaining('reports the idea back to the planner'), findsOneWidget);
    expect(find.textContaining('idea.json'), findsNothing, reason: 'it hands back no file');
  });

  // Harm: a model left empty is sent as typed, which the planner refuses, instead of leaving it to the work rules.
  testWidgets('the machine\'s first agent is offered, and an empty model leaves the work rule\'s', (tester) async {
    final chosen = await show(tester, listed);

    expect(find.byKey(const ValueKey('start-agent-choice pi')), findsOneWidget);
    expect(tester.widget<TextField>(find.byKey(const Key('discussion-model'))).controller?.text, '');
    await tester.enterText(find.byKey(const Key('discussion-model')), '  ');
    await tester.tap(find.byKey(const Key('discussion-start')));
    await tester.pumpAndSettle();

    expect(await chosen, (agent: 'pi', model: null));
  });

  // Harm: the person's own choice is replaced by the planner's.
  testWidgets('the agent and model the person picks are the ones taken', (tester) async {
    final chosen = await show(tester, listed);

    await tester.tap(find.byKey(const Key('discussion-agent')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('start-agent-choice pi')).last);
    await tester.pumpAndSettle();
    await tester.enterText(find.byKey(const Key('discussion-model')), 'z-ai/glm-5.3-flash');
    await tester.tap(find.byKey(const Key('discussion-start')));
    await tester.pumpAndSettle();

    expect(await chosen, (agent: 'pi', model: 'z-ai/glm-5.3-flash'));
  });

  // Harm: a dismissed dialog starts the discussion all the same.
  testWidgets('cancelling chooses nothing', (tester) async {
    final chosen = await show(tester, listed);

    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();

    expect(await chosen, isNull);
  });

  // Harm: an agent missing from the list looks like one never installed.
  testWidgets('an agent that could not be read is named with why', (tester) async {
    await show(tester, () => listed(failures: {'claude': 'its manifest is broken'}));

    expect(find.text('claude could not be read: its manifest is broken'), findsOneWidget);
  });

  // Harm: a machine that cannot list its agents leaves an endless spinner, or a start with no agent.
  testWidgets('a machine that cannot list its agents says so, and nothing can be started', (tester) async {
    await show(tester, () async => throw StateError('the machine is gone'));

    expect(find.textContaining('the machine is gone'), findsOneWidget);
    expect(tester.widget<FilledButton>(find.byKey(const Key('discussion-start'))).onPressed, isNull);
  });
}

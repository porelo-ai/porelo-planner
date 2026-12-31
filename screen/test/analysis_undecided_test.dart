import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show AnalysisAgentLive;
import 'package:porelo_planning/src/shared/client.dart';

import 'support/acceptance_support.dart';

const _gone = PlanningRefusal('AnalysisRefused', {'code': 'UNKNOWN_POINT'}, 'The analysis holds no such point.');

void main() {
  // Harm: the person accepts an analysis whose agent still works, and the issues move on without a plan.
  testWidgets('nothing is accepted while the planner names a reason, whatever the page would make of it', (
    tester,
  ) async {
    final source = AcceptanceSource(
      acceptance({
        'agents': [acceptanceAgent(live: AnalysisAgentLive.running)],
        'waiting': [
          'alpha has no finished result to revision 1.',
          'The issue I1 has no analysis.',
          'The issue I2 has no analysis.',
        ],
      }),
    );
    await showAcceptance(tester, source);
    expect(pressable(tester, 'analysis-accept'), isFalse);
    expect(
      find.textContaining('the finished result of alpha to revision 1, the analysis of 2 issues.'),
      findsOneWidget,
    );

    // A reason this screen has no words for stands as the planner words it.
    source.live.value = acceptance({
      'waiting': ['The board is closed today.'],
    });
    await tester.pump();
    expect(pressable(tester, 'analysis-accept'), isFalse);
    expect(find.textContaining('The board is closed today.'), findsOneWidget);

    source.live.value = acceptance();
    await tester.pump();
    expect(pressable(tester, 'analysis-accept'), isTrue);
  });

  testWidgets("a refused result says so at its agent, with the faults the agent was told", (tester) async {
    final source = AcceptanceSource(
      acceptance({
        'agents': [
          acceptanceAgent(refused: ['issues[0].id: An id has no such sign.']),
        ],
        'waiting': ['The newest result of alpha was refused.'],
      }),
    );
    await showAcceptance(tester, source);
    await pressed(tester, 'analysis-tab-agents');
    await pressed(tester, 'analysis-agent alpha');
    expect(find.text('Result refused'), findsOneWidget);
    expect(find.textContaining('issues[0].id: An id has no such sign.'), findsOneWidget);
  });

  // Harm: a point the person never saw is accepted with the rest.
  testWidgets('the yes names exactly the points the question counted, and no sends nothing', (tester) async {
    final points = [
      acceptancePoint('i1'),
      acceptancePoint('s1', {'kind': 'PROPOSAL', 'proposalKind': 'SIZE', 'size': 'L', 'standing': 'IN_DISCUSSION'}),
      acceptancePoint('s2', {'kind': 'PROPOSAL', 'proposalKind': 'SIZE', 'standing': 'REJECTED', 'reason': 'No.'}),
    ];
    final source = AcceptanceSource(acceptance({'points': points}));
    await showAcceptance(tester, source);

    await pressed(tester, 'analysis-accept');
    expect(find.textContaining('2 points are not decided yet: 1 issue plan, 1 proposal.'), findsOneWidget);
    expect(find.textContaining('1 rejected point stays rejected.'), findsOneWidget);
    await pressed(tester, 'analysis-accept-no');
    expect(source.calls, isEmpty);

    await pressed(tester, 'analysis-accept');
    source.live.value = acceptance({
      'points': [
        ...points,
        acceptancePoint('i2', {'issue': 'I2'}),
      ],
    });
    await tester.pump();
    await pressed(tester, 'analysis-accept-yes');
    expect(source.calls, ['accept alpha/i1~1,alpha/s1~1']);
  });

  testWidgets('with every point decided the analysis is accepted without a question', (tester) async {
    final source = AcceptanceSource(
      acceptance({
        'points': [
          acceptancePoint('i1', {'standing': 'ACCEPTED'}),
        ],
      }),
    );
    await showAcceptance(tester, source);
    await pressed(tester, 'analysis-accept');
    expect(source.calls, ['accept']);
  });

  // Harm: the person's words are lost, or stand unseen at a question that reads otherwise.
  group('what the person wrote and did not send', () {
    const choices = [
      {'id': 'a', 'text': 'Here', 'line': '', 'recommended': true},
      {'id': 'b', 'text': 'There', 'line': '', 'recommended': false},
    ];

    testWidgets('is kept where its question only changed, a choice only where it is still offered', (tester) async {
      final source = AcceptanceSource(
        acceptance({
          'questions': [
            acceptanceQuestion('q~1', {'choices': choices}),
          ],
        }),
      );
      await showAcceptance(tester, source);
      await pressed(tester, 'analysis-tab-questions');
      await pressed(tester, 'analysis-question-choice q~1 b');
      await tester.enterText(find.byKey(const Key('analysis-question-words q~1')), 'In the tool folder.');
      await tester.pump();

      // The planner no longer holds the question the answer names; the read that follows shows the one it holds.
      source
        ..refuses = _gone
        ..fresh = acceptance({
          'questions': [
            acceptanceQuestion('q~2', {
              'choices': [
                choices.first,
                {...choices.last, 'text': 'Nowhere'},
              ],
            }),
          ],
        });
      await pressed(tester, 'analysis-question-bullet submit');
      await pressed(tester, 'analysis-question-submit');
      expect(source.calls, ['q~1:b:In the tool folder.']);
      expect(find.textContaining('Your choice "There" is offered no longer.'), findsOneWidget);

      source.refuses = null;
      await pressed(tester, 'analysis-question-bullet submit');
      await pressed(tester, 'analysis-question-submit');
      expect(source.calls.last, 'q~2::In the tool folder.');
    });

    testWidgets('is said to be gone with its words where its question is asked no longer', (tester) async {
      final source = AcceptanceSource(
        acceptance({
          'questions': [acceptanceQuestion('q~1')],
        }),
      );
      await showAcceptance(tester, source);
      await pressed(tester, 'analysis-tab-questions');
      await tester.enterText(find.byKey(const Key('analysis-question-words q~1')), 'In the tool folder.');
      source.live.value = acceptance();
      await tester.pumpAndSettle();
      expect(find.textContaining('In the tool folder.'), findsOneWidget);
    });

    testWidgets('as a reason stays at its point where that only changed, else is said to be gone', (tester) async {
      final source = AcceptanceSource(
        acceptance({
          'points': [acceptancePoint('i1')],
        }),
      );
      await showAcceptance(tester, source);
      await pressed(tester, 'analysis-group I1');
      await pressed(tester, 'analysis-point-reject alpha/i1~1');
      await tester.enterText(find.byKey(const Key('analysis-reject-reason alpha/i1~1')), 'Too wide.');

      source.live.value = acceptance({
        'points': [
          acceptancePoint('i1', {'key': 'alpha/i1~2', 'plan': 'Two classes.'}),
        ],
      });
      await tester.pumpAndSettle();
      await pressed(tester, 'analysis-reject-confirm alpha/i1~2');
      expect(source.calls, ['answer alpha/i1~2 REJECT Too wide.']);

      await pressed(tester, 'analysis-point-reject alpha/i1~2');
      await tester.enterText(find.byKey(const Key('analysis-reject-reason alpha/i1~2')), 'Still too wide.');
      source.live.value = acceptance();
      await tester.pumpAndSettle();
      expect(find.textContaining('Still too wide.'), findsOneWidget);
    });
  });
}

import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show AnalysisAgentLive;
import 'package:porelo_planning/src/shared/client.dart';

import 'support/acceptance_support.dart';

const _accepting = {
  'steps': [
    {'step': 'CHECK'},
    {'step': 'SAVE', 'points': 2, 'issues': 1, 'newIssues': 1},
    {'step': 'STOP'},
  ],
  'at': 'SAVE',
};

void main() {
  // Harm: the person cannot tell which point holds the rest, and every further try fails the same way.
  testWidgets('a point the board refuses is named with its issue, its field and the reason', (tester) async {
    final source =
        AcceptanceSource(
            acceptance({
              'points': [acceptancePoint('i1')],
            }),
          )
          ..refuses = const PlanningRefusal('EditNotAllowed', {
            'item': 'I1',
            'field': 'blockedBy',
            'reason': 'The blockers lead back to the issue.',
          }, 'The change to the item is not allowed.');
    await showAcceptance(tester, source);
    await pressed(tester, 'analysis-group I1');
    for (final way in ['analysis-accept-all', 'analysis-point-accept alpha/i1~1']) {
      await pressed(tester, way);
      expect(find.text('I1, blockedBy: The blockers lead back to the issue.'), findsOneWidget, reason: way);
    }
    expect(source.calls, hasLength(2));
  });

  // Harm: for a minute nothing says that the analysis is being saved, and the person presses again or leaves.
  testWidgets('from the press on, and in a window that pressed nothing, the page says how far the acceptance is', (
    tester,
  ) async {
    final source = AcceptanceSource(acceptance())..gate = Completer<void>();
    await showAcceptance(tester, source);
    final steps = find.byKey(const Key('analysis-accepting'));
    expect(steps, findsNothing);
    await pressed(tester, 'analysis-accept');
    expect(steps, findsOneWidget);
    source.live.value = acceptance({'accepting': _accepting});
    await tester.pump();
    expect(find.textContaining('step 2 of 3'), findsOneWidget);
    source.live.value = acceptance({'state': 'ACCEPTED'});
    source.gate!.complete();
    await tester.pumpAndSettle();
    expect(steps, findsNothing);

    await tester.pumpWidget(const SizedBox());
    final other = AcceptanceSource(
      acceptance({
        'accepting': _accepting,
        'points': [acceptancePoint('i1')],
      }),
    );
    await showAcceptance(tester, other);
    expect(steps, findsOneWidget);
    for (final key in ['analysis-accept', 'analysis-again', 'analysis-accept-all']) {
      expect(pressable(tester, key), isFalse, reason: key);
    }
  });

  testWidgets('a refused acceptance ends the steps and names each reason', (tester) async {
    final source = AcceptanceSource(acceptance())
      ..refuses = const PlanningRefusal('AnalysisRefused', {
        'code': 'NOT_ACCEPTABLE',
        'reasons': ['I1 waits on I2, which waits on it.'],
      }, 'Nothing was saved.');
    await showAcceptance(tester, source);
    await pressed(tester, 'analysis-accept');
    expect(find.byKey(const Key('analysis-accepting')), findsNothing);
    expect(find.text('I1 waits on I2, which waits on it.'), findsOneWidget);
    expect(pressable(tester, 'analysis-accept'), isTrue);
  });

  // Harm: the person takes a point for written that was not.
  testWidgets('an accepted analysis names each point it did not take over with why', (tester) async {
    final source = AcceptanceSource(
      acceptance({
        'state': 'ACCEPTED',
        'points': [
          acceptancePoint('i1', {'standing': 'ACCEPTED'}),
          acceptancePoint('i2', {'issue': 'I2', 'standing': 'REJECTED', 'reason': 'One module is enough.'}),
        ],
      }),
    );
    await showAcceptance(tester, source);
    Finder told(String words) =>
        find.descendant(of: find.byKey(const Key('analysis-not-taken-over')), matching: find.textContaining(words));
    expect(told('I2: '), findsOneWidget);
    expect(told('One module is enough.'), findsOneWidget);
    expect(told('I1'), findsNothing);

    source.live.value = acceptance({
      'state': 'ACCEPTED',
      'points': [
        acceptancePoint('i1', {'standing': 'ACCEPTED'}),
      ],
    });
    await tester.pump();
    expect(told('Every point was taken over.'), findsOneWidget);
  });

  // Harm: the person takes the issues for moved and the agents for ended while the tracker still refuses the move.
  testWidgets('an accepted analysis says what is still open of its moves and stops', (tester) async {
    Map<String, Object?> accepted(String live, [List<Object?> points = const []]) => {
      'state': 'ACCEPTED',
      'movesTo': 'Estimated',
      'agents': [acceptanceAgent(live: live)],
      'points': points,
    };
    final source = AcceptanceSource(acceptance(accepted(AnalysisAgentLive.resultGiven)));
    String why() => tester.widget<Text>(find.byKey(const Key('analysis-why'))).data!;
    await showAcceptance(tester, source, inAnalysis: {'I2'});
    expect(why(), contains('the issues go to Estimated'));
    expect(why(), contains('the agents are being stopped'));

    // The planner leaves an issue whose plan the person rejected where it stands.
    source.live.value = acceptance(
      accepted(AnalysisAgentLive.ended, [
        acceptancePoint('i2', {'issue': 'I2', 'standing': 'REJECTED', 'reason': 'One module is enough.'}),
      ]),
    );
    await tester.pump();
    expect(why(), contains('the issues stand in Estimated, and the agents have ended.'));
  });

  // Harm: a rejected new issue cannot be told from another one of the same repository and size.
  testWidgets('a new issue that was not taken over is named by its title', (tester) async {
    await showAcceptance(
      tester,
      AcceptanceSource(
        acceptance({
          'state': 'ACCEPTED',
          'points': [
            {
              ...acceptancePoint('n1', {'standing': 'REJECTED', 'reason': 'Not now.'}),
              'kind': 'PROPOSAL',
              'proposalKind': 'NEW_ISSUE',
              'repository': 'repo',
              'size': 'S',
              'title': 'The check names its host',
            }..remove('issue'),
          ],
        }),
      ),
    );
    expect(find.textContaining('The check names its host · rejected: Not now.'), findsOneWidget);
  });

  // Harm: a person who hears the screen is told nothing between the press and the end.
  testWidgets('each step of an acceptance and its end are told by a live region', (tester) async {
    final heard = tester.ensureSemantics();
    final source = AcceptanceSource(acceptance({'accepting': _accepting}));
    await showAcceptance(tester, source);
    void told(Finder what, String words) {
      expect(tester.getSemantics(what), isSemantics(isLiveRegion: true));
      expect(tester.getSemantics(what).label, words, reason: 'nothing else of the page is told again');
    }

    told(
      find.textContaining('step 2 of 3'),
      'Accepting the analysis · step 2 of 3: Save 2 points on the board: 1 issue and 1 new issue',
    );
    source.live.value = acceptance({'state': 'ACCEPTED'});
    await tester.pump();
    final end = find.byKey(const Key('analysis-why'));
    told(end, tester.widget<Text>(end).data!);
    heard.dispose();
  });
}

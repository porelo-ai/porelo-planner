import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanReport;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board/planning_board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_report.dart';
import 'package:porelo_planning/src/plans/plan_view.dart';

import 'support/plan_report_support.dart';
import 'support/story_work_support.dart';

Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
  await settle(tester);
}

/// The plan view over the mock plan with [change], its report as [set] gives it.
Future<MockPlanningSource> _show(
  WidgetTester tester,
  void Function(MockPlanningSource source) set, {
  Map<String, dynamic> change = const {},
}) async {
  final source = MockPlanningSource()..boards['demo'] = mockPlanningBoard();
  source.plans['demo'] = {
    ...jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>,
    ...change,
  };
  set(source);
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  tester.view
    ..physicalSize = const Size(1400, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningPlanView(board: board, now: () => DateTime.utc(2026, 1, 2, 4)),
      ),
    ),
  );
  await _answered(tester);
  return source;
}

String _words(WidgetTester tester) => tester.widget<Text>(find.byKey(const Key('plan-report-words'))).data!;

void main() {
  testWidgets('the line tells what happened and unfolds to every event, what waits for the person first', (
    tester,
  ) async {
    // Harm: the person comes back in the morning and does not see what waits for them, or a group is missing.
    await _show(tester, (source) => source.planReports['demo'] = nightReport());

    expect(_words(tester), contains('2 left for you, 1 task stopped, 3 decisions'));
    expect(find.byKey(const Key('plan-report-mark')), findsNothing, reason: 'only what is unfolded can be read');
    await tester.tap(find.byKey(const Key('plan-report-line')));
    await _answered(tester);

    double top(String group) => tester.getTopLeft(find.byKey(Key('plan-report-group $group'))).dy;
    for (final (index, group) in planReportGroups.indexed.skip(1)) {
      expect(top(group), greaterThan(top(planReportGroups[index - 1])), reason: group);
    }
    for (final entry in nightReport()) {
      final revision = (entry['event'] as Map)['revision'];
      expect(find.byKey(Key('plan-report-event $revision')), findsOneWidget, reason: 'the event $revision');
    }
  });

  testWidgets('a usage hold that ended does not read like its beginning', (tester) async {
    // Harm: the person takes a plan that goes on again for one that is held twice.
    await _show(tester, (source) => source.planReports['demo'] = nightReport());
    await tester.tap(find.byKey(const Key('plan-report-line')));
    await _answered(tester);
    Finder said(int revision, String words) => find.descendant(
      of: find.byKey(Key('plan-report-event $revision')),
      matching: find.textContaining(words, findRichText: true),
    );
    expect(said(23, 'limit is reached'), findsOneWidget);
    expect(said(24, 'no longer holds'), findsOneWidget);
    expect(said(24, 'is reached'), findsNothing);
  });

  testWidgets('a line names the story, the new end and the states, never an offer', (tester) async {
    // Harm: the person reads a number of the planner's own and cannot tell which work it was or where it went.
    await _show(tester, (source) => source.planReports['demo'] = nightReport());
    await tester.tap(find.byKey(const Key('plan-report-line')));
    await _answered(tester);
    Finder said(int revision, String words) => find.descendant(
      of: find.byKey(Key('plan-report-event $revision')),
      matching: find.textContaining(words, findRichText: true),
    );
    expect(find.textContaining('offer-', findRichText: true), findsNothing);
    expect(said(14, 'ST1 · B2, B3'), findsOneWidget, reason: 'the stopped work');
    expect(said(20, 'ST2 · B7'), findsOneWidget, reason: 'the landed work');
    expect(said(13, 'Building'), findsOneWidget, reason: 'the work rule of the order');
    expect(said(21, 'It now ends'), findsOneWidget);
    expect(said(12, 'From Building to Reading'), findsOneWidget);
  });

  testWidgets('an event shows its rule beside its two states, and one without issues its story alone', (tester) async {
    // Harm: the person sees where an item went and not under which of the project's rules, or reads an offer's number
    // where the planner left the issues out.
    await _show(
      tester,
      (source) => source.planReports['demo'] = [
        {
          'group': 'DECISION',
          'event': reportEvent(
            11,
            '2026-01-01T18:05:00Z',
            'ISSUE_MOVED',
            'B1',
            'An item moved.',
            rule: 'Reading',
            change: {'story': 'ST1', 'from': 'Building', 'to': 'Review'},
          ),
        },
        {
          'group': 'LANDED',
          'event': reportEvent(
            12,
            '2026-01-01T18:06:00Z',
            'WORK_LANDED',
            'offer-7',
            'Work landed.',
            change: {'run': 'r2', 'offer': 'offer-7', 'story': 'ST2', 'role': 'author'},
          ),
        },
      ],
    );
    await tester.tap(find.byKey(const Key('plan-report-line')));
    await _answered(tester);
    Finder said(int revision, String words) => find.descendant(
      of: find.byKey(Key('plan-report-event $revision')),
      matching: find.textContaining(words, findRichText: true),
    );
    expect(said(11, 'From Building to Review'), findsOneWidget);
    expect(said(11, 'Reading'), findsOneWidget);
    expect(said(12, 'ST2'), findsOneWidget);
    expect(said(12, 'offer-7'), findsNothing);
  });

  testWidgets('the usage is told with nothing new too, and one not known whole never as none', (tester) async {
    // Harm: the person takes a plan whose use is not known for one that used nothing, or use as something new.
    await _show(tester, (_) {}, change: {'tokensUsed': 1234567});
    expect(_words(tester), startsWith('Nothing new'));
    await tester.tap(find.byKey(const Key('plan-report-line')));
    await _answered(tester);
    String used() => tester.widget<Text>(find.byKey(const Key('plan-report-used'))).data!;
    expect(used(), contains('1.2 million'));

    await tester.pumpWidget(const SizedBox());
    await _show(tester, (_) {});
    await tester.tap(find.byKey(const Key('plan-report-line')));
    await _answered(tester);
    expect(used(), contains('not known'));
    expect(used(), isNot(contains('0')));
  });

  testWidgets('a mark as read covers what is shown, not what came since, and only the new is left', (tester) async {
    // Harm: an event that came while the person read is marked as read, and never seen.
    final shown = nightReport().take(4).toList();
    final source = await _show(tester, (source) => source.planReports['demo'] = shown, change: {'state': 'ENDED'});
    await tester.tap(find.byKey(const Key('plan-report-line')));
    await _answered(tester);
    source.planReports['demo'] = nightReport().take(5).toList();

    await tester.tap(find.byKey(const Key('plan-report-mark')));
    await _answered(tester);

    expect(source.planReadTo['demo'], 14, reason: 'the last revision shown');
    expect(_words(tester), endsWith(': 1 left for you'));
    await tester.tap(find.byKey(const Key('plan-report-mark')));
    await _answered(tester);
    expect(_words(tester), startsWith('Nothing new since'));
    expect(find.byKey(const Key('plan-report-mark')), findsNothing, reason: 'nothing is left to mark');
  });

  testWidgets('a report whose beginning is no longer kept says so and can be marked as read', (tester) async {
    // Harm: a report missing its beginning reads as whole, or can never be marked as read.
    final source = await _show(tester, (source) {
      source.planReports['demo'] = nightReport().skip(3).toList();
      source.planReportOldest['demo'] = 15;
    });

    expect(_words(tester), startsWith('Earlier events are no longer kept'));
    await tester.tap(find.byKey(const Key('plan-report-line')));
    await _answered(tester);
    await tester.tap(find.byKey(const Key('plan-report-mark')));
    await _answered(tester);
    expect(source.planReadTo['demo'], 28);
    expect(_words(tester), startsWith('Nothing new since'));
  });

  testWidgets('a report whose beginning is gone and that holds nothing else can be marked as read', (tester) async {
    // Harm: the line that earlier events are gone never goes away.
    final source = await _show(tester, (source) {
      source.planReports['demo'] = [];
      source.planReportOldest['demo'] = 15;
    });

    expect(_words(tester), startsWith('Earlier events are no longer kept'));
    await tester.tap(find.byKey(const Key('plan-report-line')));
    await _answered(tester);
    await tester.tap(find.byKey(const Key('plan-report-mark')));
    await _answered(tester);
    expect(source.planReadTo['demo'], 14, reason: 'up to the oldest event kept');
    expect(_words(tester), startsWith('Nothing new since'));
    expect(find.byKey(const Key('plan-report-mark')), findsNothing, reason: 'nothing is left to mark');
  });

  test('every page is read before anything is told, and one that does not move on is refused', () async {
    // Harm: the line counts the first page alone, or a wrong answer is asked for without an end.
    final source = MockPlanningSource()
      ..planReports['any'] = nightReport()
      ..planReportPage = 5;
    final read = await planReportAll((since) => source.readPlanReport('any', 'mock-plan', since: since));
    expect(read.entries.length, nightReport().length);
    expect(read.revision, 28);

    await expectLater(
      planReportAll(
        (since) async => PlanReport.fromJson({'since': 1, 'revision': 0, 'entries': <Object>[], 'next': 1}),
      ),
      throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'BadAnswer')),
    );
  });
}

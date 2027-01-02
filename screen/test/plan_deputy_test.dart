import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:ui' show PointerDeviceKind;

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Plan;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board/planning_board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_deputy.dart';
import 'package:porelo_planning/src/plans/plan_view.dart';
import 'package:porelo_planning/src/shared/ui/agent_figure.dart';

import 'support/plan_report_support.dart';
import 'support/story_work_support.dart';

/// Three hours into the mock plan.
final _now = DateTime.utc(2026, 1, 1, 17);

/// A deputy that started before the plan's first group, was gone for 25 minutes and runs again; its acts are two
/// answers, one of them for an issue that is not in the plan, and a report.
const _deputy = {
  'state': 'RUNNING',
  'switches': [
    {'at': '2026-01-01T13:45:00Z', 'on': true},
    {'at': '2026-01-01T15:02:00Z', 'on': false},
    {'at': '2026-01-01T15:20:00Z', 'on': true},
  ],
  'ran': [
    {'since': '2026-01-01T13:50:00Z', 'until': '2026-01-01T15:00:00Z'},
    {'since': '2026-01-01T15:25:00Z'},
  ],
  'acts': [
    {'at': '2026-01-01T14:40:00Z', 'issue': 'B540', 'answer': 'RETRY_START'},
    {'at': '2026-01-01T15:50:00Z', 'issue': 'B871', 'answer': 'LEAVE'},
    {'at': '2026-01-01T16:30:00Z', 'issue': 'HO156', 'finding': 'STALLED', 'outcome': 'STOPPED'},
  ],
};

/// A planner whose next switch waits, or is refused, as the test says.
class _Source extends MockPlanningSource {
  Completer<void>? switchHeld;

  @override
  Future<Plan> switchDeputy(String project, String plan, {required bool on}) async {
    await switchHeld?.future;
    return super.switchDeputy(project, plan, on: on);
  }
}

Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
  await settle(tester);
}

/// The page of the mock plan with [change], at [width].
Future<_Source> _show(
  WidgetTester tester, {
  Map<String, Object?> change = const {},
  List<Map<String, dynamic>> report = const [],
  double width = 1400,
}) async {
  final source = _Source()..boards['demo'] = mockPlanningBoard();
  source.plans['demo'] = {
    ...jsonDecode(File('../planner/app/src/main/resources/mock/plan.json').readAsStringSync()) as Map<String, dynamic>,
    ...change,
  };
  source.planReports['demo'] = report;
  final board = ProjectBoard(source, 'demo')..runs.planner = source;
  addTearDown(() async {
    board.dispose();
    await tester.runAsync(source.end);
  });
  tester.view
    ..physicalSize = Size(width, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningPlanView(board: board, now: () => _now),
      ),
    ),
  );
  await _answered(tester);
  return source;
}

Finder _mark(int index) => find.byKey(Key('plan-deputy-mark $index'));

/// What the tip says with the pointer at [at].
Future<String> _tip(WidgetTester tester, TestGesture mouse, Offset at) async {
  await mouse.moveTo(at);
  await settle(tester);
  final words = find.descendant(of: find.byKey(const Key('plan-tip')), matching: find.byType(Text));
  return words.evaluate().isEmpty ? '' : tester.widget<Text>(words.first).data!;
}

void main() {
  // Harm: the person cannot see when nobody answered for them, or what the deputy did in their place.
  testWidgets('the deputy has the first row, with its times and a mark for each act', (tester) async {
    await _show(tester, change: {'deputy': _deputy});
    final label = find.text('Deputy');
    expect(label, findsOneWidget);
    expect(tester.getTopLeft(label).dy, lessThan(tester.getTopLeft(find.text('Core')).dy));
    expect(find.text("deputy's answer"), findsOneWidget);
    expect(find.text("deputy's report"), findsOneWidget);
    expect(_mark(2), findsOneWidget);
    expect(_mark(3), findsNothing);
    final centers = [for (var index = 0; index < 3; index++) tester.getCenter(_mark(index))];
    // The marks stand at their times: 14:40, 15:50 and 16:30, so 70 and 40 minutes apart.
    expect((centers[1].dx - centers[0].dx) / (centers[2].dx - centers[1].dx), closeTo(70 / 40, 0.05));
    final minute = (centers[1].dx - centers[0].dx) / 70;

    final mouse = await tester.createGesture(kind: PointerDeviceKind.mouse);
    await mouse.addPointer(location: Offset.zero);
    addTearDown(mouse.removePointer);
    expect(await _tip(tester, mouse, centers[0]), endsWith('B540 started again'));
    expect(await _tip(tester, mouse, centers[1]), endsWith('B871 left to you'));
    expect(await _tip(tester, mouse, centers[2]), endsWith('HO156 reported, its task stopped'));
    expect(
      await _tip(tester, mouse, centers[0] - Offset(20 * minute, 0)),
      allOf(startsWith('Deputy, '), contains(' to ')),
    );
    expect(await _tip(tester, mouse, centers[0] + Offset(32 * minute, 0)), '', reason: 'it did not run then');
    expect(await _tip(tester, mouse, centers[1] - Offset(18 * minute, 0)), endsWith(' to now'));
  });

  // Harm: of a reported task with several issues only the last can be read and opened, since its marks cover each other.
  testWidgets('a report of a task with several issues is one mark that names them all and opens the first', (
    tester,
  ) async {
    Map<String, String> report(String at, String issue, {String outcome = 'STOPPED'}) => {
      'at': at,
      'issue': issue,
      'finding': 'STALLED',
      'outcome': outcome,
    };
    const at = '2026-01-01T16:30:00Z';
    await _show(
      tester,
      change: {
        'deputy': {
          'state': 'RUNNING',
          'switches': <Object>[],
          'ran': [
            {'since': '2026-01-01T13:50:00Z'},
          ],
          'acts': [
            {'at': '2026-01-01T14:40:00Z', 'issue': 'B540', 'answer': 'RETRY_START'},
            {'at': '2026-01-01T14:40:00Z', 'issue': 'B541', 'answer': 'RETRY_START'},
            report('2026-01-01T15:30:00Z', 'B542'),
            report(at, 'HO156'),
            report(at, 'HO157'),
          ],
        },
      },
    );
    expect(_mark(3), findsOneWidget, reason: 'two answers, a report and the report of two issues');
    expect(_mark(4), findsNothing);
    final mouse = await tester.createGesture(kind: PointerDeviceKind.mouse);
    await mouse.addPointer(location: Offset.zero);
    addTearDown(mouse.removePointer);
    final mark = tester.getCenter(_mark(3));
    expect(await _tip(tester, mouse, mark), endsWith('HO156, HO157 reported, its task stopped'));
    expect(await _tip(tester, mouse, tester.getCenter(_mark(2))), endsWith(' B542 reported, its task stopped'));
    await tester.tapAt(mark);
    await _answered(tester);
    expect(tester.widget<Text>(find.byKey(const Key('plan-crumb issue'))).data, 'HO156');
  });

  // Harm: a project without a deputy's role reads a row and marks of something it does not have.
  testWidgets('without a deputy neither its row nor its marks are named', (tester) async {
    await _show(tester);
    expect(find.text('Deputy'), findsNothing);
    expect(find.text("deputy's answer"), findsNothing);
    expect(find.text("deputy's report"), findsNothing);
  });

  Map<String, Object?> deputy(String state, {String? why, bool atWork = false, bool? on}) => {
    'state': state,
    'why': ?why,
    'switches': [
      if (on != null) {'at': '2026-01-01T14:00:00Z', 'on': on},
    ],
    'ran': [
      {'since': '2026-01-01T14:02:00Z', 'until': ?(atWork ? null : '2026-01-01T15:00:00Z')},
    ],
    'acts': <Object>[],
  };
  final switched = find.byKey(const Key('plan-deputy-switch'));
  String standing(WidgetTester tester) =>
      tester.widget<Text>(find.byKey(const Key('plan-deputy-standing'))).textSpan!.toPlainText();

  // Harm: the person counts on a deputy that answers nothing, or takes one still ending for one at work.
  for (final (answer, words, on) in [
    (deputy('OFF'), 'Deputy off', false),
    (deputy('OFF', atWork: true), 'Deputy off, its task is ending', false),
    (deputy('STARTING'), 'Deputy starting…', true),
    (deputy('RUNNING', atWork: true), 'Deputy running', true),
    (deputy('NOT_RUNNING', why: 'No key is left.'), 'Deputy not running', true),
    (deputy('A_LATER_ONE', on: true), 'Deputy not running', true),
    (deputy('A_LATER_ONE', on: false), 'Deputy off', false),
  ]) {
    testWidgets('the line above the chart says "$words" for ${answer['state']} with ${answer['switches']}', (
      tester,
    ) async {
      for (final width in [1400.0, 390.0]) {
        await _show(tester, change: {'deputy': answer}, width: width);
        expect(standing(tester), words, reason: 'at $width');
        expect(tester.widget<Switch>(switched).value, on, reason: 'at $width');
        expect(tester.takeException(), isNull, reason: 'at $width');
      }
    });
  }

  // Harm: the figure looks at work while nobody answers for the person, or a screen reader reads the deputy twice.
  testWidgets('the figure of the deputy is awake while it starts or runs alone, and never leaves its switch', (
    tester,
  ) async {
    final figures = find.byType(PlanDeputyFigure);
    for (final (answer, awake) in [
      (deputy('OFF'), false),
      (deputy('OFF', atWork: true), false),
      (deputy('STARTING'), true),
      (deputy('RUNNING', atWork: true), true),
      (deputy('NOT_RUNNING', why: 'No key is left.'), false),
    ]) {
      for (final width in [1400.0, 390.0]) {
        await _show(tester, change: {'deputy': answer}, width: width);
        final reason = '${answer['state']} at $width';
        expect(figures, findsNWidgets(width > 1000 ? 2 : 1), reason: reason);
        for (final shown in tester.widgetList<AgentFigure>(
          find.descendant(of: figures, matching: find.byType(AgentFigure)),
        )) {
          expect(shown.awake, awake, reason: reason);
        }
        final beside = find.descendant(of: find.byType(PlanDeputySwitch), matching: figures);
        expect(tester.getCenter(beside).dy, closeTo(tester.getCenter(switched).dy, 1), reason: reason);
        expect(tester.getTopRight(beside).dx, lessThan(tester.getTopLeft(switched).dx), reason: reason);
        expect(
          find.descendant(of: beside, matching: find.byType(ExcludeSemantics)),
          findsOneWidget,
          reason: reason,
        );
      }
    }
  });

  // Harm: a deputy does not run and the person does not learn what to do, or cannot read the page any further.
  testWidgets('why it does not run stands below the line in every width and covers nothing', (tester) async {
    final why = 'The deputy cannot start: ${'Porelo refused it for a long reason. ' * 6}'.trim();
    for (final width in [1400.0, 390.0]) {
      await _show(
        tester,
        change: {'deputy': deputy('NOT_RUNNING', why: why)},
        width: width,
      );
      final line = find.byKey(const Key('plan-deputy-why'));
      expect(tester.widget<Text>(line).data, why, reason: 'at $width');
      expect(
        tester.getTopLeft(line).dy,
        greaterThanOrEqualTo(tester.getBottomLeft(find.byKey(const Key('plan-read-again'))).dy),
        reason: 'at $width',
      );
      expect(tester.takeException(), isNull, reason: 'at $width');
    }
    await _show(tester, change: {'deputy': deputy('RUNNING')});
    expect(find.byKey(const Key('plan-deputy-why')), findsNothing);
  });

  // Harm: the switch is offered where no deputy can run, and each press is refused.
  testWidgets('a plan without a deputy and an ended plan show no switch', (tester) async {
    await _show(tester);
    expect(switched, findsNothing);
    await _show(tester, change: {'state': 'ENDED', 'deputy': deputy('OFF')});
    expect(switched, findsNothing);
  });

  // Harm: the press switches nothing, or the page goes on saying what stood before it.
  testWidgets('a press switches the deputy, and the line and the chart tell of it', (tester) async {
    final source = await _show(tester, change: {'deputy': deputy('OFF')});
    await tester.tap(switched);
    await _answered(tester);
    expect(standing(tester), 'Deputy running');
    expect(((source.plans['demo']!['deputy'] as Map)['switches'] as List).single, containsPair('on', true));
    await tester.tap(switched);
    await _answered(tester);
    expect(standing(tester), 'Deputy off');
  });

  // Harm: the switch stays where it was and nobody says why, or a second press is sent while the first is open.
  testWidgets('a refused switch is said, and none is sent while one is under way', (tester) async {
    final source = await _show(tester, change: {'deputy': deputy('OFF')});
    source.switchHeld = Completer<void>();
    await tester.tap(switched);
    await tester.pump();
    expect(tester.widget<Switch>(switched).onChanged, isNull);
    source.switchHeld!.completeError(const PlanningRefusal('NoPlan', {}, 'The plan runs no longer.'));
    await _answered(tester);
    expect(find.text('The deputy was not switched: The plan runs no longer.'), findsOneWidget);
    expect(
      tester.getTopLeft(find.byKey(const Key('plan-deputy-refused'))).dy,
      greaterThanOrEqualTo(tester.getBottomLeft(find.byKey(const Key('plan-read-again'))).dy),
      reason: 'in the place of why it does not run',
    );
    expect(standing(tester), 'Deputy off');
    expect(tester.widget<Switch>(switched).onChanged, isNotNull);
  });

  // Harm: the person cannot tell when they left the plan to its deputy and when they took it back.
  testWidgets('each switch is marked in the chart at its time', (tester) async {
    await _show(tester, change: {'deputy': _deputy});
    expect(find.text('deputy on'), findsOneWidget);
    expect(find.text('deputy off'), findsOneWidget);
    final first = tester.getCenter(_mark(0));
    final minute = (tester.getCenter(_mark(1)).dx - first.dx) / 70;
    final mouse = await tester.createGesture(kind: PointerDeviceKind.mouse);
    await mouse.addPointer(location: Offset.zero);
    addTearDown(mouse.removePointer);
    expect(await _tip(tester, mouse, first + Offset(22 * minute, 0)), endsWith('You switched the deputy off'));
    expect(await _tip(tester, mouse, first + Offset(40 * minute, 0)), endsWith('You switched the deputy on'));
  });

  // Harm: a deputy that never ran looks like a project without one, or breaks the chart.
  testWidgets('before its first start the row is empty', (tester) async {
    await _show(
      tester,
      change: {
        'deputy': {'state': 'OFF', 'switches': <Object>[], 'ran': <Object>[], 'acts': <Object>[]},
      },
    );
    expect(find.text('Deputy'), findsOneWidget);
    expect(_mark(0), findsNothing);
    expect(tester.takeException(), isNull);
  });

  // Harm: the person reads that the deputy acted on an issue and has to look for it, or a press on nothing jumps.
  testWidgets('a press on a mark opens its issue, one that left the plan too, and a press on the bar nothing', (
    tester,
  ) async {
    await _show(tester, change: {'deputy': _deputy});
    final first = tester.getCenter(_mark(0));
    final minute = (tester.getCenter(_mark(1)).dx - first.dx) / 70;
    await tester.tapAt(first - Offset(20 * minute, 0));
    await _answered(tester);
    expect(find.byKey(const Key('plan-panel')), findsNothing);

    for (final (index, issue, story) in [(0, 'B540', 'ST291'), (1, 'B871', 'ST296')]) {
      await tester.tapAt(tester.getCenter(_mark(index)));
      await _answered(tester);
      expect(tester.widget<Text>(find.byKey(const Key('plan-crumb issue'))).data, issue);
      expect(
        find.descendant(of: find.byKey(const Key('plan-crumb story')), matching: find.textContaining(story)),
        findsOneWidget,
      );
      await tester.tap(find.byKey(const Key('plan-panel-close')));
      await settle(tester);
    }
  });

  // Harm: the list of a narrow window names the deputy as an agent without work.
  testWidgets('the list of a narrow window has no row of the deputy', (tester) async {
    await _show(tester, change: {'deputy': _deputy}, width: 390);
    expect(find.byKey(const Key('plan-list')), findsOneWidget);
    expect(find.text('Deputy'), findsNothing);
  });

  // Harm: a plan stands still and its page does not say why.
  testWidgets('a held plan says why above the chart in the planner\'s words', (tester) async {
    await _show(
      tester,
      change: {
        'held': [
          {'code': 'USAGE_REACHED', 'text': 'The usage limit is reached.'},
          {'code': 'A_LATER_ONE', 'text': 'Something new holds it.'},
        ],
      },
    );
    final held = find.byKey(const Key('plan-page-held'));
    expect(
      [for (final text in tester.widgetList<Text>(find.descendant(of: held, matching: find.byType(Text)))) text.data],
      ['The plan starts nothing now:', 'The usage limit is reached.', 'Something new holds it.'],
    );
    expect(tester.getBottomLeft(held).dy, lessThanOrEqualTo(tester.getTopLeft(find.byKey(const Key('plan-gantt'))).dy));
  });

  testWidgets('a plan that is not held says nothing of it', (tester) async {
    // Harm: the person looks for what holds a plan that goes on.
    await _show(tester);
    expect(find.byKey(const Key('plan-page-held')), findsNothing);
  });

  // Harm: the stop of the deputy reads as the stop of a story the planner does not know.
  testWidgets('the report names the stop of the deputy as the plan\'s', (tester) async {
    await _show(
      tester,
      report: [
        {
          'group': 'TASK_STOPPED',
          'event': reportEvent(
            9,
            '2026-01-01T15:00:00Z',
            'TASK_STOPPED',
            'mock-plan',
            "The plan's deputy was silent for two intervals, so the planner stopped it.",
          ),
        },
      ],
    );
    await tester.tap(find.byKey(const Key('plan-report-line')));
    await _answered(tester);
    final event = find.byKey(const Key('plan-report-event 9'));
    expect(find.descendant(of: event, matching: find.text('Whole plan')), findsOneWidget);
    expect(find.textContaining('A story the planner does not name'), findsNothing);
  });
}

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/block_place.dart';
import 'package:porelo_planning/src/client.dart';
import 'package:porelo_planning/src/hooks.dart';
import 'package:porelo_planning/src/plan/plan_read.dart';
import 'package:porelo_planning/src/plan/plans_page.dart';
import 'package:porelo_planning/src/plan/plans_read.dart';

import 'support/story_work_support.dart';

/// The clock the page and the mock's plans are set against: late morning, so each plan's times fall on today or
/// tomorrow alike on every run.
final _now = DateTime(2026, 12, 17, 10, 52);

/// The ids of the mock's plans in the page's first order, by state and then name.
const _byState = ['ccng-8-9', 'plan-04-06', 'builds-fast', 'telemetry-1', 'ccng-7'];

class _Shown {
  _Shown(this.source, this.plans);

  final MockPlanningSource source;
  final PlanningPlans plans;
  final opened = <PlanSummary>[];
  final kept = <String>[];
}

/// The Plans page at [width] over the mock's five plans, or what [setUp] makes of them.
Future<_Shown> _show(
  WidgetTester tester, {
  required double width,
  void Function(MockPlanningSource source)? setUp,
  List<String> projects = const ['porelo', 'porelo-planner'],
  String? sortKept,
}) async {
  tester.view
    ..physicalSize = Size(width, 2400)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final source = MockPlanningSource()..machinePlans = mockMachinePlans(_now.toUtc());
  setUp?.call(source);
  final plans = PlanningPlans(() => source, clock: () => _now);
  final shown = _Shown(source, plans);
  addTearDown(() async {
    plans.dispose();
    await tester.runAsync(source.end);
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlansPage(
          plans: plans,
          projects: projects,
          sortKept: sortKept,
          keepSort: shown.kept.add,
          onOpen: shown.opened.add,
          now: () => _now,
        ),
      ),
    ),
  );
  await settle(tester);
  return shown;
}

/// The ids of the rows shown, from top to bottom.
List<String> _rows(WidgetTester tester) {
  final rows = find.byWidgetPredicate((widget) => '${widget.key}'.startsWith("[<'plans-row "));
  final keyed = [
    for (final element in rows.evaluate())
      (
        '${element.widget.key}'.replaceFirst("[<'plans-row ", '').replaceFirst("'>]", ''),
        tester.getTopLeft(find.byWidget(element.widget)).dy,
      ),
  ]..sort((a, b) => a.$2.compareTo(b.$2));
  return [for (final (id, _) in keyed) id];
}

String _text(WidgetTester tester, String key) => tester.widget<Text>(find.byKey(Key(key))).data!;

Future<void> _tap(WidgetTester tester, String key) async {
  final target = find.byKey(Key(key));
  await tester.ensureVisible(target);
  await tester.pump();
  await tester.tap(target);
  await settle(tester);
}

/// Every text on the page wraps: none of the page's own is set to cut to a line or end in an ellipsis, and none drawn,
/// the filter's hint among them, which the field itself sets to an ellipsis, is cut at its width.
void _wraps(WidgetTester tester) {
  final page = find.byType(PlansPage);
  final own = find
      .descendant(of: page, matching: find.byType(Text))
      .evaluate()
      .where((element) => element.findAncestorWidgetOfExactType<TextField>() == null);
  for (final element in own) {
    final text = element.widget as Text;
    expect(text.overflow, isNot(TextOverflow.ellipsis), reason: '${text.data}');
    expect(text.maxLines, isNull, reason: '${text.data}');
    expect(text.softWrap, isNot(false), reason: '${text.data}');
  }
  final drawn = find.descendant(of: page, matching: find.byType(RichText));
  expect(drawn, findsWidgets);
  for (final element in drawn.evaluate()) {
    final paragraph = element.renderObject! as RenderParagraph;
    expect(paragraph.didExceedMaxLines, isFalse, reason: paragraph.text.toPlainText());
  }
}

void main() {
  // Harm: a place naming one plan opens another, or the Plans page is reached by no place at all.
  test('a place keeps the Plans view and the plan it opens', () {
    final plans = planningPlaceWritten(const PlanningPlace(view: PlanningView.plans));
    expect(planningPlaceOf(plans).view, PlanningView.plans);
    final one = planningPlaceWritten(const PlanningPlace(project: 'porelo', view: PlanningView.plan, plan: 'ccng-8-9'));
    expect(planningPlaceOf(one), const PlanningPlace(project: 'porelo', view: PlanningView.plan, plan: 'ccng-8-9'));
  });

  // Harm: a plan of the planner's answer read with a figure it does not have, shown as 0.
  test('a plan whose tasks recorded no tokens has no share of its tokens, never 0', () {
    final plan = PlanSummary.from({
      'id': 'p',
      'state': 'RUNNING',
      'project': 'demo',
      'revision': 1,
      'issues': 2,
      'built': 0,
      'bounds': {'end': '2026-12-17T20:00:00Z', 'tokens': 100},
    });
    expect(plan.tokensUsed, isNull);
    expect(plan.tokensShare, isNull);
    expect(
      () => PlanSummary.from({'id': 'p', 'state': 'PAUSED', 'project': 'demo', 'revision': 1, 'issues': 0, 'built': 0}),
      throwsFormatException,
      reason: 'a state the screen does not know refuses the answer',
    );
  });

  for (final width in [390.0, 1200.0]) {
    group('at ${width.toInt()} wide', () {
      // Harm: a plan of the machine is missing, out of order, or its figures say other than the planner's.
      testWidgets('lists every plan of the machine with its line, chips and share', (tester) async {
        await _show(tester, width: width);

        expect(find.byKey(const Key('plans-page')), findsOneWidget);
        expect(_rows(tester), _byState, reason: 'running, then drafts, then ended, each by name');
        expect(_text(tester, 'plans-title'), 'Plans on this machine');
        expect(_text(tester, 'plans-counts'), '5 plans of 2 projects · 2 running · 2 drafts');
        expect(
          _text(tester, 'plans-line ccng-8-9'),
          'porelo · 2 stories · 17 issues, 6 built · since 06:40 · ends 18:40',
        );
        expect(
          _text(tester, 'plans-line plan-04-06'),
          'porelo-planner · 2 stories · 9 issues, 1 built · since 10:04 · ends tomorrow 06:04',
        );
        expect(_text(tester, 'plans-line telemetry-1'), 'porelo · 1 story · 6 issues · ready to release');
        expect(
          _text(tester, 'plans-line builds-fast'),
          'porelo · 1 story · 8 issues · 2 checks open: BLD 3 has no estimate, BLD 5 has no estimate',
        );
        expect(_text(tester, 'plans-line ccng-7'), 'porelo · 1 story · 7 issues, all built · ended today 01:02');
        expect(_text(tester, 'plans-share ccng-8-9'), '35 % of its time, 22 % of its tokens');
        expect(_text(tester, 'plans-share ccng-7'), 'every issue built');
        expect(find.byKey(const Key('plans-share telemetry-1')), findsNothing, reason: 'a draft has no share yet');
        expect(find.byKey(const Key('plans-needs ccng-8-9')), findsOneWidget);
        expect(find.byKey(const Key('plans-needs plan-04-06')), findsNothing);
        expect(find.byKey(const Key('plans-open ccng-7')), findsOneWidget, reason: 'an ended plan opens too');
        expect(find.byKey(const Key('plans-release telemetry-1')), findsOneWidget);
        expect(_text(tester, 'plans-foot'), 'Read from the planner of this machine · just now');
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: a row's fold says other than the plan's stories, lanes and bounds.
      testWidgets('a row unfolds into its stories, lanes and bounds', (tester) async {
        await _show(tester, width: width);
        await _tap(tester, 'plans-fold ccng-8-9');

        for (final words in [
          '[CCNG 8] Split app-base and app-model',
          '[CCNG 9] Split wire and core',
          'Agent Core · 3 sub-agents',
          'ends today 18:40',
          '12 h, 600 M tokens',
        ]) {
          expect(
            find.descendant(of: find.byKey(const Key('plans-row ccng-8-9')), matching: find.text(words)),
            findsOneWidget,
            reason: words,
          );
        }
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: the switch shows plans of another state, or loses some of the chosen one.
      testWidgets('the state switch lists the plans of one state', (tester) async {
        await _show(tester, width: width);
        await _tap(tester, 'plans-state running');
        expect(_rows(tester), ['ccng-8-9', 'plan-04-06']);
        await _tap(tester, 'plans-state drafts');
        expect(_rows(tester), ['builds-fast', 'telemetry-1']);
        await _tap(tester, 'plans-state ended');
        expect(_rows(tester), ['ccng-7']);
        await _tap(tester, 'plans-state all');
        expect(_rows(tester), _byState);
        expect(_text(tester, 'plans-counts'), '5 plans of 2 projects · 2 running · 2 drafts', reason: 'counts all');
      });

      // Harm: the filter hides a plan every word names, or keeps one a word does not.
      testWidgets('the filter keeps the plans every word occurs in', (tester) async {
        await _show(tester, width: width);
        await tester.enterText(find.byKey(const Key('plans-filter')), 'CCNG');
        await settle(tester);
        expect(_rows(tester), ['ccng-8-9', 'ccng-7'], reason: 'by name');

        await tester.enterText(find.byKey(const Key('plans-filter')), 'wire core');
        await settle(tester);
        expect(_rows(tester), ['ccng-8-9'], reason: 'every word, in a story title');

        await tester.enterText(find.byKey(const Key('plans-filter')), 'porelo-planner');
        await settle(tester);
        expect(_rows(tester), ['plan-04-06'], reason: 'by project');

        await tester.enterText(find.byKey(const Key('plans-filter')), '#40');
        await settle(tester);
        expect(_rows(tester), ['builds-fast'], reason: 'by a story\'s number');

        await tester.enterText(find.byKey(const Key('plans-filter')), 'nothing like it');
        await settle(tester);
        expect(_rows(tester), isEmpty);
        expect(find.byKey(const Key('plans-none')), findsOneWidget);
        expect(tester.takeException(), isNull);
      });

      // Harm: the sort chosen orders otherwise, or is forgotten on the machine.
      testWidgets('the sort orders the plans and is kept', (tester) async {
        final shown = await _show(tester, width: width);
        await _tap(tester, 'plans-sort');
        await _tap(tester, 'plans-sort name');
        expect(_rows(tester), ['builds-fast', 'ccng-7', 'ccng-8-9', 'plan-04-06', 'telemetry-1']);
        expect(shown.kept, ['name']);
        expect(find.text('Sorted by name'), findsOneWidget);

        await _tap(tester, 'plans-sort');
        await _tap(tester, 'plans-sort project');
        expect(_rows(tester), ['ccng-8-9', 'builds-fast', 'telemetry-1', 'ccng-7', 'plan-04-06']);

        await _tap(tester, 'plans-sort');
        await _tap(tester, 'plans-sort end');
        expect(_rows(tester), ['ccng-7', 'ccng-8-9', 'plan-04-06', 'builds-fast', 'telemetry-1'], reason: 'none last');
        expect(shown.kept, ['name', 'project', 'end']);
      });

      // Harm: a sort kept on the machine is not the one the page opens with.
      testWidgets('opens with the sort kept for the machine', (tester) async {
        await _show(tester, width: width, sortKept: 'name');
        expect(_rows(tester).first, 'builds-fast');
        expect(find.text('Sorted by name'), findsOneWidget);
      });

      // Harm: Open opens another plan, or none.
      testWidgets('Open hands the running plan to the plan view', (tester) async {
        final shown = await _show(tester, width: width);
        await _tap(tester, 'plans-open plan-04-06');
        expect([for (final plan in shown.opened) plan.id], ['plan-04-06']);
        expect(shown.opened.single.project, 'porelo-planner');
      });

      // Harm: a draft with a check open is released, or its checks stay hidden.
      testWidgets('a draft with checks open shows its checks instead of releasing', (tester) async {
        final shown = await _show(tester, width: width);
        await _tap(tester, 'plans-release builds-fast');
        expect(shown.source.releases, isEmpty, reason: 'nothing is sent');
        final checks = find.byKey(const Key('plans-checks builds-fast'));
        expect(checks, findsOneWidget);
        for (final check in ['BLD 3 has no estimate', 'BLD 5 has no estimate']) {
          expect(
            find.descendant(of: checks, matching: find.text(check)),
            findsOneWidget,
            reason: 'each check names its issue',
          );
        }
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: a draft whose checks are settled is not released, or the list still shows it as a draft.
      testWidgets('a settled draft is released and listed as running', (tester) async {
        final shown = await _show(tester, width: width);
        await _tap(tester, 'plans-release telemetry-1');
        expect(shown.source.releases, ['porelo/telemetry-1@3']);
        expect(
          find.descendant(of: find.byKey(const Key('plans-chip telemetry-1')), matching: find.text('Running')),
          findsOneWidget,
        );
        expect(_text(tester, 'plans-counts'), '5 plans of 2 projects · 3 running · 1 draft');
      });

      // Harm: New plan makes a draft of another project, or leaves the person on the list.
      testWidgets('New plan makes a draft of the project chosen and opens it', (tester) async {
        final shown = await _show(tester, width: width);
        await _tap(tester, 'plans-new');
        await _tap(tester, 'plans-new porelo-planner');
        expect(shown.source.newPlans, ['porelo-planner']);
        expect([for (final plan in shown.opened) (plan.project, plan.isDraft)], [('porelo-planner', true)]);
      });

      // Harm: a minimal installation lists plans it cannot keep, or says nothing of the step to the full one.
      testWidgets('the minimal installation names the step to the full one and lists nothing', (tester) async {
        await _show(
          tester,
          width: width,
          setUp: (source) => source.plansRefused = const PlanningRefusal('PlansNeedFullInstallation', {
            'step': 'Install the full installation.',
            'command': 'echo marker',
          }, 'Plans need the full installation.'),
        );
        expect(find.byKey(const Key('plan-needs-full')), findsOneWidget);
        expect(find.byKey(const Key('plan-needs-full step')), findsOneWidget);
        expect(_rows(tester), isEmpty);
        expect(find.byKey(const Key('plans-none')), findsNothing);
        expect(tester.takeException(), isNull);
      });

      // Harm: a planner that does not answer reads as a machine with no plans.
      testWidgets('an unreached planner is said, never an empty list', (tester) async {
        final shown = await _show(
          tester,
          width: width,
          setUp: (source) => source.plansRefused = const PlanningRefusal('Unreachable', {}, 'The planner is away.'),
        );
        expect(find.byKey(const Key('plans-unreached')), findsOneWidget);
        expect(find.byKey(const Key('plans-none')), findsNothing);
        expect(_rows(tester), isEmpty);

        shown.source.plansRefused = null;
        await _tap(tester, 'plans-read');
        expect(_rows(tester), _byState, reason: 'Read again lists them once the planner answers');
      });
    });
  }
}

import 'package:flutter/rendering.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDraftIssue, PlanSummary, PlansList;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';
import 'package:porelo_planning/src/plans/plans_need_homeserver.dart';
import 'package:porelo_planning/src/plans/plans_page.dart';
import 'package:porelo_planning/src/plans/plans_read.dart';

import 'support/story_work_support.dart';
import 'support/both_blocks.dart';

/// The clock the page and the mock's plans are set against: late morning, so each plan's times fall on today or
/// tomorrow alike on every run.
final _now = DateTime(2026, 12, 17, 10, 52);

/// A running plan as listPlans names it with every member it may leave out left out.
Map<String, dynamic> _running() => {
  'id': 'p',
  'state': 'RUNNING',
  'project': 'demo',
  'revision': 1,
  'stories': [
    {'story': 'demo#1'},
  ],
  'issues': 2,
  'bounds': {'end': '2026-12-17T20:00:00Z', 'tokens': 100},
  'needsYou': 0,
  'lanes': <Object>[],
};

/// [json] as the machine's plans are read, each checked for what the page cannot show.
PlanSummary _read(Map<String, dynamic> json) => (PlansList.fromJson({
  'plans': [json],
})..check()).plans.single;

/// The page's plans with the members [left] names left out of the plan [id].
void Function(MockPlanningSource) _without(String id, List<String> left) => (source) {
  final plan = source.machinePlans!.firstWhere((each) => each['id'] == id);
  for (final member in left) {
    plan.remove(member);
  }
};

/// The ids of the page's plans in its first order, by state and then name.
const _byState = ['ccng-8-9', 'plan-04-06', 'builds-fast', 'telemetry-1', 'ccng-7'];

/// A window that opens a machine's page, recording each provider and section it was asked for.
class _Window extends Fake implements PlanningHost, PlanningMachinePage {
  final opened = <(String, String?)>[];

  @override
  bool openMachinePage({required String provider, String? section}) {
    opened.add((provider, section));
    return true;
  }
}

class _Shown {
  _Shown(this.source, this.plans);

  final MockPlanningSource source;
  final PlanningPlans plans;
  final opened = <PlanSummary>[];
  final kept = <String>[];
}

/// The Plans page at [width] over the page's five plans, or what [setUp] makes of them.
Future<_Shown> _show(
  WidgetTester tester, {
  required double width,
  void Function(MockPlanningSource source)? setUp,
  List<String> projects = const ['porelo', 'porelo-planner'],
  String? sortKept,
  PlanningHost? host,
  String provider = '',
}) async {
  tester.view
    ..physicalSize = Size(width, 2400)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final source = MockPlanningSource()..machinePlans = _plans(_now.toUtc());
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
          host: host,
          provider: provider,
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

/// Releases from the dialog the page opened, until a day from now, with what it proposes.
Future<void> _sure(WidgetTester tester) async {
  await tester.enterText(
    find.byKey(const Key('plan-release-until')),
    planEndWords(DateTime.now().add(const Duration(days: 1))),
  );
  await settle(tester);
  await _tap(tester, 'plan-release-sure');
}

void main() {
  // Harm: a place naming one plan opens another, or the Plans page is reached by no place at all.
  test('a place keeps the Plans view and the plan it opens', () {
    final plans = const PlansPlace().written;
    expect(placeOf(plans), const PlansPlace());
    final one = const PlansPlace(project: 'porelo', plan: 'ccng-8-9', view: PlansView.plan).written;
    expect(placeOf(one), const PlansPlace(project: 'porelo', plan: 'ccng-8-9', view: PlansView.plan));
  });

  // Harm: a plan of the planner's answer read with a figure it does not have, shown as 0.
  test('a plan whose tasks recorded no tokens has no share of its tokens, never 0', () {
    final plan = _read(_running());
    expect(plan.tokensUsed, isNull);
    expect(plan.tokensShare, isNull);
    expect(
      () => _read({..._running(), 'state': 'PAUSED'}),
      throwsFormatException,
      reason: 'a state the screen does not know refuses the answer',
    );
  });

  // Harm: the list is read with a member the contract does not give, or loses one it does.
  test('a plan is read as listPlans names it, its absent figures as unknown', () {
    final plan = _read(_running());
    expect(plan.built, isNull, reason: 'built absent while the planner holds no board');
    expect(plan.checks, isNull, reason: 'checks absent for a plan that is no draft');
    expect(plan.lanes, isEmpty);
    final ended = _read({
      ..._running(),
      'state': 'ENDED',
      'ended': '2026-12-17T09:00:00Z',
      'endedReason': {'code': 'ENDED_REVIEWED', 'text': 'Every issue of the plan stands in review or is closed.'},
    });
    expect(
      (ended.endedReason?.code, ended.endedReason?.text),
      ('ENDED_REVIEWED', 'Every issue of the plan stands in review or is closed.'),
    );
    final draft = _read({
      ..._running(),
      'state': 'DRAFT',
      'checks': [
        {'code': 'HELD_BY_PLAN', 'text': 'demo#2 is held by plan p.'},
      ],
    });
    expect([for (final check in draft.checks!) check.code], ['HELD_BY_PLAN']);
    for (final (story, words) in [
      ({'story': 'demo#1', 'issue': 'demo#2'}, 'both'),
      ({'title': 'Neither'}, 'neither'),
    ]) {
      expect(
        () => _read({
          ..._running(),
          'stories': [story],
        }),
        throwsFormatException,
        reason: 'a story item naming $words of story and issue',
      );
    }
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
          'porelo · 1 story · 8 issues · 2 checks open: BLD 3 has no estimate. BLD 5 has no estimate.',
        );
        expect(_text(tester, 'plans-line ccng-7'), 'porelo · 1 story · 7 issues, all built · ended today 01:02');
        expect(_text(tester, 'plans-share ccng-8-9'), '35 % of its time, 22 % of its tokens');
        expect(_text(tester, 'plans-share ccng-7'), 'every issue in review');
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
        expect(_rows(tester), [
          'ccng-7',
          'ccng-8-9',
          'plan-04-06',
          'builds-fast',
          'telemetry-1',
        ], reason: 'a draft by the end its bounds would give');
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

      // Harm: Open on an older plan hands on the project's newest, so the person never sees the plan opened.
      testWidgets('Open hands an ended plan on by its id', (tester) async {
        final shown = await _show(tester, width: width);
        await _tap(tester, 'plans-open ccng-7');
        expect([for (final plan in shown.opened) (plan.id, plan.isEnded)], [('ccng-7', true)]);
      });

      // Harm: issues of no story are counted as stories, so a plan says more stories than it holds.
      testWidgets('a plan\'s line counts its stories alone, never its issues of no story', (tester) async {
        await _show(
          tester,
          width: width,
          setUp: (source) {
            source.machinePlans!.firstWhere((each) => each['id'] == 'ccng-8-9')['stories'] = [
              {'story': 'porelo-project#8'},
              {'issue': 'porelo#77'},
              {'issue': 'porelo#78'},
            ];
          },
        );
        expect(_text(tester, 'plans-line ccng-8-9'), startsWith('porelo · 1 story · 17 issues'));
      });

      // Harm: a draft of no issue is said ready to release, which the planner refuses as DraftEmpty.
      testWidgets('a draft of no issue is not said ready to release', (tester) async {
        await _show(
          tester,
          width: width,
          setUp: (source) => source.machinePlans!.firstWhere((each) => each['id'] == 'telemetry-1')
            ..['stories'] = <Object>[]
            ..['issues'] = 0,
        );
        expect(_text(tester, 'plans-line telemetry-1'), 'porelo · 0 stories · 0 issues · no issue yet');
        expect(find.byKey(const Key('plans-release telemetry-1')), findsNothing, reason: 'nothing to release');
        expect(find.byKey(const Key('plans-open telemetry-1')), findsOneWidget, reason: 'it opens to take issues');
        _wraps(tester);
      });

      // Harm: the row menu offers a step the plan's state does not allow, or hides one it does.
      testWidgets('a row\'s menu offers only what its state allows', (tester) async {
        await _show(tester, width: width);
        for (final (plan, offered, absent) in [
          ('ccng-8-9', ['rename', 'end'], ['delete']),
          ('telemetry-1', ['delete'], ['rename', 'end']),
        ]) {
          await _tap(tester, 'plans-menu $plan');
          for (final step in offered) {
            expect(find.byKey(Key('plans-$step $plan')), findsOneWidget, reason: '$plan offers $step');
          }
          for (final step in absent) {
            expect(find.byKey(Key('plans-$step $plan')), findsNothing, reason: '$plan offers no $step');
          }
          await tester.tapAt(const Offset(1, 1));
          await settle(tester);
        }
        expect(find.byKey(const Key('plans-menu ccng-7')), findsNothing, reason: 'an ended plan allows no step');
      });

      // Harm: a running plan is ended unasked, or an end the person confirmed never reaches the planner.
      testWidgets('a running plan is ended once the person confirms it', (tester) async {
        final shown = await _show(tester, width: width);
        await _tap(tester, 'plans-menu ccng-8-9');
        await _tap(tester, 'plans-end ccng-8-9');
        expect(shown.source.ends, isEmpty, reason: 'asked first');
        await _tap(tester, 'plans-end-sure');
        expect(shown.source.ends, ['porelo/ccng-8-9@12']);
        expect(
          find.descendant(of: find.byKey(const Key('plans-chip ccng-8-9')), matching: find.text('Ended')),
          findsOneWidget,
        );
      });

      // Harm: a step the planner refused is lost without a word.
      testWidgets('a refused end is said', (tester) async {
        final shown = await _show(tester, width: width);
        shown.source.machinePlans!.firstWhere((each) => each['id'] == 'ccng-8-9')['revision'] = 13;
        await _tap(tester, 'plans-menu ccng-8-9');
        await _tap(tester, 'plans-end ccng-8-9');
        await _tap(tester, 'plans-end-sure');
        expect(shown.source.ends, isEmpty);
        expect(_text(tester, 'plans-said'), 'The plan changed since the revision seen.');
        _wraps(tester);
      });

      // Harm: open checks the list did not name stay hidden, and the release is asked over them.
      testWidgets('a release of a draft whose read names open checks opens them and asks nothing', (tester) async {
        final shown = await _show(tester, width: width);
        final draft = (await tester.runAsync(
          () => shown.source.createDraft('porelo', const [PlanDraftIssue(issue: 'NOPE1')]),
        ))!;
        shown.source.machinePlans!.firstWhere((each) => each['id'] == draft.id).remove('checks');
        await tester.runAsync(shown.plans.read);
        await settle(tester);
        await _tap(tester, 'plans-release ${draft.id}');
        expect(find.byKey(const Key('plan-release-dialog')), findsNothing);
        expect(shown.source.releases, isEmpty);
        final checks = find.byKey(Key('plans-checks ${draft.id}'));
        expect(checks, findsOneWidget, reason: 'the row is opened on its checks');
        expect(find.descendant(of: checks, matching: find.text('NOPE1 is not on the board.')), findsOneWidget);
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: a read of the plans drops the state, filter or sort the person chose.
      testWidgets('the switch, filter and sort chosen stay over a read', (tester) async {
        final shown = await _show(tester, width: width);
        await tester.enterText(find.byKey(const Key('plans-filter')), 'CCNG');
        await settle(tester);
        await _tap(tester, 'plans-sort');
        await _tap(tester, 'plans-sort name');
        expect(_rows(tester), ['ccng-7', 'ccng-8-9']);
        await _tap(tester, 'plans-state running');
        expect(_rows(tester), ['ccng-8-9']);
        final before = shown.source.plansReads;
        await tester.runAsync(shown.plans.read);
        await settle(tester);
        expect(shown.source.plansReads, before + 1, reason: 'the list is read again');
        expect(_rows(tester), ['ccng-8-9'], reason: 'the switch and the filter stay');
        await _tap(tester, 'plans-state all');
        expect(_rows(tester), ['ccng-7', 'ccng-8-9'], reason: 'the sort stays');
      });

      // Harm: the page of another machine shows the state or filter chosen on the first, over its plans.
      testWidgets('the page of another machine starts anew', (tester) async {
        final shown = await _show(tester, width: width);
        await _tap(tester, 'plans-state ended');
        await tester.enterText(find.byKey(const Key('plans-filter')), 'CCNG');
        await settle(tester);
        expect(_rows(tester), ['ccng-7']);
        final other = MockPlanningSource()..machinePlans = _plans(_now.toUtc());
        final plans = PlanningPlans(() => other, clock: () => _now);
        addTearDown(() async {
          plans.dispose();
          await tester.runAsync(other.end);
        });
        await tester.pumpWidget(
          MaterialApp(
            home: Scaffold(
              body: PlansPage(
                plans: plans,
                projects: const ['porelo', 'porelo-planner'],
                onOpen: shown.opened.add,
                now: () => _now,
              ),
            ),
          ),
        );
        await settle(tester);
        expect(_rows(tester), _byState, reason: 'every plan of the other machine, by state');
        expect(tester.widget<TextField>(find.byKey(const Key('plans-filter'))).controller!.text, isEmpty);
        expect(other.plansReads, 1, reason: 'the other machine\'s plans are read');
      });

      // Harm: a draft with a check open is offered for release, or its checks stay hidden.
      testWidgets('a draft with checks open offers no Release and shows its checks', (tester) async {
        final shown = await _show(tester, width: width);
        expect(find.byKey(const Key('plans-release builds-fast')), findsNothing, reason: 'no Release offered');
        expect(_text(tester, 'plans-line builds-fast'), contains('2 checks open'), reason: 'why it waits');
        await _tap(tester, 'plans-fold builds-fast');
        expect(shown.source.releases, isEmpty, reason: 'nothing is sent');
        final checks = find.byKey(const Key('plans-checks builds-fast'));
        expect(checks, findsOneWidget);
        for (final check in ['BLD 3 has no estimate.', 'BLD 5 has no estimate.']) {
          expect(
            find.descendant(of: checks, matching: find.text(check)),
            findsOneWidget,
            reason: 'each check names its issue',
          );
        }
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: a draft whose analysis the person has not accepted is offered for release from the list.
      testWidgets('a draft whose analysis is not accepted offers no Release and says it waits for its analysis', (
        tester,
      ) async {
        await _show(
          tester,
          width: width,
          setUp: (source) => source.machinePlans!.firstWhere((each) => each['id'] == 'telemetry-1')['checks'] = [
            {'code': 'ANALYSIS_NOT_ACCEPTED', 'text': "The plan's analysis is not accepted yet."},
          ],
        );
        expect(find.byKey(const Key('plans-release telemetry-1')), findsNothing, reason: 'no Release offered');
        expect(
          _text(tester, 'plans-line telemetry-1'),
          "porelo · 1 story · 6 issues · 1 check open: The plan's analysis is not accepted yet.",
        );
        await _tap(tester, 'plans-fold telemetry-1');
        expect(
          find.descendant(
            of: find.byKey(const Key('plans-checks telemetry-1')),
            matching: find.text("The plan's analysis is not accepted yet."),
          ),
          findsOneWidget,
        );
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: a release the planner refuses because the analysis is not accepted after all is lost without its reason.
      testWidgets('a release refused as its analysis is not accepted names that check in the fold', (tester) async {
        final shown = await _show(
          tester,
          width: width,
          setUp: (source) => source.draftAnalyses['porelo/telemetry-1'] = 'a1',
        );
        await _tap(tester, 'plans-release telemetry-1');
        await _sure(tester);
        expect(shown.source.releases, isEmpty, reason: 'refused');
        expect(
          find.descendant(
            of: find.byKey(const Key('plans-checks telemetry-1')),
            matching: find.text("The plan's analysis is not accepted yet."),
          ),
          findsOneWidget,
          reason: 'its check in the opened fold',
        );
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: the list promises a new try that only the draft's own page makes, and the person waits for it here.
      testWidgets('a release refused as no analysis could be made promises no new try in the list', (tester) async {
        final shown = await _show(
          tester,
          width: width,
          setUp: (source) => source.analysesNotMade['porelo/telemetry-1'] = "The project's board could not be read",
        );
        await _tap(tester, 'plans-release telemetry-1');
        await _sure(tester);
        expect(shown.source.releases, isEmpty, reason: 'refused');
        expect(
          find.descendant(
            of: find.byKey(const Key('plans-checks telemetry-1')),
            matching: find.text("The plan's analysis could not be made: The project's board could not be read."),
          ),
          findsOneWidget,
          reason: 'why, and no more',
        );
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: a draft whose checks are settled is not released, or the list still shows it as a draft.
      testWidgets('a settled draft is released and listed as running', (tester) async {
        final shown = await _show(tester, width: width);
        await _tap(tester, 'plans-release telemetry-1');
        await _sure(tester);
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

      // Harm: a built count the planner could not read is shown as none built.
      testWidgets('a plan whose built count is absent says no built count', (tester) async {
        await _show(tester, width: width, setUp: _without('ccng-8-9', ['built']));
        expect(_text(tester, 'plans-line ccng-8-9'), 'porelo · 2 stories · 17 issues · since 06:40 · ends 18:40');
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: tokens the planner does not know whole are shown as a share, or as none used.
      testWidgets('a plan whose tokens are absent says they are not known', (tester) async {
        await _show(tester, width: width, setUp: _without('ccng-8-9', ['tokensUsed']));
        expect(_text(tester, 'plans-share ccng-8-9'), '35 % of its time, its tokens not known');
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: a draft whose checks the planner could not read is said ready to release.
      testWidgets('a draft whose checks are absent says nothing of them', (tester) async {
        await _show(tester, width: width, setUp: _without('telemetry-1', ['checks']));
        expect(_text(tester, 'plans-line telemetry-1'), 'porelo · 1 story · 6 issues');
        expect(find.byKey(const Key('plans-release telemetry-1')), findsOneWidget, reason: 'the planner checks it');
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: a story or an issue of no story whose title the planner could not read is shown blank, or the issue of
      // no story is lost.
      testWidgets('a story without its title and an issue of no story are named by their ids', (tester) async {
        await _show(
          tester,
          width: width,
          setUp: (source) {
            final plan = source.machinePlans!.firstWhere((each) => each['id'] == 'ccng-8-9');
            plan['stories'] = [
              {'story': 'porelo-project#8'},
              {'issue': 'porelo#77', 'title': 'A fix of no story'},
              {'issue': 'porelo#78'},
            ];
          },
        );
        await _tap(tester, 'plans-fold ccng-8-9');
        for (final words in ['porelo-project#8', 'A fix of no story', 'porelo#78']) {
          expect(
            find.descendant(of: find.byKey(const Key('plans-row ccng-8-9')), matching: find.text(words)),
            findsOneWidget,
            reason: words,
          );
        }
        await tester.enterText(find.byKey(const Key('plans-filter')), '#78');
        await settle(tester);
        expect(_rows(tester), ['ccng-8-9'], reason: 'by the number of an issue of no story');
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: a release says nothing of a story or an issue of no story the planner did not order.
      testWidgets('a released draft names each issue no order took', (tester) async {
        final shown = await _show(tester, width: width);
        final draft = (await tester.runAsync(
          () => shown.source.createDraft('porelo', const [
            PlanDraftIssue(issue: 'B871', story: 'ST296'),
            PlanDraftIssue(issue: 'B900'),
          ]),
        ))!;
        await tester.runAsync(shown.plans.read);
        await settle(tester);
        await _tap(tester, 'plans-release ${draft.id}');
        await _sure(tester);
        expect(shown.source.releases, ['porelo/${draft.id}@1']);
        expect(_text(tester, 'plans-said'), contains('B900 was not ordered (IssueOfNoStory): '));
        _wraps(tester);
        expect(tester.takeException(), isNull);
      });

      // Harm: a draft is deleted unasked, or a deletion the person confirmed never reaches the planner.
      testWidgets('a draft is deleted once the person confirms it', (tester) async {
        final shown = await _show(tester, width: width);
        final draft = (await tester.runAsync(() => shown.source.createDraft('porelo', const [])))!;
        await tester.runAsync(shown.plans.read);
        await settle(tester);
        await _tap(tester, 'plans-menu ${draft.id}');
        await _tap(tester, 'plans-delete ${draft.id}');
        expect(shown.source.deletedDrafts, isEmpty, reason: 'asked first');
        await _tap(tester, 'plans-delete-sure');
        expect(shown.source.deletedDrafts, ['porelo/${draft.id}@1']);
        expect(_rows(tester), isNot(contains(draft.id)));
      });

      // Harm: a machine without the homeserver lists plans it cannot keep, or leaves the person without the way to
      // install it, or opens another machine's entry.
      testWidgets('a missing homeserver is said with the way to that machine\'s installation', (tester) async {
        final window = _Window();
        final shown = await _show(
          tester,
          width: width,
          host: window,
          provider: 'workstation',
          setUp: (source) => source.plansRefused = const PlanningRefusal('PlansNeedHomeserver'),
        );
        expect(find.text(PlansNeedHomeserver.sentence), findsOneWidget);
        expect(
          find.textContaining(RegExp('minimal|full|sudo|porelo-host-collection', caseSensitive: false)),
          findsNothing,
        );
        expect(_rows(tester), isEmpty);
        expect(find.byKey(const Key('plans-none')), findsNothing);
        await _tap(tester, 'plans-need-homeserver open');
        expect(window.opened, [('workstation', 'installation')]);

        shown.source.plansRefused = null;
        await _tap(tester, 'plan-read-again');
        expect(_rows(tester), _byState, reason: 'the plans kept from before are listed without a restart');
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

  // Harm: a plan ended, released or deleted in another window stays shown as it was until the page is opened again,
  // or the count beside Plans keeps the old number once the page is left.
  testWidgets('a plan changed elsewhere is read while the page is shown and after it is left', (tester) async {
    final shown = await _show(tester, width: 1200);
    expect(shown.source.plansFollowers, hasLength(1), reason: 'the plans read follow the plans\' changes');
    expect(shown.source.plansReads, 1, reason: 'read once as the page opens');
    shown.source.machinePlans!.removeWhere((plan) => plan['id'] == 'ccng-7');
    shown.source.tellPlans();
    await settle(tester);
    expect(shown.source.plansReads, 2);
    expect(_rows(tester), _byState.where((id) => id != 'ccng-7'), reason: 'the plan deleted elsewhere is gone');

    await tester.pumpWidget(const SizedBox());
    shown.source.machinePlans!.removeWhere((plan) => plan['id'] == 'ccng-8-9');
    shown.source.tellPlans();
    await settle(tester);
    expect(shown.source.plansReads, 3, reason: 'the count beside Plans follows by the same read');
    expect(shown.plans.count, _byState.length - 2);
    expect(shown.source.plansFollowers, hasLength(1), reason: 'one stream, kept after the page is left');
  });
}

/// The page's plans: five plans of two projects, two running, two drafts and one ended, their times counted from
/// [now], each as listPlans's PlanSummary names it.
List<Map<String, dynamic>> _plans(DateTime now) {
  String at(Duration from) => now.add(from).toIso8601String();
  return [
    {
      'id': 'ccng-8-9',
      'name': 'CCNG 8 and 9',
      'state': 'RUNNING',
      'project': 'porelo',
      'revision': 12,
      'stories': [
        {'story': 'porelo-project#8', 'title': '[CCNG 8] Split app-base and app-model'},
        {'story': 'porelo-project#9', 'title': '[CCNG 9] Split wire and core'},
      ],
      'issues': 17,
      'built': 6,
      'started': at(const Duration(hours: -4, minutes: -12)),
      'bounds': {'end': at(const Duration(hours: 7, minutes: 48)), 'tokens': 600000000},
      'timeUsed': 0.35,
      'tokensUsed': 132000000,
      'needsYou': 1,
      'lanes': [
        {'lane': 'Agent Core', 'subAgentsMost': 3},
      ],
    },
    {
      'id': 'plan-04-06',
      'name': 'Plan 04 to 06',
      'state': 'RUNNING',
      'project': 'porelo-planner',
      'revision': 4,
      'stories': [
        {'story': 'porelo-project#4', 'title': '[Plan 04] Plans side by side'},
        {'story': 'porelo-project#6', 'title': '[Plan 06] The Plans page'},
      ],
      'issues': 9,
      'built': 1,
      'started': at(const Duration(minutes: -48)),
      'bounds': {'end': at(const Duration(hours: 19, minutes: 12)), 'tokens': 400000000},
      'timeUsed': 0.04,
      'tokensUsed': 12000000,
      'needsYou': 0,
      'lanes': [
        {'lane': 'Agent Planner', 'subAgentsMost': 2},
      ],
    },
    {
      'id': 'telemetry-1',
      'name': 'Telemetry first pass',
      'state': 'DRAFT',
      'project': 'porelo',
      'revision': 3,
      'stories': [
        {'story': 'porelo-project#31', 'title': '[TEL 1] Telemetry first pass'},
      ],
      'issues': 6,
      'built': 0,
      'bounds': {'end': at(const Duration(hours: 20)), 'tokens': 600000000},
      'needsYou': 0,
      'lanes': [
        {'lane': 'Agent Core', 'subAgentsMost': 1},
      ],
      'checks': <Object>[],
    },
    {
      'id': 'builds-fast',
      'name': 'Builds stable and fast',
      'state': 'DRAFT',
      'project': 'porelo',
      'revision': 2,
      'stories': [
        {'story': 'porelo-project#40', 'title': '[BLD 1] Builds stable and fast'},
      ],
      'issues': 8,
      'built': 0,
      'bounds': {'end': at(const Duration(hours: 20)), 'tokens': 600000000},
      'needsYou': 0,
      'lanes': <Object>[],
      'checks': [
        {'code': 'NO_ESTIMATE', 'text': 'BLD 3 has no estimate.'},
        {'code': 'NO_ESTIMATE', 'text': 'BLD 5 has no estimate.'},
      ],
    },
    {
      'id': 'ccng-7',
      'name': 'CCNG 7',
      'state': 'ENDED',
      'project': 'porelo',
      'revision': 30,
      'stories': [
        {'story': 'porelo-project#7', 'title': '[CCNG 7] Split the wire module'},
      ],
      'issues': 7,
      'built': 7,
      'started': at(const Duration(hours: -20)),
      'ended': at(const Duration(hours: -9, minutes: -50)),
      'bounds': {'end': at(const Duration(hours: -8)), 'tokens': 300000000},
      'timeUsed': 1,
      'tokensUsed': 210000000,
      'needsYou': 0,
      'lanes': <Object>[],
      'endedReason': {'code': 'ENDED_REVIEWED', 'text': 'every issue in review'},
    },
  ];
}

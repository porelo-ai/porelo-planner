import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanInputs, PlanStoryBound;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/plans_block.dart';
import 'package:porelo_planning/src/board/ui/machine_frame.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_variants.dart';

import 'support/fake_planning.dart';
import 'support/plan_support.dart';
import 'support/story_work_support.dart';
import 'support/variants_support.dart';
import 'support/whole_answers.dart';

const _atVariants = PlansPlace(project: 'demo', source: 'local', view: PlansView.variants, plan: 'small');

/// A planner of the projects `demo`, whose plan is `small`, with `older` running beside it, and `other`.
MockPlanningSource _source() => MockPlanningSource()
  ..boards['demo'] = smallBoard()
  ..boards['other'] = smallBoard()
  ..plans['demo'] = smallPlanJson()
  ..plans['other'] = {...smallPlanJson(), 'id': 'others', 'name': 'Another project'}
  ..releasedPlans['demo'] = [
    {...smallPlanJson(), 'id': 'older', 'name': 'The older round'},
  ];

/// The Plans pages of [source] at [at], with [selected] the project the window's boards show.
Future<TestHost> _pages(
  WidgetTester tester,
  MockPlanningSource source, {
  required PlansPlace at,
  String selected = 'demo',
}) async {
  tester.view
    ..physicalSize = const Size(1280, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final client = FakePlanningClient([
    PlanningProvider(
      name: 'local',
      connected: true,
      projects: const ['demo', 'other'],
      tracker: source,
      planner: source,
    ),
  ]);
  final plans = MachinePlans(client);
  plans.boards.select(selected);
  final host = TestHost()..go(at);
  addTearDown(() async {
    plans.dispose();
    client.dispose();
    host.dispose();
    await tester.runAsync(source.end);
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: ListenableBuilder(
          listenable: host,
          builder: (_, _) => PlansPages(
            plans: plans,
            host: host,
            place: host.place as PlansPlace,
            placesOf: (board) => RunPlaces(board, hooks: null, host: host, machine: 'laptop', work: null),
          ),
        ),
      ),
    ),
  );
  await _answered(tester);
  return host;
}

/// Lets the stand-in's answers arrive and the page draw them.
Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
  await settle(tester);
}

void main() {
  // Harm: a window started again forgets which plan's variants were open, or shows those of the newest plan.
  test("a plan's variants are a place of the Plans pages that keeps its plan and the way back to its analysis", () {
    const analyzed = PlansPlace(
      project: 'demo',
      source: 'local',
      view: PlansView.variants,
      plan: 'small',
      analysis: 'a1',
    );
    expect(PlansPlace.of(_atVariants.written), _atVariants);
    expect(PlansPlace.of(analyzed.written), analyzed);
    expect(
      analyzed.asPlan,
      const PlansPlace(project: 'demo', source: 'local', view: PlansView.plan, plan: 'small', analysis: 'a1'),
    );
    expect(
      PlansPlace.of('project=demo&view=variants').view,
      PlansView.plans,
      reason: 'variants of no plan are no page of their own',
    );
  });

  // Harm: the window's way up from the variants loses the plan they belong to.
  testWidgets("the window names the page Variants and leads from it up to its plan", (tester) async {
    final source = _source();
    final host = FakeBlockHost();
    final block = PlansBlock(host, client: FakePlanningClient([provider('local', source)]));
    addTearDown(() async {
      block.dispose();
      await tester.runAsync(source.end);
    });
    final place = BlockPlace(place: _atVariants.written);
    expect(block.title(place), 'Variants');
    expect(PlansPlace.of(block.above(place)!.place), _atVariants.asPlan);
  });

  // Harm: the person opens the variants of one plan and sees those of the project's newest one.
  testWidgets("a running plan's Variants opens the variants of the plan shown, and Back returns to it", (tester) async {
    const older = PlansPlace(project: 'demo', source: 'local', view: PlansView.plan, plan: 'older', analysis: 'a1');
    final host = await _pages(tester, _source(), at: older);

    await tester.tap(find.byKey(const Key('plan-variants')));
    await _answered(tester);

    expect(
      host.place,
      const PlansPlace(project: 'demo', source: 'local', view: PlansView.variants, plan: 'older', analysis: 'a1'),
    );
    expect(find.text('Variants of The older round'), findsOneWidget);

    await tester.tap(find.byKey(const Key('plan-variants-back')));
    await _answered(tester);

    expect(host.place, older);
    expect(find.byType(PlanVariantsPage), findsNothing);
    await tester.pumpWidget(const SizedBox());
  });

  // Harm: a place that names no plan opens variants that belong to whichever plan is newest when they are drawn.
  testWidgets("the project's plan shown without its id is named by its id in the variants' place", (tester) async {
    final host = await _pages(
      tester,
      _source(),
      at: const PlansPlace(project: 'demo', source: 'local', view: PlansView.plan),
    );
    await tester.tap(find.byKey(const Key('plan-variants')));
    await _answered(tester);
    expect(host.place, _atVariants);
    await tester.pumpWidget(const SizedBox());
  });

  // Harm: an ended plan, whose variants are gone, offers a way to keep some.
  testWidgets('an ended plan offers no Variants, and its variants page says they went with it', (tester) async {
    final source = _source()..plans['demo']!['state'] = 'ENDED';
    await _pages(tester, source, at: _atVariants.asPlan);
    expect(find.byKey(const Key('plan-ended')), findsOneWidget, reason: 'the plan is drawn');
    expect(find.byKey(const Key('plan-variants')), findsNothing);
    await tester.pumpWidget(const SizedBox());

    await _pages(tester, source, at: _atVariants);
    expect(find.byKey(const Key('plan-variants-ended')), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  // Harm: after a restart the page asks another project's planner for the plan, and says it is gone.
  testWidgets("a restored variants page reads its own project's plan while another project is selected", (
    tester,
  ) async {
    await _pages(tester, _source(), at: _atVariants, selected: 'other');
    expect(find.text('Variants of The small round'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  // Harm: another project chosen on the variants page keeps the page, with a plan that project does not hold.
  testWidgets('another project chosen on the variants page leads to the plans', (tester) async {
    final host = await _pages(tester, _source(), at: _atVariants);
    tester.widget<MachineFrame>(find.byType(MachineFrame)).select('other');
    await _answered(tester);
    expect(host.place, const PlansPlace(project: 'other', source: 'local'));
    await tester.pumpWidget(const SizedBox());
  });

  // Harm: a variant kept before an issue, a story or a lane left the plan can no longer be computed.
  test("inputs are fitted to the plan: what it no longer has is left out, the rest stands", () {
    final plan = planRead(smallPlanJson());
    final fitted = plan.fitting(
      const PlanInputs(
        issueOrder: ['A1', 'GONE', 'B900'],
        subAgents: {'Core': 2, 'Gone': 1},
        wip: 3,
        end: '2026-01-02T06:00:00Z',
        storyBounds: {'ST9': PlanStoryBound(issues: 1, minutes: 60), 'ST0': PlanStoryBound(issues: 1, minutes: 60)},
      ),
    );
    expect(fitted.issueOrder, ['A1', 'B900']);
    expect(fitted.subAgents, {'Core': 2});
    expect(fitted.storyBounds!.keys, ['ST9']);
    expect((fitted.wip, fitted.end), (3, '2026-01-02T06:00:00Z'));
    final none = plan.fitting(const PlanInputs(wip: 1));
    expect((none.issueOrder, none.subAgents, none.storyBounds), (null, null, null), reason: 'what is left out stands');
  });

  group('the variants of one plan', () {
    const mock = PlansPlace(project: 'demo', source: 'local', view: PlansView.variants, plan: 'mock-plan');
    const forge = 'The forge first';

    Future<MockPlanningSource> plans(WidgetTester tester) async => (await tester.runAsync(comparedPlans))!;

    Future<void> press(WidgetTester tester, String key) async {
      final found = find.byKey(Key(key));
      await tester.ensureVisible(found);
      await settle(tester);
      await tester.tap(found);
      await _answered(tester);
    }

    /// The words of the cell [key].
    List<String?> words(WidgetTester tester, String key) => tester
        .widgetList<Text>(find.descendant(of: find.byKey(Key(key)), matching: find.byType(Text)))
        .map((text) => text.data)
        .toList();

    // Harm: the person compares what a variant gave with itself, and never learns that it gives another end now.
    testWidgets('one kept and opened after the plan changed shows its kept end beside the one computed now', (
      tester,
    ) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      await tester.enterText(find.byKey(const Key('plan-variants-name')), '  Mine  ');
      await tester.pump();
      await press(tester, 'plan-variants-keep');
      expect(source.planVariants['demo/mock-plan']!.map((each) => each['name']), contains('Mine'));
      final kept = words(tester, 'plan-variants-kept Mine ST291');

      await tester.runAsync(() => coreTakes(source, const Duration(minutes: 30)));
      source.push('demo', {...source.board('demo'), 'revision': 'moved'});
      await _answered(tester);
      await press(tester, 'plan-variants-open Mine');

      expect(source.planPreviews, isNotEmpty);
      expect(words(tester, 'plan-variants-kept Mine ST291'), kept, reason: 'what it gave stays');
      final computed = words(tester, 'plan-variants-computed Mine ST291');
      expect(computed, hasLength(2));
      expect(computed.first, isNot(kept.first));
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: a variant of another plan is compared with this one, or taken over into it.
    testWidgets('are listed on the page of their own plan alone', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      expect(find.byKey(const Key('plan-variants-open $forge')), findsOneWidget);
      expect(find.byKey(const Key('plan-variants-open Only of the second plan')), findsNothing);
      await tester.pumpWidget(const SizedBox());

      await _pages(
        tester,
        source,
        at: const PlansPlace(project: 'demo', source: 'local', view: PlansView.variants, plan: 'second-plan'),
      );
      expect(find.byKey(const Key('plan-variants-open Only of the second plan')), findsOneWidget);
      expect(find.byKey(const Key('plan-variants-open $forge')), findsNothing);
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: a variant the person kept is lost to a second one of the same name, typed with a blank.
    testWidgets('a taken name replaces its variant only once the person says so', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      Object? revision() =>
          source.planVariants['demo/mock-plan']!.singleWhere((each) => each['name'] == forge)['revision'];
      await tester.runAsync(() => coreTakes(source, const Duration(minutes: 30)));
      source.push('demo', {...source.board('demo'), 'revision': 'moved'});
      await _answered(tester);
      final before = revision();
      await tester.enterText(find.byKey(const Key('plan-variants-name')), '$forge ');
      await tester.pump();
      await press(tester, 'plan-variants-keep');
      expect(revision(), before);

      await press(tester, 'plan-variants-replace-sure');
      expect(revision(), isNot(before));
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: the running plan is changed by a single press, or never, and the variant is gone after it.
    testWidgets('one is taken over once the person says so, and stays', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      final revision = source.plans['demo']!['revision'] as int;
      const name = 'Core with two sub-agents';
      // Its own end is over by now, which the planner refuses only where it is not the plan's.
      await press(tester, 'plan-variants-take $name');
      expect(source.plans['demo']!['revision'], revision);

      await press(tester, 'plan-variants-take-sure');
      expect(source.plans['demo']!['revision'], revision + 1);
      expect(source.planVariants['demo/mock-plan'], hasLength(3));
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: the person takes a variant over to be rid of a limit, which the planner then leaves standing.
    testWidgets('the question names a limit of tasks only where the variant has one', (tester) async {
      final source = await plans(tester);
      final inputs =
          source.planVariants['demo/mock-plan']!.singleWhere((each) => each['name'] == forge)['inputs']
              as Map<String, dynamic>;
      Future<String> asked() async {
        await _pages(tester, source, at: mock);
        await press(tester, 'plan-variants-take $forge');
        final words = tester.widget<Text>(find.textContaining('The plan runs on')).data!;
        await tester.pumpWidget(const SizedBox());
        return words;
      }

      inputs.remove('wip');
      final without = await asked();
      expect(without, contains('The variant has no limit of tasks at work at once: one the plan has now stays.'));
      expect(without, isNot(contains('the most tasks at work at once')));
      inputs['wip'] = 2;
      final limited = await asked();
      expect(limited, contains('the most tasks at work at once'));
      expect(limited, isNot(contains('no limit of tasks')));
    });

    // Harm: a plan changed meanwhile takes inputs the person weighed against another state, says nothing, or refuses
    // the person for good since the page goes on naming the revision before.
    testWidgets('one taken over on a plan changed meanwhile is refused in words, then taken as the plan is now', (
      tester,
    ) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      await press(tester, 'plan-variants-take $forge');
      await tester.runAsync(() => coreTakes(source, const Duration(minutes: 30)));
      final revision = source.plans['demo']!['revision'];
      await press(tester, 'plan-variants-take-sure');
      expect(source.plans['demo']!['revision'], revision);
      expect(
        tester.widget<Text>(find.byKey(const Key('plan-variants-said'))).data,
        'Not taken over: the plan changed in the meantime. Look at it again, then take the variant over.',
      );

      await press(tester, 'plan-variants-take $forge');
      await press(tester, 'plan-variants-take-sure');
      expect(source.plans['demo']!['revision'], (revision as int) + 1);
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: ends the person never saw are kept under the name, or the person cannot keep those of the changed plan.
    testWidgets('one kept on a plan changed meanwhile is refused in words, then kept as the plan is now', (
      tester,
    ) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      Object? kept() => source.planVariants['demo/mock-plan']!.singleWhere((each) => each['name'] == forge)['revision'];
      final before = kept();
      await tester.enterText(find.byKey(const Key('plan-variants-name')), forge);
      await tester.pump();
      await press(tester, 'plan-variants-keep');
      await tester.runAsync(() => coreTakes(source, const Duration(minutes: 30)));
      await press(tester, 'plan-variants-replace-sure');
      expect(kept(), before);
      expect(
        tester.widget<Text>(find.byKey(const Key('plan-variants-said'))).data,
        startsWith('Not kept: the plan changed in the meantime.'),
      );

      await press(tester, 'plan-variants-keep');
      await press(tester, 'plan-variants-replace-sure');
      expect(kept(), source.plans['demo']!['revision']);
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: the person presses a variant far down a narrow page and never sees that the planner refused it.
    testWidgets('what became of a change is brought into view', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      tester.view.physicalSize = const Size(420, 700);
      await settle(tester);
      await press(tester, 'plan-variants-take $forge');
      await tester.runAsync(() => coreTakes(source, const Duration(minutes: 30)));
      await press(tester, 'plan-variants-take-sure');
      final said = tester.getRect(find.byKey(const Key('plan-variants-said')));
      expect(said.top, greaterThanOrEqualTo(0));
      expect(said.top, lessThan(700));
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: a variant goes by a single press, or a removed one stays on the page.
    testWidgets('one is removed once the person says so', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      await press(tester, 'plan-variants-remove $forge');
      expect(source.planVariants['demo/mock-plan'], hasLength(3));
      await press(tester, 'plan-variants-remove-sure');
      expect(source.planVariants['demo/mock-plan'], hasLength(2));
      expect(find.byKey(const Key('plan-variants-open $forge')), findsNothing);
      await tester.pumpWidget(const SizedBox());
    });

    /// Keeps [name] by the field and its button.
    Future<void> keep(WidgetTester tester, String name) async {
      await tester.enterText(find.byKey(const Key('plan-variants-name')), name);
      await tester.pump();
      await press(tester, 'plan-variants-keep');
    }

    String? said(WidgetTester tester) => tester.widget<Text>(find.byKey(const Key('plan-variants-said'))).data;

    // Harm: the person takes a variant for kept that the planner refused, and finds it missing when it is wanted.
    testWidgets('one too many or too large is refused in words, and the name stays to be sent again', (tester) async {
      final source = await plans(tester);
      await tester.runAsync(() async {
        for (var more = 1; more <= 7; more++) {
          await source.keepVariant('demo', 'mock-plan', 'More $more', 3);
        }
      });
      await _pages(tester, source, at: mock);
      await keep(tester, 'One too many');
      expect(said(tester), 'Not kept: A plan keeps at most 10 variants.');
      expect(source.planVariants['demo/mock-plan'], hasLength(10));
      expect(find.text('One too many'), findsOneWidget);

      source.keepRefused = const PlanningRefusal('VariantTooLarge', {'most': 65536}, 'The variant is over 64 KiB.');
      await keep(tester, 'Too large');
      expect(said(tester), 'Not kept: The variant is over 64 KiB.');
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: the last variants cannot be reached, or stand beside no story's name once they are.
    testWidgets('ten of them are reached sideways while the stories stay in view', (tester) async {
      final source = await plans(tester);
      await tester.runAsync(() async {
        for (var more = 1; more <= 7; more++) {
          await source.keepVariant('demo', 'mock-plan', 'Z $more', 3);
        }
      });
      await _pages(tester, source, at: mock);
      final last = find.byKey(const Key('plan-variants-open Z 7'));
      final story = find.byKey(const Key('plan-variants-story ST72'));
      final stands = tester.getTopLeft(story);
      expect(tester.getTopLeft(last).dx, greaterThan(1280));
      await tester.drag(find.byKey(const Key('plan-variants-kept $forge ST72')), const Offset(-3000, 0));
      await settle(tester);
      expect(tester.getTopRight(last).dx, lessThanOrEqualTo(1280));
      expect(tester.getTopLeft(story), stands);
      expect(
        tester.getCenter(find.byKey(const Key('plan-variants-kept Z 7 ST72'))).dy,
        moreOrLessEquals(tester.getCenter(story).dy, epsilon: 1),
        reason: 'each end stands in the row of its own story',
      );
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: the person reads the kept ends as those of now, or loses them, where the planner computes none.
    testWidgets('one the planner does not compute now says why and keeps its kept ends', (tester) async {
      final source = await plans(tester);
      source.previewRefused = const PlanningRefusal('InvalidInput', {}, 'The plan has no such lane.');
      await _pages(tester, source, at: mock);
      final kept = words(tester, 'plan-variants-kept $forge ST291');
      await press(tester, 'plan-variants-open $forge');
      expect(
        tester.widget<Text>(find.byKey(const Key('plan-variants-now-failed'))).data,
        endsWith('The plan has no such lane.'),
      );
      expect(words(tester, 'plan-variants-computed $forge ST291'), ['–']);
      expect(words(tester, 'plan-variants-kept $forge ST291'), kept);
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: the plan's own end, which the planner answers for a story without an estimate, is read as a forecast.
    testWidgets('a story without an estimate shows no end in any column', (tester) async {
      final source = await plans(tester);
      final plan = source.plans['demo']!;
      for (final placed in (plan['placements'] as List).cast<Map<String, dynamic>>()) {
        if ((placed['group'] as String).startsWith('ST295')) placed['unestimated'] = true;
      }
      final stories = (plan['stories'] as List).cast<Map<String, dynamic>>();
      stories.singleWhere((each) => each['story'] == 'ST295')['endByEstimates'] = (plan['bounds'] as Map)['end'];
      await tester.runAsync(() => source.keepVariant('demo', 'mock-plan', 'Unknown', 3));
      await _pages(tester, source, at: mock);
      expect(words(tester, 'plan-variants-kept Unknown ST295').first, 'no estimate');
      expect(words(tester, 'plan-variants-kept Unknown ST291').first, isNot('no estimate'));
      await tester.pumpWidget(const SizedBox());
    });

    /// The board of the project moves to [revision], after which the page reads the plan anew.
    Future<void> moved(WidgetTester tester, MockPlanningSource source, String revision) async {
      source.push('demo', {...source.board('demo'), 'revision': revision});
      await _answered(tester);
    }

    // Harm: a variant another window kept while this one was reading is replaced without a word.
    testWidgets('a name taken while the page reads twice at once is asked about too', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      final first = source.planGate = Completer<void>();
      await tester.enterText(find.byKey(const Key('plan-variants-name')), 'Mine');
      await tester.pump();
      await press(tester, 'plan-variants-keep');
      await tester.runAsync(() => source.keepVariant('demo', 'mock-plan', 'Mine', 3));
      final kept = source.planVariants['demo/mock-plan']!.singleWhere((each) => each['name'] == 'Mine');
      final second = source.planGate = Completer<void>();
      await moved(tester, source, 'moved');
      source.planGate = null;

      first.complete();
      await _answered(tester);
      expect(source.planVariants['demo/mock-plan'], contains(same(kept)));

      second.complete();
      await _answered(tester);
      expect(find.byKey(const Key('plan-variants-replace-sure')), findsOneWidget);
      expect(source.planVariants['demo/mock-plan'], contains(same(kept)));
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: inputs and ends the person never saw are kept as those they looked at.
    testWidgets('a new one is kept of the plan as it was drawn, or refused', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      await tester.runAsync(() => coreTakes(source, const Duration(minutes: 30)));
      await tester.enterText(find.byKey(const Key('plan-variants-name')), 'Mine');
      await tester.pump();
      await press(tester, 'plan-variants-keep');
      expect(said(tester), startsWith('Not kept: the plan changed in the meantime.'));
      expect(source.planVariants['demo/mock-plan'], hasLength(3));

      await press(tester, 'plan-variants-keep');
      expect(source.planVariants['demo/mock-plan'], hasLength(4));
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: what a variant gives on the plan before stands as what it gives now, as its answer came last.
    testWidgets('one opened while the plan is read shows what it gives on the plan read', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      await tester.runAsync(() => coreTakes(source, const Duration(minutes: 30)));
      final reading = source.planGate = Completer<void>();
      await moved(tester, source, 'moved');
      final weighed = source.previewGate = Completer<void>();
      await press(tester, 'plan-variants-open $forge');
      source
        ..planGate = null
        ..previewGate = null;
      reading.complete();
      await _answered(tester);
      final computed = words(tester, 'plan-variants-computed $forge ST291');
      expect(computed, hasLength(2));

      weighed.complete();
      await _answered(tester);
      expect(words(tester, 'plan-variants-computed $forge ST291'), computed);
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: the ends computed on the plan before stand beside the new plan's as those of now.
    testWidgets('what one gave on the plan before goes once the plan is read anew', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      await press(tester, 'plan-variants-open $forge');
      expect(words(tester, 'plan-variants-computed $forge ST291'), hasLength(2));
      final weighed = source.previewGate = Completer<void>();
      await tester.runAsync(() => coreTakes(source, const Duration(minutes: 30)));
      await moved(tester, source, 'moved');
      expect(words(tester, 'plan-variants-computed $forge ST291'), ['…']);
      weighed.complete();
      await _answered(tester);
      expect(words(tester, 'plan-variants-computed $forge ST291'), hasLength(2));
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: a variant opened on a plan that just changed never shows its ends, whatever the person presses.
    testWidgets('one opened on a plan changed meanwhile is computed on the plan as it is now', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      await tester.runAsync(() => coreTakes(source, const Duration(minutes: 30)));
      await press(tester, 'plan-variants-open $forge');
      expect(find.byKey(const Key('plan-variants-now-failed')), findsNothing);
      expect(words(tester, 'plan-variants-computed $forge ST291'), hasLength(2));
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: a plan that changes all the time keeps the page asking the planner without end.
    testWidgets('a plan changed again while it is computed anew is said, not asked for a third time', (tester) async {
      final source = await plans(tester);
      await _pages(tester, source, at: mock);
      source.previewRefused = const PlanningRefusal('PlanChanged', {}, 'The plan changed since the revision seen.');
      await press(tester, 'plan-variants-open $forge');
      await _answered(tester);
      expect(source.planPreviews, hasLength(2));
      expect(find.byKey(const Key('plan-variants-now-failed')), findsOneWidget);
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: the bound a variant answered for a story without an estimate is read as a forecast once the story has one
    // or has left the plan.
    testWidgets('a kept end is judged by the estimates it was kept with', (tester) async {
      final source = await plans(tester);
      final plan = source.plans['demo']!;
      final placements = (plan['placements'] as List).cast<Map<String, dynamic>>();
      final stories = (plan['stories'] as List).cast<Map<String, dynamic>>();
      final story = stories.singleWhere((each) => each['story'] == 'ST295');
      final other = stories.singleWhere((each) => each['story'] == 'ST291');
      final (end, otherEnd) = (story['endByEstimates'], other['endByEstimates']);
      final own = placements.where((placed) => (placed['group'] as String).startsWith('ST295:')).toList();
      for (final placed in own) {
        placed['unestimated'] = true;
      }
      // One story has no estimate, the other's estimates end just when the plan does.
      story['endByEstimates'] = other['endByEstimates'] = (plan['bounds'] as Map)['end'];
      await tester.runAsync(() => source.keepVariant('demo', 'mock-plan', 'Unknown', 3));
      for (final placed in own) {
        placed.remove('unestimated');
      }
      story['endByEstimates'] = end;
      other['endByEstimates'] = otherEnd;
      await _pages(tester, source, at: mock);
      expect(words(tester, 'plan-variants-kept Unknown ST295').first, 'no estimate');
      expect(words(tester, 'plan-variants-kept Unknown ST291').first, isNot('no estimate'));

      stories.remove(story);
      placements.removeWhere(own.contains);
      await moved(tester, source, 'moved');
      expect(words(tester, 'plan-variants-kept Unknown ST295').first, 'no estimate');
      await tester.pumpWidget(const SizedBox());
    });

    // Harm: the ends shown as a variant's are those of other inputs, and the person takes over what they never saw.
    testWidgets("the inputs weighed for one opened are exactly its own", (tester) async {
      final source = await plans(tester);
      final inputs =
          source.planVariants['demo/mock-plan']!.singleWhere((each) => each['name'] == forge)['inputs']
              as Map<String, dynamic>;
      inputs
        ..['issueOrder'] = (inputs['issueOrder'] as List).reversed.toList()
        ..['subAgents'] = {'Core': 1, 'Gorge': 0}
        ..['wip'] = 2
        ..['end'] = '2026-01-03T06:00:00Z'
        ..['usage'] = {'tokens': 5000}
        ..['storyBounds'] = {
          'ST291': {'issues': 1, 'minutes': 45},
        };
      await _pages(tester, source, at: mock);
      await press(tester, 'plan-variants-open $forge');
      expect(source.planPreviews.single.toJson(), PlanInputs.fromJson(inputs).toJson());
      await tester.pumpWidget(const SizedBox());
    });
  });
}

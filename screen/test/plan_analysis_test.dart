import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        Analysis,
        AnalysisAgentLive,
        AnalysisPoint,
        AnalysisPointKind,
        AnalysisPointStanding,
        AnalysisRelease,
        AnalysisState,
        AnalysisTask,
        PlanDraft,
        PlanDraftCheck,
        ReleaseRepository,
        TaskRefusal;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/plans/analysis_source.dart';
import 'package:porelo_planning/src/plans/open_analyses.dart';
import 'package:porelo_planning/src/plans/analysis_view.dart';
import 'package:porelo_planning/src/plans/draft_analysis.dart';
import 'package:porelo_planning/src/plans/machine_plans.dart';
import 'package:porelo_planning/src/plans/plans_pages.dart';
import 'package:porelo_planning/src/plans/plans_place.dart';
import 'package:porelo_planning/src/plans/run_places.dart';

import 'support/analysis_support.dart';
import 'support/fake_planning.dart';
import 'support/hidden_focus.dart';
import 'support/story_work_support.dart';

/// The planner's analyses of a plan's draft: `a1` of the board's story, read as the test sets it.
class _Analyses implements AnalysisSource {
  _Analyses(Analysis read) : live = ValueNotifier(read);

  final ValueNotifier<Analysis?> live;

  @override
  Future<Analysis> readAnalysis(String project, String analysis) async => live.value!;

  @override
  ValueListenable<Analysis?> watchAnalysis(String project, String analysis) => live;

  @override
  final open = OpenAnalyses();

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

/// A planner that keeps the draft `d1` and analyzes stories.
class _Planner extends MockPlanningSource implements AnalysesOffered {
  _Planner(this.analyses);

  @override
  final AnalysisSource analyses;

  /// Whether the draft's answer carries the open check that waits for its analysis.
  bool analysisOpen = true;

  @override
  Future<PlanDraft> readDraft(String project, String plan) async {
    final read = await super.readDraft(project, plan);
    return PlanDraft(
      id: read.id,
      name: read.name,
      revision: read.revision,
      made: read.made,
      draftAnalysis: read.draftAnalysis,
      issues: read.issues,
      checks: [
        ...read.checks,
        if (analysisOpen) const PlanDraftCheck(kind: _analysisCheck, issue: '', settles: []),
      ],
      modes: read.modes,
      plan: read.plan,
      release: read.release,
    );
  }
}

/// The check that waits for the analysis, as the test names it until the planner's answer does.
const _analysisCheck = 'ANALYSIS_NOT_ACCEPTED';

/// A draft's answer naming the analysis `a1` and its check.
class _DraftAnalysis implements DraftAnalysis {
  @override
  String? analysisOf(PlanDraft draft) => 'a1';

  @override
  bool waitsForAnalysis(PlanDraftCheck check) => check.kind == _analysisCheck;
}

Analysis _analysis({
  List<String> stories = const ['S1'],
  String chat = 'plan-d1',
  List<AnalysisPoint> points = const [],
}) => analysisOf(
  analysis: 'a1',
  stories: stories,
  chat: chat,
  state: AnalysisState.running,
  bound: 40000000,
  release: const AnalysisRelease(
    stock: 'planner/analysis/a1',
    tasksWanted: 1,
    releaseRepositories: [ReleaseRepository(repository: 'repo', wanted: 1)],
    wholeProject: false,
    until: '2026-12-21T23:00:00Z',
  ),
  agents: [
    analysisAgent(
      name: 'Agent Planner',
      repositories: const ['repo'],
      live: AnalysisAgentLive.running,
      resultRevision: 0,
      task: const AnalysisTask(machine: 'here', project: 'demo', name: 'analysis-a1-a'),
    ),
  ],
  points: points,
);

class _Board implements AnalysisBoard {
  @override
  String? storyTitle(String story) => 'Story $story';

  @override
  List<String> issuesOf(String story) => ['$story-1', '$story-2'];

  @override
  String storyName(String story) => story;

  @override
  String? issueTitle(String issue) => 'Issue $issue';

  @override
  bool inAnalysis(String issue) => false;

  @override
  String refusedStartWords(TaskRefusal refusal) => 'The words of ${refusal.name}.';
}

/// A point of the analysis on [issue] alone.
AnalysisPoint _point(String issue) => analysisPoint(
  key: 'p-$issue',
  agent: 'Agent Planner',
  task: const AnalysisTask(machine: 'here', project: 'demo', name: 'analysis-a1-a'),
  kind: AnalysisPointKind.issue,
  standing: AnalysisPointStanding.open,
  issue: issue,
  plan: 'Its plan.',
  size: 'S',
  estimate: 60,
);

/// A plan's analysis on its own, at [width].
Future<List<String>> _view(WidgetTester tester, {double width = 1280}) async {
  tester.view
    ..physicalSize = Size(width, 900)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final viewed = <String>[];
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(
          child: AnalysisView(
            source: _Analyses(_analysis(stories: const ['S1', 'S2', 'S3'], points: [_point('S1-1')])),
            project: 'demo',
            analysis: 'a1',
            board: _Board(),
            machine: 'here',
            provider: 'planner',
            plan: AnalysisPlan(title: 'Plan 06', onViewWhole: () => viewed.add('whole')),
          ),
        ),
      ),
    ),
  );
  await tester.pump();
  return viewed;
}

const _atAnalysis = PlansPlace(project: 'demo', source: 'local', view: PlansView.analysis, plan: 'd1', analysis: 'a1');

const _atPlan = PlansPlace(project: 'demo', source: 'local', view: PlansView.plan, plan: 'd1', analysis: 'a1');

/// The Plans pages at the analysis of the draft `d1`.
Future<TestHost> _pages(
  WidgetTester tester, {
  PlansPlace at = _atAnalysis,
  DraftAnalysis draftAnalysis = const NoDraftAnalysis(),
  void Function(MockPlanningSource source)? setUp,
  void Function(MachinePlans plans)? shown,
}) async {
  tester.view
    ..physicalSize = const Size(1280, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final source = _Planner(_Analyses(_analysis()))
    ..boards['demo'] = smallBoard()
    ..drafts['demo/d1'] = {'id': 'd1', 'name': 'Plan 06', 'revision': 2, 'issues': <Object>[]};
  setUp?.call(source);
  final client = FakePlanningClient([provider('local', source)]);
  final plans = MachinePlans(client);
  shown?.call(plans);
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
            draftAnalysis: draftAnalysis,
          ),
        ),
      ),
    ),
  );
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  await settle(tester);
  return host;
}

void main() {
  test("the analysis of a plan's draft and the draft's page opened from it are places of the Plans pages", () {
    expect(PlansPlace.of(_atAnalysis.written), _atAnalysis);
    expect(PlansPlace.of(_atPlan.written), _atPlan);
    expect(_atPlan, isNot(const PlansPlace(project: 'demo', source: 'local', view: PlansView.plan, plan: 'd1')));
  });

  // Harm: the person cannot see the order the agents give the plan, or takes a plan's analysis for one of loose
  // stories.
  testWidgets("a plan's analysis names its draft and offers View the whole plan first", (tester) async {
    final viewed = await _view(tester);

    expect(find.text("Analysis of the plan's 3 stories"), findsOneWidget);
    expect(
      find.text(
        'Plan 06 · draft · 3 stories · 6 issues · the agents set its order; Release on the Plans page · chat plan-d1',
      ),
      findsOneWidget,
    );
    final whole = find.byKey(const Key('analysis-whole-plan'));
    expect(whole, findsOneWidget);
    expect(
      tester.getTopLeft(whole).dx,
      lessThan(tester.getTopLeft(find.byKey(const Key('analysis-again'))).dx),
      reason: 'before Analyze again',
    );
    await tester.tap(whole);
    expect(viewed, ['whole']);
  });

  // Harm: a plan's issue rows carry a note the design does not draw for a plan.
  testWidgets("a plan's analysis of 3 stories notes no story on its issue rows, as loose stories do", (tester) async {
    final note = find.textContaining('story S1', findRichText: true);
    await _view(tester);
    expect(find.textContaining('S1-1', findRichText: true), findsWidgets, reason: 'the issue rows are drawn');
    expect(note, findsNothing);

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: AnalysisView(
              source: _Analyses(
                _analysis(stories: const ['S1', 'S2', 'S3'], chat: 'analysis-a1', points: [_point('S1-1')]),
              ),
              project: 'demo',
              analysis: 'a1',
              board: _Board(),
              machine: 'here',
              provider: 'planner',
            ),
          ),
        ),
      ),
    );
    await tester.pump();
    expect(note, findsWidgets, reason: 'loose stories keep the note');
  });

  testWidgets('an analysis of loose stories offers no View the whole plan', (tester) async {
    tester.view
      ..physicalSize = const Size(1280, 900)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: AnalysisView(
            source: _Analyses(_analysis(chat: 'analysis-a1')),
            project: 'demo',
            analysis: 'a1',
            board: _Board(),
            machine: 'here',
            provider: 'planner',
          ),
        ),
      ),
    );
    await tester.pump();

    expect(find.byKey(const Key('analysis-whole-plan')), findsNothing);
  });

  // Harm: the person loses the analysis, its tab and its open entries, to look at the plan.
  testWidgets("View the whole plan opens the draft's page, and Back returns to the analysis as it was left", (
    tester,
  ) async {
    final host = await _pages(tester);
    expect(find.byType(AnalysisView), findsOneWidget);
    await tester.tap(find.byKey(const Key('analysis-tab-agents')));
    await settle(tester);

    await tester.tap(find.byKey(const Key('analysis-whole-plan')));
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    await settle(tester);

    expect(host.place, _atPlan);
    expect(find.byKey(const Key('plan-draft-title')), findsOneWidget);
    expect(find.text('Plan 06'), findsWidgets);

    await tester.tap(find.byKey(const Key('plans-analysis-back')));
    await settle(tester);

    expect(host.place, _atAnalysis);
    expect(find.byKey(const Key('plan-draft-title')), findsNothing);
    expect(find.text('Per repository'), findsOneWidget, reason: 'the Agents tab kept');
    await tester.pumpWidget(const SizedBox());
  });

  // Harm: a person at the keyboard loses the focus and presses something of the analysis nobody sees.
  testWidgets("Tab on the draft's page never reaches the analysis kept under it", (tester) async {
    final host = await _pages(tester);
    await hiddenByTab(tester, times: 5);
    host.go(_atPlan);
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    await settle(tester);

    expect(focusHidden(), isFalse, reason: 'the focus left the hidden page');
    expect(await hiddenByTab(tester), 0);
    await tester.pumpWidget(const SizedBox());
  });

  // Harm: the person sees the draft waiting for its analysis and finds no way to it.
  testWidgets("the draft's open check that waits for its analysis opens the analysis as a Plans page", (tester) async {
    const draftPage = PlansPlace(project: 'demo', source: 'local', view: PlansView.plan, plan: 'd1');
    final host = await _pages(tester, at: draftPage, draftAnalysis: _DraftAnalysis());

    final open = find.byKey(const Key('plan-draft-open-analysis'));
    expect(open, findsOneWidget);
    expect(find.descendant(of: open, matching: find.text('Open analysis')), findsOneWidget);
    await tester.ensureVisible(open);
    await tester.tap(open);
    await tester.runAsync(() => Future<void>.delayed(Duration.zero));
    await settle(tester);

    expect(host.place, _atAnalysis);
    expect(find.byType(AnalysisView), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('a draft whose answer names no analysis offers no Open analysis', (tester) async {
    const draftPage = PlansPlace(project: 'demo', source: 'local', view: PlansView.plan, plan: 'd1');
    await _pages(tester, at: draftPage);

    expect(find.byKey(const Key('plan-draft-open-analysis')), findsNothing);
    await tester.pumpWidget(const SizedBox());
  });

  // Harm: the person cannot tell which draft an analysis is of, since it names an internal id no other page shows.
  testWidgets("a draft's analysis names it by when it was made, and by no id before the plans are read", (
    tester,
  ) async {
    final year = DateTime.now().year;
    late MachinePlans plans;
    await _pages(
      tester,
      setUp: (source) {
        source
          ..machinePlans = []
          ..draftMade = DateTime(year, 12, 22, 11, 21);
        source.drafts['demo/d1'] = {'id': 'd1', 'revision': 2, 'issues': <Object>[]};
      },
      shown: (made) => plans = made,
    );
    expect(plans.plans.list?.plans ?? const <Object>[], isEmpty, reason: 'the draft is not known yet');
    expect(find.textContaining('Draft d1'), findsNothing);
    expect(find.textContaining('Draft \u00b7 draft \u00b7 '), findsOneWidget);
    expect(find.byKey(const Key('analysis-whole-plan')), findsOneWidget, reason: 'the way to the plan stays');

    final source = plans.client.providers.single.planner! as MockPlanningSource;
    // A change of the draft lists it.
    await source.putDraft('demo', 'd1', const [], 2);
    await tester.runAsync(plans.plans.read);
    await settle(tester);
    expect(find.textContaining('Draft of Dec 22, 11:21 \u00b7 draft \u00b7 '), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });
}

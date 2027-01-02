import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDraftCheck, PlanDraftIssue, PlanReleased;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board/planning_board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_checks.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';
import 'package:porelo_planning/src/plans/plan_view.dart';
import 'package:porelo_planning/src/plans/planner_draft_analysis.dart';
import 'package:porelo_planning/src/plans/ui/plan_checks_box.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';

/// The mock's board with the members [changed] names set on its issues, each by its id, and the issues [added] under
/// the story of the id they name.
Map<String, dynamic> _boardWith({
  Map<String, Map<String, dynamic>> changed = const {},
  Map<String, Map<String, dynamic>> added = const {},
  String revision = 'changed',
}) {
  final board = mockPlanningBoard()..['revision'] = revision;
  for (final story in (board['stories'] as List).cast<Map<String, dynamic>>()) {
    final issues = (story['issues'] as List).cast<Map<String, dynamic>>();
    for (final issue in [...issues]) {
      issue.addAll(changed[issue['id']] ?? const {});
      for (final MapEntry(key: id, value: members) in added.entries) {
        if (members['parent'] == issue['id']) issues.add({...issue, 'id': id, ...members});
      }
    }
  }
  return board;
}

const _review = {'state': 'Review'};

/// A planner over [board], and that board read.
Future<(MockPlanningSource, ProjectBoard)> _over(
  WidgetTester tester,
  Map<String, dynamic> board, {
  MockPlanningSource? over,
}) async {
  final source = (over ?? MockPlanningSource())..boards['demo'] = board;
  final read = ProjectBoard(source, 'demo')..runs.planner = source;
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  addTearDown(() async {
    read.dispose();
    await tester.runAsync(source.end);
  });
  return (source, read);
}

/// A planner whose release finds no analysis and can make none, and whose next read of the draft makes it.
class _MadeAtTheNextRead extends MockPlanningSource {
  @override
  Future<PlanReleased> releasePlan(
    String project,
    String plan,
    int seen, {
    required DateTime end,
    required int tokens,
    required bool deputy,
  }) async {
    analysesNotMade['$project/$plan'] = "The project's board could not be read";
    try {
      return await super.releasePlan(project, plan, seen, end: end, tokens: tokens, deputy: deputy);
    } finally {
      analysesNotMade.remove('$project/$plan');
      draftAnalyses['$project/$plan'] = 'an-1';
    }
  }
}

Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
  await settle(tester);
}

/// The page of the draft [plan] of [board].
Future<void> _show(
  WidgetTester tester,
  ProjectBoard board,
  String plan, {
  void Function(String draft, String analysis)? onOpenAnalysis,
}) async {
  tester.view
    ..physicalSize = const Size(1280, 1600)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningPlanView(
          board: board,
          now: () => DateTime.utc(2026, 1, 1, 8, 30),
          plan: plan,
          draftAnalysis: const PlannerDraftAnalysis(),
          onOpenAnalysis: onOpenAnalysis,
        ),
      ),
    ),
  );
  await _answered(tester);
}

Future<void> _tap(WidgetTester tester, String key) async {
  final target = find.byKey(Key(key));
  await tester.ensureVisible(target);
  await tester.pump();
  await tester.tap(target);
  await _answered(tester);
}

/// The issues of the one draft [source] keeps, by their ids.
List<String> _issues(MockPlanningSource source) => [
  for (final issue in source.drafts.values.single['issues'] as List) (issue as Map)['issue'] as String,
];

int _revision(MockPlanningSource source) => source.drafts.values.single['revision'] as int;

/// The boxes of open checks shown, by their kinds from top to bottom.
List<String> _boxes(WidgetTester tester) {
  const start = "[<'plan-draft-checks ";
  final boxes = find.byWidgetPredicate((widget) => '${widget.key}'.startsWith(start)).evaluate().toList()
    ..sort(
      (a, b) => tester.getTopLeft(find.byWidget(a.widget)).dy.compareTo(tester.getTopLeft(find.byWidget(b.widget)).dy),
    );
  return [for (final box in boxes) '${box.widget.key}'.replaceFirst(start, '').replaceFirst("'>]", '')];
}

const _st292 = 'ST292';
const _st296 = 'ST296';

void main() {
  // Harm: the person takes the example for a plan of theirs and works with bars that stand for nothing, or still sees
  // it in place of the plan once the draft holds an issue.
  testWidgets('an empty draft shows an example nothing answers in, and the real picture from its first issue on', (
    tester,
  ) async {
    final semantics = tester.ensureSemantics();
    final (source, board) = await _over(tester, mockPlanningBoard());
    final draft = await source.createDraft('demo', const []);
    await _show(tester, board, draft.id);

    final example = find.byKey(const Key('plan-draft-example'));
    expect(example, findsOneWidget);
    expect(find.byKey(const Key('plan-gantt')), findsNothing, reason: 'no picture of a plan of no issue');
    expect(
      find.semantics.byPredicate((node) => node.label.contains('Waits for the first issue')),
      findsNothing,
      reason: 'a screen reader hears no bar of the example',
    );
    expect(find.semantics.byPredicate((node) => node.label.contains('This is how your plan will look')), findsOne);
    final bar = find.descendant(of: example, matching: find.text('First issue'));
    expect(bar, findsOneWidget);
    expect(bar.hitTestable(), findsNothing, reason: 'a pointer reaches no bar');
    expect(
      find.descendant(of: example, matching: find.byWidgetPredicate((widget) => widget is Focus)),
      findsNothing,
      reason: 'nothing in it takes the focus',
    );

    await source.putDraft('demo', draft.id, const [PlanDraftIssue(issue: 'F444', story: _st292)], draft.revision);
    source.push('demo', _boardWith());
    await _answered(tester);
    expect(example, findsNothing);
    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    semantics.dispose();
  });

  // Harm: a draft, which no deputy works for yet, shows an empty row and marks of one.
  testWidgets("a draft's picture has no row and no marks of a deputy its release offers", (tester) async {
    final (source, board) = await _over(tester, mockPlanningBoard());
    final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'F444', story: _st292)]);
    expect(draft.plan.deputy, isNotNull, reason: 'the release offers one');
    await _show(tester, board, draft.id);

    expect(find.byKey(const Key('plan-gantt')), findsOneWidget);
    for (final words in ['Deputy', "deputy's answer", "deputy's report", 'deputy on', 'deputy off']) {
      expect(find.text(words), findsNothing, reason: words);
    }
  });

  // Harm: the press takes an issue out that no such check names, leaves one in, drops how the person chose to have a
  // story worked, or sends a change for each issue, each a new analysis.
  testWidgets('leaving out all of a kind sends one change without exactly those issues, the work modes kept', (
    tester,
  ) async {
    final (source, board) = await _over(
      tester,
      _boardWith(changed: {'B553': _review, 'B554': _review, 'HO158': _review}),
    );
    final made = await source.createDraft('demo', const []);
    final draft = await source.putDraft(
      'demo',
      made.id,
      const [
        PlanDraftIssue(issue: 'B553', story: _st292),
        PlanDraftIssue(issue: 'F444', story: _st292),
        PlanDraftIssue(issue: 'B554', story: _st292),
        PlanDraftIssue(issue: 'HO158', story: _st292),
        PlanDraftIssue(issue: 'B900'),
      ],
      made.revision,
      modes: const {_st292: 'AGENT', 'B900': 'AGENT'},
    );
    await _show(tester, board, draft.id);
    expect(_boxes(tester), ['NOT_IN_BACKLOG']);

    await _tap(tester, 'plan-draft-leave-all NOT_IN_BACKLOG');

    expect(find.byKey(const Key('plan-draft-waiting')), findsNothing, reason: 'nothing else goes, so nothing is asked');
    expect(_issues(source), ['F444', 'B900']);
    expect(_revision(source), draft.revision + 1, reason: 'one change');
    expect(source.drafts.values.single['modes'], {_st292: 'AGENT', 'B900': 'AGENT'});
    expect(_boxes(tester), isEmpty);
  });

  // Harm: the page offers to leave issues out for a check the planner says no change of the draft settles, so the
  // person empties the draft and the check still stands.
  testWidgets('a kind the planner names no leaving out for offers no such button', (tester) async {
    final (source, board) = await _over(tester, _boardWith(changed: {'F444': _review}));
    source.withoutPlanField.add('demo');
    final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'F444', story: _st292)]);
    await _show(tester, board, draft.id);
    expect(_boxes(tester), ['NO_PLAN_FIELD', 'NOT_IN_BACKLOG']);
    expect(find.byKey(const Key('plan-draft-leave-all NOT_IN_BACKLOG')), findsOneWidget);
    expect(find.byKey(const Key('plan-draft-leave-all NO_PLAN_FIELD')), findsNothing);

    // The planner's word decides, whatever the kind.
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanChecksBox(
            group: planCheckGroups(const [
              PlanDraftCheck(kind: 'NOT_IN_BACKLOG', issue: 'F444', settles: ['LEAVE_OUT']),
              PlanDraftCheck(kind: 'NOT_IN_BACKLOG', issue: 'B900', settles: []),
            ]).single,
            open: true,
            onFold: () {},
            titleOf: (_) => null,
            onLeaveOut: (_) {},
            onTakeIn: (_) {},
          ),
        ),
      ),
    );
    expect(find.byKey(const Key('plan-draft-checks NOT_IN_BACKLOG')), findsOneWidget);
    expect(find.byKey(const Key('plan-draft-leave-all NOT_IN_BACKLOG')), findsNothing);
  });

  // Harm: an issue left out of one box stays named in the other, and the person leaves out again what is gone.
  testWidgets('an issue with checks of two kinds stands in both boxes and leaves both at once', (tester) async {
    final (source, board) = await _over(tester, _boardWith(changed: {'B885': _review}));
    final draft = await source.createDraft('demo', const [
      PlanDraftIssue(issue: 'B885', story: _st296),
      PlanDraftIssue(issue: 'B871', story: _st296),
    ]);
    await _show(tester, board, draft.id);
    expect(_boxes(tester), ['NOT_IN_BACKLOG', 'NO_ESTIMATE']);
    expect(find.byKey(const Key('plan-draft-check B885 NO_ESTIMATE')), findsNothing, reason: 'folded, as two stand');
    await _tap(tester, 'plan-draft-checks-fold NO_ESTIMATE');
    expect(find.byKey(const Key('plan-draft-check B885 NO_ESTIMATE')), findsOneWidget);

    await _tap(tester, 'plan-draft-settle B885 NO_ESTIMATE LEAVE_OUT');

    expect(_issues(source), ['B871']);
    expect(_boxes(tester), isEmpty);
  });

  // Harm: the button takes away the issue another one left in waits for without a word, or in spite of Keep it.
  testWidgets('leaving all out asks once where an issue left in waits, and Keep it changes nothing', (tester) async {
    final (source, board) = await _over(tester, _boardWith(changed: {'F444': _review, 'B553': _review}));
    final draft = await source.createDraft('demo', const [
      PlanDraftIssue(issue: 'F444', story: _st292),
      PlanDraftIssue(issue: 'F445', story: _st292),
      PlanDraftIssue(issue: 'B553', story: _st292),
    ]);
    await _show(tester, board, draft.id);

    await _tap(tester, 'plan-draft-leave-all NOT_IN_BACKLOG');
    expect(find.byKey(const Key('plan-draft-waiting')), findsOneWidget);
    expect(find.textContaining('F445 waits for F444'), findsOneWidget);
    await _tap(tester, 'plan-draft-keep');
    expect(find.byKey(const Key('plan-draft-waiting')), findsNothing, reason: 'asked once');
    expect(_issues(source), ['F444', 'F445', 'B553']);
    expect(_revision(source), draft.revision, reason: 'no change is sent');

    await _tap(tester, 'plan-draft-leave-all NOT_IN_BACKLOG');
    await _tap(tester, 'plan-draft-remove-anyway');
    expect(_issues(source), ['F445']);
    expect(_revision(source), draft.revision + 1);
  });

  // Harm: the person leaves one step out and loses its parent and the other steps from the plan without knowing.
  testWidgets('leaving a step out names its parent and its other steps before they go too', (tester) async {
    final (source, board) = await _over(
      tester,
      _boardWith(
        changed: {'B889.1': _review},
        added: {
          'B889.2': {'parent': 'B889', 'title': 'Another part held with its parent'},
        },
      ),
    );
    final draft = await source.createDraft('demo', const [
      PlanDraftIssue(issue: 'B889', story: _st296),
      PlanDraftIssue(issue: 'B889.1', story: _st296),
      PlanDraftIssue(issue: 'B889.2', story: _st296),
      PlanDraftIssue(issue: 'B871', story: _st296),
    ]);
    await _show(tester, board, draft.id);

    await _tap(tester, 'plan-draft-settle B889.1 NOT_IN_BACKLOG Review LEAVE_OUT');
    final asked = find.byKey(const Key('plan-draft-waiting'));
    expect(asked, findsOneWidget);
    expect(find.descendant(of: asked, matching: find.textContaining('B889, B889.2')), findsOneWidget);
    await _tap(tester, 'plan-draft-keep');
    expect(_revision(source), draft.revision, reason: 'no change is sent');

    await _tap(tester, 'plan-draft-leave-all NOT_IN_BACKLOG');
    expect(asked, findsOneWidget, reason: 'the button of the whole kind asks too');
    await _tap(tester, 'plan-draft-remove-anyway');
    expect(_issues(source), ['B871']);
  });

  // Harm: an issue somebody else added while the question stood open is gone from the draft with the answer.
  testWidgets('a draft changed while the question is open keeps what was added to it', (tester) async {
    final (source, board) = await _over(tester, mockPlanningBoard());
    final draft = await source.createDraft('demo', const [
      PlanDraftIssue(issue: 'F444', story: _st292),
      PlanDraftIssue(issue: 'F445', story: _st292),
    ]);
    await _show(tester, board, draft.id);
    await _tap(tester, 'plan-draft-remove F444');
    await source.putDraft('demo', draft.id, const [
      PlanDraftIssue(issue: 'F444', story: _st292),
      PlanDraftIssue(issue: 'F445', story: _st292),
      PlanDraftIssue(issue: 'B871', story: _st296),
    ], draft.revision);
    source.push('demo', _boardWith());
    await _answered(tester);
    await _tap(tester, 'plan-draft-remove-anyway');
    expect(_issues(source), contains('B871'));
  });

  // Harm: the person reads two issues to settle where one stands, or has no way to take the second blocker in.
  testWidgets('an issue waiting for two outside the draft stands once, with a way to take in each', (tester) async {
    final (source, board) = await _over(
      tester,
      _boardWith(
        changed: {
          'F445': {
            'blockedBy': ['F444', 'MX89'],
          },
        },
      ),
    );
    final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'F445', story: _st292)]);
    await _show(tester, board, draft.id);
    final box = find.byKey(const Key('plan-draft-checks DEPENDENCY_OUTSIDE'));
    expect(find.descendant(of: box, matching: find.textContaining(RegExp('^1 issue '))), findsOneWidget);
    expect(
      find.descendant(
        of: box,
        matching: find.byKey(const Key('plan-draft-settle F445 DEPENDENCY_OUTSIDE F444 LEAVE_OUT')),
      ),
      findsOneWidget,
    );
    expect(find.byKey(const Key('plan-draft-settle F445 DEPENDENCY_OUTSIDE MX89 LEAVE_OUT')), findsNothing);

    await _tap(tester, 'plan-draft-settle F445 DEPENDENCY_OUTSIDE MX89 TAKE_IN');
    expect(_issues(source), ['F445', 'MX89']);
    expect(find.byKey(const Key('plan-draft-settle F445 DEPENDENCY_OUTSIDE F444 TAKE_IN')), findsOneWidget);
  });

  // Harm: a release refused for many issues pushes the page's boxes and their buttons out of sight under a line for
  // each of them.
  testWidgets('a refused release shows its checks in one box, right under what was said', (tester) async {
    final many = [
      for (var each = 871; each <= 884; each++)
        if (each != 872) 'B$each',
    ];
    final (source, board) = await _over(tester, mockPlanningBoard());
    final draft = await source.createDraft('demo', [for (final id in many) PlanDraftIssue(issue: id, story: _st296)]);
    await _show(tester, board, draft.id);
    expect(_boxes(tester), isEmpty);
    await _tap(tester, 'plan-draft-release');
    // The issues move on in the tracker while the person fills the dialog in.
    source.boards['demo'] = _boardWith(changed: {for (final id in many) id: _review});
    await enterEnd(tester, 'plan-release-until', planEndWords(DateTime.now().add(const Duration(days: 1))));
    await _tap(tester, 'plan-release-sure');

    expect(source.releases, isEmpty);
    expect(_boxes(tester), ['NOT_IN_BACKLOG']);
    final said = tester.getRect(find.byKey(const Key('plan-draft-words')));
    final box = tester.getRect(find.byKey(const Key('plan-draft-checks NOT_IN_BACKLOG')));
    expect(box.top - said.bottom, inInclusiveRange(0, 40));
  });

  // Harm: a release refused since the analysis could not be made does not say why, or sends the person to an analysis
  // that does not exist.
  testWidgets('a release refused as the analysis could not be made says why and opens no analysis', (tester) async {
    final (source, board) = await _over(tester, mockPlanningBoard());
    final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'F444', story: _st292)]);
    await _show(tester, board, draft.id, onOpenAnalysis: (_, _) {});
    await _tap(tester, 'plan-draft-release');
    source.analysesNotMade['demo/${draft.id}'] = "The project's board could not be read";
    await enterEnd(tester, 'plan-release-until', planEndWords(DateTime.now().add(const Duration(days: 1))));
    await _tap(tester, 'plan-release-sure');

    expect(source.releases, isEmpty);
    expect(_boxes(tester), ['ANALYSIS_NOT_MADE']);
    expect(
      find.descendant(
        of: find.byKey(const Key('plan-draft-checks ANALYSIS_NOT_MADE')),
        matching: find.textContaining(": The project's board could not be read. "),
      ),
      findsOneWidget,
    );
    expect(find.byKey(const Key('plan-draft-open-analysis')), findsNothing);
  });

  // Harm: the page says at once that the analysis could not be made and that the one made waits to be accepted.
  testWidgets('an analysis made by the read after a refused release takes the place of what the refusal said', (
    tester,
  ) async {
    final (source, board) = await _over(tester, mockPlanningBoard(), over: _MadeAtTheNextRead());
    final draft = await source.createDraft('demo', const [PlanDraftIssue(issue: 'F444', story: _st292)]);
    await _show(tester, board, draft.id, onOpenAnalysis: (_, _) {});
    await _tap(tester, 'plan-draft-release');
    await enterEnd(tester, 'plan-release-until', planEndWords(DateTime.now().add(const Duration(days: 1))));
    await _tap(tester, 'plan-release-sure');

    expect(source.releases, isEmpty);
    expect(_boxes(tester), ['ANALYSIS_NOT_ACCEPTED']);
  });

  // Harm: the person cannot tell two drafts apart and releases or deletes the wrong one.
  testWidgets('two drafts of one minute are told apart by name on their pages, in the list and in the release', (
    tester,
  ) async {
    tester.view
      ..physicalSize = const Size(1280, 1600)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final source = MockPlanningSource()
      ..boards['demo'] = mockPlanningBoard()
      ..machinePlans = [];
    final year = DateTime.now().year;
    const issues = [PlanDraftIssue(issue: 'B871', story: _st296)];
    source.draftMade = DateTime(year, 12, 22, 11, 21, 7);
    final first = await source.createDraft('demo', issues);
    source.draftMade = DateTime(year, 12, 22, 11, 21, 40);
    final second = await source.createDraft('demo', issues);
    source.draftMade = DateTime(year - 1, 12, 22, 9, 5);
    final older = await source.createDraft('demo', issues);
    final client = FakePlanningClient([provider('local', source)]);
    final plans = MachinePlans(client);
    final host = TestHost()..go(const PlansPlace());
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
            builder: (_, _) =>
                PlansPages(plans: plans, host: host, place: host.place as PlansPlace, placesOf: runPlaces),
          ),
        ),
      ),
    );
    await _answered(tester);
    String text(String key) => tester.widget<Text>(find.byKey(Key(key))).data!;
    expect(text('plans-name ${first.id}'), 'Draft of Dec 22, 11:21:07');
    expect(text('plans-name ${second.id}'), 'Draft of Dec 22, 11:21:40');
    expect(text('plans-name ${older.id}'), 'Draft of Dec 22, ${year - 1}, 09:05', reason: 'alone in its minute');
    expect(
      plans.plans.list!.draftTitle('other', 'plan-x', DateTime(year, 12, 22, 11, 21, 9)),
      'Draft of Dec 22, 11:21',
      reason: 'alone in its own project',
    );

    await _tap(tester, 'plans-release ${second.id}');
    expect(find.text('Release “Draft of Dec 22, 11:21:40”'), findsOneWidget);
    await _tap(tester, 'plan-release-cancel');

    host.go(PlansPlace(project: 'demo', view: PlansView.plan, plan: first.id));
    await _answered(tester);
    expect(text('plan-draft-title'), 'Draft of Dec 22, 11:21:07');
    expect(find.textContaining(first.id), findsNothing, reason: 'no internal id on the page');
    await _tap(tester, 'plan-draft-release');
    expect(find.text('Release “Draft of Dec 22, 11:21:07”'), findsOneWidget);
    await _tap(tester, 'plan-release-cancel');

    host.go(PlansPlace(project: 'demo', view: PlansView.plan, plan: older.id));
    await _answered(tester);
    expect(text('plan-draft-title'), 'Draft of Dec 22, ${year - 1}, 09:05');
    await tester.pumpWidget(const SizedBox());
  });
}

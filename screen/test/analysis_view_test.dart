import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/block/block_window.dart';
import 'package:porelo_planning/src/board/board_place.dart';
import 'package:porelo_planning/src/fake/key_certifier.dart';
import 'package:porelo_planning/src/plans/analysis_models.dart';
import 'package:porelo_planning/src/plans/analysis_source.dart';
import 'package:porelo_planning/src/plans/analysis_view.dart';
import 'package:porelo_planning/src/shared/hooks.dart';

/// The planner's analyses as a test sets them, keeping each call in order.
class _Source implements AnalysisSource {
  _Source(AnalysisRead read) : live = ValueNotifier(read);

  final ValueNotifier<AnalysisRead?> live;
  final calls = <String>[];

  /// What [calls] held when [startAnalysis] came, so a test sees what went before it.
  List<String>? beforeStart;

  @override
  Future<AnalysisMadeRead> makeAnalysis(String project, List<String> stories, Map<String, String> seen) =>
      throw UnimplementedError();

  @override
  Future<AnalysisRead> readAnalysis(String project, String analysis) async => live.value!;

  @override
  ValueListenable<AnalysisRead?> watchAnalysis(String project, String analysis) => live;

  @override
  ValueListenable<List<AnalysisRead>> analysesOf(String project) => ValueNotifier([?live.value]);

  @override
  Future<void> startAnalysis(String project, String analysis) async {
    calls.add('start $analysis');
  }

  @override
  Future<AnalysisRead> answerPoint(
    String project,
    String analysis,
    String point,
    AnalysisAnswer answer, {
    String? reason,
  }) async {
    calls.add('answer $point ${answer.name}${reason == null ? '' : ' $reason'}');
    return live.value!;
  }

  @override
  Future<AnalysisRead> acceptAll(String project, String analysis) async {
    calls.add('accept-all');
    return live.value!;
  }

  @override
  Future<AnalysisRead> acceptAnalysis(String project, String analysis) async {
    calls.add('accept');
    return live.value!;
  }

  @override
  Future<void> analyzeAgain(String project, String analysis) async {
    calls.add('again');
  }

  @override
  Future<void> extendAnalysis(
    String project,
    String analysis, {
    required int hours,
    required int tokensPerIssue,
  }) async {
    calls.add('extend $hours $tokensPerIssue');
  }
}

class _Board implements AnalysisBoard {
  _Board([this.title = 'Attachments for issues']);

  final String title;

  @override
  String? storyTitle(String story) => title;

  @override
  List<String> issuesOf(String story) => const ['o/p#1', 'o/p#2'];

  @override
  String? issueTitle(String issue) => 'Issue $issue';
}

/// A window that shows consoles and opens chats, recording each.
class _Window extends Fake implements PlanningConsole, PlanningConversation {
  final shown = <(String, String, String, String)>[];
  final closed = <(String, String, String)>[];

  @override
  bool get canShowConsole => true;

  @override
  void showConsole({required String machine, required String project, required String task, required String agent}) =>
      shown.add((machine, project, task, agent));

  @override
  void closeConsole({required String machine, required String project, required String task}) =>
      closed.add((machine, project, task));

  @override
  Future<void> openConversation({
    required String provider,
    required String project,
    required String conversation,
  }) async {}
}

const _taskA = AnalysisTaskRef(machine: 'here', project: 'porelo-planner', name: 'analysis-7f3a-a');
const _taskB = AnalysisTaskRef(machine: 'here', project: 'porelo-planner', name: 'analysis-7f3a-b');

final _until = DateTime.utc(2026, 12, 21, 23);

AnalysisRead _analysis({
  AnalysisState state = AnalysisState.running,
  int? hours,
  List<AnalysisPointRead>? points,
  List<AnalysisAgentRead>? agents,
  AnalysisBound? stoppedBy,
  int revision = 1,
  List<AnalysisChange> changes = const [],
}) => AnalysisRead(
  id: '7f3a',
  stories: const ['o/s#545'],
  chat: 'analysis-7f3a',
  revision: revision,
  state: state,
  stoppedBy: stoppedBy,
  hours: hours,
  bound: 80000000,
  release: AnalysisReleaseRead(
    stock: 'planner/analysis/7f3a',
    tasksWanted: 3,
    repositories: const [
      AnalysisReleaseRepository(repository: 'porelo-planner', wanted: 1),
      AnalysisReleaseRepository(repository: 'porelo-mcp', wanted: 1),
    ],
    wholeProject: true,
    until: _until,
  ),
  agents:
      agents ??
      [
        AnalysisAgentRead(
          name: 'Agent Planner',
          reviewer: false,
          repositories: const ['porelo-planner'],
          wholeProject: false,
          model: 'opus',
          live: AnalysisLive.resultGiven,
          resultRevision: revision,
          task: _taskA,
        ),
        AnalysisAgentRead(
          name: 'Software architect',
          reviewer: true,
          repositories: const [],
          wholeProject: true,
          model: 'opus',
          live: AnalysisLive.resultGiven,
          resultRevision: revision,
          task: _taskB,
        ),
      ],
  points:
      points ??
      const [
        AnalysisPointRead(
          key: 'p1',
          agent: 'Agent Planner',
          task: _taskA,
          kind: AnalysisPointKind.issue,
          standing: AnalysisStanding.open,
          issue: 'o/p#1',
          plan: 'the attach call goes through the adapter',
          size: 'L',
          estimate: 210,
        ),
        AnalysisPointRead(
          key: 'p2',
          agent: 'Software architect',
          task: _taskB,
          kind: AnalysisPointKind.finding,
          standing: AnalysisStanding.accepted,
          issues: ['o/p#1'],
          findingKind: 'SCOPE',
          text: 'The plan reads no size limit.',
        ),
      ],
  questions: const [],
  between: const [],
  changes: changes,
);

const _blocking = AnalysisPointRead(
  key: 'p3',
  agent: 'Software architect',
  task: _taskB,
  kind: AnalysisPointKind.finding,
  standing: AnalysisStanding.open,
  issues: ['o/p#1'],
  findingKind: 'SCOPE',
  blocks: true,
  text: 'The plan reads no size limit.',
);

Future<void> _show(
  WidgetTester tester,
  _Source source, {
  FakeKeyCertifier? certifier,
  Object? window,
  DateTime Function()? now,
  String? title,
}) async {
  tester.view.physicalSize = const Size(1280, 1600);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(
          child: AnalysisView(
            source: source,
            project: 'porelo',
            analysis: '7f3a',
            board: title == null ? _Board() : _Board(title),
            machine: 'here',
            provider: 'planner',
            window: window,
            certifier: certifier,
            now: now ?? DateTime.now,
          ),
        ),
      ),
    ),
  );
  await tester.pump();
}

bool _enabled(WidgetTester tester, String key) =>
    tester.widget<ButtonStyleButton>(find.byKey(Key(key))).onPressed != null;

void main() {
  testWidgets('the release handed to certify carries the values the start line names', (tester) async {
    final source = _Source(_analysis(state: AnalysisState.made));
    final certifier = FakeKeyCertifier()..latestEnd = DateTime.utc(2026, 12, 22);
    await _show(tester, source, certifier: certifier);

    expect(
      find.text('Starting releases keys for 2 agents in porelo-mcp and porelo-planner until the analysis ends.'),
      findsOneWidget,
    );
    await tester.tap(find.byKey(const Key('analysis-start')));
    await tester.pump();

    final call = certifier.calls.single;
    expect(call.purpose, 'planner/analysis/7f3a');
    expect(call.count, 3);
    expect(call.until, _until);
    final release = call.release!;
    expect(release.purpose, 'planner/analysis/7f3a');
    expect(release.tasks, 3);
    expect(release.until, _until);
    expect(release.repositories, ['porelo-mcp', 'porelo-planner']);
    expect(release.wholeProject, isTrue);
    expect(release.work, 'analysis of story “Attachments for issues”');
  });

  testWidgets('a made analysis shows no state chip, only Start analysis', (tester) async {
    await _show(tester, _Source(_analysis(state: AnalysisState.made)), certifier: FakeKeyCertifier());

    expect(find.byKey(const Key('analysis-start')), findsOneWidget);
    expect(find.byKey(const Key('analysis-state')), findsNothing);
    expect(find.text('Not started'), findsNothing);
  });

  testWidgets('the ready and accepted lines say the issues move to Analyzed', (tester) async {
    final source = _Source(_analysis(points: const []));
    await _show(tester, source);
    expect(
      find.text(
        "Ready. Accepting writes each accepted issue's plan, size and estimate, moves the issues to Analyzed and "
        'stops the agents.',
      ),
      findsOneWidget,
    );

    source.live.value = _analysis(state: AnalysisState.accepted, points: const []);
    await tester.pump();
    expect(
      find.text(
        "Accepted. Each accepted issue's plan, size and estimate is written and its issue moved to Analyzed; the "
        'agents have ended.',
      ),
      findsOneWidget,
    );
  });

  testWidgets('the stop line by time names the hours the planner gave the analysis, none where it gave none', (
    tester,
  ) async {
    const kept = "every agent's task is stopped. Results, points and your answers are kept. Extend, or Analyze again.";
    final source = _Source(_analysis(state: AnalysisState.stopped, stoppedBy: AnalysisBound.time, hours: 1));
    await _show(tester, source);
    expect(find.text('Stopped at its end time (1 hour): $kept'), findsOneWidget);

    source.live.value = _analysis(state: AnalysisState.stopped, stoppedBy: AnalysisBound.time, hours: 3);
    await tester.pump();
    expect(find.text('Stopped at its end time (3 hours): $kept'), findsOneWidget);

    source.live.value = _analysis(state: AnalysisState.stopped, stoppedBy: AnalysisBound.time);
    await tester.pump();
    expect(find.text('Stopped at its end time: $kept'), findsOneWidget);
  });

  testWidgets('the change list runs from the revision before its first change to the newest', (tester) async {
    await _show(
      tester,
      _Source(
        _analysis(revision: 4, changes: const [AnalysisChange(revision: 4, line: 'o/p#653 estimate 190 -> 220 min')]),
      ),
    );

    expect(find.text('Changes since the analysis started (revision 3 -> 4), by your answers:'), findsOneWidget);
    expect(find.text('o/p#653 estimate 190 -> 220 min'), findsOneWidget);
  });

  testWidgets('the release ends no later than the window lets it', (tester) async {
    final latest = DateTime.utc(2026, 12, 21, 22);
    final source = _Source(_analysis(state: AnalysisState.made));
    final certifier = FakeKeyCertifier()..latestEnd = latest;
    await _show(tester, source, certifier: certifier);

    await tester.tap(find.byKey(const Key('analysis-start')));
    await tester.pump();

    expect(certifier.calls.single.until, latest);
    expect(certifier.calls.single.release!.until, latest);
  });

  testWidgets('words past 300 code points release nothing and start no agent', (tester) async {
    final source = _Source(_analysis(state: AnalysisState.made));
    final certifier = FakeKeyCertifier();
    await _show(tester, source, certifier: certifier, title: 'x' * 281);

    await tester.tap(find.byKey(const Key('analysis-start')));
    await tester.pump();

    expect(certifier.calls, isEmpty);
    expect(source.calls, isEmpty);
    expect(find.textContaining('longer than 300 characters'), findsOneWidget);
  });

  testWidgets('no agent starts before the window signed the keys', (tester) async {
    final source = _Source(_analysis(state: AnalysisState.made));
    final certifier = FakeKeyCertifier()..refuses = StateError('refused by the window');
    await _show(tester, source, certifier: certifier);

    await tester.tap(find.byKey(const Key('analysis-start')));
    await tester.pump();

    expect(certifier.calls, hasLength(1));
    expect(source.calls, isEmpty);
    expect(find.byKey(const Key('analysis-problem')), findsOneWidget);

    certifier.refuses = null;
    await tester.tap(find.byKey(const Key('analysis-start')));
    await tester.pump();
    expect(source.calls, ['start 7f3a']);
  });

  testWidgets('Accept analysis stays off while a blocking finding is open', (tester) async {
    final source = _Source(_analysis(points: const [_blocking]));
    await _show(tester, source);

    expect(_enabled(tester, 'analysis-accept'), isFalse);
    expect(find.textContaining('Accept analysis waits for 1 blocking finding.'), findsOneWidget);

    source.live.value = _analysis(points: const []);
    await tester.pump();
    expect(_enabled(tester, 'analysis-accept'), isTrue);
  });

  testWidgets('Extend sends the hours and tokens per issue entered, after certify', (tester) async {
    final now = DateTime.utc(2026, 12, 21, 20);
    final source = _Source(_analysis(state: AnalysisState.stopped, stoppedBy: AnalysisBound.time));
    final certifier = FakeKeyCertifier()..latestEnd = DateTime.utc(2026, 12, 25);
    await _show(tester, source, certifier: certifier, now: () => now);

    await tester.tap(find.byKey(const Key('analysis-extend')));
    await tester.pump();
    await tester.enterText(
      find.descendant(of: find.byKey(const Key('analysis-extend-hours')), matching: find.byType(TextField)),
      '3',
    );
    await tester.enterText(
      find.descendant(of: find.byKey(const Key('analysis-extend-tokens')), matching: find.byType(TextField)),
      '25',
    );
    await tester.pump();
    await tester.tap(find.byKey(const Key('analysis-extend-go')));
    await tester.pump();

    expect(certifier.calls.single.until, now.add(const Duration(hours: 3)));
    expect(source.calls, ['extend 3 25000000']);
  });

  testWidgets('Accept all answers the open points in one step', (tester) async {
    final source = _Source(_analysis());
    await _show(tester, source);

    expect(find.text('1 to decide'), findsOneWidget);
    await tester.tap(find.byKey(const Key('analysis-accept-all')));
    await tester.pump();
    expect(source.calls, ['accept-all']);

    source.live.value = _analysis(
      points: const [
        AnalysisPointRead(
          key: 'p1',
          agent: 'Agent Planner',
          kind: AnalysisPointKind.issue,
          standing: AnalysisStanding.accepted,
          issue: 'o/p#1',
        ),
      ],
    );
    await tester.pump();
    expect(_enabled(tester, 'analysis-accept-all'), isFalse);
  });

  testWidgets("Discuss answers DISCUSS and shows the point's agent's console", (tester) async {
    final source = _Source(_analysis());
    final window = _Window();
    await _show(tester, source, window: window);

    await tester.tap(find.byKey(const Key('analysis-group o/p#1')));
    await tester.pump();
    await tester.tap(find.byKey(const Key('analysis-point-discuss p1')));
    await tester.pump();

    expect(source.calls, ['answer p1 discuss']);
    expect(window.shown, [('here', 'porelo-planner', 'analysis-7f3a-a', 'Agent Planner')]);
  });

  testWidgets('an agent reported ended closes the console of its task alone', (tester) async {
    final source = _Source(_analysis());
    final window = _Window();
    await _show(tester, source, window: window);

    final before = source.live.value!;
    source.live.value = _analysis(
      agents: [
        before.agents.first,
        AnalysisAgentRead(
          name: 'Software architect',
          reviewer: true,
          repositories: const [],
          wholeProject: true,
          model: 'opus',
          live: AnalysisLive.ended,
          resultRevision: 1,
          task: _taskB,
        ),
      ],
    );
    await tester.pump();

    expect(window.closed, [('here', 'porelo-planner', 'analysis-7f3a-b')]);

    // Told again, the agent that ended before closes nothing more.
    source.live.value = _analysis(agents: source.live.value!.agents);
    await tester.pump();
    expect(window.closed, hasLength(1));
  });

  testWidgets('an asking agent waits for you, and the agent counts carry no tooltip', (tester) async {
    final before = _analysis();
    final source = _Source(
      _analysis(
        agents: [
          before.agents.first,
          AnalysisAgentRead(
            name: 'Software architect',
            reviewer: true,
            repositories: const [],
            wholeProject: true,
            model: 'opus',
            live: AnalysisLive.asking,
            resultRevision: 1,
            task: _taskB,
          ),
        ],
      ),
    );
    await _show(tester, source);
    await _tap(tester, 'analysis-tab-agents');
    await _tap(tester, 'analysis-agent Software architect');

    expect(find.textContaining('waits for you'), findsOneWidget);
    expect(find.textContaining('asks another agent'), findsNothing);
    expect(
      find.byWidgetPredicate((widget) => widget is Semantics && widget.properties.label == '1 Asking'),
      findsOneWidget,
    );
    expect(find.byType(Tooltip), findsNothing);
  });

  testWidgets('a rejection sends the reason entered', (tester) async {
    final source = _Source(_analysis());
    await _show(tester, source);

    await tester.tap(find.byKey(const Key('analysis-group o/p#1')));
    await tester.pump();
    await tester.tap(find.byKey(const Key('analysis-point-reject p1')));
    await tester.pump();
    expect(_enabled(tester, 'analysis-reject-confirm p1'), isFalse);
    await tester.enterText(find.byKey(const Key('analysis-reject-reason p1')), 'too large');
    await tester.pump();
    await tester.tap(find.byKey(const Key('analysis-reject-confirm p1')));
    await tester.pump();

    expect(source.calls, ['answer p1 reject too large']);
  });

  test("the window's host passes a console on to the block host", () {
    final host = FakeBlockHost();
    final planning = BlockPlanningHost(host, planner: null, read: BoardPlace.of, open: (project) => BoardPlace());

    planning.showConsole(machine: 'here', project: 'porelo-planner', task: 'analysis-7f3a-a', agent: 'Agent Planner');
    planning.closeConsole(machine: 'here', project: 'porelo-planner', task: 'analysis-7f3a-a');

    const task = BlockTask(machine: 'here', project: 'porelo-planner', name: 'analysis-7f3a-a');
    expect(host.shownConsoles, [(task, 'Agent Planner')]);
    expect(host.closedConsoles, [task]);
    expect(planning.canShowConsole, isTrue);
  });
}

import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart' hide Size, State;
import 'package:porelo_planning/src/block/block_window.dart';
import 'package:porelo_planning/src/board/board_place.dart';
import 'package:porelo_planning/src/fake/key_certifier.dart';
import 'package:porelo_planning/src/plans/analysis_models.dart';
import 'package:porelo_planning/src/plans/analysis_source.dart';
import 'package:porelo_planning/src/plans/open_analyses.dart';
import 'package:porelo_planning/src/plans/analysis_view.dart';
import 'package:porelo_planning/src/shared/client.dart';
import 'package:porelo_planning/src/shared/hooks.dart';

import 'support/analysis_support.dart';

/// The planner's analyses as a test sets them, keeping each call in order.
class _Source implements AnalysisSource {
  _Source(Analysis read) : live = ValueNotifier(read);

  final ValueNotifier<Analysis?> live;
  final calls = <String>[];

  /// What [calls] held when [startAnalysis] came, so a test sees what went before it.
  List<String>? beforeStart;

  /// What a read anew answers, where it differs from [live].
  Analysis? fresh;

  /// Holds each call that writes until it completes, so a test can press twice while the first is under way.
  Completer<void>? gate;

  /// The questions a block sent finds answered already, and what stands after it, where that differs from [live].
  List<String> answeredAlready = const [];
  Analysis? afterQuestions;

  /// What sending a block's answers fails with, or null to make it succeed.
  Object? questionsFail;

  /// What ending the analysis fails with, or null to make it succeed.
  Object? endFail;

  /// What accepting the analysis fails with, or null to make it succeed.
  Object? acceptFail;

  Future<void> _through() async => gate?.future;

  @override
  Future<AnalysisMade> makeAnalysis(String project, List<String> stories, Map<String, String> seen) =>
      throw UnimplementedError();

  @override
  Future<Analysis> readAnalysis(String project, String analysis) async => fresh ?? live.value!;

  @override
  ValueListenable<Analysis?> watchAnalysis(String project, String analysis) => live;

  @override
  final open = OpenAnalyses();

  @override
  Future<void> startAnalysis(String project, String analysis) async {
    calls.add('start $analysis');
    await _through();
  }

  @override
  Future<Analysis> answerPoint(String project, String analysis, String point, String answer, {String? reason}) async {
    calls.add('answer $point ${answer.toLowerCase()}${reason == null ? '' : ' $reason'}');
    await _through();
    return live.value!;
  }

  @override
  Future<AnalysisAnswered> answerQuestions(
    String project,
    String analysis,
    List<AnalysisQuestionAnswer> answers,
  ) async {
    calls.add(
      'questions ${answers.map((answer) => '${answer.question}:${answer.choice ?? ''}:${answer.words ?? ''}').join(' ')}',
    );
    await _through();
    if (questionsFail case final failure?) throw failure;
    if (afterQuestions case final after?) live.value = after;
    return AnalysisAnswered(analysis: live.value!, answeredAlready: answeredAlready);
  }

  @override
  Future<Analysis> acceptAll(String project, String analysis) async {
    calls.add('accept-all');
    return live.value!;
  }

  @override
  Future<Analysis> acceptAnalysis(
    String project,
    String analysis, {
    required List<String> undecided,
    required List<String> changed,
  }) async {
    calls.add('accept');
    await _through();
    if (acceptFail case final failure?) throw failure;
    return live.value!;
  }

  @override
  Future<Analysis> endAnalysis(String project, String analysis) async {
    calls.add('end $analysis');
    await _through();
    if (endFail case final failure?) throw failure;
    return live.value = _analysis(state: AnalysisState.ended, stories: live.value!.stories);
  }

  @override
  Future<void> analyzeAgain(String project, String analysis) async {
    calls.add('again');
    await _through();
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
  String storyName(String story) => story;

  @override
  String? issueTitle(String issue) => 'Issue $issue';

  @override
  bool inAnalysis(String issue) => false;

  @override
  String refusedStartWords(TaskRefusal refusal) {
    refused = refusal;
    return 'The words of ${refusal.name}.';
  }

  /// The start refused last.
  late TaskRefusal refused;
}

/// A window that shows consoles and opens chats, recording each.
class _Window extends Fake implements PlanningConsole, PlanningConversation {
  final shown = <(String, String, String, String)>[];
  final closed = <(String, String, String)>[];

  /// Whether the window lists the machine asked for.
  bool lists = true;

  @override
  bool get canShowConsole => true;

  @override
  void showConsole({required String provider, required String project, required String task, required String agent}) {
    if (!lists) throw PlanningRefusal('NoMachine', const {}, 'This window does not list the machine "$provider".');
    shown.add((provider, project, task, agent));
  }

  @override
  void closeConsole({required String provider, required String project, required String task}) =>
      closed.add((provider, project, task));

  @override
  Future<void> openConversation({
    required String provider,
    required String project,
    required String conversation,
  }) async {}
}

const _taskA = AnalysisTask(machine: 'here', project: 'porelo-planner', name: 'analysis-7f3a-a');
const _taskB = AnalysisTask(machine: 'here', project: 'porelo-planner', name: 'analysis-7f3a-b');

final _until = DateTime.utc(2026, 12, 21, 23);

Analysis _analysis({
  String state = AnalysisState.running,
  int? hours,
  List<AnalysisPoint>? points,
  List<AnalysisAgent>? agents,
  String? stoppedBy,
  int usage = 0,
  int revision = 1,
  List<AnalysisChange> changes = const [],
  List<AnalysisQuestion> questions = const [],
  String? standing,
  List<String> waiting = const [],
  List<String> stories = const ['o/s#545'],
  List<String> notAnalyzed = const [],
  bool endable = false,
}) => analysisOf(
  analysis: '7f3a',
  standing: standing,
  waiting: waiting,
  stories: stories,
  chat: 'analysis-7f3a',
  revision: revision,
  state: state,
  stoppedBy: stoppedBy,
  hours: hours,
  bound: 80000000,
  usage: usage,
  release: AnalysisRelease(
    stock: 'planner/analysis/7f3a',
    tasksWanted: 3,
    releaseRepositories: const [
      ReleaseRepository(repository: 'porelo-planner', wanted: 1),
      ReleaseRepository(repository: 'porelo-mcp', wanted: 1),
    ],
    wholeProject: true,
    until: _until.toIso8601String(),
  ),
  endable: endable,
  agents:
      agents ??
      [
        analysisAgent(
          name: 'Agent Planner',
          repositories: const ['porelo-planner'],
          live: AnalysisAgentLive.resultGiven,
          resultRevision: revision,
          task: _taskA,
        ),
        analysisAgent(
          name: 'Software architect',
          reviewer: true,
          live: AnalysisAgentLive.resultGiven,
          resultRevision: revision,
          task: _taskB,
        ),
      ],
  points:
      points ??
      [
        analysisPoint(
          key: 'p1',
          agent: 'Agent Planner',
          task: _taskA,
          kind: AnalysisPointKind.issue,
          standing: AnalysisPointStanding.open,
          issue: 'o/p#1',
          plan: 'the attach call goes through the adapter',
          size: 'L',
          estimate: 210,
        ),
        analysisPoint(
          key: 'p2',
          agent: 'Software architect',
          task: _taskB,
          kind: AnalysisPointKind.finding,
          standing: AnalysisPointStanding.accepted,
          issues: const ['o/p#1'],
          findingKind: 'SCOPE',
          text: 'The plan reads no size limit.',
        ),
      ],
  questions: questions,
  changes: changes,
  notAnalyzed: notAnalyzed,
);

final _blocking = analysisPoint(
  key: 'p3',
  agent: 'Software architect',
  task: _taskB,
  kind: AnalysisPointKind.finding,
  standing: AnalysisPointStanding.open,
  issues: const ['o/p#1'],
  findingKind: 'SCOPE',
  blocks: true,
  text: 'The plan reads no size limit.',
);

/// The accepted analysis of the first issue.
AnalysisPoint _accepted(String key) => analysisPoint(
  key: key,
  agent: 'Agent Planner',
  task: _taskA,
  kind: AnalysisPointKind.issue,
  standing: AnalysisPointStanding.accepted,
  issue: 'o/p#1',
  plan: 'the attach call goes through the adapter',
  size: 'L',
  estimate: 210,
);

Future<void> _show(
  WidgetTester tester,
  _Source source, {
  FakeKeyCertifier? certifier,
  Object? window,
  DateTime Function()? now,
  String? title,
  double width = 1280,
  String machine = 'here',
  _Board? board,
}) async {
  tester.view.physicalSize = Size(width, 1600);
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
            board: board ?? (title == null ? _Board() : _Board(title)),
            machine: machine,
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

const _taskMcp = AnalysisTask(machine: 'here', project: 'porelo-mcp', name: 'analysis-7f3a-c');

/// A question of Agent MCP about [issues], with two choices, the first recommended.
AnalysisQuestion _question(
  String key, {
  List<String> issues = const ['o/p#1'],
  String standing = AnalysisQuestionStanding.open,
  AnalysisQuestionAnswer? answer,
  String agent = 'Agent MCP',
  String? finding,
}) => AnalysisQuestion(
  key: key,
  agent: agent,
  finding: finding,
  task: _taskMcp,
  text: 'Question $key?',
  example: 'Example of $key.',
  issues: issues,
  choices: const [
    AnalysisChoice(id: 'no', text: 'No, refuse it', line: 'The agent is told the limit.', recommended: true),
    AnalysisChoice(id: 'yes', text: 'Yes, up to 50 MB', line: 'Larger logs fit.', recommended: false),
  ],
  standing: standing,
  answer: answer,
);

Future<void> _openQuestions(WidgetTester tester) async {
  await tester.tap(find.byKey(const Key('analysis-tab-questions')));
  await tester.pump();
}

Future<void> _tap(WidgetTester tester, String key) async {
  await tester.ensureVisible(find.byKey(Key(key)));
  await tester.tap(find.byKey(Key(key)));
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
    final release = call.release;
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

  // Harm: the planner knows that nobody analyzes an issue, and the person accepts the analysis unaware.
  testWidgets('the page names each issue nobody analyzes, and shows no box where there is none', (tester) async {
    List<String?> box() => [
      for (final text in tester.widgetList<Text>(
        find.descendant(of: find.byKey(const Key('analysis-not-analyzed')), matching: find.byType(Text)),
      ))
        text.data,
    ];
    final source = _Source(_analysis(state: AnalysisState.made, notAnalyzed: const ['o/p#8', 'o/p#9']));
    await _show(tester, source);
    expect(box(), [
      '2 issues of this story are not analyzed. No agent is given them, so they get no plan and keep their state.',
      'o/p#8  Issue o/p#8',
      'o/p#9  Issue o/p#9',
    ]);

    source.live.value = _analysis(stories: const ['o/s#545', 'o/s#546'], notAnalyzed: const ['o/p#8']);
    await tester.pump();
    expect(box(), [
      '1 issue of these stories is not analyzed. No agent is given it, so it gets no plan and keeps its state.',
      'o/p#8  Issue o/p#8',
    ]);

    source.live.value = _analysis();
    await tester.pump();
    expect(find.byKey(const Key('analysis-not-analyzed')), findsNothing);
  });

  testWidgets('the stop line by time names the hours the planner gave the analysis, none where it gave none', (
    tester,
  ) async {
    const kept = "every agent's task is stopped. Results, points and your answers are kept. Extend, or Analyze again.";
    final source = _Source(_analysis(state: AnalysisState.stopped, stoppedBy: AnalysisStoppedBy.time, hours: 1));
    await _show(tester, source);
    expect(find.text('Stopped at its end time (1 hour): $kept'), findsOneWidget);

    source.live.value = _analysis(state: AnalysisState.stopped, stoppedBy: AnalysisStoppedBy.time, hours: 3);
    await tester.pump();
    expect(find.text('Stopped at its end time (3 hours): $kept'), findsOneWidget);

    source.live.value = _analysis(state: AnalysisState.stopped, stoppedBy: AnalysisStoppedBy.time);
    await tester.pump();
    expect(find.text('Stopped at its end time: $kept'), findsOneWidget);
  });

  testWidgets('an analysis stopped for a usage nobody could read never says its bound was reached', (tester) async {
    // Harm: the model refused every request, and the person reads that millions of tokens were used.
    const kept = "every agent's task is stopped. Results, points and your answers are kept. Extend, or Analyze again.";
    final source = _Source(_analysis(state: AnalysisState.stopped, stoppedBy: AnalysisStoppedBy.usage));
    await _show(tester, source);
    expect(
      find.text(
        'Stopped because the tokens its agents used could not be read, as when the model refuses every request: $kept',
      ),
      findsOneWidget,
    );
    expect(find.textContaining('usage bound'), findsNothing);

    source.live.value = _analysis(state: AnalysisState.stopped, stoppedBy: AnalysisStoppedBy.usage, usage: 80000000);
    await tester.pump();
    expect(find.textContaining('Stopped at its usage bound (80 million tokens'), findsOneWidget);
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
    expect(certifier.calls.single.release.until, latest);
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
    final source = _Source(
      Analysis.fromJson({
        ..._analysis(points: [_blocking]).toJson(),
        'waiting': ['The finding p3 blocks.'],
        'standing': AnalysisStanding.question,
      }),
    );
    await _show(tester, source);

    expect(_enabled(tester, 'analysis-accept'), isFalse);
    expect(find.textContaining('Accept analysis waits for 1 blocking finding.'), findsOneWidget);

    source.live.value = _analysis(points: const []);
    await tester.pump();
    expect(_enabled(tester, 'analysis-accept'), isTrue);
  });

  // Harm: the person looks for what still blocks at a finding whose questions are all answered.
  testWidgets('a blocking finding counts as settled once all its questions are answered', (tester) async {
    AnalysisQuestion asked(String key, {required bool answered, String agent = 'Software architect'}) => _question(
      key,
      agent: agent,
      finding: 'p3',
      standing: answered ? AnalysisQuestionStanding.answered : AnalysisQuestionStanding.open,
    );
    final finding = AnalysisPoint.fromJson({..._blocking.toJson(), 'standing': AnalysisPointStanding.inDiscussion});
    final summary = find.byKey(const Key('analysis-group-summary o/p#1'));
    String line() => tester.widget<Text>(summary).textSpan!.toPlainText();

    final source = _Source(_analysis(points: [finding]));
    await _show(tester, source, window: Object());
    await _tap(tester, 'analysis-group o/p#1');
    void blocks(String why) {
      expect(line(), '1 point · 1 to decide · 1 blocking', reason: why);
      expect(find.text('1 to decide'), findsOneWidget, reason: why);
      expect(find.text('blocks'), findsOneWidget, reason: why);
      expect(find.text('In discussion · decide when ready'), findsOneWidget, reason: why);
      expect(find.byKey(Key('analysis-point-accept ${finding.key}')), findsOneWidget, reason: why);
      expect(find.byKey(Key('analysis-point-reject ${finding.key}')), findsOneWidget, reason: why);
    }

    blocks('no question carries it');
    source.live.value = _analysis(
      points: [finding],
      questions: [asked('q1', answered: true), asked('q2', answered: false)],
    );
    await tester.pump();
    blocks('one of its questions is open');
    source.live.value = _analysis(
      points: [finding],
      questions: [asked('q1', answered: true, agent: 'Agent Planner')],
    );
    await tester.pump();
    blocks("the question carries another agent's finding");

    source.live.value = _analysis(
      points: [finding],
      questions: [asked('q1', answered: true), asked('q2', answered: true)],
    );
    await tester.pump();
    expect(line(), '1 point · all decided');
    expect(find.text('0 to decide'), findsOneWidget);
    expect(find.text('blocks'), findsNothing);
    expect(find.text('In discussion · decide when ready'), findsNothing);
    for (final action in ['accept', 'reject', 'discuss']) {
      expect(find.byKey(Key('analysis-point-$action ${finding.key}')), findsNothing, reason: action);
    }
  });

  testWidgets('Extend sends the hours and tokens per issue entered, after certify', (tester) async {
    final now = DateTime.utc(2026, 12, 21, 20);
    final source = _Source(_analysis(state: AnalysisState.stopped, stoppedBy: AnalysisStoppedBy.time));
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
      points: [
        analysisPoint(
          key: 'p1',
          agent: 'Agent Planner',
          kind: AnalysisPointKind.issue,
          standing: AnalysisPointStanding.accepted,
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
    expect(window.shown, [('planner', 'porelo-planner', 'analysis-7f3a-a', 'Agent Planner')]);
  });

  // Harm: the person presses Open task, nothing happens, and nothing says why.
  testWidgets("a console on a machine the window does not list says so on the page", (tester) async {
    final source = _Source(_analysis());
    final window = _Window()..lists = false;
    await _show(tester, source, window: window);
    await _tap(tester, 'analysis-tab-agents');
    await _tap(tester, 'analysis-agent Agent Planner');

    await _tap(tester, 'analysis-open-task Agent Planner');

    expect(find.byKey(const Key('analysis-problem')), findsOneWidget);
    expect(window.shown, isEmpty);
  });

  // Harm: an agent that works without a gate reads as fully protected, or one that never started as weaker.
  testWidgets("an agent's task says what protection it lacks, and one without a task says nothing", (tester) async {
    final source = _Source(
      _analysis(
        agents: [
          analysisAgent(
            name: 'Agent Planner',
            live: AnalysisAgentLive.resultGiven,
            resultRevision: 1,
            task: _taskB,
            weaker: true,
            runtime: 'microsandbox',
            lacks: const ['gate'],
          ),
          analysisAgent(name: 'Software architect', reviewer: true, live: AnalysisAgentLive.ended, resultRevision: 0),
        ],
      ),
    );
    await _show(tester, source);
    await _tap(tester, 'analysis-tab-agents');
    await _tap(tester, 'analysis-agent Agent Planner');
    await _tap(tester, 'analysis-agent Software architect');

    expect(
      find.text("Weaker protection under microsandbox: A task's work cannot be held at the git gate for a person."),
      findsOneWidget,
    );
    expect(find.byKey(const Key('analysis-agent-weaker Software architect')), findsNothing);
  });

  testWidgets('an agent reported ended closes the console of its task alone', (tester) async {
    final source = _Source(_analysis());
    final window = _Window();
    await _show(tester, source, window: window);

    final before = source.live.value!;
    source.live.value = _analysis(
      state: AnalysisState.stopped,
      agents: [
        before.agents.first,
        analysisAgent(
          name: 'Software architect',
          reviewer: true,
          live: AnalysisAgentLive.ended,
          resultRevision: 1,
          task: _taskB,
        ),
      ],
    );
    await tester.pump();

    expect(window.closed, [('planner', 'porelo-planner', 'analysis-7f3a-b')]);

    // Told again, the agent that ended before closes nothing more.
    source.live.value = _analysis(state: AnalysisState.stopped, agents: source.live.value!.agents);
    await tester.pump();
    expect(window.closed, hasLength(1));
  });

  // Harm: the page does not say which agent is gone, or closes what the person is reading of it.
  testWidgets('an agent whose task ended by itself is named, and its console stays until it is replaced', (
    tester,
  ) async {
    final source = _Source(_analysis());
    final window = _Window();
    await _show(tester, source, window: window);
    AnalysisAgent architect(String live, AnalysisTask task) =>
        analysisAgent(name: 'Software architect', reviewer: true, live: live, resultRevision: 0, task: task);
    final lane = source.live.value!.agents.first;

    source.live.value = _analysis(
      standing: AnalysisStanding.stopped,
      agents: [lane, architect(AnalysisAgentLive.ended, _taskB)],
      waiting: const [
        'Agent Planner has no result to revision 1.',
        'The task of Software architect ended without a finished result.',
      ],
    );
    await tester.pump();

    expect(
      tester.widget<Text>(find.byKey(const Key('analysis-why'))).data,
      'Accept analysis waits for Software architect, whose task ended without a finished result, the finished result of '
      'Agent Planner to revision 1. Points not decided until then are accepted with it.',
    );
    expect(
      find.descendant(
        of: find.byKey(const Key('analysis-stopped')),
        matching: find.text(
          'The task of Software architect ended without a finished result. Analyze again starts every agent anew; '
          'your answers are kept.',
        ),
      ),
      findsOneWidget,
    );
    expect(find.text('Stopped'), findsOneWidget);
    expect(find.byKey(const Key('analysis-extend')), findsNothing);
    await _tap(tester, 'analysis-tab-agents');
    await _tap(tester, 'analysis-agent Software architect');
    expect(find.text('Ended'), findsOneWidget);
    expect(find.text('no result yet · its task ended without a finished result'), findsOneWidget);

    // Harm: the page says the agent was told of a refusal, though its task had ended.
    source.live.value = _analysis(
      standing: AnalysisStanding.stopped,
      agents: [
        lane,
        analysisAgent(
          name: 'Software architect',
          reviewer: true,
          live: AnalysisAgentLive.ended,
          resultRevision: 0,
          task: _taskB,
          refused: const ['issues[0].id: It is missing.'],
        ),
      ],
      waiting: const ['The task of Software architect ended without a finished result.'],
    );
    await tester.pump();
    expect(find.text('its newest result was refused:'), findsOneWidget);
    expect(find.textContaining('it was told why'), findsNothing);
    expect(window.closed, isEmpty);

    source.live.value = _analysis(
      agents: [
        lane,
        architect(
          AnalysisAgentLive.running,
          const AnalysisTask(machine: 'here', project: 'porelo-planner', name: 'analysis-7f3a-c'),
        ),
      ],
    );
    await tester.pump();
    expect(window.closed, [('planner', 'porelo-planner', 'analysis-7f3a-b')]);
    expect(find.byKey(const Key('analysis-stopped')), findsNothing);
  });

  // Harm: after Analyze again in another window the person types to a task that is stopped.
  testWidgets('an agent with another task than before, or gone, closes the console of its old task', (tester) async {
    final source = _Source(_analysis());
    final window = _Window();
    await _show(tester, source, window: window);

    source.live.value = _analysis(
      agents: [
        analysisAgent(
          name: 'Agent Planner',
          repositories: const ['porelo-planner'],
          live: AnalysisAgentLive.running,
          resultRevision: 1,
          task: const AnalysisTask(machine: 'here', project: 'porelo-planner', name: 'analysis-7f3a-c'),
        ),
        source.live.value!.agents.last,
      ],
    );
    await tester.pump();
    expect(window.closed, [('planner', 'porelo-planner', 'analysis-7f3a-a')]);

    source.live.value = _analysis(agents: [source.live.value!.agents.first]);
    await tester.pump();
    expect(window.closed, hasLength(2));
    expect(window.closed.last, ('planner', 'porelo-planner', 'analysis-7f3a-b'));
  });

  // Harm: a word a later planner adds is taken for one this screen knows, and the person answers what it means wrongly.
  testWidgets('a state, a kind or a standing the screen does not know is shown as its word, with nothing to press', (
    tester,
  ) async {
    AnalysisPoint point(String key, {required String kind, required String standing}) =>
        analysisPoint(key: key, agent: 'Agent Planner', kind: kind, standing: standing, issue: 'o/p#1', text: 'Words.');
    final source = _Source(
      _analysis(
        points: [
          point('p1', kind: 'LATER_KIND', standing: AnalysisPointStanding.open),
          point('p2', kind: AnalysisPointKind.proposal, standing: 'LATER_STANDING'),
        ],
        questions: [_question('q1', standing: 'LATER_ASKED')],
      ),
    );
    await _show(tester, source, window: _Window(), certifier: FakeKeyCertifier());
    await _tap(tester, 'analysis-group o/p#1');
    expect(find.text('LATER_KIND'), findsOneWidget);
    expect(find.byKey(const Key('analysis-point-accept p1')), findsNothing);
    expect(find.text('LATER_STANDING'), findsOneWidget);
    expect(find.byKey(const Key('analysis-point-accept p2')), findsNothing);
    await _openQuestions(tester);
    expect(find.text('asked by Agent MCP · LATER_ASKED'), findsOneWidget);
    expect(tester.widget<InkWell>(find.byKey(const Key('analysis-question-choice q1 no'))).onTap, isNull);
    expect(find.byKey(const Key('analysis-question-discuss q1')), findsNothing);

    source.live.value = _analysis(state: 'LATER_STATE');
    await tester.pump();
    expect(find.text('LATER_STATE'), findsOneWidget);
    for (final key in ['again', 'chat', 'accept', 'start', 'extend']) {
      expect(find.byKey(Key('analysis-$key')), findsNothing, reason: key);
    }
  });

  testWidgets('an asking agent waits for you, and the agent counts carry no tooltip', (tester) async {
    final before = _analysis();
    final source = _Source(
      _analysis(
        agents: [
          before.agents.first,
          analysisAgent(
            name: 'Software architect',
            reviewer: true,
            live: AnalysisAgentLive.asking,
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

  testWidgets('a refused acceptance names each issue the board refused, until the next step', (tester) async {
    // Harm: the person reads that the analysis cannot be accepted and nowhere which issue holds it, so every further
    // Accept fails the same way.
    const refused = 'The analysis cannot be accepted: the board refuses what it would write. Nothing is written.';
    const reasons = [
      'o/p#1: TextDated: A line the write adds or changes carries a date. Plan line 2: By 2026-12-24.',
      'o/p#2: EditNotAllowed: The size is not one the board knows. (Size)',
    ];
    final source = _Source(_analysis(points: [_accepted('p1')]))
      ..acceptFail = const PlanningRefusal('AnalysisRefused', {'code': 'NOT_ACCEPTABLE', 'reasons': reasons}, refused);
    await _show(tester, source);
    await _tap(tester, 'analysis-accept');
    expect(find.text(refused), findsOneWidget);
    for (final reason in reasons) {
      expect(find.text(reason), findsOneWidget);
    }

    source.acceptFail = const PlanningRefusal('AnalysisRefused', {'code': 'ACCEPTED'}, 'The analysis was accepted.');
    await _tap(tester, 'analysis-accept');
    expect(find.text('The analysis was accepted.'), findsOneWidget);
    expect(find.byKey(const Key('analysis-problem-reasons')), findsNothing, reason: 'this refusal names none');
  });

  testWidgets('a start Porelo refused is said in words, never by its name', (tester) async {
    // Harm: the person reads that the agents did not start and not what to do about it.
    const refusal = TaskRefusal(name: 'SignInNeeded', parameters: {'agent': 'claude'}, detail: '');
    final source = _Source(_analysis(points: [_accepted('p1')]))
      ..acceptFail = const PlanningRefusal('AnalysisStartRefused', {'refusal': refusal}, 'SignInNeeded: refused');
    await _show(tester, source);
    await _tap(tester, 'analysis-accept');
    expect(find.text('The words of SignInNeeded.'), findsOneWidget);
    expect(find.textContaining('SignInNeeded: refused'), findsNothing);
  });

  testWidgets('a start that ended with an output says its last line and shows the whole output below', (tester) async {
    // Harm: the person gets every line in one, with the line ends as two characters, and finds no reason in it.
    const refusal = TaskRefusal(
      name: 'StartFailed',
      parameters: {'exitCode': '1'},
      detail: 'Making the task\r\n\r\nPulling the image\nThe image was not found.\n',
    );
    final source = _Source(_analysis(points: [_accepted('p1')]))
      ..acceptFail = const PlanningRefusal('AnalysisStartRefused', {'refusal': refusal}, 'StartFailed');
    final board = _Board();
    await _show(tester, source, board: board);
    await _tap(tester, 'analysis-accept');
    expect(board.refused.detail, 'The image was not found.');
    expect(find.text('The words of StartFailed.'), findsOneWidget);
    expect(find.text('Making the task\nPulling the image\nThe image was not found.'), findsOneWidget);
  });

  testWidgets('an accepted issue analysis can still be rejected, and no other accepted point', (tester) async {
    // Harm: the one issue the board refuses holds the whole analysis, or the person presses what the planner refuses.
    final points = [
      _accepted('p1'),
      analysisPoint(
        key: 'p2',
        agent: 'Software architect',
        kind: AnalysisPointKind.finding,
        standing: AnalysisPointStanding.accepted,
        issues: const ['o/p#1'],
        text: 'The plan reads no size limit.',
      ),
      analysisPoint(
        key: 'p3',
        agent: 'Agent Planner',
        kind: AnalysisPointKind.proposal,
        standing: AnalysisPointStanding.accepted,
        issue: 'o/p#1',
      ),
    ];
    final source = _Source(_analysis(points: points));
    await _show(tester, source);
    await _tap(tester, 'analysis-group o/p#1');
    expect(find.byKey(const Key('analysis-point-reject p2')), findsNothing);
    expect(find.byKey(const Key('analysis-point-reject p3')), findsNothing);
    expect(find.byKey(const Key('analysis-point-accept p1')), findsNothing, reason: 'it is accepted already');
    await _tap(tester, 'analysis-point-reject p1');
    await tester.enterText(find.byKey(const Key('analysis-reject-reason p1')), 'its plan carries a date');
    await tester.pump();
    await _tap(tester, 'analysis-reject-confirm p1');
    expect(source.calls, ['answer p1 reject its plan carries a date']);

    source.live.value = _analysis(points: points, state: AnalysisState.accepted);
    await tester.pump();
    expect(find.byKey(const Key('analysis-point-reject p1')), findsNothing, reason: 'the analysis takes no more');
  });

  testWidgets('a block refused for a date names the question and the line', (tester) async {
    // Harm: the person reads that some line carries a date and looks for it through every answer of the block.
    final source = _Source(_analysis(questions: [_question('q1'), _question('q2')]))
      ..questionsFail = const PlanningRefusal('TextDated', {
        'item': 'q2',
        'part': 'answer',
        'line': 2,
        'text': 'By 2026-12-24.',
      }, 'A line the write adds or changes carries a date.');
    await _show(tester, source);
    await _openQuestions(tester);
    await _tap(tester, 'analysis-question-choice q1 no');
    await _tap(tester, 'analysis-question-bullet submit');
    await _tap(tester, 'analysis-question-submit');
    expect(find.text('A line the write adds or changes carries a date.'), findsOneWidget);
    expect(find.text('The question "Question q2?", line 2 of its answer: By 2026-12-24.'), findsOneWidget);
  });

  test('a question is read with its asking agent, example, choices, standing and answer', () {
    final json = wholeAnalysis({
      'analysis': '7f3a',
      'stories': ['o/s#545'],
      'chat': 'analysis-7f3a',
      'revision': 1,
      'state': 'RUNNING',
      'bound': 1,
      'release': {
        'stock': 'planner/analysis/7f3a',
        'tasksWanted': 1,
        'releaseRepositories': [
          {'repository': 'porelo-mcp', 'wanted': 1},
        ],
        'wholeProject': false,
        'until': '2026-12-21T23:00:00Z',
      },
      'agents': <Object>[],
      'points': <Object>[],
      'between': <Object>[],
      'changes': <Object>[],
      'questions': [
        {
          'key': 'q1',
          'agent': 'Agent MCP',
          'task': {'machine': 'here', 'project': 'porelo-mcp', 'name': 'analysis-7f3a-c'},
          'text': 'May an agent attach a file larger than 10 MB?',
          'example': 'A 40 MB log.',
          'issues': ['o/p#1'],
          'choices': [
            {'id': 'no', 'text': 'No', 'line': 'Refused.', 'recommended': true},
            {'id': 'yes', 'text': 'Yes', 'line': '', 'recommended': false},
          ],
          'standing': 'ANSWERED',
          'answer': {'question': 'q1', 'choice': 'no', 'words': 'Logs as text.'},
        },
      ],
    });

    final question = Analysis.fromJson(json).questions.single;
    expect(question.agent, 'Agent MCP');
    expect(question.task!.toJson(), _taskMcp.toJson());
    expect(question.example, 'A 40 MB log.');
    expect(question.issues, ['o/p#1']);
    expect([for (final choice in question.choices) (choice.id, choice.recommended)], [('no', true), ('yes', false)]);
    expect(question.standing, AnalysisQuestionStanding.answered);
    expect(question.open, isFalse);
    expect(question.answer!.toJson(), {'question': 'q1', 'choice': 'no', 'words': 'Logs as text.'});
  });

  test("the blocks hold at most four questions of one issue in the board's order, then those of several issues", () {
    final questions = [
      _question('a', issues: ['o/p#2']),
      _question('b', issues: ['o/p#2']),
      _question('x', issues: ['o/p#1', 'o/p#2']),
      _question('c', issues: ['o/p#2']),
      _question('d', issues: ['o/p#2']),
      _question('e', issues: ['o/p#2']),
      _question('f', issues: ['o/p#1']),
      _question('y', issues: const []),
    ];

    final blocks = analysisQuestionBlocks(questions, const ['o/p#1', 'o/p#2']);

    expect(
      [for (final block in blocks) (block.group, block.questions.map((question) => question.key).join())],
      [('o/p#1', 'f'), ('o/p#2', 'abcd'), ('o/p#2', 'e'), (analysisAcross, 'xy')],
    );
  });

  testWidgets('a question shows who asks, its example, its choices with the recommended one marked and its tab count', (
    tester,
  ) async {
    await _show(
      tester,
      _Source(
        _analysis(
          questions: [
            _question('q1'),
            _question('q2'),
            _question('q3', standing: AnalysisQuestionStanding.answered),
          ],
        ),
      ),
    );
    final tab = find.byKey(const Key('analysis-tab-questions'));
    expect(find.descendant(of: tab, matching: find.text('2')), findsOneWidget);
    await _openQuestions(tester);

    expect(find.text('Block 1 of 1'), findsOneWidget);
    expect(find.text('o/p#1 Issue o/p#1'), findsOneWidget);
    expect(find.text('1 of 3 answered'), findsOneWidget);
    expect(find.text('asked by Agent MCP'), findsOneWidget);
    expect(find.text('Question q1?'), findsOneWidget);
    expect(find.text('Example: Example of q1.'), findsOneWidget);
    expect(find.text('No, refuse it (Recommended)'), findsOneWidget);
    expect(find.text('Yes, up to 50 MB'), findsOneWidget);
    expect(find.text('Or in your own words, also as an addition to your choice'), findsOneWidget);
    expect(_enabled(tester, 'analysis-question-back'), isFalse);
  });

  testWidgets(
    'Submit sends only the block\'s answered questions, a choice with words beside it, and leaves the rest open',
    (tester) async {
      final source = _Source(
        _analysis(questions: [_question('q1'), _question('q2'), _question('q3'), _question('q4')]),
      );
      await _show(tester, source);
      await _openQuestions(tester);

      await _tap(tester, 'analysis-question-choice q1 no');
      await tester.enterText(find.byKey(const Key('analysis-question-words q1')), '  Logs only as text.  ');
      await _tap(tester, 'analysis-question-next');
      await _tap(tester, 'analysis-question-next');
      await tester.enterText(find.byKey(const Key('analysis-question-words q3')), 'Name it in the text.');
      await _tap(tester, 'analysis-question-next');
      await _tap(tester, 'analysis-question-next');

      expect(find.text('Your answers in this block'), findsOneWidget);
      expect(find.text('No, refuse it, and: Logs only as text.'), findsOneWidget);
      expect(find.text('Name it in the text.'), findsOneWidget);
      expect(find.text('not answered: asked again later'), findsNWidgets(2));
      expect(source.calls, isEmpty);
      await _tap(tester, 'analysis-question-submit');

      expect(source.calls, ['questions q1:no:Logs only as text. q3::Name it in the text.']);
    },
  );

  testWidgets('Change in the review goes back to its question with its answer kept', (tester) async {
    final source = _Source(_analysis(questions: [_question('q1'), _question('q2')]));
    await _show(tester, source);
    await _openQuestions(tester);
    await _tap(tester, 'analysis-question-choice q1 yes');
    await _tap(tester, 'analysis-question-bullet submit');

    await _tap(tester, 'analysis-question-change q1');
    expect(find.text('Question q1?'), findsOneWidget);
    await _tap(tester, 'analysis-question-choice q1 no');
    await _tap(tester, 'analysis-question-bullet submit');
    await _tap(tester, 'analysis-question-submit');

    expect(source.calls, ['questions q1:no:']);
  });

  testWidgets('after Submit the next open block follows, and the list says what stays open once all are through', (
    tester,
  ) async {
    final source = _Source(
      _analysis(
        questions: [
          for (final key in ['q1', 'q2', 'q3', 'q4', 'q5']) _question(key),
          _question('q6', issues: ['o/p#2'], standing: AnalysisQuestionStanding.answered),
          _question('q7', issues: ['o/p#1', 'o/p#2']),
        ],
      ),
    );
    await _show(tester, source);
    await _openQuestions(tester);
    expect(find.text('Block 1 of 4'), findsOneWidget);

    await _tap(tester, 'analysis-question-choice q1 no');
    await _tap(tester, 'analysis-question-bullet submit');
    await _tap(tester, 'analysis-question-submit');
    expect(find.text('Block 2 of 4'), findsOneWidget);

    await _tap(tester, 'analysis-question-bullet submit');
    await _tap(tester, 'analysis-question-submit');
    expect(find.text('Block 4 of 4'), findsOneWidget);
    expect(find.text(analysisAcross), findsOneWidget);

    await _tap(tester, 'analysis-question-bullet submit');
    await _tap(tester, 'analysis-question-submit');

    expect(source.calls, ['questions q1:no:']);
    expect(find.text('The blocks are through; 6 questions are still open.'), findsOneWidget);
    expect(find.byKey(const Key('analysis-question-open 3')), findsOneWidget);
    await _tap(tester, 'analysis-question-open 2');
    expect(find.text('Block 2 of 4'), findsOneWidget);
  });

  testWidgets('a question added before the one the person is on keeps it shown, under the block that now holds it', (
    tester,
  ) async {
    final questions = [
      for (final key in ['q1', 'q2', 'q3', 'q4']) _question(key),
    ];
    final source = _Source(_analysis(questions: questions));
    await _show(tester, source);
    await _openQuestions(tester);
    await _tap(tester, 'analysis-question-bullet 4');
    await tester.enterText(find.byKey(const Key('analysis-question-words q4')), 'Half an ans');

    source.live.value = _analysis(questions: [_question('q0'), ...questions]);
    await tester.pump();

    expect(find.text('Question q4?'), findsOneWidget, reason: 'the person was on q4');
    expect(find.text('Half an ans'), findsOneWidget, reason: 'the words were written to q4');
    expect(find.text('Block 2 of 2'), findsOneWidget, reason: 'four questions stand before q4 now');
  });

  testWidgets('a question added after the one the person is on changes nothing', (tester) async {
    final questions = [
      for (final key in ['q1', 'q2', 'q3']) _question(key),
    ];
    final source = _Source(_analysis(questions: questions));
    await _show(tester, source);
    await _openQuestions(tester);
    await _tap(tester, 'analysis-question-bullet 2');

    source.live.value = _analysis(questions: [...questions, _question('q4')]);
    await tester.pump();

    expect(find.text('Question q2?'), findsOneWidget, reason: 'the person was on q2');
    expect(find.text('Block 1 of 1'), findsOneWidget, reason: 'the block had room for q4');
  });

  testWidgets('a passed block stays passed when a question is added, and only the block that gains it opens again', (
    tester,
  ) async {
    final questions = [
      for (final key in ['q1', 'q2', 'q3', 'q4', 'q5', 'q6', 'q7', 'q8']) _question(key),
      _question('q9', issues: ['o/p#2']),
    ];
    final source = _Source(_analysis(questions: questions));
    await _show(tester, source);
    await _openQuestions(tester);
    Future<void> pass() async {
      await _tap(tester, 'analysis-question-bullet submit');
      await _tap(tester, 'analysis-question-submit');
    }

    await pass();
    await pass();
    expect(find.text('Question q9?'), findsOneWidget, reason: 'the first two blocks are passed');

    source.live.value = _analysis(questions: [_question('q0'), ...questions]);
    await tester.pump();
    await pass();
    expect(find.text('Question q0?'), findsOneWidget, reason: 'the first block gained q0');

    await pass();
    expect(
      find.text('The blocks are through; 10 questions are still open.'),
      findsOneWidget,
      reason: 'every question of the other blocks was passed before',
    );

    source.live.value = _analysis(
      questions: [
        _question('q0'),
        ...questions,
        _question('q10', issues: ['o/p#2']),
      ],
    );
    await tester.pump();
    expect(find.text('Question q10?'), findsOneWidget, reason: 'the last block gained q10');
  });

  testWidgets('the review stays the review when a question is added', (tester) async {
    final questions = [
      for (final key in ['q1', 'q2', 'q3']) _question(key),
    ];
    final source = _Source(_analysis(questions: questions));
    await _show(tester, source);
    await _openQuestions(tester);
    await _tap(tester, 'analysis-question-choice q1 no');
    await _tap(tester, 'analysis-question-bullet submit');

    source.live.value = _analysis(questions: [_question('q0'), ...questions]);
    await tester.pump();

    expect(find.text('Your answers in this block'), findsOneWidget, reason: 'the person was at the review');
    await _tap(tester, 'analysis-question-submit');
    expect(source.calls, ['questions q1:no:'], reason: 'the answer given is sent as reviewed');
  });

  // Harm: the person takes an answer for sent that was not, and the agent waits for it.
  testWidgets('an answer given and not sent is told so until it is sent', (tester) async {
    final source = _Source(_analysis(questions: [_question('q1')]));
    await _show(tester, source);
    await _openQuestions(tester);

    await _tap(tester, 'analysis-question-choice q1 no');
    expect(find.text('1 of 1 answered, not sent yet'), findsOneWidget);

    source.afterQuestions = _analysis(
      questions: [
        _question(
          'q1',
          standing: AnalysisQuestionStanding.answered,
          answer: const AnalysisQuestionAnswer(question: 'q1', choice: 'no'),
        ),
      ],
    );
    await _tap(tester, 'analysis-question-bullet submit');
    await _tap(tester, 'analysis-question-submit');
    await _tap(tester, 'analysis-question-open 1');
    expect(find.text('1 of 1 answered'), findsOneWidget);
    expect(find.textContaining('not sent yet'), findsNothing);
  });

  testWidgets("Discuss in console answers DISCUSS and shows the asking agent's console", (tester) async {
    final source = _Source(_analysis(questions: [_question('q1')]));
    final window = _Window();
    await _show(tester, source, window: window);
    await _openQuestions(tester);

    await _tap(tester, 'analysis-question-discuss q1');

    expect(source.calls, ['answer q1 discuss']);
    expect(window.shown, [('planner', 'porelo-mcp', 'analysis-7f3a-c', 'Agent MCP')]);
  });

  testWidgets('a question answered on the planner shows its answer, is not changed and is not sent again', (
    tester,
  ) async {
    final source = _Source(
      _analysis(
        questions: [
          _question(
            'q1',
            standing: AnalysisQuestionStanding.answered,
            answer: const AnalysisQuestionAnswer(question: 'q1', choice: 'yes'),
          ),
          _question('q2'),
        ],
      ),
    );
    await _show(tester, source);
    await _openQuestions(tester);

    expect(find.text('Question q2?'), findsOneWidget);
    await _tap(tester, 'analysis-question-choice q2 no');
    await _tap(tester, 'analysis-question-bullet submit');
    expect(find.text('Yes, up to 50 MB'), findsOneWidget);
    expect(find.byKey(const Key('analysis-question-change q1')), findsNothing);
    await _tap(tester, 'analysis-question-submit');

    expect(source.calls, ['questions q2:no:']);
  });

  testWidgets('the sub line says an analysis without a plan sets no order and no Release', (tester) async {
    await _show(tester, _Source(_analysis()));

    expect(find.text('1 story · 2 issues · no plan, so no order and no Release · chat analysis-7f3a'), findsOneWidget);
  });

  testWidgets("a point's Accept and Reject sit right under its plan line, as drawn", (tester) async {
    await _show(tester, _Source(_analysis()));
    await tester.tap(find.byKey(const Key('analysis-group o/p#1')));
    await tester.pump();

    final plan = tester.getBottomLeft(find.textContaining('the attach call goes through the adapter'));
    final accept = tester.getTopLeft(
      find.descendant(of: find.byKey(const Key('analysis-point-accept p1')), matching: find.text('Accept')),
    );
    // The design: 4 between the lines, then a row of 26 around a 13 high label.
    expect(accept.dy - plan.dy, lessThanOrEqualTo(4 + (26 - 13) / 2 + 1));
  });

  testWidgets('Open chat shows the two bubbles the design draws', (tester) async {
    await _show(tester, _Source(_analysis()), window: _Window());

    final chat = find.byKey(const Key('analysis-chat'));
    expect(find.descendant(of: chat, matching: find.byIcon(Icons.forum_outlined)), findsOneWidget);
  });

  testWidgets('below 640 wide the state stands beside a title that leaves room for it', (tester) async {
    // The test font draws each glyph as wide as it is high, so only a bare title leaves the state room beside it.
    await _show(tester, _Source(_analysis()), title: '', width: 639);

    final chip = tester.getCenter(find.byKey(const Key('analysis-state')));
    final title = tester.getCenter(find.text('Analysis of o/s#545'));
    expect((chip.dy - title.dy).abs(), lessThan(8));
    expect(chip.dx, greaterThan(title.dx));
  });

  testWidgets('Start and Analyze again release until the end of a read made right before certify', (tester) async {
    final later = DateTime.utc(2026, 12, 22, 4);
    final certifier = FakeKeyCertifier()..latestEnd = DateTime.utc(2026, 12, 25);
    final made = _Source(_analysis(state: AnalysisState.made));
    made.fresh = analysisUntil(_analysis(state: AnalysisState.made), later);
    await _show(tester, made, certifier: certifier);
    await _tap(tester, 'analysis-start');
    expect(certifier.calls.single.until, later);
    expect(certifier.calls.single.release.until, later);

    final stopped = _Source(_analysis(state: AnalysisState.stopped, stoppedBy: AnalysisStoppedBy.time));
    stopped.fresh = analysisUntil(_analysis(state: AnalysisState.stopped, stoppedBy: AnalysisStoppedBy.time), later);
    final again = FakeKeyCertifier()..latestEnd = DateTime.utc(2026, 12, 25);
    await tester.pumpWidget(const SizedBox());
    await _show(tester, stopped, certifier: again);
    await _tap(tester, 'analysis-again');
    expect(again.calls.single.until, later);
    expect(stopped.calls, ['again']);
  });

  testWidgets('a stopped analysis offers no Discuss in console, for points or questions', (tester) async {
    final source = _Source(
      _analysis(state: AnalysisState.stopped, stoppedBy: AnalysisStoppedBy.time, questions: [_question('q1')]),
    );
    await _show(tester, source, window: _Window());
    await _tap(tester, 'analysis-group o/p#1');
    expect(find.byKey(const Key('analysis-point-discuss p1')), findsNothing);

    await _openQuestions(tester);
    expect(find.byKey(const Key('analysis-question-discuss q1')), findsNothing);
  });

  testWidgets('Analyze again has the line above it that says what it releases', (tester) async {
    await _show(tester, _Source(_analysis()), certifier: FakeKeyCertifier());

    expect(
      find.text('Analyzing again releases keys for 2 agents in porelo-mcp and porelo-planner until the analysis ends.'),
      findsOneWidget,
    );
  });

  testWidgets('Discuss shows no console once the view is gone', (tester) async {
    final source = _Source(_analysis())..gate = Completer<void>();
    final window = _Window();
    await _show(tester, source, window: window);
    await _tap(tester, 'analysis-group o/p#1');
    await tester.tap(find.byKey(const Key('analysis-point-discuss p1')));

    await tester.pumpWidget(const SizedBox());
    source.gate!.complete();
    await tester.pump();

    expect(source.calls, ['answer p1 discuss']);
    expect(window.shown, isEmpty);
  });

  testWidgets('the reason takes at most 2000 UTF-16 code units, as the contract counts', (tester) async {
    await _show(tester, _Source(_analysis()));
    await _tap(tester, 'analysis-group o/p#1');
    await _tap(tester, 'analysis-point-reject p1');

    await tester.enterText(find.byKey(const Key('analysis-reject-reason p1')), '${'a' * 1999}\u{1F600}');
    await tester.pump();

    final field = tester.widget<TextField>(find.byKey(const Key('analysis-reject-reason p1')));
    expect(field.controller!.text, 'a' * 1999);
  });

  testWidgets('own words take at most 4000 UTF-16 code units, and longer ones are not sent', (tester) async {
    final source = _Source(_analysis(questions: [_question('q1')]));
    await _show(tester, source);
    await _openQuestions(tester);

    await tester.enterText(find.byKey(const Key('analysis-question-words q1')), '${'a' * 3999}\u{1F600}');
    await tester.pump();
    final field = tester.widget<TextField>(find.byKey(const Key('analysis-question-words q1')));
    expect(field.controller!.text, 'a' * 3999);

    field.controller!.text = 'a' * 4001;
    await tester.pump();
    await _tap(tester, 'analysis-question-bullet submit');
    await _tap(tester, 'analysis-question-submit');

    expect(source.calls, isEmpty);
    expect(find.byKey(const Key('analysis-problem')), findsOneWidget);
    expect(find.text('Your answers in this block'), findsOneWidget);
  });

  testWidgets('Extend takes no more tokens per issue than the contract holds', (tester) async {
    final source = _Source(_analysis(state: AnalysisState.stopped, stoppedBy: AnalysisStoppedBy.time));
    final certifier = FakeKeyCertifier()..latestEnd = DateTime.utc(2026, 12, 25);
    await _show(tester, source, certifier: certifier);
    await _tap(tester, 'analysis-extend');
    await tester.enterText(
      find.descendant(of: find.byKey(const Key('analysis-extend-tokens')), matching: find.byType(TextField)),
      '9223372036855',
    );
    await tester.pump();

    expect(_enabled(tester, 'analysis-extend-go'), isFalse);
    expect(source.calls, isEmpty);
    expect(certifier.calls, isEmpty);
  });

  testWidgets('own words given in the console show in the question once it is answered', (tester) async {
    final source = _Source(_analysis(questions: [_question('q1'), _question('q2')]));
    await _show(tester, source);
    await _openQuestions(tester);

    source.live.value = _analysis(
      questions: [
        _question(
          'q1',
          standing: AnalysisQuestionStanding.answered,
          answer: const AnalysisQuestionAnswer(question: 'q1', words: 'Said in the console.'),
        ),
        _question('q2'),
      ],
    );
    await tester.pump();
    await _tap(tester, 'analysis-question-bullet 1');

    final field = tester.widget<TextField>(find.byKey(const Key('analysis-question-words q1')));
    expect(field.controller!.text, 'Said in the console.');
  });

  testWidgets('Analyze again closes the consoles of the agents it replaces', (tester) async {
    final source = _Source(_analysis());
    final window = _Window();
    await _show(tester, source, window: window, certifier: FakeKeyCertifier()..latestEnd = DateTime.utc(2026, 12, 25));

    await _tap(tester, 'analysis-again');

    expect(source.calls, ['again']);
    expect(window.closed, [
      ('planner', 'porelo-planner', 'analysis-7f3a-a'),
      ('planner', 'porelo-planner', 'analysis-7f3a-b'),
    ]);
  });

  testWidgets('End analysis asks first: Cancel sends nothing, the yes sends one call', (tester) async {
    // Harm: an analysis is ended without the person's yes, and its agents and their answers are gone.
    final source = _Source(_analysis(stories: ['ST1', 'ST2', 'ST3'], endable: true));
    await _show(tester, source, window: _Window());
    final left = [
      for (final key in ['analysis-again', 'analysis-end', 'analysis-chat', 'analysis-accept'])
        tester.getTopLeft(find.byKey(Key(key))).dx,
    ];
    expect(left, [...left]..sort(), reason: 'between Analyze again and Open chat');

    await _tap(tester, 'analysis-end');
    await tester.pumpAndSettle();
    expect(find.text('End the analysis of 3 stories?'), findsOneWidget);
    expect(
      find.text(
        'Its agents are stopped, and it takes no more answers. No plan is written into an issue, and each issue '
        'keeps its state. Proposals you already accepted stay.',
      ),
      findsOneWidget,
    );
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(source.calls, isEmpty);
    expect(_enabled(tester, 'analysis-end'), isTrue);

    await _tap(tester, 'analysis-end');
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('analysis-end-confirm')));
    await tester.pumpAndSettle();
    expect(source.calls, ['end 7f3a']);
    expect(find.descendant(of: find.byKey(const Key('analysis-state')), matching: find.text('Ended')), findsOneWidget);
    for (final key in ['analysis-again', 'analysis-end', 'analysis-chat', 'analysis-accept']) {
      expect(find.byKey(Key(key)), findsNothing, reason: key);
    }
  });

  testWidgets('the end of an analysis not started of one story names the story and that it never ran', (tester) async {
    // Harm: the person reads that agents are stopped where none ran, or cannot tell which analysis ends.
    await _show(tester, _Source(_analysis(state: AnalysisState.made, stories: ['ST1'], endable: true)));

    await _tap(tester, 'analysis-end');
    await tester.pumpAndSettle();

    expect(find.text('End the analysis of ST1?'), findsOneWidget);
    expect(find.text('It was not started. Each issue keeps its state.'), findsOneWidget);
  });

  testWidgets('End analysis stands only where the planner ends it, grey while a step is under way', (tester) async {
    // Harm: the person presses it on the analysis of a story's run, or a second time while the end is under way.
    final kept = _Source(_analysis());
    await _show(tester, kept);
    expect(find.byKey(const Key('analysis-end')), findsNothing);

    final source = _Source(_analysis(endable: true))..gate = Completer<void>();
    await _show(tester, source);
    await _tap(tester, 'analysis-end');
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('analysis-end-confirm')));
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));
    expect(_enabled(tester, 'analysis-end'), isFalse);
    source.gate!.complete();
    await tester.pumpAndSettle();
    expect(source.calls, ['end 7f3a']);
  });

  testWidgets('a window that names no machine releases nothing and says so', (tester) async {
    final source = _Source(_analysis(state: AnalysisState.made));
    final certifier = FakeKeyCertifier();
    await _show(tester, source, certifier: certifier, machine: '');

    await _tap(tester, 'analysis-start');

    expect(certifier.calls, isEmpty);
    expect(source.calls, isEmpty);
    expect(find.byKey(const Key('analysis-problem')), findsOneWidget);
  });

  testWidgets('a second press on Start, Submit answers or Accept analysis while the first is under way sends nothing', (
    tester,
  ) async {
    final start = _Source(_analysis(state: AnalysisState.made))..gate = Completer<void>();
    final certifier = FakeKeyCertifier();
    await _show(tester, start, certifier: certifier);
    await tester.tap(find.byKey(const Key('analysis-start')));
    await tester.tap(find.byKey(const Key('analysis-start')));
    await tester.pump();
    start.gate!.complete();
    await tester.pump();
    expect(start.calls, ['start 7f3a']);
    expect(certifier.calls, hasLength(1));

    final submit = _Source(_analysis(questions: [_question('q1')]))..gate = Completer<void>();
    await tester.pumpWidget(const SizedBox());
    await _show(tester, submit);
    await _openQuestions(tester);
    await _tap(tester, 'analysis-question-choice q1 no');
    await _tap(tester, 'analysis-question-bullet submit');
    await tester.tap(find.byKey(const Key('analysis-question-submit')));
    await tester.tap(find.byKey(const Key('analysis-question-submit')));
    await tester.pump();
    submit.gate!.complete();
    await tester.pump();
    expect(submit.calls, ['questions q1:no:']);

    final accept = _Source(_analysis(points: const []))..gate = Completer<void>();
    await tester.pumpWidget(const SizedBox());
    await _show(tester, accept);
    await tester.tap(find.byKey(const Key('analysis-accept')));
    await tester.tap(find.byKey(const Key('analysis-accept')));
    await tester.pump();
    accept.gate!.complete();
    await tester.pump();
    expect(accept.calls, ['accept']);
  });

  testWidgets('a failed Submit keeps the block and its answers, and sends them again on the next press', (
    tester,
  ) async {
    final source = _Source(_analysis(questions: [_question('q1'), _question('q2')]))
      ..questionsFail = const PlanningRefusal('Unreachable', {}, 'The planner cannot be reached.');
    await _show(tester, source);
    await _openQuestions(tester);
    await _tap(tester, 'analysis-question-choice q1 no');
    await _tap(tester, 'analysis-question-bullet submit');
    await _tap(tester, 'analysis-question-submit');

    expect(find.byKey(const Key('analysis-problem')), findsOneWidget);
    expect(find.text('Your answers in this block'), findsOneWidget);
    expect(find.text('No, refuse it'), findsOneWidget);
    expect(find.text('not answered: asked again later'), findsOneWidget);

    source.questionsFail = null;
    await _tap(tester, 'analysis-question-submit');
    expect(source.calls, ['questions q1:no:', 'questions q1:no:']);
  });

  testWidgets('a block with a question answered on the console meanwhile is sent, names that one and goes on', (
    tester,
  ) async {
    // Harm: the person's answer to that question is dropped unsaid, or the block stands as if nothing was sent.
    final next = _question('q5', issues: ['o/p#2']);
    final source = _Source(
      _analysis(
        questions: [
          for (final key in ['q1', 'q2', 'q3', 'q4']) _question(key),
          next,
        ],
      ),
    );
    await _show(tester, source);
    await _openQuestions(tester);
    for (final key in ['q1', 'q2', 'q3', 'q4']) {
      await _tap(tester, 'analysis-question-choice $key no');
      await _tap(tester, 'analysis-question-next');
    }
    // The console's answer to q2 has not reached the screen yet.
    AnalysisQuestion answered(String key, String choice) => _question(
      key,
      standing: AnalysisQuestionStanding.answered,
      answer: AnalysisQuestionAnswer(question: key, choice: choice),
    );
    source
      ..answeredAlready = const ['q2']
      ..afterQuestions = _analysis(
        questions: [answered('q1', 'no'), answered('q2', 'yes'), answered('q3', 'no'), answered('q4', 'no'), next],
      );
    await _tap(tester, 'analysis-question-submit');

    expect(source.calls, ['questions q1:no: q2:no: q3:no: q4:no:']);
    final notice = find.byKey(const Key('analysis-notice'));
    expect(notice, findsOneWidget, reason: 'the person is told');
    expect(tester.widget<Text>(notice).data, allOf(contains('Question q2?'), isNot(contains('Question q1?'))));
    expect(find.byKey(const Key('analysis-problem')), findsNothing, reason: 'nothing failed');
    expect(find.text('Question q5?'), findsOneWidget, reason: 'the walk goes on');

    await _tap(tester, 'analysis-question-bullet 1');
    source.answeredAlready = const [];
    await _tap(tester, 'analysis-question-choice q5 no');
    await _tap(tester, 'analysis-question-bullet submit');
    await _tap(tester, 'analysis-question-submit');
    expect(notice, findsNothing, reason: 'the notice is about the block sent before');
  });

  group("a console of the window's host", () {
    BlockMachine machine(String id, String name, {bool here = false}) => BlockMachine(
      id: id,
      name: name,
      kind: 'local',
      isThisComputer: here,
      current: here,
      watched: true,
      reached: true,
      reach: '',
    );
    BlockPlanningHost planningOf(FakeBlockHost host, {String? machineId}) => BlockPlanningHost(
      host,
      planner: 'workstation',
      machineId: machineId,
      read: BoardPlace.of,
      open: (project) => BoardPlace(),
    );
    FakeBlockHost listing() =>
        FakeBlockHost()
          ..machines.value = [machine('/run/here.sock', 'this machine', here: true), machine('/run/box.sock', 'box')];

    // Harm: the person cannot reach the agent that waits for them, and the console of an ended task stays open.
    for (final (what, provider, machineId, id) in const [
      ("this computer's, which its planner names by its host name", 'workstation', null, '/run/here.sock'),
      ("another machine's, named as the window lists it", 'box', null, '/run/box.sock'),
      ("the page's own machine, however its planner is named", 'riker', '/run/box.sock', '/run/box.sock'),
    ]) {
      test('is $what', () {
        final host = listing();
        final planning = planningOf(host, machineId: machineId);

        planning.showConsole(provider: provider, project: 'demo', task: 'analysis-a', agent: 'Agent Planner');
        planning.closeConsole(provider: provider, project: 'demo', task: 'analysis-a');

        final task = BlockTask(machine: id, project: 'demo', name: 'analysis-a');
        expect(host.shownConsoles, [(task, 'Agent Planner')]);
        expect(host.closedConsoles, [task]);
      });
    }

    test('of a machine the window does not list is refused in words, and closes nothing', () {
      final host = listing();
      final planning = planningOf(host);

      expect(
        () => planning.showConsole(provider: 'riker', project: 'demo', task: 'analysis-a', agent: 'Agent Planner'),
        throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'NoMachine')),
      );
      planning.closeConsole(provider: 'riker', project: 'demo', task: 'analysis-a');

      expect(host.shownConsoles, isEmpty);
      expect(host.closedConsoles, isEmpty);
    });
  });
}

import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        Analysis,
        AnalysisAgentLive,
        AnalysisStanding,
        AnalysisAnswered,
        AnalysisQuestionAnswer,
        AnalysisRelease,
        AnalysisState;
import 'package:porelo_planning/src/plans/analysis_source.dart';
import 'package:porelo_planning/src/plans/analysis_view.dart';

import 'analysis_support.dart';

/// The one analysis a page shows: each call that writes is kept, and fails with [refuses] where that is set.
class AcceptanceSource extends Fake implements AnalysisSource {
  /// Shows [read].
  AcceptanceSource(Analysis read) : live = ValueNotifier(read);

  /// The analysis as the planner told it last.
  final ValueNotifier<Analysis?> live;

  /// The calls that write, in order.
  final calls = <String>[];

  /// What the next calls that write fail with, or null.
  Object? refuses;

  /// What a read answers and tells, where that differs from what stands.
  Analysis? fresh;

  /// Holds each call that writes until it completes.
  Completer<void>? gate;

  Future<Analysis> _call(String call) async {
    calls.add(call);
    await gate?.future;
    if (refuses case final failure?) throw failure;
    return live.value!;
  }

  @override
  Future<Analysis> readAnalysis(String project, String analysis) async {
    if (fresh case final read?) live.value = read;
    return live.value!;
  }

  @override
  ValueListenable<Analysis?> watchAnalysis(String project, String analysis) => live;

  @override
  Future<Analysis> acceptAnalysis(
    String project,
    String analysis, {
    required List<String> undecided,
    required List<String> changed,
  }) => _call(['accept ${undecided.join(',')}'.trim(), if (changed.isNotEmpty) 'over ${changed.join(',')}'].join(' '));

  @override
  Future<Analysis> acceptAll(String project, String analysis) => _call('accept-all');

  @override
  Future<Analysis> answerPoint(String project, String analysis, String point, String answer, {String? reason}) =>
      _call('answer $point $answer ${reason ?? ''}'.trim());

  @override
  Future<AnalysisAnswered> answerQuestions(
    String project,
    String analysis,
    List<AnalysisQuestionAnswer> answers,
  ) async => AnalysisAnswered(
    analysis: await _call(
      [for (final answer in answers) '${answer.question}:${answer.choice ?? ''}:${answer.words ?? ''}'].join(' '),
    ),
    answeredAlready: const [],
  );
}

class _Board extends Fake implements AnalysisBoard {
  _Board(this.analyzing);

  final Set<String> analyzing;

  @override
  bool inAnalysis(String issue) => analyzing.contains(issue);

  @override
  String? storyTitle(String story) => 'A story';

  @override
  List<String> issuesOf(String story) => const ['I1', 'I2'];

  @override
  String? issueTitle(String issue) => 'Issue $issue';
}

/// A running analysis of the issues I1 and I2 by the agent alpha, whose finished result is to the current revision,
/// with [more] of the planner's members in place of its own. It stands as ready unless [more] says that it waits, is
/// being accepted or is over.
Analysis acceptance([Map<String, Object?> more = const {}]) => Analysis.fromJson(
  {
    ...analysisOf(
      analysis: 'a1',
      stories: const ['S1'],
      chat: 'analysis-a1',
      state: AnalysisState.running,
      bound: 1,
      release: const AnalysisRelease(
        stock: 'planner/analysis/a1',
        tasksWanted: 1,
        releaseRepositories: [],
        wholeProject: true,
        until: '2026-12-21T23:00:00Z',
      ),
    ).toJson(),
    'agents': [acceptanceAgent()],
    if (more['accepting'] != null || (more['waiting'] as List<Object?>? ?? const []).isNotEmpty)
      'standing': AnalysisStanding.running,
    ...more,
  }..removeWhere((key, _) => key == 'standing' && more['state'] == AnalysisState.accepted),
);

/// The agent alpha as the planner answers it.
Map<String, Object?> acceptanceAgent({String live = AnalysisAgentLive.resultGiven, List<String> refused = const []}) =>
    {...analysisAgent(name: 'alpha', live: live, resultRevision: 1).toJson(), 'refused': refused};

/// The point [id] of alpha on the issue I1 as the planner answers it: a plan, or as [more] says.
Map<String, Object?> acceptancePoint(String id, [Map<String, Object?> more = const {}]) => {
  'key': 'alpha/$id~1',
  'id': id,
  'agent': 'alpha',
  'kind': 'ISSUE',
  'standing': 'OPEN',
  'issue': 'I1',
  'plan': 'One class.',
  ...more,
};

/// A question of alpha for a fact, or as [more] says.
Map<String, Object?> acceptanceQuestion(String key, [Map<String, Object?> more = const {}]) => {
  'key': key,
  'agent': 'alpha',
  'text': 'Where is it?',
  'example': 'Such as a path.',
  'issues': ['I1'],
  'choices': <Object>[],
  'standing': 'OPEN',
  ...more,
};

/// Shows the page of the analysis of [source], the issues of [inAnalysis] still standing in a state of an analysis.
Future<void> showAcceptance(
  WidgetTester tester,
  AcceptanceSource source, {
  double width = 1280,
  Set<String> inAnalysis = const {},
}) async {
  tester.view
    ..physicalSize = Size(width, 1600)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(
          child: AnalysisView(
            source: source,
            project: 'demo',
            analysis: 'a1',
            board: _Board(inAnalysis),
            machine: 'here',
            provider: 'planner',
          ),
        ),
      ),
    ),
  );
  await tester.pump();
}

/// Presses what has [key] and lets the page settle.
Future<void> pressed(WidgetTester tester, String key) async {
  await tester.ensureVisible(find.byKey(Key(key)));
  await tester.tap(find.byKey(Key(key)));
  await tester.pumpAndSettle();
}

/// Whether the button with [key] can be pressed.
bool pressable(WidgetTester tester, String key) =>
    tester.widget<ButtonStyleButton>(find.byKey(Key(key))).onPressed != null;

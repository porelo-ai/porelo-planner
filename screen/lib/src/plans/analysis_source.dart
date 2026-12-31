import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart';

import '../shared/client.dart';
import '../shared/http/planner_connection.dart';
import '../shared/http/planner_wire.dart';
import 'analysis_models.dart';

/// A planner source that also analyzes stories; the screen finds it by `planner is AnalysesOffered`.
abstract interface class AnalysesOffered {
  /// Its analyses.
  AnalysisSource get analyses;
}

/// The planner's analyses of stories, as the screen asks for them.
abstract interface class AnalysisSource {
  /// Makes an analysis of [stories] at the versions [seen] names, starting nothing.
  Future<AnalysisMade> makeAnalysis(String project, List<String> stories, Map<String, String> seen);

  /// Reads an analysis as it stands.
  Future<Analysis> readAnalysis(String project, String analysis);

  /// The analysis as last read or told, null before the first; the planner's events keep it live.
  ValueListenable<Analysis?> watchAnalysis(String project, String analysis);

  /// Every analysis of [project] read or told so far, each as it stands last.
  ValueListenable<List<Analysis>> analysesOf(String project);

  /// Starts its agents.
  Future<void> startAnalysis(String project, String analysis);

  /// Answers one point with [answer], one of [AnalysisAnswerKind]; [reason] goes with a rejection.
  Future<Analysis> answerPoint(String project, String analysis, String point, String answer, {String? reason});

  /// Sends the person's [answers] to one block of the agents' questions; a question left out stays open, and
  /// one answered already keeps its answer and is named in the planner's.
  Future<AnalysisAnswered> answerQuestions(String project, String analysis, List<AnalysisQuestionAnswer> answers);

  /// Accepts every point not yet accepted or rejected.
  Future<Analysis> acceptAll(String project, String analysis);

  /// Accepts the analysis as a whole.
  Future<Analysis> acceptAnalysis(String project, String analysis, {required List<String> undecided});

  /// Starts every agent anew at the current revision.
  Future<void> analyzeAgain(String project, String analysis);

  /// Extends an analysis a bound stopped by [hours] from now and [tokensPerIssue] tokens per issue.
  Future<void> extendAnalysis(String project, String analysis, {required int hours, required int tokensPerIssue});
}

/// The analyses over HTTP, as the planner's REST description gives them, kept live by its event `analysis`.
class HttpAnalysisSource implements AnalysisSource {
  /// Calls the planner over [connection].
  HttpAnalysisSource(this.connection) {
    connection.events.take('analysis', (origin, project, data) {
      try {
        final read = Analysis.fromJson(jsonDecode(data))..release.check();
        _events.update((project, read.analysis), (told) => told + 1, ifAbsent: () => 1);
        _told(project, read);
      } on Object {
        // An event this screen cannot read changes nothing; the next read says what stands.
      }
      // Each event is the whole analysis, so none depends on the one before.
      return true;
    });
  }

  /// The way to the planner.
  final PlannerConnection connection;

  PlannerWire get _wire => connection.wire;

  final _watched = <(String, String), ValueNotifier<Analysis?>>{};
  final _projects = <String, ValueNotifier<List<Analysis>>>{};

  /// How many events told each analysis so far.
  final _events = <(String, String), int>{};

  ValueNotifier<Analysis?> _of(String project, String analysis) =>
      _watched.putIfAbsent((project, analysis), () => ValueNotifier(null));

  ValueNotifier<List<Analysis>> _listOf(String project) =>
      _projects.putIfAbsent(project, () => ValueNotifier(const []));

  Analysis _told(String project, Analysis read) {
    _of(project, read.analysis).value = read;
    final list = _listOf(project);
    list.value = List.unmodifiable([
      for (final each in list.value)
        if (each.analysis != read.analysis) each,
      read,
    ]);
    return read;
  }

  /// Reads the planner's [answer] to a call about one analysis and answers what stands. An event told while the call
  /// was under way stands over its answer, which may be older: nothing tells an ended analysis again.
  Future<Analysis> _read(String project, String analysis, Future<Analysis> answer) async {
    final before = _events[(project, analysis)];
    final read = await answer;
    _check(read.release);
    return _events[(project, analysis)] == before ? _told(project, read) : _of(project, analysis).value ?? read;
  }

  /// Refuses an answer whose [release] no keys can be released with.
  static void _check(AnalysisRelease release) {
    try {
      release.check();
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'The planner answered an analysis this screen cannot read: $error');
    }
  }

  @override
  Future<AnalysisMade> makeAnalysis(String project, List<String> stories, Map<String, String> seen) async {
    final request = AnalysisRequest(stories: stories, seen: seen);
    final made = await _wire.ofProject(project, (client) => client.makeAnalysis(project, request));
    _check(made.release);
    return made;
  }

  @override
  Future<Analysis> readAnalysis(String project, String analysis) =>
      _read(project, analysis, _wire.ofProject(project, (client) => client.getAnalysis(project, analysis)));

  @override
  ValueListenable<Analysis?> watchAnalysis(String project, String analysis) => _of(project, analysis);

  @override
  ValueListenable<List<Analysis>> analysesOf(String project) => _listOf(project);

  @override
  Future<void> startAnalysis(String project, String analysis) async {
    await _wire.ofProject(project, (client) => client.startAnalysis(project, analysis));
    await readAnalysis(project, analysis);
  }

  @override
  Future<Analysis> answerPoint(String project, String analysis, String point, String answer, {String? reason}) {
    final request = AnalysisAnswerRequest(point: point, answer: answer, reason: reason);
    return _read(
      project,
      analysis,
      _wire.ofProject(project, (client) => client.answerAnalysisPoint(project, analysis, request)),
    );
  }

  @override
  Future<AnalysisAnswered> answerQuestions(
    String project,
    String analysis,
    List<AnalysisQuestionAnswer> answers,
  ) async {
    final request = AnalysisQuestionsRequest(answers: answers);
    final answer = _wire.ofProject(project, (client) => client.answerAnalysisQuestions(project, analysis, request));
    final read = await _read(project, analysis, answer.then((answered) => answered.analysis));
    return AnalysisAnswered(analysis: read, answeredAlready: (await answer).answeredAlready);
  }

  @override
  Future<Analysis> acceptAll(String project, String analysis) =>
      _read(project, analysis, _wire.ofProject(project, (client) => client.acceptAllAnalysisPoints(project, analysis)));

  @override
  Future<Analysis> acceptAnalysis(String project, String analysis, {required List<String> undecided}) {
    final request = AnalysisAcceptRequest(undecided: undecided);
    return _read(
      project,
      analysis,
      _wire.ofProject(project, (client) => client.acceptAnalysis(project, analysis, request)),
    );
  }

  @override
  Future<void> analyzeAgain(String project, String analysis) async {
    await _wire.ofProject(project, (client) => client.analyzeAgain(project, analysis));
    await readAnalysis(project, analysis);
  }

  @override
  Future<void> extendAnalysis(
    String project,
    String analysis, {
    required int hours,
    required int tokensPerIssue,
  }) async {
    final request = AnalysisExtendRequest(hours: hours, tokensPerIssue: tokensPerIssue);
    await _wire.ofProject(project, (client) => client.extendAnalysis(project, analysis, request));
    await readAnalysis(project, analysis);
  }
}

import 'dart:convert';

import 'package:flutter/foundation.dart';

import '../shared/client.dart';
import '../shared/http/planner_connection.dart';
import 'analysis_models.dart';

/// A planner source that also analyzes stories; the screen finds it by `planner is AnalysesOffered`.
abstract interface class AnalysesOffered {
  /// Its analyses.
  AnalysisSource get analyses;
}

/// The planner's analyses of stories, as the screen asks for them.
abstract interface class AnalysisSource {
  /// Makes an analysis of [stories] at the versions [seen] names, starting nothing.
  Future<AnalysisMadeRead> makeAnalysis(String project, List<String> stories, Map<String, String> seen);

  /// Reads an analysis as it stands.
  Future<AnalysisRead> readAnalysis(String project, String analysis);

  /// The analysis as last read or told, null before the first; the planner's events keep it live.
  ValueListenable<AnalysisRead?> watchAnalysis(String project, String analysis);

  /// Every analysis of [project] read or told so far, each as it stands last.
  ValueListenable<List<AnalysisRead>> analysesOf(String project);

  /// Starts its agents.
  Future<void> startAnalysis(String project, String analysis);

  /// Answers one point; [reason] goes with a rejection.
  Future<AnalysisRead> answerPoint(
    String project,
    String analysis,
    String point,
    AnalysisAnswer answer, {
    String? reason,
  });

  /// Sends the person's [answers] to one block of the agents' questions; a question left out stays open.
  Future<AnalysisRead> answerQuestions(String project, String analysis, List<AnalysisQuestionAnswer> answers);

  /// Accepts every point not yet accepted or rejected.
  Future<AnalysisRead> acceptAll(String project, String analysis);

  /// Accepts the analysis as a whole.
  Future<AnalysisRead> acceptAnalysis(String project, String analysis);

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
        final read = AnalysisRead.from(jsonDecode(data) as Map<String, dynamic>);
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

  final _watched = <(String, String), ValueNotifier<AnalysisRead?>>{};
  final _projects = <String, ValueNotifier<List<AnalysisRead>>>{};

  ValueNotifier<AnalysisRead?> _of(String project, String analysis) =>
      _watched.putIfAbsent((project, analysis), () => ValueNotifier(null));

  ValueNotifier<List<AnalysisRead>> _listOf(String project) =>
      _projects.putIfAbsent(project, () => ValueNotifier(const []));

  AnalysisRead _told(String project, AnalysisRead read) {
    _of(project, read.id).value = read;
    final list = _listOf(project);
    list.value = List.unmodifiable([
      for (final each in list.value)
        if (each.id != read.id) each,
      read,
    ]);
    return read;
  }

  AnalysisRead _read(String project, Map<String, dynamic> json) {
    try {
      return _told(project, AnalysisRead.from(json));
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'The planner answered an analysis this screen cannot read: $error');
    }
  }

  List<String> _path(String analysis, [String? step]) => ['analyses', analysis, ?step];

  @override
  Future<AnalysisMadeRead> makeAnalysis(String project, List<String> stories, Map<String, String> seen) async {
    final answer = await connection.calls.write(
      project,
      ['analyses'],
      {'stories': stories, 'seen': seen},
      revision: false,
    );
    try {
      return AnalysisMadeRead.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'The planner answered an analysis this screen cannot read: $error');
    }
  }

  @override
  Future<AnalysisRead> readAnalysis(String project, String analysis) async =>
      _read(project, await connection.calls.read(project, _path(analysis), revision: false));

  @override
  ValueListenable<AnalysisRead?> watchAnalysis(String project, String analysis) => _of(project, analysis);

  @override
  ValueListenable<List<AnalysisRead>> analysesOf(String project) => _listOf(project);

  @override
  Future<void> startAnalysis(String project, String analysis) async {
    await connection.calls.write(project, _path(analysis, 'start'), null, revision: false);
    await readAnalysis(project, analysis);
  }

  @override
  Future<AnalysisRead> answerPoint(
    String project,
    String analysis,
    String point,
    AnalysisAnswer answer, {
    String? reason,
  }) async => _read(
    project,
    await connection.calls.write(project, _path(analysis, 'answer'), {
      'point': point,
      'answer': answer.name.toUpperCase(),
      'reason': ?reason,
    }, revision: false),
  );

  @override
  Future<AnalysisRead> answerQuestions(String project, String analysis, List<AnalysisQuestionAnswer> answers) async =>
      _read(
        project,
        await connection.calls.write(project, _path(analysis, 'questions'), {
          'answers': [for (final answer in answers) answer.toJson()],
        }, revision: false),
      );

  @override
  Future<AnalysisRead> acceptAll(String project, String analysis) async =>
      _read(project, await connection.calls.write(project, _path(analysis, 'accept-all'), null, revision: false));

  @override
  Future<AnalysisRead> acceptAnalysis(String project, String analysis) async =>
      _read(project, await connection.calls.write(project, _path(analysis, 'accept'), null, revision: false));

  @override
  Future<void> analyzeAgain(String project, String analysis) async {
    await connection.calls.write(project, _path(analysis, 'again'), null, revision: false);
    await readAnalysis(project, analysis);
  }

  @override
  Future<void> extendAnalysis(
    String project,
    String analysis, {
    required int hours,
    required int tokensPerIssue,
  }) async {
    await connection.calls.write(project, _path(analysis, 'extend'), {
      'hours': hours,
      'tokensPerIssue': tokensPerIssue,
    }, revision: false);
    await readAnalysis(project, analysis);
  }
}

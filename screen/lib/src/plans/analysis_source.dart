import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart';

import '../shared/client.dart';
import '../shared/http/planner_connection.dart';
import '../shared/http/planner_wire.dart';
import 'analysis_models.dart';
import 'open_analyses.dart';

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

  /// The open analyses of its projects.
  OpenAnalyses get open;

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
  Future<Analysis> acceptAnalysis(
    String project,
    String analysis, {
    required List<String> undecided,
    required List<String> changed,
  });

  /// Ends the analysis without accepting it.
  Future<Analysis> endAnalysis(String project, String analysis);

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
        _outdates[(project, read.analysis)] = ++_clock;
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

  /// How long the planner may take for one agent before the factor `services`: 10 minutes for its start, and 3 for what
  /// it asks Porelo around it, such as stopping the others after one failed. It starts one after another.
  static const defaultAgentStart = Duration(minutes: 13);

  /// How long the planner may take before the first agent's start, before the factor `services`: for the tools, the keys
  /// and the usage so far.
  static const defaultBeforeStarts = Duration(minutes: 6);

  /// How long a call that starts every agent of [analysis] may take: what the planner gives all of it, beside what any
  /// write may take, so a start that fails late is still told with its reason.
  Future<Duration> _startWait(String project, String analysis) async {
    final known = _of(project, analysis).value ?? await readAnalysis(project, analysis);
    return connection.limits.servicesOf(defaultBeforeStarts + defaultAgentStart * known.agents.length) +
        connection.writeTimeout;
  }

  final _watched = <(String, String), ValueNotifier<Analysis?>>{};

  /// Counts the calls and what is told, so that of two the later one is known.
  int _clock = 0;

  /// When each analysis was told by an event, or the list that named it no longer was asked for: every answer asked for
  /// before may be older.
  final _outdates = <(String, String), int>{};

  /// When the newest read shown of each analysis was asked for.
  final _reads = <(String, String), int>{};

  /// The analyses shown as open that the list named no longer, until a read says how each ended.
  final _gone = <(String, String)>{};

  ValueNotifier<Analysis?> _of(String project, String analysis) =>
      _watched.putIfAbsent((project, analysis), () => ValueNotifier(null));

  Analysis _told(String project, Analysis read) {
    _of(project, read.analysis).value = read;
    open.told(project, read);
    return read;
  }

  /// The analyses with a question that are read after a list, until each read is over.
  final _asking = <(String, String)>{};

  /// Reads the planner's list of projects with [read] and takes the open analyses it names. An analysis it names no
  /// longer is read once more where it was shown as open, so its page says how it ended. One with a question is read
  /// too, since the list does not say which questions wait and an event that told a new one may have been missed.
  Future<List<ProjectRow>> listing(Future<List<ProjectRow>> Function() read) async {
    final since = open.now;
    final asked = ++_clock;
    final rows = await read();
    for (final key in open.listed(rows, since)) {
      if ((_outdates[key] ?? 0) < asked) _outdates[key] = asked;
      if (_watched[key]?.value?.standing != null) _gone.add(key);
    }
    for (final key in [..._gone]) {
      _gone.remove(key);
      // One that could not be read is asked for again with the next list.
      unawaited(readAnalysis(key.$1, key.$2).then((_) {}, onError: (_) => _gone.add(key)));
    }
    for (final row in rows) {
      for (final each in open.of(row.name)) {
        final key = (row.name, each.analysis);
        if (each.standing != AnalysisStanding.question || !_asking.add(key)) continue;
        // One that could not be read is asked for again with the next list.
        unawaited(readAnalysis(key.$1, key.$2).then((_) {}, onError: (_) {}).whenComplete(() => _asking.remove(key)));
      }
    }
    return rows;
  }

  /// Reads the planner's [answer] to a call about one analysis and answers what stands. What an event or a list told
  /// while the call was under way stands over its answer, which may be older: nothing tells an ended analysis again. So
  /// does, over a mere read, one asked for later; the answer to a [write] is as new as its end.
  Future<Analysis> _read(String project, String analysis, Future<Analysis> answer, {bool write = true}) async {
    final key = (project, analysis);
    final asked = ++_clock;
    final read = await answer;
    _check(read.release);
    final older = (_outdates[key] ?? 0) > asked || (!write && (_reads[key] ?? 0) > asked);
    if (older) return _of(project, analysis).value ?? read;
    _reads[key] = write ? ++_clock : asked;
    return _told(project, read);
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
  Future<Analysis> readAnalysis(String project, String analysis) => _read(
    project,
    analysis,
    _wire.ofProject(project, (client) => client.getAnalysis(project, analysis)),
    write: false,
  );

  @override
  ValueListenable<Analysis?> watchAnalysis(String project, String analysis) => _of(project, analysis);

  @override
  final open = OpenAnalyses();

  @override
  Future<void> startAnalysis(String project, String analysis) async {
    final wait = await _startWait(project, analysis);
    await _wire.ofProject(project, (client) => client.startAnalysis(project, analysis), wait: wait);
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
  Future<Analysis> acceptAnalysis(
    String project,
    String analysis, {
    required List<String> undecided,
    required List<String> changed,
  }) {
    final request = AnalysisAcceptRequest(undecided: undecided, changed: changed);
    return _read(
      project,
      analysis,
      _wire.ofProject(project, (client) => client.acceptAnalysis(project, analysis, request)),
    );
  }

  @override
  Future<Analysis> endAnalysis(String project, String analysis) =>
      _read(project, analysis, _wire.ofProject(project, (client) => client.endAnalysis(project, analysis)));

  @override
  Future<void> analyzeAgain(String project, String analysis) async {
    final wait = await _startWait(project, analysis);
    await _wire.ofProject(project, (client) => client.analyzeAgain(project, analysis), wait: wait);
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
    final wait = await _startWait(project, analysis);
    await _wire.ofProject(project, (client) => client.extendAnalysis(project, analysis, request), wait: wait);
    await readAnalysis(project, analysis);
  }
}

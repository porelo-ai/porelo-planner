import 'dart:convert';

import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show BrokenAnswer, Level, LogLevel;

import '../shared/client.dart';
import '../shared/http/planner_connection.dart';
import '../shared/planning_limits.dart';
import 'planner_call.dart';

/// Tells the planner of this account to log at [level] from now on, and answers the level its log is at then.
typedef TellPlannerLevel = Future<BlockLogLevel> Function(BlockLogLevel level);

/// Why the planner did not take a level, in words: its own where it gave some.
class PlannerLevelRefused implements Exception {
  /// Takes the words.
  const PlannerLevelRefused(this.words);

  /// What went wrong, for a person.
  final String words;

  @override
  String toString() => words;
}

/// The planner's `PUT /log/level` over a socket [open] gives: the body `{"level": ...}`, one of ERROR, WARN, INFO and
/// DEBUG, answered with the level in force. Through [callOwnPlanner]; an answer is waited for [within].
Future<BlockLogLevel> tellPlannerLevel(
  BlockLogLevel level, {
  required PlannerOpen open,
  Duration within = const Duration(seconds: 10),
  PlanningLimits limits = PlanningLimits.ones,
}) async {
  try {
    final answer = await callOwnPlanner(
      'PUT',
      const ['log', 'level'],
      json: Level(level: _wordOf(level)).toJson(),
      open: open,
      within: within,
      maxBody: 64 * 1024,
      limits: limits,
    );
    return plannerLevelAnswered(answer.status, utf8.decode(answer.body, allowMalformed: true));
  } on PlanningRefusal catch (refusal) {
    throw switch (refusal.name) {
      'TimedOut' => PlannerLevelRefused('the planner did not answer within ${limits.servicesOf(within).inSeconds} s'),
      _ => PlannerLevelRefused('$refusal'),
    };
  }
}

/// The level in force the planner answered with [status] and [body]: a refusal in the planner's words, and a planner
/// that does not know `/log/level` yet said as such.
BlockLogLevel plannerLevelAnswered(int status, String body) {
  final Object? json;
  try {
    json = body.isEmpty ? null : jsonDecode(body);
  } on FormatException {
    throw PlannerLevelRefused('the planner answered $status with no JSON');
  }
  if (status == 404) throw const PlannerLevelRefused('this planner cannot set its log level; it needs a newer planner');
  if (status != 200) {
    final detail = json is Map<String, dynamic> ? json['detail'] ?? json['title'] : null;
    throw PlannerLevelRefused(detail is String ? detail : 'the planner answered $status');
  }
  final String word;
  try {
    word = Level.fromJson(json).level;
  } on BrokenAnswer {
    throw const PlannerLevelRefused('the planner answered the level none, which the window does not know');
  }
  return BlockLogLevel.values.where((each) => _wordOf(each) == word).firstOrNull ??
      (throw PlannerLevelRefused('the planner answered the level $word, which the window does not know'));
}

/// [level] as the planner names it.
String _wordOf(BlockLogLevel level) => switch (level) {
  BlockLogLevel.error => LogLevel.error,
  BlockLogLevel.warn => LogLevel.warn,
  BlockLogLevel.info => LogLevel.info,
  BlockLogLevel.debug => LogLevel.debug,
};

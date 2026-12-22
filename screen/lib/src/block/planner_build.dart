import 'dart:convert';
import 'dart:io';

import 'package:porelo_contracts_planner/planner.dart' show BrokenAnswer, Health;

import '../shared/client.dart';
import '../shared/http/planner_connection.dart';
import '../shared/planning_limits.dart';
import 'local_planner.dart' show LocalPlanner;
import 'planner_call.dart';

/// What a planner that answered says of its own build: its health, null where its answer is none this screen can
/// read.
final class PlannerBuild {
  /// Takes what the planner answered.
  const PlannerBuild([this.health]);

  /// The planner's answer as it came; [version], [commit] and [log] are what of it may be shown.
  final Health? health;

  /// The package's version, `x.y.z` or `x.y.z~snapshot.<run>`; null where the planner names none.
  String? get version => _shaped(health?.version, _version);

  /// The full commit the planner was built from; null where its build had no checkout or it names no version. One that
  /// is no full commit is dropped alone: the version still tells which build answers.
  String? get commit => version == null ? null : _shaped(health?.commit, _commit);

  /// The planner's log file, an absolute path; null where it names none.
  String? get log => _shaped(health?.log, _path);

  static String? _shaped(String? text, RegExp shape) => text != null && shape.hasMatch(text) ? text : null;
}

/// The planner's line in About: the build [build] names, the commit by its first twelve characters, or in words why
/// it names none, null being no planner reached.
String plannerInAbout(PlannerBuild? build) => switch (build) {
  null => 'planner: not reached',
  PlannerBuild(:final version?, :final commit?) =>
    'planner: ${LocalPlanner.name} $version (${commit.length > 12 ? commit.substring(0, 12) : commit})',
  PlannerBuild(:final version?) => 'planner: ${LocalPlanner.name} $version',
  _ => 'planner: ${LocalPlanner.name} says no version',
};

/// Asks the planner of this account what it was built as, answering null where no planner can be reached.
typedef AskPlannerBuild = Future<PlannerBuild?> Function();

/// The planner's `GET /health` over a socket [open] gives: what it says of its build, or null where no planner can be
/// reached. Through [callOwnPlanner]; an answer is waited for [within] and read up to 64 KiB.
Future<PlannerBuild?> askPlannerBuild({
  required PlannerOpen open,
  Duration within = const Duration(seconds: 5),
  PlanningLimits limits = PlanningLimits.ones,
}) async {
  try {
    final answer = await callOwnPlanner(
      'GET',
      const ['health'],
      open: open,
      within: within,
      maxBody: 64 * 1024,
      limits: limits,
    );
    return plannerBuildAnswered(answer.status, utf8.decode(answer.body, allowMalformed: true));
  } on PlanningRefusal catch (refusal) {
    // A planner that answered past the bound was reached, and names no build.
    return refusal.name == 'AnswerTooLarge' ? const PlannerBuild() : null;
  } on Exception {
    // No planner the window connects to.
    return null;
  }
}

/// What the planner's answer [status] and [body] to `/health` say of its build; an answer in another form or any other
/// status names none.
PlannerBuild plannerBuildAnswered(int status, String body) {
  if (status != HttpStatus.ok) return const PlannerBuild();
  try {
    return PlannerBuild(Health.fromJson(jsonDecode(body)));
  } on FormatException {
    return const PlannerBuild();
  } on BrokenAnswer {
    return const PlannerBuild();
  }
}

// An absolute path without control characters.
final _path = RegExp(r'^/[^\x00-\x1f\x7f]*$');

// The package's version as its .deb and .rpm carry it; anything else is not shown, being text from another program.
final _version = RegExp(r'^[0-9]{1,9}\.[0-9]{1,9}\.[0-9]{1,9}(~snapshot\.[0-9]{1,9})?$');

final _commit = RegExp(r'^[0-9a-f]{40}$');

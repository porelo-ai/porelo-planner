import 'dart:async';

import 'planning_json.dart';
import 'planner_http.dart';

/// The calls of one planner about its projects: each goes straight to `projects/{project}/...`, the planner naming
/// the projects it lists itself.
class ProjectCalls {
  /// Takes the calls, how long a write may take and the planner's base address.
  ProjectCalls({required this.http, required this.writeTimeout, required this._base});

  /// The calls it makes.
  final PlannerHttp http;

  /// How long a write may take in place of the calls' own limit.
  final Duration writeTimeout;

  final Uri Function() _base;

  /// Reads `projects/{project}/<path>`; the planner's refusal, `NoSuchProject` included, is the answer.
  Future<Map<String, dynamic>> read(
    String project,
    List<String> path, {
    Map<String, String>? query,
    bool revision = true,
  }) => http.call('GET', uri(project, path).replace(queryParameters: query), null, revision: revision);

  Future<Map<String, dynamic>> write(
    String project,
    List<String> path,
    Map<String, dynamic>? body, {
    bool revision = true,
    int? most,
    String method = 'POST',
    bool answers = true,
  }) =>
      http.call(method, uri(project, path), body, revision: revision, most: most, answers: answers, wait: writeTimeout);

  /// The address of [path] under [project] at the planner now.
  Uri uri(String project, List<String> path) {
    PlanningJson.checked('project', project, PlanningJson.projectName);
    return _base().replace(pathSegments: ['projects', project, ...path]);
  }
}

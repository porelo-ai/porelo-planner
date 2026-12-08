import 'dart:async';

import '../client.dart';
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

  /// The most pages a read follows after the first, so a planner that never ends its pages cannot hold it.
  static const _mostPages = 1000;

  /// Reads every page at one store revision, at most [_mostPages] after the first; callers restart the entire read
  /// after PageChanged.
  Future<Map<String, dynamic>> pages(
    String project,
    List<String> path,
    String member, {
    Map<String, String>? query,
  }) async {
    final first = await read(project, path, query: query);
    var current = first;
    final items = <dynamic>[];
    final seen = <String>{};
    while (true) {
      final listed = current[member];
      if (listed is List) {
        items.addAll(listed);
      } else if (current['next'] != null || seen.isNotEmpty) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a page without its item list');
      }
      final next = current['next'];
      if (next == null) return {...first, if (listed is List) member: items};
      if (next is! String || next.trim().isEmpty || next.length > 4096 || !seen.add(next)) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner answered an invalid or repeated page cursor');
      }
      if (seen.length > _mostPages) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner answered more pages than a board can have');
      }
      current = await read(project, path, query: {...?query, 'after': next});
      if (current['revision'] != first['revision']) {
        throw const PlanningRefusal('PageChanged', {}, 'the board changed between pages; read it again');
      }
    }
  }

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

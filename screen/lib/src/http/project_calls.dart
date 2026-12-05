import 'dart:async';

import '../client.dart';
import 'planning_json.dart';
import 'signed_http.dart';

/// Where a project's planning is kept, as the planner is told it before its first read.
class PlannerProject {
  /// Takes the project's own repository's clone URL and the branch to read, the default branch when null.
  const PlannerProject(this.repository, [this.branch]);

  /// The clone URL of the project's own repository.
  final String repository;

  /// The branch to read and write, or null for the repository's default branch.
  final String? branch;

  Map<String, dynamic> _toJson() => {'repository': repository, 'branch': ?branch};

  @override
  bool operator ==(Object other) => other is PlannerProject && other.repository == repository && other.branch == branch;

  @override
  int get hashCode => Object.hash(repository, branch);
}

/// Answers where [project]'s planning is kept; it may throw when the window knows no repository for it.
typedef PlannerProjects = FutureOr<PlannerProject> Function(String project);

/// What the planner was told of a project, the call that told it, and how often the project had been removed then.
typedef ProjectGiven = ({PlannerProject source, Future<void> done, int removal});

/// The calls of one planner about its projects: it tells the planner where each project is kept before a call, tells
/// it again once when the planner has forgotten the project, and holds a call back or refuses it when the window
/// names another repository for the project meanwhile.
class ProjectCalls {
  /// Takes the signed calls, where each project is kept, how long a write may take and the planner's base address now.
  ProjectCalls({required this.http, required this.projects, required this.writeTimeout, required this._base});

  /// The signed calls it makes.
  final SignedHttp http;

  /// Where each project's planning is kept.
  final PlannerProjects projects;

  /// How long a write may take in place of the calls' own limit.
  final Duration writeTimeout;

  final Uri Function() _base;

  /// What the planner was told of each project.
  final Map<String, ProjectGiven> givens = {};

  /// How often each project was removed, so a call begun before a removal gives the planner the project no more.
  final Map<String, int> removals = {};

  /// The removals under way, by project; a give of the project waits for its removal to end.
  final Map<String, Future<void>> removing = {};

  /// The source each project's board was last read from.
  final Map<String, PlannerProject> readSources = {};

  /// The most pages a read follows after the first, so a planner that never ends its pages cannot hold it.
  static const _mostPages = 1000;

  /// Reads every page at one store revision, at most [_mostPages] after the first; callers restart the entire read
  /// after PageChanged.
  Future<Map<String, dynamic>> pages(
    String project,
    List<String> path,
    String member, {
    required ProjectGiven given,
    Map<String, String>? query,
  }) async {
    final first = await page(project, path, given, query: query);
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
      if (next == null) {
        await stillBound(project, given);
        return {...first, if (listed is List) member: items};
      }
      if (next is! String || next.trim().isEmpty || next.length > 4096 || !seen.add(next)) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner answered an invalid or repeated page cursor');
      }
      if (seen.length > _mostPages) {
        throw const PlanningRefusal('BadAnswer', {}, 'the planner answered more pages than a board can have');
      }
      current = await page(project, path, given, query: {...?query, 'after': next});
      if (current['revision'] != first['revision']) {
        throw const PlanningRefusal('PageChanged', {}, 'the board changed between pages; read it again');
      }
    }
  }

  /// Keeps an in-flight page bound to its original source, including a refused page before a retry.
  Future<Map<String, dynamic>> page(
    String project,
    List<String> path,
    ProjectGiven given, {
    Map<String, String>? query,
  }) async {
    await stillBound(project, given);
    try {
      return await read(project, path, query: query);
    } finally {
      await stillBound(project, given);
    }
  }

  /// Reads `projects/{project}/<path>`, telling the planner the project first, again whenever the window names
  /// another repository or branch for it, and again once on `NoSuchProject`.
  Future<Map<String, dynamic>> read(String project, List<String> path, {Map<String, String>? query}) async {
    final given = await told(project);
    final target = uri(project, path).replace(queryParameters: query);
    try {
      return await http.call('GET', target, null);
    } on PlanningRefusal catch (refusal) {
      if (refusal.name != 'NoSuchProject') rethrow;
      await retell(project, given);
      return http.call('GET', target, null);
    }
  }

  /// Reads `projects/{project}/<path>` once the project is bound to what the window names now, telling the planner
  /// the project again once on `NoSuchProject`.
  Future<Map<String, dynamic>> runRead(String project, List<String> path, {bool revision = false}) async {
    final given = await bound(project);
    Map<String, dynamic> answer;
    try {
      answer = await http.call('GET', uri(project, path), null, revision: revision);
    } on PlanningRefusal catch (error) {
      if (error.name != 'NoSuchProject') rethrow;
      await stillBound(project, given);
      await retell(project, given);
      await stillBound(project, given);
      answer = await http.call('GET', uri(project, path), null, revision: revision);
    }
    await stillBound(project, given);
    return answer;
  }

  Future<ProjectGiven> bound(String project) async {
    PlanningJson.checked('project', project, PlanningJson.projectName);
    final given = givens[project] ?? await told(project);
    final wanted = await projects(project);
    if (wanted != given.source || readSources[project] != null && wanted != readSources[project]) {
      throw const PlanningRefusal('ProjectChanged', {}, 'The project repository changed; reload planning first.');
    }
    await given.done;
    await stillBound(project, given);
    return given;
  }

  Future<void> stillBound(String project, ProjectGiven given) async {
    if (await projects(project) != given.source || givens[project]?.source != given.source) {
      throw const PlanningRefusal('ProjectChanged', {}, 'The project repository changed while the call waited.');
    }
  }

  Future<Map<String, dynamic>> write(
    String project,
    List<String> path,
    Map<String, dynamic>? body, {
    bool revision = true,
    int? most,
    String method = 'POST',
    bool answers = true,
  }) async {
    final given = await bound(project);
    final target = uri(project, path);
    final Map<String, dynamic> answer;
    try {
      answer = await http.call(
        method,
        target,
        body,
        revision: revision,
        most: most,
        answers: answers,
        wait: writeTimeout,
      );
    } on PlanningRefusal catch (refusal) {
      // Only this explicit refusal proves the planner did not execute the write.
      if (refusal.name != 'NoSuchProject') rethrow;
      await stillBound(project, given);
      await retell(project, given);
      await stillBound(project, given);
      final retried = await http.call(
        method,
        target,
        body,
        revision: revision,
        most: most,
        answers: answers,
        wait: writeTimeout,
      );
      await stillBound(project, given);
      return retried;
    }
    await stillBound(project, given);
    return answer;
  }

  /// Tells the planner the project unless it was told where the window keeps it now; answers what it was told.
  Future<ProjectGiven> told(String project) async {
    PlanningJson.checked('project', project, PlanningJson.projectName);
    for (var pending = removing[project]; pending != null; pending = removing[project]) {
      await pending;
    }
    final removal = removals[project] ?? 0;
    final wanted = await projects(project);
    notRemovedSince(project, removal);
    var given = givens[project];
    if (given == null || given.source != wanted) given = tell(project, wanted);
    await given.done;
    return given;
  }

  /// Tells the planner the project again after `NoSuchProject`; calls refused at the same time share one new PUT, as
  /// only the first to see the old one makes it.
  Future<void> retell(String project, ProjectGiven given) async {
    notRemovedSince(project, given.removal);
    final now = givens[project];
    await (now != null && !identical(now, given) ? now : tell(project, given.source)).done;
  }

  /// Refuses a call begun when [project] had been removed [removal] times once it was removed again, so the call
  /// gives the planner no project the window removed.
  void notRemovedSince(String project, int removal) {
    if ((removals[project] ?? 0) != removal) {
      throw const PlanningRefusal('ProjectChanged', {}, 'The project was removed while the call waited.');
    }
  }

  /// Tells the planner where [project] is kept; reads at the same time wait on the same call.
  ProjectGiven tell(String project, PlannerProject source) {
    final told = (
      source: source,
      done: http.call('PUT', uri(project, const []), source._toJson()),
      removal: removals[project] ?? 0,
    );
    givens[project] = told;
    told.done.then<void>(
      (_) {},
      onError: (Object _) {
        // The next read tells the planner again instead of trusting a call that failed.
        if (identical(givens[project], told)) givens.remove(project);
      },
    );
    return told;
  }

  /// The address of [path] under [project] at the planner now.
  Uri uri(String project, List<String> path) => _base().replace(pathSegments: ['projects', project, ...path]);

  /// Removes [project] from the planner and forgets what was told of it, calling [forget] once the removal is
  /// recorded; a project the planner does not know counts as removed.
  Future<void> remove(String project, {required void Function() forget}) async {
    final removed = Completer<void>();
    removals[project] = (removals[project] ?? 0) + 1;
    removing[project] = removed.future;
    final given = givens.remove(project);
    readSources.remove(project);
    forget();
    try {
      try {
        await given?.done;
      } on Object {
        // Told to the call that gave the project; the removal follows it either way.
      }
      await http.call('DELETE', uri(project, const []), null, revision: false, wait: writeTimeout);
    } on PlanningRefusal catch (refusal) {
      if (refusal.name != 'NoSuchProject') rethrow;
    } finally {
      if (identical(removing[project], removed.future)) removing.remove(project);
      removed.complete();
    }
  }
}

import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';

import '../client.dart';
import '../models.dart';
import '../planning_limits.dart';
import '../story_work_order.dart';
import '../task_runs.dart';
import '../work_reply.dart';
import 'planner_address_file.dart';
import 'planner_link.dart';
import 'planning_json.dart';
import 'planning_watch.dart';
import 'project_calls.dart';
import 'signed_http.dart';

export 'planner_address_file.dart' show PlannerAddress;
export 'planner_link.dart' show PlannerNotProven, PlannerProofFailure;
export 'project_calls.dart' show PlannerProject, PlannerProjects;
export 'signed_http.dart' show PlannerAnswer, callPlanner;

/// The planner's board reads over HTTP, as its REST description gives them.
///
/// Before its first read of a project it tells the planner the project's repository (`PUT /projects/{project}`),
/// and again once when a read answers `NoSuchProject`, such as after the planner restarted. An
/// `application/problem+json` answer arrives as a [PlanningRefusal] named after `urn:porelo-planner:`; what the
/// planner does not offer yet - run reads, stops and reading decisions - as [PlanningUnsupported].
class HttpPlanningSource extends ChangeNotifier implements PlanningSource, PlanningReconnect, PlanningLimited {
  /// Calls the planner at [base], a loopback `http` address, signing under [token]; [projects] names each project's
  /// repository.
  ///
  /// Before its first request, and again after a connection error, a timeout, a stream it opens again or a 401, it
  /// has the listener prove the token, waiting at most [proofTimeout]; [address], when given, reads the address
  /// anew for each proof, as [fromAddressFile] reads the address file, and [base] and [token] are only the first.
  ///
  /// Each limit not given is its default times its group's factor in [limits]: [timeout], [writeTimeout] and
  /// [proofTimeout] follow `services`, [backoff] and [backoffMost] follow `retries`. [loadStale] and [silence] are
  /// built on the planner's own fixed intervals and follow none.
  HttpPlanningSource(
    Uri base,
    String token,
    this.projects, {
    this.label = 'planner',
    this.limits = PlanningLimits.ones,
    Duration? timeout,
    Duration? writeTimeout,
    this.loadStale = const Duration(seconds: 20),
    this.maxBody = 16 * 1024 * 1024,
    this.silence = const Duration(seconds: 45),
    Duration? backoff,
    Duration? backoffMost,
    Duration? proofTimeout,
    Future<PlannerAddress> Function()? address,
  }) : _first = base,
       timeout = timeout ?? limits.servicesOf(SignedHttp.defaultTimeout),
       writeTimeout = writeTimeout ?? limits.servicesOf(SignedHttp.defaultWriteTimeout),
       backoff = backoff ?? limits.retryPauseOf(SignedHttp.defaultBackoff),
       backoffMost = backoffMost ?? limits.retryPauseOf(SignedHttp.defaultBackoffMost) {
    final host = InternetAddress.tryParse(base.host);
    final bare = base.userInfo.isEmpty && !base.hasQuery && !base.hasFragment && (base.path == '' || base.path == '/');
    if (base.scheme != 'http' || host == null || !host.isLoopback || !base.hasPort || !bare) {
      throw ArgumentError.value(base.toString(), 'base', 'not an http address on the loopback interface');
    }
    if (!PlannerAddress.isToken(token)) {
      throw ArgumentError('the planner token is empty or malformed', 'token');
    }
    final fixed = PlannerAddress(base.port, token);
    _http = SignedHttp(
      PlannerLink(
        address ?? () async => fixed,
        host: base.host,
        timeout: this.timeout,
        proofTimeout: proofTimeout ?? limits.servicesOf(SignedHttp.defaultProofTimeout),
        backoff: this.backoff,
        backoffMost: this.backoffMost,
      ),
      timeout: this.timeout,
      maxBody: maxBody,
    );
    _calls = ProjectCalls(http: _http, projects: projects, writeTimeout: this.writeTimeout, base: () => this.base);
    _watches = PlannerWatches(
      calls: _calls,
      http: _http,
      loadStale: loadStale,
      silence: silence,
      backoff: this.backoff,
      backoffMost: this.backoffMost,
      changed: notifyListeners,
    );
  }

  /// Calls the planner whose address [address] gives, each limit its default times its group's factor in [limits].
  factory HttpPlanningSource.at(
    PlannerAddress address,
    PlannerProjects projects, {
    String label = 'planner',
    PlanningLimits limits = PlanningLimits.ones,
  }) => HttpPlanningSource(address.base, address.token, projects, label: label, limits: limits);

  /// Calls the planner this account runs, read from its address file under [runtimeDirectory], and read again before
  /// each proof, so a planner started anew on another port or with another token is found; each limit, the address
  /// file's read included, is its default times its group's factor in [limits].
  static Future<HttpPlanningSource> fromAddressFile(
    PlannerProjects projects, {
    String? runtimeDirectory,
    String label = 'planner',
    PlanningLimits limits = PlanningLimits.ones,
  }) async {
    final first = await PlannerAddress.read(runtimeDirectory: runtimeDirectory);
    return HttpPlanningSource(
      first.base,
      first.token,
      projects,
      label: label,
      limits: limits,
      address: () => PlannerAddress.read(runtimeDirectory: runtimeDirectory),
    );
  }

  /// The factors this source's limits follow, and those of each board made from it.
  @override
  final PlanningLimits limits;

  final Uri _first;

  /// The planner's base URI: the one proven last, or the first one given.
  Uri get base => _http.link.port == null ? _first : _first.replace(port: _http.link.port);

  /// Where each project's planning is kept.
  final PlannerProjects projects;

  @override
  final String label;

  /// How long one HTTP request may take, from connecting to the last byte of its answer; a source call that makes
  /// several requests, such as a snapshot or a retry after `NoSuchProject`, may take several times as long.
  final Duration timeout;

  /// How long a write may take in place of [timeout]: a move of a story with many issues writes each of them at the
  /// forge, and a planner's own answer, its refusal included, must reach the card rather than a wait that ran out.
  final Duration writeTimeout;

  /// How long a read the planner told may go untold before it counts as ended: it tells one every few seconds, and a
  /// read that ended without a word must not hold its bar.
  final Duration loadStale;

  /// The most bytes one answer may have, and one event of the stream.
  final int maxBody;

  /// How long the stream may stay without a line before its connection counts as lost; the planner sends one at
  /// least every 15 s.
  final Duration silence;

  /// The first wait before the stream is opened again; it doubles with each failure up to [backoffMost].
  final Duration backoff;

  /// The longest wait before the stream is opened again.
  final Duration backoffMost;

  /// How long the listener may take to prove it is this account's planner.
  Duration get proofTimeout => _http.link.proofTimeout;

  late final SignedHttp _http;
  late final ProjectCalls _calls;
  late final PlannerWatches _watches;
  final Map<(String, String, String, String), (PlannerProject, StoryWorkProposal)> _proposals = {};

  @override
  bool isReconnecting(String project) => _watches.isReconnecting(project);

  /// Closes the connections it holds; calls after it fail.
  void close() {
    _closed = true;
    _http.link.close();
  }

  /// Whether [close] ran, so a board read waiting for the planner's read asks no more.
  bool _closed = false;

  /// Whether a board read of [project] that the planner answered BoardLoading still has someone to show its progress
  /// to: the source is open and a watch of the project stands.
  bool _stillWatched(String project) => !_closed && _watches.watched(project);

  /// Never the token, so a log line or an error cannot show it.
  @override
  String toString() => 'HttpPlanningSource($label, $base)';

  /// Answers the board at once and again on each new revision, from the planner's event stream, opened again after
  /// a lost connection until the watch is cancelled; a refusal, or a connection not restored within [silence], ends
  /// it with an error.
  @override
  Stream<PlanningSnapshot> watchStories(String project) {
    return _watches.open(project);
  }

  @override
  Future<PlanningSnapshot> planningWorkflow(String project) => _snapshot(project);

  @override
  Future<PlanningSnapshot> stories(String project) => _snapshot(project);

  @override
  Future<PlanStoryDetail> getStory(String project, String story) async {
    final answer = await _calls.read(project, ['stories', PlanningJson.checked('story', story, PlanningJson.storyId)]);
    final PlanStoryDetail detail;
    try {
      detail = PlanStoryDetail.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered a story that cannot be read: ${error.message}',
      );
    }
    PlanningJson.workersNamed(detail.story?.issues ?? const []);
    return detail;
  }

  @override
  Future<PlanIssueList> listStoryIssues(String project, String story) async {
    final list = PlanIssueList.from(
      await _calls.read(project, ['stories', PlanningJson.checked('story', story, PlanningJson.storyId), 'issues']),
    );
    PlanningJson.workersNamed(list.issues);
    return list;
  }

  @override
  Future<PlanIssueList> listIssues(String project) async {
    final given = await _calls.told(project);
    for (var attempt = 0; attempt < 2; attempt++) {
      try {
        final list = PlanIssueList.from(
          await _calls.pages(project, ['issues'], 'issues', given: given, query: {'story': 'none'}),
        );
        PlanningJson.workersNamed(list.issues);
        return list;
      } on PlanningRefusal catch (refusal) {
        if (refusal.name != 'PageChanged') rethrow;
      }
    }
    throw const PlanningRefusal('RevisionMoved', {}, 'the board changed while it was read; read it again');
  }

  @override
  Future<String> setStoryIssues(String project, String story, List<String> issues, Map<String, String> seen) async {
    final answer = await _calls.write(
      project,
      ['stories', PlanningJson.checked('story', story, PlanningJson.storyId), 'issues'],
      {
        'issues': [for (final issue in issues) PlanningJson.checked('issue', issue, PlanningJson.issueId)],
        'seen': PlanningJson.seenOf(seen),
      },
      method: 'PUT',
    );
    return answer['revision'] as String;
  }

  @override
  Future<String> addUnlistedIssue(String project, String issue, Map<String, String> seen) async {
    final answer = await _calls.write(
      project,
      ['items'],
      {'issue': PlanningJson.checked('issue', issue, PlanningJson.trackerId), 'seen': PlanningJson.seenOf(seen)},
    );
    return answer['revision'] as String;
  }

  @override
  Future<String> resendSave(String project, String save) async {
    final answer = await _calls.write(project, [
      'saves',
      PlanningJson.checked('save', save, PlanningJson.saveId),
      'resend',
    ], null);
    return answer['revision'] as String;
  }

  /// Removes [project] from the planner, so it no longer opens or polls it, not even after its next start, and
  /// forgets what this source told or read of it. A project the planner does not know counts as removed. A save of
  /// it that did not end in time throws [PlanningRefusal] `WorkRecordUnavailable`; the project is removed all the
  /// same and the save goes on alone. The same refusal for a planner that cannot write its kept projects leaves the
  /// project at the planner as it was.
  ///
  /// The planner ends the project's queued saves first, so the call waits as long as a write. A give of the project
  /// under way is awaited first, the project's watches end with `NoSuchProject`, and a call begun before the removal
  /// is refused as `ProjectChanged` where it would give the planner the project again.
  Future<void> deleteProject(String project) async {
    PlanningJson.checked('project', project, PlanningJson.projectName);
    await _calls.remove(
      project,
      forget: () {
        _proposals.removeWhere((key, _) => key.$1 == project);
        _watches.removed(project);
      },
    );
  }

  @override
  Future<void> dropSave(String project, String save) async {
    await _calls.write(
      project,
      ['saves', PlanningJson.checked('save', save, PlanningJson.saveId)],
      null,
      method: 'DELETE',
      answers: false,
    );
  }

  @override
  Future<PlanningTracker> setItemsDirectory(String project, String? directory, Map<String, String> seen) async {
    if (directory != null) {
      if (planningDirectoryFault(directory) case final fault?) {
        throw PlanningRefusal('ItemsDirectoryRefused', {'project': project}, fault);
      }
    }
    final answer = await _calls.write(
      project,
      ['tracker', 'items'],
      {'directory': directory, 'seen': PlanningJson.seenOf(seen)},
      method: 'PUT',
      revision: false,
    );
    final tracker = PlanningTracker.from(answer);
    if (tracker == null) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a tracker it cannot name');
    }
    return tracker;
  }

  @override
  Future<PlanIssueDetail> getIssue(String project, String issue) async {
    final detail = PlanIssueDetail.from(
      await _calls.read(project, ['issues', PlanningJson.checked('issue', issue, PlanningJson.issueId)]),
    );
    PlanningJson.workersNamed([?detail.issue]);
    return detail;
  }

  @override
  Future<PlanningMovePreview> previewMoves(String project, List<PlanningMove> moves) async {
    final answer = await _calls.write(
      project,
      ['moves', 'preview'],
      {
        'moves': [for (final move in moves) move.toMap()],
      },
    );
    final preview = PlanningMovePreview.from(answer);
    // A preview the window cannot read must never let a move go out unasked.
    if (!PlanningJson.digestHex.hasMatch(preview.digest) ||
        planningTargets(answer['targets']) == null ||
        preview.targets.values.any((version) => !PlanningJson.versionId.hasMatch(version)) ||
        answer['issues'] is! List ||
        answer['warnings'] is! List ||
        (answer['warnings'] as List).any((warning) => warning is! Map<String, dynamic>)) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not answer a readable preview of the move.');
    }
    return preview;
  }

  @override
  Future<PlanningMoveResult> saveMoves(
    String project,
    List<PlanningMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
  }) async {
    final answer = await _calls.write(
      project,
      ['moves'],
      {
        'seen': PlanningJson.seenOf(seen),
        'moves': [for (final move in moves) move.toMap()],
        'digest': digest,
        'confirm': confirm,
      },
    );
    final moved = answer['moved'];
    if ((answer['revision'] as String).trim().isEmpty ||
        moved is! List ||
        moved.any((item) => item is! String || !PlanningJson.issueId.hasMatch(item)) ||
        moved.toSet().length != moved.length) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not confirm the saved revision and moved issues.');
    }
    // Every task a confirmed save stopped must be ended, so an answer that names them unreadably is refused whole.
    if (!PlanningJson.stoppedReadable(answer['stopped'])) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not say which runs the save stopped.');
    }
    return PlanningMoveResult.from(answer);
  }

  @override
  Future<PlanningCorrectionPreview> previewCorrection(String project, PlanningCorrection correction) async {
    final answer = await _calls.write(project, ['corrections', 'preview'], PlanningJson.correction(correction));
    final preview = PlanningCorrectionPreview.from(answer);
    // A preview the window cannot read, or one of another change than asked, must never let a correction go out.
    if (!PlanningJson.digestHex.hasMatch(preview.digest) ||
        planningTargets(answer['targets']) == null ||
        preview.targets.values.any((version) => !PlanningJson.versionId.hasMatch(version)) ||
        answer['to'] is! String ||
        answer['from'] is! String ||
        // Every call a repository's correction makes is shown before the person confirms it.
        PlanLabelCall.readAll(answer['calls']) == null ||
        !preview.answers(correction)) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not answer a readable preview of the correction.');
    }
    return preview;
  }

  @override
  Future<PlanningCorrectionSaved> saveCorrection(
    String project,
    PlanningCorrection correction,
    Map<String, String> seen, {
    required String digest,
  }) async {
    final answer = await _calls.write(
      project,
      ['corrections'],
      {
        ...PlanningJson.correction(correction),
        'seen': PlanningJson.seenOf(seen),
        'digest': PlanningJson.checked('digest', digest, PlanningJson.digestHex),
      },
    );
    if ((answer['revision'] as String).trim().isEmpty) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not confirm the saved revision.');
    }
    return PlanningCorrectionSaved.from(answer);
  }

  @override
  Future<PlanningIssueAdded> createIssue(
    String project,
    String repository,
    String title,
    String mustBeTrue,
    String? size,
    Map<String, String> seen, {
    IssueWorker worker = IssueWorker.agent,
    String? task,
    bool confirm = false,
  }) async {
    final answer = await _calls.write(
      project,
      ['issues'],
      {
        'repository': PlanningJson.checked('repository', repository, PlanningJson.projectName),
        'title': title,
        'mustBeTrue': mustBeTrue,
        'size': ?size,
        'worker': worker.wire,
        'seen': PlanningJson.seenOf(seen),
        'task': ?task,
        if (confirm) 'confirm': true,
      },
    );
    final id = answer['id'];
    if (id is! String || !PlanningJson.issueId.hasMatch(id)) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not confirm the new issue\'s id.');
    }
    return PlanningIssueAdded(id: id, revision: answer['revision'] as String);
  }

  @override
  Future<String> setPriority(String project, String story, String priority, Map<String, String> seen) async {
    if (!planningPriorities.contains(priority)) {
      throw PlanningRefusal('PriorityNotAllowed', {'story': story}, 'the priority is none of $planningPriorities');
    }
    final answer = await _calls.write(
      project,
      ['stories', PlanningJson.checked('story', story, PlanningJson.storyId), 'priority'],
      {'priority': priority, 'seen': PlanningJson.seenOf(seen)},
      method: 'PUT',
    );
    return answer['revision'] as String;
  }

  @override
  Future<String> setIssuePriority(String project, String issue, String priority, Map<String, String> seen) async {
    if (!planningPriorities.contains(priority)) {
      throw PlanningRefusal('PriorityNotAllowed', {'issue': issue}, 'the priority is none of $planningPriorities');
    }
    final answer = await _calls.write(
      project,
      ['issues', PlanningJson.checked('issue', issue, PlanningJson.issueId), 'fields'],
      {'priority': priority, 'seen': PlanningJson.seenOf(seen)},
      method: 'PUT',
    );
    return answer['revision'] as String;
  }

  @override
  Future<String> setLabels(
    String project,
    String item,
    List<String> labels,
    Map<String, String> seen, {
    required bool story,
  }) async {
    final id = story
        ? PlanningJson.checked('story', item, PlanningJson.storyId)
        : PlanningJson.checked('issue', item, PlanningJson.issueId);
    final asked = <String>{};
    for (final label in labels) {
      // The planner sets only the topic labels; a name outside them or given twice is never sent.
      if (!planningTopicLabels.contains(label) || !asked.add(label)) {
        throw PlanningRefusal('LabelNotAllowed', {
          'item': item,
          'label': planningTopicLabels.contains(label) ? label : PlanningJson.labelShown(label),
        }, 'the label is none of $planningTopicLabels, or named twice');
      }
    }
    final answer = await _calls.write(
      project,
      [story ? 'stories' : 'issues', id, 'text'],
      {'labels': labels, 'seen': PlanningJson.seenOf(seen)},
      method: 'PUT',
    );
    return answer['revision'] as String;
  }

  @override
  Future<PlanningWorkerSaved> setWorker(
    String project,
    String issue,
    IssueWorker worker,
    Map<String, String> seen,
  ) async {
    final answer = await _calls.write(
      project,
      ['issues', PlanningJson.checked('issue', issue, PlanningJson.issueId), 'worker'],
      {'worker': worker.wire, 'seen': PlanningJson.seenOf(seen)},
      method: 'PUT',
    );
    return PlanningWorkerSaved(revision: answer['revision'] as String);
  }

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async {
    final answer = await _calls.write(
      project,
      ['stories', PlanningJson.checked('story', story, PlanningJson.storyId), 'proposal'],
      {'to': to, 'issues': ?issues},
    );
    try {
      final proposal = StoryWorkOrder.readProposal(answer);
      _proposals[(project, story, to, PlanningJson.chosen(issues))] = (_calls.givens[project]!.source, proposal);
      // The expected defaults must not be changeable through a proposal handed to a caller.
      return StoryWorkOrder.readProposal(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    // Capture the decision before yielding, since a dialog may keep mutable choice collections.
    PlanningJson.seenOf(request.seen);
    final body = jsonDecode(jsonEncode(request.toMap())) as Map<String, dynamic>;
    final supplied = StoryWorkProposal.from(
      jsonDecode(
        jsonEncode({
          'revision': '',
          'modes': [request.mode],
          'repositories': [for (final repo in request.proposedRepositories) repo.toMap()],
        }),
      ) as Map<String, dynamic>,
    );
    final project = request.project;
    PlanningJson.checked('story', request.story, PlanningJson.storyId);
    final given = await _calls.bound(project);
    var saved = _proposals[(project, request.story, request.to, PlanningJson.chosen(request.issues))];
    if (saved != null && saved.$1 != given.source) {
      throw const PlanningRefusal('ProjectChanged', {}, 'The proposal belongs to a different project repository.');
    }
    if (saved == null) {
      if (supplied.repositories.isNotEmpty) {
        saved = (given.source, supplied);
      } else {
        await proposeStoryWork(project, request.story, request.to, issues: request.issues);
        saved = _proposals[(project, request.story, request.to, PlanningJson.chosen(request.issues))]!;
      }
    }
    final captured = StoryWorkRequest(
      project: project,
      story: request.story,
      to: request.to,
      mode: request.mode,
      seen: Map.unmodifiable(request.seen),
      subAgents: const [],
      proposedRepositories: body['repositories'] == null
          ? const []
          : (body['repositories'] as List).cast<Map<String, dynamic>>().map(PlanRepositoryWork.from).toList(),
    );
    final answer = await _calls.write(project, ['stories', request.story, 'work'], body);
    try {
      return StoryWorkOrder.from(answer, request: captured, proposal: saved.$2);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<String?> refreshProject(String project) async {
    // A fetch changes no state, so it follows a changed repository as a read does; Reload depends on that.
    final given = await _calls.told(project);
    final uri = _calls.uri(project, const ['refresh']);
    Map<String, dynamic> answer;
    // Its revision is checked here: null only for a tracked project that holds no board yet, whose read goes on and
    // whose board comes on the watch.
    try {
      answer = await _calls.http.call('POST', uri, null, revision: false);
    } on PlanningRefusal catch (refusal) {
      if (refusal.name != 'NoSuchProject') rethrow;
      await _calls.retell(project, given);
      answer = await _calls.http.call('POST', uri, null, revision: false);
    }
    await _calls.stillBound(project, given);
    final revision = answer['revision'];
    if (!answer.containsKey('revision') || revision != null && (revision is! String || revision.trim().isEmpty)) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner\'s answer is not a JSON object with a revision');
    }
    return revision as String?;
  }

  @override
  Future<String> refreshItem(String project, String item) async {
    // A read anew changes no state, so it follows a changed repository as a read does, as refreshProject does.
    final given = await _calls.told(project);
    final uri = _calls.uri(project, ['items', PlanningJson.checked('item', item, PlanningJson.itemId), 'refresh']);
    Map<String, dynamic> answer;
    // It may read the whole project first, when no board is held yet or the project's files changed: it waits as
    // long as a write does.
    try {
      answer = await _calls.http.call('POST', uri, null, wait: writeTimeout);
    } on PlanningRefusal catch (refusal) {
      if (refusal.name != 'NoSuchProject') rethrow;
      await _calls.retell(project, given);
      answer = await _calls.http.call('POST', uri, null, wait: writeTimeout);
    }
    await _calls.stillBound(project, given);
    return answer['revision'] as String;
  }

  @override
  Future<PlanningTaskOrder> discussIdea(String project, String idea) async {
    // The offer is not bound to the store, so its answer carries no revision.
    final answer = await _calls.write(project, ['ideas', 'discussion'], {'idea': idea}, revision: false);
    try {
      final task = PlanningTaskOrder.from(answer);
      if (!task.discussion) throw const FormatException('The planner answered a task that is no discussion.');
      return task;
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<StoryWorkStatus> getStoryWork(String project, String story) async {
    final answer = await _calls.runRead(project, [
      'stories',
      PlanningJson.checked('story', story, PlanningJson.storyId),
      'work',
    ]);
    final status = _status(answer, nullable: true);
    PlanningRun.on(this, project, story).observe(status.work);
    return status;
  }

  @override
  Future<StoryWorkStatus> stopStoryWork(String project, String story, {String? run}) async {
    PlanningJson.checked('story', story, PlanningJson.storyId);
    final local = PlanningRun.on(this, project, story)..cancel();
    final answer = await _calls.write(
      project,
      ['stories', story, 'work', 'stop'],
      run == null ? null : {'run': run},
      revision: false,
    );
    final status = _status(answer, nullable: true);
    local.observe(status.work);
    return status;
  }

  StoryWorkStatus _status(Map<String, dynamic> answer, {required bool nullable}) {
    try {
      if (!answer.containsKey('work') || !nullable && answer['work'] == null) {
        throw const FormatException('The work record was not reported.');
      }
      if (answer['work'] != null) readWork(answer['work']);
      return StoryWorkStatus.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<PlanningIssueDetail> getPlanningIssue(String project, String issue) async {
    final answer = await _calls.runRead(project, [
      'issues',
      PlanningJson.checked('issue', issue, PlanningJson.issueId),
    ], revision: true);
    if (answer['issue'] is! Map<String, dynamic> || (answer['issue'] as Map)['id'] != issue) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner answered a different issue.');
    }
    final detail = PlanningIssueDetail.from(answer);
    PlanningJson.workersNamed([detail.issue]);
    return detail;
  }

  @override
  Future<TaskEventResolution> taskEvent(
    String project,
    String task,
    PlanningTaskEvent event, {
    required String offer,
    required String container,
    required String machine,
    PlanningTaskEnded? ended,
    List<PlanningLanding> landed = const [],
    PlanningStartRefusal? refusal,
  }) async {
    // A task is a URL component; the machine is only a JSON value and is preserved verbatim.
    if (!validTaskLabel(task)) throw const PlanningRefusal('InvalidName', {}, 'The task name is invalid.');
    checkLanded(event, landed);
    checkRefused(event, container, refusal);
    final answer = await _calls.write(
      project,
      ['tasks', task, 'events'],
      {
        'offer': offer,
        'event': event.name.toUpperCase(),
        if (event != PlanningTaskEvent.refused) 'container': container,
        'machine': machine,
        if (ended != null) 'ended': ended.toMap(),
        if (event == PlanningTaskEvent.landed) 'landed': [for (final landing in landed) landing.toMap()],
        if (refusal != null) 'refusal': refusal.toMap(),
      },
    );
    try {
      return TaskEventResolution.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<ReadingResolution> resolveIssueReading(
    String project,
    String story,
    String issue,
    int round,
    String choice,
    Map<String, String> seen, {
    String? comment,
    PlanningRework? rework,
  }) async {
    PlanningJson.checked('story', story, PlanningJson.storyId);
    final run = PlanningRun.on(this, project, story);
    try {
      final answer = await _calls.write(
        project,
        ['issues', PlanningJson.checked('issue', issue, PlanningJson.issueId), 'reading'],
        {
          'story': story,
          'round': round,
          'choice': choice,
          'comment': comment ?? '',
          'seen': PlanningJson.seenOf(seen),
          ...?rework?.wire,
        },
      );
      final resolution = ReadingResolution.from(answer);
      resolution.checkDecision(issue, choice);
      PlanningJson.workersNamed([?resolution.issue]);
      run.observe(resolution.work);
      return resolution;
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    } on PlanningRefusal catch (error) {
      if (error.name == 'SaveRefused') run.cancel();
      rethrow;
    }
  }

  /// The workflow and the stories read at one revision, read once more when the store moved between the two.
  Future<PlanningSnapshot> _snapshot(String project) async {
    final given = await _calls.told(project);
    Map<String, dynamic>? workflow;
    Map<String, dynamic>? board;
    PlanningLoad? told;
    var movedAt = DateTime.now();
    for (var attempt = 0; attempt < 2; attempt++) {
      try {
        final readWorkflow = await _calls.read(project, ['workflow']);
        final readBoard = await _calls.pages(project, ['stories'], 'stories', given: given);
        if (readWorkflow['revision'] != readBoard['revision']) continue;
        workflow = readWorkflow;
        board = readBoard;
        break;
      } on PlanningRefusal catch (refusal) {
        if (refusal.name == 'BoardLoading') {
          // The planner reads the board whole and holds none yet: the read is shown going on, and asked again
          // after the wait the planner names, until its board comes or the read is told no more.
          // Nobody shows the read any more: the caller is gone, so the answer is its own and nothing asks again.
          if (!_stillWatched(project)) rethrow;
          final load = PlanningJson.loadOf(refusal);
          final now = DateTime.now();
          if (load != null && !PlanningJson.sameLoad(load, told)) movedAt = now;
          if (now.difference(movedAt) >= loadStale) rethrow;
          told = load ?? told;
          if (told != null) _watches.toldLoading(project, told);
          await Future<void>.delayed(PlanningJson.retryAfter(refusal));
          if (!_stillWatched(project)) rethrow;
          attempt--;
          continue;
        }
        if (refusal.name != 'PageChanged') rethrow;
      }
    }
    if (workflow == null || board == null) {
      throw const PlanningRefusal('RevisionMoved', {}, 'the board changed while it was read; read it again');
    }
    await _calls.stillBound(project, given);
    _calls.readSources[project] = given.source;
    final PlanningSnapshot snapshot;
    try {
      snapshot = PlanningSnapshot.from({...workflow, 'stories': board['stories'], 'open': board['open']});
    } on FormatException catch (error) {
      // A task whose role cannot be read, which the contract requires, refuses the whole board.
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered a board that cannot be read: ${error.message}',
      );
    }
    if (snapshot.tracker == null) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a workflow without a tracker it can name');
    }
    PlanningJson.workersNamed(snapshot.stories.expand((story) => story.issues));
    return snapshot;
  }
}

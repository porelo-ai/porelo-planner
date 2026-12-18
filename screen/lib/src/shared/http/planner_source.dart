import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';

import '../client.dart';
import '../models.dart';
import '../planning_limits.dart';
import '../../plans/project_work.dart';
import '../planning_machines.dart';
import '../../plans/plan_draft.dart';
import '../../plans/plan_durations.dart';
import '../../plans/plan_events.dart';
import '../../plans/plan_read.dart';
import '../../plans/story_work_order.dart';
import '../../plans/task_runs.dart';
import '../../plans/work_reply.dart';
import 'planner_link.dart';
import 'planning_json.dart';
import 'planning_watch.dart';
import 'project_calls.dart';
import 'planner_http.dart';

export 'planner_link.dart'
    show PlannerLink, PlannerOpen, plannerRefusalOf, plannerRefusalOfBlock, plannerService, plannerSocket;
export 'planner_http.dart' show PlannerAnswer, callPlanner;

class _Moves extends ChangeNotifier {
  void moved() => notifyListeners();
}

/// The planner's board reads over HTTP, as its REST description gives them.
///
/// Each call goes straight to `projects/{project}/...`: the planner lists the projects itself, and a project it does
/// not list is its `NoSuchProject` answer. An `application/problem+json` answer arrives as a [PlanningRefusal] named
/// after `urn:porelo-planner:`; what the planner does not offer yet - run reads, stops and reading decisions - as
/// [PlanningUnsupported].
class HttpPlanningSource extends ChangeNotifier
    implements PlanningSource, PlanningReconnect, PlanningLimited, PlanningProjectWork, PlanningPlan {
  /// Calls the planner over the sockets [open] gives, such as the window's [BlockConnection.open] to the planner's
  /// socket of [machine].
  ///
  /// Each limit not given is its default times its group's factor in [limits]: [timeout] and [writeTimeout] follow
  /// `services`, [backoff] and [backoffMost] follow `retries`. [loadStale] and [silence] are built on the planner's
  /// own fixed intervals and follow none.
  HttpPlanningSource(
    PlannerOpen open, {
    this.label = 'planner',
    this.machine = 'this computer',
    this.limits = PlanningLimits.ones,
    Duration? timeout,
    Duration? writeTimeout,
    this.loadStale = const Duration(seconds: 20),
    this.maxBody = 16 * 1024 * 1024,
    this.silence = const Duration(seconds: 45),
    Duration? backoff,
    Duration? backoffMost,
  }) : timeout = timeout ?? limits.servicesOf(PlannerHttp.defaultTimeout),
       writeTimeout = writeTimeout ?? limits.servicesOf(PlannerHttp.defaultWriteTimeout),
       backoff = backoff ?? limits.retryPauseOf(PlannerHttp.defaultBackoff),
       backoffMost = backoffMost ?? limits.retryPauseOf(PlannerHttp.defaultBackoffMost) {
    _http = PlannerHttp(
      PlannerLink(open, machine: machine, timeout: this.timeout),
      timeout: this.timeout,
      maxBody: maxBody,
    );
    _calls = ProjectCalls(http: _http, writeTimeout: this.writeTimeout, base: () => base);
    _watches = PlannerWatches(
      calls: _calls,
      http: _http,
      loadStale: loadStale,
      silence: silence,
      backoff: this.backoff,
      backoffMost: this.backoffMost,
      changed: notifyListeners,
      boardMoved: _boardsMoved.moved,
    );
  }

  /// The machine the planner runs on, as a refusal names it.
  final String machine;

  /// The factors this source's limits follow, and those of each board made from it.
  @override
  final PlanningLimits limits;

  /// The planner's base URI, its host `localhost` on whichever socket the window opens.
  Uri get base => PlannerLink.base;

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

  late final PlannerHttp _http;
  late final ProjectCalls _calls;
  late final PlannerWatches _watches;
  final _boardsMoved = _Moves();

  /// Tells when the planner's stream of a project brought a new board, so what it counts of the person's items may
  /// have changed.
  Listenable get boardsMoved => _boardsMoved;
  final Map<(String, String, String, String), StoryWorkProposal> _proposals = {};

  @override
  bool isReconnecting(String project) => _watches.isReconnecting(project);

  /// Closes the connections it holds; calls after it fail.
  void close() {
    _closed = true;
    // The watches end first, so none opens its stream again on the client that is closed.
    _watches.close(const PlanningRefusal('PlannerUnreachable', {}, 'the connection to the planner was closed'));
    _http.link.close();
  }

  /// Whether [close] ran, so a board read waiting for the planner's read asks no more.
  bool _closed = false;

  /// Whether a board read of [project] that the planner answered BoardLoading still has someone to show its progress
  /// to: the source is open and a watch of the project stands.
  bool _stillWatched(String project) => !_closed && _watches.watched(project);

  @override
  String toString() => 'HttpPlanningSource($label, $machine)';

  /// Answers the board at once and again on each new revision, from the planner's event stream, opened again after
  /// a lost connection until the watch is cancelled; a refusal, or a connection not restored within [silence], ends
  /// it with an error.
  @override
  Stream<PlanningSnapshot> watchStories(String project) {
    return _watches.open(project);
  }

  @override
  Future<PlanningSnapshot> planningWorkflow(String project) => _workflow(project);

  /// Reads `GET /projects/{project}/plans/{plan}?placements=true` of the plan named, else first `GET
  /// /projects/{project}/plans` and then that of the newest running plan it lists, else of the newest; neither answers
  /// a revision. A project that lists no plan is refused as `NoPlan`, and an answer that cannot be read is the
  /// planner's `BadAnswer`.
  @override
  Future<PlanRead> readPlan(String project, {String? plan}) async {
    if (plan != null) return _readPlan(project, plan);
    final listed = await _calls.read(project, ['plans'], revision: false);
    final String id;
    try {
      id = _shownPlan(listed);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner answered plans that cannot be read: ${error.message}');
    } on TypeError {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner answered plans that cannot be read');
    }
    return _readPlan(project, id);
  }

  /// The id of the plan the screen shows of a list as getProjectPlans answers it, in the order the plans started: the
  /// newest running one, else the newest.
  static String _shownPlan(Map<String, dynamic> listed) {
    final plans = (listed['plans'] as List<dynamic>).cast<Map<String, dynamic>>();
    if (plans.isEmpty) throw const PlanningRefusal('NoPlan', {}, 'The project has no plan.');
    final running = plans.where((plan) => plan['state'] == 'RUNNING');
    final shown = running.isNotEmpty ? running.last : plans.last;
    final id = shown['id'];
    if (id is! String || id.isEmpty) throw const FormatException('a plan without its id');
    return id;
  }

  /// Reads `GET /projects/{project}/plans/{plan}?placements=true`, which answers no revision; an answer that cannot be
  /// read is the planner's `BadAnswer`.
  Future<PlanRead> _readPlan(String project, String plan) async {
    final answer = await _calls.read(project, ['plans', plan], query: {'placements': 'true'}, revision: false);
    try {
      return PlanRead.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner answered a plan that cannot be read: ${error.message}');
    }
  }

  @override
  Future<PlanDurations> readDurations(String project) async {
    final rows = <List<Object?>>[];
    String? after;
    for (var pages = 0; ; pages++) {
      if (pages == 100) throw PlanningRefusal('BadAnswer', const {}, 'the planner answered durations without an end');
      final answer = await _calls.write(
        project,
        ['query', 'plans'],
        {'text': planDurationsQuery, 'after': after},
        revision: false,
      );
      try {
        for (final row in answer['rows'] as List<dynamic>) {
          rows.add(List<Object?>.of(row as List<dynamic>));
        }
        after = answer['next'] as String?;
      } on TypeError {
        throw PlanningRefusal('BadAnswer', const {}, 'the planner answered durations that cannot be read');
      }
      if (after == null) break;
    }
    try {
      return PlanDurations.fromRows(rows);
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered durations that cannot be read: ${error.message}',
      );
    }
  }

  /// Reads `GET /projects/{project}/plans/{plan}/events`, which answers no revision.
  @override
  Future<PlanEventsPage> readPlanEvents(String project, String plan, {required int since}) async {
    final answer = await _calls.read(project, ['plans', plan, 'events'], query: {'since': '$since'}, revision: false);
    try {
      return PlanEventsPage.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered plan events that cannot be read: ${error.message}',
      );
    }
  }

  /// Sends `PUT /projects/{project}/plans/{plan}/name`, which answers the plan without its placements and no board
  /// revision; an answer that cannot be read is the planner's `BadAnswer`.
  @override
  Future<PlanRead> renamePlan(String project, String plan, String name, int seen) async {
    final answer = await _calls.write(
      project,
      ['plans', plan, 'name'],
      {
        'name': name,
        'seen': {'revision': seen},
      },
      revision: false,
      method: 'PUT',
    );
    try {
      return PlanRead.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner answered a plan that cannot be read: ${error.message}');
    }
  }

  /// Sends `PATCH /projects/{project}/plans/{plan}/inputs` with the plan's order alone, which answers the placements
  /// the planner laid; the plan is read anew to draw them. The planner's `issueOrder` names issues, so each group of
  /// [issues] gives its issue, the part after its story.
  @override
  Future<void> orderPlan(String project, String plan, List<String> issues, int seen) async {
    await _calls.write(
      project,
      ['plans', plan, 'inputs'],
      {
        'issueOrder': [for (final group in issues) group.split(':').last],
        'seen': {'revision': seen},
      },
      revision: false,
      method: 'PATCH',
    );
  }

  /// Sends `PATCH /projects/{project}/plans/{plan}/inputs` with the inputs [inputs] names alone, which answers the
  /// placements the planner laid; the plan is read anew to draw them.
  @override
  Future<void> setPlanInputs(String project, String plan, PlanInputsSet inputs, int seen) async {
    await _calls.write(
      project,
      ['plans', plan, 'inputs'],
      {
        ...inputs.toJson(),
        'seen': {'revision': seen},
      },
      revision: false,
      method: 'PATCH',
    );
  }

  /// Sends `POST /projects/{project}/plans` with the draft's issues, which answers the new draft and no revision.
  @override
  Future<PlanDraft> createDraft(String project, List<PlanDraftIssue> issues) async => _draft(
    await _calls.write(
      project,
      ['plans'],
      {
        'issues': [for (final issue in issues) issue.toJson()],
      },
      revision: false,
    ),
  );

  /// Reads `GET /projects/{project}/plans/{plan}/draft`, which answers no revision.
  @override
  Future<PlanDraft> readDraft(String project, String plan) async =>
      _draft(await _calls.read(project, ['plans', plan, 'draft'], revision: false));

  /// Sends `PUT /projects/{project}/plans/{plan}/draft` with the draft's issues and the revision seen, which answers
  /// the draft and no revision.
  @override
  Future<PlanDraft> putDraft(String project, String plan, List<PlanDraftIssue> issues, int seen) async => _draft(
    await _calls.write(
      project,
      ['plans', plan, 'draft'],
      {
        'issues': [for (final issue in issues) issue.toJson()],
        'seen': {'revision': seen},
      },
      revision: false,
      method: 'PUT',
    ),
  );

  /// Sends `DELETE /projects/{project}/plans/{plan}/draft?seen=<seen>`, which answers 204.
  @override
  Future<void> deleteDraft(String project, String plan, int seen) async {
    await _calls.http.call(
      'DELETE',
      _calls.uri(project, ['plans', plan, 'draft']).replace(queryParameters: {'seen': '$seen'}),
      null,
      revision: false,
      wait: _calls.writeTimeout,
    );
  }

  /// A draft the planner answered; one that cannot be read is the planner's `BadAnswer`.
  static PlanDraft _draft(Map<String, dynamic> answer) {
    try {
      return PlanDraft.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered a draft that cannot be read: ${error.message}',
      );
    }
  }

  /// Reads `GET /plans` at the planner's root, which answers every plan of the machine and no revision; an answer that
  /// cannot be read is the planner's `BadAnswer`.
  @override
  Future<PlansList> readPlans() async {
    final answer = await _http.call('GET', base.replace(pathSegments: const ['plans']), null, revision: false);
    try {
      return PlansList.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner answered plans that cannot be read: ${error.message}');
    }
  }

  /// Sends `POST /projects/{project}/plans/{plan}/release` with the revision seen, which answers the plan as it
  /// started with each order and no revision; an answer that cannot be read is the planner's `BadAnswer`.
  @override
  Future<PlanReleased> releasePlan(String project, String plan, int seen) async {
    final answer = await _calls.write(
      project,
      ['plans', plan, 'release'],
      {
        'seen': {'revision': seen},
      },
      revision: false,
    );
    try {
      return PlanReleased.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered a release that cannot be read: ${error.message}',
      );
    }
  }

  /// Sends `POST /projects/{project}/plans/{plan}/end` with the revision seen, which answers the plan as it then stands
  /// and no revision; an answer that cannot be read is the planner's `BadAnswer`.
  @override
  Future<PlanRead> endPlan(String project, String plan, int seen) async {
    final answer = await _calls.write(
      project,
      ['plans', plan, 'end'],
      {
        'seen': {'revision': seen},
      },
      revision: false,
    );
    try {
      return PlanRead.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner answered a plan that cannot be read: ${error.message}');
    }
  }

  /// Reads `GET /projects/{project}/work`, which answers no revision; an answer that cannot be read is the planner's
  /// `BadAnswer`.
  @override
  Future<ProjectWorkRead> readProjectWork(String project) async {
    final answer = await _calls.read(project, ['work'], revision: false);
    try {
      return ProjectWorkRead.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered running work that cannot be read: ${error.message}',
      );
    }
  }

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

  /// The projects the planner lists, in its order.
  Future<List<PlanningProjectEntry>> listProjects() async {
    final rows = await _http.array(base.replace(pathSegments: ['projects']));
    try {
      return [
        for (final row in rows)
          if (row is Map<String, dynamic>)
            PlanningProjectEntry.fromJson(row)
          else
            throw const FormatException('The planner listed a project that is no object'),
      ];
    } on FormatException catch (error) {
      throw _unreadableProjects(error.message);
    } on ArgumentError catch (error) {
      throw _unreadableProjects('${error.message}');
    }
  }

  PlanningRefusal _unreadableProjects(String why) =>
      PlanningRefusal('BadAnswer', const {}, 'the planner answered projects that cannot be read: $why');

  /// Reads `GET /projects/{project}/saves`: the held saves in the planner's line order; an answer that cannot be read
  /// is the planner's `BadAnswer`.
  @override
  Future<List<PlanHeldSave>> listHeldSaves(String project) async {
    final answer = await _calls.read(project, ['saves'], revision: false);
    try {
      final rows = answer['saves'];
      if (rows is! List) throw const FormatException('the answer names no list of saves');
      final saves = <PlanHeldSave>[];
      for (final row in rows) {
        if (row is! Map<String, dynamic>) throw const FormatException('a held save is no object');
        final held = PlanHeldSave.from(row);
        if (held.id.isNotEmpty) saves.add(held);
      }
      return List.unmodifiable(saves);
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered held saves that cannot be read: ${error.message}',
      );
    }
  }

  /// Reads `GET /projects/{project}/saves/{save}`; an answer that is no save state is the planner's `BadAnswer`.
  @override
  Future<PlanSaveState> readSave(String project, String save) async {
    final answer = await _calls.read(project, [
      'saves',
      PlanningJson.checked('save', save, PlanningJson.saveId),
    ], revision: false);
    if (answer['id'] is! String || answer['state'] is! String) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a save state that cannot be read');
    }
    return PlanSaveState.from(answer);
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
  Future<PlanningSaveQueued> saveMoves(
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
      revision: false,
    );
    final save = answer['save'];
    final items = answer['items'];
    // A save that changes nothing names no save and every item UNCHANGED; any item QUEUED names its save.
    if ((save != null && (save is! String || !PlanningJson.saveId.hasMatch(save))) ||
        items is! List ||
        items.any(
          (item) =>
              item is! Map<String, dynamic> ||
              item['id'] is! String ||
              !PlanningJson.issueId.hasMatch(item['id'] as String) ||
              (item['state'] != 'QUEUED' && item['state'] != 'UNCHANGED'),
        ) ||
        (save == null && items.any((item) => (item as Map<String, dynamic>)['state'] == 'QUEUED'))) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not confirm the queued save and its items.');
    }
    // Every task a confirmed save stopped must be ended, so an answer that names them unreadably is refused whole.
    if (!PlanningJson.stoppedReadable(answer['stopped'])) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not say which runs the save stopped.');
    }
    return PlanningSaveQueued.from(answer);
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
    String? proposedBy,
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
        'proposedBy': ?proposedBy,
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
      _proposals[(project, story, to, PlanningJson.chosen(issues))] = proposal;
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
    var saved = _proposals[(project, request.story, request.to, PlanningJson.chosen(request.issues))];
    if (saved == null) {
      if (supplied.repositories.isNotEmpty) {
        saved = supplied;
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
      return StoryWorkOrder.from(answer, request: captured, proposal: saved);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<String?> refreshProject(String project) async {
    // Its revision is checked here: null only for a tracked project that holds no board yet, whose read goes on and
    // whose board comes on the watch.
    final answer = await _calls.http.call('POST', _calls.uri(project, const ['refresh']), null, revision: false);
    final revision = answer['revision'];
    if (!answer.containsKey('revision') || revision != null && (revision is! String || revision.trim().isEmpty)) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner\'s answer is not a JSON object with a revision');
    }
    return revision as String?;
  }

  @override
  Future<String> refreshItem(String project, String item) async {
    final uri = _calls.uri(project, ['items', PlanningJson.checked('item', item, PlanningJson.itemId), 'refresh']);
    // It may read the whole project first, when no board is held yet or the project's files changed: it waits as
    // long as a write does.
    final answer = await _calls.http.call('POST', uri, null, wait: writeTimeout);
    return answer['revision'] as String;
  }

  @override
  Future<PlanningDiscussion> discussIdea(String project, String idea, {String? agent, String? model}) async {
    // The offer is not bound to the store, so its answer carries no revision. A blank agent or model is left out, so
    // the planner's work rule chooses, as for one never given.
    String? named(String? value) => value == null || value.trim().isEmpty ? null : value.trim();
    final answer = await _calls.write(
      project,
      ['ideas', 'discussion'],
      {'idea': idea, 'agent': ?named(agent), 'model': ?named(model)},
      revision: false,
    );
    try {
      return PlanningDiscussion.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<StoryWorkStatus> getStoryWork(String project, String story) async {
    final answer = await _calls.read(project, [
      'stories',
      PlanningJson.checked('story', story, PlanningJson.storyId),
      'work',
    ], revision: false);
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
    final answer = await _calls.read(project, [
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

  /// The workflow alone: the window takes the board's stories from its stream and pages none.
  Future<PlanningSnapshot> _workflow(String project) async {
    Map<String, dynamic>? answer;
    PlanningLoad? told;
    var movedAt = DateTime.now();
    while (answer == null) {
      try {
        answer = await _calls.read(project, ['workflow']);
      } on PlanningRefusal catch (refusal) {
        if (refusal.name != 'BoardLoading') rethrow;
        // The planner reads the board whole and holds none yet: the read is shown going on, and asked again after
        // the wait the planner names, until its board comes or the read is told no more.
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
      }
    }
    final workflow = answer;
    final PlanningSnapshot snapshot;
    try {
      snapshot = PlanningSnapshot.from({...workflow, 'stories': <Object>[]});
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
    return snapshot;
  }
}

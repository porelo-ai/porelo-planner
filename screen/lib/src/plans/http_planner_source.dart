import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart' show ValueListenable, ValueNotifier;

import 'work_models.dart';

import '../shared/client.dart';
import '../shared/http/planner_connection.dart';
import '../shared/http/planning_json.dart';
import '../board/board_json.dart';
import '../board/board_work.dart';
import '../board/move_models.dart';
import '../shared/http/project_calls.dart';
import '../shared/planning_limits.dart';
import 'analysis_source.dart';
import 'plan_draft.dart';
import 'plan_durations.dart';
import 'plan_events.dart';
import 'plan_read.dart';
import 'planner_source.dart';
import 'plans_watch.dart';
import 'project_work.dart';
import 'rules_watch.dart';
import 'run_models.dart';
import 'work_rule.dart';
import 'story_work_order.dart';
import 'task_runs.dart';
import 'work_reply.dart';

/// The plans' and the runs' calls over HTTP, as the planner's REST description gives them.
class HttpPlannerSource implements PlannerSource, PlanningLimited, AnalysesOffered {
  /// Calls the planner over [connection].
  HttpPlannerSource(this.connection) : analyses = HttpAnalysisSource(connection) {
    connection.events.take('work', _workTold);
    connection.onClose(() {
      for (final rules in _rules.values) {
        rules.end();
      }
      for (final watch in [..._plansWatches]) {
        watch.close();
      }
      _plansWatches.clear();
    });
  }

  /// The streams of the plans' changes followed, closed with the connection.
  final _plansWatches = <PlansWatch>{};

  @override
  PlansFollowing followPlans(void Function() changed, void Function(Object refusal) refused) {
    late final PlansWatch watch;
    watch = PlansWatch(connection, changed, (refusal) {
      _plansWatches.remove(watch);
      refused(refusal);
    });
    _plansWatches.add(watch);
    return _Following(() {
      _plansWatches.remove(watch);
      watch.close();
    });
  }

  /// The way to the planner.
  final PlannerConnection connection;

  /// The analyses of the stories, which take their event from the first board on.
  @override
  final HttpAnalysisSource analyses;

  ProjectCalls get _calls => connection.calls;

  @override
  String get label => connection.label;

  @override
  PlanningLimits get limits => connection.limits;

  final _works = <String, ValueNotifier<WorkRead?>>{};

  /// The runs each connection's frames stand at; its next frame follows them.
  final _frames = Expando<WorkRead>('work frames');

  @override
  ValueListenable<WorkRead?> watchWork(String project) => _workOf(project);

  ValueNotifier<WorkRead?> _workOf(String project) => _works.putIfAbsent(project, () => ValueNotifier(null));

  /// Takes one `work` event of [project]'s stream. One that does not follow leaves the runs not known until the stream
  /// opened again brings them whole; one that cannot be read says so and asks for no other.
  bool _workTold(Object origin, String project, String data) {
    final told = _workOf(project);
    final WorkRead? now;
    try {
      final frame = jsonDecode(data);
      if (frame is! Map<String, dynamic>) throw const FormatException('it is no record');
      now = WorkRead.applied(_frames[origin], frame);
    } on FormatException catch (error) {
      told.value = WorkRead(
        revision: '',
        unavailable: 'the planner told its runs in a form that cannot be read: ${error.message}',
      );
      _frames[origin] = null;
      return true;
    }
    _frames[origin] = now;
    told.value = now;
    if (now != null) _rulesTold(project, now);
    return now != null;
  }

  /// The digest of the work rules each project's rules were read by last.
  final _rulesRead = <String, String?>{};

  /// Reads [project]'s rules where [told] names others than those read last, whether or not somebody listens yet; a
  /// planner that cannot read them names none, and then each whole frame has them asked for, which says why.
  void _rulesTold(String project, WorkRead told) {
    final rules = told.rules;
    if (rules == null ? told.frame > 0 : _rulesRead[project] == rules) return;
    _rulesRead[project] = rules;
    unawaited(_rulesOf(project).read());
  }

  final _rules = <String, RulesWatch>{};

  @override
  ValueListenable<WorkRules?> watchRules(String project) => _rulesOf(project);

  /// The rules of [project], read by `GET /projects/{project}/work/rules`, which answers no revision.
  RulesWatch _rulesOf(String project) => _rules.putIfAbsent(
    project,
    () => RulesWatch(
      () => _calls.read(project, const ['work', 'rules'], revision: false),
      backoff: connection.backoff,
      backoffMost: connection.backoffMost,
    ),
  );

  final Map<(String, String, String, String), StoryWorkProposal> _proposals = {};

  @override
  String toString() => 'HttpPlannerSource($label, ${connection.machine})';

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

  /// Sends `PUT /projects/{project}/plans/{plan}/draft` with the draft's issues, the work mode chosen for each story
  /// and issue of no story, and the revision seen, which answers the draft and no revision.
  @override
  Future<PlanDraft> putDraft(
    String project,
    String plan,
    List<PlanDraftIssue> issues,
    int seen, {
    Map<String, String> modes = const {},
  }) async => _draft(
    await _calls.write(
      project,
      ['plans', plan, 'draft'],
      {
        'issues': [for (final issue in issues) issue.toJson()],
        if (modes.isNotEmpty)
          'modes': [
            for (final MapEntry(key: run, value: mode) in modes.entries) {'run': run, 'mode': mode},
          ],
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
    final answer = await connection.http.call(
      'GET',
      connection.base.replace(pathSegments: const ['plans']),
      null,
      revision: false,
    );
    try {
      return PlansList.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner answered plans that cannot be read: ${error.message}');
    }
  }

  /// Sends `POST /projects/{project}/plans/{plan}/release` with the revision seen, the plan's [end] and its [tokens],
  /// which answers the plan as it started with each order and no revision; an answer that cannot be read is the
  /// planner's `BadAnswer`.
  @override
  Future<PlanReleased> releasePlan(
    String project,
    String plan,
    int seen, {
    required DateTime end,
    required int tokens,
  }) async {
    final answer = await _calls.write(
      project,
      ['plans', plan, 'release'],
      {
        'seen': {'revision': seen},
        'end': end.toUtc().toIso8601String(),
        'tokens': tokens,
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
          : (body['repositories'] as List).cast<Map<String, dynamic>>().map(RunRepositoryWork.from).toList(),
    );
    final answer = await _calls.write(project, ['stories', request.story, 'work'], body);
    try {
      return StoryWorkOrder.from(answer, request: captured, proposal: saved);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<PlanningDiscussion> discussIdea(
    String project,
    String idea, {
    String? agent,
    String? model,
    String? requestKey,
  }) async {
    // The offer is not bound to the store, so its answer carries no revision. A blank agent or model is left out, so
    // the planner's work rule chooses, as for one never given.
    String? named(String? value) => value == null || value.trim().isEmpty ? null : value.trim();
    final answer = await _calls.write(
      project,
      ['ideas', 'discussion'],
      {'requestKey': ?requestKey, 'idea': idea, 'agent': ?named(agent), 'model': ?named(model)},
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
  Future<List<RunAtWork>> movesOverWork(String project, List<BoardMove> moves) async {
    final answer = await _calls.write(
      project,
      ['work', 'moves'],
      {
        'moves': [for (final move in moves) move.toMap()],
      },
      revision: false,
    );
    bool texts(Object? listed) => listed is List && listed.every((each) => each is String && each.trim().isNotEmpty);
    // An answer read as no run would send the move over running tasks unasked.
    if (answer['runs'] case final List<dynamic> runs
        when runs.every(
          (run) =>
              run is Map<String, dynamic> &&
              run['story'] is String &&
              PlanningJson.storyId.hasMatch(run['story'] as String) &&
              texts([run['run']]) &&
              texts(run['tasks']) &&
              texts(run['offers']),
        )) {
      return [for (final run in runs) RunAtWork.from(run as Map<String, dynamic>)];
    }
    throw const PlanningRefusal('BadAnswer', {}, 'The planner did not answer a readable list of the runs at work.');
  }

  @override
  Future<StoryWorkStatus> stopStoryWork(
    String project,
    String story, {
    String? run,
    List<String>? tasks,
    List<String>? offers,
    MoveBatch? move,
  }) async {
    PlanningJson.checked('story', story, PlanningJson.storyId);
    final local = PlanningRun.on(this, project, story);
    // A stop made for a move may be refused with it, and then the run goes on.
    if (move == null) local.cancel();
    final answer = await _calls.write(
      project,
      ['stories', story, 'work', 'stop'],
      run == null
          ? null
          : {'run': run, 'tasks': ?tasks, 'offers': ?offers, if (move != null) 'move': BoardJson.batch(move)},
      revision: false,
    );
    if (move != null) local.cancel();
    final status = _status(answer, nullable: true);
    local.observe(status.work);
    return status;
  }

  @override
  Future<StoryWorkStatus> resaveWork(String project, String story, String save) async {
    PlanningJson.checked('story', story, PlanningJson.storyId);
    final answer = await _calls.write(project, ['stories', story, 'work', 'resave'], {'save': save}, revision: false);
    return _status(answer, nullable: true);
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
      'work',
    ], revision: true);
    if (answer['work'] is! Map<String, dynamic> || (answer['work'] as Map)['issue'] != issue) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner answered the work of a different issue.');
    }
    try {
      return PlanningIssueDetail.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner answered work that cannot be read: ${error.message}');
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
      BoardJson.workersNamed([?resolution.issue]);
      run.observe(resolution.work);
      return resolution;
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    } on PlanningRefusal catch (error) {
      if (error.name == 'SaveRefused') run.cancel();
      rethrow;
    }
  }
}

/// A following ended by [_end].
class _Following implements PlansFollowing {
  _Following(this._end);

  final void Function() _end;

  @override
  void close() => _end();
}

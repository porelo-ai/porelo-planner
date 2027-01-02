import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart' show ValueListenable, ValueNotifier;
import 'package:porelo_contracts_planner/planner.dart'
    show
        AssistantRequest,
        AssistantStart,
        AssistantStarted,
        BrokenAnswer,
        IssueWorkReply,
        Move,
        Moves,
        MovesPreviewRequest,
        Plan,
        PlanCandidates,
        PlanDeputyRequest,
        PlanDraft,
        PlanDraftCreateRequest,
        PlanDraftIssue,
        PlanDraftModeChoice,
        PlanDraftRequest,
        PlanEndRequest,
        PlanEvents,
        PlanInputs,
        PlanInputsRequest,
        PlanList,
        PlanListedState,
        PlanPreview,
        PlanPreviewRequest,
        PlanReadMark,
        PlanReadRequest,
        PlanReleaseRequest,
        PlanReleased,
        PlanRenameRequest,
        PlanReport,
        PlanRepositoryWork,
        PlanSeen,
        PlanVariant,
        PlanVariantRequest,
        PlanVariantTakeRequest,
        PlannerClient,
        PlansList,
        ProjectWorkReply,
        QueryRequest,
        ReadingReply,
        ReadingRequest,
        ResaveRequest,
        RunAtWork,
        StopRequest,
        StoryWorkOrder,
        StoryWorkProposal,
        StoryWorkProposalCoordinator,
        StoryWorkProposalRequest,
        StoryWorkReply,
        StoryWorkRequest,
        WorkFrame;

import 'work_models.dart';

import '../shared/client.dart';
import '../shared/http/planner_connection.dart';
import '../shared/http/planner_wire.dart';
import '../shared/http/planning_json.dart';
import '../board/board_json.dart';
import '../shared/planning_limits.dart';
import 'analysis_source.dart';
import 'plan_draft.dart';
import 'plan_durations.dart';
import 'plan_events.dart';
import 'plan_read.dart';
import 'plan_report.dart';
import 'planner_source.dart';
import 'plans_watch.dart';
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

  PlannerWire get _wire => connection.wire;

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
    bool unread(String why) {
      told.value = WorkRead(revision: '', unavailable: 'the planner told its runs in a form that cannot be read: $why');
      _frames[origin] = null;
      return true;
    }

    final WorkRead? now;
    try {
      now = WorkRead.applied(_frames[origin], WorkFrame.fromJson(jsonDecode(data)));
    } on FormatException catch (error) {
      return unread(error.message);
    } on BrokenAnswer catch (error) {
      return unread(PlanningJson.bounded('the word at ${error.place ?? ''} is not the contract\'s'));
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
  ValueListenable<WorkRulesRead?> watchRules(String project) => _rulesOf(project);

  /// The rules of [project], read by `GET /projects/{project}/work/rules`, which answers no revision.
  RulesWatch _rulesOf(String project) => _rules.putIfAbsent(
    project,
    () => RulesWatch(
      () => _wire.ofProject(project, (client) => client.getWorkRules(project)),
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
    return _readPlan(project, _shownPlan(await _wire.ofProject(project, (client) => client.getProjectPlans(project))));
  }

  /// The id of the plan the screen shows of a list as getProjectPlans answers it, in the order the plans started: the
  /// newest running one, else the newest; an id no path can name is the planner's `BadAnswer`.
  static String _shownPlan(PlanList listed) {
    final plans = listed.plans;
    if (plans.isEmpty) throw const PlanningRefusal('NoPlan', {}, 'The project has no plan.');
    final running = plans.where((plan) => plan.state == PlanListedState.running);
    final id = (running.isNotEmpty ? running.last : plans.last).id;
    if (const {'', '.', '..'}.contains(id)) {
      throw const PlanningRefusal(
        'BadAnswer',
        {},
        'the planner answered plans that cannot be read: a plan without its id',
      );
    }
    return id;
  }

  /// Reads `GET /projects/{project}/plans/{plan}?placements=true`, which answers no revision; an answer that cannot be
  /// read is the planner's `BadAnswer`.
  Future<PlanRead> _readPlan(String project, String plan) async {
    final answer = await _wire.ofProject(project, (client) => client.getPlan(project, plan, placements: true));
    return _shown('a plan', () => PlanRead(answer));
  }

  /// What [read] makes of an answer; what the screen cannot show of [what] is the planner's `BadAnswer`.
  static A _shown<A>(String what, A Function() read) {
    try {
      return read();
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, 'the planner answered $what that cannot be read: ${error.message}');
    }
  }

  /// [plan] as answered, once it is shown to be one the screen can show.
  static Plan _checked(String what, Plan plan) => _shown(what, () => PlanRead(plan).answer);

  @override
  Future<PlanDurations> readDurations(String project) async {
    final rows = <List<Object?>>[];
    String? after;
    for (var pages = 0; ; pages++) {
      if (pages == 100) throw PlanningRefusal('BadAnswer', const {}, 'the planner answered durations without an end');
      final request = QueryRequest(text: planDurationsQuery, after: after);
      final answer = await _wire.ofProject(project, (client) => client.queryPlans(project, request));
      rows.addAll(answer.rows);
      after = answer.next;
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
  Future<PlanEvents> readPlanEvents(String project, String plan, {required int since}) async {
    final page = await _wire.ofProject(project, (client) => client.getPlanEvents(project, plan, since: since));
    try {
      return page..check();
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered plan events that cannot be read: ${error.message}',
      );
    }
  }

  /// Reads `GET /projects/{project}/plans/{plan}/report`, which answers no board revision.
  @override
  Future<PlanReport> readPlanReport(String project, String plan, {int? since}) async {
    final page = await _wire.ofProject(project, (client) => client.getPlanReport(project, plan, since: since));
    return _shown("a plan's report", () => page..check());
  }

  /// Sends `PUT /projects/{project}/plans/{plan}/report/read`.
  @override
  Future<PlanReadMark> markPlanRead(String project, String plan, int revision) =>
      _wire.ofProject(project, (client) => client.markPlanRead(project, plan, PlanReadRequest(revision: revision)));

  /// Sends `PUT /projects/{project}/plans/{plan}/name`, which answers the plan without its placements and no board
  /// revision; an answer that cannot be read is the planner's `BadAnswer`.
  @override
  Future<Plan> renamePlan(String project, String plan, String name, int seen) async {
    final request = PlanRenameRequest(
      name: name,
      seen: PlanSeen(revision: seen),
    );
    return _checked('a plan', await _wire.ofProject(project, (client) => client.renamePlan(project, plan, request)));
  }

  /// Sends `PUT /projects/{project}/plans/{plan}/deputy`, which answers the plan without its placements and no board
  /// revision; an answer that cannot be read is the planner's `BadAnswer`.
  @override
  Future<Plan> switchDeputy(String project, String plan, {required bool on}) async => _checked(
    'a plan',
    await _wire.ofProject(project, (client) => client.switchDeputy(project, plan, PlanDeputyRequest(on: on))),
  );

  /// Sends `PATCH /projects/{project}/plans/{plan}/inputs` with the plan's order alone, which answers the placements
  /// the planner laid; the plan is read anew to draw them. The planner's `issueOrder` names issues, so each group of
  /// [issues] gives its issue, the part after its story.
  @override
  Future<void> orderPlan(String project, String plan, List<String> issues, int seen) => setPlanInputs(
    project,
    plan,
    PlanInputsRequest(
      issueOrder: [for (final group in issues) group.split(':').last],
      seen: PlanSeen(revision: seen),
    ),
  );

  /// Sends `PATCH /projects/{project}/plans/{plan}/inputs` with the inputs [inputs] names alone, which answers the
  /// placements the planner laid; the plan is read anew to draw them.
  @override
  Future<void> setPlanInputs(String project, String plan, PlanInputsRequest inputs) =>
      _wire.ofProject(project, (client) => client.setPlanInputs(project, plan, inputs));

  /// Sends `POST /projects/{project}/plans/{plan}/preview` with the inputs and the revision seen, which answers no board
  /// revision; an answer that cannot be read is the planner's `BadAnswer`.
  @override
  Future<PlanPreview> previewPlan(String project, String plan, PlanInputs inputs, int seen) async {
    final request = PlanPreviewRequest(
      inputs: inputs,
      seen: PlanSeen(revision: seen),
    );
    final preview = await _wire.ofProject(project, (client) => client.previewPlan(project, plan, request));
    return _shown('a preview', () => preview..check());
  }

  /// Reads `GET /projects/{project}/plans/{plan}/variants` to its last page; none answers a board revision, and a page
  /// that cannot be read is the planner's `BadAnswer`.
  @override
  Future<List<PlanVariant>> readVariants(String project, String plan) async {
    final variants = <PlanVariant>[];
    String? after;
    for (var pages = 0; ; pages++) {
      if (pages == 100) throw const PlanningRefusal('BadAnswer', {}, 'the planner answered variants without an end');
      final page = await _wire.ofProject(project, (client) => client.getVariants(project, plan, after: after));
      for (final variant in page.variants) {
        variants.add(_shown('a variant', () => variant..check()));
      }
      after = page.next;
      if (after == null) return variants;
    }
  }

  /// Sends `PUT /projects/{project}/plans/{plan}/variants` with the name and the revision seen and no inputs, which
  /// stands for the plan's present ones.
  @override
  Future<PlanVariant> keepVariant(String project, String plan, String name, int seen) async {
    final request = PlanVariantRequest(
      name: name,
      seen: PlanSeen(revision: seen),
    );
    final kept = await _wire.ofProject(project, (client) => client.putVariant(project, plan, request));
    return _shown('a variant', () => kept..check());
  }

  /// Sends `DELETE /projects/{project}/plans/{plan}/variants?name=<name>`, which answers 204.
  @override
  Future<void> removeVariant(String project, String plan, String name) =>
      _wire.ofProject(project, (client) => client.removeVariant(project, plan, name: name));

  /// Sends `POST /projects/{project}/plans/{plan}/variants/take`, which answers the placements the planner laid; the
  /// plan is read anew to draw them.
  @override
  Future<void> takeVariant(String project, String plan, String name, int seen) => _wire.ofProject(
    project,
    (client) => client.takeVariant(
      project,
      plan,
      PlanVariantTakeRequest(
        name: name,
        seen: PlanSeen(revision: seen),
      ),
    ),
  );

  /// Sends `POST /projects/{project}/plans` with the draft's issues, which answers the new draft and no revision.
  @override
  Future<PlanDraft> createDraft(String project, List<PlanDraftIssue> issues) =>
      _draft(project, (client) => client.createDraft(project, PlanDraftCreateRequest(issues: issues)));

  /// Reads `GET /projects/{project}/plans/{plan}/draft`, which answers no revision.
  @override
  Future<PlanDraft> readDraft(String project, String plan) =>
      _draft(project, (client) => client.getDraft(project, plan));

  /// Sends `PUT /projects/{project}/plans/{plan}/draft` with the draft's issues, the work mode chosen for each story
  /// and issue of no story, and the revision seen, which answers the draft and no revision.
  @override
  Future<PlanDraft> putDraft(
    String project,
    String plan,
    List<PlanDraftIssue> issues,
    int seen, {
    Map<String, String> modes = const {},
  }) {
    final request = PlanDraftRequest(
      issues: issues,
      modes: modes.isEmpty
          ? null
          : [for (final MapEntry(key: run, value: mode) in modes.entries) PlanDraftModeChoice(run: run, mode: mode)],
      seen: PlanSeen(revision: seen),
    );
    return _draft(project, (client) => client.putDraft(project, plan, request));
  }

  /// Sends `DELETE /projects/{project}/plans/{plan}/draft?seen=<seen>`, which answers 204.
  @override
  Future<void> deleteDraft(String project, String plan, int seen) =>
      _wire.ofProject(project, (client) => client.deleteDraft(project, plan, seen: seen));

  /// The draft the call [make] sends answers; one that cannot be read is the planner's `BadAnswer`.
  Future<PlanDraft> _draft(String project, Future<PlanDraft> Function(PlannerClient client) make) async {
    final draft = await _wire.ofProject(project, make);
    return _shown('a draft', () => draft..check());
  }

  /// Reads `GET /projects/{project}/plan-candidates`, with `text` where one is searched for.
  @override
  Future<PlanCandidates> readPlanCandidates(String project, {String? text}) =>
      _wire.ofProject(project, (client) => client.planCandidates(project, text: text));

  /// Reads `GET /plans` at the planner's root, which answers every plan of the machine and no revision; an answer that
  /// cannot be read is the planner's `BadAnswer`.
  @override
  Future<PlansList> readPlans() async {
    final list = await _wire.call((transport) => PlannerClient(transport).listPlans());
    return _shown('plans', () => list..check());
  }

  /// Sends `POST /projects/{project}/plans/{plan}/release` with the revision seen, the plan's [end], its [tokens] and
  /// whether its [deputy] is on,
  /// which answers the plan as it started with each order and no revision; an answer that cannot be read is the
  /// planner's `BadAnswer`.
  @override
  Future<PlanReleased> releasePlan(
    String project,
    String plan,
    int seen, {
    required DateTime end,
    required int tokens,
    required bool deputy,
  }) async {
    final request = PlanReleaseRequest(
      seen: PlanSeen(revision: seen),
      end: planTimeText(end),
      tokens: tokens,
      deputy: deputy,
    );
    final released = await _wire.ofProject(project, (client) => client.releasePlan(project, plan, request));
    _checked('a release', released.plan);
    return released;
  }

  /// Sends `POST /projects/{project}/plans/{plan}/end` with the revision seen, which answers the plan as it then stands
  /// and no revision; an answer that cannot be read is the planner's `BadAnswer`.
  @override
  Future<Plan> endPlan(String project, String plan, int seen) async {
    final request = PlanEndRequest(seen: PlanSeen(revision: seen));
    return _checked('a plan', await _wire.ofProject(project, (client) => client.endPlan(project, plan, request)));
  }

  /// Reads `GET /projects/{project}/work`, which answers no revision; an answer that cannot be read is the planner's
  /// `BadAnswer`.
  @override
  Future<ProjectWorkReply> readProjectWork(String project) =>
      _wire.ofProject(project, (client) => client.getProjectWork(project));

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async {
    PlanningJson.checked('story', story, PlanningJson.itemId);
    final proposal = await _wire.ofProject(
      project,
      (client) => client.proposeStoryWork(project, story, StoryWorkProposalRequest(to: to, issues: issues)),
      revision: (answer) => answer.revision,
    );
    _accepted(proposal.check);
    return _proposals[(project, story, to, PlanningJson.chosen(issues))] = proposal;
  }

  /// Runs [check] of an answer; what it refuses is the planner's `BadAnswer`, in the check's words.
  static void _accepted(void Function() check) {
    try {
      check();
    } on FormatException catch (error) {
      throw PlanningRefusal('BadAnswer', const {}, error.message);
    }
  }

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    PlanningJson.seenOf(request.seen);
    // Capture the decision before yielding, since a dialog may keep mutable choice collections.
    final captured = StoryWorkRequest.fromJson(jsonDecode(jsonEncode(request)));
    final StoryWorkRequest(:project, :story, :to, :issues) = captured;
    PlanningJson.checked('story', story, PlanningJson.itemId);
    final key = (project, story, to, PlanningJson.chosen(issues));
    var proposal = _proposals[key];
    if (proposal == null) {
      if (captured.repositories case final chosen? when chosen.isNotEmpty) {
        proposal = _proposalOf(captured, chosen);
      } else {
        proposal = await proposeStoryWork(project, story, to, issues: issues);
      }
    }
    final order = await _wire.ofProject(
      project,
      (client) => client.orderStoryWork(project, story, captured),
      revision: (answer) => answer.revision,
    );
    _accepted(() => order.check(request: captured, proposal: proposal!));
    return order;
  }

  /// The proposal an order is checked against where this source read none: the work [request] itself names.
  static StoryWorkProposal _proposalOf(StoryWorkRequest request, List<PlanRepositoryWork> chosen) => StoryWorkProposal(
    modes: [request.mode],
    repositories: chosen,
    coordinator: StoryWorkProposalCoordinator.start,
    comment: '',
    readingRounds: 1,
    issueReadingRounds: const [],
    revision: '',
    manual: const [],
    held: const [],
    noModel: const [],
    releaseRepositories: const [],
    wholeProject: false,
  );

  @override
  Future<AssistantStart> getAssistantStart(String project) async {
    final answer = await _wire.ofProject(project, (client) => client.getAssistantStart(project));
    _accepted(answer.check);
    return answer;
  }

  @override
  Future<AssistantStarted> startAssistant(
    String project,
    String words, {
    String? agent,
    String? model,
    AssistantStory? story,
    String? requestKey,
  }) async {
    final answer = await _wire.ofProject(
      project,
      (client) => client.startAssistant(
        project,
        AssistantRequest(
          requestKey: requestKey,
          words: words,
          agent: agent,
          model: model,
          story: story?.id,
          seen: story?.seen,
        ),
      ),
    );
    _accepted(answer.check);
    return answer;
  }

  @override
  Future<StoryWorkReply> getStoryWork(String project, String story) async {
    PlanningJson.checked('story', story, PlanningJson.itemId);
    final status = await _wire.ofProject(project, (client) => client.getStoryWork(project, story));
    _accepted(() => status.work?.check());
    PlanningRun.on(this, project, story).observe(status.work);
    return status;
  }

  @override
  Future<List<RunAtWork>> movesOverWork(String project, List<Move> moves) async {
    final answer = await _wire.ofProject(
      project,
      (client) => client.movesOverWork(project, MovesPreviewRequest(moves: moves)),
    );
    bool texts(List<String> listed) => listed.every((each) => each.trim().isNotEmpty);
    // An answer read as no run would send the move over running tasks unasked.
    if (!answer.runs.every(
      (run) => PlanningJson.itemId.hasMatch(run.story) && texts([run.run]) && texts(run.tasks) && texts(run.offers),
    )) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not answer a readable list of the runs at work.');
    }
    return answer.runs;
  }

  @override
  Future<StoryWorkReply> stopStoryWork(
    String project,
    String story, {
    String? run,
    List<String>? tasks,
    List<String>? offers,
    Moves? move,
  }) async {
    PlanningJson.checked('story', story, PlanningJson.itemId);
    final local = PlanningRun.on(this, project, story);
    // A stop made for a move may be refused with it, and then the run goes on.
    if (move == null) local.cancel();
    final request = run == null
        ? null
        : StopRequest(
            run: run,
            tasks: tasks,
            offers: offers,
            move: move == null
                ? null
                : Moves(
                    seen: PlanningJson.seenOf(move.seen),
                    moves: move.moves,
                    digest: move.digest,
                    confirm: move.confirm ?? false,
                  ),
          );
    final status = await _wire.ofProject(project, (client) => client.stopStoryWork(project, story, request));
    if (move != null) local.cancel();
    _accepted(() => status.work?.check());
    local.observe(status.work);
    return status;
  }

  @override
  Future<StoryWorkReply> resaveWork(String project, String story, String save) async {
    PlanningJson.checked('story', story, PlanningJson.itemId);
    final status = await _wire.ofProject(
      project,
      (client) => client.resaveWork(project, story, ResaveRequest(save: save)),
    );
    _accepted(() => status.work?.check());
    return status;
  }

  @override
  Future<IssueWorkReply> getPlanningIssue(String project, String issue) async {
    PlanningJson.checked('issue', issue, PlanningJson.itemId);
    final answer = await _wire.ofProject(
      project,
      (client) => client.getIssueWork(project, issue),
      revision: (answer) => answer.revision,
    );
    if (answer.work.issue != issue) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner answered the work of a different issue.');
    }
    return answer;
  }

  @override
  Future<ReadingReply> resolveIssueReading(
    String project,
    String story,
    String issue,
    int round,
    String choice,
    Map<String, String> seen, {
    String? comment,
    PlanningRework? rework,
  }) async {
    PlanningJson.checked('story', story, PlanningJson.itemId);
    PlanningJson.checked('issue', issue, PlanningJson.itemId);
    final run = PlanningRun.on(this, project, story);
    final request = ReadingRequest(
      story: story,
      round: round,
      choice: choice,
      comment: comment ?? '',
      seen: PlanningJson.seenOf(seen),
      mode: rework?.mode,
      agent: rework?.agent,
      model: rework?.model,
    );
    try {
      final answer = await _wire.ofProject(
        project,
        (client) => client.chooseReading(project, issue, request),
        revision: (answer) => answer.revision,
      );
      _accepted(() => answer.check(issue, choice));
      BoardJson.workersNamed([answer.issue]);
      run.observe(answer.work);
      return answer;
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

import 'dart:async';
import 'dart:convert';
import 'dart:math' as math;

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        AssistantStart,
        AssistantStarted,
        AttachmentRemoved,
        AttachmentSaved,
        CorrectionPreview,
        CorrectionRequest,
        CorrectionSaved,
        HeldSave,
        IssueAdded,
        IssueList,
        IssueReply,
        IssueWorkReply,
        IssueWorker,
        Landing,
        Move,
        MovePreview,
        Moves,
        Plan,
        PlanCandidates,
        PlanDraft,
        PlanDraftIssue,
        PlanEvents,
        PlanInputs,
        PlanInputsRequest,
        PlanPreview,
        PlanReadMark,
        PlanReleased,
        PlanReport,
        PlanSeen,
        PlanVariant,
        PlanVariantEstimateSource,
        PlanningStartTask,
        PlansList,
        ProjectWorkReply,
        ReadingReply,
        RunAtWork,
        SaveQueued,
        SaveState,
        StartedTask,
        StoryReply,
        StoryWorkOrder,
        StoryWorkProposal,
        StoryWorkReply,
        StoryWorkRequest,
        TaskEnded,
        TaskEventKind,
        TaskEventReply,
        TaskRefusal,
        Tracker,
        TrackerKind,
        WorkFrame,
        WorkRules,
        WorkerSaved;

import '../shared/client.dart';
import '../shared/directory_path.dart';
import '../board/board_models.dart';
import '../plans/work_rule.dart';
import '../plans/plan_draft.dart';
import '../plans/plan_durations.dart';
import '../plans/plan_read.dart';
import '../plans/work_models.dart';
import '../plans/story_work_order.dart';
import 'planning_data.dart';
import 'planning_moves.dart';
import 'refusal.dart';
import 'mock_work.dart';
import 'story_work.dart';
import 'whole_answers.dart';
import '../plans/planning_client.dart';
import '../board/tracker_source.dart';
import '../plans/planner_source.dart';

/// A draft's answer whose plan's placements name their issue.
Map<String, dynamic> _drafted(Map<String, dynamic> answer) => {
  ...answer,
  'plan': wholePlacements(answer['plan'] as Map<String, dynamic>),
};

/// One provider's planning kept in memory: a whole board per project, answering as the daemon answers.
///
/// A test or a rehearsal sets what the provider does next: refuse, hold a save, fail a watch or change a board.
class MockPlanningSource implements TrackerSource, PlannerSource {
  /// Takes the provider's name for a person.
  MockPlanningSource([this.label = 'mock']);

  /// The running work each project answers, as `getProjectWork` answers it; a project without one is refused.
  final Map<String, Map<String, dynamic>> projectWork = {};

  /// Holds [project]'s starts by Porelo's restart hold, as the planner names it after a restart of the machine.
  void holdByRestart(String project) => projectWork[project] = {
    'runs': const <Object>[],
    'needsYou': const <Object>[],
    ...?projectWork[project],
    'planHeld': [
      {
        'code': 'STARTS_HELD',
        'text': 'The account\'s unattended starts are held.',
        'holds': [
          {'kind': 'restart', 'id': 'restart-1', 'since': '2026-01-01T08:00:00Z', 'liftable': true},
        ],
      },
    ],
  };

  /// The plan each project answers, as getPlan answers it with its placements; a project without one is refused.
  final Map<String, Map<String, dynamic>> plans = {};

  /// How often a plan was read; while [planUnreachable] a read is refused as the planner's being away, and while
  /// [planReadError] is set a read throws it.
  int planReads = 0;
  bool planUnreachable = false;
  Object? planReadError;

  /// While set, a plan read waits for it before it gives the answer it had when asked, as the planner's answer in
  /// flight does.
  Completer<void>? planGate;

  /// How often the plan's events and the durations were read, each page and each read counted.
  int planExtrasReads = 0;

  /// While set, a watch's first board waits for it, so that the board shows nothing until it is completed.
  Completer<void>? boardGate;

  /// Each order sent, its issues by their groups, in the order sent.
  final List<List<String>> planOrders = [];

  /// Gives [project]'s board this computer's [installation], as the planner's `installation` names it, and shows the
  /// board; without the homeserver each plan route is refused as the planner refuses it.
  void install(String project, Map<String, dynamic> installation) =>
      push(project, {...board(project), 'installation': installation});

  /// Refuses a plan route of [project] as `PlansNeedHomeserver` while its board says the homeserver is missing.
  void _plansAllowed(String project) {
    final installation = boards[project]?['installation'];
    if (installation is! Map<String, dynamic> || installation['kind'] != 'HOMESERVER_MISSING') return;
    throw PlanningRefusal('PlansNeedHomeserver', {
      'project': project,
    }, 'Plans need the Matrix homeserver on this computer.');
  }

  @override
  Future<PlanRead> readPlan(String project, {String? plan}) async {
    planReads++;
    final gate = planGate;
    final PlanRead answer;
    try {
      answer = _planAnswer(project, plan);
    } on Object {
      if (gate != null) await gate.future;
      rethrow;
    }
    if (gate != null) await gate.future;
    return answer;
  }

  /// The plan [plan] of [project] where one is named, among the project's plan and those released, else the project's
  /// plan; one the mock does not serve is refused as `NoPlan`, as the planner refuses it.
  PlanRead _planAnswer(String project, String? plan) {
    if (planUnreachable) throw PlanningRefusal('PlannerUnreachable', const {}, 'The planner cannot be reached.');
    if (planReadError case final error?) throw error;
    _plansAllowed(project);
    if (plan != null) {
      return switch ([?plans[project], ...?releasedPlans[project]].where((each) => each['id'] == plan).lastOrNull) {
        final answer? => PlanRead(Plan.fromJson(wholePlacements(answer))),
        null => throw PlanningRefusal('NoPlan', const {}, 'The mock serves no plan $plan of $project.'),
      };
    }
    return switch (plans[project]) {
      final answer? => PlanRead(Plan.fromJson(wholePlacements(answer))),
      null => throw PlanningRefusal('NoPlan', const {}, 'The mock serves no plan of $project.'),
    };
  }

  /// The plan [plan] of [project] the mock serves; another id is refused as `NoPlan`, as the planner refuses it.
  Map<String, dynamic> _plan(String project, String plan) {
    final answer = [?plans[project], ...?releasedPlans[project]].where((each) => each['id'] == plan).lastOrNull;
    if (answer == null) {
      throw PlanningRefusal('NoPlan', const {}, 'The mock serves no plan $plan of $project.');
    }
    return answer;
  }

  /// Takes [issues] as the plan's order as the planner does: a stale [seen] is refused as `PlanChanged`, an issue the
  /// plan does not hold or one named twice as `InvalidInput`. Each issue is named by its group; a story's id stands
  /// for all of its issues in their order. An issue the plan holds and [issues] leaves out leaves the plan, with its
  /// steps, and a story without an issue left goes with it. The plan is placed anew, one revision on.
  @override
  Future<void> orderPlan(String project, String plan, List<String> issues, int seen) async {
    final answer = _runningPlan(project, plan, seen);
    final placements = (answer['placements'] as List? ?? const []).cast<Map<String, dynamic>>();
    String issueOf(Map<String, dynamic> placed) => (placed['parent'] ?? placed['group']) as String;
    final held = [
      for (final placed in placements)
        if (placed['parent'] == null) placed['group'] as String,
    ];
    final wanted = <String>[];
    for (final name in issues) {
      final named = held.contains(name)
          ? [name]
          : [
              for (final group in held)
                if (group.split(':').first == name && group.contains(':')) group,
            ];
      if (named.isEmpty) throw PlanningRefusal('InvalidInput', {'issue': name}, 'The plan holds no issue $name.');
      for (final group in named) {
        if (wanted.contains(group)) {
          throw PlanningRefusal('InvalidInput', {'issue': group}, 'The order names $group twice.');
        }
        wanted.add(group);
      }
    }
    planOrders.add([...issues]);
    final ordered = [
      for (final group in wanted) ...[
        for (final placed in placements)
          if (placed['parent'] == group) placed,
        for (final placed in placements)
          if (placed['group'] == group) placed,
      ],
    ];
    final owners = <String>[];
    for (final placed in ordered) {
      final owner = issueOf(placed).split(':').first;
      if (!owners.contains(owner)) owners.add(owner);
    }
    final byOwner = {
      for (final story in (answer['stories'] as List).cast<Map<String, dynamic>>())
        (story['story'] ?? story['issue']) as String: story,
    };
    answer
      ..['placements'] = ordered
      ..['stories'] = [for (final owner in owners) ?byOwner[owner]]
      ..['revision'] = seen + 1;
    _placeAnew(answer);
  }

  /// The calibration of a plan no finished story measures.
  static const _uncalibrated = {'factor': 1, 'source': 'NONE', 'stories': 0, 'plans': 0};

  /// Each set of inputs taken, in the order taken.
  final List<PlanInputsRequest> planInputs = [];

  /// Each lane's sub-agents the person set, by plan as `<project>/<plan>` and lane; a lane not named keeps the
  /// sub-lanes it has.
  final Map<String, Map<String, int>> planSubAgents = {};

  /// Takes [inputs] as the planner does: a stale revision seen is refused as `PlanChanged`, a lane the plan does not know or
  /// sub-agents above [planMostSubAgents] as `InvalidInput`, a WIP limit below 1 or a usage below 1 token as
  /// `InvalidInput`, another end more than 168 hours after now as `InvalidSettings`. The end, the usage and the
  /// stories' bounds stand in the plan's bounds; the plan is placed anew, one revision on.
  @override
  Future<void> setPlanInputs(String project, String plan, PlanInputsRequest inputs) async {
    final seen = inputs.seen.revision;
    final answer = _runningPlan(project, plan, seen);
    if (inputs.end case final end? when end != (answer['bounds'] as Map?)?['end']) _endAllowed(DateTime.parse(end));
    _inputsAllowed(answer, subAgents: inputs.subAgents, wip: inputs.wip, tokens: inputs.usage?.tokens);
    planInputs.add(inputs);
    if (inputs.subAgents case final subAgents?) planSubAgents.putIfAbsent('$project/$plan', () => {}).addAll(subAgents);
    if (inputs.wip case final wip?) _planWip['$project/$plan'] = wip;
    final bounds = {...?(answer['bounds'] as Map<String, dynamic>?)};
    if (inputs.end case final end?) bounds['end'] = end;
    if (inputs.usage?.tokens case final tokens?) bounds['tokens'] = tokens;
    if (inputs.storyBounds case final stories?) {
      bounds['storyBounds'] = {for (final each in stories.entries) each.key: each.value.toJson()};
    }
    answer
      ..['bounds'] = bounds
      ..['revision'] = seen + 1;
    _placeAnew(answer, subAgents: planSubAgents['$project/$plan'] ?? const {});
  }

  /// The time a plan's end is judged by; a test whose page has a clock of its own sets that one.
  DateTime Function() now = DateTime.now;

  /// Refuses an end more than 168 hours after now as `InvalidSettings`, in the planner's words.
  void _endAllowed(DateTime end) {
    if (end.isAfter(now().add(const Duration(hours: 168)))) {
      throw const PlanningRefusal('InvalidSettings', {}, "A plan's end must be at most 168 hours after now.");
    }
  }

  /// Refuses inputs of the plan [answer] as `InvalidInput`, as [setPlanInputs] names them.
  static void _inputsAllowed(Map<String, dynamic> answer, {Map<String, int>? subAgents, int? wip, int? tokens}) {
    final lanes = {
      for (final placed in (answer['placements'] as List? ?? const []).cast<Map<String, dynamic>>()) placed['lane'],
    };
    for (final MapEntry(key: lane, value: count) in (subAgents ?? const <String, int>{}).entries) {
      if (!lanes.contains(lane)) {
        throw PlanningRefusal('InvalidInput', {'lane': lane}, 'The plan knows no lane $lane.');
      }
      if (count < 0 || count > planMostSubAgents) {
        throw PlanningRefusal('InvalidInput', {
          'lane': lane,
        }, 'A lane has 0 to $planMostSubAgents sub-agents, not $count.');
      }
    }
    if (wip != null && wip < 1) {
      throw PlanningRefusal('InvalidInput', const {}, 'The WIP limit is 1 or more, not $wip.');
    }
    if (tokens != null && tokens < 1) {
      throw PlanningRefusal('InvalidInput', const {}, 'The usage bound is 1 token or more, not $tokens.');
    }
  }

  /// The most tasks at work at once the person set, by plan as `<project>/<plan>`; placing the groups knows no limit.
  final Map<String, int> _planWip = {};

  /// The variants kept of each plan, by plan as `<project>/<plan>`, each as getVariants answers it.
  final Map<String, List<Map<String, dynamic>>> planVariants = {};

  /// While set, what keeping a variant or weighing inputs is refused with.
  PlanningRefusal? keepRefused;
  PlanningRefusal? previewRefused;

  /// How many variants a plan keeps.
  static const _mostVariants = 10;

  @override
  Future<List<PlanVariant>> readVariants(String project, String plan) async {
    _plansAllowed(project);
    if (_plan(project, plan)['state'] != 'RUNNING') return const [];
    return [
      for (final variant in planVariants['$project/$plan'] ?? const <Map<String, dynamic>>[])
        PlanVariant.fromJson(variant),
    ];
  }

  /// Keeps the plan's present inputs and ends under [name], blanks at its ends taken off, as the planner does.
  @override
  Future<PlanVariant> keepVariant(String project, String plan, String name, int seen) async {
    final answer = _runningPlan(project, plan, seen);
    final kept = name.trim();
    if (!planNameAllowed(kept)) {
      throw const PlanningRefusal('InvalidInput', {}, "A variant's name is 1 to 120 characters on one line.");
    }
    if (keepRefused case final refused?) throw refused;
    final variants = planVariants.putIfAbsent('$project/$plan', () => []);
    if (variants.length >= _mostVariants && !variants.any((each) => each['name'] == kept)) {
      throw const PlanningRefusal('VariantLimit', {'most': _mostVariants}, 'A plan keeps at most 10 variants.');
    }
    final bounds = answer['bounds'] as Map<String, dynamic>;
    final variant = jsonDecode(
      jsonEncode({
        'name': kept,
        'at': DateTime.now().toUtc().toIso8601String(),
        'revision': seen,
        'inputs': {
          'issueOrder': _issuesOf(answer),
          'subAgents': planSubAgents['$project/$plan'] ?? const <String, int>{},
          'wip': ?_planWip['$project/$plan'],
          'end': bounds['end'],
          'usage': {'tokens': bounds['tokens']},
        },
        'estimates': _estimatesOf(answer),
        'ends': [
          for (final story in (answer['stories'] as List).cast<Map<String, dynamic>>())
            {
              for (final member in const ['story', 'issue', 'endByEstimates', 'endWithEveryIssueAtP80'])
                member: ?story[member],
            },
        ],
        'calibration': answer['calibration'],
      }),
    );
    variants
      ..removeWhere((each) => each['name'] == kept)
      ..add(variant as Map<String, dynamic>)
      ..sort((a, b) => (a['name'] as String).compareTo(b['name'] as String));
    return PlanVariant.fromJson(variant);
  }

  @override
  Future<void> removeVariant(String project, String plan, String name) async {
    _runningPlan(project, plan, _plan(project, plan)['revision'] as int);
    _variant(project, plan, name);
    planVariants['$project/$plan']!.removeWhere((each) => each['name'] == name);
  }

  /// Sets the variant's inputs as the planner does, without what the plan no longer has; the variant stays.
  @override
  Future<void> takeVariant(String project, String plan, String name, int seen) async {
    final answer = _runningPlan(project, plan, seen);
    final variant = _variant(project, plan, name);
    final inputs = PlanRead(Plan.fromJson(wholePlacements(answer))).fitting(variant.inputs);
    final end = inputs.end;
    if (end != null && end != (answer['bounds'] as Map)['end'] && !DateTime.parse(end).isAfter(DateTime.now())) {
      throw PlanningRefusal('InvalidInput', const {}, "The end of the variant $name is over.");
    }
    if (inputs.issueOrder case final order?) _orderIssues(answer, order);
    await setPlanInputs(
      project,
      plan,
      PlanInputsRequest(
        subAgents: inputs.subAgents,
        wip: inputs.wip,
        end: end,
        usage: inputs.usage,
        seen: PlanSeen(revision: seen),
      ),
    );
  }

  /// The variant [name] the plan [plan] of [project] keeps, else its refusal.
  PlanVariant _variant(String project, String plan, String name) {
    final kept = planVariants['$project/$plan']?.where((each) => each['name'] == name).firstOrNull;
    if (kept == null) throw PlanningRefusal('NoVariant', const {}, 'The plan keeps no variant $name.');
    return PlanVariant.fromJson(kept);
  }

  /// The issue a placement belongs to: its own, or for a step the one it is a step of.
  static String _issueOf(Map<String, dynamic> placed) =>
      ((placed['parent'] ?? placed['group']) as String).split(':').last;

  /// The issues of [answer] in the plan's order, each once.
  static List<String> _issuesOf(Map<String, dynamic> answer) =>
      {for (final placed in (answer['placements'] as List? ?? const []).cast<Map<String, dynamic>>()) _issueOf(placed)}
          .toList();

  /// The estimates [answer] is placed with, one for each issue: one that has none is named without minutes.
  static List<Map<String, dynamic>> _estimatesOf(Map<String, dynamic> answer) => [
    for (final placed in (answer['placements'] as List? ?? const []).cast<Map<String, dynamic>>())
      if (placed['kind'] == null || placed['kind'] == 'GROUP')
        {
          'issue': (placed['group'] as String).split(':').last,
          if (placed['unestimated'] != true)
            if ((placed['start'], placed['end']) case (final String start, final String end))
              'estimate': DateTime.parse(end).difference(DateTime.parse(start)).inMinutes,
          'source': PlanVariantEstimateSource.tracker,
        },
  ];

  /// While set, holds back each preview's answer asked meanwhile, as [planGate] does a plan's.
  Completer<void>? previewGate;

  /// Each preview asked, its inputs in the order asked, one refused included.
  final List<PlanInputs> planPreviews = [];

  /// Weighs [inputs] over a copy of the plan and changes nothing: refused as [setPlanInputs] refuses them, and an order
  /// that names an issue the plan does not hold or one twice as `InvalidInput`. An issue the order leaves out follows
  /// those it names.
  @override
  Future<PlanPreview> previewPlan(String project, String plan, PlanInputs inputs, int seen) async {
    planPreviews.add(inputs);
    final gate = previewGate;
    final PlanPreview answer;
    try {
      answer = _preview(project, plan, inputs, seen);
    } on Object {
      if (gate != null) await gate.future;
      rethrow;
    }
    if (gate != null) await gate.future;
    return answer;
  }

  PlanPreview _preview(String project, String plan, PlanInputs inputs, int seen) {
    final kept = _runningPlan(project, plan, seen);
    _inputsAllowed(kept, subAgents: inputs.subAgents, wip: inputs.wip, tokens: inputs.usage?.tokens);
    if (previewRefused case final refused?) throw refused;
    final given = jsonDecode(jsonEncode(kept)) as Map<String, dynamic>;
    if (inputs.issueOrder case final order?) _orderIssues(given, order);
    _placeAnew(given, subAgents: {...?planSubAgents['$project/$plan'], ...?inputs.subAgents});
    Map<String, dynamic> spot(Map<String, dynamic> placed) => {
      for (final name in const ['lane', 'subLane', 'start', 'end']) name: ?placed[name],
    };
    final before = {
      for (final placed in (kept['placements'] as List? ?? const []).cast<Map<String, dynamic>>())
        placed['group']: spot(placed),
    };
    return PlanPreview.fromJson({
      'revision': seen,
      'ends': given['stories'],
      'critical': const <String>[],
      'moved': [
        for (final placed in (given['placements'] as List? ?? const []).cast<Map<String, dynamic>>())
          if (before[placed['group']] case final from? when jsonEncode(from) != jsonEncode(spot(placed)))
            {'group': placed['group'], 'from': from, 'to': spot(placed)},
      ],
    });
  }

  /// Puts the issues of [answer] in [order], each named by its id, with their steps; one [order] leaves out follows.
  static void _orderIssues(Map<String, dynamic> answer, List<String> order) {
    final placements = (answer['placements'] as List? ?? const []).cast<Map<String, dynamic>>();
    final held = _issuesOf(answer);
    for (final (index, issue) in order.indexed) {
      if (!held.contains(issue) || order.indexOf(issue) != index) {
        throw PlanningRefusal('InvalidInput', {
          'issue': issue,
        }, held.contains(issue) ? 'The order names $issue twice.' : 'The plan holds no issue $issue.');
      }
    }
    answer['placements'] = [
      for (final issue in {...order, ...held})
        for (final placed in placements)
          if (_issueOf(placed) == issue) placed,
    ];
  }

  /// The plan [plan] of [project] at the revision [seen], as a change of it finds it.
  Map<String, dynamic> _runningPlan(String project, String plan, int seen) {
    _plansAllowed(project);
    final answer = _plan(project, plan);
    if (answer['state'] != 'RUNNING') {
      throw PlanningRefusal('NoPlan', const {}, 'The plan $plan of $project does not run.');
    }
    if (answer['revision'] != seen) {
      throw PlanningRefusal('PlanChanged', const {}, 'The plan changed since the revision seen.');
    }
    return answer;
  }

  /// Places [answer]'s groups anew as the mock's planner does: each lane from its first start, each issue in the
  /// plan's order on the lane's row that is free first, its own row before its sub-agents', with its steps before it
  /// on the same row; each group keeps its length. A lane named in [subAgents] has that many sub-agents, another the
  /// ones it has. Each story is built when its last group ends.
  static void _placeAnew(Map<String, dynamic> answer, {Map<String, int> subAgents = const {}}) {
    final placements = (answer['placements'] as List? ?? const []).cast<Map<String, dynamic>>();
    DateTime? time(Object? at) => at is String ? DateTime.parse(at).toUtc() : null;
    final byLane = <String, List<Map<String, dynamic>>>{};
    for (final placed in placements) {
      byLane.putIfAbsent(placed['lane'] as String, () => []).add(placed);
    }
    var order = 0;
    for (final MapEntry(key: lane, value: groups) in byLane.entries) {
      final starts = [for (final placed in groups) ?time(placed['start'])];
      if (starts.isEmpty) continue;
      final from = starts.reduce((a, b) => a.isBefore(b) ? a : b);
      final subs = subAgents[lane] ?? {for (final placed in groups) ?placed['subLane']}.length;
      final rows = <String?, DateTime>{null: from, for (var sub = 1; sub <= subs; sub++) 'sub-agent $sub': from};
      for (final issue in groups.where((placed) => placed['parent'] == null)) {
        final row = rows.entries.reduce((a, b) => b.value.isBefore(a.value) ? b : a).key;
        for (final placed in [
          for (final step in groups)
            if (step['parent'] == issue['group']) step,
          issue,
        ]) {
          final start = time(placed['start']);
          final end = time(placed['end']);
          if (start == null || end == null) continue;
          final at = rows[row]!;
          rows[row] = at.add(end.difference(start));
          if (row == null) {
            placed.remove('subLane');
          } else {
            placed['subLane'] = row;
          }
          placed
            ..['start'] = at.toIso8601String()
            ..['end'] = rows[row]!.toIso8601String()
            ..['order'] = order++;
        }
      }
    }
    final built = <String, DateTime>{};
    for (final placed in placements) {
      final end = time(placed['end']);
      final owner = (placed['group'] as String).split(':').first;
      if (end != null && (built[owner] == null || end.isAfter(built[owner]!))) built[owner] = end;
    }
    for (final story in (answer['stories'] as List).cast<Map<String, dynamic>>()) {
      if (built[(story['story'] ?? story['issue']) as String] case final end?) {
        // The end at P80 moves with the one by the estimates.
        final (before, late) = (time(story['endByEstimates']), time(story['endWithEveryIssueAtP80']));
        if (before != null && late != null) {
          story['endWithEveryIssueAtP80'] = end.add(late.difference(before)).toIso8601String();
        }
        story['endByEstimates'] = end.toIso8601String();
      }
    }
  }

  /// The drafts the mock keeps, by `<project>/<plan>`, each with its id, name, revision and issues as putDraft names
  /// them; their checks are found on the board at each answer, as the planner finds them.
  final Map<String, Map<String, dynamic>> drafts = {};

  /// When the next draft is made; the time now while it is null.
  DateTime? draftMade;

  /// The plans each project's drafts were released into, oldest first, each as getPlan answers it with placements.
  final Map<String, List<Map<String, dynamic>>> releasedPlans = {};

  /// Each draft deleted, as `<project>/<plan>@<seen>`.
  final List<String> deletedDrafts = [];

  /// The projects whose board has no text field Plan, as a project kept in a local directory: the planner names each
  /// of their drafts not ready by the check NO_PLAN_FIELD, which no way in the draft settles.
  final Set<String> withoutPlanField = {};

  /// The minutes an issue of [size] is placed for before an analysis gives its estimate.
  static int _roughMinutes(Object? size) => switch (size) {
    'XS' => 20,
    'S' => 45,
    'M' => 90,
    'L' => 150,
    'XL' => 240,
    _ => 90,
  };

  /// Makes a draft of [issues] as the planner does, under an id of its own; an issue named twice is refused as
  /// `InvalidSettings`.
  @override
  Future<PlanDraft> createDraft(String project, List<PlanDraftIssue> issues) async {
    _plansAllowed(project);
    _draftIssuesAllowed(issues);
    final listed = machinePlans ??= mockMachinePlans(DateTime.now().toUtc());
    var number = listed.length + 1;
    while (listed.any((plan) => plan['id'] == 'draft-$number') || drafts.containsKey('$project/draft-$number')) {
      number++;
    }
    newPlans.add(project);
    final draft = <String, dynamic>{
      'id': 'draft-$number',
      'revision': 1,
      'made': (draftMade ?? DateTime.now()).toUtc().toIso8601String(),
      'issues': [for (final issue in issues) issue.toJson()],
    };
    drafts['$project/draft-$number'] = draft;
    return _draftAnswered(project, draft);
  }

  @override
  Future<PlanDraft> readDraft(String project, String plan) async {
    _plansAllowed(project);
    if (drafts['$project/$plan'] == null) {
      final listed = (machinePlans ?? const <Map<String, dynamic>>[])
          .where((each) => each['project'] == project && each['id'] == plan && each['state'] == 'DRAFT')
          .firstOrNull;
      if (listed != null) return PlanDraft.fromJson(_drafted(_listedDraftAnswer(listed)));
    }
    return PlanDraft.fromJson(_drafted(_draftAnswer(project, _keptDraft(project, plan))));
  }

  /// A draft the machine's list names alone, answered from its summary: as many issues as it counts, numbered in its
  /// first story, its checks as a refused release names them, one first task for each of its stories and one reading
  /// and two rounds of a rework and a reading for each issue, all in the repository named as its project.
  Map<String, dynamic> _listedDraftAnswer(Map<String, dynamic> summary) => {
    'id': summary['id'],
    'name': ?summary['name'],
    'revision': summary['revision'],
    'made': summary['made'] ?? DateTime.now().toUtc().toIso8601String(),
    'issues': [
      for (var each = 1; each <= (summary['issues'] as int? ?? 0); each++)
        {
          'issue': '${summary['id']}-$each',
          'story': ?((summary['stories'] as List? ?? const []).firstOrNull as Map?)?['story'],
        },
    ],
    'checks': _listedChecks(summary),
    'modes': const <Object>[],
    'plan': {
      'id': summary['id'],
      'state': 'DRAFT',
      'revision': summary['revision'],
      'stories': const <Object>[],
      'placements': const <Object>[],
      'bounds': summary['bounds'],
      'held': const <Object>[],
      'calibration': _uncalibrated,
      if (deputyNamed) 'deputy': _deputyOff(),
    },
    'release': {
      'firstTasks': (summary['stories'] as List? ?? const []).length,
      'heldBack': 0,
      'laterTasks': (summary['issues'] as int? ?? 0) * 5,
      ..._standing,
      'releaseRepositories': [
        {'repository': summary['project'], 'wanted': (summary['stories'] as List? ?? const []).length},
      ],
      'wholeProject': false,
      'byPerson': const <Object>[],
    },
  };

  /// The checks a draft the machine's list names alone has, each as a check of the issue its words begin with, as the
  /// planner names them.
  static List<Map<String, dynamic>> _listedChecks(Map<String, dynamic> summary) => [
    for (final listed in (summary['checks'] as List? ?? const []).cast<Map<String, dynamic>>())
      {
        'kind': listed['code'],
        'issue': _checkIssue.firstMatch(listed['text'] as String)?.group(1) ?? listed['text'],
        'settles': const <String>[],
      },
  ];

  /// The analysis of each draft that has one, by `project/plan`; none unless a test names it, as the mock mode
  /// answers no analysis.
  final Map<String, String> draftAnalyses = {};

  /// The drafts whose analysis could not be made, by `project/plan`, each with the reason, or null where none is kept.
  final Map<String, String?> analysesNotMade = {};

  /// The analyses the person accepted, by their ids.
  final Set<String> analysesAccepted = {};

  /// The check of the analysis of [plan] of [project], on its first issue [first]: ANALYSIS_NOT_MADE while none could be
  /// made, ANALYSIS_NOT_ACCEPTED while its analysis waits.
  Map<String, dynamic>? _analysisCheck(String project, String plan, String? first) {
    if (first != null && analysesNotMade.containsKey('$project/$plan')) {
      return {
        'kind': 'ANALYSIS_NOT_MADE',
        'issue': first,
        'names': ?analysesNotMade['$project/$plan'],
        'settles': const <String>[],
      };
    }
    final analysis = draftAnalyses['$project/$plan'];
    if (analysis == null || first == null || analysesAccepted.contains(analysis)) return null;
    return {'kind': 'ANALYSIS_NOT_ACCEPTED', 'issue': first, 'names': analysis, 'settles': const <String>[]};
  }

  /// The work modes the mock's rules name for a story or an issue of no story, by its id; one not named offers
  /// [defaultModes].
  final Map<String, List<String>> offeredModes = {};

  /// The modes the mock's rules name where [offeredModes] names none.
  static const defaultModes = ['AGENT', 'UNATTENDED'];

  /// Sets the draft's issues and work modes as the planner does: a stale [seen] is refused as `PlanChanged`, an issue
  /// named twice or a mode of a run the draft does not order, or one its rule does not offer, as `InvalidSettings`;
  /// the draft goes one revision on.
  @override
  Future<PlanDraft> putDraft(
    String project,
    String plan,
    List<PlanDraftIssue> issues,
    int seen, {
    Map<String, String> modes = const {},
  }) async {
    _plansAllowed(project);
    final draft = _keptDraft(project, plan);
    if (draft['revision'] != seen) {
      throw PlanningRefusal('PlanChanged', {'project': project}, 'The draft changed since the revision seen.');
    }
    _draftIssuesAllowed(issues);
    final offered = {
      for (final entry in _draftModes(project, {
        'issues': [for (final issue in issues) issue.toJson()],
      }))
        entry['run'] as String: entry['offered'] as List<String>,
    };
    for (final MapEntry(key: run, value: mode) in modes.entries) {
      if (!(offered[run]?.contains(mode) ?? false)) {
        throw PlanningRefusal('InvalidSettings', {'run': run}, '$run cannot take the mode $mode.');
      }
    }
    draft
      ..['issues'] = [for (final issue in issues) issue.toJson()]
      ..['modes'] = Map<String, String>.of(modes)
      ..['revision'] = seen + 1;
    return _draftAnswered(project, draft);
  }

  /// The work modes of each story and issue of no story of [draft] an agent works, as the planner answers them: the
  /// mode chosen, else the plan's default, the unattended mode where it is offered.
  List<Map<String, dynamic>> _draftModes(String project, Map<String, dynamic> draft) {
    final found = _boardIssues(project);
    final chosen = (draft['modes'] as Map<String, String>?) ?? const {};
    final runs = <String>[];
    for (final issue in (draft['issues'] as List).cast<Map<String, dynamic>>()) {
      final board = found[issue['issue'] as String]?.$2;
      if (board == null || board['worker'] == 'MANUAL') continue;
      final run = issue['story'] as String? ?? issue['issue'] as String;
      if (!runs.contains(run)) runs.add(run);
    }
    return [
      for (final run in runs)
        {
          'run': run,
          'offered': offeredModes[run] ?? defaultModes,
          'chosen':
              chosen[run] ??
              ((offeredModes[run] ?? defaultModes).contains('UNATTENDED')
                  ? 'UNATTENDED'
                  : (offeredModes[run] ?? defaultModes).first),
          'picked': chosen.containsKey(run),
        },
    ];
  }

  /// Deletes the draft as the planner does: a stale [seen] is refused as `PlanChanged`; the machine's list leaves it
  /// out.
  @override
  Future<void> deleteDraft(String project, String plan, int seen) async {
    _plansAllowed(project);
    final draft = _keptDraft(project, plan);
    if (draft['revision'] != seen) {
      throw PlanningRefusal('PlanChanged', {'project': project}, 'The draft changed since the revision seen.');
    }
    drafts.remove('$project/$plan');
    machinePlans?.removeWhere((each) => each['project'] == project && each['id'] == plan);
    deletedDrafts.add('$project/$plan@$seen');
  }

  /// The draft [plan] of [project]; one the mock does not keep is refused as `NoPlan`.
  Map<String, dynamic> _keptDraft(String project, String plan) =>
      drafts['$project/$plan'] ??
      (throw PlanningRefusal('NoPlan', {'project': project}, 'The mock keeps no draft $plan of $project.'));

  /// Refuses an issue named twice as `InvalidSettings`.
  static void _draftIssuesAllowed(List<PlanDraftIssue> issues) {
    final seen = <String>{};
    for (final issue in issues) {
      if (!seen.add(issue.issue)) {
        throw PlanningRefusal('InvalidSettings', {'issue': issue.issue}, '${issue.issue} is named twice.');
      }
    }
  }

  /// Answers [draft] and keeps the machine's list in step with it: its issues, stories and open checks.
  PlanDraft _draftAnswered(String project, Map<String, dynamic> draft) {
    final answer = _draftAnswer(project, draft);
    final read = PlanDraft.fromJson(_drafted(answer));
    final found = _boardIssues(project);
    final titles = {
      for (final story in (board(project)['stories'] as List? ?? const []).cast<Map<String, dynamic>>())
        story['id'] as String: story['title'] as String?,
    };
    final summary = <String, dynamic>{
      'id': read.id,
      'name': ?read.name,
      'state': 'DRAFT',
      'project': project,
      'revision': read.revision,
      'made': draft['made'],
      'issues': read.issues.length,
      'built': 0,
      'bounds': {'end': DateTime.now().toUtc().add(const Duration(hours: 12)).toIso8601String(), 'tokens': 600000000},
      'needsYou': 0,
      'lanes': const <Object>[],
      // Its stories, then its issues of no story, as listPlans names them.
      'stories': [
        for (final story in {for (final issue in read.issues) ?issue.story}) {'story': story, 'title': ?titles[story]},
        for (final issue in read.issues)
          if (issue.story == null) {'issue': issue.issue, 'title': ?found[issue.issue]?.$2['title'] as String?},
      ],
      'checks': [
        for (final check in read.checks) {'code': check.kind, 'text': check.words},
      ],
    };
    final listed = machinePlans ??= mockMachinePlans(DateTime.now().toUtc());
    final at = listed.indexWhere((each) => each['project'] == project && each['id'] == read.id);
    if (at < 0) {
      listed.add(summary);
    } else {
      listed[at] = summary;
    }
    return read;
  }

  /// [draft] as getDraft answers it, with its open checks on [project]'s board and its plan placed on it.
  Map<String, dynamic> _draftAnswer(String project, Map<String, dynamic> draft) => {
    'id': draft['id'],
    'name': ?draft['name'],
    'revision': draft['revision'],
    'made': draft['made'] ??= (draftMade ?? DateTime.now()).toUtc().toIso8601String(),
    if (!analysesNotMade.containsKey('$project/${draft['id']}'))
      'draftAnalysis': ?draftAnalyses['$project/${draft['id']}'],
    'issues': draft['issues'],
    'checks': _draftChecks(project, draft),
    'modes': _draftModes(project, draft),
    'plan': {
      ..._placed(project, draft['id'] as String, [
        for (final issue in (draft['issues'] as List).cast<Map<String, dynamic>>()) PlanDraftIssue.fromJson(issue),
      ], draft['revision'] as int),
      'state': 'DRAFT',
      if (deputyNamed) 'deputy': _deputyOff(),
    },
    'release': _draftRelease(project, draft),
  };

  /// The starts of the deputy and the assistant over a plan's time, as the planner counts them for four hours.
  Map<String, int> get _standing => {'deputyStarts': deputyNamed ? 2 : 0, 'assistantStarts': 1};

  /// What a release of [draft] has to name, counted as the planner counts it with the mock's rules: one first task for
  /// each repository of a story, none held back, and for each open issue an agent works one reading and two rounds of
  /// a rework and a reading; an issue a person works is named and not counted.
  Map<String, dynamic> _draftRelease(String project, Map<String, dynamic> draft) {
    final found = _boardIssues(project);
    final byRun = <String, List<Map<String, dynamic>>>{};
    final byPerson = <String>[];
    for (final issue in (draft['issues'] as List).cast<Map<String, dynamic>>()) {
      final id = issue['issue'] as String;
      final board = found[id]?.$2;
      if (board == null) continue;
      if (board['worker'] == 'MANUAL') {
        byPerson.add(id);
        continue;
      }
      byRun.putIfAbsent(issue['story'] as String? ?? id, () => []).add(board);
    }
    final repositories = <String>{};
    var first = 0;
    var later = 0;
    for (final issues in byRun.values) {
      final named = {for (final issue in issues) issue['repository'] as String? ?? 'porelo'};
      first += named.length;
      later += issues.length * 5;
      repositories.addAll(named);
    }
    return {
      'firstTasks': first,
      'heldBack': 0,
      'laterTasks': later,
      ..._standing,
      'releaseRepositories': [
        for (final repository in repositories.toList()..sort()) {'repository': repository, 'wanted': 0},
      ],
      'wholeProject': false,
      'byPerson': byPerson,
    };
  }

  /// The board's issues of [project] by their ids, each with the story that holds it, or none.
  Map<String, (String?, Map<String, dynamic>)> _boardIssues(String project) {
    final current = board(project);
    final found = <String, (String?, Map<String, dynamic>)>{};
    for (final story in (current['stories'] as List? ?? const []).cast<Map<String, dynamic>>()) {
      for (final issue in (story['issues'] as List? ?? const []).cast<Map<String, dynamic>>()) {
        found.putIfAbsent(issue['id'] as String, () => (story['id'] as String, issue));
      }
    }
    for (final issue in (current['issues'] as List? ?? const []).cast<Map<String, dynamic>>()) {
      found.putIfAbsent(issue['id'] as String, () => (null, issue));
    }
    return found;
  }

  /// The open checks of [draft] as the planner finds them, per issue in the order of their kinds. The mock takes an
  /// issue's size as its estimate, the states of the workflow's phase `Backlog` as its backlog and a state of kind
  /// CLOSED as done; a running plan is the project's plan and each plan a draft of it was released into.
  List<Map<String, dynamic>> _draftChecks(String project, Map<String, dynamic> draft) {
    final current = board(project);
    final found = _boardIssues(project);
    final backlog = {
      for (final phase in (current['phases'] as List? ?? const []).cast<Map<String, dynamic>>())
        if (phase['name'] == 'Backlog') ...(phase['states'] as List).cast<String>(),
    };
    final closed = {
      for (final state in (current['states'] as List? ?? const []).cast<Map<String, dynamic>>())
        if (state['kind'] == 'CLOSED') state['name'] as String,
    };
    final storyIssues = {
      for (final story in (current['stories'] as List? ?? const []).cast<Map<String, dynamic>>())
        story['id'] as String: {
          for (final issue in (story['issues'] as List? ?? const []).cast<Map<String, dynamic>>())
            issue['id'] as String,
        },
    };
    String? parentOf(String id) => found[id]?.$2['parent'] as String?;
    final running = <String, Set<String>>{
      for (final plan in [?plans[project], ...?releasedPlans[project]])
        if (plan['state'] == 'RUNNING')
          plan['id'] as String: {
            for (final placed in (plan['placements'] as List? ?? const []).cast<Map<String, dynamic>>())
              (placed['group'] as String).split(':').last,
          },
    };
    String? heldBy(String id) {
      final parent = parentOf(id);
      for (final MapEntry(key: plan, value: held) in running.entries) {
        if (plan != draft['id'] && (held.contains(id) || parent != null && held.contains(parent))) return plan;
      }
      return null;
    }

    final entries = (draft['issues'] as List).cast<Map<String, dynamic>>();
    final inDraft = {for (final entry in entries) entry['issue'] as String};
    final checks = <Map<String, dynamic>>[];
    void check(String kind, String issue, String? names, List<String> settles) =>
        checks.add({'kind': kind, 'issue': issue, 'names': ?names, 'settles': settles});
    if (withoutPlanField.contains(project) && entries.isNotEmpty) {
      check('NO_PLAN_FIELD', entries.first['issue'] as String, 'Plan', const []);
    }
    for (final entry in entries) {
      final id = entry['issue'] as String;
      final issue = found[id]?.$2;
      if (issue == null) {
        check('NOT_ON_BOARD', id, null, const ['LEAVE_OUT']);
        continue;
      }
      final story = entry['story'] as String?;
      final parent = issue['parent'] as String?;
      if (story != null &&
          !(storyIssues[story]?.contains(id) ?? false) &&
          !(parent != null && (storyIssues[story]?.contains(parent) ?? false))) {
        check('NOT_IN_STORY', id, story, const ['LEAVE_OUT']);
      }
      if (!backlog.contains(issue['state'])) {
        check('NOT_IN_BACKLOG', id, issue['state'] as String?, const ['LEAVE_OUT']);
      }
      final size = issue['size'];
      if (size is! String || size.isEmpty) check('NO_ESTIMATE', id, null, const ['LEAVE_OUT']);
      for (final by in (issue['blockedBy'] as List? ?? const []).cast<String>()) {
        final blocker = found[by]?.$2;
        final done = blocker != null && closed.contains(blocker['state']);
        final up = parentOf(by);
        final held = inDraft.contains(by) || up != null && inDraft.contains(up);
        if (!done && !held && heldBy(by) == null) {
          check('DEPENDENCY_OUTSIDE', id, by, const ['TAKE_IN', 'LEAVE_OUT']);
        }
      }
      if (heldBy(id) case final plan?) check('HELD_BY_PLAN', id, plan, const ['LEAVE_OUT']);
    }
    // Its analysis's check last, as the planner names it.
    if (_analysisCheck(project, draft['id'] as String, entries.firstOrNull?['issue'] as String?) case final waits?) {
      checks.add(waits);
    }
    return checks;
  }

  /// The minutes estimated of an issue by its id, or null for none, where they are not the rough minutes of its size.
  final Map<String, double?> estimates = {};

  /// Each reading of the candidates, as its search's text, or null for one of the whole board.
  final List<String?> candidateReads = [];

  /// Judges each issue of the board by the checks a draft of it alone would have, as the planner does: one waiting for
  /// a blocker that cannot be planned is not ready, and blockers that wait on each other are judged together.
  @override
  Future<PlanCandidates> readPlanCandidates(String project, {String? text}) async {
    candidateReads.add(text);
    _plansAllowed(project);
    final current = board(project);
    final found = _boardIssues(project);
    final built = {
      for (final state in (current['states'] as List? ?? const []).cast<Map<String, dynamic>>())
        if (state['kind'] == 'CLOSED' || state['kind'] == 'REVIEW') state['name'] as String,
    };
    bool isBuilt(String id) => built.contains(found[id]?.$2['state']);
    bool twice(String id) =>
        (found[id]!.$2['warnings'] as List? ?? const []).any((warning) => (warning as Map)['kind'] == 'IdTwice');
    double? estimateOf(String id) {
      if (estimates.containsKey(id)) return estimates[id];
      final size = found[id]!.$2['size'];
      return size is String && size.isNotEmpty ? _roughMinutes(size).toDouble() : null;
    }

    List<Map<String, dynamic>> reasonsOf(String id) {
      if (twice(id)) {
        return const [
          {'kind': 'NOT_ON_BOARD'},
        ];
      }
      final checks = _draftChecks(project, {
        'id': '',
        'issues': [
          {'issue': id, 'story': ?found[id]!.$1},
        ],
      });
      final kinds = ['NOT_IN_BACKLOG', 'NO_ESTIMATE', 'DEPENDENCY_OUTSIDE', 'HELD_BY_PLAN'];
      return [
        for (final kind in kinds)
          if (kind == 'NO_ESTIMATE') ...[
            if (estimateOf(id) == null) {'kind': kind},
          ] else
            for (final check in checks)
              if (check['kind'] == kind && !(kind == 'DEPENDENCY_OUTSIDE' && isBuilt(check['names'] as String)))
                {'kind': kind, 'names': ?check['names']},
      ];
    }

    final reasons = {for (final id in found.keys) id: reasonsOf(id)};
    final ready = {
      for (final MapEntry(key: id, value: against) in reasons.entries)
        if (against.every((reason) => reason['kind'] == 'DEPENDENCY_OUTSIDE')) id,
    };
    for (var before = -1; before != ready.length;) {
      before = ready.length;
      // A blocker comes along with the issue it is a part of.
      ready.removeWhere(
        (id) => reasons[id]!.any(
          (reason) => !ready.contains(reason['names']) && !ready.contains(found[reason['names']]?.$2['parent']),
        ),
      );
    }
    final titles = {
      for (final story in (current['stories'] as List? ?? const []).cast<Map<String, dynamic>>())
        story['id'] as String: story['title'] as String? ?? '',
    };
    final parts = (text ?? '').toLowerCase().split(RegExp(r'\s+'));
    bool holds(String id) {
      final (story, issue) = found[id]!;
      final searched = [?story, ?titles[story], id, ?issue['title'], ?issue['text']].join(' ').toLowerCase();
      return parts.every(searched.contains);
    }

    return PlanCandidates.fromJson({
      'revision': current['revision'],
      'planField': !withoutPlanField.contains(project),
      'candidates': [
        for (final id in found.keys)
          if (holds(id))
            {
              'issue': id,
              if (!twice(id)) 'estimate': ?estimateOf(id),
              'built': !twice(id) && isBuilt(id),
              'ready': ready.contains(id),
              'reasons': reasons[id],
            },
      ],
    });
  }

  /// [issues] placed as the planner places a draft, released or not, before an analysis: each open issue of the board
  /// on the lane of its repository's agent, after what it waits for, one after the other from the project's plan's
  /// start, for its size's rough minutes, marked as not analyzed. One without a size counts as not estimated, for zero
  /// minutes; one that waits on an open issue not among [issues] has no time, nor has what waits for it.
  Map<String, dynamic> _placed(String project, String id, List<PlanDraftIssue> issues, int revision) {
    final current = board(project);
    final found = _boardIssues(project);
    final running = (plans[project]?['placements'] as List? ?? const []).cast<Map<String, dynamic>>();
    final laneOf = {
      for (final placed in running)
        if (placed['repository'] case final String repository) repository: placed['lane'] as String,
    };
    final begin =
        [
          for (final placed in running)
            if (placed['start'] case final String start) DateTime.parse(start).toUtc(),
        ].fold<DateTime?>(null, (a, b) => a == null || b.isBefore(a) ? b : a) ??
        DateTime.utc(2026, 1, 1, 8);
    final free = <String, DateTime>{};
    final placements = <Map<String, dynamic>>[];
    final bound = begin.add(const Duration(hours: 12));
    final closed = {
      for (final state in (current['states'] as List? ?? const []).cast<Map<String, dynamic>>())
        if (state['kind'] == 'CLOSED') state['name'] as String,
    };
    bool open(String id) => !closed.contains(found[id]?.$2['state']);
    final placed = [
      for (final each in issues)
        if (found.containsKey(each.issue) && open(each.issue)) each,
    ];
    final groups = {
      for (final each in placed) each.issue: each.story == null ? each.issue : '${each.story}:${each.issue}',
    };
    List<String> waitsFor(String id) => [
      for (final by in (found[id]!.$2['blockedBy'] as List? ?? const []).cast<String>())
        if (open(by)) by,
    ];
    String laneFor(String repository) =>
        laneOf[repository] ??
        repository.replaceFirst('porelo-', '').replaceFirstMapped(RegExp('^.'), (m) => m[0]!.toUpperCase());

    // Each issue's start and end, after what it waits for; one that waits on what has none gets none.
    final times = <String, (DateTime, DateTime)>{};
    for (var left = [for (final each in placed) each.issue]; left.isNotEmpty;) {
      final next = left.where((id) => waitsFor(id).every(times.containsKey)).firstOrNull;
      if (next == null) break;
      final lane = laneFor(found[next]!.$2['repository'] as String? ?? 'porelo');
      final start = [
        free[lane] ?? begin,
        for (final by in waitsFor(next)) times[by]!.$2,
      ].reduce((a, b) => b.isAfter(a) ? b : a);
      final size = found[next]!.$2['size'];
      final end = start.add(Duration(minutes: size == null ? 0 : _roughMinutes(size)));
      times[next] = (start, end);
      free[lane] = end;
      left = [
        for (final id in left)
          if (id != next) id,
      ];
    }
    final ends = <String, (DateTime?, Map<String, dynamic>)>{};
    for (final each in placed) {
      final id = each.issue;
      final issue = found[id]!.$2;
      final story = each.story;
      final repository = issue['repository'] as String? ?? 'porelo';
      final time = times[id];
      final estimated = issue['size'] != null;
      final needs = [for (final by in waitsFor(id)) ?groups[by]];
      placements.add({
        'group': groups[id],
        'lane': laneFor(repository),
        'repository': repository,
        'kind': 'GROUP',
        'order': placements.length,
        'reason': time == null
            ? {'code': 'BLOCKED_BY', 'text': 'Waits until its blocker or wait is done.'}
            : !estimated
            ? {'code': 'UNESTIMATED', 'text': 'Its issues have no estimate, so it counts zero minutes.'}
            : {'code': 'NOT_ANALYZED', 'text': 'Not analyzed yet: its length is its size\'s rough minutes. $id.'},
        if (!estimated) 'unestimated': true,
        if (needs.isNotEmpty) 'needs': needs,
        'start': ?time?.$1.toIso8601String(),
        'end': ?time?.$2.toIso8601String(),
        if (issue['title'] case final String title) 'title': title,
        if (issue['size'] case final String size) 'size': size,
        if (issue['priority'] case final String priority) 'priority': priority,
        if (issue['link'] case final String link) 'link': link,
      });
      final owner = story ?? id;
      final known = ends[owner];
      final entry =
          known?.$2 ??
          {
            if (story == null) 'issue': id else 'story': story,
            'baseline': {'at': begin.toIso8601String(), 'end': bound.toIso8601String()},
            'milestones': const <String>[],
            if (story == null)
              if (issue['title'] case final String title) 'title': title,
            if (story != null)
              for (final each in (current['stories'] as List).cast<Map<String, dynamic>>())
                if (each['id'] == story)
                  if (each['title'] case final String title) 'title': title,
          };
      // A story with nothing timed and estimated keeps the plan's end as its own, as the planner answers it.
      final end = time == null ? bound : (estimated ? time.$2 : null);
      final last = [?known?.$1, ?end].fold<DateTime?>(null, (a, b) => a == null || b.isAfter(a) ? b : a);
      ends[owner] = (last, entry);
    }
    return {
      'id': id,
      'state': 'RUNNING',
      'revision': revision,
      'bounds': {'end': bound.toIso8601String(), 'tokens': 600000000},
      'held': const <Object>[],
      'calibration': _uncalibrated,
      'stories': [
        for (final (end, entry) in ends.values) {...entry, 'endByEstimates': (end ?? bound).toIso8601String()},
      ],
      'placements': placements,
    };
  }

  /// Every plan of the machine as `GET /plans` answers them, each in [PlanSummary]'s form; [mockMachinePlans] counted
  /// from the first read until a test sets its own.
  List<Map<String, dynamic>>? machinePlans;

  /// How often the machine's plans were read; while [plansRefused] is set, a read throws it.
  int plansReads = 0;
  PlanningRefusal? plansRefused;

  /// Those that follow the plans' changes, each told by [tellPlans]; while [plansFollowRefused] is set, a following
  /// begun is refused with it.
  final plansFollowers = <({void Function() changed, void Function(Object refusal) refused})>[];
  PlanningRefusal? plansFollowRefused;

  /// How often a following of the plans' changes began.
  int plansFollows = 0;

  /// Tells each follower of the plans' changes of one change, as the planner's stream does.
  void tellPlans() {
    for (final follower in [...plansFollowers]) {
      follower.changed();
    }
  }

  @override
  PlansFollowing followPlans(void Function() changed, void Function(Object refusal) refused) {
    plansFollows++;
    final follower = (changed: changed, refused: refused);
    if (plansFollowRefused case final refusal?) {
      scheduleMicrotask(() => refused(refusal));
      return _MockFollowing(() {});
    }
    plansFollowers.add(follower);
    return _MockFollowing(() => plansFollowers.remove(follower));
  }

  /// Each release asked, as `<project>/<plan>@<seen>`, and each project a new draft was made for.
  final List<String> releases = [];

  /// The end and the tokens each release named, in the order of the releases.
  final List<(DateTime, int)> releasedWith = [];

  /// Whether each release asked for the plan's deputy.
  final List<bool> releasedDeputies = [];

  /// Whether the work rules name a deputy's role, so that each draft and each plan released from one has a deputy.
  bool deputyNamed = true;

  static const _noDeputy = PlanningRefusal('InvalidSettings', {}, 'The work rules name no role of a deputy.');

  static Map<String, dynamic> _deputyOff() => {
    'state': 'OFF',
    'switches': <Object>[],
    'ran': <Object>[],
    'acts': <Object>[],
  };

  /// Switches the deputy of [plan], which runs, or is gone, at once.
  void _switchDeputy(Map<String, dynamic> plan, {required bool on}) {
    final deputy = plan['deputy'] as Map<String, dynamic>;
    final at = now().toUtc().toIso8601String();
    final ran = [...(deputy['ran'] as List).cast<Map<String, dynamic>>()];
    if (!on && ran.isNotEmpty && ran.last['until'] == null) ran.add({...ran.removeLast(), 'until': at});
    plan['deputy'] = {
      'state': on ? 'RUNNING' : 'OFF',
      'switches': [
        ...deputy['switches'] as List,
        {'at': at, 'on': on},
      ],
      'ran': [
        ...ran,
        if (on) {'since': at, 'weaker': false, 'runtime': 'standard', 'lacks': <String>[]},
      ],
      'acts': deputy['acts'],
    };
  }

  /// Switches a running plan's deputy as the planner does: a plan that does not run is refused as `NoPlan`, one without
  /// a deputy as `InvalidSettings`; the value it has already changes nothing, another takes the plan one revision on.
  @override
  Future<Plan> switchDeputy(String project, String plan, {required bool on}) async {
    _plansAllowed(project);
    final answer = _plan(project, plan);
    if (answer['state'] != 'RUNNING') {
      throw PlanningRefusal('NoPlan', const {}, 'The plan $plan of $project does not run.');
    }
    final deputy = answer['deputy'] as Map<String, dynamic>?;
    if (deputy == null) throw _noDeputy;
    if (on != (deputy['state'] != 'OFF')) {
      _switchDeputy(answer, on: on);
      answer['revision'] = (answer['revision'] as int) + 1;
    }
    return Plan.fromJson({...answer}..remove('placements'));
  }

  final List<String> newPlans = [];

  /// Answers every plan of the machine as the planner does: while a board it holds says the homeserver is missing,
  /// refused as `PlansNeedHomeserver`.
  @override
  Future<PlansList> readPlans() async {
    plansReads++;
    if (plansRefused case final refused?) throw refused;
    for (final project in boards.keys) {
      _plansAllowed(project);
    }
    final plans = machinePlans ??= mockMachinePlans(DateTime.now().toUtc());
    return PlansList.fromJson({'plans': plans});
  }

  /// Releases the draft as the planner would: a plan that is no draft, or a draft that is gone, is refused as `NoPlan`,
  /// a stale [seen] as `PlanChanged`, a draft of no issue as `DraftEmpty`, a draft whose only open check is its
  /// analysis's as `DraftAnalysisNotAccepted`, one with another check open as `DraftNotReady` naming its checks. The draft becomes a running plan of its own,
  /// kept in [releasedPlans] and listed as running, and the project's plan is left as it is; each story is ordered with
  /// an offer per issue, and each issue of no story is held and named as `IssueOfNoStory`, as the planner names one
  /// whose id is no tracker reference. A draft of the machine's
  /// list that the mock keeps no issues of is released as listed, with no order.
  @override
  Future<PlanReleased> releasePlan(
    String project,
    String plan,
    int seen, {
    required DateTime end,
    required int tokens,
    required bool deputy,
  }) async {
    _plansAllowed(project);
    final listed = machinePlans ??= mockMachinePlans(DateTime.now().toUtc());
    final summary = listed.where((each) => each['project'] == project && each['id'] == plan).firstOrNull;
    final draft = drafts['$project/$plan'];
    // Judged first, as the planner judges them before it writes anything.
    if (!end.isAfter(now())) {
      throw const PlanningRefusal('InvalidSettings', {}, "A plan's end must be later than now.");
    }
    _endAllowed(end);
    if (deputy && !deputyNamed) throw _noDeputy;
    if (tokens < 1000000 || tokens > 100000000000) {
      throw const PlanningRefusal(
        'InvalidSettings',
        {},
        "A plan's tokens must be a whole number from 1,000,000 to 100,000,000,000.",
      );
    }
    if (draft == null && summary?['state'] != 'DRAFT') {
      throw PlanningRefusal('NoPlan', {'project': project}, 'The mock keeps no draft $plan of $project.');
    }
    if ((draft ?? summary)!['revision'] != seen) {
      throw PlanningRefusal('PlanChanged', {'project': project}, 'The draft changed since the revision seen.');
    }
    final issues = [for (final issue in (draft?['issues'] as List? ?? const [])) PlanDraftIssue.fromJson(issue)];
    if (draft != null ? issues.isEmpty : summary!['issues'] == 0) {
      throw PlanningRefusal('DraftEmpty', {'project': project}, 'A draft without an issue is not released.');
    }
    // A draft listed alone names its checks by code and words, and its analysis's as the planner finds it now.
    final checks = draft == null ? _listedChecks(summary!) : _draftChecks(project, draft);
    const analysisKinds = ['ANALYSIS_NOT_ACCEPTED', 'ANALYSIS_NOT_MADE'];
    if (draft == null && !checks.any((check) => analysisKinds.contains(check['kind']))) {
      if (_analysisCheck(project, plan, plan) case final waits?) checks.add(waits);
    }
    if (checks.length == 1 && checks.single['kind'] == 'ANALYSIS_NOT_MADE') {
      final why = checks.single['names'];
      throw PlanningRefusal('DraftAnalysisNotAccepted', {
        'project': project,
        'checks': checks,
      }, "The plan's analysis could not be made${why == null ? '' : ': $why'}.");
    }
    if (checks.length == 1 && checks.single['kind'] == 'ANALYSIS_NOT_ACCEPTED') {
      throw PlanningRefusal('DraftAnalysisNotAccepted', {
        'project': project,
        'analysis': ?checks.single['names'],
        'checks': checks,
      }, "The plan's analysis is not accepted yet; accept it before the release.");
    }
    if (checks.isNotEmpty) {
      final count = checks.length;
      throw PlanningRefusal(
        'DraftNotReady',
        {'project': project, 'checks': checks},
        'The draft has $count open ${count == 1 ? 'check' : 'checks'}; settle ${count == 1 ? 'it' : 'them'} before '
            'the release.',
      );
    }
    releases.add('$project/$plan@$seen');
    final started = issues.isEmpty
        ? <String, dynamic>{
            'id': plan,
            'state': 'RUNNING',
            'revision': seen + 1,
            'held': const <Object>[],
            'calibration': _uncalibrated,
            'stories': const <Object>[],
            'placements': const <Object>[],
          }
        : _placed(project, plan, issues, seen + 1);
    started['conversation'] = 'plan-$plan';
    final bounds = {'end': end.toUtc().toIso8601String(), 'tokens': tokens};
    started['bounds'] = bounds;
    releasedWith.add((end, tokens));
    releasedDeputies.add(deputy);
    if (deputyNamed) {
      started['deputy'] = _deputyOff();
      if (deputy) _switchDeputy(started, on: true);
    }
    if ((draft ?? summary)?['name'] case final String name) started['name'] = name;
    releasedPlans.putIfAbsent(project, () => []).add(started);
    drafts.remove('$project/$plan');
    if (summary != null) {
      summary
        ..['state'] = 'RUNNING'
        ..['revision'] = seen + 1
        ..['started'] = DateTime.now().toUtc().toIso8601String()
        ..['bounds'] = bounds
        ..['timeUsed'] = 0
        // A plan that is no draft names no checks.
        ..remove('checks');
    }
    final orders = <Map<String, dynamic>>[];
    final byStory = <String, List<String>>{};
    for (final issue in issues) {
      if (issue.story case final story?) {
        byStory.putIfAbsent(story, () => []).add(issue.issue);
      }
    }
    var offers = 0;
    final ordered = <String>{};
    for (final issue in issues) {
      final story = issue.story;
      if (story == null) {
        orders.add({
          'run': issue.issue,
          'issues': [issue.issue],
          'offers': const <String>[],
          'refused': 'IssueOfNoStory',
          // The mock's ids are local-shaped, which no story id can be, so the planner refuses them as it does.
          'detail': 'An issue of no story is worked under its own id, which ${issue.issue} cannot stand as.',
        });
      } else if (ordered.add(story)) {
        orders.add({
          'run': story,
          'story': story,
          'issues': byStory[story],
          'offers': [
            for (final _ in byStory[story]!) '00000000-0000-4000-8000-${(++offers).toString().padLeft(12, '0')}',
          ],
        });
      }
    }
    return PlanReleased.fromJson({'plan': wholePlacements(started), 'orders': orders});
  }

  /// The issue a listed check's words begin with, before what stands against it.
  static final _checkIssue = RegExp(r'^(.+?) (?:has|is|waits|stands) ');

  /// Each end asked, as `<project>/<plan>@<seen>`.
  final List<String> ends = [];

  /// Ends the running plan as the planner does: a stale [seen] is refused as `PlanChanged`, a plan that does not run as
  /// `NoPlan`. The plan, as served and as the machine's list names it, stands ended by the person.
  @override
  Future<Plan> endPlan(String project, String plan, int seen) async {
    _plansAllowed(project);
    final listed = machinePlans ??= mockMachinePlans(DateTime.now().toUtc());
    final summary = listed.where((each) => each['project'] == project && each['id'] == plan).firstOrNull;
    final served = [?plans[project], ...?releasedPlans[project]].where((each) => each['id'] == plan).lastOrNull;
    final running = (served ?? summary)?['state'] == 'RUNNING';
    if (!running) throw PlanningRefusal('NoPlan', {'project': project}, 'The mock runs no plan $plan of $project.');
    if ((served ?? summary)!['revision'] != seen) {
      throw PlanningRefusal('PlanChanged', {'project': project}, 'The plan changed since the revision seen.');
    }
    ends.add('$project/$plan@$seen');
    const reason = {'code': 'ENDED_BY_PERSON', 'text': 'The person ended the plan.'};
    final now = DateTime.now().toUtc().toIso8601String();
    if (summary != null) {
      summary
        ..['state'] = 'ENDED'
        ..['revision'] = seen + 1
        ..['ended'] = now
        ..['endedReason'] = reason;
    }
    final ended =
        served ??
        <String, dynamic>{
          'id': plan,
          'revision': seen,
          'bounds': summary!['bounds'],
          'held': const <Object>[],
          'calibration': _uncalibrated,
          'stories': const <Object>[],
          'placements': const <Object>[],
        };
    planVariants.remove('$project/$plan');
    ended
      ..['state'] = 'ENDED'
      ..['revision'] = seen + 1;
    return Plan.fromJson(wholePlacements(ended));
  }

  /// The rows of the view `durations` each project answers: repository (null for the project's own), size and the
  /// 80th percentile in minutes.
  final Map<String, List<List<Object?>>> durations = {};

  @override
  Future<PlanDurations> readDurations(String project) async {
    // The planner reads the durations through its query route, which knows no installation: unlike the plan's own
    // routes it is not refused without the homeserver.
    planExtrasReads++;
    if (durationsRefused[project] case final refused?) throw refused;
    return PlanDurations.fromRows(durations[project] ?? const []);
  }

  /// The events each project's plan answers, oldest first, as getPlanEvents answers them.
  final Map<String, List<Map<String, dynamic>>> planEvents = {};

  /// The oldest revision each project still keeps; an older `since` is refused as `RevisionGone`.
  final Map<String, int> planEventsOldest = {};

  /// How many events a page holds.
  int planEventsPage = 50;

  /// A refusal each project's events are answered with instead of its events.
  final Map<String, PlanningRefusal> planEventsRefused = {};

  /// A refusal each project's durations are answered with instead of its durations.
  final Map<String, PlanningRefusal> durationsRefused = {};

  /// Answers the events of [project]'s one plan, whatever [plan] names, from [since], [planEventsPage] at a time, as
  /// the planner pages them.
  @override
  Future<PlanEvents> readPlanEvents(String project, String plan, {required int since}) async {
    planExtrasReads++;
    _plansAllowed(project);
    if (planEventsRefused[project] case final refused?) throw refused;
    final oldest = planEventsOldest[project];
    if (since < 1) throw PlanningRefusal('InvalidName', const {}, 'A revision is a whole number from 1 on.');
    if (oldest != null && since < oldest) {
      throw PlanningRefusal('RevisionGone', {'oldest': oldest}, 'The mock keeps the plan from revision $oldest.');
    }
    final kept = [
      for (final event in planEvents[project] ?? const <Map<String, dynamic>>[])
        if (since <= (event['revision'] as int)) event,
    ];
    final page = kept.take(planEventsPage).toList();
    return PlanEvents.fromJson({'events': page, if (kept.length > page.length) 'next': kept[page.length]['revision']});
  }

  /// What happened under each project's plan, oldest first, as getPlanReport answers its entries.
  final Map<String, List<Map<String, dynamic>>> planReports = {};

  /// The last revision of each project's plan the person marked as read.
  final Map<String, int> planReadTo = {};

  /// The oldest revision each project's report still keeps; an older start is refused as `RevisionGone`.
  final Map<String, int> planReportOldest = {};

  /// How many entries a page of a report holds.
  int planReportPage = 50;

  /// Answers what happened under [project]'s one plan, whatever [plan] names, as the planner does: from [since], else
  /// from after the person's mark, else from the plan's start.
  @override
  Future<PlanReport> readPlanReport(String project, String plan, {int? since}) async {
    _plansAllowed(project);
    final all = planReports[project] ?? const <Map<String, dynamic>>[];
    int revisionOf(Map<String, dynamic> entry) => (entry['event'] as Map<String, dynamic>)['revision'] as int;
    final from = since ?? (planReadTo[project] ?? 0) + 1;
    final oldest = planReportOldest[project];
    if (oldest != null && from < oldest) {
      throw PlanningRefusal('RevisionGone', {'oldest': oldest}, 'The mock keeps the plan from revision $oldest.');
    }
    final left = [
      for (final entry in all)
        if (revisionOf(entry) >= from) entry,
    ];
    final page = left.take(planReportPage).toList();
    final next = left.length > page.length ? revisionOf(left[page.length]) : null;
    final before = all.where((entry) => revisionOf(entry) < from).lastOrNull;
    final stories = (plans[project]?['stories'] as List? ?? const []).cast<Map<String, dynamic>>();
    final started = (stories.firstOrNull?['baseline'] as Map<String, dynamic>?)?['at'];
    return PlanReport.fromJson({
      'since': from,
      if (from != oldest) 'sinceAt': ?(before == null ? started : (before['event'] as Map<String, dynamic>)['at']),
      'revision': next != null ? next - 1 : math.max(from - 1, all.isEmpty ? 0 : revisionOf(all.last)),
      'readTo': ?planReadTo[project],
      'entries': page,
      'next': ?next,
      if (next == null) 'tokensUsed': ?plans[project]?['tokensUsed'],
      if (next == null) 'stories': stories,
    });
  }

  /// Moves the person's mark forward, as the planner does.
  @override
  Future<PlanReadMark> markPlanRead(String project, String plan, int revision) async {
    _plansAllowed(project);
    final mark = math.max(revision, planReadTo[project] ?? 0);
    planReadTo[project] = mark;
    return PlanReadMark(readTo: mark);
  }

  /// Renames the plan of [project] as the planner does: a stale [seen] is refused as `PlanChanged`, a name outside
  /// its rules as `InvalidInput`; the rename takes the plan one revision on.
  @override
  Future<Plan> renamePlan(String project, String plan, String name, int seen) async {
    _plansAllowed(project);
    final answer = _plan(project, plan);
    if (answer['revision'] != seen) {
      throw PlanningRefusal('PlanChanged', const {}, 'The plan changed since the revision seen.');
    }
    final kept = name.trim();
    if (!planNameAllowed(kept)) {
      throw PlanningRefusal('InvalidInput', const {}, "A plan's name is 1 to 120 characters on one line.");
    }
    answer
      ..['name'] = kept
      ..['revision'] = seen + 1;
    return Plan.fromJson({...answer}..remove('placements'));
  }

  @override
  Future<ProjectWorkReply> readProjectWork(String project) async => switch (projectWork[project]) {
    final answer? => ProjectWorkReply.fromJson(answer),
    null => throw PlanningRefusal('NoProjectWork', const {}, 'The mock serves no running work of $project.'),
  };

  @override
  final String label;

  /// Whether this provider predates planning, so every planning call is unsupported.
  bool unsupported = false;

  /// Whole boards that a test can replace independently per project.
  final Map<String, Map<String, dynamic>> boards = {};
  final _changes = StreamController<(String, Map<String, dynamic>)>.broadcast();

  /// A failure of every planning call, supplied by a test.
  Object? failure;

  /// A refusal of saves without failing the board's watch.
  Object? moveFailure;

  /// A story whose saves are refused while unrelated saves go through.
  String? refusedStory;

  /// Detail attached to that refused story.
  String refusalDetail = '';

  /// A save held until the test completes it, so a write is in flight without a timer.
  Completer<void>? moveGate;

  /// A save answer held until the test completes it.
  Completer<void>? moveHeld;

  /// Saves received, each with its project, moves, versions seen, digest and confirmation.
  final List<Map<String, dynamic>> moveCalls = [];

  /// The number of watches open now.
  int watchers = 0;

  /// A refusal of every detail read, independent of the board watch.
  Object? detailFailure;

  /// Failures of single detail reads, by part: `Story`, `Issue list` or `Issue`.
  final Map<String, Object> partFailures = {};

  /// A story read a test answers itself, such as a delayed one.
  Future<StoryReply> Function(String project, String story)? readStory;

  /// An issue-list read a test answers itself.
  Future<IssueList> Function(String project, String story)? readIssues;

  /// Revision-checked work decisions on the same boards, with their calls observable.
  late final work = MockStoryWork(board, push);

  /// Told each start this provider confirmed, with its project and the work it started.
  void Function(String project, Map<String, dynamic> work)? onStarted;

  /// Told each task the mock's planner started itself: its project, story, offer, task and container.
  void Function(String project, String story, String offer, String task, String container)? onTaskStarted;

  /// The current board of [project], a fresh one on first read.
  Map<String, dynamic> board(String project) {
    if (unsupported) throw const PlanningUnsupported('this backend has no planning');
    if (failure case final failure?) throw failure;
    return boards.putIfAbsent(project, mockPlanningBoard);
  }

  /// Replaces [project]'s whole board and shows it on exactly that project's watches.
  void push(String project, Map<String, dynamic> board) {
    boards[project] = board;
    _changes.add((project, board));
    _tell(project, board);
  }

  final _works = <String, ValueNotifier<WorkRead?>>{};

  /// While set, the runs are told to nobody, as of a planner whose first word on them is still to come.
  bool workHeld = false;

  @override
  ValueListenable<WorkRead?> watchWork(String project) => _works.putIfAbsent(project, () => ValueNotifier(null));

  final _rules = <String, ValueNotifier<WorkRulesRead?>>{};

  @override
  ValueListenable<WorkRulesRead?> watchRules(String project) => _rules.putIfAbsent(project, () => ValueNotifier(null));

  void _tell(String project, Map<String, dynamic> board) {
    (watchRules(project) as ValueNotifier<WorkRulesRead?>).value = WorkRulesRead(WorkRules.fromJson(workRules(board)));
    if (!workHeld) (watchWork(project) as ValueNotifier<WorkRead?>).value = workTold(project, board);
  }

  /// The runs told beside [board].
  WorkRead workTold(String project, Map<String, dynamic> board) => mockWorkOf(board);

  /// Tells one frame of the runs of [project] alone, as the planner's event `work` with the members [work] names; its
  /// frame and revision follow what was told where [work] names none.
  void pushWork(String project, Map<String, dynamic> work) {
    final told = watchWork(project) as ValueNotifier<WorkRead?>;
    final held = told.value;
    told.value = WorkRead.applied(
      held,
      WorkFrame.fromJson(
        wholeWorkFrame({
          'frame': held == null ? 0 : held.frame + 1,
          'revision': held?.revision ?? board(project)['revision'],
          ...work,
        }),
      ),
    );
  }

  /// Names [least] as the lowest priority [story] of [project] may be set to, as the planner reports it from the
  /// story's open issues, and shows the board.
  void leastPriorityOf(String project, String story, String least) {
    final current = board(project);
    push(project, {
      ...current,
      'stories': [
        for (final record in (current['stories'] as List).cast<Map<String, dynamic>>())
          record['id'] == story ? {...record, 'leastPriority': least} : record,
      ],
    });
  }

  /// Fails every watch with [error].
  void fail(Object error) => _changes.addError(error);

  /// Ends every watch without another board.
  Future<void> end() => _changes.close();

  /// Whether the watches have ended.
  bool get ended => _changes.isClosed;

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    final proposal = await proposeStoryWork(request.project, request.story, request.to, issues: request.issues);
    final answer = work.call('StartStoryWork', request.toJson());
    // The mock's planner starts each offer itself, as the planner does, unless the test said otherwise.
    final starts = <Map<String, dynamic>>[];
    for (final each in (answer['tasks'] as List).cast<Map<String, dynamic>>()) {
      final offer = each['offer'] as String;
      if (work.startAnswers[offer] case final said?) {
        starts.add(said);
        continue;
      }
      if (work.holdStarts) {
        starts.add({'offer': offer, 'key': offer, 'state': 'waiting', 'waitsOn': 'startsHeld'});
        continue;
      }
      final result = work.startTask(request.project, request.story, PlanningStartTask.fromJson(each));
      onStarted?.call(request.project, result['work'] as Map<String, dynamic>);
      onTaskStarted?.call(
        request.project,
        request.story,
        offer,
        result['task'] as String,
        result['container'] as String,
      );
      starts.add({
        'offer': offer,
        'key': offer,
        'state': 'started',
        'container': result['container'],
        'machine': 'mock',
      });
    }
    return StoryWorkOrder.fromJson({...answer, 'starts': starts})..check(request: request, proposal: proposal);
  }

  /// Where a local project's planning goes back to when its directory is chosen as null.
  String defaultItemsDirectory = '/home/mock/.local/share/porelo-planner/items';

  /// The directories the planner refuses, each with its words, as a missing one or a link is refused.
  final Map<String, String> refusedDirectories = {};

  /// Every directory asked for, each with its project and the versions seen, in order; null for the default.
  final List<(String, String?, Map<String, String>)> directoryCalls = [];

  /// Keeps the directory of a local project's board, as the planner does, and shows the board with it; a project
  /// whose board names no local tracker is not offered the call.
  @override
  Future<Tracker> setItemsDirectory(String project, String? directory, Map<String, String> seen) async {
    final current = board(project);
    directoryCalls.add((project, directory, Map.unmodifiable(seen)));
    if ((current['tracker'] as Map<String, dynamic>?)?['kind'] != TrackerKind.local) {
      throw PlanningRefusal('NotOffered', {'project': project}, 'This planner keeps no directory for $project.', true);
    }
    if (directory != null) {
      if (planningDirectoryFault(directory) case final fault?) {
        throw PlanningRefusal('ItemsDirectoryRefused', {'project': project}, fault);
      }
    }
    if (refusedDirectories[directory] case final words?) {
      throw PlanningRefusal('ItemsDirectoryRefused', {'project': project, 'directory': directory!}, words);
    }
    final items = directory ?? defaultItemsDirectory;
    push(project, {
      ...current,
      'tracker': {'kind': 'local', 'items': items, 'default': defaultItemsDirectory},
    });
    return Tracker(kind: TrackerKind.local, items: items, default_: defaultItemsDirectory);
  }

  /// The projects asked to fetch their repositories, in order.
  final List<String> refreshes = [];

  @override
  Future<String?> refreshProject(String project) async {
    final current = board(project);
    refreshes.add(project);
    return current['revision'] as String? ?? '';
  }

  /// The items asked to be read anew, each with its project, in order.
  final List<(String, String)> itemRefreshes = [];

  /// Reads nothing anew, since the mock holds the board itself; answers the board's revision.
  @override
  Future<String> refreshItem(String project, String item) async {
    final current = board(project);
    itemRefreshes.add((project, item));
    return current['revision'] as String? ?? '';
  }

  /// The lines a project's file lacks for an assistant, by project; none for one not named.
  final Map<String, List<String>> projectFileLacks = {};

  /// The first words each assistant was started with, each with its project, in order.
  final List<(String, String)> assistants = [];

  @override
  Future<AssistantStart> getAssistantStart(String project) async {
    board(project);
    return AssistantStart(projectFileLines: projectFileLacks[project] ?? const []);
  }

  @override
  Future<AssistantStarted> startAssistant(
    String project,
    String words, {
    String? agent,
    String? model,
    AssistantStory? story,
    String? requestKey,
  }) => _saved(project, 'startAssistant', requestKey, [words, agent, model, story?.id, story?.seen], () async {
    board(project);
    if (projectFileLacks[project] case final lines? when lines.isNotEmpty) {
      throw PlanningRefusal('ProjectFileLacks', {
        'project': project,
        'projectFileLines': lines,
      }, 'The project file does not let an assistant write to its board yet.');
    }
    final through = story == null ? null : _preAnalysisOf(project, story);
    assistants.add((project, words));
    final offer = work.nextOffer();
    final start = work.startOf(offer);
    if (story != null) _intoPreAnalysis(project, story.id, through!, start);
    return AssistantStarted(
      task: _assistant(offer, words, agent ?? 'codex', model ?? 'mock-model'),
      start: StartedTask.fromJson(start),
    );
  });

  /// The state [story] is analyzed in, or the refusal of a story that changed or a workflow without one.
  String _preAnalysisOf(String project, AssistantStory story) {
    final current = board(project);
    mockCheckSeen(current, story.seen, [story.id]);
    final states = (current['states'] as List).cast<Map<String, dynamic>>();
    return states.where((each) => each['preAnalysis'] == true).firstOrNull?['name'] as String? ??
        (throw mockRefusal('MoveNotAllowed', {'item': story.id, 'reason': 'The workflow has no pre-analysis.'}));
  }

  /// Shows [story] in the state [to] of the pre-analysis, with the task [start] names.
  void _intoPreAnalysis(String project, String story, String to, Map<String, dynamic> start) {
    final current = board(project);
    push(project, {
      ...current,
      'revision': '${current['revision']}:pre-analysis',
      'stories': [
        for (final record in (current['stories'] as List).cast<Map<String, dynamic>>())
          if (record['id'] == story) {...record, 'state': to, 'preAnalysis': start} else record,
      ],
    });
  }

  static PlanningStartTask _assistant(String offer, String words, String agent, String model) =>
      PlanningStartTask.fromJson({
        'offer': offer,
        'kind': 'assistant',
        'opensTerminal': true,
        'issues': <String>[],
        'agent': agent,
        'model': model,
        'mode': 'AGENT',
        // It reads every repository of the project, with no workspace of its own.
        'allRepositories': true,
        'rights': <String>[],
        'readLanded': <String>[],
        'projectServices': true,
        'screenGiven': true,
        'prompt': 'Work with the person on the board.\n\n$words',
      });

  /// Previews asked of it, each with its project and moves.
  final List<Map<String, dynamic>> previewCalls = [];

  @override
  Future<MovePreview> previewMoves(String project, List<Move> moves) async {
    final listed = moves.map((move) => move.toJson()).toList();
    previewCalls.add({'project': project, 'moves': listed});
    // Previewed on the board the project's pending saves leave, as the planner judges the save's digest.
    return MovePreview.fromJson(previewPlanningMove(_left(project, board(project)), {'moves': listed}));
  }

  /// Takes [moves] into the project's queue as the planner does: refused at once for a preview that changed, the
  /// rules, [refusedStory] or [moveFailure], judged on the board the project's pending saves leave, so a person's
  /// second move is never refused by the first; an item changed elsewhere since it was seen is held when the save is
  /// written. Announces the board with the save pending and, unless [queueMoves], writes it at once.
  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<Move> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) => _saved(
    project,
    'saveMoves',
    requestKey,
    [
      [for (final move in moves) move.toJson()],
      seen,
      digest,
      confirm,
    ],
    () async {
      final listed = moves.map((move) => move.toJson()).toList();
      moveCalls.add({'project': project, 'moves': List.of(listed), 'seen': seen, 'digest': digest, 'confirm': confirm});
      final current = board(project);
      final chained = <String>{
        for (final save in _queued.values)
          if (save.project == project)
            for (final change in save.changes) change['target'] as String,
        for (final save in _queued.values)
          if (save.project == project) ...save.written,
      };
      final (left, preview) = _previewedAs(project, listed, digest);
      final targets = [
        for (final target in (preview['targets'] as List).cast<Map<String, dynamic>>()) target['id'] as String,
      ];
      String? stale;
      try {
        mockCheckSeen(current, seen, targets.where((id) => !chained.contains(id)));
      } on PlanningRefusal catch (refusal) {
        stale = _heldReason(refusal);
      }
      if (moveGate case final gate?) await gate.future;
      if (moveHeld case final held?) await held.future;
      _refuseMoves(listed);
      // A move to the state its item already holds, on the board the earlier saves leave, changes nothing: it is
      // answered UNCHANGED, and a batch of such moves alone queues no save, as the planner answers.
      final standing = board(project);
      final unchanged = {
        for (final move in listed)
          if (_stateOf(_left(project, standing), (move['story'] ?? move['issue']) as String) == move['to'])
            (move['story'] ?? move['issue']) as String,
      };
      if (unchanged.length == listed.length) {
        return SaveQueued.fromJson({
          'items': [
            for (final id in unchanged) {'id': id, 'state': 'UNCHANGED'},
          ],
        });
      }
      listed.removeWhere((move) => unchanged.contains(move['story'] ?? move['issue']));
      // The rules judge the batch at once, on the board the earlier saves leave.
      final after = applyPlanningMove(left, {'moves': listed, 'confirm': confirm});
      final written = (after['moved'] as List).cast<String>();
      final id = 'save-${++_saveCount}';
      _queued[id] = _MockSave(project, listed, confirm, Map.of(seen), chained, stale, [
        for (final move in listed)
          {'target': (move['story'] ?? move['issue']) as String, 'field': 'state', 'saved': move['to']},
      ], written);
      _announce(project);
      if (!queueMoves) endSaveWritten(id);
      return SaveQueued.fromJson({
        'save': id,
        'items': [
          for (final item in {for (final move in listed) (move['story'] ?? move['issue']) as String, ...written})
            {'id': item, 'state': 'QUEUED'},
          for (final item in unchanged) {'id': item, 'state': 'UNCHANGED'},
        ],
      });
    },
  );

  /// The board the pending saves of [project] leave, with the preview of [listed] on it, refused as `PreviewChanged`
  /// where neither it nor the board shown answers [digest] for them.
  (Map<String, dynamic>, Map<String, dynamic>) _previewedAs(
    String project,
    List<Map<String, dynamic>> listed,
    String digest,
  ) {
    final current = board(project);
    final left = _left(project, current);
    final previewed = _previewOrNull(current, listed);
    final previewedLeft = _previewOrNull(left, listed);
    if (previewed?['digest'] != digest && previewedLeft?['digest'] != digest) {
      throw mockRefusal('PreviewChanged', const {});
    }
    return (left, (previewedLeft ?? previewed)!);
  }

  /// Refuses [listed] as [refusedStory] or [moveFailure] says.
  void _refuseMoves(List<Map<String, dynamic>> listed) {
    if (refusedStory != null && listed.any((move) => move['story'] == refusedStory)) {
      throw mockRefusal('org.fuin.porelo.Tasks1.WorkNotAllowed', {'story': refusedStory, 'detail': refusalDetail});
    }
    if (moveFailure case final failure?) throw failure;
  }

  /// The state the story or issue [id] holds on [board], or null where the board holds no such item.
  static String? _stateOf(Map<String, dynamic> board, String id) {
    for (final story in ((board['stories'] as List?) ?? const []).cast<Map<String, dynamic>>()) {
      if (story['id'] == id) return story['state'] as String?;
      for (final issue in ((story['issues'] as List?) ?? const []).cast<Map<String, dynamic>>()) {
        if (issue['id'] == id) return issue['state'] as String?;
      }
    }
    for (final issue in ((board['issues'] as List?) ?? const []).cast<Map<String, dynamic>>()) {
      if (issue['id'] == id) return issue['state'] as String?;
    }
    return null;
  }

  /// Whether a save stays queued in the board's pending saves until the test ends it with [startSave],
  /// [endSaveWritten] or [endSaveHeld]; false writes each save at once, the board announced as queued, then as written.
  bool queueMoves = false;

  /// The saves queued and not yet ended, by id, oldest first, over all projects.
  final Map<String, _MockSave> _queued = {};

  /// The saves held for the person, by id, which a resend queues again under the same id.
  final Map<String, _MockSave> _held = {};

  int _saveCount = 0;

  /// The ids of the saves not yet ended, oldest first, over all projects.
  List<String> get queuedSaves => List.unmodifiable(_queued.keys);

  /// Moves [save] from QUEUED to SAVING and announces the board.
  void startSave(String save) {
    final queued = _queued[save] ?? (throw StateError('The mock holds no queued save $save.'));
    queued.state = 'SAVING';
    _announce(queued.project);
  }

  /// Writes [save]'s moves and takes it off the pending saves, announcing the board; a save whose items changed
  /// elsewhere since they were seen, or that the rules refuse now, is held instead with the planner's reason.
  void endSaveWritten(String save) {
    final queued = _queued[save] ?? (throw StateError('The mock holds no queued save $save.'));
    final current = board(queued.project);
    final previewed = _previewOrNull(current, queued.moves);
    final targets = previewed == null
        ? const <String>[]
        : [for (final target in (previewed['targets'] as List).cast<Map<String, dynamic>>()) target['id'] as String];
    var reason = queued.stale;
    if (reason == null) {
      try {
        // An item an earlier save of the person wrote is judged on the version that save left.
        mockCheckSeen(current, queued.seen, targets.where((id) => !queued.chained.contains(id)));
      } on PlanningRefusal catch (refusal) {
        reason = _heldReason(refusal);
      }
    }
    Map<String, dynamic>? moved;
    if (reason == null) {
      try {
        moved = _write(current, queued.moves, confirm: queued.confirm);
      } on PlanningRefusal catch (refusal) {
        reason = _heldReason(refusal);
      }
    }
    if (reason != null) return endSaveHeld(save, reason);
    _queued.remove(save);
    boards[queued.project] = moved!..remove('moved');
    _announce(queued.project);
  }

  /// How each held save ended and why, by its id, as [readSave] tells it.
  final _heldEndings = <String, ({String? ending, String reason})>{};

  /// Takes [save] off the pending saves and holds it for the person with [reason], resendable, announcing the board;
  /// [ending] and [matches] are told as the planner tells them, and left out where not given, as by an older one.
  void endSaveHeld(String save, String reason, {String? ending, List<String> matches = const []}) {
    final queued = _queued.remove(save) ?? (throw StateError('The mock holds no queued save $save.'));
    _held[save] = queued;
    _heldEndings[save] = (ending: ending, reason: reason);
    final current = board(queued.project);
    boards[queued.project] = {
      ...current,
      'heldSaves': [
        ...(current['heldSaves'] as List? ?? const []).cast<Map<String, dynamic>>(),
        {
          'id': save,
          'saves': [save],
          'reason': reason,
          'ending': ?ending,
          if (matches.isNotEmpty) 'matches': matches,
          'changes': queued.changes,
          // A save is held only once a send was tried: the try that ended it.
          'tries': [
            {'at': DateTime.now().toUtc().toIso8601String(), 'result': 'HELD', 'reason': reason},
          ],
          'settledByMaker': false,
          'earlier': false,
          'resendable': true,
          'commands': [
            for (final (at, change) in queued.changes.indexed)
              {
                'id': '$save/$at',
                'kind': 'WRITE',
                'target': change['target'],
                'state': 'HELD',
                'reason': ending == 'UNKNOWN' ? 'Unreachable' : 'Changed',
                'ending': ?ending,
                'subject': change['target'],
              },
          ],
        },
      ],
    };
    _announce(queued.project);
  }

  /// Shows [project]'s board with its pending saves, as the planner announces a save queued, started or ended.
  /// Whether the board a save's queueing or end leaves is kept without telling the watches, as a watch that missed it
  /// sees it: only a whole read shows it then.
  bool quiet = false;

  void _announce(String project) {
    if (quiet) {
      boards[project] = {...board(project), 'pendingSaves': _pendingOf(project)};
      return;
    }
    push(project, {...board(project), 'pendingSaves': _pendingOf(project)});
  }

  List<Map<String, dynamic>> _pendingOf(String project) => [
    for (final entry in _queued.entries)
      if (entry.value.project == project) {'id': entry.key, 'state': entry.value.state, 'changes': entry.value.changes},
  ];

  /// [current] with every pending save of [project] written on it in order, as the person's own earlier saves leave
  /// it; a save the rules refuse there leaves it as it was.
  Map<String, dynamic> _left(String project, Map<String, dynamic> current) {
    var left = current;
    for (final save in _queued.values) {
      if (save.project != project) continue;
      try {
        left = _write(left, save.moves, confirm: true)..remove('moved');
      } on PlanningRefusal {
        continue;
      }
    }
    return left;
  }

  /// [board] with [moves] written as the planner writes them, whose items' versions are the tracker's: the items the
  /// save moves, the issues it carries along and the stories holding any of them are written, and every other item
  /// stays as it stood, with its version, whatever fields the stand-in would work out anew for it.
  static Map<String, dynamic> _write(
    Map<String, dynamic> board,
    List<Map<String, dynamic>> moves, {
    required bool confirm,
  }) {
    final after = applyPlanningMove(board, {'moves': moves, 'confirm': confirm});
    final moved = {
      for (final move in moves) (move['story'] ?? move['issue']) as String,
      ...(after['moved'] as List).cast<String>(),
    };
    final before = jsonDecode(jsonEncode(board)) as Map<String, dynamic>;
    final storiesBefore = {
      for (final story in (before['stories'] as List? ?? const []).cast<Map<String, dynamic>>()) story['id']: story,
    };
    Map<String, dynamic> issueOf(Map<String, dynamic> written, Map<String, dynamic>? standing) =>
        moved.contains(written['id']) || standing == null ? written : standing;
    Map<String, dynamic>? standingIssue(Object? id) {
      for (final story in storiesBefore.values) {
        for (final issue in (story['issues'] as List? ?? const []).cast<Map<String, dynamic>>()) {
          if (issue['id'] == id) return issue;
        }
      }
      return (before['issues'] as List? ?? const [])
          .cast<Map<String, dynamic>>()
          .where((each) => each['id'] == id)
          .firstOrNull;
    }

    List<Object?> issuesOf(Object? listed) => [
      for (final issue in (listed as List? ?? const []))
        issue is Map<String, dynamic> ? issueOf(issue, standingIssue(issue['id'])) : issue,
    ];
    return {
      ...after,
      'stories': [
        for (final story in (after['stories'] as List).cast<Map<String, dynamic>>())
          if (moved.contains(story['id']) ||
              (story['issues'] as List? ?? const []).any((issue) => issue is Map && moved.contains(issue['id'])) ||
              storiesBefore[story['id']] == null)
            {...story, 'issues': issuesOf(story['issues'])}
          else
            {...storiesBefore[story['id']]!, 'issues': issuesOf(story['issues'])},
      ],
      if (after.containsKey('issues')) 'issues': issuesOf(after['issues']),
    };
  }

  static Map<String, dynamic>? _previewOrNull(Map<String, dynamic> board, List<Map<String, dynamic>> moves) {
    try {
      return previewPlanningMove(board, {'moves': moves});
    } on PlanningRefusal {
      return null;
    }
  }

  /// The planner's words for a save held for [refusal].
  static String _heldReason(PlanningRefusal refusal) => switch (refusal.parameters) {
    {'changed': final List<dynamic> changed} => '${changed.join(', ')} was changed elsewhere since it was read.',
    {'missing': final List<dynamic> missing} => '${missing.join(', ')} was not read before the save.',
    _ => refusal.description.isEmpty ? refusal.name : refusal.description,
  };

  /// New issues asked of it, each with its project, repository, title, what must be true, size, worker and versions
  /// seen.
  final List<Map<String, dynamic>> issueCalls = [];

  /// Adds an idea outside any story, numbered after its repository's issues, and shows the saved board.
  @override
  Future<IssueAdded> createIssue(
    String project,
    String repository,
    String title,
    String mustBeTrue,
    String? size,
    Map<String, String> seen, {
    String worker = IssueWorker.agent,
    String? proposedBy,
    bool confirm = false,
    String? requestKey,
  }) => _saved(
    project,
    'createIssue',
    requestKey,
    [repository, title, mustBeTrue, size, seen, worker, proposedBy, confirm],
    () async {
      issueCalls.add({
        'project': project,
        'repository': repository,
        'title': title,
        'mustBeTrue': mustBeTrue,
        'size': size,
        'worker': worker,
        'seen': seen,
        'proposedBy': proposedBy,
      });
      final current = board(project);
      // A new issue in no story changes no item that stands.
      mockCheckSeen(current, seen, const []);
      if (moveFailure case final failure?) throw failure;
      final numbers = <String, int>{};
      final counts = <String, int>{};
      final issues = [
        for (final story in (current['stories'] as List).cast<Map<String, dynamic>>())
          ...(story['issues'] as List? ?? const []).cast<Map<String, dynamic>>(),
        ...(current['issues'] as List? ?? const []).cast<Map<String, dynamic>>(),
      ];
      for (final issue in issues) {
        if (issue['repository'] != repository) continue;
        final match = RegExp(r'^([A-Z]{1,4})([0-9]{1,5})').firstMatch(issue['id'] as String);
        if (match == null) continue;
        final number = int.parse(match.group(2)!);
        if (number > (numbers[match.group(1)!] ?? 0)) numbers[match.group(1)!] = number;
        counts.update(match.group(1)!, (count) => count + 1, ifAbsent: () => 1);
      }
      if (numbers.isEmpty) throw mockRefusal('IssueNotAllowed', {'field': '', 'reason': 'no prefix for $repository'});
      // An issue moved in from another repository keeps its prefix, so the repository's own is the one most carry.
      final prefix = counts.entries.reduce((most, each) => each.value > most.value ? each : most).key;
      final id = '$prefix${(numbers[prefix]! + 1).toString().padLeft(2, '0')}';
      final next = '${current['revision']}:added';
      push(project, {
        ...current,
        'revision': next,
        'issues': [
          ...(current['issues'] as List? ?? const []).cast<Map<String, dynamic>>(),
          {
            'id': id,
            'repository': repository,
            'title': title,
            'state': 'New',
            'size': size,
            'blockedBy': <String>[],
            'waitsOn': <Map<String, dynamic>>[],
            'parent': null,
            'link': 'https://example.org/issues/$id',
            'worker': worker,
            'whatMustBeTrue': mustBeTrue,
            'subIssues': <String>[],
            'text': '**What must be true.** $mustBeTrue\n',
            'atWork': false,
            'needsYou': false,
            'readingStopped': false,
            'noRunHere': false,
            'attention': 'NONE',
          },
        ],
      });
      return IssueAdded(id: id, revision: next, versions: const {});
    },
  );

  /// Priorities asked of it, each with its project, story, priority and versions seen.
  final List<Map<String, dynamic>> priorityCalls = [];

  /// Sets the story's priority as the planner does and shows the board at a new revision; the same priority answers
  /// the revision it was asked at.
  @override
  Future<String> setPriority(
    String project,
    String story,
    String priority,
    Map<String, String> seen, {
    String? requestKey,
  }) => _saved(project, 'setPriority', requestKey, [story, priority, seen], () async {
    priorityCalls.add({'project': project, 'story': story, 'priority': priority, 'seen': seen});
    if (moveGate case final gate?) await gate.future;
    final current = board(project);
    mockCheckSeen(current, seen, [story]);
    if (!planningPriorities.contains(priority)) throw mockRefusal('PriorityNotAllowed', {'story': story});
    if (moveFailure case final failure?) throw failure;
    final stories = (current['stories'] as List).cast<Map<String, dynamic>>();
    final found = stories.where((record) => record['id'] == story).firstOrNull;
    if (found == null) throw mockRefusal('NoSuchStory', {'story': story});
    if (found['priority'] == priority) return current['revision'] as String;
    // As the planner: never below the highest priority of the story's open issues, which the board names.
    final least = found['leastPriority'];
    if (least is String && planningPriorities.indexOf(priority) > planningPriorities.indexOf(least)) {
      throw mockRefusal('MoveNotAllowed', {
        'item': story,
        'reason': '$story cannot have a lower priority than its open issues.',
      });
    }
    final next = '${current['revision']}:priority';
    push(project, {
      ...current,
      'revision': next,
      'stories': [
        for (final record in stories)
          if (identical(record, found)) {...record, 'priority': priority} else record,
      ],
    });
    return next;
  });

  /// Issue priorities asked of it, each with its project, issue, priority and versions seen.
  final List<Map<String, dynamic>> issuePriorityCalls = [];

  /// Sets an issue's priority as the planner does, raising its story when the issue's is higher, and shows the board
  /// at a new revision; the same priority answers the revision it was asked at.
  @override
  Future<String> setIssuePriority(
    String project,
    String issue,
    String priority,
    Map<String, String> seen, {
    String? requestKey,
  }) => _saved(project, 'setIssuePriority', requestKey, [issue, priority, seen], () async {
    issuePriorityCalls.add({'project': project, 'issue': issue, 'priority': priority, 'seen': seen});
    if (moveGate case final gate?) await gate.future;
    final current = board(project);
    mockCheckSeen(current, seen, [issue]);
    if (!planningPriorities.contains(priority)) throw mockRefusal('PriorityNotAllowed', {'issue': issue});
    if (moveFailure case final failure?) throw failure;
    final stories = (current['stories'] as List).cast<Map<String, dynamic>>();
    final loose = (current['issues'] as List? ?? const []).cast<Map<String, dynamic>>();
    final story = stories
        .where((record) => (record['issues'] as List? ?? const []).any((each) => (each as Map)['id'] == issue))
        .firstOrNull;
    final issues = story == null ? loose : (story['issues'] as List).cast<Map<String, dynamic>>();
    final found = issues.where((record) => record['id'] == issue).firstOrNull;
    if (found == null) throw mockRefusal('NoSuchIssue', {'issue': issue});
    if (found['priority'] == priority) return current['revision'] as String;
    // As the planner: a priority above its story's raises the story in the same save.
    final raised =
        story != null &&
        (story['priority'] is! String ||
            planningPriorities.indexOf(priority) < planningPriorities.indexOf(story['priority'] as String));
    List<Map<String, dynamic>> withPriority(List<Map<String, dynamic>> list) => [
      for (final each in list)
        if (identical(each, found)) {...each, 'priority': priority} else each,
    ];
    final next = '${current['revision']}:issue-priority';
    push(project, {
      ...current,
      'revision': next,
      'stories': [
        for (final record in stories)
          if (identical(record, story))
            {...record, if (raised) 'priority': priority, 'issues': withPriority(issues)}
          else
            record,
      ],
      if (story == null) 'issues': withPriority(loose),
    });
    return next;
  });

  /// Correction previews asked of it, each with its project and correction.
  final List<Map<String, dynamic>> correctionPreviews = [];

  /// Correction saves asked of it, each with its project, correction, versions seen and digest.
  final List<Map<String, dynamic>> correctionCalls = [];

  @override
  Future<CorrectionPreview> previewCorrection(String project, CorrectionRequest correction) async {
    correctionPreviews.add({'project': project, 'correction': correction.toJson()});
    return CorrectionPreview.fromJson(previewPlanningCorrection(board(project), correction.toJson()));
  }

  /// Saves the correction as the planner does and shows the board at a new revision.
  @override
  Future<CorrectionSaved> saveCorrection(
    String project,
    CorrectionRequest correction,
    Map<String, String> seen, {
    required String digest,
    String? requestKey,
  }) => _saved(project, 'saveCorrection', requestKey, [correction.toJson(), seen, digest], () async {
    correctionCalls.add({'project': project, 'correction': correction.toJson(), 'seen': seen, 'digest': digest});
    if (moveGate case final gate?) await gate.future;
    final next = applyPlanningCorrection(board(project), correction.toJson(), seen, digest);
    if (moveFailure case final failure?) throw failure;
    push(project, next);
    return CorrectionSaved(revision: next['revision'] as String, versions: const {});
  });

  /// Labels changes asked of it, each with its project, item, whether it is a story, the labels and versions seen.
  final List<Map<String, dynamic>> labelsCalls = [];

  /// A refusal of the next labels changes, set by a test.
  Object? labelsFailure;

  @override
  Future<String> setLabels(
    String project,
    String item,
    List<String> labels,
    Map<String, String> seen, {
    required bool story,
    String? requestKey,
  }) => _saved(project, 'setLabels', requestKey, [item, labels, seen, story], () async {
    labelsCalls.add({'project': project, 'item': item, 'story': story, 'labels': labels, 'seen': seen});
    if (labelsFailure ?? moveFailure case final failure?) throw failure;
    final current = board(project);
    final next = applyPlanningLabels(current, item, labels, seen, story: story);
    if (next['revision'] != current['revision']) push(project, next);
    return next['revision'] as String;
  });

  /// Worker changes asked of it, each with its project, issue, worker and versions seen.
  final List<Map<String, dynamic>> workerCalls = [];

  @override
  Future<WorkerSaved> setWorker(
    String project,
    String issue,
    String worker,
    Map<String, String> seen, {
    String? requestKey,
  }) => _saved(project, 'setWorker', requestKey, [issue, worker, seen], () async {
    workerCalls.add({'project': project, 'issue': issue, 'worker': worker, 'seen': seen});
    if (moveFailure case final failure?) throw failure;
    final current = board(project);
    final next = applyPlanningWorker(current, issue, worker, seen);
    if (next['revision'] != current['revision']) push(project, next);
    return WorkerSaved(revision: next['revision'] as String, versions: const {});
  });

  @override
  Future<StoryReply> getStory(String project, String story) async {
    if (detailFailure case final failure?) throw failure;
    if (partFailures['Story'] case final failure?) throw failure;
    if (readStory case final read?) return read(project, story);
    final record = mockPlanningStory(board(project), story);
    if (record == null) throw mockRefusal('NoSuchStory', {'story': story});
    // The format the planner names for the stores it stands in for.
    return StoryReply.fromJson(
      wholeStoryReply({
        'story': {...record, 'descriptionFormat': 'MARKDOWN'},
        'revision': board(project)['revision'],
      }),
    );
  }

  @override
  Future<IssueList> listStoryIssues(String project, String story) async {
    if (detailFailure case final failure?) throw failure;
    if (partFailures['Issue list'] case final failure?) throw failure;
    if (readIssues case final read?) return read(project, story);
    final record = mockPlanningStory(board(project), story);
    if (record == null) throw mockRefusal('NoSuchStory', {'story': story});
    return IssueList.fromJson(
      wholeIssueList({
        'issues': [
          for (final issue in (record['issues'] as List? ?? const []).cast<Map<String, dynamic>>())
            {...issue, 'version': mockItemVersion(issue)},
        ],
        'revision': board(project)['revision'],
      }),
    );
  }

  @override
  Future<String> setStoryIssues(
    String project,
    String story,
    List<String> issues,
    Map<String, String> seen, {
    String? requestKey,
  }) => _saved(project, 'setStoryIssues', requestKey, [story, issues, seen], () async {
    if (moveFailure case final failure?) throw failure;
    final current = board(project);
    final next = applyPlanningStoryIssues(current, story, issues, seen);
    if (next['revision'] != current['revision']) push(project, next);
    return next['revision'] as String;
  });

  /// The adds of an issue made outside the project the screen asked for, each with its project and versions seen.
  final listCalls = <Map<String, Object>>[];

  /// Queues a held save of this mock again under its id, its seen versions taken anew as the person resent it, and
  /// writes it at once unless [queueMoves]; answers the board's revision. Any other id is refused as NoSuchSave.
  @override
  Future<String> resendSave(String project, String save) async {
    final current = board(project);
    final held = _held[save];
    if (held == null || held.project != project) throw mockRefusal('NoSuchSave', {'save': save});
    _held.remove(save);
    boards[project] = _withoutHeld(current, save);
    final previewed = _previewOrNull(boards[project]!, held.moves);
    _queued[save] = _MockSave(
      project,
      held.moves,
      held.confirm,
      {
        for (final target in (previewed?['targets'] as List? ?? const []).cast<Map<String, dynamic>>())
          target['id'] as String: target['version'] as String,
      },
      const {},
      null,
      held.changes,
      held.written,
    );
    _announce(project);
    if (!queueMoves) endSaveWritten(save);
    return board(project)['revision'] as String;
  }

  /// The held saves this mock keeps for [project], in the order they were held, as the planner's own read answers.
  @override
  Future<List<HeldSave>> listHeldSaves(String project) async => [
    for (final held in (board(project)['heldSaves'] as List? ?? const []).cast<Map<String, dynamic>>())
      HeldSave.fromJson(held),
  ];

  /// The save states this mock answers by id, for the saves it settled itself.
  final Map<String, Map<String, dynamic>> _saveStates = {};

  /// The save ids read one by one, in order.
  final List<String> saveReads = [];

  /// Takes the held save [save] of [project] off the held list as the planner does when it settles or resends it on
  /// its own, answering it as SAVED with [note] where one is given, and announces the board.
  void settleHeld(String project, String save, {String? note}) {
    final held = _held.remove(save) ?? (throw StateError('The mock holds no held save $save.'));
    boards[project] = _withoutHeld(board(project), save);
    _saveStates[save] = {
      'id': save,
      'state': 'SAVED',
      'revision': board(project)['revision'],
      'items': [for (final move in held.moves) move['issue'] ?? move['story']],
      'note': ?note,
    };
    _announce(project);
  }

  /// Every save asked of it in order, each with the method's name and the key it was sent with.
  final List<(String, String?)> savesAsked = [];

  /// Whether the next save's answer is lost once the save was made, as over a connection that broke; taken back by that
  /// save.
  bool losesNextAnswer = false;

  /// Whether the next save is lost before it is made, so nothing of it ever came; taken back by that save.
  bool losesNextCall = false;

  /// Whether no save can be told by its key, as by a planner that lost what it kept: [readSave] refuses as SaveNotTold.
  bool tellsNoSave = false;

  /// A failure of every read of one save's state, set by a test, as of a planner that cannot answer it now.
  Object? saveReadFailure;

  /// The keyed saves, each with what it was sent with and its answer.
  final Map<(String, String), (String, Future<Object?>)> _keyed = {};

  /// Makes a save once for its key, as the planner does: the same key answers as the first call did, also while that
  /// one still runs, other content is refused, and a refused save frees its key, since nothing of it was written.
  Future<T> _saved<T>(String project, String method, String? key, List<Object?> content, Future<T> Function() save) {
    savesAsked.add((method, key));
    Never broken() => throw const PlanningRefusal('TimedOut', {}, 'the planner did not answer within 120 s');
    if (losesNextCall) {
      losesNextCall = false;
      return Future.sync(broken);
    }
    final lost = losesNextAnswer;
    losesNextAnswer = false;
    final Future<T> answer;
    if (key == null) {
      answer = save();
    } else {
      final name = (project, key);
      final sent = jsonEncode([method, ...content]);
      if (_keyed[name] case (final before, final first)) {
        if (before != sent) return Future.error(mockRefusal('RequestKeyReused', {'requestKey': key}));
        answer = first.then((value) => value as T);
      } else {
        final made = save();
        _keyed[name] = (sent, made);
        answer = made.onError<Object>((error, stack) {
          _keyed.remove(name);
          return Future.error(error, stack);
        });
      }
    }
    if (!lost) return answer;
    return answer.then((_) => broken(), onError: (_) => broken());
  }

  /// Answers a save this mock settled itself, a queued one as it stands and a held one as HELD, by its id or by the key
  /// it was sent with; any other is refused as NeverTaken.
  @override
  Future<SaveState> readSave(String project, String save) async {
    saveReads.add(save);
    if (failure case final failure?) throw failure;
    if (saveReadFailure case final failure?) throw failure;
    if (tellsNoSave) throw mockRefusal('SaveNotTold', {'save': save});
    if (_saveStates[save] case final state?) return SaveState.fromJson(state);
    if (_queued[save] case final queued? when queued.project == project) {
      return SaveState.fromJson({'id': save, 'state': queued.state, 'items': <String>[]});
    }
    if (_held[save] case final held? when held.project == project) {
      final told = _heldEndings[save];
      return SaveState.fromJson({
        'id': save,
        'state': 'HELD',
        'ending': ?told?.ending,
        'reason': ?told?.reason,
        'items': <String>[],
      });
    }
    if (_keyed[(project, save)] case (_, final first)) {
      var ended = false;
      Object? answer;
      unawaited(first.then((value) => (ended, answer) = (true, value), onError: (_) => null));
      await Future<void>.delayed(Duration.zero);
      if (!ended) return SaveState.fromJson({'id': save, 'state': 'SAVING', 'items': <String>[]});
      if (answer case SaveQueued(save: final id?) when _queued.containsKey(id) || _held.containsKey(id)) {
        return readSave(project, id);
      }
      return SaveState.fromJson({
        'id': save,
        'state': 'SAVED',
        'revision': board(project)['revision'],
        'items': [if (answer case IssueAdded(:final id)) id],
      });
    }
    throw mockRefusal('NeverTaken', {'save': save});
  }

  /// Takes a held save of this mock off its list; any other id is refused as NoSuchSave.
  @override
  Future<void> dropSave(String project, String save) async {
    final current = board(project);
    final held = _held[save];
    if (held == null || held.project != project) throw mockRefusal('NoSuchSave', {'save': save});
    _held.remove(save);
    boards[project] = _withoutHeld(current, save);
    _announce(project);
  }

  static Map<String, dynamic> _withoutHeld(Map<String, dynamic> board, String save) => {
    ...board,
    'heldSaves': [
      for (final held in (board['heldSaves'] as List? ?? const []).cast<Map<String, dynamic>>())
        if (held['id'] != save) held,
    ],
  };

  @override
  Future<String> addUnlistedIssue(String project, String issue, Map<String, String> seen, {String? requestKey}) =>
      _saved(project, 'addUnlistedIssue', requestKey, [issue, seen], () async {
        listCalls.add({'project': project, 'issue': issue, 'seen': seen});
        if (moveGate case final gate?) await gate.future;
        if (moveFailure case final failure?) throw failure;
        final current = board(project);
        final next = applyPlanningAddUnlisted(current, issue, seen);
        push(project, next);
        return next['revision'] as String;
      });

  @override
  Future<IssueReply> getIssue(String project, String issue) async {
    if (detailFailure case final failure?) throw failure;
    if (partFailures['Issue'] case final failure?) throw failure;
    final record = mockPlanningIssue(board(project), issue);
    if (record == null) throw mockRefusal('NoSuchIssue', {'issue': issue});
    return IssueReply.fromJson(
      wholeIssueReply({
        'issue': {...record, 'textFormat': 'MARKDOWN'},
        'revision': board(project)['revision'],
      }),
    );
  }

  /// Answers the calls on attachments where set; without them each is refused, as the planner's mock mode refuses it.
  Future<AttachmentSaved> Function(String item, Uint8List file, String name, String type, String version)? attaching;
  Future<AttachmentFile> Function(String item, String attachment)? fetchingAttachment;
  Future<AttachmentRemoved> Function(String item, String attachment, String version)? removingAttachment;

  @override
  Future<AttachmentSaved> attachFile(
    String project,
    String item,
    Uint8List file, {
    required String name,
    required String type,
    required String version,
  }) async =>
      await (attaching ?? (throw mockRefusal('NotOffered', {'project': project})))(item, file, name, type, version);

  @override
  Future<AttachmentFile> fetchAttachment(String project, String item, String attachment) async =>
      await (fetchingAttachment ?? (throw mockRefusal('NotOffered', {'project': project})))(item, attachment);

  @override
  Future<AttachmentRemoved> removeAttachment(
    String project,
    String item,
    String attachment, {
    required String version,
  }) async =>
      await (removingAttachment ?? (throw mockRefusal('NotOffered', {'project': project})))(item, attachment, version);

  @override
  Future<BoardSnapshot> planningWorkflow(String project) async {
    final current = board(project);
    return boardRead({
      'states': current['states'],
      'phases': current['phases'],
      'faults': current['faults'] ?? <dynamic>[],
      'reasons': current['reasons'] ?? false,
      'tracker': ?current['tracker'],
    });
  }

  /// The work rules of [board] as the planner answers them beside it (getWorkRules), without a fault.
  static Map<String, dynamic> workRules(Map<String, dynamic> board) => {
    'rules': board['work'] ?? <dynamic>[],
    'faults': <dynamic>[],
  };

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    final replies = StreamController<BoardSnapshot>();
    StreamSubscription<(String, Map<String, dynamic>)>? subscription;
    var cancelled = false;
    void open() {
      if (cancelled) return;
      try {
        final first = board(project);
        subscription = _changes.stream.listen(
          (change) {
            if (change.$1 == project) replies.add(boardRead(planningSummary(change.$2)));
          },
          onError: replies.addError,
          onDone: replies.close,
        );
        replies.add(boardRead(planningSummary(first)));
        _tell(project, first);
      } catch (error, stack) {
        replies.addError(error, stack);
      }
    }

    replies.onListen = () {
      watchers++;
      if (boardGate case final gate?) {
        unawaited(gate.future.then((_) => open()));
      } else {
        open();
      }
    };
    replies.onCancel = () {
      cancelled = true;
      watchers--;
      // A broadcast listener detaches at once; its cached future may belong to another test clock.
      unawaited(subscription?.cancel());
    };
    return replies.stream;
  }

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async =>
      StoryWorkProposal.fromJson(
        wholeProposal(work.call('ProposeStoryWork', {'project': project, 'story': story, 'to': to, 'issues': ?issues})),
      );

  @override
  Future<StoryWorkReply> getStoryWork(String project, String story) async =>
      StoryWorkReply.fromJson(wholeRunReply(work.call('GetStoryWork', {'project': project, 'story': story})));

  @override
  Future<List<RunAtWork>> movesOverWork(String project, List<Move> moves) async {
    final listed = moves.map((move) => move.toJson()).toList();
    // Refused as the preview refuses the batch, and read on the same board.
    final preview = previewPlanningMove(_left(project, board(project)), {'moves': listed});
    final answer = work.call('MovesOverWork', {
      'project': project,
      'moves': listed,
      'carried': [for (final issue in (preview['issues'] as List).cast<Map<String, dynamic>>()) issue['id']],
    });
    return [for (final run in (answer['runs'] as List).cast<Map<String, dynamic>>()) RunAtWork.fromJson(run)];
  }

  /// Judges [move] first, as the save of it would be judged, then refuses as `RunChanged` a run that is another than
  /// [run] or has other [tasks] or [offers] by now; only then it stops the run and has each task at work ended by
  /// [endTask].
  @override
  Future<StoryWorkReply> stopStoryWork(
    String project,
    String story, {
    String? run,
    List<String>? tasks,
    List<String>? offers,
    Moves? move,
  }) async {
    if (move != null) {
      final listed = move.moves.map((each) => each.toJson()).toList();
      final (left, _) = _previewedAs(project, listed, move.digest!);
      _refuseMoves(listed);
      applyPlanningMove(left, {'moves': listed, 'confirm': move.confirm});
    }
    final answer = work.call('StopStoryWork', {
      'project': project,
      'story': story,
      'run': ?run,
      'tasks': ?tasks,
      'offers': ?offers,
      if (move != null) 'moves': true,
    });
    for (final task in (answer['ends'] as List? ?? const []).cast<Map<String, dynamic>>()) {
      endTask(project, story, task['task'] as String, task['containerId'] as String? ?? '');
    }
    return StoryWorkReply.fromJson(wholeRunReply({'work': answer['work']}));
  }

  /// Takes the held save [save], which the story's `resavable` names, off the list as its run saved it again; any other
  /// is refused as SaveOfRun.
  @override
  Future<StoryWorkReply> resaveWork(String project, String story, String save) async {
    final current = board(project);
    final stories = (current['stories'] as List).cast<Map<String, dynamic>>();
    final named = stories.where((each) => each['id'] == story).firstOrNull;
    final saves = (named?['resavable'] as List? ?? const []).cast<String>();
    if (!saves.contains(save)) throw mockRefusal('SaveOfRun', {'save': save});
    _held.remove(save);
    final left = [
      for (final each in saves)
        if (each != save) each,
    ];
    boards[project] = {
      ..._withoutHeld(current, save),
      'stories': [
        for (final each in stories) each['id'] == story ? {...each, 'resavable': left} : each,
      ],
    };
    _announce(project);
    return StoryWorkReply.fromJson(wholeRunReply({'work': named?['work'], 'resavable': left}));
  }

  /// Ends [task] of a stopped run in its [container], as the planner ends it through Porelo; does nothing here. A
  /// stand-in with machines of its own overrides it.
  void endTask(String project, String story, String task, String container) {}

  /// Takes an event of a task as the planner's follow of it would, so a test drives a run through its tasks.
  Future<TaskEventReply> taskEvent(
    String project,
    String task,
    String event, {
    required String offer,
    required String container,
    required String machine,
    TaskEnded? ended,
    List<Landing> landed = const [],
    TaskRefusal? refusal,
  }) async {
    checkLanded(event, landed);
    checkRefused(event, container, refusal);
    return TaskEventReply.fromJson(
      wholeActionReply(
        work.call('TaskEvent', {
          'project': project,
          'task': task,
          'event': event,
          'offer': offer,
          if (event != TaskEventKind.refused) 'container': container,
          'machine': machine,
          if (ended != null) 'ended': ended.toJson(),
          if (event == TaskEventKind.landed) 'landed': [for (final landing in landed) landing.toJson()],
          if (refusal != null) 'refusal': refusal.toJson(),
        }),
      ),
    );
  }

  @override
  Future<IssueWorkReply> getPlanningIssue(String project, String issue) async =>
      IssueWorkReply.fromJson(wholeIssueWorkReply(work.call('GetIssueWork', {'project': project, 'issue': issue})));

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
  }) async => ReadingReply.fromJson(
    wholeActionReply(
      work.call('ResolveIssueReading', {
        'project': project,
        'story': story,
        'issue': issue,
        'round': round,
        'choice': choice,
        'seen': seen,
        'comment': comment ?? '',
        ...?rework?.wire,
      }),
    ),
  );
}

/// A save of the mock's queue: its project, moves and confirmation, the versions seen, the items earlier saves write,
/// why it is held when written where its items changed since they were seen, what it changes, and the items it moves.
class _MockSave {
  _MockSave(this.project, this.moves, this.confirm, this.seen, this.chained, this.stale, this.changes, this.written);

  final String project;
  final List<Map<String, dynamic>> moves;
  final bool confirm;
  final Map<String, String> seen;
  final Set<String> chained;
  final String? stale;
  final List<Map<String, dynamic>> changes;
  final List<String> written;

  /// QUEUED or SAVING.
  String state = 'QUEUED';
}

/// A planning client whose providers a test supplies, recording what the window tells them.
class MockPlanningClient extends ChangeNotifier implements PlanningClient {
  /// Answers [providers] as they are now; [changes] says when they changed, as [notifyListeners] also does.
  MockPlanningClient(
    this._providers, {
    this.changes,
    String? Function()? currentProvider,
    String? Function()? chosenProject,
  }) : _current = currentProvider,
       _chosen = chosenProject;

  /// One connected provider named [name], serving [projects] from [source].
  factory MockPlanningClient.of(
    MockPlanningSource source, {
    String name = 'mock',
    List<String> projects = const ['demo'],
  }) {
    final provider = PlanningProvider(
      name: name,
      connected: true,
      projects: projects,
      tracker: source,
      planner: source,
    );
    return MockPlanningClient(() => [provider], currentProvider: () => name);
  }

  final List<PlanningProvider> Function() _providers;
  final String? Function()? _current;
  final String? Function()? _chosen;

  /// What else announces a change of the providers, such as the machines they stand for.
  final Listenable? changes;

  @override
  void addListener(VoidCallback listener) {
    super.addListener(listener);
    changes?.addListener(listener);
  }

  @override
  void removeListener(VoidCallback listener) {
    super.removeListener(listener);
    changes?.removeListener(listener);
  }

  /// Tells the listeners that the providers, or the window's choice among them, changed.
  void changed() => notifyListeners();

  @override
  List<PlanningProvider> get providers => _providers();

  @override
  String? get currentProvider => _current?.call();

  @override
  String? get chosenProject => _chosen?.call();
}

/// Whether [name], its blanks at the ends taken off, is a plan's name as the planner takes it: 1 to 120 code points,
/// no control character, no line or paragraph separator and no unpaired surrogate.
bool planNameAllowed(String name) {
  if (name.isEmpty) return false;
  var points = 0;
  for (final point in name.runes) {
    points++;
    if (point < 0x20 || (point >= 0x7F && point <= 0x9F) || point == 0x2028 || point == 0x2029) return false;
    if (point >= 0xD800 && point <= 0xDFFF) return false;
  }
  return points <= 120;
}

/// The mock's plans of the machine, as the planner's mock mode answers `GET /plans` from its `mock/plans.json`: the
/// same five plans of its two projects, two running, two drafts and one ended, with the same ids and members, their
/// times counted as the mock mode counts them, its first plan started an hour and a half before [now].
List<Map<String, dynamic>> mockMachinePlans(DateTime now) {
  final start = now.subtract(const Duration(minutes: 90));
  String at(int minutes) => start.add(Duration(minutes: minutes)).toUtc().toIso8601String();
  return [
    {
      'id': 'mock-plan',
      'name': 'The mock round',
      'state': 'RUNNING',
      'project': 'any',
      'revision': 1,
      'stories': [
        {'story': 'ST295', 'title': "Hand the sluice's last checks to a person"},
        {'story': 'ST291', 'title': 'The host run by a program of its own, built like porelo'},
        {'story': 'ST72', 'title': 'A forge’s calls in a client that knows nothing of Porelo'},
        {'story': 'ST292', 'title': 'A whole move rehearsed by the agents on a rented server'},
        {'story': 'ST23', 'title': 'The room and the usage records outlive the host'},
        {'issue': 'B900', 'title': 'Planning work in no story'},
      ],
      'issues': 38,
      'built': 4,
      'bounds': {'end': at(960), 'tokens': 600000000},
      'started': at(0),
      'timeUsed': 0.09,
      'tokensUsed': 42000000,
      'needsYou': 1,
      'lanes': <Object>[],
    },
    {
      'id': 'mock-tasks',
      'name': 'Every agent in its task',
      'state': 'RUNNING',
      'project': 'any',
      'revision': 4,
      'stories': [
        {'story': 'ST5', 'title': 'porelo-pi, porelo-omp and porelo-claude-code each in its own task'},
        {'story': 'ST27', 'title': 'Every workflow runs on the local forge as on the central one'},
      ],
      'issues': 7,
      'built': 3,
      'bounds': {'end': at(1242), 'tokens': 400000000},
      'started': at(42),
      'timeUsed': 0.04,
      'tokensUsed': 12000000,
      'needsYou': 0,
      'lanes': <Object>[],
    },
    {
      'id': 'mock-draft',
      'name': 'The website in its task',
      'state': 'DRAFT',
      'project': 'any',
      'revision': 3,
      'made': at(60),
      'stories': [
        {'story': 'ST15', 'title': 'The website builds in its task'},
      ],
      'issues': 1,
      'built': 0,
      'bounds': {'end': at(800), 'tokens': 600000000},
      'needsYou': 0,
      'lanes': <Object>[],
      'checks': <Object>[],
    },
    {
      'id': 'mock-draft-checks',
      'name': 'The coordinator and the release tools',
      'state': 'DRAFT',
      'project': 'any',
      'revision': 2,
      'made': at(95),
      'stories': [
        {'story': 'ST14', 'title': 'The coordinator reads everything and changes only porelo-project'},
        {'story': 'ST12', 'title': 'The release and pipeline tools the move rests on'},
      ],
      'issues': 8,
      'built': 0,
      'bounds': {'end': at(805), 'tokens': 600000000},
      'needsYou': 0,
      'lanes': <Object>[],
      'checks': [
        {'code': 'NOT_IN_BACKLOG', 'text': 'PJ58 stands in Analyzed, not in the backlog.'},
        {'code': 'NO_ESTIMATE', 'text': 'PJ58 has no estimate.'},
      ],
    },
    {
      'id': 'mock-ended',
      'name': 'Both adapters pass one suite',
      'state': 'ENDED',
      'project': 'other',
      'revision': 30,
      'stories': [
        {'story': 'ST243', 'title': 'Both adapters pass one contract suite'},
      ],
      'issues': 2,
      'built': 2,
      'bounds': {'end': at(-390), 'tokens': 300000000},
      'started': at(-1110),
      'ended': at(-500),
      'endedReason': {'code': 'ENDED_REVIEWED', 'text': 'Every issue of the plan stands in review or is closed.'},
      'timeUsed': 0.85,
      'tokensUsed': 210000000,
      'needsYou': 0,
      'lanes': <Object>[],
    },
  ];
}

/// A following of the mock's plans' changes, ended by [_end].
class _MockFollowing implements PlansFollowing {
  _MockFollowing(this._end);

  final void Function() _end;

  @override
  void close() => _end();
}

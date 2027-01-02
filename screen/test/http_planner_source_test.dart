import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        Move,
        Moves,
        PassOver,
        PlanDraft,
        PlanDraftCheck,
        PlanDraftIssue,
        PlanDraftSettle,
        PlanInputs,
        PlanInputsRequest,
        PlanSeen,
        PlanTokens,
        TaskRefusal;
import 'package:porelo_planning/src/plans/plan_draft.dart';
import 'package:porelo_planning/src/plans/plan_read.dart';
import 'package:porelo_planning/src/plans/planner_draft_analysis.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/read_work.dart';
import 'support/served_story_work.dart';
import 'support/http_planner.dart';
import 'support/whole_answers.dart';
import 'support/whole_work.dart';

/// An assistant with what became of its start, as served.
Map<String, dynamic> _assistant({String state = 'starting'}) {
  final offer = servedOffer(9);
  return {
    'task': {
      'offer': offer,
      'kind': 'assistant',
      'opensTerminal': true,
      'issues': <String>[],
      'agent': 'codex',
      'model': 'a-model',
      'mode': 'AGENT',
      'prompt': 'Work on the board.\n',
      'allRepositories': true,
      'rights': <String>[],
      'readLanded': <String>[],
      'projectServices': true,
      'screenGiven': true,
    },
    'start': {
      'offer': offer,
      'key': offer,
      'state': state,
      if (state == 'started') ...{'container': 'c', 'machine': 'here'},
    },
  };
}

void main() {
  test(
    'the plan\'s events are read page by page from a revision, and a revision no longer kept is its refusal',
    () async {
      // Harm: the events section asks the wrong path, loses the page's next revision, or shows nothing on RevisionGone.
      final (planner, source) = await startedSources();
      planner.routes['GET /projects/demo/plans/p1/events'] = () => HttpReply(200, {
        'events': [
          {
            'revision': 4,
            'at': '2026-01-01T14:04:00Z',
            'kind': 'INPUT_CHANGED',
            'maker': {'kind': 'PERSON'},
            'reason': {'code': 'STORY_ORDER', 'text': 'The person changed the story order.'},
            'subject': 'plan',
            'change': {'storyOrder': 'ST2 ST1'},
          },
        ],
        'next': 5,
      });
      await source.planner.readPlanEvents('demo', 'p1', since: 1);
      expect(
        planner.targets.last,
        'GET /projects/demo/plans/p1/events?since=1',
        reason: 'the planner requires a revision',
      );
      final page = await source.planner.readPlanEvents('demo', 'p1', since: 4);
      expect(planner.targets.last, 'GET /projects/demo/plans/p1/events?since=4');
      expect(page.events.single.kind, 'INPUT_CHANGED');
      expect(page.next, 5);
      planner.routes['GET /projects/demo/plans/p1/events'] = () =>
          HttpReply.problem('RevisionGone', {'oldest': 9}, 'The planner keeps the plan from revision 9.', 410);
      await expectLater(
        source.planner.readPlanEvents('demo', 'p1', since: 1),
        throwsA(isA<PlanningRefusal>().having((r) => r.parameters['oldest'], 'oldest', 9)),
      );
    },
  );

  test('a report is asked without a revision for what is unread, and a mark sends the revision shown', () async {
    // Harm: the window reads the whole plan each morning, takes a page it cannot show, or marks as read what the
    // person never saw.
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/plans/p1/report'] = () => HttpReply(200, {
      'since': 5,
      'revision': 6,
      'readTo': 4,
      'entries': [
        {
          'group': 'DECISION',
          'event': {
            'revision': 5,
            'at': '2026-01-01T18:05:00Z',
            'kind': 'ISSUE_MOVED',
            'maker': {'kind': 'OUTSIDE'},
            'reason': {'code': 'MOVED_OUTSIDE', 'text': 'Moved.'},
            'subject': 'B1',
            'change': {'story': 'ST1', 'from': 'Building', 'to': 'Review'},
          },
        },
      ],
      'next': 6,
    });
    final first = await source.planner.readPlanReport('demo', 'p1');
    expect(planner.targets.last, 'GET /projects/demo/plans/p1/report');
    expect(first.entries.single.event.subject, 'B1');
    expect(first.next, 6);
    await source.planner.readPlanReport('demo', 'p1', since: 6);
    expect(planner.targets.last, 'GET /projects/demo/plans/p1/report?since=6');
    planner.routes['GET /projects/demo/plans/p1/report'] = () =>
        HttpReply.problem('RevisionGone', {'oldest': 9}, 'The planner keeps the plan from revision 9.', 410);
    await expectLater(
      source.planner.readPlanReport('demo', 'p1'),
      throwsA(isA<PlanningRefusal>().having((r) => r.parameters['oldest'], 'oldest', 9)),
    );

    planner.routes['PUT /projects/demo/plans/p1/report/read'] = () => HttpReply(200, {'readTo': 8});
    final mark = await source.planner.markPlanRead('demo', 'p1', 6);
    expect(planner.targets.last, 'PUT /projects/demo/plans/p1/report/read');
    expect(planner.calls.last.body, '{"revision":6}');
    expect(mark.readTo, 8, reason: 'the mark as the planner holds it');
  });

  test('the durations are asked of the planner\'s plans page by page and read by repository and size', () async {
    // Harm: the p80 marks ask a question the planner refuses, or read only a first page.
    final (planner, source) = await startedSources();
    var page = 0;
    planner.routes['POST /projects/demo/query/plans'] = () => HttpReply(200, {
      'view': 'durations',
      'columns': [
        {'name': 'repository', 'type': 'STRING', 'nullable': true},
        {'name': 'size', 'type': 'STRING', 'nullable': false},
        {'name': 'p80', 'type': 'NUMBER', 'nullable': true},
      ],
      'rows': page++ == 0
          ? [
              ['porelo', 'M', 90],
            ]
          : [
              [null, 'L', 300],
            ],
      'next': page == 1 ? 'c1' : null,
      'revision': 'r1',
      'generation': 1,
      'total': 2,
    });
    final read = await source.planner.readDurations('demo');
    expect(read.p80('porelo', 'M'), const Duration(minutes: 90));
    expect(read.p80('porelo', 'L'), const Duration(minutes: 300));
    expect(planner.calls.where((c) => c.target.contains('/query')), hasLength(2));
    expect(planner.calls.last.body, contains('"after":"c1"'));
  });

  test('every plan of the machine is read from the planner\'s root, and an unreadable one is its BadAnswer', () async {
    // Harm: the Plans page lists what the planner did not answer, or none where the answer misses a member.
    final (planner, source) = await startedSources();
    planner.routes['GET /plans'] = () => HttpReply(200, {
      'plans': [
        {
          'id': 'p1',
          'name': 'Round one',
          'state': 'RUNNING',
          'project': 'demo',
          'revision': 4,
          'stories': [
            {'story': 'demo#1', 'title': 'First'},
          ],
          'issues': 3,
          'built': 1,
          'started': '2026-12-17T06:00:00Z',
          'bounds': {'end': '2026-12-17T18:00:00Z', 'tokens': 1000},
          'timeUsed': 0.5,
          'tokensUsed': 250,
          'needsYou': 2,
          'lanes': [
            {'lane': 'Agent Core', 'subAgentsMost': 2},
          ],
        },
        {
          'id': 'p2',
          'state': 'DRAFT',
          'project': 'demo',
          'revision': 1,
          'made': '2026-12-17T05:00:00Z',
          'stories': [
            {'issue': 'demo#7'},
          ],
          'issues': 1,
          'bounds': {'end': '2026-12-17T20:00:00Z', 'tokens': 1000},
          'needsYou': 0,
          'lanes': <Object>[],
          'checks': [
            {'code': 'NO_ESTIMATE', 'text': 'demo#7 has no estimate.'},
          ],
        },
      ],
    });
    final read = await source.planner.readPlans();
    expect(planner.targets, ['GET /plans']);
    expect(
      [for (final plan in read.plans) (plan.id, plan.state, plan.title)],
      [('p1', 'RUNNING', 'Round one'), ('p2', 'DRAFT', draftMadeTitle(DateTime.utc(2026, 12, 17, 5)))],
    );
    final running = read.plans.first;
    expect(running.endsAt, DateTime.utc(2026, 12, 17, 18));
    expect(running.tokensShare, 0.25);
    expect(running.lanes.single.subAgentsMost, 2);
    final draft = read.plans.last;
    expect([for (final check in draft.checks!) (check.code, check.text)], [('NO_ESTIMATE', 'demo#7 has no estimate.')]);
    expect(draft.built, isNull, reason: 'absent while the planner holds no board, never 0');
    final alone = draft.stories.single;
    expect((alone.story, alone.issue, alone.title), (null, 'demo#7', null));

    planner.routes['GET /plans'] = () => HttpReply(200, {
      'plans': [
        {'id': 'p3', 'state': 'RUNNING', 'project': 'demo', 'revision': 1, 'built': 0},
      ],
    });
    final refusal = await refusalOf(source.planner.readPlans());
    expect(refusal.name, 'BadAnswer', reason: 'a plan without its issues is no plan to list');
  });

  // Harm: a draft change reaches another route than the planner's draft routes, or loses the revision seen.
  test('a draft is made, read, changed, released and deleted by its id over the draft routes', () async {
    final (planner, source) = await startedSources();
    final draft = wholePlanDraft({
      'id': 'd1',
      'revision': 1,
      'issues': [
        {'issue': 'B1', 'story': 'ST1'},
        {'issue': 'B9'},
      ],
      'checks': [
        {
          'kind': 'DEPENDENCY_OUTSIDE',
          'issue': 'B1',
          'names': 'B2',
          'settles': ['TAKE_IN', 'LEAVE_OUT'],
        },
      ],
      'modes': [
        {
          'run': 'ST1',
          'offered': ['AGENT', 'UNATTENDED'],
          'chosen': 'UNATTENDED',
          'picked': false,
        },
      ],
      'plan': {'id': 'd1', 'state': 'DRAFT', 'revision': 1, 'stories': <Object>[], 'placements': <Object>[]},
      'release': {
        'firstTasks': 1,
        'heldBack': 0,
        'laterTasks': 5,
        'deputyStarts': 0,
        'assistantStarts': 0,
        'byPerson': <Object>[],
      },
    });
    planner.routes['POST /projects/demo/plans'] = () => HttpReply(200, draft);
    planner.routes['GET /projects/demo/plans/d1/draft'] = () => HttpReply(200, draft);
    planner.routes['PUT /projects/demo/plans/d1/draft'] = () =>
        HttpReply(200, {...draft, 'revision': 2, 'checks': <Object>[]});
    planner.routes['DELETE /projects/demo/plans/d1/draft'] = () => HttpReply(204);
    planner.routes['POST /projects/demo/plans/d1/release'] = () => HttpReply(200, {
      'plan': wholePlan({'id': 'd1', 'state': 'RUNNING', 'revision': 3, 'stories': <Object>[]}),
      'orders': [
        {
          'run': 'ST1',
          'story': 'ST1',
          'issues': ['B1'],
          'offers': ['00000000-0000-4000-8000-000000000001'],
        },
        {
          'run': 'B9',
          'issues': ['B9'],
          'offers': <Object>[],
          'refused': 'IssueOfNoStory',
          'detail': 'Held.',
        },
      ],
    });

    final made = await source.planner.createDraft('demo', const [
      PlanDraftIssue(issue: 'B1', story: 'ST1'),
      PlanDraftIssue(issue: 'B9'),
    ]);
    expect(planner.targets.last, 'POST /projects/demo/plans');
    expect(jsonDecode(planner.calls.last.body), {
      'issues': [
        {'issue': 'B1', 'story': 'ST1'},
        {'issue': 'B9'},
      ],
    });
    expect((made.id, made.checks.single.names, made.checks.single.settles.length), ('d1', 'B2', 2));
    expect((await source.planner.readDraft('demo', 'd1')).issues.last.story, isNull, reason: 'an issue of no story');
    expect(planner.targets.last, 'GET /projects/demo/plans/d1/draft');
    final changed = await source.planner.putDraft('demo', 'd1', const [
      PlanDraftIssue(issue: 'B1', story: 'ST1'),
      PlanDraftIssue(issue: 'B2', story: 'ST1'),
    ], 1);
    expect(planner.targets.last, 'PUT /projects/demo/plans/d1/draft');
    expect(jsonDecode(planner.calls.last.body), {
      'issues': [
        {'issue': 'B1', 'story': 'ST1'},
        {'issue': 'B2', 'story': 'ST1'},
      ],
      'seen': {'revision': 1},
    });
    expect(changed.releasable, isTrue);
    final released = await source.planner.releasePlan(
      'demo',
      'd1',
      2,
      end: DateTime.utc(2099),
      tokens: 600000000,
      deputy: true,
    );
    expect(planner.targets.last, 'POST /projects/demo/plans/d1/release');
    expect(jsonDecode(planner.calls.last.body), {
      'seen': {'revision': 2},
      'end': '2099-01-01T00:00:00.000Z',
      'tokens': 600000000,
      'deputy': true,
    }, reason: 'the end, the tokens and the deputy the person released');
    expect([for (final order in released.refused) order.run], ['B9']);
    await source.planner.deleteDraft('demo', 'd1', 2);
    expect(planner.targets.last, 'DELETE /projects/demo/plans/d1/draft?seen=2');
  });

  // Harm: the switch reaches another route, or the planner reads the other value.
  test('the deputy is switched by its own route with the value alone', () async {
    final (planner, source) = await startedSources();
    planner.routes['PUT /projects/demo/plans/p1/deputy'] = () => HttpReply(200, {
      'id': 'p1',
      'state': 'RUNNING',
      'revision': 3,
      'stories': <Object>[],
      'held': <Object>[],
      'bounds': {'end': '2099-01-01T18:00:00Z', 'tokens': 600000000},
      'calibration': {'factor': 1, 'source': 'NONE', 'stories': 0, 'plans': 0},
      'deputy': {'state': 'STARTING', 'switches': <Object>[], 'ran': <Object>[], 'acts': <Object>[]},
    });
    final plan = await source.planner.switchDeputy('demo', 'p1', on: true);
    expect(planner.targets.last, 'PUT /projects/demo/plans/p1/deputy');
    expect(jsonDecode(planner.calls.last.body), {'on': true});
    expect(plan.deputy!.state, 'STARTING');
  });

  // Harm: the picker asks another route than the planner's, or its search reaches the planner as other words.
  test('the candidates are read of the whole board and by the words searched for', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/plan-candidates'] = () => HttpReply(200, {
      'revision': 'r1',
      'planField': true,
      'candidates': [
        {'issue': 'B1', 'estimate': 62.5, 'built': false, 'ready': true, 'reasons': <Object>[]},
      ],
    });
    final read = await source.planner.readPlanCandidates('demo');
    expect(planner.targets.last, 'GET /projects/demo/plan-candidates');
    expect((read.revision, read.candidates.single.estimate), ('r1', 62.5));
    await source.planner.readPlanCandidates('demo', text: 'a b&c');
    expect(Uri.parse(planner.targets.last.split(' ').last).queryParameters, {'text': 'a b&c'});
  });

  // Harm: the person's choice of a story's work mode is not sent, or the draft's modes are misread.
  test("a draft's work modes are read, and the modes chosen go with its issues", () async {
    final (planner, source) = await startedSources();
    final draft = wholePlanDraft({
      'id': 'd1',
      'revision': 1,
      'issues': [
        {'issue': 'B1', 'story': 'ST1'},
        {'issue': 'B9'},
      ],
      'checks': <Object>[],
      'modes': [
        {
          'run': 'ST1',
          'offered': ['AGENT', 'UNATTENDED'],
          'chosen': 'AGENT',
          'picked': true,
        },
        {
          'run': 'B9',
          'offered': ['SHELL'],
          'chosen': 'SHELL',
          'picked': false,
        },
      ],
      'plan': {'id': 'd1', 'state': 'DRAFT', 'revision': 1, 'stories': <Object>[], 'placements': <Object>[]},
      'release': {
        'firstTasks': 1,
        'heldBack': 0,
        'laterTasks': 5,
        'deputyStarts': 0,
        'assistantStarts': 0,
        'byPerson': <Object>[],
      },
    });
    planner.routes['GET /projects/demo/plans/d1/draft'] = () => HttpReply(200, draft);
    planner.routes['PUT /projects/demo/plans/d1/draft'] = () => HttpReply(200, {...draft, 'revision': 2});

    final read = await source.planner.readDraft('demo', 'd1');
    expect(
      [for (final modes in read.modes) '${modes.run} ${modes.offered.join(',')} ${modes.chosen} ${modes.picked}'],
      ['ST1 AGENT,UNATTENDED AGENT true', 'B9 SHELL SHELL false'],
    );
    await source.planner.putDraft('demo', 'd1', read.issues, 1, modes: const {'ST1': 'AGENT'});
    expect(jsonDecode(planner.calls.last.body), {
      'issues': [
        {'issue': 'B1', 'story': 'ST1'},
        {'issue': 'B9'},
      ],
      'modes': [
        {'run': 'ST1', 'mode': 'AGENT'},
      ],
      'seen': {'revision': 1},
    });
  });

  // Harm: a release refused for open checks names none of them, so the person cannot tell what to settle.
  test('a release refused as not ready names each open check', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/plans/d1/release'] = () => HttpReply.problem(
      'DraftNotReady',
      {
        'project': 'demo',
        'checks': [
          {
            'kind': 'NO_ESTIMATE',
            'issue': 'B1',
            'settles': ['LEAVE_OUT'],
          },
        ],
      },
      'The draft has 1 open check; settle it before the release.',
      409,
    );
    final refusal = await refusalOf(
      source.planner.releasePlan('demo', 'd1', 2, end: DateTime.utc(2099), tokens: 600000000, deputy: true),
    );
    expect(refusal.name, 'DraftNotReady');
    expect([for (final check in planChecksOf(refusal)) (check.issue, check.kind)], [('B1', 'NO_ESTIMATE')]);
  });

  // Harm: a release refused because the plan's analysis is not accepted names no check, so the person is not shown
  // that the analysis waits for them.
  test('a release refused while the analysis is not accepted names the analysis check', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/plans/d1/release'] = () => HttpReply.problem(
      'DraftAnalysisNotAccepted',
      {
        'project': 'demo',
        'analysis': 'a1',
        'checks': [
          {'kind': 'ANALYSIS_NOT_ACCEPTED', 'issue': 'B1', 'names': 'a1', 'settles': <Object?>[]},
        ],
      },
      "The plan's analysis is not accepted yet; accept it before the release.",
      409,
    );
    final refusal = await refusalOf(
      source.planner.releasePlan('demo', 'd1', 2, end: DateTime.utc(2099), tokens: 600000000, deputy: true),
    );
    expect(refusal.name, 'DraftAnalysisNotAccepted');
    expect(
      [for (final check in planChecksOf(refusal)) (check.issue, check.kind, check.names)],
      [('B1', 'ANALYSIS_NOT_ACCEPTED', 'a1')],
    );
  });

  // Harm: a check settled outside the planner, or one naming a way this screen does not know, refuses the whole
  // draft as a bad answer, so the person sees no draft at all.
  test('a check with no way, or only unknown ways, is read with no way', () {
    final draft = PlanDraft.fromJson(
      wholePlanDraft({
        'id': 'd1',
        'revision': 2,
        'issues': [
          {'issue': 'B1', 'story': 'ST1'},
        ],
        'checks': [
          {'kind': 'NO_PLAN_FIELD', 'issue': 'B1', 'names': 'Plan', 'settles': <Object?>[]},
          {
            'kind': 'NO_ESTIMATE',
            'issue': 'B1',
            'settles': ['SOME_LATER_WAY', 'LEAVE_OUT'],
          },
        ],
        'modes': <Object>[],
        'plan': {'id': 'd1', 'state': 'DRAFT', 'revision': 2, 'stories': <Object>[], 'placements': <Object>[]},
        'release': {
          'firstTasks': 1,
          'heldBack': 0,
          'laterTasks': 5,
          'deputyStarts': 0,
          'assistantStarts': 0,
          'byPerson': <Object>[],
        },
      }),
    );
    expect([for (final check in draft.checks) check.kind], ['NO_PLAN_FIELD', 'NO_ESTIMATE']);
    expect(draft.checks.first.ways, isEmpty, reason: 'settled outside the planner');
    expect(draft.checks.last.ways, [PlanDraftSettle.leaveOut], reason: 'the unknown way is passed over');
    expect(draft.checks.first.words, contains('no text field Plan'));
    expect(draft.releasable, isFalse);
  });

  // Harm: the draft's page cannot open the analysis its release waits for, or shows the waiting check as an unknown
  // code, so the person does not see why the plan cannot be released.
  test("a draft names its analysis and the check that waits for the analysis's acceptance", () {
    Map<String, dynamic> served(String? analysis) => {
      'id': 'd1',
      'revision': 2,
      'draftAnalysis': ?analysis,
      'issues': [
        {'issue': 'B1', 'story': 'ST1'},
      ],
      'checks': [
        if (analysis != null)
          {'kind': 'ANALYSIS_NOT_ACCEPTED', 'issue': 'B1', 'names': analysis, 'settles': <Object?>[]},
      ],
      'modes': <Object>[],
      'plan': {'id': 'd1', 'state': 'DRAFT', 'revision': 2, 'stories': <Object>[], 'placements': <Object>[]},
      'release': {
        'firstTasks': 1,
        'heldBack': 0,
        'laterTasks': 5,
        'deputyStarts': 0,
        'assistantStarts': 0,
        'byPerson': <Object>[],
      },
    };
    const analyses = PlannerDraftAnalysis();
    final draft = PlanDraft.fromJson(wholePlanDraft(served('a1')));
    expect(analyses.analysisOf(draft), 'a1');
    expect(analyses.waitsForAnalysis(draft.checks.single), isTrue);
    expect(draft.checks.single.words, "The plan's analysis is not accepted yet.");
    expect(draft.checks.single.ways, isEmpty, reason: 'settled in the analysis');
    final none = PlanDraft.fromJson(wholePlanDraft(served(null)));
    expect(analyses.analysisOf(none), isNull, reason: 'a draft the rules ask no analysis of, or the mock mode');
  });

  // Harm: the person reads a code of the program instead of why the draft has no analysis, or a gap where the planner
  // keeps no reason after its restart.
  test('a check of an analysis that could not be made says why, and still reads as a sentence without a reason', () {
    PlanDraftCheck served(String? reason) =>
        PlanDraftCheck.fromJson({'kind': 'ANALYSIS_NOT_MADE', 'issue': 'B1', 'names': ?reason, 'settles': <Object?>[]});
    const again = 'It is tried again when this page is read.';
    const because = "The plan's analysis could not be made: The project's board could not be read. $again";
    expect(served("The project's board could not be read").words, because);
    expect(served("The project's board could not be read.").words, because, reason: 'one full stop, not two');
    expect(served(null).words, "The plan's analysis could not be made. $again", reason: 'no reason kept');
    expect(served('x').ways, isEmpty, reason: 'nothing of the draft settles it');
    expect(const PlannerDraftAnalysis().waitsForAnalysis(served('x')), isFalse, reason: 'no analysis to accept');
  });

  // Harm: a move of one issue proposes and starts the work of the whole story, so agents start on issues nobody moved.
  test('a proposal and an order for chosen issues name them, and a proposal for the story is kept apart', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => HttpReply(200, servedProposal());
    planner.routes['POST /projects/demo/stories/ST1/work'] = () => HttpReply(200, servedOrder());
    await source.planner.proposeStoryWork('demo', 'ST1', 'Building', issues: ['PR1']);
    expect(jsonDecode(planner.calls.last.body), {
      'to': 'Building',
      'issues': ['PR1'],
    }, reason: 'the proposal names the chosen issue');
    await source.planner.startStoryWork(
      chosenRequest(
        project: 'demo',
        story: 'ST1',
        to: 'Building',
        mode: 'AGENT',
        seen: const {'ST1': servedVersion},
        issues: const ['PR1'],
      ),
    );
    expect((jsonDecode(planner.calls.last.body) as Map)['issues'], ['PR1'], reason: 'the order names the chosen issue');
    final before = planner.calls.length;
    await source.planner.startStoryWork(
      chosenRequest(project: 'demo', story: 'ST1', to: 'Building', mode: 'AGENT', seen: const {'ST1': servedVersion}),
    );
    expect(
      planner.calls.sublist(before).map((call) => call.target),
      contains('/projects/demo/stories/ST1/proposal'),
      reason: "the story's own order is checked against its own proposal, never the chosen issue's",
    );
    expect((jsonDecode(planner.calls.last.body) as Map).containsKey('issues'), isFalse);
  });

  // Harm: a proposal is requested for another target or malformed participants silently disappear.
  test('a proposal posts only its target and refuses malformed proposals whole', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => HttpReply(200, servedProposal());
    final proposal = await source.planner.proposeStoryWork('demo', 'ST1', 'Building');
    expect(planner.targets, ['POST /projects/demo/stories/ST1/proposal']);
    expect(jsonDecode(planner.calls.last.body), {'to': 'Building'});
    expect(proposal.repositories.map((each) => each.repository), ['repo', 'tools']);
    for (final bad in [
      servedProposal()..remove('readingRounds'),
      servedProposal()..['repositories'] = [false],
      servedProposal()..['readingRounds'] = 11,
      servedProposal()..['modes'] = ['UNKNOWN'],
      servedProposal()
        ..['issueReadingRounds'] = [
          {'issue': 'PR9', 'rounds': 2},
        ],
    ]) {
      planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => HttpReply(200, bad);
      expect((await refusalOf(source.planner.proposeStoryWork('demo', 'ST1', 'Building'))).name, 'BadAnswer');
    }
  });

  // Harm: an order accepts an altered task or starts with a rewritten prompt or scope.
  test('an order posts the exact choices and accepts only the complete matching answer', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => HttpReply(200, servedProposal());
    planner.routes['POST /projects/demo/stories/ST1/work'] = () => HttpReply(200, servedOrder());
    await source.planner.proposeStoryWork('demo', 'ST1', 'Building');
    final request = servedRequest();
    final order = await source.planner.startStoryWork(request);
    expect(jsonDecode(planner.calls.last.body), request.toJson());
    expect(planner.targets.last, 'POST /projects/demo/stories/ST1/work');
    expect(order.revision, 'r1');
    expect(order.tasks.map((task) => task.role?.name), ['author', 'author']);
    expect(order.tasks.first.prompt, (servedOrder()['tasks'] as List).first['prompt']);
    final bad = servedOrder();
    ((bad['tasks'] as List).last as Map)['model'] = 'another-model';
    planner.routes['POST /projects/demo/stories/ST1/work'] = () => HttpReply(200, bad);
    expect((await refusalOf(source.planner.startStoryWork(request))).name, 'BadAnswer');
  });

  // Harm: a move in the plan never reaches the planner, reaches it as a story where the planner orders issues, or
  // reaches it with more than the order, which would set the plan's other inputs anew.
  test('a plan\'s order patches its inputs with the issues of its groups and the revision seen alone', () async {
    final (planner, source) = await startedSources();
    planner.routes['PATCH /projects/demo/plans/p1/inputs'] = () =>
        HttpReply(200, {'revision': 8, 'placements': <Object>[]});
    await source.planner.orderPlan('demo', 'p1', ['ST2:BB1', 'ST1:AA1', 'porelo#9', 'ST1:AA2'], 7);
    expect(planner.targets.last, 'PATCH /projects/demo/plans/p1/inputs', reason: 'the contract names this call');
    expect(jsonDecode(planner.calls.last.body), {
      'issueOrder': ['BB1', 'AA1', 'porelo#9', 'AA2'],
      'seen': {'revision': 7},
    }, reason: 'each group\'s issue, an issue of no story as it is');
    planner.routes['PATCH /projects/demo/plans/p1/inputs'] = () =>
        HttpReply.problem('PlanChanged', {}, 'The plan changed since the revision seen.', 409);
    expect(
      (await refusalOf(source.planner.orderPlan('demo', 'p1', ['ST1:AA1'], 7))).name,
      'PlanChanged',
      reason: 'keeps its name',
    );
  });

  // Harm: the screen shows an ended plan while another runs, or a plan of another project path, or takes a project
  // without a plan for one whose plan cannot be read.
  test('the plan shown is the newest running one the planner lists, read under its own path', () async {
    final (planner, source) = await startedSources();
    Map<String, dynamic> listed(String id, String state) => {
      'id': id,
      'state': state,
      'started': '2026-01-01T09:00:00Z',
    };
    Map<String, dynamic> plan(String id, String state) =>
        wholePlan({'id': id, 'state': state, 'revision': 3, 'stories': <Object>[], 'placements': <Object>[]});
    planner.routes['GET /projects/demo/plans'] = () => HttpReply(200, {
      'plans': [listed('p1', 'RUNNING'), listed('p2', 'RUNNING'), listed('p3', 'ENDED')],
    });
    planner.routes['GET /projects/demo/plans/p2'] = () => HttpReply(200, plan('p2', 'RUNNING'));
    expect((await source.planner.readPlan('demo')).answer.id, 'p2', reason: 'the newest of the running plans');
    expect(planner.targets.last, 'GET /projects/demo/plans/p2?placements=true', reason: 'its own path, placed');

    planner.routes['GET /projects/demo/plans'] = () => HttpReply(200, {
      'plans': [listed('p1', 'ENDED'), listed('p3', 'ENDED')],
    });
    planner.routes['GET /projects/demo/plans/p3'] = () => HttpReply(200, plan('p3', 'ENDED'));
    expect((await source.planner.readPlan('demo')).answer.id, 'p3', reason: 'while none runs, the newest');

    planner.routes['GET /projects/demo/plans'] = () => HttpReply(200, {'plans': <Object>[]});
    expect((await refusalOf(source.planner.readPlan('demo'))).name, 'NoPlan', reason: 'a project without a plan');
    planner.routes['GET /projects/demo/plans'] = () => HttpReply(200, {'plans': 'none'});
    expect((await refusalOf(source.planner.readPlan('demo'))).name, 'BadAnswer', reason: 'a list that cannot be read');
    for (final id in ['', '.', '..']) {
      planner.routes['GET /projects/demo/plans'] = () => HttpReply(200, {
        'plans': [listed(id, 'RUNNING')],
      });
      final refusal = await refusalOf(source.planner.readPlan('demo'));
      expect(refusal.name, 'BadAnswer', reason: 'a plan listed as "$id", which no path can name');
    }
  });

  // Harm: Open on an older plan draws the project's newest instead of the plan the person opened.
  test('a plan named by its id is read under its own path, without the list', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/plans/p1'] = () => HttpReply(
      200,
      wholePlan({'id': 'p1', 'state': 'ENDED', 'revision': 4, 'stories': <Object>[], 'placements': <Object>[]}),
    );
    expect((await source.planner.readPlan('demo', plan: 'p1')).answer.id, 'p1');
    expect(planner.targets, ['GET /projects/demo/plans/p1?placements=true'], reason: 'the list is not read');
  });

  // Harm: a time, a link or a state the screen cannot show breaks the page while it is drawn, or a draft without its
  // placements is drawn as an empty plan.
  test('an answer the screen cannot draw is a BadAnswer at the read', () async {
    final (planner, source) = await startedSources();
    Map<String, dynamic> plan(Map<String, dynamic> placed) => wholePlan({
      'id': 'p1',
      'state': 'RUNNING',
      'revision': 4,
      'stories': <Object>[],
      'placements': [
        {
          'group': 'ST1:B1',
          'lane': 'Core',
          'kind': 'GROUP',
          'order': 1,
          'reason': {'code': 'LANE_FREE', 'text': 'Its lane is free.'},
          ...placed,
        },
      ],
    });
    for (final placed in [
      {'start': 'soon'},
      {'link': 'file:///etc/hosts'},
    ]) {
      planner.routes['GET /projects/demo/plans/p1'] = () => HttpReply(200, plan(placed));
      expect((await refusalOf(source.planner.readPlan('demo', plan: 'p1'))).name, 'BadAnswer', reason: '$placed');
    }
    planner.routes['GET /projects/demo/plans/d1/draft'] = () => HttpReply(
      200,
      wholePlanDraft({
        'id': 'd1',
        'revision': 1,
        'issues': <Object>[],
        'checks': <Object>[],
        'modes': <Object>[],
        'plan': {'id': 'd1', 'state': 'DRAFT', 'revision': 1, 'stories': <Object>[]},
        'release': {
          'firstTasks': 0,
          'heldBack': 0,
          'laterTasks': 0,
          'deputyStarts': 0,
          'assistantStarts': 0,
          'byPerson': <Object>[],
        },
      }),
    );
    expect((await refusalOf(source.planner.readDraft('demo', 'd1'))).name, 'BadAnswer', reason: 'no placements');
    planner.routes['GET /plans'] = () => HttpReply(200, {
      'plans': [
        {
          'id': 'p1',
          'state': 'PAUSED',
          'project': 'demo',
          'revision': 1,
          'stories': <Object>[],
          'issues': 0,
          'bounds': wholePlanBounds(),
          'needsYou': 0,
          'lanes': <Object>[],
        },
      ],
    });
    expect((await refusalOf(source.planner.readPlans())).name, 'BadAnswer', reason: 'a state not known');
  });

  // Harm: a running plan the person ends is never ended, or ended on a revision the person did not see.
  test('a plan is ended with the revision seen, under its own path', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/plans/p1/end'] = () =>
        HttpReply(200, wholePlan({'id': 'p1', 'state': 'ENDED', 'revision': 5, 'stories': <Object>[]}));
    final ended = await source.planner.endPlan('demo', 'p1', 4);
    expect(planner.targets.last, 'POST /projects/demo/plans/p1/end');
    expect(jsonDecode(planner.calls.last.body), {
      'seen': {'revision': 4},
    });
    expect((ended.id, ended.state, ended.revision), ('p1', 'ENDED', 5));
    planner.routes['POST /projects/demo/plans/p1/end'] = () =>
        HttpReply.problem('NoPlan', {'project': 'demo'}, 'The plan no longer runs.', 404);
    expect((await refusalOf(source.planner.endPlan('demo', 'p1', 5))).name, 'NoPlan');
  });

  // Harm: a lane's sub-agents or the plan's bounds never reach the planner, or reach it with inputs left alone.
  test('a plan\'s inputs patch only what the person set, with the revision seen', () async {
    final (planner, source) = await startedSources();
    planner.routes['PATCH /projects/demo/plans/p1/inputs'] = () =>
        HttpReply(200, {'revision': 8, 'placements': <Object>[]});
    await source.planner.setPlanInputs(
      'demo',
      'p1',
      const PlanInputsRequest(subAgents: {'Core': 2}, seen: PlanSeen(revision: 7)),
    );
    expect(planner.targets.last, 'PATCH /projects/demo/plans/p1/inputs', reason: 'the plan\'s own path');
    expect(jsonDecode(planner.calls.last.body), {
      'subAgents': {'Core': 2},
      'seen': {'revision': 7},
    });
    await source.planner.setPlanInputs(
      'demo',
      'p1',
      PlanInputsRequest(
        wip: 3,
        end: planTimeText(DateTime.utc(2026, 1, 2, 6)),
        usage: const PlanTokens(tokens: 5),
        seen: const PlanSeen(revision: 7),
      ),
    );
    expect(jsonDecode(planner.calls.last.body), {
      'wip': 3,
      'end': '2026-01-02T06:00:00.000Z',
      'usage': {'tokens': 5},
      'seen': {'revision': 7},
    });
  });

  // Harm: the inputs weighed are set on the plan, or their ends are taken from an answer that cannot be read.
  test('a preview posts the inputs to weigh with the revision seen and answers the ends', () async {
    final (planner, source) = await startedSources();
    Map<String, dynamic> preview(String end) => {
      'revision': 7,
      'ends': [
        {
          'story': 'r#1',
          'baseline': {'at': '2026-01-01T08:00:00Z', 'end': '2026-01-01T12:00:00Z'},
          'endByEstimates': end,
          'milestones': <String>[],
        },
      ],
      'critical': <String>[],
      'moved': <Object>[],
    };
    planner.routes['POST /projects/demo/plans/p1/preview'] = () => HttpReply(200, preview('2026-01-01T11:00:00Z'));
    final read = await source.planner.previewPlan('demo', 'p1', const PlanInputs(subAgents: {'Core': 2}), 7);
    expect(planner.targets.last, 'POST /projects/demo/plans/p1/preview');
    expect(jsonDecode(planner.calls.last.body), {
      'inputs': {
        'subAgents': {'Core': 2},
      },
      'seen': {'revision': 7},
    });
    expect(read.ends.single.endByEstimates, '2026-01-01T11:00:00Z');

    planner.routes['POST /projects/demo/plans/p1/preview'] = () => HttpReply(200, preview('soon'));
    expect((await refusalOf(source.planner.previewPlan('demo', 'p1', const PlanInputs(), 7))).name, 'BadAnswer');
  });

  // Harm: variants beyond the first page are missing from the comparison, or a name with a slash reaches another path.
  test("a plan's variants are read to the last page, and kept, removed and taken over by their name", () async {
    final (planner, source) = await startedSources();
    Map<String, dynamic> variant(String name, {String at = '2026-01-01T08:00:00Z'}) => {
      'name': name,
      'at': at,
      'revision': 7,
      'inputs': {'wip': 2},
      'estimates': <Object>[],
      'ends': [
        {'story': 'r#1', 'endByEstimates': '2026-01-01T11:00:00Z'},
      ],
      'calibration': {'factor': 1, 'source': 'NONE', 'stories': 0, 'plans': 0},
    };
    const path = '/projects/demo/plans/p1/variants';
    planner.routes['GET $path'] = () => HttpReply(
      200,
      planner.targets.last.contains('after=')
          ? {
              'variants': [variant('b')],
            }
          : {
              'variants': [variant('a/1')],
              'next': 'a/1',
            },
    );
    expect((await source.planner.readVariants('demo', 'p1')).map((each) => each.name), ['a/1', 'b']);
    expect(planner.targets.last, 'GET $path?after=a%2F1');

    planner.routes['PUT $path'] = () => HttpReply(200, variant('a/1'));
    await source.planner.keepVariant('demo', 'p1', 'a/1', 7);
    expect(jsonDecode(planner.calls.last.body), {
      'name': 'a/1',
      'seen': {'revision': 7},
    });

    planner.routes['DELETE $path'] = () => HttpReply(204);
    await source.planner.removeVariant('demo', 'p1', 'a/1');
    expect(planner.targets.last, 'DELETE $path?name=a%2F1');

    planner.routes['POST $path/take'] = () => HttpReply(200, {'revision': 8, 'placements': <Object>[]});
    await source.planner.takeVariant('demo', 'p1', 'a/1', 7);
    expect(jsonDecode(planner.calls.last.body), {
      'name': 'a/1',
      'seen': {'revision': 7},
    });

    planner.routes['GET $path'] = () => HttpReply(200, {
      'variants': [variant('a', at: 'soon')],
    });
    expect((await refusalOf(source.planner.readVariants('demo', 'p1'))).name, 'BadAnswer');
  });

  // Harm: a story's task answered for an assistant reaches Start, or a refused assistant is taken for an offer.
  test('an assistant posts the words and accepts only an assistant', () async {
    final (planner, source) = await startedSources();
    const target = 'POST /projects/demo/assistant';
    planner.routes[target] = () => HttpReply(200, _assistant(state: 'started'));
    final started = await source.planner.startAssistant('demo', 'Close what is\ndone.');
    expect(started.start.container, 'c', reason: 'the planner names the container it started');
    expect(planner.targets.last, target, reason: 'the contract names this call');
    expect(jsonDecode(planner.calls.last.body), {'words': 'Close what is\ndone.'}, reason: 'the words go as typed');
    expect([started.task.kind, started.task.role, started.task.repository], ['assistant', null, null]);
    planner.routes[target] = () =>
        HttpReply(200, {'task': servedFollowUp(9, role: 'author'), 'start': servedStarted(servedOffer(9))});
    expect(
      (await refusalOf(source.planner.startAssistant('demo', 'Words'))).name,
      'BadAnswer',
      reason: 'a story task is no assistant',
    );
  });

  // Harm: the agent the person chose is not sent, so the planner starts one nobody chose.
  test('an assistant sends the agent and model the person chose', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/assistant'] = () => HttpReply(200, _assistant());
    await source.planner.startAssistant('demo', 'Words', agent: 'claude', model: 'a-model');
    expect(jsonDecode(planner.calls.last.body), {'words': 'Words', 'agent': 'claude', 'model': 'a-model'});
  });

  // Harm: the planner takes the start for one of no story, or accepts a story that changed under the person's eyes.
  test('the assistant of a story sends the story and the version seen', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/assistant'] = () => HttpReply(200, _assistant());
    await source.planner.startAssistant('demo', 'Words', story: (id: 'a#1', seen: {'a#1': 'v7'}));
    expect(jsonDecode(planner.calls.last.body), {
      'words': 'Words',
      'story': 'a#1',
      'seen': {'a#1': 'v7'},
    });
  });

  // Harm: the person copies a line of the project file that is not the line the planner named.
  test('the lines a project file lacks are read whole, and one that is no line is refused', () async {
    final (planner, source) = await startedSources();
    var lines = ['mcp:', '  - "${'x' * 1200}"'];
    planner.routes['GET /projects/demo/assistant'] = () => HttpReply(200, {'projectFileLines': lines});
    expect((await source.planner.getAssistantStart('demo')).projectFileLines, lines);
    planner.routes['POST /projects/demo/assistant'] = () => HttpReply.problem(
      'ProjectFileLacks',
      {'project': 'demo', 'projectFileLines': lines},
      'The file does not let an assistant write.',
      409,
    );
    final refusal = await refusalOf(source.planner.startAssistant('demo', 'Words'));
    expect([refusal.name, refusal.parameters['projectFileLines']], ['ProjectFileLacks', lines]);
    lines = ['a\nb'];
    expect((await refusalOf(source.planner.getAssistantStart('demo'))).name, 'BadAnswer');
  });

  // Harm: the page cannot say why Porelo refused an agent's start, since the refusal is dropped on the way.
  test('the refusal a refused analysis start names is read whole', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/assistant'] = () => HttpReply.problem(
      'AnalysisStartRefused',
      {
        'refusal': {
          'name': 'SignInNeeded',
          'parameters': {'agent': 'claude'},
          'detail': 'Sign in.',
        },
      },
      'Porelo refused the start.',
      409,
    );
    final named = (await refusalOf(source.planner.startAssistant('demo', 'Words'))).parameters['refusal'];
    expect(named, isA<TaskRefusal>());
    final refusal = named as TaskRefusal;
    expect(
      [refusal.name, refusal.parameters, refusal.detail],
      [
        'SignInNeeded',
        {'agent': 'claude'},
        'Sign in.',
      ],
    );
  });

  // Harm: a newest start without its reason to wait reads as one under way.
  test('the newest start of an assistant is read, and one that is not whole is refused', () async {
    final (planner, source) = await startedSources();
    var last = {
      'offer': '00000000-0000-4000-8000-000000000001',
      'key': '00000000-0000-4000-8000-000000000001',
      'state': 'waiting',
      'waitsOn': 'vaultLocked',
    };
    planner.routes['GET /projects/demo/assistant'] = () =>
        HttpReply(200, {'projectFileLines': <String>[], 'last': last});
    expect((await source.planner.getAssistantStart('demo')).last?.waitsOn, 'vaultLocked');
    last = {...last}..remove('waitsOn');
    expect((await refusalOf(source.planner.getAssistantStart('demo'))).name, 'BadAnswer');
  });

  // Harm: default choices accept tasks that differ from the proposal the person reviewed.
  test('an order with omitted repositories still checks the proposed defaults', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => HttpReply(200, servedProposal());
    planner.routes['POST /projects/demo/stories/ST1/work'] = () => HttpReply(200, servedOrder());
    expect((await source.planner.startStoryWork(servedRequest(defaults: true))).tasks, hasLength(2));
    expect(jsonDecode(planner.calls.last.body), servedRequest(defaults: true).toJson());
  });

  // Harm: a rejected proposal or order is retried or treated as tasks ready to start.
  test('proposal and order refusals retain their name and never replay the call', () async {
    final (planner, source) = await startedSources();
    for (final action in ['proposal', 'work']) {
      planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => HttpReply(200, servedProposal());
      await source.planner.proposeStoryWork('demo', 'ST1', 'Building');
      planner.routes['POST /projects/demo/stories/ST1/$action'] = () => HttpReply.problem(
        'WorkRunning',
        {
          'tasks': ['active'],
        },
        'Work is running.',
        409,
      );
      final count = planner.calls.length;
      final refusal = await refusalOf(
        action == 'proposal'
            ? source.planner.proposeStoryWork('demo', 'ST1', 'Building')
            : source.planner.startStoryWork(servedRequest()),
      );
      expect(refusal.name, 'WorkRunning');
      expect(refusal.parameters['tasks'], ['active']);
      expect(planner.calls, hasLength(count + 1));
    }
  });

  // Harm: no run is confused with a damaged record, or Stop clears activity before a runtime report.
  test('run reads and stop use work envelopes and empty request bodies', () async {
    final (planner, source) = await startedSources();
    final work = servedWork()..['tasks'] = [servedRunTask()];
    planner.routes['GET /projects/demo/stories/ST1/work'] = () => HttpReply(200, wholeRunReply({'work': null}));
    expect((await source.planner.getStoryWork('demo', 'ST1')).work, isNull);
    planner.routes['GET /projects/demo/stories/ST1/work'] = () => HttpReply(200, wholeRunReply({'work': work}));
    planner.routes['POST /projects/demo/stories/ST1/work/stop'] = () => HttpReply(200, wholeRunReply({'work': work}));
    final running = (await source.planner.getStoryWork('demo', 'ST1')).work!;
    expect(running.tasks.single.atWork, isTrue);
    expect(running.tasks.single.machine, 'Machine 🚀');
    final stopped = await source.planner.stopStoryWork('demo', 'ST1');
    expect(stopped.work!.tasks.single.atWork, isTrue);
    expect(planner.targets, [
      'GET /projects/demo/stories/ST1/work',
      'GET /projects/demo/stories/ST1/work',
      'POST /projects/demo/stories/ST1/work/stop',
    ]);
    expect(planner.calls.map((call) => call.body), everyElement(isEmpty));
  });

  // Harm: the person's "Save again" reaches another run, or another save than the card shows.
  test('a run\'s save is saved again through its story\'s work, named by its id', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/stories/ST1/work/resave'] = () =>
        HttpReply(200, wholeRunReply({'work': servedWork(), 'resavable': <String>[]}));
    final answer = await source.planner.resaveWork('demo', 'ST1', sentSave);
    expect(jsonDecode(planner.calls.last.body), {'save': sentSave});
    expect(answer.work, isNotNull);
    expect(answer.resavable, isEmpty);

    planner.routes['POST /projects/demo/stories/ST1/work/resave'] = () =>
        HttpReply.problem('SaveOfRun', {'save': sentSave}, 'The run keeps no such save.', 409);
    expect((await refusalOf(source.planner.resaveWork('demo', 'ST1', sentSave))).name, 'SaveOfRun');
  });

  // Harm: the window and the planner read a row's Start or Stop differently, so work starts over another run.
  test('a row\'s Start sends its pass-over and the run it replaces, and Stop names its run', () async {
    final (planner, source) = await startedSources();
    const run = '00000000-0000-4000-9000-000000000001';
    planner.routes['POST /projects/demo/stories/ST1/proposal'] = () => HttpReply(200, servedProposal());
    planner.routes['POST /projects/demo/stories/ST1/work'] = () => HttpReply(200, servedOrder());
    planner.routes['POST /projects/demo/stories/ST1/work/stop'] = () =>
        HttpReply(200, wholeRunReply({'work': servedWork()}));
    await source.planner.startStoryWork(
      chosenRequest(
        project: 'demo',
        story: 'ST1',
        to: 'Building',
        mode: 'AGENT',
        seen: const {'ST1': servedVersion},
        replaces: run,
        passOver: const PassOver(issue: 'PR1', reason: 'STOPPED', run: run),
      ),
    );
    final order = jsonDecode(planner.calls.last.body) as Map;
    expect(order['replaces'], run, reason: 'the order names the run it replaces');
    expect(order['passOver'], {
      'issue': 'PR1',
      'reason': 'STOPPED',
      'run': run,
    }, reason: 'the order names the reason it passes over as the row showed it');
    await source.planner.stopStoryWork('demo', 'ST1', run: run);
    expect(jsonDecode(planner.calls.last.body), {'run': run}, reason: 'the stop names the run it ends');
  });

  // Harm: the stop made for a move names other facts than the person confirmed, or another batch than the save after
  // it, so the planner stops tasks for a move it then refuses.
  test('a stop for a move sends what the person was shown and the batch the save sends after it', () async {
    final (planner, source) = await startedSources();
    const run = '00000000-0000-4000-9000-000000000001';
    const offer = '00000000-0000-4000-8000-000000000002';
    const moves = [Move(story: 'ST1', to: 'Finished')];
    planner.routes['POST /projects/demo/work/moves'] = () => HttpReply(200, {
      'runs': [
        {
          'story': 'ST1',
          'from': 'Building',
          'to': 'Finished',
          'run': run,
          'tasks': ['build'],
          'offers': [offer],
        },
      ],
    });
    planner.routes['POST /projects/demo/stories/ST1/work/stop'] = () =>
        HttpReply(200, wholeRunReply({'work': servedWork()}));
    planner.routes['POST /projects/demo/moves'] = () => HttpReply(202, {
      'save': sentSave,
      'items': [
        {'id': 'ST1', 'state': 'QUEUED'},
      ],
    });

    final over = (await source.planner.movesOverWork('demo', moves)).single;
    expect(jsonDecode(planner.calls.last.body), {
      'moves': [
        {'story': 'ST1', 'to': 'Finished'},
      ],
    });
    expect((over.story, over.from, over.to, over.run), ('ST1', 'Building', 'Finished', run));
    expect(over.tasks, ['build']);
    expect(over.offers, [offer]);
    await source.planner.stopStoryWork(
      'demo',
      'ST1',
      run: over.run,
      tasks: over.tasks,
      offers: over.offers,
      move: const Moves(moves: moves, seen: sentSeen, digest: sentDigest, confirm: true),
    );
    final stop = jsonDecode(planner.calls.last.body) as Map<String, dynamic>;
    await source.tracker.saveMoves('demo', moves, sentSeen, digest: sentDigest, confirm: true);
    // The save's own key is no part of the batch: the stop saves nothing.
    final save = (jsonDecode(planner.calls.last.body) as Map<String, dynamic>)..remove('requestKey');
    expect(stop, {
      'run': run,
      'tasks': ['build'],
      'offers': [offer],
      'move': save,
    });
  });

  // Harm: an answer the window cannot read is taken as nothing at work, and the move goes over running tasks unasked.
  test('runs over a move that cannot be read are refused as a bad answer', () async {
    final (planner, source) = await startedSources();
    final good = {'story': 'ST1', 'from': '', 'to': '', 'run': 'run-1', 'tasks': <Object>[], 'offers': <Object>[]};
    for (final answer in <Map<String, dynamic>>[
      {},
      {'runs': 1},
      {
        'runs': ['ST1'],
      },
      for (final field in ['story', 'run', 'tasks', 'offers'])
        {
          'runs': [
            {...good}..remove(field),
          ],
        },
      {
        'runs': [
          {
            ...good,
            'tasks': [1],
          },
        ],
      },
      for (final blank in [
        {'run': ' '},
        {
          'tasks': [''],
        },
      ])
        {
          'runs': [
            {...good, ...blank},
          ],
        },
    ]) {
      planner.routes['POST /projects/demo/work/moves'] = () => HttpReply(200, answer);
      expect(
        (await refusalOf(source.planner.movesOverWork('demo', const [Move(story: 'ST1', to: 'Finished')]))).name,
        'BadAnswer',
        reason: '$answer',
      );
    }
  });

  // Harm: a malformed work envelope is accepted as no run or as a successful cancellation.
  test('work reads and stops refuse malformed success answers', () async {
    final (planner, source) = await startedSources();
    for (final body in <Map<String, dynamic>>[
      <String, dynamic>{},
      {'work': false},
      for (final field in [
        'tasks',
        'atWork',
        'repositories',
        'issues',
        'issueReadingRounds',
        'coordinator',
        'since',
        'comment',
        'readingRounds',
      ])
        {'work': servedWork()..remove(field)},
      for (final field in ['task', 'containerId', 'machine', 'atWork', 'ended'])
        {
          'work': servedWork()..['tasks'] = [servedRunTask()..remove(field)],
        },
      {
        'work': servedWork()..['tasks'] = [servedRunTask()..['task'] = '../foreign'],
      },
      {'work': <String, dynamic>{}},
      {
        'work': servedWork()..['tasks'] = [false],
      },
    ]) {
      // Beside the run every answer names what the contract asks of it, so each is refused for its run alone.
      final answered = {'resavable': <String>[], ...body};
      planner.routes['GET /projects/demo/stories/ST1/work'] = () => HttpReply(200, answered);
      planner.routes['POST /projects/demo/stories/ST1/work/stop'] = () => HttpReply(200, answered);
      expect((await refusalOf(source.planner.getStoryWork('demo', 'ST1'))).name, 'BadAnswer');
      expect((await refusalOf(source.planner.stopStoryWork('demo', 'ST1'))).name, 'BadAnswer');
    }
    planner.routes['GET /projects/demo/stories/ST1/work'] = () =>
        HttpReply(200, {'work': null, 'resavable': <String>[]}, 'text/plain');
    expect((await refusalOf(source.planner.getStoryWork('demo', 'ST1'))).name, 'BadAnswer');
  });

  // Harm: stopping a story with no recorded run is reported as a failed cancellation.
  test('stop accepts the planner null work answer for an unrecorded run', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/stories/ST1/work/stop'] = () => HttpReply(200, wholeRunReply({'work': null}));
    expect((await source.planner.stopStoryWork('demo', 'ST1')).work, isNull);
    expect(planner.calls.last.method, 'POST');
    expect(planner.calls.last.target, '/projects/demo/stories/ST1/work/stop');
  });

  // Harm: findings from another issue or an omitted report authorize the wrong reading decision.
  test('reading findings retain the issue round and revision and leave bad findings unknown', () async {
    final (planner, source) = await startedSources();
    final work = servedReadingWork();
    planner.routes['GET /projects/demo/issues/PR1/work'] = () => HttpReply(200, {'revision': 'r1', 'work': work});
    final detail = await source.planner.getPlanningIssue('demo', 'PR1');
    expect(
      [detail.revision, detail.work.issue, detail.work.rounds, detail.work.readingStopped],
      ['r1', 'PR1', 2, true],
    );
    expect(detail.findingsReported, isTrue);
    expect(detail.work.findings!.single.severity, 'BLOCKING');
    expect(planner.calls.last.body, isEmpty);
    for (final findings in <Object?>[
      null,
      [
        {'number': 1, 'severity': 'BLOCKING', 'text': ''},
      ],
    ]) {
      planner.routes['GET /projects/demo/issues/PR1/work'] = () => HttpReply(200, {
        'revision': 'r1',
        'work': {...work, 'findings': findings},
      });
      expect((await source.planner.getPlanningIssue('demo', 'PR1')).findingsReported, isFalse);
    }
    for (final body in <Map<String, dynamic>>[
      {'revision': 'r1'},
      {
        'revision': 'r1',
        'work': {...work, 'issue': 'PR2'},
      },
      {'work': work},
      {'revision': ' ', 'work': work},
      {
        'revision': 'r1',
        'work': {...work}..remove('needsYou'),
      },
      for (final findings in <Object>[
        false,
        [false],
        [
          {'severity': 'BLOCKING'},
        ],
      ])
        {
          'revision': 'r1',
          'work': {...work, 'findings': findings},
        },
    ]) {
      planner.routes['GET /projects/demo/issues/PR1/work'] = () => HttpReply(200, body);
      expect((await refusalOf(source.planner.getPlanningIssue('demo', 'PR1'))).name, 'BadAnswer');
    }
  });

  // Harm: the decision sent does not name the reviewed story, issue, round, revision or rework instructions.
  test('all reading choices send the served request and return checked follow-ups', () async {
    final (planner, source) = await startedSources();
    for (final choice in ['REVIEW_ANYWAY', 'ONE_MORE_ROUND', 'REWORK']) {
      final tasks = [if (choice != 'REVIEW_ANYWAY') servedFollowUp(10, role: choice == 'REWORK' ? 'author' : 'reader')];
      planner.routes['POST /projects/demo/issues/PR1/reading'] = () => HttpReply(200, {
        'revision': 'r2',
        'issue': servedReadingIssue(stopped: false),
        'work': servedContinuationWork(),
        'tasks': tasks,
      });
      final answer = await source.planner.resolveIssueReading(
        'demo',
        'ST1',
        'PR1',
        2,
        choice,
        sentSeen,
        comment: choice == 'REWORK' ? '  Keep the key inside.\n' : null,
      );
      expect(jsonDecode(planner.calls.last.body), {
        'story': 'ST1',
        'round': 2,
        'choice': choice,
        'comment': choice == 'REWORK' ? '  Keep the key inside.\n' : '',
        'seen': sentSeen,
      });
      expect(planner.calls.last.target, '/projects/demo/issues/PR1/reading');
      expect(answer.tasks.length, choice == 'REVIEW_ANYWAY' ? 0 : 1);
      expect(answer.revision, 'r2');
    }
  });

  // Harm: one invalid follow-up starts alongside a valid one or a refused decision appears accepted.
  test('reading replies are refused whole before any follow-up is accepted', () async {
    final (planner, source) = await startedSources();
    final changes = <void Function(Map<String, dynamic>)>[
      for (final field in ['revision', 'work', 'issue', 'tasks']) (answer) => answer.remove(field),
      (answer) => answer['revision'] = ' ',
      (answer) => answer['issue'] = servedReadingIssue(stopped: false)..['id'] = 'PR2',
      (answer) => (answer['work'] as Map)['issues'] = [
        {'issue': 'PR1', 'reason': 'ROUND_LIMIT', 'readingStopped': true},
      ],
      (answer) => answer['tasks'] = [false],
      (answer) => (answer['tasks'] as List).add((answer['tasks'] as List).first),
      for (final field in ['offer', 'repository', 'issues', 'role', 'prompt'])
        (answer) => ((answer['tasks'] as List).last as Map).remove(field),
      (answer) => ((answer['tasks'] as List).last as Map)['repository'] = 'foreign',
      (answer) => ((answer['tasks'] as List).last as Map)['issues'] = ['PR9'],
      (answer) => ((answer['tasks'] as List).last as Map)['role'] = 'FOREIGN',
    ];
    for (final (index, change) in changes.indexed) {
      final answer = {
        'revision': 'r2',
        'work': servedContinuationWork(),
        'issue': servedReadingIssue(stopped: false),
        'tasks': [servedFollowUp(10)],
      };
      change(answer);
      planner.routes['POST /projects/demo/issues/PR1/reading'] = () => HttpReply(200, answer);
      expect(
        (await refusalOf(source.planner.resolveIssueReading('demo', 'ST1', 'PR1', 2, 'ONE_MORE_ROUND', sentSeen))).name,
        'BadAnswer',
        reason: 'mutation $index',
      );
    }
    planner.routes['POST /projects/demo/issues/PR1/reading'] = () => HttpReply(200, {
      'revision': 'r2',
      'work': servedContinuationWork(),
      'issue': servedReadingIssue(stopped: false),
      'tasks': [servedFollowUp(10)],
    });
    expect(
      (await refusalOf(source.planner.resolveIssueReading('demo', 'ST1', 'PR1', 2, 'REVIEW_ANYWAY', sentSeen))).name,
      'BadAnswer',
    );
  });

  // Harm: a reading response authorizes a different worker or issue than the recorded decision.
  test('HTTP reading decisions refuse mismatched roles and decided issues', () async {
    final (planner, source) = await startedSources();
    for (final (choice, task) in [
      ('ONE_MORE_ROUND', servedFollowUp(10)..['issues'] = ['PR1.1']),
      ('REWORK', servedFollowUp(10)),
      ('REWORK', servedFollowUp(10, role: 'author')..['issues'] = ['PR1.1']),
      ('REVIEW_ANYWAY', servedFollowUp(10)),
    ]) {
      planner.routes['POST /projects/demo/issues/PR1/reading'] = () => HttpReply(200, {
        'revision': 'r2',
        'work': servedContinuationWork(anotherAtWork: true),
        'issue': servedReadingIssue(stopped: false),
        'tasks': [task],
      });
      expect(
        (await refusalOf(
          source.planner.resolveIssueReading('demo', 'ST1', 'PR1', 2, choice, sentSeen, comment: 'Fix the finding.'),
        )).name,
        'BadAnswer',
        reason: '$choice $task',
      );
    }
  });

  // Harm: a refusal at the planner's own bounds is refused here and never reported, or one past them is sent and every
  // report of the offer answers 400.
  test('a start refusal is taken up to the planner\'s own bounds and refused one past them', () {
    const astral = '\u{1F600}';
    final taken = <String, TaskRefusal>{
      'a 64-character name': taskRefusal(name: 'N' * 64),
      'a 64-character key': taskRefusal(name: 'Refused', parameters: {'k' * 64: 'v'}),
      'a 64-code-point key': taskRefusal(name: 'Refused', parameters: {astral * 64: 'v'}),
      'a 1000-code-point detail': taskRefusal(name: 'Refused', detail: astral * 1000),
      '16 parameters': taskRefusal(name: 'Refused', parameters: {for (var i = 0; i < 16; i++) 'k$i': 'v'}),
    };
    final refused = <String, TaskRefusal>{
      'a 65-character name': taskRefusal(name: 'N' * 65),
      'a 65-character key': taskRefusal(name: 'Refused', parameters: {'k' * 65: 'v'}),
      'a 1001-code-point detail': taskRefusal(name: 'Refused', detail: astral * 1001),
      'a delete': taskRefusal(name: 'Refused', detail: 'a\u007fb'),
      'a C1 control': taskRefusal(name: 'Refused', parameters: {'k': 'a\u009fb'}),
      'a line separator': taskRefusal(name: 'Refused', detail: 'a b'),
      'a non-ASCII letter in the name': taskRefusal(name: 'Refusé'),
    };
    for (final MapEntry(:key, :value) in taken.entries) {
      expect(value.fitsPlanner, isTrue, reason: key);
    }
    for (final MapEntry(:key, :value) in refused.entries) {
      expect(value.fitsPlanner, isFalse, reason: key);
    }
  });

  // Harm: the refusal the planner answers an issue with is read away, so the screen cannot say why nothing ran.
  test('an issue the planner answers refused reads Porelo\'s name, parameters and words', () {
    final issue = readRunIssue({
      'issue': 'PR1',
      'reason': 'START_REFUSED',
      'rounds': 0,
      'roundsMost': 1,
      'atWork': false,
      'needsYou': true,
      'readingStopped': false,
      'findings': <dynamic>[],
      'startRefusal': {
        'name': 'UnknownForge',
        'parameters': {'forge': 'example.org'},
        'detail': 'No forge there.',
      },
    });

    expect(issue.reason, 'START_REFUSED');
    expect(issue.startRefusal!.name, 'UnknownForge');
    expect(issue.startRefusal!.parameters, {'forge': 'example.org'});
    expect(issue.startRefusal!.detail, 'No forge there.');
    expect(readRunIssue({'issue': 'PR1', 'reason': 'NONE'}).startRefusal, isNull);
  });

  // Harm: a committed task report is refused because its valid run and follow-up exceed 64 KiB together.
  test('reading decisions accept work answers over 64 KiB', () async {
    final (planner, source) = await startedSources();
    final work = servedContinuationWork();
    final rawAnswer = '${'é' * 32762}\nFindings:\n';
    (((work['tasks'] as List).single as Map)['ended'] as Map)['answer'] = rawAnswer;
    final followUp = servedFollowUp(10)..['prompt'] = 'x' * 65536;
    final answer = {
      'revision': 'r2',
      'work': work,
      'tasks': [followUp],
      'issue': servedReadingIssue(stopped: false),
    };
    expect(utf8.encode(jsonEncode(answer)).length, greaterThan(65536));
    planner.routes['GET /projects/demo/stories/ST1/work'] = () => HttpReply(200, wholeRunReply({'work': work}));
    planner.routes['POST /projects/demo/issues/PR1/reading'] = () => HttpReply(200, answer);
    final read = await source.planner.getStoryWork('demo', 'ST1');
    final decision = await source.planner.resolveIssueReading('demo', 'ST1', 'PR1', 2, 'ONE_MORE_ROUND', sentSeen);
    expect(decision.work.tasks.single.ended!.answer, read.work!.tasks.single.ended!.answer);
    expect(decision.tasks.single.prompt, followUp['prompt']);
  });

  // Harm: a planner refusal on a read, stop or decision is taken as successful work.
  test('every run call preserves served refusal names and details', () async {
    final (planner, source) = await startedSources();
    final cases = <(String, Future<Object?> Function())>[
      ('GET /projects/demo/stories/ST1/work', () => source.planner.getStoryWork('demo', 'ST1')),
      ('POST /projects/demo/stories/ST1/work/stop', () => source.planner.stopStoryWork('demo', 'ST1')),
      ('GET /projects/demo/issues/PR1/work', () => source.planner.getPlanningIssue('demo', 'PR1')),
      (
        'POST /projects/demo/issues/PR1/reading',
        () => source.planner.resolveIssueReading('demo', 'ST1', 'PR1', 2, 'ONE_MORE_ROUND', sentSeen),
      ),
    ];
    for (final (route, call) in cases) {
      for (final (status, name) in [
        (400, 'InvalidSettings'),
        (404, 'NoSuchStory'),
        (409, 'ReadingRoundChanged'),
        (422, 'WorkNotAllowed'),
        (501, 'NotOffered'),
        (502, 'SaveRefused'),
        (503, 'RecordUnavailable'),
        (504, 'Unreachable'),
      ]) {
        planner.routes[route] = () => HttpReply.problem(name, {'rounds': 2}, 'Refused detail.', status);
        final refusal = await refusalOf(call());
        expect(refusal.name, name);
        expect(refusal.parameters, {'rounds': 2});
        expect(refusal.description, 'Refused detail.');
        expect(planningUnsupported(refusal), name == 'NotOffered');
      }
    }
  });
}

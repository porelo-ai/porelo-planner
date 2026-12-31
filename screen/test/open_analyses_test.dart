import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart';
import 'package:porelo_planning/src/plans/open_analyses.dart';

import 'support/analysis_support.dart';
import 'support/http_planner.dart';

Analysis _told(String id, String? standing) => analysisOf(
  analysis: id,
  stories: const ['ST1'],
  chat: 'analysis-$id',
  state: standing == null ? AnalysisState.ended : AnalysisState.running,
  standing: standing,
  bound: 1,
  release: const AnalysisRelease(
    stock: 'planner/analysis/a',
    tasksWanted: 1,
    releaseRepositories: [],
    wholeProject: false,
    until: '2026-12-21T23:00:00Z',
  ),
);

OpenAnalysis _listed(String id, {String standing = AnalysisStanding.running, String? plan}) =>
    OpenAnalysis(analysis: id, stories: const ['ST1'], standing: standing, tasks: const [], plan: plan);

void main() {
  late OpenAnalyses open;
  setUp(() => open = OpenAnalyses());

  List<(String, String)> held() => [for (final each in open.of('demo')) (each.analysis, each.standing)];

  // Harm: a list read before an analysis was accepted brings it back, and the person opens one that is over.
  test('a list older than what was told brings no ended analysis back and takes no new one away', () {
    open.told('demo', _told('a1', AnalysisStanding.running));
    final since = open.now;
    open
      ..told('demo', _told('a1', null))
      ..told('demo', _told('a2', AnalysisStanding.question));

    expect(open.listed(rowsWith('demo', [_listed('a1')]), since), isEmpty);
    expect(held(), [('a2', AnalysisStanding.question)]);

    expect(open.listed(rowsWith('demo', [_listed('a2', standing: AnalysisStanding.ready)]), open.now), isEmpty);
    expect(held(), [('a2', AnalysisStanding.ready)], reason: 'a newer list says how it stands');
  });

  // Harm: an analysis whose end was missed while the stream was lost stands for good.
  test('a list newer than what was told takes away what it no longer names', () {
    open
      ..told('demo', _told('a1', AnalysisStanding.running))
      ..told('demo', _told('a2', AnalysisStanding.running));
    expect(open.listed(rowsWith('demo', [_listed('a2')]), open.now), [('demo', 'a1')]);
    expect(held(), [('a2', AnalysisStanding.running)]);
  });

  // Harm: every running analysis vanishes from the menu for as long as the planner cannot read them.
  test('a project whose analyses cannot be read keeps them, and one planned elsewhere loses them', () {
    open.listed(rowsWith('demo', [_listed('a1')]), open.now);
    open.listed(const [ProjectRow(name: 'demo', state: ProjectRowState.opening)], open.now);
    expect(held(), hasLength(1));
    open.listed(const [ProjectRow(name: 'demo', state: ProjectRowState.elsewhere, host: 'build')], open.now);
    expect(held(), isEmpty);
  });

  // Harm: an event of a draft's analysis makes its row lead to the board, where its plan is not found.
  test('what is told keeps the plan and the place the list gave', () {
    open.listed(rowsWith('demo', [_listed('a1', plan: 'd1'), _listed('a2')]), open.now);
    open.told('demo', _told('a1', AnalysisStanding.ready));
    expect(held().map((each) => each.$1), ['a1', 'a2']);
    expect(open.of('demo').first.plan, 'd1');
  });

  // Harm: the row of a draft's analysis leads to the board, where its plan is not found, until the next list.
  test('the plan the list names is taken though an event told the analysis while the list was read', () {
    final since = open.now;
    open.told('demo', _told('a1', AnalysisStanding.question));
    open.listed(rowsWith('demo', [_listed('a1', plan: 'd1')]), since);
    expect(open.of('demo').single.plan, 'd1');
    expect(held(), [('a1', AnalysisStanding.question)], reason: 'what was told later stands');
  });

  // Harm: a question whose event was lost with the stream stays hidden behind the one the person put away.
  test('each list reads an analysis with a question again, so a question no event told is known', () async {
    HttpOverrides.global = null;
    final (planner, sources) = await startedSources();
    addTearDown(sources.close);
    final served =
        jsonDecode(File('test/served/analysis/running.json').readAsStringSync().trim()) as Map<String, dynamic>;
    final id = served['analysis'] as String;
    final first = (served['questions'] as List<dynamic>).single as Map<String, dynamic>;
    served['standing'] = AnalysisStanding.question;
    var status = 200;
    planner.routes['GET /projects/demo/analyses/$id'] = () => HttpReply(status, jsonEncode(served));
    final analyses = sources.planner.analyses;
    Future<Set<String>?> asked() async {
      await analyses.listing(() async => rowsWith('demo', [_listed(id, standing: AnalysisStanding.question)]));
      await Future<void>.delayed(const Duration(milliseconds: 200));
      return analyses.open.questionsOf('demo', id);
    }

    expect(await asked(), {'alpha/q1'});
    served['questions'] = [
      first,
      {...first, 'key': 'alpha/q2'},
    ];
    status = 503;
    expect(await asked(), {'alpha/q1'}, reason: 'the read failed');
    status = 200;
    expect(await asked(), {'alpha/q1', 'alpha/q2'}, reason: 'the next list reads it again');
  });
}

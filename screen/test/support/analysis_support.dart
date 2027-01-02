import 'package:porelo_contracts_planner/planner.dart';

/// An analysis with the members no page shows filled in, and without a [standing] the one the planner gives a [state]
/// that waits for [waiting].
Analysis analysisOf({
  required String analysis,
  required List<String> stories,
  required String chat,
  required String state,
  String? standing,
  required int bound,
  int usage = 0,
  required AnalysisRelease release,
  int revision = 1,
  String? stoppedBy,
  int? hours,
  List<AnalysisAgent> agents = const [],
  List<AnalysisPoint> points = const [],
  List<AnalysisQuestion> questions = const [],
  List<AnalysisChange> changes = const [],
  List<String> waiting = const [],
  bool endable = false,
  List<AnalysisOverwrite> changed = const [],
  List<String> notAnalyzed = const [],
}) => Analysis(
  analysis: analysis,
  stories: stories,
  chat: chat,
  revision: revision,
  state: state,
  stoppedBy: stoppedBy,
  hours: hours,
  bound: bound,
  usage: usage,
  release: release,
  agents: agents,
  points: points,
  questions: questions,
  between: const [],
  changes: changes,
  waiting: waiting,
  standing:
      standing ??
      switch (state) {
        AnalysisState.accepted || AnalysisState.ended => null,
        AnalysisState.made => AnalysisStanding.notStarted,
        _ => waiting.isEmpty ? AnalysisStanding.ready : AnalysisStanding.running,
      },
  endable: endable,
  changed: changed,
  notAnalyzed: notAnalyzed,
);

/// The planner's list of projects with one, whose open analyses are [analyses].
List<ProjectRow> rowsWith(String project, List<OpenAnalysis> analyses) => [
  ProjectRow(name: project, state: ProjectRowState.open, analyses: analyses),
];

/// The planner's answer [json] with the members no page shows filled in where it leaves them out.
Map<String, Object?> wholeAnalysis(Map<String, Object?> json) => {
  'usage': 0,
  'waiting': const <Object?>[],
  'endable': false,
  'changed': const <Object?>[],
  'notAnalyzed': const <Object?>[],
  ...json,
};

/// [read] with its release ending at [until].
Analysis analysisUntil(Analysis read, DateTime until) => Analysis.fromJson({
  ...read.toJson(),
  'release': {...read.release.toJson(), 'until': until.toIso8601String()},
});

/// An agent with the members no page shows filled in: a lane's, or a whole-set [reviewer].
AnalysisAgent analysisAgent({
  required String name,
  required String live,
  required int resultRevision,
  bool reviewer = false,
  List<String> repositories = const [],
  AnalysisTask? task,
  List<String> refused = const [],
  bool? weaker,
  String? runtime,
  List<String>? lacks,
}) => AnalysisAgent(
  name: name,
  kind: reviewer ? AnalysisAgentKind.reviewer : AnalysisAgentKind.lane,
  repositories: repositories,
  wholeProject: reviewer,
  role: reviewer ? 'reviewer' : 'analyst',
  model: 'opus',
  task: task,
  live: live,
  results: resultRevision == 0 ? 0 : 1,
  resultRevision: resultRevision,
  refused: refused,
  weaker: weaker,
  runtime: runtime,
  lacks: lacks,
);

/// A point whose id in its agent's result is its key.
AnalysisPoint analysisPoint({
  required String key,
  required String agent,
  required String kind,
  required String standing,
  AnalysisTask? task,
  String? issue,
  List<String>? issues,
  String? plan,
  String? size,
  int? estimate,
  String? findingKind,
  bool? blocks,
  String? text,
}) => AnalysisPoint(
  key: key,
  id: key,
  agent: agent,
  task: task,
  kind: kind,
  standing: standing,
  issue: issue,
  issues: issues,
  plan: plan,
  size: size,
  estimate: estimate,
  findingKind: findingKind,
  blocks: blocks,
  text: text,
);

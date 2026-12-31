import 'package:porelo_contracts_planner/planner.dart';

/// What the screen reads of an analysis beyond its members.
extension AnalysisModelView on Analysis {
  /// Whether it takes nothing more of the person: it ended, or stands in a state this screen does not know.
  bool get over => switch (state) {
    AnalysisState.made || AnalysisState.running || AnalysisState.stopped || AnalysisState.accepted => false,
    _ => true,
  };

  /// The points still to decide.
  int get toDecide => points.where((point) => point.toDecide).length;

  /// The points not decided yet that its acceptance takes along: never a blocking finding, which only its rejection or
  /// the answer to its question lifts.
  List<AnalysisPoint> get undecided => [
    for (final point in points)
      if (point.toDecide && !(point.kind == AnalysisPointKind.finding && (point.blocks ?? false))) point,
  ];

  /// The open questions to the person.
  int get questionsOpen => questions.where((question) => question.open).length;

  /// The agents in the order the view lists them: per repository, then the whole-set reviewers.
  List<AnalysisAgent> get lanes => agents.where((agent) => agent.kind != AnalysisAgentKind.reviewer).toList();

  /// The whole-set reviewers.
  List<AnalysisAgent> get reviewers => agents.where((agent) => agent.kind == AnalysisAgentKind.reviewer).toList();
}

/// How an open analysis stands.
enum AnalysisStanding {
  /// Its agents are not started.
  notStarted,

  /// Its agents work, and nothing of it waits for the person.
  running,

  /// It waits for an answer of the person.
  question,

  /// Nothing holds its acceptance.
  ready,

  /// A bound stopped it before it was ready.
  stopped,
}

/// How the open [analysis] stands, the one place the screen works it out.
AnalysisStanding analysisStandingOf(Analysis analysis) {
  if (analysis.state == AnalysisState.made) return AnalysisStanding.notStarted;
  if (analysis.waiting.isEmpty) return AnalysisStanding.ready;
  if (analysis.state == AnalysisState.stopped) return AnalysisStanding.stopped;
  return analysis.questionsOpen > 0 ? AnalysisStanding.question : AnalysisStanding.running;
}

/// The analysis of [story] among [analyses] that is neither accepted nor ended, the one told last where several are;
/// null for none.
Analysis? openAnalysisOf(List<Analysis> analyses, String story) => analyses
    .where(
      (analysis) =>
          analysis.state != AnalysisState.accepted &&
          analysis.state != AnalysisState.ended &&
          analysis.stories.contains(story),
    )
    .lastOrNull;

/// What the screen reads of a release beyond its members.
extension AnalysisReleaseView on AnalysisRelease {
  /// The analysis's end as it will be; a [FormatException] where the planner's text is no time.
  DateTime get untilTime =>
      DateTime.tryParse(until) ??
      (throw FormatException('The planner answered an analysis release with an unreadable until', until));

  /// Throws a [FormatException] where no keys can be released with these values: for no task, or until no time.
  void check() {
    if (tasksWanted < 1) throw FormatException('The planner answered an analysis release of no task', tasksWanted);
    untilTime;
  }
}

/// What the screen reads of a point beyond its members.
extension AnalysisPointView on AnalysisPoint {
  /// Whether the person still has to accept or reject it.
  bool get toDecide => standing == AnalysisPointStanding.open || standing == AnalysisPointStanding.inDiscussion;

  /// Whether this screen knows what it is, so the person can answer it here.
  bool get answerable => switch (kind) {
    AnalysisPointKind.issue || AnalysisPointKind.finding || AnalysisPointKind.proposal => true,
    _ => false,
  };

  /// Whether it holds the acceptance now.
  bool get blocking => kind == AnalysisPointKind.finding && (blocks ?? false) && toDecide;

  /// The issues it names, each once: one for an issue's analysis or a proposal on one issue.
  List<String> get named => {?issue, ...?issues}.toList();
}

/// What the screen reads of a question beyond its members.
extension AnalysisQuestionView on AnalysisQuestion {
  /// Whether it is still open: not answered, discussed or not.
  bool get open => standing != AnalysisQuestionStanding.answered;

  /// Whether the person can answer it here: it is open, in a standing this screen knows.
  bool get answerable => standing == AnalysisQuestionStanding.open || standing == AnalysisQuestionStanding.inDiscussion;
}

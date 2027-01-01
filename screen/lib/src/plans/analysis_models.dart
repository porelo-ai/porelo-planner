import 'package:porelo_contracts_planner/planner.dart';

import '../shared/reading.dart';

/// What the screen reads of an analysis beyond its members.
extension AnalysisModelView on Analysis {
  /// Whether it takes nothing more of the person: it ended, or stands in a state this screen does not know.
  bool get over => switch (state) {
    AnalysisState.made || AnalysisState.running || AnalysisState.stopped || AnalysisState.accepted => false,
    _ => true,
  };

  /// Whether [point] is a blocking finding that the person settled by answering every question that carries it, as the
  /// planner judges it.
  bool settled(AnalysisPoint point) {
    if (point.kind != AnalysisPointKind.finding || !(point.blocks ?? false)) return false;
    final carrying = questions.where((question) => question.agent == point.agent && question.finding == point.id);
    return carrying.isNotEmpty && carrying.every((question) => !question.open);
  }

  /// Whether [point] is still to decide: neither the person's answer to it nor one to its questions settled it.
  bool undecidedYet(AnalysisPoint point) => point.toDecide && !settled(point);

  /// Whether [point] holds the acceptance now.
  bool blocking(AnalysisPoint point) =>
      point.kind == AnalysisPointKind.finding && (point.blocks ?? false) && undecidedYet(point);

  /// The points still to decide.
  int get toDecide => points.where(undecidedYet).length;

  /// The points not decided yet that its acceptance takes along: never a blocking finding, which only its rejection or
  /// the answers to its questions lift.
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

/// How an open analysis stands, a word of [AnalysisStanding], as the screen says it: the short word beside its row in
/// the window's menu, what its story's card says, and why the story's work cannot start meanwhile. A word this screen
/// does not know is shown as it is.
({String row, String card, String hold}) analysisWords(String standing) => switch (standing) {
  AnalysisStanding.running => (row: 'running', card: 'running', hold: 'its analysis is running'),
  AnalysisStanding.question => (
    row: 'question for you',
    card: 'a question for you',
    hold: 'its analysis has a question for you',
  ),
  AnalysisStanding.ready => (
    row: 'ready to accept',
    card: 'ready to be accepted',
    hold: 'its analysis waits for you to accept it',
  ),
  AnalysisStanding.stopped => (row: 'stopped', card: 'stopped', hold: 'its analysis stopped'),
  AnalysisStanding.notStarted => (row: 'not started', card: 'not started', hold: 'its analysis is not started yet'),
  _ => switch (planningShown(standing, multiline: false)) {
    final word => (row: word, card: word, hold: 'its analysis is $word'),
  },
};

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
  /// Whether the person neither accepted nor rejected it.
  bool get toDecide => standing == AnalysisPointStanding.open || standing == AnalysisPointStanding.inDiscussion;

  /// Whether this screen knows what it is, so the person can answer it here.
  bool get answerable => switch (kind) {
    AnalysisPointKind.issue || AnalysisPointKind.finding || AnalysisPointKind.proposal => true,
    _ => false,
  };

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

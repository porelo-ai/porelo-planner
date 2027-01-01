import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue, OpenAnalysis, Story, TaskRefusal;
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../board/board_models.dart';
import '../board/board_place.dart';
import '../board/planning_board.dart';
import '../board/ui/board_places.dart';
import '../shared/client.dart' show PlanningRefusal;
import '../shared/hooks.dart';
import 'analysis_source.dart';
import 'analysis_view.dart';
import 'board_runs.dart';
import 'plan_keys.dart';
import 'work_rule.dart';

/// The analyses of one board's stories, the one place their entries are wired: a story's Analyze or Open analysis, the
/// board's chosen stories, and the page of one analysis, over the planner's [source].
class AnalysisEntry implements BoardAnalyses {
  /// The analyses of [board]'s project from [source]; [host] is the window its pages stand in, [keys] its certify and
  /// [provider] the planner's name, as the window opens its chats. [start] opens Start work of a story toward a state.
  AnalysisEntry(this.board, this.source, {required this.host, required this.keys, required this.provider, this.start}) {
    source.open.addListener(board.placesChanged);
  }

  /// The board whose stories are analyzed.
  final ProjectBoard board;

  /// The planner's analyses.
  final AnalysisSource source;

  /// The window the pages stand in.
  final PlanningHost host;

  /// The window's certify with the machine of each project; null where the window certifies nothing.
  final PlanKeys? keys;

  /// The planner's name, as the window opens its chats.
  final String provider;

  /// Opens Start work of a story toward a state; null where the page starts none.
  final Future<void> Function(BuildContext context, Story story, planner.State state)? start;

  /// Stops following the project's analyses.
  void dispose() => source.open.removeListener(board.placesChanged);

  /// The one the story's run waits for, so it is the one Start work names and Stop work ends; without such a run the
  /// one its card shows.
  @override
  String? openOf(String story) {
    final held = board.stories.where((each) => each.id == story).firstOrNull;
    return ((held == null ? null : board.runs.analysisOf(held)) ?? shownOf(story))?.analysis;
  }

  /// The open analysis the card of [story] shows, or null for none.
  OpenAnalysis? shownOf(String story) => source.open.covering(board.project, story);

  @override
  String? get unavailable => board.snapshot == null ? board.waitingWords : null;

  @override
  Future<void> analyze(List<String> stories) async {
    final seen = <String, String>{for (final story in stories) ...board.seenOfStory(story)};
    final made = await source.makeAnalysis(board.project, stories, seen);
    open(made.analysis);
  }

  @override
  Future<void> analyzeStory(BuildContext context, String story) async {
    final held = board.stories.where((each) => each.id == story).firstOrNull;
    // A run moves a story's issues, and one without any has none to move: its analysis finds them.
    if (held != null && held.issuesWhole && held.issues.isEmpty) return analyze([story]);
    final state = held == null ? null : board.state(board.runs.rules?.analysisFrom(held.state)?.state ?? '');
    final start = this.start;
    if (held == null || state == null || start == null) return analyze([story]);
    if (board.runs.startUnavailable(held) case final why?) {
      throw PlanningRefusal('StartUnavailable', const {}, 'It cannot be analyzed now: $why.');
    }
    await start(context, held, state);
  }

  /// Opens the page of [analysis], made for this project on the planner named [machine], over the story shown now.
  void openOn(String? machine, String analysis) {
    final place = host.place;
    if (place is BoardPlace) {
      return host.go(
        BoardPlace(
          project: board.project,
          source: machine,
          story: place.story,
          issue: place.issue,
          filter: place.filter,
        ).analyzing(analysis),
      );
    }
    if (host case final PlanningAnalyses pages) {
      return pages.openAnalysis(project: board.project, source: machine, analysis: analysis);
    }
    host.go(BoardPlace(project: board.project, source: machine).analyzing(analysis));
  }

  // The place shown may name no project and no planner, as the window's menu opens the board, or a planner whose board
  // another one's replaced: the analysis is always opened at its own board's.
  @override
  void open(String analysis) {
    final plan = source.open.of(board.project).where((each) => each.analysis == analysis).firstOrNull?.plan;
    // A plan's draft's stands at its plan, on other pages than the board's.
    if (host case final PlanningAnalyses pages when plan != null) {
      return pages.openAnalysis(project: board.project, source: provider, analysis: analysis, plan: plan);
    }
    openOn(provider, analysis);
  }

  @override
  Widget page(BuildContext context, String analysis, {String? planTitle, VoidCallback? onViewWholePlan}) {
    final keys = this.keys;
    return AnalysisView(
      key: ValueKey((board.project, analysis)),
      source: source,
      project: board.project,
      analysis: analysis,
      board: _Board(board),
      machine: (keys == null ? null : keys.machineOf(board.runs.planner, board.project)) ?? '',
      provider: provider,
      window: host,
      certifier: keys?.certifier,
      starts: board.runs.analysisStarts,
      plan: planTitle == null || onViewWholePlan == null
          ? null
          : AnalysisPlan(title: planTitle, onViewWhole: onViewWholePlan),
    );
  }
}

/// What the analysis page reads of the board.
class _Board implements AnalysisBoard {
  const _Board(this.board);

  final ProjectBoard board;

  @override
  String? storyTitle(String story) => board.stories.where((each) => each.id == story).firstOrNull?.title;

  @override
  String storyName(String story) => board.snapshot?.storyNames[story] ?? story;

  @override
  List<String> issuesOf(String story) => [
    for (final issue in board.stories.where((each) => each.id == story).firstOrNull?.issues ?? const <Issue>[])
      issue.id,
  ];

  @override
  String? issueTitle(String issue) =>
      board.stories.expand((story) => story.issues).where((each) => each.id == issue).firstOrNull?.title;

  @override
  bool inAnalysis(String issue) {
    final held = board.stories.expand((story) => story.issues).where((each) => each.id == issue).firstOrNull;
    return board.runs.rules?.of(held?.state)?.analyzes ?? false;
  }

  @override
  String refusedStartWords(TaskRefusal refusal) => board.runs.refusedStartWords(refusal);
}

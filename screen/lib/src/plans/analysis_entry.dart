import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Analysis, AnalysisState, Issue, TaskRefusal;

import '../board/board_place.dart';
import '../board/planning_board.dart';
import '../board/ui/board_places.dart';
import '../shared/hooks.dart';
import 'analysis_source.dart';
import 'analysis_view.dart';
import 'board_runs.dart';
import 'plan_keys.dart';

/// The analyses of one board's stories, the one place their entries are wired: a story's Analyze or Open analysis, the
/// board's chosen stories, and the page of one analysis, over the planner's [source].
class AnalysisEntry implements BoardAnalyses {
  /// The analyses of [board]'s project from [source]; [host] is the window its pages stand in, [keys] its certify and
  /// [provider] the planner's name, as the window opens its chats.
  AnalysisEntry(this.board, this.source, {required this.host, required this.keys, required this.provider}) {
    _list = source.analysesOf(board.project)..addListener(board.placesChanged);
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

  late final ValueListenable<List<Analysis>> _list;

  /// Stops following the project's analyses.
  void dispose() => _list.removeListener(board.placesChanged);

  @override
  String? openOf(String story) => _list.value
      .where(
        (analysis) =>
            analysis.state != AnalysisState.accepted &&
            analysis.state != AnalysisState.ended &&
            analysis.stories.contains(story),
      )
      .lastOrNull
      ?.analysis;

  @override
  String? get unavailable => board.snapshot == null ? board.waitingWords : null;

  @override
  Future<void> analyze(List<String> stories) async {
    final seen = <String, String>{for (final story in stories) ...board.seenOfStory(story)};
    final made = await source.makeAnalysis(board.project, stories, seen);
    open(made.analysis);
  }

  @override
  void open(String analysis) {
    final place = host.place;
    host.go(place is BoardPlace ? place.analyzing(analysis) : BoardPlace(project: board.project).analyzing(analysis));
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
  String refusedStartWords(TaskRefusal refusal) => board.runs.refusedStartWords(refusal);
}

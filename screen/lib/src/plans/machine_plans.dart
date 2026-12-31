import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show AnalysisNeed, AnalysisStanding, OpenAnalysis, PlanOverBound, ProjectWorkNeed;

import '../board/board_client.dart';
import '../board/planning_board.dart';
import '../shared/hooks.dart';
import 'analysis_source.dart';
import 'board_runs.dart';
import 'open_analyses.dart';
import 'plan_keys.dart';
import 'plan_read.dart';
import 'planner_source.dart';
import 'planning_client.dart';
import 'plans_read.dart';
import 'project_work.dart';
import 'run_places.dart';
import 'start_hooks.dart';
import 'story_work.dart';

/// The runs and the plans of one machine beside its boards: each board's runs, the running work of each project, every
/// plan of the machine, and what of them needs the person.
/// A running plan that asks the person once, for the whole plan: its issues wait for a key, or it reached a usage
/// bound of its own.
class PlanAsking {
  /// Names [plan] with what asks.
  const PlanAsking(this.plan, {this.stock, this.overBound});

  /// The plan's id.
  final String plan;

  /// Its stock, where its issues wait for a key.
  final PlanRunKeys? stock;

  /// The bounds it reached, where it starts nothing more for them.
  final PlanOverBound? overBound;
}

class MachinePlans extends ChangeNotifier {
  /// Makes the boards of [client]'s providers, each with the runs its planner keeps; with [agents] each can order work
  /// from its Needs you rows, on every board of the same project, through [wizards] when the window has them, and
  /// [press] does the window's part of a start the person pressed.
  ///
  /// With [seen], the rows the person marked seen leave [needsYou] and each board's cards, following its changes.
  /// With [taskChanges], each board can open its tasks before any planning screen was shown. With [refusedStarts], a
  /// start Porelo refused is said in the window's words.
  MachinePlans(
    this.client, {
    PlanningPress? press,
    PlanningAgents? agents,
    PlanningWizards? wizards,
    MachineStarts? Function(PlannerSource source, String project)? starts,
    this.refusedStarts,
    this.keys,
    this.seen,
    this.taskChanges,
    BoardPreferences Function(String project)? preferencesOf,
    bool watching = true,
  }) {
    if (agents != null) {
      startHooks = PlanningStartHooks(
        press: press,
        agents: agents,
        machines: (board) => boards.machinesOf(board),
        unavailableMachines: (board) => boards.unavailableMachinesOf(board),
        wizards: wizards,
        starts: starts,
      );
    }
    boards = MachineBoards(client, bind: _bind, preferencesOf: preferencesOf, watching: watching);
    boards.addListener(_boardsChanged);
    // After the boards, which take the new providers first.
    client.addListener(_listed);
    seen?.addListener(_seenChanged);
    plans.addListener(_changed);
    _boardsChanged();
    _listed();
  }

  /// The providers of planning and what the window tells them.
  final PlanningClient client;

  /// The boards whose stories the runs work.
  late final MachineBoards boards;

  /// Every plan of this machine, read through the first of its sources that reads plans; read when asked, never by
  /// itself.
  late final plans = PlanningPlans(
    () => client.providers.map((provider) => provider.planner).whereType<PlannerSource>().firstOrNull,
  );

  /// The machine [plans] are read from, as the window's connection names it; empty where none is reached.
  String get plansProvider =>
      client.providers
          .where((provider) => provider.planner != null && provider.planner is! NoPlanner)
          .firstOrNull
          ?.name ??
      '';

  /// What the person marked seen in Needs you, kept by the window; null when the window keeps no marks.
  final PlanningSeen? seen;

  /// What a start from a Needs you row asks of the window, handed to each board; null without it.
  PlanningStartHooks? startHooks;

  /// How the window words a start Porelo refused, handed to each board; null without it.
  final PlanningRefusedStarts? refusedStarts;

  /// Where the keys of the plans are certified, handed to each board; null without it.
  final PlanKeys? keys;

  /// The window's task changes, which open a story's tasks, handed to each board; null without them.
  final PlanningTaskChanges? taskChanges;

  final _works = <ProjectBoard, ProjectWork>{};

  /// What fills each board's places, for each window's side its pages stand in.
  final _places = <(ProjectBoard, PlanningHost), RunPlaces>{};

  /// The `needsYou` and `atWork` each board's project was listed with last.
  final _listedCounts = <ProjectBoard, (int?, int?)>{};

  /// The open analyses each board's project was listed with last, each with its standing.
  final _listedAnalyses = <ProjectBoard, Set<(String, String)>>{};
  ProjectBoard? _following;

  /// The open analyses of the shown project's planner, or null where it analyzes no stories.
  OpenAnalyses? _analyses;

  /// The open analyses heard: those of every board's planner, since a further question shows a row put away again.
  Set<OpenAnalyses> _heard = const {};
  bool _disposed = false;

  void _bind(ProjectBoard board, BoardProvider provider) {
    final planner = (provider as PlanningProvider).planner ?? NoPlanner();
    final runs = board.runs;
    final before = _works[board];
    runs
      ..planner = planner
      ..startHooks = startHooks
      ..taskChanges = taskChanges
      ..refusedStarts = refusedStarts
      ..keys = keys
      ..planNamed = ((plan) => _planNamed(board, plan))
      ..rowSeen = (row) => _seenRow(board, row);
    _followAnalyses();
    if (before != null && identical(before.source, planner) && before.project == board.project) return;
    before?.dispose();
    _works[board] = ProjectWork(planner, board.project)..addListener(_changed);
    _followAnalyses();
    if (identical(board, _following)) _works[board]!.followBoard(board);
  }

  void _followAnalyses() {
    OpenAnalyses? of(ProjectBoard? board) => switch (board?.runs.planner) {
      final AnalysesOffered planner => planner.analyses.open,
      _ => null,
    };
    _analyses = of(_following);
    final next = {?_analyses, for (final board in _works.keys) ?of(board)};
    for (final gone in _heard.difference(next)) {
      gone.removeListener(_changed);
    }
    for (final come in next.difference(_heard)) {
      come.addListener(_changed);
    }
    _heard = next;
  }

  /// The name of the plan [id] of [board]'s project, or null where the plans read hold none.
  String? _planNamed(ProjectBoard board, String id) =>
      plans.list?.plans.where((plan) => plan.project == board.project && plan.id == id).firstOrNull?.title;

  /// The running work of [board]'s project: read on each new board while it is shown, else once its listed count
  /// changed.
  ProjectWork? workOf(ProjectBoard board) => _works[board];

  /// What fills the places of [board]'s pages, whose window's parts are [hooks] and which stand under [host].
  RunPlaces placesOf(ProjectBoard board, {required PlanningStartHooks hooks, required PlanningHost host}) {
    final held = _places[(board, host)];
    if (held != null && identical(held.work, _works[board])) return held..hooks = hooks;
    held?.dispose();
    return _places[(board, host)] = RunPlaces(
      board,
      hooks: hooks,
      host: host,
      machine: boards.machineOf(board),
      work: _works[board],
    );
  }

  /// How many items of [board]'s project need the person: for the one shown, the items its Needs-you rows show, those
  /// of its stories and those in no story, each running plan and each analysis that asks once, and its held saves, null while the board
  /// is not live or read whole or its held saves are not read yet; from the planner's list for every other.
  int? needsCount(ProjectBoard board) {
    if (!identical(board, boards.following)) return boards.entryOf(board)?.needsYou;
    if (!board.live || board.snapshot?.complete != true || !board.heldSavesReported) return null;
    if (!board.runs.known && board.runs.planner is! NoPlanner) return null;
    final analyses = analysesAsking(board).where((each) => !analysisSeen(board, each.analysis!)).length;
    return board.runs.needing + plansAsking(board).length + analyses + board.heldSaves.length;
  }

  /// The items of [board]'s project that are a running plan's, one per plan, as its work was read last: a plan whose
  /// issues wait for a key, then a plan that reached a usage bound of its own; none while its work is not read. A plan
  /// that does both is one item with its bound alone, since it starts nothing more while it stands at the bound.
  List<PlanAsking> plansAsking(ProjectBoard board) => switch (_works[board]?.value) {
    ProjectWorkKnown(:final read) => [
      for (final stock in read.stocks)
        if (stock.needsYou && !read.overBound.any((over) => over.plan == stock.run))
          PlanAsking(stock.run, stock: stock),
      for (final over in read.overBound) PlanAsking(over.plan, overBound: over),
    ],
    _ => const [],
  };

  /// The analyses of [board]'s project that ask the person, one item each, whatever number of issues they analyze: in
  /// the shown project the open ones, in every other project those its work named when it was read last. None asks while a start of this window still brings its agents up.
  List<ProjectWorkNeed> analysesAsking(ProjectBoard board) {
    final read = switch (_works[board]?.value) {
      ProjectWorkKnown(:final read) => read.needsYou,
      _ => const <ProjectWorkNeed>[],
    };
    final starts = board.runs.analysisStarts;
    final open = identical(board, _following) ? _analyses : null;
    if (open == null) {
      return [
        for (final need in read)
          if (need.analysis case final asks? when !starts.underWay(asks.analysis)) need,
      ];
    }
    return [
      for (final each in open.of(board.project))
        if (each.standing != AnalysisStanding.running && !starts.underWay(each.analysis))
          ProjectWorkNeed(
            analysis: AnalysisNeed(analysis: each.analysis, stories: each.stories, standing: each.standing),
            since:
                read
                    .where(
                      (need) => need.analysis?.analysis == each.analysis && need.analysis?.standing == each.standing,
                    )
                    .firstOrNull
                    ?.since ??
                '',
          ),
    ];
  }

  /// The marks of the row of an analysis put away: one for each question the person has yet to answer, so a later one
  /// shows the row again, and one for any other standing. Null where the questions are not known.
  List<PlanningPutAway>? marksOfAnalysis(ProjectBoard board, AnalysisNeed need) {
    PlanningPutAway mark(String question) => PlanningPutAway(
      machine: boards.machineOf(board),
      project: board.project,
      issue: issueOfAnalysis(need.analysis),
      reason: need.standing,
      state: question,
    );
    if (need.standing != AnalysisStanding.question) return [mark('')];
    final open = switch (board.runs.planner) {
      final AnalysesOffered planner => planner.analyses.open.questionsOf(board.project, need.analysis),
      _ => null,
    };
    return open == null || open.isEmpty ? null : [for (final question in open) mark(question)];
  }

  /// What the marks of an analysis's row name in place of an issue.
  static String issueOfAnalysis(String analysis) => 'analysis $analysis';

  /// Whether the window marked everything [need] asks for seen; false where its questions are not known.
  bool analysisSeen(ProjectBoard board, AnalysisNeed need) =>
      marksOfAnalysis(board, need)?.every((mark) => seen?.putAwaySeen(mark) ?? false) ?? false;

  /// The marks that put the row of [need] away now. Where its questions are not known the analysis is read first; null
  /// where that fails, so the row stays.
  Future<List<PlanningPutAway>?> marksToPutAway(ProjectBoard board, AnalysisNeed need) async {
    if (marksOfAnalysis(board, need) case final marks?) return marks;
    if (board.runs.planner case final AnalysesOffered planner) {
      try {
        await planner.analyses.readAnalysis(board.project, need.analysis);
      } on Object {
        return null;
      }
    }
    return marksOfAnalysis(board, need);
  }

  /// The plan whose draft the open [analysis] of [board]'s project analyzes; null for one of loose stories.
  String? planOfAnalysis(ProjectBoard board, String analysis) => switch (board.runs.planner) {
    final AnalysesOffered planner =>
      planner.analyses.open.of(board.project).where((each) => each.analysis == analysis).firstOrNull?.plan,
    _ => null,
  };

  /// The runs at work over every project, one planning provider each: the shown board's own count, and each other
  /// project's `atWork` from its planner's list; unknown while any of them is.
  int? get workingCount {
    var count = 0;
    if (boards.sources.isEmpty || boards.projects.isEmpty) return null;
    for (final project in boards.projects) {
      final board = boards.boardOf(project);
      final working = board == null
          ? null
          : identical(board, boards.following)
          ? board.runs.workingCount
          : boards.entryOf(board)?.atWork;
      if (working == null) return null;
      count += working;
    }
    return count;
  }

  /// Ended story runs and stopped readings of the shown board that need a person, without the rows the window marks
  /// seen in [seen]; the projects not shown give theirs through their [workOf].
  List<PlanningNeedsYou> get needsYou => [
    if (boards.following case final board?)
      for (final row in board.runs.attention)
        if (!_seenRow(board, row)) _needsYou(board, row),
  ];

  /// The issues of the shown board a plan's deputy answered, without the rows the window marks seen in [seen] and
  /// without an issue that waits for the person all the same; each keeps the name its row had while it waited.
  List<PlanningNeedsYou> get answered {
    final board = boards.following;
    if (board == null) return const [];
    final waiting = {for (final row in board.runs.attention) ?row.issue?.id};
    return [
      for (final row in board.runs.answered)
        if (!waiting.contains(row.issue!.id) && !_seenRow(board, row)) _needsYou(board, row),
    ];
  }

  PlanningNeedsYou _needsYou(ProjectBoard board, PlanningAttention row) => PlanningNeedsYou(
    row.issue == null
        ? 'story ended ${boards.machineOf(board)}/${board.project}/${row.story.id}'
        : 'reading ${boards.machineOf(board)}/${board.project}/${row.issue!.id}',
    boards.machineOf(board),
    row,
  );

  /// Whether the work of [board], a project not shown, is still to be read for its listed `needsYou`, so what an
  /// earlier read said of its items is not over yet.
  bool workBehind(ProjectBoard board) =>
      !identical(board, boards.following) &&
      (_listedCounts[board]?.$1 != boards.entryOf(board)?.needsYou || _works[board]?.reading == true);

  /// Whether the window marked [row] of [board] seen.
  bool _seenRow(ProjectBoard board, PlanningAttention row) {
    final machine = boards.machineOf(board);
    if (row.endOn(machine) case final end?) return seen?.endSeen(end) ?? false;
    if (row.putAwayOn(machine) case final kept?) return seen?.putAwaySeen(kept) ?? false;
    return false;
  }

  void _boardsChanged() {
    if (_disposed) return;
    final sources = boards.sources;
    for (final gone in [..._works.keys.where((board) => !sources.contains(board))]) {
      _works.remove(gone)?.dispose();
      _listedCounts.remove(gone);
      _listedAnalyses.remove(gone);
      _places.removeWhere((key, places) {
        if (!identical(key.$1, gone)) return false;
        places.dispose();
        return true;
      });
    }
    final next = boards.following;
    if (!identical(next, _following)) {
      _following = next;
      for (final MapEntry(key: board, value: work) in _works.entries) {
        work.followBoard(identical(board, next) ? board : null);
      }
    }
    _followAnalyses();
    _changed();
  }

  /// A project not shown has its work read only when a listed count changed, never on each list: its items when
  /// `needsYou` changed, to none too, since a plan's deputy may have answered the last one, its runs and tasks when
  /// `atWork` changed while known, and all of it when its open analyses or how one stands changed. One first listed
  /// with none is not read.
  void _listed() {
    if (_disposed) return;
    for (final board in boards.sources) {
      final entry = boards.entryOf(board);
      final (needs, runs) = (entry?.needsYou, entry?.atWork);
      final before = _listedCounts[board];
      _listedCounts[board] = (needs, runs);
      // A row that names none could not read them, which changes nothing.
      final open = {for (final each in entry?.analyses ?? const <OpenAnalysis>[]) (each.analysis, each.standing)};
      final openBefore = _listedAnalyses[board];
      if (entry?.analyses != null) _listedAnalyses[board] = open;
      if (identical(board, boards.following)) continue;
      final openChanged = entry?.analyses != null && !setEquals(open, openBefore ?? const {});
      final needsChanged = needs != null && needs != before?.$1 && (needs > 0 || before?.$1 != null);
      final runsChanged = runs != null && runs != before?.$2 && (before?.$2 != null || runs > 0);
      if (needsChanged || runsChanged || openChanged) _works[board]?.renew();
    }
  }

  /// A card says nothing of a row marked seen, so the board shown is told of it too.
  void _seenChanged() {
    _following?.placesChanged();
    _changed();
  }

  void _changed() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    client.removeListener(_listed);
    seen?.removeListener(_seenChanged);
    for (final each in _heard) {
      each.removeListener(_changed);
    }
    boards
      ..removeListener(_boardsChanged)
      ..dispose();
    for (final work in _works.values) {
      work.dispose();
    }
    _works.clear();
    for (final places in _places.values) {
      places.dispose();
    }
    _places.clear();
    plans
      ..removeListener(_changed)
      ..dispose();
    super.dispose();
  }
}

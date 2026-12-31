import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../board/planning_board.dart';
import '../board/ui/board_places.dart';
import '../board/ui/board_pages.dart';
import '../board/ui/machine_frame.dart';
import '../shared/hooks.dart';
import '../shared/planning_machines.dart';
import 'draft_analysis.dart';
import 'machine_plans.dart';
import 'plan_draft_names.dart';
import 'plan_read.dart';
import 'plan_variants.dart';
import 'plan_view.dart';
import 'plans_page.dart';
import 'plans_place.dart';
import '../shared/ui/kept_under.dart';
import '../shared/ui/style.dart';

/// Every plan of one machine, one plan of a project, the story or issue opened from that plan, that plan's variants, and
/// the analysis of a plan's draft with the draft's page opened from it.
class PlansPages extends StatelessWidget {
  /// Takes the plans the window keeps and where the page stands.
  const PlansPages({
    required this.plans,
    required this.host,
    required this.place,
    required this.placesOf,
    this.pageButton,
    this.pageNote,
    this.sortKept,
    this.keepSort,
    this.draftAnalysis = const NoDraftAnalysis(),
    super.key,
  });

  /// The machine's plans and the boards they plan on, kept by the window while the page is not shown.
  final MachinePlans plans;

  /// Where the page stands, and what the window opens for it.
  final PlanningHost host;

  /// Where the page stands now.
  final PlansPlace place;

  /// What fills the places of an opened story's or issue's page.
  final BoardPlaces Function(ProjectBoard board) placesOf;

  /// The window's own button for the page, such as its help.
  final Widget? pageButton;

  /// The window's own words for the page.
  final Widget? pageNote;

  /// The list's sort kept for the machine shown, by its name; null for the first.
  final String? sortKept;

  /// Keeps the list's sort for the machine shown.
  final void Function(String sort)? keepSort;

  /// What a draft's answer says of its analysis, whose open check opens that analysis here.
  final DraftAnalysis draftAnalysis;

  MachineBoards get _boards => plans.boards;

  // Another project keeps whether one plan is shown, as the window's history keeps it.
  void _select(String project) {
    _boards.select(project);
    final selected = _boards.selected;
    // An analysis and a plan's variants belong to their project: another project shows its plans.
    final view = switch (place.view) {
      PlansView.analysis || PlansView.variants => PlansView.plans,
      final view => view,
    };
    host.go(PlansPlace(project: project, source: selected == null ? null : _boards.sourceOf(selected), view: view));
  }

  /// The analysis's page, or the draft's opened from it, of the place shown with [view].
  PlansPlace _analysisAt(PlansView view) =>
      PlansPlace(project: place.project, source: place.source, view: view, plan: place.plan, analysis: place.analysis);

  /// The draft's name as the machine's plans tell it, `Draft` alone until they do.
  String _draftTitle(BuildContext context, String project, String draft) {
    final list = PlanDraftNames.listOf(context);
    final listed = list?.plans.where((each) => each.project == project && each.id == draft).firstOrNull;
    return list == null || listed == null ? 'Draft' : list.titleOf(listed);
  }

  void _openPlan(String project, String plan) {
    final owner = _boards.sources.where((each) => each.project == project).firstOrNull;
    host.go(
      PlansPlace(
        project: project,
        source: owner == null ? null : _boards.sourceOf(owner),
        view: PlansView.plan,
        plan: plan,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final opened = place.story != null;
    final board = opened || place.analysis != null || place.view == PlansView.variants
        ? _boards.at(place.source, place.project)
        : _boards.selected;
    return PlanDraftNames(
      plans: plans.plans,
      child: MachineFrame(
        boards: _boards,
        host: host,
        board: board,
        needsCount: plans.needsCount,
        select: _select,
        child: _page(board, opened: opened),
      ),
    );
  }

  Widget _page(ProjectBoard? board, {required bool opened}) {
    // The machine's plans stand for every project, so they are shown with or without a board chosen.
    if (place.view == PlansView.plans && !opened) {
      final machine = host is PlanningMachineProjects ? (host as PlanningMachineProjects).machine : null;
      return PlansPage(
        plans: plans.plans,
        host: host,
        provider: plans.plansProvider,
        keys: plans.keys,
        machine: machine == null || machine.isThisComputer ? null : machine.name,
        projects: _boards.projects,
        sortKept: sortKept,
        keepSort: keepSort,
        pageButton: pageButton,
        pageNote: pageNote,
        onOpen: (plan) => _openPlan(plan.project, plan.id),
      );
    }
    if (board == null) {
      return NoBoardPage(
        opened: opened,
        // A plan's variants stand on that plan alone, so without its board the way back leads to the plans.
        onBack: () => host.go(PlansPlace(view: place.view == PlansView.variants ? PlansView.plans : place.view)),
        pageButton: pageButton,
        pageNote: pageNote,
      );
    }
    final analysis = place.analysis;
    final planView = PlanningPlanView(
      key: analysis == null ? ObjectKey(board) : ValueKey(('plans-analysis-plan', board, place.plan)),
      board: board,
      openLink: host.openLink,
      host: host,
      provider: _boards.machinesOf(board)[board] ?? '',
      plan: place.plan,
      onPlansChanged: () => unawaited(plans.plans.read()),
      draftAnalysis: draftAnalysis,
      onOpenVariants: (plan) => host.go(
        PlansPlace(
          project: board.project,
          source: _boards.sourceOf(board),
          view: PlansView.variants,
          plan: plan,
          analysis: analysis,
        ),
      ),
      onOpenAnalysis: (draft, analysis) => host.go(
        PlansPlace(
          project: place.project ?? board.project,
          source: place.source ?? _boards.sourceOf(board),
          view: PlansView.analysis,
          plan: draft,
          analysis: analysis,
        ),
      ),
    );
    return Stack(
      fit: StackFit.expand,
      children: [
        // The analysis stays mounted under the draft's page opened from it, so Back finds its tab and open entries.
        if (analysis != null && place.view != PlansView.plans)
          KeptUnder(
            hidden: opened || place.view != PlansView.analysis,
            child: Builder(builder: (context) => _analysisPage(context, board, analysis)),
          ),
        if (place.view == PlansView.plan)
          KeptUnder(
            hidden: opened,
            child: analysis == null
                ? planView
                : Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Padding(
                        padding: const EdgeInsets.fromLTRB(4, 4, 4, 0),
                        child: TextButton.icon(
                          key: const Key('plans-analysis-back'),
                          onPressed: () => host.go(_analysisAt(PlansView.analysis)),
                          icon: const Icon(Icons.arrow_back),
                          label: const Text('Back to the analysis'),
                        ),
                      ),
                      Expanded(child: planView),
                    ],
                  ),
          ),
        if (place.view == PlansView.variants && !opened)
          if (place.plan case final plan?)
            PlanVariantsPage(
              key: ValueKey(('plans-variants', board, plan)),
              board: board,
              plan: plan,
              host: host,
              provider: _boards.machinesOf(board)[board] ?? '',
              onBack: () => host.go(place.asPlan),
            ),
        if (opened)
          OpenedItem(
            boards: _boards,
            host: host,
            board: board,
            place: place,
            places: placesOf(board),
            pageButton: pageButton,
            pageNote: pageNote,
          ),
      ],
    );
  }

  /// The analysis of the draft [place] names, whose View the whole plan opens the draft's page.
  Widget _analysisPage(BuildContext context, ProjectBoard board, String analysis) {
    final analyses = placesOf(board).analyses;
    final draft = place.plan;
    return ColoredBox(
      color: Theme.of(context).colorScheme.surface,
      child: SingleChildScrollView(
        key: const Key('plans-analysis'),
        padding: const EdgeInsets.all(Space.normal),
        child: switch (analyses) {
          final analyses? => analyses.page(
            context,
            analysis,
            planTitle: draft == null ? null : _draftTitle(context, board.project, draft),
            onViewWholePlan: draft == null ? null : () => host.go(_analysisAt(PlansView.plan)),
          ),
          null => const Text('This planner analyzes no stories.', key: Key('plans-analysis-none')),
        },
      ),
    );
  }
}

import 'dart:async';

import 'package:flutter/material.dart';

import '../board/planning_board.dart';
import '../board/ui/board_places.dart';
import '../board/ui/board_pages.dart';
import '../board/ui/machine_frame.dart';
import '../shared/hooks.dart';
import '../shared/planning_machines.dart';
import 'machine_plans.dart';
import 'plan_view.dart';
import 'plans_page.dart';
import 'plans_place.dart';

/// Every plan of one machine, one plan of a project, and the story or issue opened from that plan.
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

  MachineBoards get _boards => plans.boards;

  // Another project keeps whether one plan is shown, as the window's history keeps it.
  void _select(String project) {
    _boards.select(project);
    final selected = _boards.selected;
    host.go(
      PlansPlace(project: project, source: selected == null ? null : _boards.sourceOf(selected), view: place.view),
    );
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
    final board = opened ? _boards.at(place.source, place.project) : _boards.selected;
    return MachineFrame(
      boards: _boards,
      host: host,
      board: board,
      needsCount: plans.needsCount,
      select: _select,
      child: _page(board, opened: opened),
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
        onBack: () => host.go(PlansPlace(view: place.view)),
        pageButton: pageButton,
        pageNote: pageNote,
      );
    }
    return Stack(
      fit: StackFit.expand,
      children: [
        if (place.view == PlansView.plan)
          Offstage(
            offstage: opened,
            child: PlanningPlanView(
              key: ObjectKey(board),
              board: board,
              openLink: host.openLink,
              host: host,
              provider: _boards.machinesOf(board)[board] ?? '',
              plan: place.plan,
              onPlansChanged: () => unawaited(plans.plans.read()),
            ),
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
}

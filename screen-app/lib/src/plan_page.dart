// The plan page shows the planning block's Plan view of one project without a window.
// ignore_for_file: implementation_imports

import 'dart:io';

import 'package:flutter/material.dart';
import 'package:porelo_planning/src/plans/plan_view.dart';
import 'package:porelo_planning/src/plans/planner_source.dart';
import 'package:porelo_planning/src/board/tracker_source.dart';
import 'package:porelo_planning/src/board/planning_board.dart';

/// The Plan view of [project] over a board of its own on [tracker] and [planner], as the block shows it.
class PlanPage extends StatefulWidget {
  const PlanPage({super.key, required this.tracker, required this.planner, required this.project});

  final TrackerSource tracker;
  final PlannerSource planner;
  final String project;

  @override
  State<PlanPage> createState() => _PlanPageState();
}

class _PlanPageState extends State<PlanPage> {
  late final ProjectBoard board = ProjectBoard(widget.tracker, widget.project, planner: widget.planner);

  @override
  void dispose() {
    board.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: Text('Plan of ${widget.project}')),
    body: Padding(
      padding: const EdgeInsets.all(8),
      child: PlanningPlanView(
        board: board,
        // The stand-in opens a link in the desktop's browser, as the window opens it beside itself.
        openLink: (link) async {
          await Process.run('xdg-open', [link.toString()]);
        },
      ),
    ),
  );
}

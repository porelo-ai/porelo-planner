import 'dart:async';

import 'package:flutter/material.dart';

import '../client.dart';
import '../hooks.dart';
import '../models.dart';
import '../planning_board.dart';
import '../planning_detail.dart';
import '../story_work_order.dart';
import 'planning_issue_view.dart';
import 'planning_start.dart';
import 'planning_story_view.dart';
import 'style.dart';

/// One story's or issue's page on the planning screen, read anew while it is shown.
class PlanningDetailView extends StatefulWidget {
  const PlanningDetailView({
    required this.pageButton,
    required this.pageNote,
    required this.startTask,
    required this.agents,
    required this.wizards,
    required this.machines,
    required this.unavailableMachines,
    required this.onStarted,
    required this.board,
    required this.story,
    required this.issue,
    required this.onBoard,
    required this.onParent,
    required this.onStory,
    required this.onIssue,
    required this.onIssueOf,
    required this.onTask,
    required this.taskUnavailable,
    required this.openLink,
    super.key,
  });
  final PlanningStartTask startTask;
  final PlanningAgents agents;
  final PlanningWizards? wizards;
  final Map<PlanningBoard, String> machines;
  final List<String> unavailableMachines;
  final Future<void> Function(PlanningSource, String, String, List<(PlanningTaskOrder, PlanningTaskStarted)>) onStarted;
  final PlanningBoard board;
  final Future<void> Function(Uri) openLink;
  final String story;
  final String? issue;
  final Widget? pageButton;
  final Widget? pageNote;
  final VoidCallback onBoard, onParent;
  final ValueChanged<String> onStory, onIssue, onTask;
  final void Function(String story, String issue) onIssueOf;
  final String? Function(String) taskUnavailable;

  @override
  State<PlanningDetailView> createState() => _PlanningDetailViewState();
}

class _PlanningDetailViewState extends State<PlanningDetailView> {
  late final detail = PlanningDetail(widget.board, widget.story, widget.issue);

  /// A move of one issue into a working state is its start: the dialog opens for that issue alone.
  void _startIssue(String issue, String to) {
    final story = widget.board.stories.where((story) => story.id == widget.story).firstOrNull;
    final target = widget.board.state(to);
    if (story == null || target == null) return;
    unawaited(
      openPlanningStart(
        context,
        widget.board,
        story,
        target,
        startTask: widget.startTask,
        agents: widget.agents,
        wizards: widget.wizards,
        machines: widget.machines,
        unavailableMachines: widget.unavailableMachines,
        onStarted: widget.onStarted,
        issues: [issue],
      ),
    );
  }

  @override
  void dispose() {
    detail.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: detail,
    builder: (context, _) => SingleChildScrollView(
      key: const Key('planning-detail'),
      padding: const EdgeInsets.all(Space.normal),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Wrap(
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              TextButton(key: const Key('planning-crumb 0'), onPressed: widget.onBoard, child: const Text('Board')),
              if (widget.story.isNotEmpty) ...[
                const Text('›'),
                TextButton(
                  key: const Key('planning-crumb 1'),
                  onPressed: widget.issue == null ? null : widget.onParent,
                  child: Text(planningShown(widget.story, multiline: false)),
                ),
              ],
              if (widget.issue != null) ...[
                const Text('›'),
                // A text button pads its label; the last crumb, plain text, takes the same room.
                Padding(
                  padding: const EdgeInsets.symmetric(horizontal: Space.small),
                  child: Text(planningShown(widget.issue!, multiline: false), key: const Key('planning-crumb 2')),
                ),
              ],
              ?widget.pageButton,
            ],
          ),
          ?widget.pageNote,
          // The issue page names the project in its own header.
          if (widget.issue == null) Text('Project ${widget.board.project} · From ${widget.board.backend.label}'),
          if (detail.loading) ...[
            Text(
              widget.issue == null ? 'Reading the latest details…' : 'Waiting for the planner’s answer.',
              key: const Key('planning-waiting'),
            ),
            if (widget.board.saving) const Text('A change from this window is still being saved.'),
          ],
          if (widget.board.problem case final problem?) Text(problem, key: const Key('planning-watch-error')),
          if (!widget.board.live) const Text('Planning is no longer live. The last answer may be out of date.'),
          if (widget.board.problem != null || !widget.board.live)
            TextButton.icon(
              key: const Key('planning-reload'),
              onPressed: widget.board.reloadHeld ? null : () => unawaited(widget.board.reloadPlanning()),
              icon: const Icon(Icons.refresh),
              label: const Text('Reload planning'),
            ),
          if (widget.board.moveProblem case final problem?)
            Text(
              problem,
              key: const Key('planning-reload-error'),
              style: TextStyle(color: Theme.of(context).colorScheme.error),
            ),
          if (detail.problem case final problem?) ...[
            if (detail.story != null || detail.issues != null || detail.issue != null)
              const Text('Showing the last read details; the latest read failed.'),
            Text(
              problem,
              key: const Key('planning-detail-error'),
              style: TextStyle(color: Theme.of(context).colorScheme.error),
            ),
            TextButton(
              onPressed: detail.saving ? null : () => unawaited(detail.reload()),
              child: const Text('Retry details'),
            ),
          ],
          if (widget.issue == null)
            PlanningStoryView(
              detail: detail,
              onStartIssue: _startIssue,
              onIssue: widget.onIssue,
              onTask: widget.onTask,
              taskUnavailable: widget.taskUnavailable,
              openLink: widget.openLink,
            )
          else
            PlanningIssueView(
              detail: detail,
              onStory: widget.onStory,
              onIssue: widget.onIssue,
              onIssueOf: widget.onIssueOf,
              onTask: widget.onTask,
              taskUnavailable: widget.taskUnavailable,
              openLink: widget.openLink,
            ),
        ],
      ),
    ),
  );
}

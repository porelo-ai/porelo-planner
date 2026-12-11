// The plan page shows the planner's plan without a window.
// ignore_for_file: implementation_imports

import 'dart:io';

import 'package:flutter/material.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/client.dart';
import 'package:porelo_planning/src/planning_board.dart';
import 'package:porelo_planning/src/planning_detail.dart';
import 'package:porelo_planning/src/ui/planning_issue_view.dart';
import 'package:porelo_planning/src/ui/planning_story_view.dart';
import 'package:porelo_planning/src/plan/plan_gantt.dart';
import 'package:porelo_planning/src/plan/plan_pick.dart';
import 'package:porelo_planning/src/plan/plan_read.dart';

/// The plan of one project of a source that reads plans, drawn as a Gantt chart; Read again reads it anew.
class PlanPage extends StatefulWidget {
  const PlanPage({super.key, required this.source, required this.project});

  final PlanningPlan source;
  final String project;

  @override
  State<PlanPage> createState() => _PlanPageState();
}

class _PlanPageState extends State<PlanPage> {
  late Future<PlanRead> read = widget.source.readPlan(widget.project);

  /// The plan's revision after the last rename since it was read, which the next rename sends as seen.
  int? _renamedAt;

  /// The group a click opened, shown at the right until closed.
  PlanPlaced? opened;

  /// The opened issue's panel: its width, dragged at its left edge, and whether it fills the page.
  double panelWidth = 560;
  bool panelWhole = false;

  // The plan's issues are the stand-in board's own, so the board's own issue and story views show them; a sub-issue
  // placed as a step of its issue is a sub-issue there, naming its parent.
  PlanningBoard? _board;
  PlanningDetail? _detail;

  /// Where the panel stands: a story, or an issue of it; [_parentOf] names a sub-issue's parent issue.
  String? _story;
  String? _issue;
  final Map<String, String> _parentOf = {};
  final Map<String, String> _storyTitles = {};

  PlanningBoard _boardFor(PlanRead plan) => _board ??= PlanningBoard(_issueSource(plan), widget.project);

  MockPlanningSource _issueSource(PlanRead plan) {
    final source = MockPlanningSource('plan');
    final board = mockPlanningBoard();
    for (final story in (board['stories'] as List).cast<Map<String, dynamic>>()) {
      _storyTitles[story['id'] as String] = story['title'] as String? ?? '';
      for (final issue in ((story['issues'] as List?) ?? const []).cast<Map<String, dynamic>>()) {
        if (issue['parent'] case final String parent) _parentOf[issue['id'] as String] = parent;
      }
    }
    for (final story in plan.stories) {
      if (story.title case final title?) _storyTitles[story.story] = title;
    }
    source.boards[widget.project] = board;
    return source;
  }

  /// The stand-in board's stories with issues, as the stories that can join the plan.
  static final List<PlanCandidateStory> _candidates = [
    for (final story in (mockPlanningBoard()['stories'] as List).cast<Map<String, dynamic>>())
      if ((story['issues'] as List?)?.isNotEmpty ?? false)
        PlanCandidateStory(
          id: story['id'] as String,
          title: story['title'] as String? ?? '',
          link: Uri.tryParse(story['link'] as String? ?? ''),
          issues: [
            for (final issue in (story['issues'] as List).cast<Map<String, dynamic>>())
              PlanCandidateIssue(
                id: issue['id'] as String,
                title: issue['title'] as String? ?? '',
                repository: issue['repository'] as String? ?? 'porelo',
                size: issue['size'] as String?,
                priority: issue['priority'] as String?,
                link: Uri.tryParse(issue['link'] as String? ?? ''),
              ),
          ],
        ),
  ];

  /// The stand-in's analysis: every lane's agent answers after a few seconds, a lane the plan knew keeping its most
  /// sub-agents, a new one allowed one.
  Future<Map<String, int>> _analyze(PlanRead plan, List<String> lanes) async {
    await Future<void>.delayed(const Duration(seconds: 3));
    return {for (final lane in lanes) lane: plan.subAgentsMost[lane] ?? 1};
  }

  /// Renames [plan] on the revision it was read at; a refusal for a changed plan reads the plan again.
  Future<void> _rename(PlanRead plan, String name) async {
    try {
      _renamedAt = (await widget.source.renamePlan(widget.project, name, _renamedAt ?? plan.revision)).revision;
    } on PlanningRefusal catch (refusal) {
      if (refusal.name == 'PlanChanged' && mounted) {
        setState(() {
          _renamedAt = null;
          read = widget.source.readPlan(widget.project);
        });
      }
      rethrow;
    }
  }

  /// Opens a bar's issue, or its sub-issue where the bar is a sub-issue's step: a group names its issue last.
  void _open(PlanPlaced placed, PlanRead plan) {
    _boardFor(plan);
    setState(() => opened = placed);
    _go(placed.story, placed.group.contains(':') ? placed.group.split(':').last : null);
  }

  /// Shows [story], or [issue] of it, in the panel.
  void _go(String story, String? issue) {
    final board = _board;
    if (board == null) return;
    _detail?.dispose();
    setState(() {
      _story = story;
      _issue = issue;
      _detail = PlanningDetail(board, story, issue);
    });
  }

  void _close() {
    _detail?.dispose();
    setState(() {
      opened = null;
      _detail = null;
      _story = null;
      _issue = null;
      panelWhole = false;
    });
  }

  @override
  void dispose() {
    _detail?.dispose();
    _board?.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(
      title: Text('Plan of ${widget.project}'),
      actions: [
        TextButton(
          key: const Key('app-plan-read'),
          onPressed: () => setState(() {
            _renamedAt = null;
            read = widget.source.readPlan(widget.project);
          }),
          child: const Text('Read again'),
        ),
        // Clear of the debug build's banner in the corner.
        const SizedBox(width: 48),
      ],
    ),
    body: FutureBuilder<PlanRead>(
      future: read,
      builder: (context, answer) => switch (answer) {
        // The opened issue lies over the chart at the right, so the chart keeps its width and scale.
        AsyncSnapshot(hasData: true, :final data?) => LayoutBuilder(
          builder: (context, box) => Stack(
            children: [
              Positioned.fill(
                child: Padding(
                  padding: const EdgeInsets.all(8),
                  child: PlanGantt(
                    plan: data,
                    now: DateTime.now().toUtc(),
                    onOpen: (placed) => _open(placed, data),
                    candidates: _candidates,
                    onAnalyze: (lanes) => _analyze(data, lanes),
                    // A rename on a plan changed since it was read reads it again; the chart says why it was refused.
                    onRename: (name) => _rename(data, name),
                    // The stand-in opens a link in the desktop's browser, as the window opens it beside itself.
                    onLink: (link) async {
                      await Process.run('xdg-open', [link.toString()]);
                    },
                  ),
                ),
              ),
              if (opened case final placed?)
                Positioned(
                  top: 0,
                  bottom: 0,
                  right: 0,
                  width: panelWhole ? box.maxWidth : panelWidth.clamp(320.0, box.maxWidth - 80).toDouble(),
                  child: _opened(context, placed, box.maxWidth),
                ),
            ],
          ),
        ),
        AsyncSnapshot(:final error?) => Center(
          child: Text(error is PlanningRefusal ? '${error.name}: ${error.description}' : '$error'),
        ),
        _ => const Center(child: CircularProgressIndicator()),
      },
    ),
  );

  static Future<void> _openLink(Uri link) async {
    await Process.run('xdg-open', [link.toString()]);
  }

  /// The way to what the panel shows: its story, a sub-issue's parent issue, and itself, each before the last a
  /// button that goes there.
  Widget _crumbs(ThemeData theme) {
    final story = _story;
    if (story == null) return Text(opened?.title ?? '', style: theme.textTheme.titleMedium);
    final issue = _issue;
    final parent = issue == null ? null : _parentOf[issue];
    final storyWords = [story, ?_storyTitles[story]].join(' ');
    String short(String id) => id.startsWith('porelo-') ? id.substring('porelo-'.length) : id;
    Widget crumb(String key, String words, VoidCallback? go) => go == null
        ? Padding(
            padding: const EdgeInsets.symmetric(horizontal: 8),
            child: Text(words, key: Key(key), style: theme.textTheme.titleSmall, overflow: TextOverflow.ellipsis),
          )
        : TextButton(
            key: Key(key),
            onPressed: go,
            child: Text(words, overflow: TextOverflow.ellipsis),
          );
    return Wrap(
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        crumb('app-plan-crumb story', storyWords, issue == null ? null : () => _go(story, null)),
        if (parent != null) ...[
          const Text('›'),
          crumb('app-plan-crumb parent', short(parent), () => _go(story, parent)),
        ],
        if (issue != null) ...[const Text('›'), crumb('app-plan-crumb issue', short(issue), null)],
      ],
    );
  }

  Widget _opened(BuildContext context, PlanPlaced placed, double whole) {
    final theme = Theme.of(context);
    final detail = _detail;
    return Material(
      key: const Key('app-plan-opened'),
      elevation: 8,
      color: theme.colorScheme.surface,
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          // The splitter: drag the panel's left edge to make it wider or narrower.
          if (!panelWhole)
            MouseRegion(
              cursor: SystemMouseCursors.resizeColumn,
              child: GestureDetector(
                key: const Key('app-plan-opened-edge'),
                behavior: HitTestBehavior.opaque,
                onHorizontalDragUpdate: (drag) =>
                    setState(() => panelWidth = (panelWidth - drag.delta.dx).clamp(320.0, whole - 80).toDouble()),
                child: Container(
                  width: 8,
                  decoration: BoxDecoration(
                    border: Border(left: BorderSide(color: theme.dividerColor)),
                  ),
                  child: Center(child: Container(width: 3, height: 40, color: theme.colorScheme.outlineVariant)),
                ),
              ),
            ),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(12, 4, 4, 0),
                  child: Row(
                    children: [
                      Expanded(child: _crumbs(theme)),
                      IconButton(
                        key: const Key('app-plan-opened-whole'),
                        tooltip: panelWhole ? 'Back beside the plan' : 'Fill the page',
                        onPressed: () => setState(() => panelWhole = !panelWhole),
                        icon: Icon(panelWhole ? Icons.close_fullscreen : Icons.open_in_full),
                      ),
                      IconButton(
                        key: const Key('app-plan-opened-close'),
                        tooltip: 'Close',
                        onPressed: _close,
                        icon: const Icon(Icons.close),
                      ),
                    ],
                  ),
                ),
                const Divider(height: 1),
                Expanded(
                  child: detail == null
                      ? Padding(padding: const EdgeInsets.all(12), child: PlanPlacedFacts(placed))
                      : ListenableBuilder(
                          listenable: detail,
                          builder: (context, _) => SingleChildScrollView(
                            padding: const EdgeInsets.all(12),
                            child: _issue == null
                                ? PlanningStoryView(
                                    detail: detail,
                                    onIssue: (issue) => _go(_story!, issue),
                                    onTask: (_) {},
                                    taskUnavailable: (_) => 'The plan shows no tasks.',
                                    openLink: _openLink,
                                  )
                                : PlanningIssueView(
                                    detail: detail,
                                    onStory: (story) => _go(story, null),
                                    onIssue: (issue) => _go(_story!, issue),
                                    onIssueOf: _go,
                                    onTask: (_) {},
                                    taskUnavailable: (_) => 'The plan shows no tasks.',
                                    openLink: _openLink,
                                  ),
                          ),
                        ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

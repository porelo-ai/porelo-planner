import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../issue_filter.dart';
import '../board_models.dart';
import '../../shared/reading.dart';
import '../planning_board.dart';
import '../planning_detail.dart';
import '../story_groups.dart';
import '../story_issue_counts.dart';
import '../../plans/board_runs.dart';
import '../../plans/story_work.dart';
import 'actions.dart';
import '../../plans/ui/plan_keys_notice.dart';
import 'planning_correction.dart';
import 'planning_detail_widgets.dart';
import '../../shared/ui/planning_menu.dart';
import 'planning_state_kind.dart';
import 'planning_text.dart';
import 'planning_move_warning.dart';
import '../../plans/ui/story_work_attention.dart';
import '../../shared/ui/style.dart';
import '../tracker_source.dart';

/// The machine's standalone story and separately read issue list.
class BoardStoryView extends StatefulWidget {
  /// Opens issues and tasks on this story's own provider.
  const BoardStoryView({
    required this.detail,
    required this.onIssue,
    required this.onTask,
    required this.taskUnavailable,
    required this.openLink,
    this.onStartIssue,
    super.key,
  });

  /// Opens the start of an issue's work toward a working state; without it no issue's work starts here.
  final void Function(String issue, String to)? onStartIssue;

  /// The retained reads.
  final ItemDetail detail;

  /// Opens an issue row.
  final ValueChanged<String> onIssue;

  /// Opens a reported task.
  final ValueChanged<String> onTask;

  /// Why a task cannot be opened on its own provider.
  final String? Function(String) taskUnavailable;

  /// Opens a web address in the person's browser.
  final Future<void> Function(Uri) openLink;

  @override
  State<BoardStoryView> createState() => _BoardStoryViewState();
}

class _BoardStoryViewState extends State<BoardStoryView> {
  ItemDetail get detail => widget.detail;
  ValueChanged<String> get onIssue => widget.onIssue;
  ValueChanged<String> get onTask => widget.onTask;
  String? Function(String) get taskUnavailable => widget.taskUnavailable;
  Future<void> Function(Uri) get openLink => widget.openLink;
  void Function(String issue, String to)? get onStartIssue => widget.onStartIssue;

  BoardPreferences get _preferences => detail.board.preferences;

  /// This story's search and sort, kept by the project's preferences across leaving the page.
  BoardIssueFilter get _list => _preferences.issueList(detail.storyId);

  late final _search = TextEditingController(text: _list.search);

  @override
  void didUpdateWidget(BoardStoryView old) {
    super.didUpdateWidget(old);
    // Another story, board or project's preferences hold another search.
    if (!identical(old.detail, detail)) _search.text = _list.search;
  }

  @override
  void dispose() {
    _search.dispose();
    super.dispose();
  }

  void _searchFor(String text) => setState(() => _list.search = text);

  void _closeSearch() => setState(() {
    _list.closeSearch();
    _search.clear();
  });

  void _clearSearch() => setState(() {
    _list.search = '';
    _search.clear();
  });

  /// The outer margin of a card on this page, which the header keeps so its row starts and ends where the cards do.
  static EdgeInsets _cardEdges(BuildContext context) =>
      Theme.of(context).cardTheme.margin?.resolve(Directionality.of(context)) ?? const EdgeInsets.all(4);

  @override
  Widget build(BuildContext context) {
    final boardStory = detail.boardStory;
    final story = detail.story?.story ?? boardStory;
    final issues = detail.issues?.issues ?? boardStory?.issues;
    final reported = detail.issues?.reported ?? boardStory?.issuesReported ?? false;
    final supplied = detail.issues?.supplied ?? boardStory?.issuesReported ?? false;
    final shown = issues == null
        ? const <BoardIssue>[]
        : _list.shown(issues, [for (final state in detail.board.states) state.name]);
    final board = detail.board;
    final work = story == null ? null : board.runs.workOf(story);
    // Every issue of the page too, so a blocker a search hides or the board's list lacks still blocks.
    final held = [...?issues, ...board.stories.expand((story) => story.issues), ...board.noStory];
    final groups = groupStoryIssues(issues: shown, board: held, states: board.states, storyWork: work);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (story == null && !detail.loading && detail.storyProblem == null) const Text('Story not reported.'),
        if (story != null)
          // On the cards' line: their outer margin at the sides, and room above it so it does not touch the bar.
          Padding(
            padding: _cardEdges(context).copyWith(top: Space.small, bottom: 0),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Wrap(
                  key: Key('planning-story-head ${story.id}'),
                  spacing: Space.small,
                  runSpacing: Space.small,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    Text(planningShown(story.id)),
                    _priority(story.id, story.priority),
                    Chip(label: Text(planningValue(story.state))),
                    ?planningWarningMark(story.warnings, key: Key('planning-warned ${story.id}')),
                    ?planningCorrectionOffer(
                      board: detail.board,
                      id: story.id,
                      story: true,
                      state: story.state,
                      warnings: story.warnings,
                      link: story.link,
                      openLink: openLink,
                    ),
                    ?planningLabels(story.id, story.labels),
                    BoardLabelsEdit(
                      item: story.id,
                      labels: story.labels,
                      unavailable: detail.labelsSaving
                          ? 'waiting for the planner'
                          : detail.board.labelsUnavailable(story.id, story: true),
                      onSave: (labels) => unawaited(detail.setLabels(story.id, labels, story: true)),
                    ),
                  ],
                ),
                if (detail.labelsProblem case final problem?)
                  Text(
                    problem,
                    key: const Key('planning-labels-problem'),
                    style: TextStyle(color: Theme.of(context).colorScheme.error),
                  ),
                Text(
                  planningValue(story.title),
                  key: Key('planning-story-title ${story.id}'),
                  style: Theme.of(context).textTheme.headlineSmall,
                ),
                Wrap(
                  spacing: Space.small,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    BoardWebLink(link: story.link, label: 'Open story', openLink: openLink),
                    TextButton.icon(
                      key: Key('planning-story-read-anew ${story.id}'),
                      onPressed: detail.board.readAnewUnavailable(story.id) == null
                          ? () => unawaited(detail.board.readAnew(story.id))
                          : null,
                      icon: const Icon(Icons.refresh, size: PlanningStyle.rowIcon),
                      label: Text(detail.board.readingAnew(story.id) ? 'Reading anew…' : 'Read anew'),
                    ),
                  ],
                ),
                _head(context, story, reported ? issues : null, held),
              ],
            ),
          ),
        // A card of its own, on the cards' line.
        if (story != null && detail.story != null) _description(context, story),
        planningSection(context, 'Issues', heading: _issuesHeading(context, issues), [
          if (detail.moveUnavailable case final reason? when !detail.loading && !detail.saving) Text(reason),
          if (detail.moveProblem case final problem?) Text(problem, key: const Key('planning-move-error')),
          if (detail.moveNotice case final notice?) Text(notice, key: const Key('planning-move-notice')),
          BoardMoveWarningPanel(board: detail.board),

          if (issues == null && !detail.loading && detail.issuesProblem == null) const Text('Issues not reported'),
          if (issues != null) ...[
            if (!reported)
              Text(supplied ? 'Issues not reported completely' : 'Issues not reported')
            else if (issues.isEmpty)
              Text('No issues yet.', style: Theme.of(context).textTheme.bodySmall),
            if (issues.isNotEmpty && shown.isEmpty) ...[
              Text(
                'Nothing matches.',
                key: const Key('planning-issues-none-match'),
                style: Theme.of(context).textTheme.bodySmall,
              ),
              Align(
                alignment: Alignment.centerLeft,
                child: TextButton(
                  key: const Key('planning-issue-search-clear'),
                  onPressed: _clearSearch,
                  child: const Text('Clear the filter'),
                ),
              ),
            ] else if (issues.isNotEmpty)
              for (final group in groups) ..._group(context, group),
          ],
        ]),
        if (story != null && detail.story != null)
          planningSection(context, 'Work', [
            if (work == null)
              Text(board.runs.known ? 'Work not reported' : 'Its run is not known')
            else ...[
              Text(switch (work.atWork) {
                true => 'At work',
                false => 'Nobody at work',
                null => 'Work status not reported',
              }),
              if (work.coordinator case final coordinator? when coordinator.trim().isNotEmpty)
                Text('Coordinator: ${planningShown(coordinator, multiline: false)}'),
              Text('Agent: ${planningValue(work.agent)} · Model: ${planningValue(work.model)}'),
              Text('Mode: ${planningWorkMode(work.mode)}'),
              if (work.since.isNotEmpty) Text('Since ${work.since}'),
              if (work.run case final run?)
                PlanKeysNotice(board: detail.board, run: run, minutes: storyMinutesLeft(story)),
              for (final task in work.tasks)
                BoardTaskLink(
                  name: task.task,
                  onOpen: () => onTask(task.containerId),
                  unavailable: taskUnavailable(task.containerId),
                  run: task,
                ),
            ],
          ]),
        ListenableBuilder(listenable: detail.board, builder: (context, _) => _attention(context)),
      ],
    );
  }

  /// The groups whose fold the person turned from its default on this page.
  final Set<String> _turned = {};

  /// What is still to build of the story, counted from its [issues] as the page lists them with their blockers among
  /// [held]; unknown while the board is not live or where the board does not hold all its issues.
  Widget _head(BuildContext context, BoardStory story, List<BoardIssue>? issues, List<BoardIssue> held) {
    final board = detail.board;
    final known = planningFiguresKnown(board) && !detail.loading && issues != null && story.issuesWhole;
    final figures = StoryHeadFigures(
      known ? StoryIssueCounter(board.states, planningReviewStates(board.snapshot), held).count(issues) : null,
      board.states,
    );
    final theme = Theme.of(context);
    final minutes = switch ((figures.left, figures.minutes)) {
      (null, _) => storyFigureUnknown,
      (0, _) => 'nothing left',
      (_, null) => storyFigureUnknown,
      (_, final minutes?) => [
        '≈ ${storyMinutesText(minutes)}',
        if (figures.unestimated case final count? when count > 0) '+ $count without minutes',
      ].join(' '),
    };
    Widget figure(String label, String value, String key) => Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(label, style: theme.textTheme.labelSmall),
        Text(value, key: Key(key), style: theme.textTheme.titleMedium),
      ],
    );
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: Space.small),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: Space.small,
        children: [
          Wrap(
            spacing: Space.wide,
            runSpacing: Space.small,
            children: [
              figure('Still to build', switch ((figures.left, figures.total)) {
                (final left?, final total?) when left <= total => '$left of $total',
                // An issue in a state the workflow lacks is left but in no state of the total.
                (final left?, _) => '$left',
                _ => storyFigureUnknown,
              }, 'planning-story-left'),
              figure('Left by velocity', minutes, 'planning-story-minutes'),
              figure('Open by size', switch (figures.sizes) {
                null => storyFigureUnknown,
                [] => 'none',
                final sizes => sizes.join(' · '),
              }, 'planning-story-sizes'),
            ],
          ),
          if (figures.bar case final bar? when bar.isNotEmpty)
            Tooltip(
              message: [for (final MapEntry(:key, :value) in bar.entries) '$value ${_kindName(key)}'].join(', '),
              child: ClipRRect(
                key: const Key('planning-story-bar'),
                borderRadius: BorderRadius.circular(PlanningStyle.radiusSmall),
                child: SizedBox(
                  height: Space.small,
                  child: Row(
                    children: [
                      for (final MapEntry(:key, :value) in bar.entries)
                        Expanded(
                          flex: value,
                          child: ColoredBox(color: _kindColor(key, theme.colorScheme)),
                        ),
                    ],
                  ),
                ),
              ),
            ),
        ],
      ),
    );
  }

  static String _kindName(StoryGroupKind kind) => switch (kind) {
    StoryGroupKind.working => 'in work',
    StoryGroupKind.blocked => 'blocked',
    StoryGroupKind.waiting => 'waiting',
    StoryGroupKind.review => 'in review',
    StoryGroupKind.other => 'outside the workflow',
    StoryGroupKind.closed => 'closed',
  };

  static Color _kindColor(StoryGroupKind kind, ColorScheme scheme) => switch (kind) {
    StoryGroupKind.working => scheme.tertiary,
    StoryGroupKind.blocked => scheme.error,
    StoryGroupKind.waiting => scheme.outline,
    StoryGroupKind.review => scheme.primary,
    StoryGroupKind.other => scheme.secondary,
    StoryGroupKind.closed => scheme.outlineVariant,
  };

  /// One group's head, which folds and unfolds it, and its issues while it is unfolded.
  List<Widget> _group(BuildContext context, StoryIssueGroup group) {
    final theme = Theme.of(context);
    final folded = group.foldedByDefault != _turned.contains(group.key);
    final note = switch (group.kind) {
      StoryGroupKind.review => 'built and pushed, your decision',
      StoryGroupKind.other => 'in a state the workflow lacks',
      _ => '',
    };
    return [
      InkWell(
        key: Key('planning-issue-group ${group.key}'),
        onTap: () => setState(() {
          if (!_turned.remove(group.key)) _turned.add(group.key);
        }),
        child: Padding(
          padding: const EdgeInsets.symmetric(vertical: Space.small),
          child: Row(
            spacing: Space.small,
            children: [
              Container(width: Space.tight, height: Space.wide, color: _kindColor(group.kind, theme.colorScheme)),
              Text(planningShown(group.label, multiline: false), style: theme.textTheme.titleSmall),
              Text('${group.rows.length}', style: theme.textTheme.bodySmall),
              if (note.isNotEmpty) Flexible(child: Text(note, style: theme.textTheme.bodySmall)),
              const Spacer(),
              Icon(folded ? Icons.expand_more : Icons.expand_less, size: PlanningStyle.rowIcon),
            ],
          ),
        ),
      ),
      if (!folded)
        // Every group's table takes the same widths from the same room, so no column moves between groups.
        LayoutBuilder(
          builder: (context, constraints) {
            final widths = _columnWidths(constraints.maxWidth);
            return SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: DataTable(
                dataRowMaxHeight: double.infinity,
                horizontalMargin: _tableMargin,
                columnSpacing: _columnSpacing,
                columns: [
                  for (final (index, label) in _columns.indexed) DataColumn(label: _cell(widths[index], Text(label))),
                ],
                rows: [for (final row in group.rows) _row(context, group, row, widths)],
              ),
            );
          },
        ),
    ];
  }

  /// The columns' headings; the last column, the row's menu, has none.
  static const _columns = [
    'Issue',
    'Labels',
    'Title',
    'Repository',
    'Priority',
    'Size',
    'Left',
    'Who',
    'Waits on / next',
    '',
  ];

  /// The fixed widths of the columns, one for each of [_columns]; the title's, null here, takes what room is left.
  static const _fixedWidths = <double?>[140, 140, null, 124, 64, 48, 72, 96, 152, PlanningStyle.denseButton];

  static const double _titleWidth = 240;
  static const double _tableMargin = Space.normal;
  static const double _columnSpacing = Space.normal;

  /// Each column's width in [room]: the fixed ones as they are, the title at least its least width.
  static List<double> _columnWidths(double room) {
    final fixed = _fixedWidths.whereType<double>().fold<double>(0, (sum, width) => sum + width);
    final spacing = 2 * _tableMargin + (_columns.length - 1) * _columnSpacing;
    final title = room.isFinite ? (room - fixed - spacing).clamp(_titleWidth, double.infinity) : _titleWidth;
    return [for (final width in _fixedWidths) width ?? title];
  }

  /// A cell's content at its column's width, so a long text wraps inside it instead of widening the column.
  static Widget _cell(double width, Widget child) => SizedBox(
    width: width,
    child: Align(alignment: AlignmentDirectional.centerStart, child: child),
  );

  DataRow _row(BuildContext context, StoryIssueGroup group, StoryIssueRow row, List<double> widths) {
    final issue = row.issue;
    final error = Theme.of(context).colorScheme.error;
    // A wait the board also holds as a blocker is shown once, as the blocker.
    bool onBoard(ItemWait wait) => row.blockers.any(
      (blocker) => blocker.id == wait.reference || (blocker.link.isNotEmpty && blocker.link == wait.link),
    );
    final waits = [
      for (final blocker in row.blockers)
        _waitMark(issue.id, blocker.id, blocker.id, planningValue(blocker.state), blocker.link, error),
      if (issue.waitsOnReported)
        for (final (index, wait) in issue.waitsHolding.indexed)
          if (!onBoard(wait))
            _waitMark(
              issue.id,
              wait.reference ?? 'unreadable $index',
              wait.spoken,
              wait.stateSpoken,
              wait.link ?? '',
              error,
            ),
    ];
    final small = Theme.of(context).textTheme.bodySmall;
    final cells = <Widget>[
      Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Flexible(
            child: TextButton(
              key: Key('planning-issue ${issue.id}'),
              // An id that names another issue too opens no page, since no read by that id finds one.
              onPressed: issue.id.isEmpty || BoardWarning.namesTwice(issue.warnings) ? null : () => onIssue(issue.id),
              child: Text(planningValue(issue.id)),
            ),
          ),
          ?planningWarningMark(issue.warnings, key: Key('planning-warned-issue ${issue.id}')),
          ?planningCorrectionOffer(
            board: detail.board,
            id: issue.id,
            story: false,
            state: issue.state,
            warnings: issue.warnings,
            link: issue.link,
            openLink: openLink,
          ),
        ],
      ),
      planningLabelsLine(issue.id, issue.labels) ?? const SizedBox.shrink(),
      Text(planningValue(issue.title)),
      Text(planningValue(issue.repository)),
      Text(
        planningShown(issue.priority ?? '—', multiline: false),
        key: Key('planning-issue-priority-text ${issue.id}'),
      ),
      // The narrow Size column shows a missing size as a dash, as Priority does, so no word breaks inside it.
      Text(issue.size.isEmpty ? '—' : planningValue(issue.size)),
      Text(issue.minutesLeft == null ? '—' : storyMinutesText(issue.minutesLeft!)),
      Text(row.runAgent == null ? planningWorker(issue.worker) : planningShown(row.runAgent!, multiline: false)),
      Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (!issue.blockedByReported)
            Text('Blockers not reported', key: Key('planning-blockers-unreported ${issue.id}'), style: small),
          if (!issue.waitsOnReported)
            Text('Waits not reported', key: Key('planning-waits-unreported ${issue.id}'), style: small),
          if (waits.isNotEmpty) Wrap(children: waits),
          if (group.kind == StoryGroupKind.review) const Text('Your review'),
          _issueState(context, issue),
        ],
      ),
      planningIssueMenu(detail.board, issue),
    ];
    return DataRow(cells: [for (final (index, cell) in cells.indexed) DataCell(_cell(widths[index], cell))]);
  }

  /// A wait of [issue] on [waited], as an icon whose tooltip and semantics name [waited] and its [state]; a click
  /// opens [link] in the browser, an HTTPS link only. Without one it opens nothing but stays focusable, so its words
  /// are reached by keyboard too. [key] names it apart from the row's other waits.
  Widget _waitMark(String issue, String key, String waited, String state, String link, Color color) {
    final open = planningWebAction(
      'Open $waited in browser',
      link,
      openLink,
      onError: detail.board.reportActionProblem,
    );
    final words = 'Waits on ${planningShown(waited, multiline: false)} (${planningShown(state, multiline: false)})';
    return Semantics(
      label: open.available ? '$words, opens in the browser' : words,
      child: IconButton(
        key: Key('planning-wait $issue $key'),
        tooltip: words,
        onPressed: open.available ? open.run : () {},
        icon: const Icon(Icons.hourglass_top, size: PlanningStyle.rowIcon),
        color: color,
        padding: EdgeInsets.zero,
        style: IconButton.styleFrom(
          minimumSize: const Size.square(PlanningStyle.denseButton),
          fixedSize: const Size.square(PlanningStyle.denseButton),
          tapTargetSize: MaterialTapTargetSize.shrinkWrap,
          enabledMouseCursor: open.available ? SystemMouseCursors.click : SystemMouseCursors.basic,
        ),
      ),
    );
  }

  /// The description, folded to its heading when the person folded it.
  Widget _description(BuildContext context, BoardStory story) {
    final folded = _preferences.foldedDescriptions.contains(story.id);
    return planningSection(
      context,
      'Description',
      heading: [
        IconButton(
          key: const Key('planning-description-fold'),
          tooltip: folded ? 'Unfold the description' : 'Fold the description',
          icon: Icon(folded ? Icons.expand_more : Icons.expand_less),
          onPressed: () => setState(() {
            if (!_preferences.foldedDescriptions.remove(story.id)) _preferences.foldedDescriptions.add(story.id);
          }),
        ),
      ],
      [if (!folded) BoardText(text: story.description, format: story.descriptionFormat, openLink: openLink)],
    );
  }

  /// The issue list's head after its title: the count, the search and the sort.
  List<Widget> _issuesHeading(BuildContext context, List<BoardIssue>? issues) {
    if (issues == null || issues.isEmpty) return const [];
    final small = Theme.of(context).textTheme.bodySmall;
    return [
      Text('${issues.length}', style: small),
      // The filter takes the room the sort leaves, so the sort's name is never cut for it.
      Expanded(
        child: Align(
          alignment: AlignmentDirectional.centerEnd,
          child: SizedBox(
            width: _list.searchOpen ? PlanningStyle.filter : 48,
            height: 48,
            child: _list.searchOpen
                ? CallbackShortcuts(
                    bindings: {const SingleActivator(LogicalKeyboardKey.escape): _clearSearch},
                    child: TextField(
                      key: const Key('planning-issue-search'),
                      controller: _search,
                      autofocus: true,
                      onChanged: _searchFor,
                      decoration: InputDecoration(
                        isDense: true,
                        hintText: 'Filter Issues',
                        prefixIcon: const Icon(Icons.search),
                        suffixIconConstraints: const BoxConstraints.tightFor(width: 48, height: 48),
                        suffixIcon: IconButton(
                          key: const Key('planning-issue-search-close'),
                          tooltip: 'Close the filter',
                          icon: const Icon(Icons.close),
                          onPressed: _closeSearch,
                        ),
                      ),
                    ),
                  )
                : IconButton(
                    key: const Key('planning-issue-search-open'),
                    tooltip: 'Filter issues',
                    icon: const Icon(Icons.search),
                    onPressed: () => setState(() => _list.searchOpen = true),
                  ),
          ),
        ),
      ),
      PopupMenuButton<BoardIssueSort>(
        key: const Key('planning-issue-sort'),
        tooltip: 'Sort issues',
        onSelected: (sort) => setState(() => _list.choose(sort)),
        itemBuilder: (_) => [
          for (final sort in BoardIssueSort.values)
            PopupMenuItem(value: sort, key: Key('planning-issue-sort-to ${sort.name}'), child: Text(sort.label)),
        ],
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(_list.ascending ? Icons.arrow_upward : Icons.arrow_downward, size: PlanningStyle.rowIcon),
            Text(_list.sort.label, style: small),
          ],
        ),
      ),
    ];
  }

  /// The run's attention for this story, from its own board, each row read only once it is opened.
  Widget _attention(BuildContext context) {
    final board = detail.board;
    final story = board.stories.where((story) => story.id == detail.storyId).firstOrNull;
    final rows = story == null ? const <PlanningAttention>[] : board.runs.storyAttention(story);
    if (rows.isEmpty) return const SizedBox.shrink();
    final causes = {for (final issue in board.runs.runAttention(story!)?.issues ?? const []) issue.issue: issue.causes};
    return planningSection(context, 'Needs attention', [
      for (final row in rows)
        ExpansionTile(
          key: row.issue == null ? const Key('planning-story-ended') : Key('planning-story-attention ${row.issue!.id}'),
          title: Text(
            row.issue == null
                ? 'The run ended'
                : '${row.issue!.id}: ${(causes[row.issue!.id] ?? const ['it needs attention']).join(', ')}',
          ),
          children: [StoryWorkAttentionView(row: row, resolved: false, machine: board.tracker.label, openStory: false)],
        ),
    ]);
  }

  /// The story's priority as a choice of the five, the reported one marked, none when it reported none.
  Widget _priority(String id, String? priority) {
    final unavailable = detail.board.priorityUnavailable(id);
    final pending = detail.board.pendingPriorities[id];
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        PopupMenuButton<String>(
          key: Key('planning-priority $id'),
          tooltip: unavailable ?? 'Change the priority of $id',
          enabled: unavailable == null,
          initialValue: planningPriorities.contains(priority) ? priority : null,
          onSelected: (chosen) {
            if (chosen != priority) unawaited(detail.board.setPriority(id, chosen));
          },
          itemBuilder: (_) => [
            for (final choice in planningPriorities)
              if (detail.board.priorityChoiceUnavailable(id, choice) case final below?)
                PopupMenuItem(
                  value: choice,
                  key: Key('planning-priority-to $id $choice'),
                  enabled: false,
                  child: Tooltip(message: below, child: Text('$choice ($below)')),
                )
              else
                PopupMenuItem(value: choice, key: Key('planning-priority-to $id $choice'), child: Text(choice)),
          ],
          child: Chip(
            label: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Text(planningValue(priority ?? '')),
                const Icon(Icons.expand_more, size: PlanningStyle.rowIcon),
              ],
            ),
          ),
        ),
        if (pending != null) Text('Pending: $pending', key: Key('planning-priority-pending $id')),
        if (unavailable != null && pending == null && detail.board.live) Text(unavailable),
      ],
    );
  }

  String? _moveUnavailable(BoardIssue issue) =>
      detail.moveUnavailable ??
      (detail.board.waitsOnItsSave('issue ${issue.id}')
          ? 'Saving…'
          : issue.id.isEmpty
          ? 'Issue identifier not reported.'
          : issue.state.isEmpty
          ? 'Issue state not reported.'
          : detail.moveStatesOf(issue).isEmpty && _startStatesOf(issue).isEmpty
          ? 'No waiting or closed destinations were reported.'
          : null);

  /// The working states an agent's issue may be started toward; a person's issue is moved there by hand instead.
  /// An issue the planner holds starts toward none.
  List<BoardState> _startStatesOf(BoardIssue issue) =>
      onStartIssue == null || issue.byHand || BoardWarning.holding(issue.warnings)
      ? const []
      : detail.board.states.where((state) => state.kind == 'WORKING' && state.name != issue.state).toList();

  Widget _issueState(BuildContext context, BoardIssue issue) => Column(
    mainAxisSize: MainAxisSize.min,
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      PlanningMenu(
        entries: (_) => _issueStateEntries(issue),
        builder: (_, toggle) => Tooltip(
          message: _moveUnavailable(issue) ?? 'Change the state of ${issue.id}',
          child: InkWell(
            key: Key('planning-move ${issue.id}'),
            onTap: _moveUnavailable(issue) == null ? toggle : null,
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                // A long state name wraps inside its column's width.
                Flexible(child: Text(planningValue(issue.state))),
                const Icon(Icons.expand_more, size: PlanningStyle.rowIcon),
              ],
            ),
          ),
        ),
      ),
      if (_moveUnavailable(issue) case final reason?) Text(reason),
      if (detail.pendingMoves[issue.id] case final move?)
        Text(switch (detail.board.movingWords('issue ${issue.id}')) {
          'Saving…' || null => 'Saving… ${move.to}',
          final words => '$words ${move.to}',
        }, key: Key('planning-move-pending ${issue.id}')),
      if (detail.board.refusalOf('issue ${issue.id}') case final words?)
        Text(words, key: Key('planning-move-refused ${issue.id}')),
    ],
  );

  /// The moves and starts [issue] is offered, in a group each, or one group's alone without it. Each entry carries the
  /// state and the board's revision shown when the menu opened; a rebuild while it stands open changes no entry.
  List<Widget> _issueStateEntries(BoardIssue issue) {
    final shown = issue.state;
    final revision = detail.board.snapshot?.revision ?? '';
    final moves = <Widget>[
      for (final state in detail.moveStatesOf(issue))
        MenuItemButton(
          key: Key('planning-move-to ${issue.id} ${state.name}'),
          onPressed: () => unawaited(detail.board.moveIssue(issue.id, state.name, shown: shown, revision: revision)),
          child: Text(state.name),
        ),
    ];
    final starts = <Widget>[
      for (final state in _startStatesOf(issue))
        MenuItemButton(
          key: Key('planning-start-issue ${issue.id} ${state.name}'),
          onPressed: () => onStartIssue?.call(issue.id, state.name),
          child: Text('Start ${state.name}…'),
        ),
    ];
    if (moves.isEmpty || starts.isEmpty) return [...moves, ...starts];
    return [
      SubmenuButton(menuChildren: moves, child: const Text('Move to')),
      SubmenuButton(menuChildren: starts, child: const Text('Start')),
    ];
  }
}

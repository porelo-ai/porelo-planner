import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../planning_board.dart';
import '../../shared/planning_machines.dart';
import 'actions.dart';
import 'board_filter_menu.dart';
import 'board_filter_state.dart';
import 'board_places.dart';
import 'board_view_model.dart';
import '../../shared/ui/agent_figure.dart';
import '../../shared/ui/planner_header.dart';
import '../board_place.dart';
import 'planning_leave.dart';
import '../../shared/ui/starting_mark.dart';
import '../../shared/ui/style.dart';

/// The board's one toolbar row: the window's page button, or the board's own info where no window gives one, the state
/// filters scrolling sideways, then the priority choice, search, reload and the board's menu, and the project choice
/// where no machine header offers it. Below
/// [PlanningStyle.toolbarRow] the buttons stay in the first row, the choices and an open search share a row of their
/// own and the filters scroll in a third, so every control stays reachable down to phone width.
class BoardToolbar extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const BoardToolbar({required this.model, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  /// The board shown.
  ProjectBoard get board => model.board;

  static bool _asking(List<FilterEntry> entries) =>
      [PlanningFilter.review, PlanningFilter.blocked].any((filter) => entries.any((entry) => entry.filter == filter));

  /// The toolbar's choices (project where [projectChoice], priority and the open search) and its buttons (search,
  /// reload and the board's menu); a choice takes a fixed width, or at phone width an equal share of its own row.
  (List<Widget>, List<Widget>) _controls(BuildContext context, {required bool narrow, required bool projectChoice}) {
    Widget sized(Widget child, {Key? key, bool whole = false}) => narrow
        ? Expanded(key: key, child: child)
        : whole
        // As wide as its widest label, so the picked one reads in full.
        ? IntrinsicWidth(key: key, child: child)
        : SizedBox(key: key, width: PlanningStyle.filter, child: child);
    const dense = InputDecoration(
      isDense: true,
      contentPadding: EdgeInsets.symmetric(horizontal: Space.normal, vertical: Space.small),
      border: OutlineInputBorder(borderRadius: BorderRadius.all(Radius.circular(Space.wide))),
    );
    final choices = <Widget>[
      if (projectChoice && model.settings.projects.length > 1)
        sized(
          key: const Key('planning-project'),
          DropdownButtonFormField<String>(
            key: model.projectKey,
            initialValue: board.project,
            decoration: dense.copyWith(labelText: 'Project'),
            isExpanded: true,
            items: [for (final name in model.settings.projects) DropdownMenuItem(value: name, child: Text(name))],
            onChanged: board.saving
                ? null
                : (name) async {
                    if (name != null &&
                        name != board.project &&
                        await confirmPlanningLeave(context, [board]) &&
                        model.mounted()) {
                      model.settings.select(name);
                    } else if (model.mounted()) {
                      model.rebuild(() => model.projectKey = UniqueKey());
                    }
                  },
          ),
        ),
      if (!board.noPriorities)
        sized(
          whole: true,
          Semantics(
            label: 'Priority',
            child: DropdownButtonFormField<PriorityLimit>(
              key: const Key('planning-priority'),
              initialValue: board.preferences.priority,
              decoration: dense,
              isExpanded: narrow,
              selectedItemBuilder: (context) => [
                for (final priority in PriorityLimit.values)
                  Text('Priority: ${priority.label}', maxLines: 1, overflow: TextOverflow.ellipsis),
              ],
              items: [
                for (final priority in PriorityLimit.values)
                  DropdownMenuItem(value: priority, child: Text(priority.label)),
              ],
              onChanged: (priority) {
                if (priority != null) board.filter(priority);
              },
            ),
          ),
        ),
      if (model.searchOpen)
        sized(
          CallbackShortcuts(
            bindings: {const SingleActivator(LogicalKeyboardKey.escape): model.clearSearch},
            child: TextField(
              key: const Key('planning-search'),
              controller: model.search,
              focusNode: model.searchFocus,
              autofocus: true,
              onChanged: model.scrolls.searchFor,
              decoration: dense.copyWith(
                labelText: 'Search',
                floatingLabelBehavior: FloatingLabelBehavior.never,
                hintText: 'Story ID or a word',
                prefixIcon: const Icon(Icons.search),
                suffixIcon: IconButton(
                  key: const Key('planning-search-close'),
                  tooltip: 'Close the search',
                  icon: const Icon(Icons.close),
                  onPressed: model.closeSearch,
                ),
              ),
            ),
          ),
        ),
    ];
    final assistant = board.reopenTo == null ? null : model.places.assistant(context);
    final buttons = <Widget>[
      if (assistant != null) AssistantButton(assistant: assistant),
      if (!model.searchOpen)
        IconButton(
          key: const Key('planning-search-open'),
          tooltip: 'Search stories',
          icon: const Icon(Icons.search),
          onPressed: model.openSearch,
        ),
      if (board.snapshot != null || board.problem != null)
        IconButton(
          key: const Key('planning-reload'),
          tooltip: 'Reload planning',
          onPressed: board.reloadHeld ? null : () => unawaited(board.reloadPlanning()),
          icon: const Icon(Icons.refresh),
        ),
      BoardActionMenu(
        key: const Key('planning-board-menu'),
        tooltip: 'Planning of ${board.project}',
        actions: [
          BoardAction(
            id: 'planning-new-issue',
            label: 'New issue…',
            unavailable: board.newIssueUnavailable,
            run: () => unawaited(model.newIssue()),
          ),
          if (model.places.analyses case final analyses?)
            BoardAction(
              id: 'planning-analyze-stories',
              label: 'Analyze stories',
              unavailable: analyses.unavailable,
              run: () => model.choose(true),
            ),
        ],
      ),
    ];
    return (choices, buttons);
  }

  /// The board's one toolbar row: the window's page button, or the board's own info where no window gives one, the state
  /// filters scrolling sideways, then the project choice where no machine header stands, the priority choice, search,
  /// reload and the board's menu. Below [PlanningStyle.toolbarRow] the buttons stay in the first row, the choices and an
  /// open search share a row of their own and the filters scroll in a third, so every control stays reachable down to
  /// phone width.
  @override
  Widget build(BuildContext context) {
    final host = model.settings.host;
    final bar = host is! PlanningMachineProjects
        ? _bar(projectChoice: true)
        : ListenableBuilder(
            listenable: (host as PlanningMachineProjects).changes,
            builder: (context, _) => _bar(projectChoice: !plannerHeaderShown(host)),
          );
    if (model.chosen == null) return bar;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: Space.small,
      children: [
        bar,
        AnalyzeChoice(model: model),
      ],
    );
  }

  Widget _bar({required bool projectChoice}) => LayoutBuilder(
    builder: (context, room) {
      final narrow = room.maxWidth < PlanningStyle.toolbarRow;
      // One info icon: the window's page button explains the page, and the board's own words then stand on its first
      // figure; only a board shown without a page button, or without figures, carries them on its own.
      final page = model.settings.pageButton;
      final lead = <Widget>[
        if (page == null)
          BoardInfo(
            model: model,
            child: const Padding(
              padding: EdgeInsets.all(Space.small),
              child: Icon(Icons.info_outline, size: PlanningStyle.rowIcon + 2),
            ),
          )
        else if (model.filter.offered)
          page
        else
          BoardInfo(model: model, child: page),
      ];
      final entries = model.filter.offered ? model.filter.entries() : null;
      final segment = entries == null || !_asking(entries) ? null : FilterSegment(model: model, entries: entries);
      final chips = entries == null
          ? null
          : Row(
              key: const Key('planning-filters'),
              mainAxisSize: MainAxisSize.min,
              spacing: Space.small,
              children: [
                Flexible(
                  child: StoriesMenu(model: model, entries: entries),
                ),
                ?segment,
              ],
            );
      final (choices, buttons) = _controls(context, narrow: narrow, projectChoice: projectChoice);
      if (!narrow) {
        return Row(
          key: const Key('planning-toolbar'),
          spacing: Space.small,
          children: [
            ...lead,
            Expanded(child: chips ?? const SizedBox.shrink()),
            ...choices,
            ...buttons,
          ],
        );
      }
      return Column(
        key: const Key('planning-toolbar'),
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: Space.small,
        children: [
          Row(spacing: Space.tight, children: [...lead, const Spacer(), ...buttons]),
          if (choices.isNotEmpty) Row(spacing: Space.small, children: choices),
          ?chips,
        ],
      );
    },
  );
}

/// Start Assistant as the assistant's figure, with a mark of its own while a start is under way, ready or failed.
class AssistantButton extends StatelessWidget {
  /// Takes the action behind it.
  const AssistantButton({required this.assistant, super.key});

  /// The action, with how its start stands.
  final BoardAssistant assistant;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final look = assistant.look;
    final color = switch (look) {
      null => null,
      StartLook.ready when scheme.brightness == Brightness.light => PlanningStyle.readyDot,
      _ => PlanningStyle.start(look, scheme).mark,
    };
    final says = [assistant.label, ?assistant.detail].join('\n');
    return IconButton(
      key: Key(assistant.id),
      tooltip: assistant.unavailable ?? says,
      onPressed: assistant.unavailable == null ? assistant.run : null,
      icon: Stack(
        clipBehavior: Clip.none,
        children: [
          Semantics(
            // The hover gives the reason alone then, which names no button to a screen reader.
            label: assistant.unavailable == null ? null : says,
            child: AgentFigure.assistant(size: 30, disabled: assistant.unavailable != null),
          ),
          if (look != null)
            Positioned(
              right: -5,
              bottom: -4,
              child: Container(
                width: 15,
                height: 15,
                alignment: Alignment.center,
                // Cut out of the figure, so the mark reads on it.
                decoration: BoxDecoration(color: scheme.surface, shape: BoxShape.circle),
                child: switch (look) {
                  StartLook.starting => StartingMark(size: 17, color: color!),
                  StartLook.ready => Container(
                    width: 11,
                    height: 11,
                    decoration: BoxDecoration(color: color, shape: BoxShape.circle),
                  ),
                  StartLook.failed => Container(
                    width: 13,
                    height: 13,
                    decoration: BoxDecoration(color: color, shape: BoxShape.circle),
                    child: Icon(Icons.close, size: 10, color: scheme.surface),
                  ),
                },
              ),
            ),
        ],
      ),
    );
  }
}

/// The row of the mode Analyze stories: how many stories are chosen, Analyze N stories and Cancel.
class AnalyzeChoice extends StatelessWidget {
  /// Takes the page's shared model.
  const AnalyzeChoice({required this.model, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  @override
  Widget build(BuildContext context) {
    final count = model.chosen?.length ?? 0;
    final unavailable = model.places.analyses?.unavailable;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Wrap(
          key: const Key('planning-analyze-choice'),
          spacing: Space.small,
          runSpacing: Space.small,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            Text(count == 0 ? 'Check the stories to analyze.' : '$count ${count == 1 ? 'story' : 'stories'} checked.'),
            FilledButton(
              key: const Key('planning-analyze-chosen'),
              onPressed: count == 0 || unavailable != null || model.analyzing
                  ? null
                  : () => unawaited(model.analyzeChosen()),
              child: Text(switch (count) {
                _ when model.analyzing => 'Analyzing…',
                1 => 'Analyze 1 story',
                _ => 'Analyze $count stories',
              }),
            ),
            TextButton(
              key: const Key('planning-analyze-cancel'),
              onPressed: model.analyzing ? null : () => model.choose(false),
              child: const Text('Cancel'),
            ),
          ],
        ),
        if (model.analysisProblem case final problem?)
          Text(
            problem,
            key: const Key('planning-analyze-problem'),
            style: TextStyle(color: Theme.of(context).colorScheme.error),
          ),
      ],
    );
  }
}

/// The board's description and where it is read from, told on [child]; one tap shows it on a touch screen.
class BoardInfo extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const BoardInfo({required this.model, required this.child, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final Widget child;

  /// The board shown.
  ProjectBoard get board => model.board;

  @override
  Widget build(BuildContext context) => Tooltip(
    key: const Key('planning-board-info'),
    message:
        'The stories of project ${board.project} by state, the most important first.\n'
        'From ${board.tracker.label}',
    triggerMode: TooltipTriggerMode.tap,
    child: child,
  );
}

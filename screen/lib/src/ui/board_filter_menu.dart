import 'package:flutter/material.dart';

import '../hooks.dart';
import '../planning_board.dart';
import 'board_filter_state.dart';
import 'board_view_model.dart';
import 'open_work_figures.dart';
import 'style.dart';

/// The story filter as one dropdown button naming the picked filter and its count; its menu lists every filter with its
/// icon, name and count, the picked one marked.
class StoriesMenu extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const StoriesMenu({required this.model, required this.entries, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final List<FilterEntry> entries;

  /// The board shown.
  PlanningBoard get board => model.board;

  /// The story filter as one dropdown button naming the picked filter and its count; its menu lists every filter with
  /// its icon, name and count, the picked one marked.
  @override
  Widget build(BuildContext context) {
    final picked = entries.firstWhere((entry) => entry.filter == model.filter.chosen, orElse: () => entries.first);
    Widget icon(FilterEntry entry) => entry.kind == null
        ? Icon(entry.filter == null ? Icons.view_list_outlined : Icons.schedule, size: PlanningStyle.rowIcon)
        : PlanningStateIcon(entry.kind!, size: PlanningStyle.rowIcon);
    const figures = TextStyle(fontWeight: FontWeight.w600, fontFeatures: [FontFeature.tabularFigures()]);
    return MenuAnchor(
      menuChildren: [
        for (final entry in entries)
          Tooltip(
            message: entry.hint,
            child: MergeSemantics(
              key: Key('planning-filter ${entry.filter?.name ?? 'all'}'),
              child: Semantics(
                checked: entry.filter == picked.filter,
                inMutuallyExclusiveGroup: true,
                child: MenuItemButton(
                  leadingIcon: icon(entry),
                  trailingIcon: Text(
                    entry.number,
                    key: Key('planning-filter-count ${entry.filter?.name ?? 'all'}'),
                    style: figures,
                  ),
                  style: entry.filter == picked.filter
                      ? MenuItemButton.styleFrom(backgroundColor: Theme.of(context).colorScheme.secondaryContainer)
                      : null,
                  onPressed: () => model.pick(entry.filter),
                  child: Text(entry.label),
                ),
              ),
            ),
          ),
      ],
      builder: (context, menu, _) => Semantics(
        label: 'Show stories with',
        child: OutlinedButton(
          key: const Key('planning-stories'),
          style: OutlinedButton.styleFrom(
            visualDensity: VisualDensity.compact,
            padding: const EdgeInsets.symmetric(horizontal: Space.normal),
          ),
          onPressed: () => menu.isOpen ? menu.close() : menu.open(),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            spacing: Space.tight,
            children: [
              icon(picked),
              const Text('Stories:'),
              Flexible(
                child: Text(
                  picked.label,
                  key: const Key('planning-stories-picked'),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(fontWeight: FontWeight.w600),
                ),
              ),
              Text(picked.number, key: const Key('planning-stories-count'), style: figures),
              const Icon(Icons.arrow_drop_down, size: PlanningStyle.rowIcon),
            ],
          ),
        ),
      ),
    );
  }
}

/// The narrow segment beside the dropdown: one icon-and-count button for each filter that asks for the person, a press
/// filtering to it and a second press going back to All.
class FilterSegment extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const FilterSegment({required this.model, required this.entries, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final List<FilterEntry> entries;

  /// The board shown.
  PlanningBoard get board => model.board;

  /// The narrow segment beside the dropdown: one icon-and-count button for each filter that asks for the person, a
  /// press filtering to it and a second press going back to All.
  @override
  Widget build(BuildContext context) {
    final asking = [
      for (final filter in [PlanningFilter.review, PlanningFilter.blocked])
        ?entries.where((entry) => entry.filter == filter).firstOrNull,
    ];
    final colors = Theme.of(context).colorScheme;
    return Container(
      key: const Key('planning-segment'),
      decoration: BoxDecoration(
        border: Border.all(color: colors.outlineVariant),
        borderRadius: BorderRadius.circular(Space.wide),
      ),
      clipBehavior: Clip.antiAlias,
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          for (final entry in asking)
            Tooltip(
              message: '${entry.label}: ${entry.number} ${entry.number == '1' ? 'story' : 'stories'}',
              child: Semantics(
                key: Key('planning-segment ${entry.filter!.name}'),
                label: '${entry.label}, ${entry.number}',
                button: true,
                toggled: model.filter.chosen == entry.filter,
                excludeSemantics: true,
                child: InkWell(
                  onTap: () => model.pick(model.filter.chosen == entry.filter ? null : entry.filter),
                  child: Ink(
                    color: model.filter.chosen == entry.filter ? colors.secondaryContainer : null,
                    padding: const EdgeInsets.symmetric(horizontal: Space.small, vertical: Space.tight + 2),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      spacing: Space.tight,
                      children: [
                        PlanningStateIcon(entry.kind!, size: PlanningStyle.rowIcon),
                        Text(
                          entry.number,
                          key: Key('planning-segment-count ${entry.filter!.name}'),
                          style: const TextStyle(fontFeatures: [FontFeature.tabularFigures()]),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            ),
        ],
      ),
    );
  }
}

List<Widget> filterNotes(BoardViewModel model) {
  final unknown = model.filter.listed().where((story) => story.open == null).length;
  return [
    if (model.filter.known && unknown > 0)
      Text(
        'The open work of $unknown ${unknown == 1 ? 'story is' : 'stories are'} not known.',
        key: const Key('planning-filter-partial'),
      ),
    if (!model.filter.known && model.settings.filter != null)
      const Text(
        'The open work is not known now, so every story is shown until the planner says it again.',
        key: Key('planning-filter-stale'),
      ),
  ];
}

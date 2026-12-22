import 'package:flutter/material.dart';
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../board_models.dart';
import '../planning_board.dart';
import 'board_drag.dart';
import 'board_marks.dart';
import 'board_story_card.dart';
import 'board_story_tile.dart';
import 'board_view_model.dart';
import 'planning_no_story_card.dart';
import '../../shared/ui/style.dart';

/// A state as slivers: its heading, then its cards built as they come into view, on the state's own color.
class StateSection extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const StateSection({required this.model, required this.state, required this.phaseFolded, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final planner.State state;
  final bool phaseFolded;

  /// The board shown.
  ProjectBoard get board => model.board;

  /// A state as slivers: its heading, then its cards built as they come into view, on the state's own color.
  @override
  Widget build(BuildContext context) {
    final cards = model.filter.shown(state.name);
    // Only the column's chevron narrows its boxes to tiles; a box's own chevron folds it to its heading.
    final folded = !phaseFolded && board.preferences.foldedStates.contains(state.name);
    final raised = folded ? cards.where(model.places.needsYou).length : 0;
    final theme = Theme.of(context);
    // Only a working state's heading takes a drop, which starts its work; the others are entered through a box.
    final content = Container(
      padding: const EdgeInsets.all(Space.tight),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              if (state.kind == 'WORKING')
                const Padding(
                  padding: EdgeInsets.only(right: Space.tight),
                  child: Icon(Icons.schedule, size: PlanningStyle.mark),
                ),
              // The hint takes the name's place, so nothing under the pointer moves while a card is dragged.
              Expanded(
                child: ValueListenableBuilder<String?>(
                  valueListenable: model.hovered,
                  builder: (context, hovered, _) => Text(
                    hovered == state.name && state.kind == 'WORKING'
                        ? 'Drop here for ${planningLine(state.name)}'
                        : planningLine(state.name),
                    style: theme.textTheme.labelMedium,
                    softWrap: false,
                    overflow: TextOverflow.fade,
                  ),
                ),
              ),
              if (raised > 0)
                Tooltip(
                  message: '$raised need you',
                  child: Row(
                    key: Key('planning-state-raised ${state.name}'),
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      const Icon(Icons.warning_amber, size: PlanningStyle.mark),
                      Text('$raised'),
                      const SizedBox(width: Space.tight),
                    ],
                  ),
                ),
              // A gap of its own, so a name faded at a folded column's edge never runs into its count.
              const SizedBox(width: Space.tight),
              Text('${cards.length}'),
              if (!phaseFolded)
                IconButton(
                  key: Key('planning-fold-state ${state.name}'),
                  tooltip: '${folded ? 'Unfold' : 'Fold'} ${planningLine(state.name)}',
                  onPressed: () => board.foldState(state.name),
                  icon: Icon(folded ? Icons.chevron_right : Icons.expand_more, size: PlanningStyle.rowIcon),
                ),
            ],
          ),
          if (state.kind.isEmpty)
            const Text('State kind not reported')
          else if (!{'WAITING', 'WORKING', 'REVIEW', 'CLOSED'}.contains(state.kind))
            Text(planningLine(state.kind)),
        ],
      ),
    );
    final heading = state.kind == 'WORKING'
        ? dropOn(model, state, key: Key('planning-drop ${state.name}'), content)
        : KeyedSubtree(key: Key('planning-drop ${state.name}'), child: content);
    // The state's key stands over its heading and its cards alike, so a card is found within its state.
    return KeyedSubtree(
      key: Key('planning-state ${state.name}'),
      child: SliverPadding(
        padding: const EdgeInsets.only(bottom: Space.small),
        sliver: DecoratedSliver(
          decoration: BoxDecoration(
            color: state.kind == 'WORKING' ? PlanningStyle.working(theme.colorScheme) : null,
            borderRadius: BorderRadius.circular(PlanningStyle.radiusSmall),
          ),
          sliver: SliverMainAxisGroup(
            slivers: [
              SliverToBoxAdapter(child: heading),
              if (!folded)
                SliverPadding(
                  padding: const EdgeInsets.symmetric(horizontal: Space.tight),
                  sliver: SliverList.builder(
                    itemCount: cards.length,
                    itemBuilder: (context, index) => phaseFolded
                        ? StoryTile(model: model, story: cards[index])
                        : boardCard(context, model, cards[index]),
                  ),
                ),
              if (!folded && model.filter.noStoryShown(state.name) && board.noStoryIn(state.name).isNotEmpty)
                SliverToBoxAdapter(
                  child: Padding(
                    padding: const EdgeInsets.symmetric(horizontal: Space.tight),
                    child: BoardNoStoryCard(
                      phaseFolded: phaseFolded,
                      board: board,
                      state: state.name,
                      onIssue: (id) => model.settings.onIssue('', id),
                      sizeBadge: (issue) => sizeBadge(context, issue.sizeName, key: 'planning-issue-size ${issue.id}'),
                      openLink: model.settings.host.openLink,
                      noRunHere: model.places.noRunHere,
                    ),
                  ),
                ),
            ],
          ),
        ),
      ),
    );
  }
}

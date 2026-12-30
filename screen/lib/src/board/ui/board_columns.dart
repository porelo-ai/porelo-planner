import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;

import '../board_models.dart';
import '../planning_board.dart';
import 'actions.dart';
import 'board_boxes.dart';
import 'board_marks.dart';
import 'board_state_section.dart';
import 'board_story_card.dart';
import 'board_view_model.dart';
import 'planning_no_story_card.dart';
import '../../shared/ui/style.dart';

/// A phase fills the board's height and scrolls on its own; its states' cards are built only once in its view.
class PhaseColumn extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const PhaseColumn({required this.model, required this.at, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final int at;

  /// The board shown.
  ProjectBoard get board => model.board;

  /// A phase fills the board's height and scrolls on its own; its states' cards are built only once in its view.
  @override
  Widget build(BuildContext context) {
    final phase = board.phases[at];
    final id = model.scrolls.phaseId(at);
    final folded = board.preferences.foldedPhases.contains(phase.name);
    final states = board.statesIn(phase);
    final count = states.fold<int>(0, (count, state) => count + model.filter.shown(state.name).length);
    final controller = model.scrolls.phase(id, remember: phase.name, folded: folded);
    return Container(
      key: Key('planning-phase $id'),
      width: folded ? PlanningStyle.foldedColumn : PlanningStyle.column,
      margin: const EdgeInsets.only(right: Space.normal),
      padding: const EdgeInsets.all(Space.small),
      decoration: BoxDecoration(
        color: PlanningStyle.phase(Theme.of(context).colorScheme),
        borderRadius: BorderRadius.circular(PlanningStyle.radiusMedium),
      ),
      child: Scrollbar(
        controller: controller,
        child: CustomScrollView(
          key: Key('planning-phase-scroll $id'),
          controller: controller,
          slivers: [
            // Opaque, so no card shows through the head while the column scrolls under it.
            PinnedHeaderSliver(
              child: ColoredBox(
                color: PlanningStyle.phase(Theme.of(context).colorScheme),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      children: [
                        // A folded column's narrow width shrinks a long name to fit rather than cutting it.
                        Expanded(
                          child: FittedBox(
                            fit: BoxFit.scaleDown,
                            alignment: Alignment.centerLeft,
                            child: Text(
                              planningLine(phase.name).toUpperCase(),
                              style: Theme.of(context).textTheme.labelLarge,
                            ),
                          ),
                        ),
                        // A gap of its own, so a name that fills a folded column never runs into its count.
                        const SizedBox(width: Space.tight),
                        Text('$count'),
                        IconButton(
                          key: Key('planning-fold-phase $id'),
                          tooltip: '${folded ? 'Unfold' : 'Fold'} ${planningLine(phase.name)}',
                          onPressed: () => board.foldPhase(phase.name),
                          icon: Icon(folded ? Icons.chevron_right : Icons.chevron_left),
                        ),
                      ],
                    ),
                    PhaseBoxes(model: model, phase: phase, folded: folded),
                  ],
                ),
              ),
            ),
            if (model.filter.applied != null && count == 0)
              const SliverToBoxAdapter(child: Text('No story matches the filter.')),
            for (final state in states) StateSection(model: model, state: state, phaseFolded: folded),
          ],
        ),
      ),
    );
  }
}

/// The [stories] and the issues in no story in [state], which no phase shows, in a column of their own named after the
/// value, or No state, that takes no drop.
class UnplacedColumn extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const UnplacedColumn({required this.model, required this.state, required this.stories, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final String state;
  final List<Story> stories;

  /// The board shown.
  ProjectBoard get board => model.board;

  /// The [stories] and the issues in no story in [state], which no phase shows, in a column of their own named after
  /// the value, or No state, that takes no drop.
  @override
  Widget build(BuildContext context) {
    final controller = model.scrolls.unplaced(state);
    final noStory = model.filter.noStoryShown(state) && board.noStoryIn(state).isNotEmpty;
    return Container(
      key: Key(state.isEmpty ? 'planning-no-state' : 'planning-unknown-state $state'),
      width: PlanningStyle.column,
      margin: const EdgeInsets.only(right: Space.normal),
      padding: const EdgeInsets.all(Space.small),
      decoration: BoxDecoration(
        color: PlanningStyle.phase(Theme.of(context).colorScheme),
        borderRadius: BorderRadius.circular(PlanningStyle.radiusMedium),
      ),
      child: Scrollbar(
        controller: controller,
        child: CustomScrollView(
          controller: controller,
          slivers: [
            PinnedHeaderSliver(
              child: ColoredBox(
                color: PlanningStyle.phase(Theme.of(context).colorScheme),
                child: Tooltip(
                  message: state.isEmpty
                      ? 'Stories whose state cannot be told'
                      : board.state(state) != null
                      ? 'Stories and issues in a state of the workflow that no phase shows'
                      : 'Stories and issues in a state the workflow does not have',
                  child: Text(
                    state.isEmpty ? 'No state' : planningLine(state),
                    style: Theme.of(context).textTheme.labelLarge,
                  ),
                ),
              ),
            ),
            SliverList.builder(
              itemCount: stories.length,
              itemBuilder: (context, index) => boardCard(context, model, stories[index]),
            ),
            if (noStory)
              SliverToBoxAdapter(
                child: BoardNoStoryCard(
                  board: board,
                  state: state,
                  onIssue: (id) => model.settings.onIssue('', id),
                  sizeBadge: (issue) => sizeBadge(context, issue.sizeName, key: 'planning-issue-size ${issue.id}'),
                  openLink: model.settings.host.openLink,
                  noRunHere: model.places.noRunHere,
                ),
              ),
          ],
        ),
      ),
    );
  }
}

/// The open issues of the project's repositories that are no items of the project, each with its tracker link, its
/// author and an Add; the title, the author's login and association are shown as plain text, and only an HTTPS link
/// opens.
class UnlistedColumn extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const UnlistedColumn({required this.model, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  /// The board shown.
  ProjectBoard get board => model.board;

  /// The open issues of the project's repositories that are no items of the project, each with its tracker link, its
  /// author and an Add; the title, the author's login and association are shown as plain text, and only an HTTPS link
  /// opens.
  @override
  Widget build(BuildContext context) {
    final issues = board.unlisted;
    return SizedBox(
      key: const Key('planning-unlisted'),
      width: PlanningStyle.column,
      // The column has no color of its own to pin its name on, so its name stands above what scrolls.
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Text('Issues not on the project'),
          Expanded(
            child: CustomScrollView(
              slivers: [
                SliverList.builder(
                  itemCount: issues.length,
                  itemBuilder: (context, index) {
                    final issue = issues[index];
                    final open = planningWebAction(
                      'Open ${issue.story ? 'story' : 'issue'} ${issue.id} in browser',
                      issue.link,
                      model.settings.host.openLink,
                      onError: board.reportActionProblem,
                    );
                    return Card(
                      key: Key('planning-unlisted ${issue.id}'),
                      child: Padding(
                        padding: const EdgeInsets.all(Space.small),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Row(
                              children: [
                                Expanded(
                                  child: Text(
                                    '${planningLine(issue.id)}  ${planningLine(issue.title)}',
                                    maxLines: 3,
                                    overflow: TextOverflow.ellipsis,
                                  ),
                                ),
                                IconButton(
                                  key: Key('planning-unlisted-open ${issue.id}'),
                                  tooltip: open.available ? open.label : open.unavailable,
                                  onPressed: open.available ? open.run : null,
                                  icon: const Icon(Icons.open_in_new, size: PlanningStyle.rowIcon),
                                ),
                              ],
                            ),
                            Row(
                              children: [
                                Expanded(
                                  child: Text(
                                    [
                                      issue.story ? 'Story' : 'Issue',
                                      if (issue.authorName.isNotEmpty) 'by ${planningLine(issue.authorName)}',
                                      if (issue.authorStanding.isNotEmpty) planningLine(issue.authorStanding),
                                    ].join('  '),
                                    key: Key('planning-unlisted-author ${issue.id}'),
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                  ),
                                ),
                                TextButton(
                                  key: Key('planning-unlisted-add ${issue.id}'),
                                  onPressed: board.takesMoves && !board.holdsMoves && !board.actionBusy
                                      ? () => unawaited(
                                          board.addUnlistedIssue(issue.id, revision: board.snapshot?.revision),
                                        )
                                      : null,
                                  child: Text(
                                    board.listing != issue.id
                                        ? 'Add'
                                        : board.looksUpSave('addUnlistedIssue')
                                        ? 'Looking up the save…'
                                        : 'Adding…',
                                  ),
                                ),
                              ],
                            ),
                          ],
                        ),
                      ),
                    );
                  },
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

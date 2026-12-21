import 'package:flutter/foundation.dart' show listEquals;
import 'package:flutter/material.dart';

import '../board_models.dart';
import '../planning_board.dart';
import 'actions.dart';
import 'board_drag.dart';
import 'board_marks.dart';
import 'board_open_work.dart';
import 'board_places.dart';
import 'board_view_model.dart';
import 'planning_correction.dart';
import 'planning_detail_widgets.dart';
import 'planning_issue_row.dart';
import '../../shared/ui/style.dart';

/// [story]'s card as last built, built anew only when something it shows changed.
Widget boardCard(BuildContext context, BoardViewModel model, BoardStory story) {
  final board = model.board;
  final inputs = <Object?>[
    board,
    story,
    Theme.of(context),
    board.preferences.expandedStories.contains(story.id),
    model.foundIn(story).join(' '),
    ...model.places.lines(story),
    [for (final issue in story.issues) model.places.noRunHere(issue)].join(' '),
    board.pending[story.id],
    board.movingWords(story.id),
    board.refusalOf(story.id),
    [for (final issue in story.issues) board.refusalOf('issue ${issue.id}')].join('\n'),
    board.holdsMoves,
    board.snapshot?.revision,
    board.pendingPriorities[story.id],
    board.priorityUnavailable(story.id),
    _rules(board, story).join('\n'),
    board.saving,
    board.live,
    board.takesMoves,
    model.filter.known,
    model.filter.offered,
    model.chosen?.contains(story.id),
    for (final action in model.places.actions(model.context, story, open: () {})) ...[
      action.id,
      action.unavailable,
      action.wayOn?.label,
    ],
  ];
  final built = model.cards[story.id];
  if (built != null && listEquals(built.$1, inputs)) return built.$2;
  final card = StoryCard(model: model, story: story);
  model.cards[story.id] = (inputs, card);
  return card;
}

/// What the story and its issues break of the stories' rules, so a closed card tells what its issue rows mark.
List<String> _rules(ProjectBoard board, BoardStory story) => [
  ...board.rulesOf(story.id),
  for (final issue in story.issues) ...board.rulesOf(issue.id),
];

/// A story's card: its header with the marks, its title, open work, its work, and its issues once opened.
class StoryCard extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const StoryCard({required this.model, required this.story, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final BoardStory story;

  /// The board shown.
  ProjectBoard get board => model.board;

  /// A line that fills a place of the card, drawn by its kind; one that leads to Needs you is a button.
  Widget _line(BuildContext context, BoardLine line) {
    final key = line.key == null ? null : Key(line.key!);
    if (line.kind == BoardLineKind.warning) {
      return TextButton.icon(
        key: key,
        onPressed: model.settings.onNeedsYou,
        icon: const Icon(Icons.warning_amber, size: PlanningStyle.mark),
        label: Text(line.texts.join(' ')),
      );
    }
    final note = line.kind == BoardLineKind.note;
    final lines = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [for (final text in line.texts) Text(text, style: note ? Theme.of(context).textTheme.bodySmall : null)],
    );
    if (line.needsYou) return TextButton(key: key, onPressed: model.settings.onNeedsYou, child: lines);
    return Padding(
      key: key,
      padding: note ? const EdgeInsets.only(top: Space.small) : EdgeInsets.zero,
      child: lines,
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final found = model.foundIn(story);
    // A found issue opens its list while the search stands, without changing the person's own choice.
    final open = board.preferences.expandedStories.contains(story.id) || found.isNotEmpty;
    return dragCard(
      model,
      story,
      Card(
        key: Key(model.cardKey(story)),
        margin: const EdgeInsets.only(bottom: Space.small),
        child: InkWell(
          key: Key('planning-story ${story.id}'),
          onTap: model.opens(story) ? () => model.settings.onStory(story.id) : null,
          child: Padding(
            padding: const EdgeInsets.all(Space.normal),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    if (model.chosen case final chosen? when model.opens(story))
                      Checkbox(
                        key: Key('planning-analyze-check ${story.id}'),
                        value: chosen.contains(story.id),
                        semanticLabel: 'Analyze ${planningLine(story.id)}',
                        onChanged: (_) => model.toggleChosen(story.id),
                      ),
                    Expanded(
                      child: _StoryHeader(model: model, story: story),
                    ),
                    StoryMenu(model: model, story: story),
                  ],
                ),
                const SizedBox(height: Space.small),
                Text(planningLine(story.title)),
                if (model.filter.offered) ...[
                  const SizedBox(height: Space.small),
                  CardOpenWork(model: model, story: story),
                ],
                if (board.movingWords(story.id) case final words?) Text(words),
                if (board.refusalOf(story.id) case final words?)
                  Text(
                    words,
                    key: Key('planning-card-refused ${story.id}'),
                    style: TextStyle(color: theme.colorScheme.error),
                  ),
                if (board.pendingPriorities[story.id] case final priority?)
                  Text('Priority $priority pending', key: Key('planning-priority-pending ${story.id}')),
                ...[
                  for (final line in model.places.lines(story)) _line(context, line),
                  if (!story.issuesReported)
                    const Text('Issues not reported')
                  else
                    TextButton(
                      key: Key('planning-expand ${story.id}'),
                      onPressed: story.issues.isEmpty ? null : () => board.expand(story.id),
                      style: TextButton.styleFrom(padding: EdgeInsets.zero),
                      child: Row(
                        key: Key('planning-issues ${story.id}'),
                        children: [
                          Icon(open ? Icons.expand_more : Icons.chevron_right, size: PlanningStyle.mark),
                          Expanded(
                            child: Text(
                              story.issues.isEmpty
                                  ? 'no issues yet'
                                  : '${story.issues.length} ${story.issues.length == 1 ? 'issue' : 'issues'}'
                                        '${story.rejectedIssues > 0 ? ' · ${story.rejectedIssues} Rejected' : ''}',
                            ),
                          ),
                          if (story.workIssues.isNotEmpty && story.completedIssues != null) ...[
                            SizedBox(
                              width: PlanningStyle.progress,
                              child: LinearProgressIndicator(
                                value: story.completedIssues! / story.workIssues.length,
                                semanticsLabel: 'Issues in Review or Finished',
                              ),
                            ),
                            const SizedBox(width: Space.tight),
                            Text('${story.completedIssues}/${story.workIssues.length}'),
                          ],
                        ],
                      ),
                    ),
                  if (story.issuesReported && story.completedIssues == null) const Text('Issue progress not reported'),
                  if (open)
                    for (final (index, issue) in story.issues.indexed)
                      Padding(
                        key: Key(issueKey(story, index)),
                        padding: const EdgeInsets.only(top: Space.small),
                        child: markFound(
                          context,
                          found.contains(issue.id) ? issue.id : null,
                          BoardIssueRow(
                            issue: issue,
                            noRunHere: model.places.noRunHere(issue),
                            refusal: board.refusalOf('issue ${issue.id}'),
                            rules: board.rulesOf(issue.id),
                            onOpen: () => model.settings.onIssue(story.id, issue.id),
                            menu: planningIssueMenu(board, issue),
                            sizeBadge: sizeBadge(context, issue.size, key: 'planning-issue-size ${issue.id}'),
                            correction: planningCorrectionOffer(
                              board: board,
                              id: issue.id,
                              story: false,
                              state: issue.state,
                              warnings: issue.warnings,
                              link: issue.link,
                              openLink: model.settings.host.openLink,
                            ),
                          ),
                        ),
                      ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// The card's header line: the story's id and marks, standing as they do without labels, and its labels on one line in
/// the room they leave, none when that is too little for a chip; so labels never add a line to the header.
class _StoryHeader extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const _StoryHeader({required this.model, required this.story});

  /// What the board page shares.
  final BoardViewModel model;
  final BoardStory story;

  /// The board shown.
  ProjectBoard get board => model.board;

  /// The card's header line: the story's id and marks, standing as they do without labels, and its labels on one line
  /// in the room they leave, none when that is too little for a chip; so labels never add a line to the header.
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final marks = Wrap(
      spacing: Space.small,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        Text(planningLine(story.id), style: theme.textTheme.labelMedium),
        priorityBadge(context, story.priority ?? ''),
        ?planningRuleMark(_rules(board, story), key: Key('planning-rule ${story.id}')),
        ?planningWarningMark(story.warnings, key: Key('planning-warned ${story.id}')),
        ?planningCorrectionOffer(
          board: board,
          id: story.id,
          story: true,
          state: story.state,
          warnings: story.warnings,
          link: story.link,
          openLink: model.settings.host.openLink,
        ),
        ?sizeBadge(context, story.size, key: 'planning-size ${story.id}'),
      ],
    );
    final labels = planningLabelsLine(story.id, story.labels);
    if (labels == null) return marks;
    return LayoutBuilder(
      builder: (context, constraints) => Row(
        children: [
          // The marks take what they need of the whole line; the labels take the rest.
          ConstrainedBox(
            constraints: BoxConstraints(maxWidth: constraints.maxWidth),
            child: marks,
          ),
          Expanded(
            child: Padding(
              padding: const EdgeInsetsDirectional.only(start: Space.small),
              child: labels,
            ),
          ),
        ],
      ),
    );
  }
}

/// A story's menu of work on it: start, stop, read again and its priority.
class StoryMenu extends StatelessWidget {
  /// Takes the page's shared model, the story and whether the button takes only its icon's room.
  const StoryMenu({required this.model, required this.story, this.dense = false, super.key});

  /// What the board page shares.
  final BoardViewModel model;

  /// The story the menu works on.
  final BoardStory story;

  /// Whether the button takes only its icon's room, as in a folded column.
  final bool dense;

  @override
  Widget build(BuildContext context) => BoardActionMenu(
    key: Key('planning-menu ${story.id}'),
    dense: dense,
    tooltip: 'Work on ${planningLine(story.id)}',
    actions: model.actions(story),
    current: () => model.actions(story),
  );
}

/// The key of [story]'s issue row at [index]: by its id, and for an id the list holds twice by its repository and
/// place too, so no two rows share a key.
String issueKey(BoardStory story, int index) {
  final issue = story.issues[index];
  return story.issues.where((other) => other.id == issue.id).length > 1
      ? 'planning-issue ${story.id} ${issue.id} ${issue.repository} $index'
      : 'planning-issue ${story.id} ${issue.id}';
}

/// Marks the row of the issue [found] by the search with a highlighted background; any other row stays as it is.
Widget markFound(BuildContext context, String? found, Widget row) => found == null
    ? row
    : DecoratedBox(
        key: Key('planning-issue-found $found'),
        decoration: BoxDecoration(
          color: Theme.of(context).colorScheme.secondaryContainer,
          borderRadius: BorderRadius.circular(Space.tight),
        ),
        child: row,
      );

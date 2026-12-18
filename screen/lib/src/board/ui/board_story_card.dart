import 'package:flutter/foundation.dart' show listEquals;
import 'package:flutter/material.dart';

import '../board_models.dart';
import '../planning_board.dart';
import '../../plans/board_runs.dart';
import 'actions.dart';
import 'board_drag.dart';
import 'board_marks.dart';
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
    board.runs.read,
    Theme.of(context),
    board.preferences.expandedStories.contains(story.id),
    model.foundIn(story).join(' '),
    model.workWords(story),
    model.needsYou(story),
    board.pending[story.id],
    board.movingWords(story.id),
    board.refusalOf(story.id),
    [for (final issue in story.issues) board.refusalOf('issue ${issue.id}')].join('\n'),
    board.holdsMoves,
    board.snapshot?.revision,
    board.pendingPriorities[story.id],
    board.priorityUnavailable(story.id),
    board.rulesOf(story.id).join('\n'),
    board.saving,
    board.live,
    board.takesMoves,
    model.startUnavailable(story),
    board.runs.startHold(story)?.attention,
    model.stopUnavailable(story),
  ];
  final built = model.cards[story.id];
  if (built != null && listEquals(built.$1, inputs)) return built.$2;
  final card = StoryCard(model: model, story: story);
  model.cards[story.id] = (inputs, card);
  return card;
}

/// A story's card: its header with the marks, its title, its work, and its issues once opened.
class StoryCard extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const StoryCard({required this.model, required this.story, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final BoardStory story;

  /// The board shown.
  ProjectBoard get board => model.board;

  Widget _reading() {
    final reading = story.issues.where((issue) => issue.state == 'Reading' || issue.state == 'Reworking');
    final stopped =
        !board.runs.attentionSeen(story) && story.issues.any((issue) => board.runs.issueWork(issue.id).readingStopped);
    final lines = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        for (final work in reading.map((issue) => board.runs.issueWork(issue.id)))
          Text('reading ${work.rounds ?? '?'} of ${work.roundsMost ?? '?'}'),
        if (stopped) const Text('stopped in Reading - needs you'),
      ],
    );
    final key = Key('planning-reading ${story.id}');
    return stopped
        ? TextButton(key: key, onPressed: model.settings.onNeedsYou, child: lines)
        : KeyedSubtree(key: key, child: lines);
  }

  /// A warning mark leading to Needs you, where the work stopped and needs the person.
  Widget _warning() => TextButton.icon(
    key: Key('planning-warning ${story.id}'),
    onPressed: model.settings.onNeedsYou,
    icon: const Icon(Icons.warning_amber, size: PlanningStyle.mark),
    label: const Text('needs you'),
  );

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final found = model.foundIn(story);
    // A found issue opens its list while the search stands, without changing the person's own choice.
    final open = board.preferences.expandedStories.contains(story.id) || found.isNotEmpty;
    final work = model.workWords(story);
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
                    Expanded(
                      child: _StoryHeader(model: model, story: story),
                    ),
                    StoryMenu(model: model, story: story),
                  ],
                ),
                const SizedBox(height: Space.small),
                Text(planningLine(story.title)),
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
                  if (work != null && work.isNotEmpty)
                    Padding(
                      padding: const EdgeInsets.only(top: Space.small),
                      child: Text(work, style: theme.textTheme.bodySmall),
                    ),
                  if (story.issues.any(
                    (issue) =>
                        issue.state == 'Reading' ||
                        issue.state == 'Reworking' ||
                        board.runs.issueWork(issue.id).readingStopped,
                  ))
                    _reading(),
                  if (model.raised(story)) _warning(),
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
                            noRunHere: board.runs.issueWork(issue.id).noRunHere,
                            refusal: board.refusalOf('issue ${issue.id}'),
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
        ?planningRuleMark(board.rulesOf(story.id), key: Key('planning-rule ${story.id}')),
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

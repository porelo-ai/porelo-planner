import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;

import '../board_models.dart';
import '../planning_board.dart';
import 'board_drag.dart';
import 'board_marks.dart';
import 'board_story_card.dart';
import 'board_view_model.dart';
import 'label_symbols.dart';
import '../../shared/ui/style.dart';

/// A story in a folded phase: its priority, id, size and marks on one line.
class StoryTile extends StatelessWidget {
  /// Takes the page's shared model and what this area shows.
  const StoryTile({required this.model, required this.story, super.key});

  /// What the board page shares.
  final BoardViewModel model;
  final Story story;

  /// The board shown.
  ProjectBoard get board => model.board;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(bottom: Space.tight),
    child: dragCard(
      model,
      story,
      InkWell(
        key: Key('planning-story ${story.id}'),
        onTap: model.opens(story) ? () => model.settings.onStory(story.id) : null,
        child: Tooltip(
          message: [
            planningLine('${story.id} — ${story.title} (${story.priority})'),
            ?planningLabelNames(story.labels),
          ].join('\n'),
          child: Container(
            key: Key(model.cardKey(story)),
            padding: const EdgeInsets.all(Space.tight),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    // One width for every mark, so the numbers and menus stand in line.
                    SizedBox(
                      width: PlanningStyle.foldedMark,
                      child: Align(
                        alignment: Alignment.centerLeft,
                        child: story.priority.isEmpty && board.noPriorities
                            ? null
                            : priorityBadge(context, story.priority, mark: true),
                      ),
                    ),
                    // A folded column is too narrow for every whole id; the tooltip names the whole id.
                    Expanded(
                      child: Text(
                        planningLine(board.snapshot?.storyNames[story.id] ?? story.id),
                        softWrap: false,
                        overflow: TextOverflow.fade,
                      ),
                    ),
                    ?sizeBadge(context, story.sizeName, key: 'planning-size ${story.id}'),
                    if (model.places.needsYou(story))
                      Icon(
                        Icons.warning_amber,
                        key: Key('planning-needs-you ${story.id}'),
                        size: PlanningStyle.mark,
                        semanticLabel: 'needs you',
                      ),
                    StoryMenu(model: model, story: story, dense: true),
                  ],
                ),
                if (board.movingWords(story.id) case final words?) Text(words),
              ],
            ),
          ),
        ),
      ),
    ),
  );
}

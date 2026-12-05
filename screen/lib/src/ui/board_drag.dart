import 'package:flutter/material.dart';

import '../models.dart';
import '../planning_board.dart';
import 'board_marks.dart';
import 'board_view_model.dart';
import 'style.dart';

/// [child] as a part of [state] a card may be dropped on: its heading and each of its cards.
Widget dropOn(BoardViewModel model, PlanState state, Widget child, {Key? key}) => DragTarget<CardDrag>(
  key: key,
  onWillAcceptWithDetails: (details) {
    final accepted = model.accepts(state, details.data);
    if (accepted) model.hovered.value = state.name;
    return accepted;
  },
  onLeave: (_) {
    if (model.hovered.value == state.name) model.hovered.value = null;
  },
  onAcceptWithDetails: (details) => model.dropped(state, details.data),
  builder: (context, candidates, rejected) => child,
);

// The data is taken when the drag starts, so the drop carries the board the person saw then.
Widget dragCard(BoardViewModel model, PlanStory story, Widget child) => Draggable<CardDrag>(
  data: (story: story.id, revision: model.board.snapshot?.revision ?? ''),
  // A card under the pointer may leave the view while it is dragged, and its target then says nothing.
  onDragEnd: (_) => model.hovered.value = null,
  // A story the planner holds where it stands takes no drag; one held in a state the workflow lacks may leave it.
  maxSimultaneousDrags:
      model.board.waitsOnItsSave(story.id) ||
          !model.board.takesMoves ||
          model.board.heldInPlace(story.state, story.warnings)
      ? 0
      : 1,
  feedback: Material(
    elevation: Space.tight,
    child: Padding(padding: const EdgeInsets.all(Space.small), child: Text(planningLine(story.id))),
  ),
  childWhenDragging: Opacity(opacity: PlanningStyle.stale, child: child),
  child: child,
);

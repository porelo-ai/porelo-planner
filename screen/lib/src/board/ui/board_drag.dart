import 'package:flutter/material.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../planning_board.dart';
import 'board_marks.dart';
import 'board_view_model.dart';
import '../../shared/ui/style.dart';

/// [child] as a place a card may be dropped on to enter [state]: a working state's heading or a box; [hover] names the
/// place while a card it takes is held over it. The Reopen box ([reopen]) takes only a closed story, into the first
/// state whatever its kind.
Widget dropOn(
  BoardViewModel model,
  planner.State state,
  Widget child, {
  Key? key,
  String? hover,
  bool reopen = false,
}) => DragTarget<CardDrag>(
  key: key,
  onWillAcceptWithDetails: (details) {
    final accepted = reopen ? model.acceptsReopen(details.data) : model.accepts(state, details.data);
    if (accepted) model.hovered.value = hover ?? state.name;
    return accepted;
  },
  onLeave: (_) {
    if (model.hovered.value == (hover ?? state.name)) model.hovered.value = null;
  },
  onAcceptWithDetails: (details) => reopen ? model.droppedReopen(details.data) : model.dropped(state, details.data),
  builder: (context, candidates, rejected) => child,
);

// The data is taken when the drag starts, so the drop carries the board the person saw then.
Widget dragCard(BoardViewModel model, Story story, Widget child) => Draggable<CardDrag>(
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

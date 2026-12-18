/// The board and the plans as two building blocks of the window, which [planningBlocks] gives over one connection to each
/// machine's planner. They bring their pages, their entries, their rows in Needs you and the opening of the tasks the
/// planner started; they start and report none.
///
/// The window gives them what `porelo_block` names and nothing else. The package imports nothing of the window and opens
/// no dialog of the desktop's own; its colors come from the window's theme.
library;

export 'src/block/board_block.dart' show BoardBlock;
export 'src/block/planning_blocks.dart' show planningBlocks;
export 'src/block/plans_block.dart' show PlansBlock;
export 'src/board/board_place.dart' show BoardPlace, PlanningFilter;
export 'src/plans/plans_place.dart' show PlansPlace, PlansView;

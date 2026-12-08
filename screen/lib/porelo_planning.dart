/// The planning screen as one building block of the window: [PlanningBlock], which brings its pages, its entries, its
/// rows in Needs you and the opening of the tasks the planner started; it starts and reports none.
///
/// The window gives it what `porelo_block` names and nothing else. The package imports nothing of the window and opens
/// no dialog of the desktop's own; its colors come from the window's theme.
library;

export 'src/block/planning_block.dart' show PlanningBlock;

/// The planning screen: a project's stories and issues by state, their unsaved moves, and the start of their work.
///
/// The window gives it a `PlanningClient` to read and write through, and takes part through a few hooks: how a
/// start reaches it (`PlanningStartTask`), what the screen shows of a run (`PlanningTaskChanges`), the agents a start
/// may choose (`PlanningAgents`), where the screen stands (`PlanningHost`) and, where the window offers it, how a
/// forge token reaches the vault (`PlanningForgeAccess`), how a locked vault is opened (`PlanningVaultUnlock`) and the
/// folder dialog that chooses a local project's planning directory (`PlanningChooseDirectory`). The package imports
/// nothing of the window and opens no dialog of the desktop's own; its colors come from the window's theme.
library;

export 'package:porelo_block/porelo_block.dart' show BlockAgent, BlockAgents;

export 'src/block/planning_block.dart';
export 'src/client.dart';
export 'src/forge_access_offer.dart';
export 'src/hooks.dart';
export 'src/issue_filter.dart';
export 'src/items_directory.dart';
export 'src/open_work_filter.dart';
export 'src/http/planner_source.dart';
export 'src/models.dart';
export 'src/planning_board.dart';
export 'src/planning_detail.dart';
export 'src/planning_limits.dart';
export 'src/run_attention.dart';
export 'src/story_work.dart';
export 'src/story_work_order.dart';
export 'src/task_runs.dart' show PlanningTaskReports;
export 'src/ui/actions.dart';
export 'src/ui/board_filter.dart';
export 'src/ui/held_saves.dart';
export 'src/ui/open_work_figures.dart';
export 'src/ui/planning_detail_widgets.dart';
export 'src/ui/planning_move_warning.dart';
export 'src/ui/planning_open_work.dart';
export 'src/ui/planning_issue_view.dart';
export 'src/ui/planning_story_view.dart';
export 'src/ui/planning_text.dart';
export 'src/ui/planning_view.dart';
export 'src/ui/story_work_attention.dart';
export 'src/ui/story_work_wizard.dart' show PlanningModelField, StoryWorkWizard;
export 'src/ui/style.dart';
export 'src/vault_unlock_offer.dart';

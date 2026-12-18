import 'package:porelo_block/porelo_block.dart';

import '../plans/planning_client.dart';
import 'board_block.dart';
import 'planning_core.dart';
import 'plans_block.dart';

/// The board's and the plans' block, the board first, each asking the window through the host [hostOf] answers for its
/// id, over one connection to each machine's planner, which lives until the second of them is disposed. [client] is
/// the planner both draw in place of this account's own, such as the stand-in, and [othersOf] hands the planner of each
/// other machine they open; the blocks never dispose either.
List<Block> planningBlocks(
  BlockHost Function(String id) hostOf, {
  PlanningClient? client,
  PlanningClient Function(String machine)? othersOf,
}) {
  final board = hostOf(BoardBlock.blockId);
  final plans = hostOf(PlansBlock.blockId);
  final core = PlanningCore(board: board, plans: plans, client: client, othersOf: othersOf);
  return [BoardBlock.over(core, board), PlansBlock.over(core, plans)];
}

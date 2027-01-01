import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../board_models.dart';
import '../planning_board.dart';

/// What a workflow state means to the person, as the screen draws it; a workflow names its states itself, so a state
/// the screen cannot place is [other] and drawn with a neutral mark.
enum StateGroup {
  /// An idea, not yet accepted for work.
  idea,

  /// In pre-analysis, analysis or estimation.
  analysis,

  /// Estimated, waiting to be planned.
  estimated,

  /// In the backlog, ready to be built.
  backlog,

  /// Being built, read or reworked.
  implementing,

  /// Left to build, but an open issue blocks it.
  blocked,

  /// Waiting for the person's review.
  review,

  /// Finished.
  done,

  /// Rejected.
  rejected,

  /// A state the screen cannot place.
  other,
}

/// The states the planner's names place, beside what the state kind and the work rules say.
const _named = {
  'New': StateGroup.idea,
  'Accepted': StateGroup.idea,
  'In analysis': StateGroup.analysis,
  'Analyzed': StateGroup.analysis,
  'Under estimation': StateGroup.analysis,
  'Estimated': StateGroup.estimated,
  'Backlog': StateGroup.backlog,
  'Rejected': StateGroup.rejected,
};

/// The states that wait for the person's review: the one [planningStoryReviewState] names, or none. An earlier work's
/// end, such as an analysis's, waits for the person's next step and shows by its own state, never as review.
Set<String> planningReviewStates(BoardSnapshot? snapshot) => {?planningStoryReviewState(snapshot)};

/// The state a story waits in for the person's review, the one the project's workflow marks so; null when the board
/// reports none. Only a story as a whole is reviewed, so only a story in this state needs the person's review.
String? planningStoryReviewState(BoardSnapshot? snapshot) =>
    snapshot?.states.where((state) => state.review).firstOrNull?.name;

/// What [state] means, with [review] the states that wait for the person's review; review and a closed kind go
/// before a name, so a workflow that names its states differently is still placed where its kinds allow.
StateGroup planningStateKind(planner.State state, Set<String> review) {
  if (review.contains(state.name)) return StateGroup.review;
  final named = _named[state.name];
  if (state.kind == 'CLOSED') return named == StateGroup.rejected ? named! : StateGroup.done;
  // Being built is the planner's working kind alone: a state the workflow does not mark working waits, whatever its name.
  // The pre-analysis is worked on too, but nothing is built in it.
  if (state.isPreAnalysis) return StateGroup.analysis;
  if (state.kind == 'WORKING') return StateGroup.implementing;
  if (named != null && named != StateGroup.rejected) return named;
  return StateGroup.other;
}

/// What the state is called in a legend or a hint.
String planningStateKindLabel(StateGroup kind) => switch (kind) {
  StateGroup.idea => 'Idea',
  StateGroup.analysis => 'In analysis',
  StateGroup.estimated => 'Estimated',
  StateGroup.backlog => 'Backlog',
  StateGroup.implementing => 'Implementing',
  StateGroup.blocked => 'Blocked',
  StateGroup.review => 'Review',
  StateGroup.done => 'Finished',
  StateGroup.rejected => 'Rejected',
  StateGroup.other => 'Other state',
};

/// The color of a state's mark: the design's on a light theme, lightened to read on a dark one.
Color planningStateColor(StateGroup kind, ColorScheme scheme) {
  final light = switch (kind) {
    StateGroup.idea => const Color(0xFF8A8F98),
    StateGroup.analysis => const Color(0xFF6C5BB5),
    StateGroup.estimated => const Color(0xFF3F6AA8),
    StateGroup.backlog => const Color(0xFF5F6B7A),
    StateGroup.implementing => const Color(0xFFB85400),
    StateGroup.blocked => const Color(0xFFB3261E),
    StateGroup.review => const Color(0xFF0B6E99),
    StateGroup.done => const Color(0xFF2E7D32),
    StateGroup.rejected => const Color(0xFF8A8F98),
    StateGroup.other => const Color(0xFF5F6B7A),
  };
  return scheme.brightness == Brightness.light ? light : Color.lerp(light, Colors.white, 0.4)!;
}

/// The icon of a state, with a neutral mark for a state the screen cannot place.
IconData planningStateIconData(StateGroup kind) => switch (kind) {
  StateGroup.idea => Icons.lightbulb_outline,
  StateGroup.analysis => Icons.search,
  StateGroup.estimated => Icons.straighten,
  StateGroup.backlog => Icons.layers_outlined,
  StateGroup.implementing => Icons.construction,
  StateGroup.blocked => Icons.block,
  StateGroup.review => Icons.visibility_outlined,
  StateGroup.done => Icons.check_circle_outline,
  StateGroup.rejected => Icons.cancel_outlined,
  StateGroup.other => Icons.radio_button_unchecked,
};

/// A state's icon in its color, named for a screen reader.
class StateGroupIcon extends StatelessWidget {
  /// Takes the state's meaning and the icon's size.
  const StateGroupIcon(this.kind, {this.size = 16, super.key});

  /// What the state means.
  final StateGroup kind;

  /// The icon's size.
  final double size;

  @override
  Widget build(BuildContext context) => Icon(
    planningStateIconData(kind),
    size: size,
    color: planningStateColor(kind, Theme.of(context).colorScheme),
    semanticLabel: planningStateKindLabel(kind),
  );
}

/// Whether the counts of [board]'s stories and issues are shown: while its watch is live or a Reload opens it anew, so
/// the last board of a planner that stopped answering is never told as what stands now.
bool planningFiguresKnown(ProjectBoard board) => board.live || board.reopening;

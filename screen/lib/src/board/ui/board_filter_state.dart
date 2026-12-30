import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;

import '../../shared/hooks.dart';
import '../board_models.dart';
import '../board_place.dart';
import '../planning_board.dart';
import 'board_filter.dart';
import 'board_marks.dart';
import 'planning_state_kind.dart';

/// One story filter as the dropdown and the segment show it: null for All.
typedef FilterEntry = ({PlanningFilter? filter, String label, String number, String hint, StateGroup? kind});

/// The story filter of the board page: what the workflow offers, which filter is applied, and which cards it
/// keeps, read anew with each build of the board.
class BoardFilterState {
  /// Takes the board whose cards the filter keeps or hides.
  BoardFilterState(this.board);

  /// The board filtered.
  final ProjectBoard board;

  /// The workflow's filters over the snapshot last read.
  WorkflowFilter byWorkflow = WorkflowFilter(const [], const {});

  /// The filter the board can use of the one the place asks for, or null.
  PlanningFilter? chosen;

  BoardSnapshot? _read;

  /// Whether the board says where its issues stand now.
  bool known = false;

  /// Whether the planner sent a whole board, so there is something to filter and sum up.
  bool offered = false;

  /// The filter applied to the cards: none while the board is not live, so no story is hidden by where its issues
  /// stood.
  PlanningFilter? get applied => known ? chosen : null;

  /// The filter last reported back as unusable, so it is reported once.
  PlanningFilter? fellBack;

  /// Each state's cards under the applied filter, with the cards and filter they were taken from.
  final Map<String, (List<Story>, PlanningFilter?, List<Story>)> filtered = {};

  /// The cards of the state [name] the applied filter keeps.
  List<Story> shown(String name) {
    final cards = board.cards(name);
    final filter = applied;
    if (filter == null) return cards;
    final kept = filtered[name];
    if (kept != null && identical(kept.$1, cards) && kept.$2 == filter) return kept.$3;
    final shown = [
      for (final story in cards)
        if (byWorkflow.keeps(story, filter)) story,
    ];
    filtered[name] = (cards, filter, shown);
    return shown;
  }

  /// The columns at the board's end, one for each state no phase shows that a story the applied filter keeps, or an
  /// issue in no story, stands in: by the state's value, and no state last; each with its stories.
  List<({String state, List<Story> stories})> unplacedColumns() {
    final stories = <String, List<Story>>{};
    for (final story in board.unplaced) {
      if (byWorkflow.keeps(story, applied)) (stories[board.displayedState(story)] ??= []).add(story);
    }
    final states = {
      ...stories.keys,
      for (final state in board.noStoryUnplaced)
        if (noStoryShown(state)) state,
    }.toList()..sort((a, b) => a.isEmpty != b.isEmpty ? (a.isEmpty ? 1 : -1) : a.compareTo(b));
    return [for (final state in states) (state: state, stories: stories[state] ?? const [])];
  }

  /// Whether the card of issues in no story stands in the state [name]: under a filter only in the states it keeps,
  /// since those issues have no story that could match.
  bool noStoryShown(String name) => applied == null || byWorkflow.states(applied!).contains(name);

  /// Every story the board shows under its priority filter and search, before the story filter.
  List<Story> listed() {
    final placed = {for (final phase in board.phases) ...phase.states};
    final names = <String>{};
    return [
      for (final state in board.states)
        if (placed.contains(state.name) && names.add(state.name)) ...board.cards(state.name),
      ...board.unplaced,
    ];
  }

  /// Takes the place's filter for this board; one the workflow cannot use falls back to none, reported to the host.
  void read({required PlanningFilter? asked, required PlanningHost host, required bool Function() mounted}) {
    final snapshot = board.snapshot;
    if (!identical(snapshot, _read)) {
      _read = snapshot;
      byWorkflow = WorkflowFilter(
        board.states,
        planningReviewStates(snapshot),
        storyReview: planningStoryReviewState(snapshot),
        issues: [for (final story in board.stories) ...story.issues, ...board.noStory],
      );
      // A story may match anew while it stands as it was, since its blockers stand in other stories.
      filtered.clear();
    }
    offered = snapshot?.complete == true;
    known = offered && planningFiguresKnown(board);
    if (asked == null || board.snapshot?.statesReported != true || byWorkflow.usable(asked)) {
      chosen = asked;
      fellBack = null;
      return;
    }
    chosen = null;
    if (fellBack == asked) return;
    fellBack = asked;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted() && host.place is BoardPlace && (host.place as BoardPlace).filter == asked) {
        host.go((host.place as BoardPlace).filtered(null));
      }
    });
  }

  /// The story filters, each with the stories it keeps; while the board is not live no count is told.
  List<FilterEntry> entries() {
    final stories = listed();
    final counts = byWorkflow.counts(stories);
    String count(FilterCount? count) => !known || count == null
        ? '?'
        : count.partial
        ? '${count.stories}+'
        : '${count.stories}';
    String hint(PlanningFilter filter, FilterCount? count) {
      final states = byWorkflow.states(filter);
      final what = switch (filter) {
        PlanningFilter.blocked => 'issues an open issue blocks',
        PlanningFilter.review => '',
        _ => 'issues in ${states.map(planningLine).join(', ')}',
      };
      final stories = !known || count == null
          ? 'not known now'
          : '${count.stories} ${count.stories == 1 ? 'story' : 'stories'}'
                '${count.partial ? ', and ${count.unknown} whose issues are not all known' : ''}';
      if (filter == PlanningFilter.review) {
        return 'Stories in ${planningLine(byWorkflow.storyReview ?? 'review')}, waiting for your review: $stories';
      }
      return 'Stories with $what: $stories';
    }

    StateGroup? kind(PlanningFilter? filter) => switch (filter) {
      null => null,
      PlanningFilter.blocked => StateGroup.blocked,
      PlanningFilter.review => StateGroup.review,
      PlanningFilter.implementing => StateGroup.implementing,
      PlanningFilter.analysis => StateGroup.analysis,
      PlanningFilter.backlog => StateGroup.backlog,
      PlanningFilter.estimated => StateGroup.estimated,
      PlanningFilter.idea => StateGroup.idea,
    };

    return [
      (filter: null, label: 'All', number: '${stories.length}', hint: 'Every story: ${stories.length}', kind: null),
      for (final filter in byWorkflow.filters)
        (
          filter: filter,
          label: switch (filter) {
            PlanningFilter.review => 'Needs your review',
            PlanningFilter.blocked => 'Blocked',
            PlanningFilter.implementing => 'Implementing',
            PlanningFilter.analysis => 'In analysis',
            PlanningFilter.backlog => 'Backlog',
            PlanningFilter.estimated => 'Estimated',
            PlanningFilter.idea => 'Idea',
          },
          number: count(counts[filter]),
          hint: hint(filter, counts[filter]),
          kind: kind(filter),
        ),
    ];
  }
}

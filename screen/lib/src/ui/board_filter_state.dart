import 'package:flutter/material.dart';

import '../hooks.dart';
import '../models.dart';
import '../planning_board.dart';
import 'board_filter.dart';
import 'board_marks.dart';
import 'open_work_figures.dart';

/// One story filter as the dropdown and the segment show it: null for All.
typedef FilterEntry = ({PlanningFilter? filter, String label, String number, String hint, PlanningStateKind? kind});

/// The open-work filter of the board page: what the workflow offers, which filter is applied, and which cards it
/// keeps, read anew with each build of the board.
class BoardFilterState {
  /// Takes the board whose cards the filter keeps or hides.
  BoardFilterState(this.board);

  /// The board filtered.
  final PlanningBoard board;

  /// The workflow's filters, read anew with each build of the board.
  PlanningBoardFilter byWorkflow = PlanningBoardFilter(const [], const {});

  /// The filter the board can use of the one the place asks for, or null.
  PlanningFilter? chosen;

  /// Whether the board's figures say what is open now.
  bool known = false;

  /// Whether the planner counts open work at all: it sent figures, or a move made the figures it sent stale until the
  /// next read; a planner that counts none gets no filter row, summary or card figures.
  bool offered = false;

  /// The filter applied to the cards: none while the figures are stale, so no story is kept or hidden by them.
  PlanningFilter? get applied => known ? chosen : null;

  /// The filter last reported back as unusable, so it is reported once.
  PlanningFilter? fellBack;

  /// Each state's cards under the applied filter, with the cards and filter they were taken from.
  final Map<String, (List<PlanStory>, PlanningFilter?, List<PlanStory>)> filtered = {};

  /// The cards of the state [name] the applied filter keeps.
  List<PlanStory> shown(String name) {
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
  List<({String state, List<PlanStory> stories})> unplacedColumns() {
    final stories = <String, List<PlanStory>>{};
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
  /// since those issues have no story whose figures could match.
  bool noStoryShown(String name) => applied == null || byWorkflow.states(applied!).contains(name);

  /// Every story the board shows under its priority filter and search, before the open-work filter.
  List<PlanStory> listed() {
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
    byWorkflow = PlanningBoardFilter(
      board.states,
      planningReviewStates(board.snapshot),
      storyReview: planningStoryReviewState(board.snapshot),
    );
    final snapshot = board.snapshot;
    offered =
        snapshot != null &&
        (snapshot.open != null ||
            snapshot.stories.any((story) => story.open != null) ||
            // Once the planner sent figures, the row stays, also where a board read later names none.
            offered);
    known = offered && planningFiguresKnown(board) && snapshot?.open != null;
    if (asked == null || board.snapshot?.statesReported != true || byWorkflow.usable(asked)) {
      chosen = asked;
      fellBack = null;
      return;
    }
    chosen = null;
    if (fellBack == asked) return;
    fellBack = asked;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted() && host.place.filter == asked) host.go(host.place.copyWith(filter: () => null));
    });
  }

  /// The story filters, each with the stories it keeps; while the figures are stale no count is told.
  List<FilterEntry> entries() {
    final stories = listed();
    final counts = byWorkflow.counts(stories);
    String count(PlanningFilterCount? count) => !known || count == null
        ? '?'
        : count.partial
        ? '${count.stories}+'
        : '${count.stories}';
    String hint(PlanningFilter filter, PlanningFilterCount? count) {
      final states = byWorkflow.states(filter);
      final what = switch (filter) {
        PlanningFilter.openWork => 'issues left to build',
        PlanningFilter.blocked => 'issues an open issue blocks',
        PlanningFilter.review => '',
        _ => 'issues in ${states.map(planningLine).join(', ')}',
      };
      final stories = !known || count == null
          ? 'not known now'
          : '${count.stories} ${count.stories == 1 ? 'story' : 'stories'}'
                '${count.partial ? ', and ${count.unknown} whose open work is not known' : ''}';
      if (filter == PlanningFilter.review) {
        return 'Stories in ${planningLine(byWorkflow.storyReview ?? 'review')}, waiting for your review: $stories';
      }
      return 'Stories with $what: $stories';
    }

    PlanningStateKind? kind(PlanningFilter? filter) => switch (filter) {
      null || PlanningFilter.openWork => null,
      PlanningFilter.blocked => PlanningStateKind.blocked,
      PlanningFilter.review => PlanningStateKind.review,
      PlanningFilter.implementing => PlanningStateKind.implementing,
      PlanningFilter.analysis => PlanningStateKind.analysis,
      PlanningFilter.backlog => PlanningStateKind.backlog,
      PlanningFilter.estimated => PlanningStateKind.estimated,
      PlanningFilter.idea => PlanningStateKind.idea,
    };

    return [
      (filter: null, label: 'All', number: '${stories.length}', hint: 'Every story: ${stories.length}', kind: null),
      for (final filter in byWorkflow.filters)
        (
          filter: filter,
          label: switch (filter) {
            PlanningFilter.openWork => 'Open work',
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

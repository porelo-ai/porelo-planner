import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../board_models.dart';
import '../planning_board.dart';
import 'actions.dart';
import 'board_filter_state.dart';
import 'board_scrolls.dart';
import '../board_place.dart';
import 'board_places.dart';
import 'board_settings.dart';
import 'new_issue_dialog.dart';

/// A card being dragged: its story and the board's revision when the drag began.
typedef CardDrag = ({String story, String revision});

/// What the board page shares among its areas: the board and what the window gives it, the filter, the scrolls, what
/// the person has opened, and what a story's card and menu can do. The page's state owns it and builds the areas from
/// it.
class BoardViewModel {
  /// Takes what the window gives the page, and the page's context, whether it stands and how it draws again.
  BoardViewModel({required this.settings, required this.context, required this.mounted, required this.rebuild}) {
    filter = BoardFilterState(board);
    search = TextEditingController(text: board.preferences.search);
    searchOpen = board.preferences.search.isNotEmpty;
    scrolls = BoardScrolls(
      board: board,
      shownOf: filter.shown,
      unplacedColumns: filter.unplacedColumns,
      cardKey: cardKey,
      context: context,
      mounted: mounted,
    );
  }

  /// What the window gives the page, taken anew with each build.
  BoardSettings settings;

  /// The page's own context.
  final BuildContext Function() context;

  /// Whether the page still stands.
  final bool Function() mounted;

  /// Draws the page again after [change].
  final void Function(VoidCallback change) rebuild;

  /// The board shown.
  ProjectBoard get board => settings.board;

  /// The story filter.
  late final BoardFilterState filter;

  /// The scrolls.
  late final BoardScrolls scrolls;

  /// The search field's text.
  late final TextEditingController search;

  /// The search field's focus. Opening the search asks for it outright: a field's autofocus takes no focus from another
  /// node, and the window's frame around the page holds it.
  final FocusNode searchFocus = FocusNode(debugLabel: 'board search');

  /// Whether the search field is open; it opens on its button, and stands open while a search is kept.
  late bool searchOpen;

  /// The project choice's key, replaced to put the choice back where it was after a refused leave.
  Key projectKey = UniqueKey();

  /// Whether the board's faults are listed in full.
  bool faultsOpen = false;

  /// Whether the planning notes are listed.
  bool rulesOpen = false;

  /// What the last new issue was given, shown until the next one.
  String? added;

  /// The stories chosen to analyze while the board stands in its mode Analyze stories; null outside it.
  Set<String>? chosen;

  /// Why the last analysis of the chosen stories was not made, shown until the next.
  String? analysisProblem;

  /// Whether the chosen stories' analysis is being made.
  bool analyzing = false;

  /// Turns the mode Analyze stories on, with no story chosen, or off.
  void choose(bool on) => rebuild(() {
    chosen = on ? <String>{} : null;
    analysisProblem = null;
  });

  /// Chooses [story] to analyze, or takes it out again.
  void toggleChosen(String story) => rebuild(() {
    final chosen = this.chosen;
    if (chosen != null && !chosen.remove(story)) chosen.add(story);
  });

  /// Makes the analysis of the chosen stories, in the board's order, and opens it; the mode ends once it is made.
  Future<void> analyzeChosen() async {
    final analyses = places.analyses;
    final chosen = this.chosen;
    if (analyses == null || chosen == null || chosen.isEmpty || analyzing) return;
    rebuild(() {
      analyzing = true;
      analysisProblem = null;
    });
    try {
      // Each once, though the board names a story twice.
      await analyses.analyze(
        {
          for (final story in board.stories)
            if (chosen.contains(story.id)) story.id,
        }.toList(),
      );
      if (mounted()) rebuild(() => this.chosen = null);
    } on Object catch (error) {
      if (mounted()) rebuild(() => analysisProblem = '$error');
    } finally {
      if (mounted()) rebuild(() => analyzing = false);
    }
  }

  /// The key of the warnings panel of a move asked, which is brought into view.
  final panel = GlobalKey();

  /// The move or correction asked last, so its panel is brought into view once.
  Object? asked;

  /// The state a dragged card is held over, so its box says where it would land.
  final hovered = ValueNotifier<String?>(null);

  /// Each card as last built, with what it was built from; a board of hundreds of cards is not built anew on
  /// every change, only the cards whose inputs changed.
  final Map<String, (List<Object?>, Widget)> cards = {};

  /// Shows the place's filter [asked] of the window's host.
  void pick(PlanningFilter? filter) {
    final host = settings.host;
    if (host.place case final BoardPlace place when place.filter != filter) host.go(place.filtered(filter));
  }

  /// Opens the search field with the cursor in it.
  void openSearch() {
    rebuild(() => searchOpen = true);
    searchFocus.requestFocus();
  }

  /// Ends the search: the field closes and the board shows every story again.
  void closeSearch() {
    search.clear();
    scrolls.searchFor('');
    rebuild(() => searchOpen = false);
  }

  /// Clears the search and keeps its field open, as Escape does in the other lists' filters.
  void clearSearch() {
    search.clear();
    scrolls.searchFor('');
    rebuild(() {});
  }

  /// Brings a newly asked move's warnings into view once, since they stand below everything else that scrolls.
  void showAsked() {
    final Object? now = board.question ?? board.correctionQuestion;
    if (identical(now, asked)) return;
    asked = now;
    if (asked == null) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      final shown = panel.currentContext;
      if (shown != null && shown.mounted) unawaited(Scrollable.ensureVisible(shown));
    });
  }

  Future<void> newIssue() async {
    rebuild(() => added = null);
    final id = await showDialog<String>(
      context: context(),
      barrierDismissible: false,
      builder: (_) => NewIssueDialog(board: board),
    );
    if (mounted() && id != null) rebuild(() => added = 'Added $id in state New.');
  }

  /// What fills the places of the board's pages.
  BoardPlaces get places => settings.places;

  /// What [story]'s menu offers: the actions that fill its place, then the board's own.
  List<BoardAction> actions(Story story) => [
    ...places.actions(context, story, open: () => settings.onStory(story.id)),
    readAnewAction(board, story.id),
    for (final priority in board.priorities) setPriorityAction(board, story, priority),
  ];

  /// Whether [story]'s card leads to its page: not without an id, nor for an id that names another story too, whose
  /// page no read by that id finds.
  bool opens(Story story) => story.id.isNotEmpty && !story.warnings.namesTwice;

  /// Each story's place among the board's stories, by identity, for an id the board names more than once; made once
  /// per board read.
  (List<Story>, Map<Story, int>)? copies;

  /// The key of [story]'s card: by its id, and for an id the board names more than once by its place among the
  /// board's stories too, so no two cards share a key and the search brings the copy it found into view.
  String cardKey(Story story) {
    final stories = board.stories;
    var held = copies;
    if (held == null || !identical(held.$1, stories)) {
      final counts = <String, int>{};
      for (final each in stories) {
        counts[each.id] = (counts[each.id] ?? 0) + 1;
      }
      final places = Map<Story, int>.identity();
      for (final (index, each) in stories.indexed) {
        if (counts[each.id]! > 1) places[each] = index;
      }
      held = copies = (stories, places);
    }
    final place = held.$2[story];
    return place == null ? 'planning-card ${story.id}' : 'planning-card ${story.id} $place';
  }

  /// The ids of [story]'s issues the current search finds.
  List<String> foundIn(Story story) {
    final found = board.foundIssues;
    return found.isEmpty
        ? const []
        : [
            for (final issue in story.issues)
              if (found.contains(issue.id)) issue.id,
          ];
  }

  /// Whether [state] takes [drag]'s story, through its box; the Reopen box passes the state a closed story is
  /// reopened into.
  bool accepts(planner.State state, CardDrag drag) =>
      // A move made while another card's save is out is queued behind it.
      !board.waitsOnItsSave(drag.story) &&
      board.takesMoves &&
      board.stories.any(
        (story) =>
            story.id == drag.story &&
            board.displayedState(story) != state.name &&
            board.storyMayEnter(story, state) &&
            (places.starts || state.kind != 'WORKING' && !board.startsPreAnalysis(story, state)),
      );

  /// Whether the Reopen box takes [drag]'s story: a closed one, as [BoardViewing.reopens] says.
  bool acceptsReopen(CardDrag drag) =>
      !board.waitsOnItsSave(drag.story) &&
      board.takesMoves &&
      board.stories.any((story) => story.id == drag.story && board.reopens(story));

  /// Reopens [drag]'s story into the first state, whatever that state's kind.
  void droppedReopen(CardDrag drag) {
    hovered.value = null;
    unawaited(board.reopen(drag.story, revision: drag.revision));
  }

  void dropped(planner.State state, CardDrag drag) {
    hovered.value = null;
    final story = board.stories.where((story) => story.id == drag.story).firstOrNull;
    if (story == null || board.displayedState(story) == state.name) return;
    if (state.kind == 'WORKING') {
      unawaited(places.start(context(), story, target: state));
    } else if (board.startsPreAnalysis(story, state)) {
      unawaited(places.startPreAnalysis(context(), story));
    } else {
      unawaited(board.move(drag.story, state.name, revision: drag.revision));
    }
  }

  /// Releases what the page holds.
  void dispose() {
    scrolls.dispose();
    hovered.dispose();
    search.dispose();
    searchFocus.dispose();
  }
}

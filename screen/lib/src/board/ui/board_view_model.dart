import 'dart:async';

import 'package:flutter/material.dart';

import '../../shared/hooks.dart';
import '../board_models.dart';
import '../../plans/board_runs.dart';
import '../../plans/planner_source.dart';
import '../../plans/run_models.dart';
import '../planning_board.dart';
import '../../plans/story_work_order.dart';
import 'actions.dart';
import 'board_filter_state.dart';
import 'board_marks.dart';
import 'board_scrolls.dart';
import 'board_settings.dart';
import 'new_issue_dialog.dart';
import 'planning_detail_widgets.dart';
import 'planning_idea_dialog.dart';
import '../../plans/ui/planning_start.dart';
import '../tracker_source.dart';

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

  /// Why the last discussion waits for something the person does in Porelo, shown until the next one.
  String? discussionWaits;

  /// The key of the warnings panel of a move asked, which is brought into view.
  final panel = GlobalKey();

  /// The move or correction asked last, so its panel is brought into view once.
  Object? asked;

  /// The state a dragged card is held over, so its heading says where it would land.
  final hovered = ValueNotifier<String?>(null);

  /// Each card as last built, with what it was built from; a board of hundreds of cards is not built anew on
  /// every change, only the cards whose inputs changed.
  final Map<String, (List<Object?>, Widget)> cards = {};

  /// Shows the place's filter [asked] of the window's host.
  void pick(PlanningFilter? filter) {
    final host = settings.host;
    if (host.place.filter != filter) host.go(host.place.copyWith(filter: () => filter));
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

  String? workWords(BoardStory story) {
    final runs = board.runs;
    // Said of every story left to finish, so no card reads as if nobody worked it while nobody can tell.
    if (!runs.known && runs.planner is! NoPlanner) {
      return board.state(story.state)?.kind == 'CLOSED' ? null : 'Its run is not known';
    }
    final work = runs.workOf(story);
    final working = board.state(story.state)?.kind == 'WORKING';
    // The tasks that build the story's work; one that reads it is told by its reading.
    final mainTasks = work?.tasks.where((task) => task.role.pushesWork && task.atWork == true).length ?? 0;
    if (work == null) return working ? 'Work not reported' : null;
    if (work.atWork == false && work.issues.any((issue) => issue.reason == 'STOPPED')) return 'stopped';
    if (work.atWork == false) return working ? 'nobody at work' : null;
    return [
      if (work.atWork == null) 'Work status not reported',
      if (work.coordinator?.isNotEmpty ?? false) planningLine(work.coordinator!),
      if (mainTasks > 0) '$mainTasks ${mainTasks == 1 ? 'task' : 'tasks'}',
      work.agent.isEmpty ? 'Agent not reported' : planningLine(work.agent),
      work.model.isEmpty ? 'Model not reported' : planningLine(work.model),
      if (work.mode.isNotEmpty)
        switch (work.mode) {
          'UNATTENDED' => 'unattended',
          'AGENT' => 'shell with you',
          _ => planningLine(work.mode),
        },
      if (work.since.isNotEmpty) 'since ${planningLine(planningLocalTime(work.since))}',
    ].join(' · ');
  }

  /// Whether the story waits on the person for any reason, a stopped reading included; what a fold leaves showing.
  bool needsYou(BoardStory story) =>
      !board.runs.attentionSeen(story) &&
      (raised(story) || story.issues.any((issue) => board.runs.issueWork(issue.id).readingStopped));

  /// Whether an issue of the story was raised outside a stopped reading, such as by a task that failed.
  bool raised(BoardStory story) {
    if (board.runs.attentionSeen(story)) return false;
    final stopped = {
      for (final issue in story.issues)
        if (board.runs.issueWork(issue.id).readingStopped) issue.id,
    };
    return story.issues.any((issue) => board.runs.issueWork(issue.id).needsYou && !stopped.contains(issue.id)) ||
        (board.runs.workOf(story)?.issues ?? const <RunIssue>[]).any(
          (issue) =>
              (planReasonNeedsAttention(issue.reason) || issue.needsYou == true) &&
              issue.readingStopped != true &&
              !stopped.contains(issue.issue),
        );
  }

  Future<void> start(BoardStory story, {BoardState? target}) async {
    target ??=
        board.states.where((state) => state.kind == 'WORKING' && state.name != story.state).firstOrNull ??
        board.states.where((state) => state.kind == 'WORKING').firstOrNull;
    if (target == null) return;
    await openPlanningStart(
      context(),
      board,
      story,
      target,
      press: settings.press,
      agents: settings.agents,
      wizards: settings.wizards,
      machines: settings.machines,
      unavailableMachines: settings.unavailableMachines,
    );
  }

  Future<void> discuss() async {
    final idea = await showDialog<String>(context: context(), builder: (_) => const BoardIdeaDialog());
    if (!mounted() || idea == null) return;
    rebuild(() => discussionWaits = null);
    final started = await board.runs.discussIdea(
      idea,
      choose: settings.chooseDiscussion ?? board.runs.startHooks?.chooseDiscussion,
      press: settings.press,
    );
    if (!mounted()) return;
    // A wait for the person's key is pressed by the window; these two only the person can lift, in Porelo.
    final words = switch (started?.waitsOn) {
      PlanningStartWait.vaultLocked when started?.state == PlanningStartState.waiting =>
        'The discussion is offered and waits: the Porelo-Vault is locked. Unlock it in Porelo.',
      PlanningStartWait.startsHeld when started?.state == PlanningStartState.waiting =>
        'The discussion is offered and waits: Porelo holds the starts on this machine. Lift the hold in Porelo.',
      _ => null,
    };
    if (words != null) rebuild(() => discussionWaits = words);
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

  Future<void> stop(BoardStory story) async {
    final source = board;
    final planner = source.planner;
    final project = source.project;
    final revision = source.snapshot?.revision;
    final run = source.runs.workOf(story)?.run;
    final confirmed = await showDialog<bool>(
      context: context(),
      builder: (context) => AlertDialog(
        title: Text('Stop work on ${planningLine(story.id)}?'),
        content: const Text('The story stays in its working state with nobody at work until it is moved.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(context, false), child: const Text('Cancel')),
          FilledButton(
            key: const Key('story-work-stop-confirm'),
            onPressed: () => Navigator.pop(context, true),
            child: const Text('Stop work'),
          ),
        ],
      ),
    );
    if (!mounted() || confirmed != true || revision == null) return;
    await source.runs.stopWork(story.id, run: run, revision: revision, source: planner, sourceProject: project);
  }

  List<BoardAction> actions(BoardStory story) => [
    BoardAction(
      id: 'planning-start ${story.id}',
      label: 'Start work…',
      unavailable: startUnavailable(story),
      run: () => unawaited(start(story)),
      wayOn: board.runs.startHold(story)?.attention == null
          ? null
          : BoardWayOn(label: 'Open the run that needs attention', run: () => settings.onStory(story.id)),
    ),
    BoardAction(
      id: 'planning-stop ${story.id}',
      label: 'Stop work',
      unavailable: stopUnavailable(story),
      run: () => unawaited(stop(story)),
    ),
    readAnewAction(board, story.id),
    for (final priority in planningPriorities) setPriorityAction(board, story, priority),
  ];

  String? startUnavailable(BoardStory story) =>
      board.runs.startUnavailable(story) ??
      (!board.states.any((state) => state.kind == 'WORKING') ? 'no working state was reported' : null);

  String? stopUnavailable(BoardStory story) => board.runs.stopUnavailable(story);

  /// Whether [story]'s card leads to its page: not without an id, nor for an id that names another story too, whose
  /// page no read by that id finds.
  bool opens(BoardStory story) => story.id.isNotEmpty && !BoardWarning.namesTwice(story.warnings);

  /// Each story's place among the board's stories, by identity, for an id the board names more than once; made once
  /// per board read.
  (List<BoardStory>, Map<BoardStory, int>)? copies;

  /// The key of [story]'s card: by its id, and for an id the board names more than once by its place among the
  /// board's stories too, so no two cards share a key and the search brings the copy it found into view.
  String cardKey(BoardStory story) {
    final stories = board.stories;
    var held = copies;
    if (held == null || !identical(held.$1, stories)) {
      final counts = <String, int>{};
      for (final each in stories) {
        counts[each.id] = (counts[each.id] ?? 0) + 1;
      }
      final places = Map<BoardStory, int>.identity();
      for (final (index, each) in stories.indexed) {
        if (counts[each.id]! > 1) places[each] = index;
      }
      held = copies = (stories, places);
    }
    final place = held.$2[story];
    return place == null ? 'planning-card ${story.id}' : 'planning-card ${story.id} $place';
  }

  /// The ids of [story]'s issues the current search finds.
  List<String> foundIn(BoardStory story) {
    final found = board.foundIssues;
    return found.isEmpty
        ? const []
        : [
            for (final issue in story.issues)
              if (found.contains(issue.id)) issue.id,
          ];
  }

  /// Whether [state] takes [drag]'s story, through its working heading or its box; the Reopen box passes the state a
  /// closed story is reopened into.
  bool accepts(BoardState state, CardDrag drag) =>
      // A move made while another card's save is out is queued behind it.
      !board.waitsOnItsSave(drag.story) &&
      board.takesMoves &&
      board.stories.any(
        (story) =>
            story.id == drag.story && board.displayedState(story) != state.name && board.storyMayEnter(story, state),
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

  void dropped(BoardState state, CardDrag drag) {
    hovered.value = null;
    final story = board.stories.where((story) => story.id == drag.story).firstOrNull;
    if (story == null || board.displayedState(story) == state.name) return;
    if (state.kind == 'WORKING') {
      unawaited(start(story, target: state));
    } else {
      unawaited(board.move(drag.story, state.name, revision: drag.revision));
    }
  }

  /// Releases what the page holds.
  void dispose() {
    scrolls.dispose();
    hovered.dispose();
    search.dispose();
  }
}

part of 'planning_board.dart';

/// What the board shows of its board: the lists, the cards of a column, the search and the folds, and what a move may enter.
extension BoardViewing on PlanningBoard {
  /// The versions the board shows of [story], each of its issues and their sub-issues, and of [more], by id: what a
  /// decision over the story's work saw.
  Map<String, String> seenOfStory(String story, [Iterable<String> more = const []]) {
    final issues = snapshot?.stories.where((each) => each.id == story).firstOrNull?.issues ?? const <PlanIssue>[];
    final ids = {for (final issue in issues) issue.id};
    return seenOf({
      story,
      ...ids,
      for (final each in stories.expand((each) => each.issues))
        if (ids.contains(each.parent)) each.id,
      ...more,
    });
  }

  /// The project's repositories, its own first, as the last whole board named them; empty before one did.
  List<String> get repositories => _repositories;

  /// What the last whole board found wrong in the project's repositories themselves; empty before one named it.
  List<PlanRepositoryWarning> get repositoryWarnings => _repositoryWarnings;

  /// Priorities chosen and not yet carried by the board, by story.
  Map<String, String> get pendingPriorities => {
    for (final entry in _priorities.entries) entry.key: entry.value.priority,
  };

  /// Issue priorities chosen and not yet carried by the board, by issue.
  Map<String, String> get pendingIssuePriorities => {
    for (final entry in _issuePriorities.entries) entry.key: entry.value.priority,
  };

  /// The saves the planner keeps for the person on this board, as the last whole board named them; empty when none.
  List<PlanHeldSave> get heldSaves => snapshot?.heldSaves ?? const [];

  /// The displayed destination: the move in flight's target until its answer.
  String displayedState(PlanStory story) {
    final move = _shownMove(story.id);
    final destination = move == null ? null : state(move.to);
    return move != null && destination != null && phases.any((phase) => phase.states.contains(move.to))
        ? move.to
        : story.state;
  }

  /// Moves a story to a waiting or closed state at once: previewed, then saved, or first asked about when the preview
  /// warns.
  ///
  /// [revision] is the board's revision when the gesture began; a board that changed during the gesture moves nothing,
  /// since the person chose on items that may stand otherwise now.
  Future<void> move(String id, String to, {String? revision}) => _move(id, to, revision: revision);

  /// Reopens a closed story into the workflow's first state, whatever its kind, as the Reopen box does: previewed,
  /// then saved, or first asked about when the preview warns. An open story is not moved.
  Future<void> reopen(String id, {String? revision}) async {
    final story = stories.where((story) => story.id == id).firstOrNull;
    final first = reopenTo;
    if (story == null || first == null || !reopens(story)) return;
    await _move(id, first.name, revision: revision, reopening: true);
  }

  /// Whether the Reopen box takes [story]: it is shown closed and no warning holds it.
  bool reopens(PlanStory story) =>
      !PlanWarning.holdingChange(story.warnings) && state(displayedState(story))?.kind == 'CLOSED';

  Future<void> _move(String id, String to, {String? revision, bool reopening = false}) async {
    if (_disposed || !takesMoves) return;
    _dropCorrection();
    final story = stories.where((story) => story.id == id).firstOrNull;
    final target = state(to);
    if (story == null || target == null) return;
    if (!reopening && !{'WAITING', 'CLOSED'}.contains(target.kind)) return;
    if (!reopening && !storyMayEnter(story, target)) {
      // A move the board offers no drop for is not sent; one a warning holds is said.
      if (PlanningBoard.heldBy(story.warnings, change: true) case final held?) return refuseMove(id, held);
      return;
    }
    if (snapshot!.revision.isEmpty) {
      moveProblem = 'The planner did not report a planning revision. Reload planning before moving stories.';
      _changed();
      return;
    }
    // Against where the card is shown: a move back while its move is out is its next move.
    if (to == displayedState(story) || _oneAtATime(id, queues: true)) return;
    await _moveNow(id, PlanningStoryMove(id, to), PendingPlanningMove(story.state, to), revision: revision);
  }

  /// The issue move in flight, by issue id.
  Map<String, PendingPlanningMove> get pendingIssues => {
    for (final entry in pending.entries)
      if (entry.value.isIssue) entry.key.substring('issue '.length): entry.value,
  };

  /// Whether a person may move [issue] into [target]: a waiting or closed state, or a working one for an issue a
  /// person works, or for an agent's issue no run of this planner works, which shows work started elsewhere.
  /// An issue a warning holds may only leave a state the workflow does not have, as [storyMayEnter] says; one whose
  /// tracker disagrees with its state may enter the state it shows, which sets it right.
  bool issueMayEnter(PlanIssue issue, PlanState? target) =>
      target != null &&
      (PlanWarning.holdingChange(issue.warnings)
          ? _heldMayEnter(issue.state, issue.warnings, target)
          : {'WAITING', 'CLOSED', if (issue.byHand || !runHolds(issue)) 'WORKING'}.contains(target.kind));

  /// Whether a person may move [story] into [target]. An open story follows its issues: a working state starts its
  /// work, and a waiting state's box takes it from a state before it in the workflow. A closed state closes it: the
  /// board offers that only on the state's box, since only a working state's heading and the boxes take a drop, and
  /// the planner closes a story without one. A closed story is only reopened, into the first state when that state is
  /// a waiting one; the Reopen box goes through [reopen], whatever the first state's kind. A story a warning holds may
  /// only leave a state the workflow does not have, into a closed state, which sets it right; the planner refuses it
  /// every other move.
  bool storyMayEnter(PlanStory story, PlanState? target) {
    if (target == null) return false;
    if (PlanWarning.holdingChange(story.warnings)) {
      return _heldMayEnter(story.state, story.warnings, target) && target.kind == 'CLOSED';
    }
    // Judged where the card is shown, so a card whose close is still out is offered its reopen.
    final from = displayedState(story);
    if (state(from)?.kind == 'CLOSED') return target.kind == 'WAITING' && target.name == reopenTo?.name;
    return switch (target.kind) {
      'WORKING' => true,
      'CLOSED' => true,
      'WAITING' => target.box != null && _before(from, target.name),
      _ => false,
    };
  }

  /// The state a closed story is reopened into: the workflow's first.
  PlanState? get reopenTo => states.firstOrNull;

  /// Whether [from] stands before [to] in the workflow's order, in any phase.
  bool _before(String from, String to) {
    final names = [for (final each in states) each.name];
    final at = names.indexOf(from);
    return at >= 0 && at < names.indexOf(to);
  }

  /// Whether an item standing in [from] that one of its [warnings] holds may still enter [target]: only into a waiting
  /// or closed state, since a working one would start its work, and only out of a state the workflow does not have
  /// that its one holding warning is about; a second holding warning, such as an id named twice, holds the move too.
  bool _heldMayEnter(String from, List<PlanWarning> warnings, PlanState target) =>
      _leaves(from, warnings) && {'WAITING', 'CLOSED'}.contains(target.kind);

  /// Whether an item standing in [from] may move out of it although its [warnings] hold it: its state is none of the
  /// workflow's, and only one warning holds it, the one about that state.
  bool _leaves(String from, List<PlanWarning> warnings) =>
      state(from) == null && warnings.where((warning) => warning.holdsChange).length == 1;

  /// Whether an item standing in [from] is held where it stands: one of its [warnings] holds it, and no move out of a
  /// state the workflow does not have is open to it, so it takes no drag.
  bool heldInPlace(String from, List<PlanWarning> warnings) =>
      PlanWarning.holdingChange(warnings) && !_leaves(from, warnings);

  /// Whether a run of this planner works [issue] now: at work on it, or a run of a story holding it or its parent
  /// with a task at work or not ended. A story whose work was not reported counts as one, so no move goes beside a
  /// run the screen cannot see; the planner's refusal is the last word on offers the screen does not show.
  bool runHolds(PlanIssue issue) =>
      issue.atWork == true ||
      stories.any(
        (story) =>
            (!story.workReported || _working(workOf(story))) &&
            story.issues.any((each) => each.id == issue.id || issue.parent != null && each.id == issue.parent),
      );

  static bool _working(PlanWork? work) =>
      work != null && (work.atWork != false || work.tasks.any((task) => task.ended == null));

  /// Whether every issue of [story] in a working state is one a person works, so no run is missing for it.
  bool workedByHand(PlanStory story) {
    final working = story.issues.where((issue) => state(issue.state)?.kind == 'WORKING');
    return working.isNotEmpty && working.every((issue) => issue.byHand);
  }

  /// The issues in no story the board shown names, at its revision.
  List<PlanIssue> get noStory => snapshot?.noStory ?? const [];

  /// Issues in no story in [name], under the board's search and priority filter; they have no story priority.
  List<PlanIssue> noStoryIn(String name) {
    if (preferences.priority.maximum != null && PlanningBoard.rank(null) > preferences.priority.maximum!) {
      return const [];
    }
    final query = preferences.search.trim().toLowerCase();
    return noStory
        .where(
          (issue) =>
              issue.state == name &&
              (query.isEmpty || issue.id.toLowerCase().contains(query) || issue.title.toLowerCase().contains(query)),
        )
        .toList();
  }

  /// The open issues of the project's repositories that are no items of the project, which the screen only shows.
  List<PlanUnlistedIssue> get unlisted => snapshot?.unlisted ?? const [];

  /// Each breach of the stories' rules the last whole board named; only shown, it holds no move back.
  List<PlanRuleBreach> get rules => snapshot?.rules ?? const [];

  /// The words of each breach of the stories' rules naming [item]; empty when it breaks none.
  List<String> rulesOf(String item) => [
    for (final breach in rules)
      if (breach.item == item) breach.words,
  ];

  /// Whether a save runs and holds every move until its answer. A move whose answer came too late holds only its own
  /// card: every save is bound to the revision it was previewed against, so another move made meanwhile is refused
  /// as stale and asked about anew where that save lands first, never written over it.
  bool get holdsMoves => saving || _pending.entries.any((entry) => !entry.value.unanswered && !_queuedOnly(entry.key));

  /// Whether [id]'s card takes no move now: its save went unanswered and may still land. A card whose save is out
  /// takes its next move, which waits behind that save.
  bool waitsOnItsSave(String id) => _pending[id]?.unanswered == true;

  /// The reported states, without inventing any workflow.
  List<PlanState> get states => snapshot?.states ?? const [];

  /// The reported phases.
  List<PlanPhase> get phases => snapshot?.phases ?? const [];

  /// The reported stories, independent of the filters.
  List<PlanStory> get stories => snapshot?.stories ?? const [];

  /// Stories with reported active tasks; lost working records keep the count unknown.
  int? get workingCount {
    if (snapshot?.complete != true || !live || stories.any((story) => state(story.state)?.kind.isEmpty ?? true)) {
      return null;
    }
    for (final story in stories) {
      final work = workOf(story);
      if (work == null && state(story.state)?.kind == 'WORKING' && !workedByHand(story) ||
          work != null && (!work.tasksReported || work.tasks.any((task) => task.atWork == null))) {
        return null;
      }
    }
    return stories.where((story) => workOf(story)?.tasks.any((task) => task.atWork == true) == true).length;
  }

  /// The reported state with this name, if any.
  PlanState? state(String name) => states.where((state) => state.name == name).firstOrNull;

  /// The states of a phase, working first and otherwise in workflow order.
  List<PlanState> statesIn(PlanPhase phase) {
    final listed = states.where((state) => phase.states.contains(state.name)).toList();
    return [...listed.where((state) => state.kind == 'WORKING'), ...listed.where((state) => state.kind != 'WORKING')];
  }

  static final _trailingNumber = RegExp(r'\d+$');

  /// Each story's words for the search and its number for the order, made once per story read.
  static final _keys = Expando<(String, String, int?)>('story keys');

  static (String, String, int?) _keysOf(PlanStory story) => _keys[story] ??= (
    story.id.toLowerCase(),
    story.title.toLowerCase(),
    int.tryParse(_trailingNumber.firstMatch(story.id)?.group(0) ?? ''),
  );

  /// Each story's issues with their words for the search, made once per story read.
  static final _issueKeys = Expando<List<(String, String, String)>>('issue keys');

  static List<(String, String, String)> _issueKeysOf(PlanStory story) => _issueKeys[story] ??= [
    for (final issue in story.issues) (issue.id, issue.id.toLowerCase(), issue.title.toLowerCase()),
  ];

  static Iterable<String> _issuesFound(PlanStory story, String query) => query.isEmpty
      ? const []
      : _issueKeysOf(story).where((keys) => keys.$2.contains(query) || keys.$3.contains(query)).map((keys) => keys.$1);

  bool _matches(PlanStory story, String query) {
    final keys = _keysOf(story);
    return (preferences.priority.maximum == null ||
            PlanningBoard.rank(story.priority) <= preferences.priority.maximum!) &&
        (query.isEmpty || keys.$1.contains(query) || keys.$2.contains(query) || _issuesFound(story, query).isNotEmpty);
  }

  List<PlanStory> _sort(Iterable<PlanStory> stories) {
    final query = preferences.search.trim().toLowerCase();
    return stories.where((story) => _matches(story, query)).toList()..sort((a, b) {
      final priority = PlanningBoard.rank(a.priority).compareTo(PlanningBoard.rank(b.priority));
      if (priority != 0) return priority;
      final left = _keysOf(a).$3, right = _keysOf(b).$3;
      return left != null && right != null && left != right ? left.compareTo(right) : a.id.compareTo(b.id);
    });
  }

  /// The filtered, sorted stories of exactly this reported state.
  List<PlanStory> cards(String name) {
    final inputs = <Object?>[
      snapshot,
      preferences.search,
      preferences.priority,
      for (final move in _pending.entries) ...[move.key, move.value.to],
    ];
    final columns = _columns;
    if (columns != null && listEquals(columns.$1, inputs)) return columns.$2[name] ?? const [];
    final grouped = <String, List<PlanStory>>{};
    for (final story in stories) {
      (grouped[displayedState(story)] ??= []).add(story);
    }
    final sorted = {for (final entry in grouped.entries) entry.key: List<PlanStory>.unmodifiable(_sort(entry.value))};
    _columns = (inputs, sorted);
    return sorted[name] ?? const [];
  }

  /// Stories whose state is missing from the column configuration, kept visible with an explanation.
  List<PlanStory> get unplaced {
    final inputs = <Object?>[
      snapshot,
      preferences.search,
      preferences.priority,
      for (final move in _pending.entries) ...[move.key, move.value.to],
    ];
    final known = _unplaced;
    if (known != null && listEquals(known.$1, inputs)) return known.$2;
    final placed = {for (final phase in phases) ...phase.states};
    final sorted = List<PlanStory>.unmodifiable(
      _sort(stories.where((story) => state(displayedState(story)) == null || !placed.contains(displayedState(story)))),
    );
    _unplaced = (inputs, sorted);
    return sorted;
  }

  /// The states outside every phase that issues in no story stand in, under the board's search and priority filter.
  Set<String> get noStoryUnplaced {
    final placed = {for (final phase in phases) ...phase.states};
    final states = {
      for (final issue in noStory)
        if (!placed.contains(issue.state)) issue.state,
    };
    return {
      for (final state in states)
        if (noStoryIn(state).isNotEmpty) state,
    };
  }

  /// Updates the priority filter.
  void filter(PlanningPriority priority) {
    preferences.priority = priority;
    _changed();
  }

  /// The ids of the issues the current search finds in the stories it keeps, empty without a search.
  Set<String> get foundIssues {
    final inputs = <Object?>[snapshot, preferences.search, preferences.priority];
    final found = _found;
    if (found != null && listEquals(found.$1, inputs)) return found.$2;
    final query = preferences.search.trim().toLowerCase();
    final issues = Set<String>.unmodifiable({
      for (final story in stories)
        if (_matches(story, query)) ..._issuesFound(story, query),
    });
    _found = (inputs, issues);
    return issues;
  }

  /// Updates the search.
  void search(String query) {
    preferences.search = query;
    _changed();
  }

  /// Toggles one phase.
  void foldPhase(String name) {
    _toggle(preferences.foldedPhases, name);
  }

  /// Toggles one state.
  void foldState(String name) {
    _toggle(preferences.foldedStates, name);
  }

  /// Toggles the card of issues in no story for one state.
  void expandNoStory(String state) {
    if (preferences.expandedNoStoryStates.contains(state)) preferences.allNoStoryStates.remove(state);
    _toggle(preferences.expandedNoStoryStates, state);
  }

  /// Reveals the remaining issues in no story for one state.
  void showAllNoStory(String state) {
    preferences.allNoStoryStates.add(state);
    _changed();
  }

  /// Toggles one story's issue list.
  void expand(String id) {
    _toggle(preferences.expandedStories, id);
  }

  void _toggle(Set<String> set, String name) {
    if (!set.remove(name)) set.add(name);
    _changed();
  }
}

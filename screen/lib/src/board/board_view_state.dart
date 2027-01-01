part of 'planning_board.dart';

/// What the board shows of its board: the lists, the cards of a column, the search and the folds, and what a move may enter.
extension BoardViewing on ProjectBoard {
  /// The versions the board shows of [ids], by id, from its stories, their issues, the issues in no story and the
  /// issues made outside the project; an id it does not show is left out, so the planner names it as missing rather
  /// than taking it as seen.
  Map<String, String> seenOf(Iterable<String> ids) => snapshot?.versionsOf(ids) ?? <String, String>{};

  /// The versions the board shows of [story], each of its issues and their sub-issues, and of [more], by id: what a
  /// decision over the story's work saw.
  Map<String, String> seenOfStory(String story, [Iterable<String> more = const []]) {
    final issues = snapshot?.stories.where((each) => each.id == story).firstOrNull?.issues ?? const <Issue>[];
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

  /// The priorities the project's tracker offers, the highest first, as the last whole board named them; empty where it
  /// has none and before a board named them, so none is offered the tracker may lack.
  List<String> get priorities => _offeredPriorities ?? const [];

  /// Whether the tracker said that it has no priorities, so an item without one lacks nothing. Before it said so the
  /// priority counts as not reported.
  bool get noPriorities => _offeredPriorities?.isEmpty ?? false;

  /// The priority filter, which hides nothing where the tracker has no priorities: no filter is shown there.
  PriorityLimit get _limit => noPriorities ? PriorityLimit.all : preferences.priority;

  /// The name to show for the project's tracker; [planningUnnamedTracker] before a board named it.
  String get trackerName => snapshot?.tracker?.shownName ?? planningUnnamedTracker;

  /// What the last whole board found wrong in the project's repositories themselves; empty before one named it.
  List<RepositoryWarning> get repositoryWarnings => _repositoryWarnings;

  /// Priorities chosen and not yet carried by the board, by story.
  Map<String, String> get pendingPriorities => {
    for (final entry in _priorities.entries) entry.key: entry.value.priority,
  };

  /// Issue priorities chosen and not yet carried by the board, by issue.
  Map<String, String> get pendingIssuePriorities => {
    for (final entry in _issuePriorities.entries) entry.key: entry.value.priority,
  };

  /// The saves the planner keeps for the person, as the last held-save read named them; empty when none.
  List<HeldSave> get heldSaves => _heldSaves;

  /// The displayed destination: the target of this window's move until the board shows it ended.
  String displayedState(Story story) {
    final move = _pending[story.id];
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
  bool reopens(Story story) => !story.warnings.holdingChange && state(displayedState(story))?.kind == 'CLOSED';

  Future<void> _move(String id, String to, {String? revision, bool reopening = false}) async {
    if (_disposed || !takesMoves) return;
    _dropCorrection();
    final story = stories.where((story) => story.id == id).firstOrNull;
    final target = state(to);
    if (story == null || target == null) return;
    if (!reopening && !{'WAITING', 'REVIEW', 'CLOSED'}.contains(target.kind)) return;
    if (!reopening && !storyMayEnter(story, target)) {
      // A move the board offers no drop for is not sent; one a warning holds is said.
      if (ProjectBoard.heldBy(story.warnings, change: true) case final held?) return refuseMove(id, held);
      return;
    }
    if (snapshot!.revision.isEmpty) {
      moveProblem = 'The planner did not report a planning revision. Reload planning before moving stories.';
      _changed();
      return;
    }
    // Against where the card is shown: a move back while its move is out is its next move.
    if (to == displayedState(story) || _oneAtATime(id, queues: true)) return;
    await _moveNow(
      id,
      Move(story: id, to: to),
      PendingMove(story.state, to),
      revision: revision,
    );
  }

  /// The issue move in flight, by issue id.
  Map<String, PendingMove> get pendingIssues => {
    for (final entry in pending.entries)
      if (entry.value.isIssue) entry.key.substring('issue '.length): entry.value,
  };

  /// Whether a person may move [issue] into [target]: a waiting or closed state, or a working one for an issue a
  /// person works, or for an agent's issue no run of this planner works, which shows work started elsewhere.
  /// An issue a warning holds may only leave a state the workflow does not have, as [storyMayEnter] says; one whose
  /// tracker disagrees with its state may enter the state it shows, which sets it right.
  bool issueMayEnter(Issue issue, State? target) =>
      target != null &&
      (issue.warnings.holdingChange
          ? _heldMayEnter(issue.state, issue.warnings, target)
          : !target.isPreAnalysis &&
                {
                  'WAITING',
                  'REVIEW',
                  'CLOSED',
                  if (issue.byHand || !work.holds(issue)) 'WORKING',
                }.contains(target.kind));

  /// The states a person may move [issue] into from the one it stands in; that one itself only where the move sets
  /// right what its tracker shows.
  List<State> statesOpenTo(Issue issue) => [
    for (final target in states)
      if ((target.name != issue.state || issue.warnings.repairable) && issueMayEnter(issue, target)) target,
  ];

  /// Why [statesOpenTo] an issue names none, as the end of a sentence; null while it names one.
  String? moveUnavailable(Issue issue) {
    if (statesOpenTo(issue).isNotEmpty) return null;
    if (issue.warnings.holdingChange) {
      final told = issue.warnings.any(
        (warning) => warning.holdsChange && '${warning.text}${warning.kind}'.trim().isNotEmpty,
      );
      return told
          ? ProjectBoard.holdingWords(issue.warnings, change: true)
          : 'the planner holds it and gives no reason.';
    }
    // A working state alone is closed to an issue at work, and to no other.
    final worked =
        !issue.byHand && work.holds(issue) && states.any((target) => target.startsWork && target.name != issue.state);
    return worked
        ? 'it is being worked, or the planner cannot tell, and the workflow has no other state for it.'
        : 'the workflow has no other state for it.';
  }

  /// Whether a person may move [story] into [target]. An open story follows its issues: a working state starts its
  /// work, and a waiting state's box takes it from a state before it in the workflow. A closed state closes it: the
  /// board offers that only on the state's box, since only the boxes take a drop, and the planner closes a story
  /// without one. A closed story is only reopened, into the first state when that state is a waiting one; the Reopen
  /// box goes through [reopen], whatever the first state's kind. A story a warning holds may only leave a state the
  /// workflow does not have, into a closed state, which sets it right; the planner refuses it every other move.
  bool storyMayEnter(Story story, State? target) {
    if (target == null) return false;
    if (story.warnings.holdingChange) {
      return _heldMayEnter(story.state, story.warnings, target) && target.kind == 'CLOSED';
    }
    // Judged where the card is shown, so a card whose close is still out is offered its reopen.
    final from = displayedState(story);
    if (state(from)?.kind == 'CLOSED') return target.waits && target.name == reopenTo?.name;
    return switch (target.kind) {
      'WORKING' => target.startsWork,
      'CLOSED' => true,
      'WAITING' || 'REVIEW' =>
        target.boxLabel != null &&
            _before(from, target.name) &&
            // Its assistant still works out the issues it is accepted with.
            !(inPreAnalysis(story) && story.noIssueLeft(states) && target.name == _preAnalysisLeadsTo?.name),
      _ => false,
    };
  }

  /// The state a pre-analysis leads to, the first waiting one behind it; null for a workflow without one.
  State? get _preAnalysisLeadsTo =>
      states.skipWhile((each) => !each.isPreAnalysis).where((each) => each.kind == 'WAITING').firstOrNull;

  /// Whether [story] stands in the state of the pre-analysis.
  bool inPreAnalysis(Story story) => state(story.state)?.isPreAnalysis ?? false;

  /// Whether [story] enters [target] only through a pre-analysis: it has no issue left, stands before that state, and
  /// [target] is where it leads.
  bool startsPreAnalysis(Story story, State target) {
    final through = states.where((each) => each.isPreAnalysis).firstOrNull;
    return through != null &&
        target.name == _preAnalysisLeadsTo?.name &&
        story.noIssueLeft(states) &&
        _before(displayedState(story), through.name);
  }

  /// The state a closed story is reopened into: the workflow's first.
  State? get reopenTo => states.firstOrNull;

  /// Whether [from] stands before [to] in the workflow's order, in any phase.
  bool _before(String from, String to) {
    final names = [for (final each in states) each.name];
    final at = names.indexOf(from);
    return at >= 0 && at < names.indexOf(to);
  }

  /// Whether an item standing in [from] that one of its [warnings] holds may still enter [target]: only into a waiting
  /// or closed state, since a working one would start its work, and only out of a state the workflow does not have
  /// that its one holding warning is about; a second holding warning, such as an id named twice, holds the move too.
  bool _heldMayEnter(String from, List<ItemWarning> warnings, State target) =>
      _leaves(from, warnings) && (target.waits || target.kind == 'CLOSED');

  /// Whether an item standing in [from] may move out of it although its [warnings] hold it: its state is none of the
  /// workflow's, and only one warning holds it, the one about that state.
  bool _leaves(String from, List<ItemWarning> warnings) =>
      state(from) == null && warnings.where((warning) => warning.holdsChange).length == 1;

  /// Whether an item standing in [from] is held where it stands: one of its [warnings] holds it, and no move out of a
  /// state the workflow does not have is open to it, so it takes no drag.
  bool heldInPlace(String from, List<ItemWarning> warnings) => warnings.holdingChange && !_leaves(from, warnings);

  /// Whether every issue of [story] in a working state is one a person works, so no run is missing for it.
  bool workedByHand(Story story) {
    final working = story.issues.where((issue) => state(issue.state)?.kind == 'WORKING');
    return working.isNotEmpty && working.every((issue) => issue.byHand);
  }

  /// The issues in no story the board shown names, at its revision.
  List<Issue> get noStory => snapshot?.noStory ?? const [];

  /// Issues in no story shown in [name], where a move of this window not yet ended takes them, under the board's
  /// search and priority filter; they have no story priority.
  List<Issue> noStoryIn(String name) {
    if (_limit.maximum != null && ProjectBoard.rank(null) > _limit.maximum!) {
      return const [];
    }
    final query = preferences.search.trim().toLowerCase();
    return noStory
        .where(
          (issue) =>
              (_pending['issue ${issue.id}']?.to ?? issue.state) == name &&
              (query.isEmpty || issue.id.toLowerCase().contains(query) || issue.title.toLowerCase().contains(query)),
        )
        .toList();
  }

  /// The open issues of the project's repositories that are no items of the project, which the screen only shows.
  List<UnlistedIssue> get unlisted => snapshot?.unlisted ?? const [];

  /// Each breach of the stories' rules the last whole board named; only shown, it holds no move back.
  List<RuleBreach> get rules => snapshot?.rules ?? const [];

  /// The words of each breach of the stories' rules naming [item]; empty when it breaks none.
  List<String> rulesOf(String item) => [
    for (final breach in rules)
      if (breach.item == item) breach.words,
  ];

  /// Whether a save runs, or a move of this window is previewed, asked about or being sent, which the other edits wait
  /// for. Moves never wait for one another, and a move the planner took into its queue holds nothing.
  bool get holdsMoves => saving || _movesUnsent;

  /// Whether [id]'s card takes no move now: its save went unanswered and may still land. A card whose move is out
  /// otherwise takes its next move at once.
  bool waitsOnItsSave(String id) => _pending[id]?.unanswered == true;

  /// The reported states, without inventing any workflow.
  List<State> get states => snapshot?.states ?? const [];

  /// The reported phases.
  List<Phase> get phases => snapshot?.phases ?? const [];

  /// The reported stories, independent of the filters.
  List<Story> get stories => snapshot?.stories ?? const [];

  /// The reported state with this name, if any.
  State? state(String name) => states.where((state) => state.name == name).firstOrNull;

  /// The states of a phase, working first and otherwise in workflow order.
  List<State> statesIn(Phase phase) {
    final listed = states.where((state) => phase.states.contains(state.name)).toList();
    return [...listed.where((state) => state.kind == 'WORKING'), ...listed.where((state) => state.kind != 'WORKING')];
  }

  /// Each story's words for the search, made once per story read.
  static final _keys = Expando<(String, String)>('story keys');

  static (String, String) _keysOf(Story story) => _keys[story] ??= (story.id.toLowerCase(), story.title.toLowerCase());

  /// Each story's issues with their words for the search, made once per story read.
  static final _issueKeys = Expando<List<(String, String, String)>>('issue keys');

  static List<(String, String, String)> _issueKeysOf(Story story) => _issueKeys[story] ??= [
    for (final issue in story.issues) (issue.id, issue.id.toLowerCase(), issue.title.toLowerCase()),
  ];

  static Iterable<String> _issuesFound(Story story, String query) => query.isEmpty
      ? const []
      : _issueKeysOf(story).where((keys) => keys.$2.contains(query) || keys.$3.contains(query)).map((keys) => keys.$1);

  bool _matches(Story story, String query) {
    final keys = _keysOf(story);
    return (_limit.maximum == null || ProjectBoard.rank(story.priority) <= _limit.maximum!) &&
        (query.isEmpty || keys.$1.contains(query) || keys.$2.contains(query) || _issuesFound(story, query).isNotEmpty);
  }

  List<Story> _sort(Iterable<Story> stories) {
    final query = preferences.search.trim().toLowerCase();
    return stories.where((story) => _matches(story, query)).toList()..sort((a, b) {
      final priority = ProjectBoard.rank(a.priority).compareTo(ProjectBoard.rank(b.priority));
      if (priority != 0) return priority;
      final order = a.sortKey.compareTo(b.sortKey);
      return order != 0 ? order : a.id.compareTo(b.id);
    });
  }

  /// The filtered, sorted stories of exactly this reported state.
  List<Story> cards(String name) {
    final inputs = <Object?>[
      snapshot,
      preferences.search,
      _limit,
      for (final move in _pending.entries) ...[move.key, move.value.to],
    ];
    final columns = _columns;
    if (columns != null && listEquals(columns.$1, inputs)) return columns.$2[name] ?? const [];
    final grouped = <String, List<Story>>{};
    for (final story in stories) {
      (grouped[displayedState(story)] ??= []).add(story);
    }
    final sorted = {for (final entry in grouped.entries) entry.key: List<Story>.unmodifiable(_sort(entry.value))};
    _columns = (inputs, sorted);
    return sorted[name] ?? const [];
  }

  /// Stories whose state is missing from the column configuration, kept visible with an explanation.
  List<Story> get unplaced {
    final inputs = <Object?>[
      snapshot,
      preferences.search,
      _limit,
      for (final move in _pending.entries) ...[move.key, move.value.to],
    ];
    final known = _unplaced;
    if (known != null && listEquals(known.$1, inputs)) return known.$2;
    final placed = {for (final phase in phases) ...phase.states};
    final sorted = List<Story>.unmodifiable(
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
  void filter(PriorityLimit priority) {
    preferences.priority = priority;
    _changed();
  }

  /// The ids of the issues the current search finds in the stories it keeps, empty without a search.
  Set<String> get foundIssues {
    final inputs = <Object?>[snapshot, preferences.search, _limit];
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

  /// Toggles the attachments on the page of [item], an issue or a story.
  void foldAttachments(String item) {
    _toggle(preferences.foldedAttachments, item);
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

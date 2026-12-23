/// What the picker of a plan shows and holds, apart from its widgets: the board joined with the planner's judgment of
/// each issue, the views with their counts, the search and the filters, what is picked, and the details of one issue.
library;

import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show Issue, IssueDetail, PlanCandidate, PlanCandidates, PlanDraftIssue, Story;

import '../board/board_models.dart';
import '../board/planning_board.dart';
import 'plan_pick_words.dart';
import 'planner_source.dart';

/// Which issues the picker lists.
enum PlanPickView {
  /// Those a draft can release.
  ready('Ready for a plan'),

  /// Those neither in review or later nor closed.
  notBuilt('Not built yet'),

  /// Every issue of the board.
  everything('Everything');

  const PlanPickView(this.label);

  final String label;
}

/// An issue as the picker lists it, with the planner's judgment, null while it has none.
class PlanPickIssue {
  const PlanPickIssue(this.issue, this.candidate, this.waits);

  final Issue issue;
  final PlanCandidate? candidate;

  /// What it waits for that is not built, in words: the ids of its blockers, and the issues the board does not hold.
  final List<String> waits;

  String get id => issue.id;
  bool get ready => candidate?.ready ?? false;

  /// Its estimate in minutes, whole where it is; null without one.
  String? get minutes {
    final estimate = candidate?.estimate;
    if (estimate == null) return null;
    return estimate == estimate.roundToDouble() ? '${estimate.round()}' : '$estimate';
  }
}

/// A story with those of its issues the picker lists now, or the group of the issues of no story.
class PlanPickStory {
  const PlanPickStory(this.story, this.issues, this.of);

  /// The story; null for the group `No story`.
  final Story? story;
  final List<PlanPickIssue> issues;

  /// How many issues it has beside those the plan holds, listed now or not.
  final int of;

  /// Its id; empty for the group `No story`.
  String get id => story?.id ?? '';

  /// Those of [issues] a draft can release.
  Iterable<PlanPickIssue> get ready => issues.where((issue) => issue.ready);
}

/// The picker's state over [board], which it follows until it is disposed.
class PlanPick extends ChangeNotifier {
  /// Reads the candidates of [board]'s project from [source] at once; [held] answers the issues the plan holds
  /// already, which are not listed.
  PlanPick({required this.board, required this.source, required this.held}) {
    board.addListener(_boardChanged);
    _revision = board.snapshot?.revision;
    _index();
    unawaited(_read());
  }

  final ProjectBoard board;
  final PlannerSource source;
  final Set<String> Function() held;

  /// The most characters the planner takes of a search.
  static const mostText = 1000;

  bool _disposed = false;
  String? _revision;

  // The judgment of every issue, and why the last read of it was refused.
  PlanCandidates? _judged;
  String? _problem;
  int _reads = 0;
  Map<String, PlanCandidate> _candidates = const {};

  // Each issue of the board once, with the first story that lists it, or none.
  Map<String, (Issue, Story?)> _issues = const {};

  // The search: the words in the field, the issues found for [_foundFor], and why the last search was refused.
  String _text = '';
  Set<String>? _found;
  String _foundFor = '';
  String? _searchProblem;
  bool _finding = false;
  bool _findAgain = false;

  final Set<String> _picked = {};
  List<String> _dropped = const [];
  final Set<String> _open = {};
  final Set<String> _foldedInSearch = {};

  String? _selected;
  IssueDetail? _detail;
  String? _detailProblem;
  String? _openProblem;
  int _detailReads = 0;

  PlanPickView _view = PlanPickView.ready;
  String? _repository;
  String? _priority;

  // ---- What the planner judged ----

  /// Whether the planner has judged the board; false before its first answer.
  bool get judged => _judged != null;

  /// Whether its judgment is of the board as it stands; only then can an issue be picked.
  bool get current => _judged != null && _problem == null && _judged!.revision == board.snapshot?.revision;

  /// The planner's words where it refused to judge.
  String? get problem => _problem;

  /// The planner's words where it refused the search, which then narrows nothing.
  String? get searchProblem => _searchProblem;

  /// Whether the board has the field a released plan marks its issues in; true while the planner has not said.
  bool get planField => _judged?.planField ?? true;

  /// Whether [id] can be picked now.
  bool mayPick(String id) => current && (_candidates[id]?.ready ?? false) && !held().contains(id);

  /// Whether anything picked can be added now.
  bool get mayAdd => _picked.any(mayPick);

  /// What the picker says of [id]; while none can be picked no blocker is offered and nothing is called ready.
  PlanPickSay say(String id) {
    final inPlan = {..._picked, ...held()};
    final said = planPickSay(
      id,
      _candidates,
      (blocker) => inPlan.contains(blocker) || inPlan.contains(_issues[blocker]?.$1.parent),
      parentOf: (issue) => _issues[issue]?.$1.parent,
    );
    return current ? said : PlanPickSay(said.words);
  }

  // ---- What is listed ----

  PlanPickView get view => _view;
  set view(PlanPickView view) {
    _view = view;
    notifyListeners();
  }

  /// The one repository listed; null for every one.
  String? get repository => _repository;
  set repository(String? repository) {
    _repository = repository;
    notifyListeners();
  }

  /// The one priority listed; null for any.
  String? get priority => _priority;
  set priority(String? priority) {
    _priority = priority;
    notifyListeners();
  }

  /// The repositories of the board's issues, by name, and the one chosen.
  List<String> get repositories =>
      {for (final (issue, _) in _issues.values) issue.repository, ?_repository}.toList()..sort();

  /// The priorities of the board's issues, the highest first, and the one chosen.
  List<String> get priorities =>
      {for (final (issue, _) in _issues.values) ?issue.priority, ?_priority}.toList()..sort((a, b) {
        final byRank = ProjectBoard.rank(a).compareTo(ProjectBoard.rank(b));
        return byRank != 0 ? byRank : a.compareTo(b);
      });

  /// The words whose hits are listed, to be marked; empty while none are.
  List<String> get marked => _found == null ? const [] : _foundFor.split(RegExp(r'\s+'));

  bool _within(PlanPickView view, String id) => switch (view) {
    PlanPickView.ready => _candidates[id]?.ready ?? false,
    PlanPickView.notBuilt => !(_candidates[id]?.built ?? false),
    PlanPickView.everything => true,
  };

  bool _passes(Issue issue) =>
      (_repository == null || issue.repository == _repository) &&
      (_priority == null || issue.priority == _priority) &&
      (_found?.contains(issue.id) ?? true);

  /// How many issues [view] lists with the search and the filters as they stand.
  int count(PlanPickView view) {
    final inPlan = held();
    return _issues.values
        .where((each) => !inPlan.contains(each.$1.id) && _passes(each.$1) && _within(view, each.$1.id))
        .length;
  }

  /// The stories with an issue to list, in the board's order, and the issues of no story last.
  List<PlanPickStory> get stories {
    final inPlan = held();
    PlanPickStory group(Story? story, List<Issue> issues) {
      final outside = [
        for (final issue in issues)
          if (!inPlan.contains(issue.id)) issue,
      ];
      return PlanPickStory(story, [
        for (final issue in outside)
          if (_passes(issue) && _within(_view, issue.id)) _shown(issue),
      ], outside.length);
    }

    final snapshot = board.snapshot;
    return [
      for (final story in snapshot?.stories ?? const <Story>[]) group(story, story.issues),
      group(null, snapshot?.noStory ?? const []),
    ].where((story) => story.issues.isNotEmpty).toList();
  }

  PlanPickIssue _shown(Issue issue) => PlanPickIssue(issue, _candidates[issue.id], [
    for (final blocker in issue.blockedBy)
      if (!(_candidates[blocker]?.built ?? false)) blocker,
    for (final wait in issue.waitsHolding) wait.spoken,
  ]);

  /// Whether [story]'s issues are unfolded: while a search narrows the list each is, until the person folds it.
  bool isOpen(PlanPickStory story) => _found == null ? _open.contains(story.id) : !_foldedInSearch.contains(story.id);

  void fold(PlanPickStory story) {
    final set = _found == null ? _open : _foldedInSearch;
    if (!set.remove(story.id)) set.add(story.id);
    notifyListeners();
  }

  // ---- What is picked ----

  bool isPicked(String id) => _picked.contains(id);
  int get picked => _counted.length;

  // What is picked beside what the plan holds by now, which another window may have added.
  Set<String> get _counted => _picked.difference(held());

  /// How many stories the picked issues belong to; an issue of no story counts none.
  int get pickedStories => {for (final id in _counted) ?_issues[id]?.$2?.id}.length;

  /// What was picked and can no longer be planned, until the person picks again; null for nothing.
  String? get dropped => _dropped.isEmpty ? null : planPickDropped(_dropped);

  void toggle(String id) => _pick([id], !_picked.contains(id));

  /// Picks [id] beside what is picked.
  void take(String id) => _pick([id], true);

  /// Whether every ready issue listed of [story] is picked.
  bool isStoryPicked(PlanPickStory story) =>
      story.ready.isNotEmpty && story.ready.every((issue) => _picked.contains(issue.id));

  /// Picks the ready issues listed of [story], or none of them where all are picked.
  void toggleStory(PlanPickStory story) => _pick([for (final issue in story.ready) issue.id], !isStoryPicked(story));

  void _pick(Iterable<String> ids, bool on) {
    _dropped = const [];
    if (on) {
      _picked.addAll(ids.where(mayPick));
    } else {
      _picked.removeAll(ids);
    }
    notifyListeners();
  }

  void clear() {
    _dropped = const [];
    _picked.clear();
    notifyListeners();
  }

  /// The picked issues as a draft takes them, in the board's order, each once with the first story it can name.
  List<PlanDraftIssue> get picks => [
    for (final (issue, _) in _issues.values)
      if (_picked.contains(issue.id) && mayPick(issue.id)) PlanDraftIssue(issue: issue.id, story: _named(issue)),
  ];

  /// The first story a draft takes [issue] with: one that names the issue itself or its direct parent. The board lists
  /// a sub-issue further below under its story too, but a draft would refuse it there, so it goes without a story.
  String? _named(Issue issue) {
    for (final story in board.snapshot?.stories ?? const <Story>[]) {
      final listed = {for (final each in story.issues) each.id: each};
      bool names(String? id) => listed.containsKey(id) && !listed.containsKey(listed[id]!.parent);
      if (names(issue.id) || listed.containsKey(issue.id) && names(issue.parent)) return story.id;
    }
    return null;
  }

  // ---- The details of one issue ----

  /// The issue whose details are shown, with the first story that lists it; null for none.
  (PlanPickIssue, Story?)? get selected => switch (_issues[_selected]) {
    (final issue, final story) => (_shown(issue), story),
    null => null,
  };

  /// The selected issue with its text; null until it is read.
  IssueDetail? get detail => _detail;

  /// Why the selected issue could not be read.
  String? get detailProblem => _detailProblem;

  /// Why the selected issue's page could not be opened.
  String? get openProblem => _openProblem;

  /// Keeps [error] as why the selected issue's page could not be opened.
  void openFailed(Object error) {
    if (_disposed) return;
    _openProblem = planningFailureWords(error);
    notifyListeners();
  }

  /// Shows the details of [id], or none.
  void select(String? id) {
    if (id == _selected) return;
    _selected = id;
    _detail = null;
    _detailProblem = null;
    _openProblem = null;
    notifyListeners();
    unawaited(_readDetail());
  }

  Future<void> _readDetail() async {
    final read = ++_detailReads;
    final id = _selected;
    if (id == null) return;
    IssueDetail? detail;
    String? problem;
    try {
      final reply = await board.tracker.getIssue(board.project, id);
      if (reply.issue.id != id) throw const FormatException('The planner did not return the requested issue.');
      detail = reply.issue;
    } catch (error) {
      problem = planningFailureWords(error);
    }
    if (_disposed || read != _detailReads) return;
    _detail = detail ?? _detail;
    _detailProblem = problem;
    notifyListeners();
  }

  // ---- The reads ----

  /// Lists only the issues the planner finds for [text]; blanks alone list every one.
  void search(String text) {
    final trimmed = text.trim();
    if (trimmed == _text) return;
    _text = trimmed;
    if (trimmed.isEmpty) {
      _found = null;
      _searchProblem = null;
      _foldedInSearch.clear();
      notifyListeners();
      return;
    }
    unawaited(_find());
  }

  /// Asks for the words in the field, one search at a time: words typed meanwhile are asked once it is answered, and
  /// an answer to words no longer in the field is dropped.
  Future<void> _find() async {
    _findAgain = true;
    if (_finding) return;
    _finding = true;
    while (!_disposed && _findAgain && _text.isNotEmpty) {
      _findAgain = false;
      final asked = _text;
      Set<String>? found;
      String? problem;
      try {
        final answer = await source.readPlanCandidates(board.project, text: asked);
        found = {for (final candidate in answer.candidates) candidate.issue};
      } catch (error) {
        problem = planningFailureWords(error);
      }
      if (_disposed || asked != _text) continue;
      if (asked != _foundFor) _foldedInSearch.clear();
      _found = found;
      _foundFor = asked;
      _searchProblem = problem;
      notifyListeners();
    }
    _finding = false;
  }

  Future<void> _read() async {
    final read = ++_reads;
    PlanCandidates? judged;
    String? problem;
    try {
      judged = await source.readPlanCandidates(board.project);
    } catch (error) {
      problem = planningFailureWords(error);
    }
    if (_disposed || read != _reads) return;
    if (judged != null) {
      _judged = judged;
      _candidates = {for (final candidate in judged.candidates) candidate.issue: candidate};
    }
    _problem = problem;
    _drop();
    notifyListeners();
  }

  /// Takes back what is picked and can no longer be planned; what the plan holds by now is taken back unsaid.
  void _drop() {
    if (!current) return;
    final inPlan = held();
    final gone = _picked.where((id) => !mayPick(id)).toList();
    if (gone.isEmpty) return;
    _picked.removeAll(gone);
    _dropped = {..._dropped, ...gone.where((id) => !inPlan.contains(id))}.toList();
  }

  void _boardChanged() {
    if (_disposed) return;
    final revision = board.snapshot?.revision;
    if (revision == _revision) return;
    _revision = revision;
    _index();
    if (!_issues.containsKey(_selected)) {
      _selected = null;
      _detail = null;
      _detailProblem = null;
    }
    if (current) {
      // The planner's answer was ahead of the board, which has now caught up with it.
      _drop();
    } else {
      unawaited(_read());
    }
    if (_text.isNotEmpty) unawaited(_find());
    unawaited(_readDetail());
    notifyListeners();
  }

  void _index() {
    final issues = <String, (Issue, Story?)>{};
    for (final story in board.snapshot?.stories ?? const <Story>[]) {
      for (final issue in story.issues) {
        issues.putIfAbsent(issue.id, () => (issue, story));
      }
    }
    for (final issue in board.snapshot?.noStory ?? const <Issue>[]) {
      issues.putIfAbsent(issue.id, () => (issue, null));
    }
    _issues = issues;
  }

  @override
  void dispose() {
    _disposed = true;
    if (!board.disposed) board.removeListener(_boardChanged);
    super.dispose();
  }
}

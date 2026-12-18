import 'dart:async';

import 'package:flutter/foundation.dart';

import '../shared/client.dart';
import 'issue_filter.dart';
import 'board_models.dart';
import 'held_models.dart';
import 'move_models.dart';
import '../plans/run_models.dart';
import '../shared/reading.dart';
import '../plans/plan_keys.dart';
import '../shared/planning_limits.dart';
import '../shared/planning_machines.dart';
import '../plans/plans_read.dart';
import '../plans/project_work.dart';
import '../shared/hooks.dart';
import '../plans/run_attention.dart';
import '../shared/seconds.dart';
import '../plans/task_runs.dart';
import '../plans/story_work.dart';
import '../plans/story_work_order.dart';
import 'ui/planning_state_kind.dart';
import 'ui/planning_detail_widgets.dart' show planningLocalTime;
import 'planning_client.dart';
import 'tracker_source.dart';
import '../shared/planning_load.dart';
import '../plans/planner_source.dart';

part 'board_commands.dart';
part 'board_view_state.dart';
part 'save_tracker.dart';
part '../plans/story_starts.dart';

/// The priority limits offered above a board.
enum PriorityLimit {
  /// All reported priorities, including unknown ones.
  all('All priorities', null),

  /// Highest alone.
  highest('Highest only', 0),

  /// Highest and High.
  high('High and above', 1),

  /// Highest, High and Medium.
  medium('Medium and above', 2);

  const PriorityLimit(this.label, this.maximum);

  /// The label shown in the filter.
  final String label;

  /// The greatest rank included, or null for all.
  final int? maximum;
}

/// View choices retained for one project independently of its serving machine.
class BoardPreferences {
  /// The priority limit.
  PriorityLimit priority = PriorityLimit.all;

  /// The search over identifier and title.
  String search = '';

  /// Each phase's last vertical position by phase name, retained across provider replacements; each phase scrolls on
  /// its own.
  final Map<String, double> phaseOffsets = {};

  /// Each column at the board's end for a state no phase shows, its last vertical position by the state's value;
  /// apart from [phaseOffsets], so no phase's name can stand for one of them.
  final Map<String, double> unplacedOffsets = {};

  /// The last horizontal board position, retained across provider replacements.
  double horizontalOffset = 0;

  /// Phase names folded to marks and counts: only Done, which holds the closed stories, so a first open shows every
  /// open story's card whole.
  final Set<String> foldedPhases = {'Done'};

  /// State names folded to their heading; every box starts open.
  final Set<String> foldedStates = {};

  /// Stories whose issue lists are unfolded.
  final Set<String> expandedStories = {};

  /// States whose card of issues in no story is unfolded.
  final Set<String> expandedNoStoryStates = {};

  /// States whose card shows all issues in no story rather than the first twenty.
  final Set<String> allNoStoryStates = {};

  /// Stories whose page shows its description folded to its heading.
  final Set<String> foldedDescriptions = {};

  final Map<String, BoardIssueFilter> _issueLists = {};

  /// The search and sort of [story]'s issue list on its page, kept across leaving the page.
  BoardIssueFilter issueList(String story) => _issueLists.putIfAbsent(story, BoardIssueFilter.new);
}

/// A card's move of this window not yet seen ended - previewed, asked about, being sent, in the planner's queue or
/// unanswered - kept apart from the planner's state, so its card stands at its target until the board shows its end.
class PendingMove {
  /// Records the state the person saw and the target.
  PendingMove(this.from, this.to, {this.isIssue = false, this.corrects, this.version = ''});

  /// The warning this move sets right as its correction offers, whose preview is always asked about; null for a move
  /// the person made on the board.
  final BoardWarning? corrects;

  /// Whether this destination belongs to an issue rather than a story.
  final bool isIssue;

  /// The state the person saw when the move began.
  String from;

  /// The version of the moved item the move was judged on, as the person saw it; empty when none was shown.
  final String version;

  /// The requested destination.
  final String to;

  /// Whether a save of this move went unanswered in time and may still land.
  bool unanswered = false;

  /// Whether the move is being sent to the planner now.
  bool sending = false;

  /// The save the planner took the move into, once it answered; null before.
  String? save;

  /// The revision of the board shown when the planner answered the save: a board of another revision that lists the
  /// save nowhere shows it ended.
  String? answeredAt;
}

/// A write the watch has yet to show: what the watch delivered since it began, and once it is answered, what it
/// waits for.
class _SaveWait {
  _SaveWait(this.source, this.name, this.before);

  /// The board the write was made on.
  final TrackerSource source;
  final String name;

  /// The revision the board stood at when the write began; null before any board.
  final String? before;

  /// Every revision the watch delivered since the write began: revisions are opaque, so only equality proves a board.
  final Set<String> seen = {};

  /// The boards the watch delivered since the write began.
  int frames = 0;

  /// Whether the write was answered and waits for its board.
  bool waiting = false;

  /// The revision awaited; null where the next board ends the wait.
  String? awaited;

  /// Past it, the board is read whole instead.
  Timer? deadline;

  /// The writes already answered when this one began: the planner keeps a project's writes in a row, so this one
  /// committed after them, and the board that shows it shows them.
  final List<_SaveWait> earlier = [];

  /// Whether the change shows only on the stream's board, which no read beside it brings; past its deadline the watch
  /// is opened anew once.
  bool streamOnly = false;

  /// Whether that read runs.
  bool reading = false;
}

class _StoryStart {
  bool pending = true;
  bool confirmed = false;
}

/// A move whose preview warned, or one into a closed state whose store keeps a reason: it waits for the person's
/// Confirm or Cancel, and nothing is saved before.
class MoveQuestion {
  /// Takes the move, its preview and the revision the preview was answered for; [asksReason] offers the reason, which
  /// starts as the one the move carries, so a move asked about again keeps what was typed.
  MoveQuestion(
    this.key,
    this.move,
    this.preview,
    this.revision, {
    this.again = false,
    this.asksReason = false,
    this.corrects,
  }) : reason = ValueNotifier(move.reason ?? '');

  /// The warning the move sets right as its correction offers, or null for a move the person made on the board.
  final BoardWarning? corrects;

  /// Whether the person may give a reason why the item is closed, which may stay empty.
  final bool asksReason;

  /// The reason as typed, trimmed when it is sent.
  final ValueNotifier<String> reason;

  /// Why the typed reason cannot be sent, as the planner would refuse it; null when it can.
  String? get reasonRefused => asksReason ? planningReasonRefusal(reason.value) : null;

  /// The move's key in [ProjectBoard.pending].
  final String key;

  /// The move as it is saved.
  final BoardMove move;

  /// The preview shown, with the warnings the window added.
  final MovePreview preview;

  /// The revision the save goes against.
  final String revision;

  /// Whether planning changed since the person confirmed it, so it is asked anew.
  final bool again;

  /// What the person confirms.
  List<MoveWarning> get warnings => preview.warnings;
}

/// A correction other than a move whose preview waits for the person's Confirm or Cancel; nothing is saved before.
class CorrectionQuestion {
  /// Takes the correction, its preview and the warning it sets right.
  const CorrectionQuestion(this.correction, this.preview, this.warning);

  /// The correction as it is saved.
  final ItemCorrection correction;

  /// What the planner answered it would write.
  final CorrectionPreview preview;

  /// The warning it sets right, as the board showed it.
  final BoardWarning warning;
}

/// A project's board, replaced only by whole replies from its machine.
class ProjectBoard extends ChangeNotifier {
  /// Keeps independently retained view choices; watches its project at once unless [watching] is false, and then only
  /// once [watch] opens it.
  ///
  /// [unansweredWait] and [readWait] are their defaults times [limits]' `services` unless given.
  ProjectBoard(
    this.tracker,
    this.project, {
    PlannerSource? planner,
    BoardPreferences? preferences,
    this.limits = PlanningLimits.ones,
    Duration? unansweredWait,
    Duration? readWait,
    bool watching = true,
  }) : planner = planner ?? NoPlanner(),
       preferences = preferences ?? BoardPreferences(),
       unansweredWait = unansweredWait ?? limits.servicesOf(defaultUnansweredWait),
       readWait = readWait ?? limits.servicesOf(defaultReadWait) {
    _following = watching;
    if (watching) _listen();
  }

  /// How long moves of a save answered too late wait by default, before the factor `services`: past the planner's
  /// own bounds on a save, 30 s for the store's lock and a few Git calls of 60 s each.
  static const defaultUnansweredWait = Duration(minutes: 5);

  /// How long a save waits by default for the watch to show its change, and a read beside the moves may take, before
  /// the factor `services`: the planner's own bound on a read, which the HTTP source also keeps.
  static const defaultReadWait = Duration(seconds: 30);

  /// The factors this board's limits follow.
  final PlanningLimits limits;

  /// Where the board is read and written.
  TrackerSource tracker;

  /// Where the runs and the plans of the board's project are; a [NoPlanner] where none are kept, and then no work is
  /// started.
  PlannerSource planner;

  /// The project name sent to that machine.
  String project;

  /// Choices belonging to the project.
  final BoardPreferences preferences;

  /// How long moves of a save answered too late may wait to show on the board before they are told as not saved.
  final Duration unansweredWait;

  /// How long a save waits for the watch to show its change before the board is read whole instead, and how long a
  /// read beside the moves may take before it is told as failed, so a hang holds no Reload and no queued move for good.
  final Duration readWait;

  Timer? _unansweredDeadline;

  /// The last whole reply, retained visibly stale after a failure.
  BoardSnapshot? snapshot;

  /// The daemon's error, or an ended-watch explanation.
  String? problem;

  /// Whether the daemon explicitly lacks this feature.
  bool unsupported = false;

  /// Whether changes are still arriving.
  bool live = false;

  /// Whether the watch is recovering, until its next board is accepted.
  bool catchingUp = false;

  /// Whether a Reload opens the watch anew, until its first board or its end: the board shown meanwhile keeps
  /// taking moves, each saved against the revision it shows.
  bool reopening = false;

  /// A Reload's reopen asked for while a save ran, a move was asked about or a story action waited, opened once that
  /// ends.
  bool _reopenQueued = false;

  /// Whether a Reload's read of the story list runs; it holds no move.
  bool _reloading = false;

  /// Counts every move or story-list change asked for and every move refused, so a Reload's read clears no word of
  /// one made while it read.
  int _moveTurns = 0;

  /// Whether the board shown takes moves: a complete board whose watch is live, or one a Reload opens anew.
  bool get takesMoves => snapshot?.complete == true && (live || reopening);

  /// How far the planner's read of the board is while it reads, as its watch tells it; null otherwise.
  PlanningLoad? loading;

  /// Why the planner's last read of the whole board failed, in words, while the board it had stands; null once a
  /// board came.
  String? readProblem;

  /// The refusal behind [readProblem], kept whole so a part of the screen can answer it; null with it.
  PlanningRefusal? readRefusal;

  /// Whether a Reload's read of the whole board runs at the planner; a change made meanwhile is saved at once.
  bool fetching = false;

  /// Whether the planner only looks for changes on a live board: told as a line, never as a read of the board.
  bool get lookingLive => live && loading?.look == true;

  /// Whether Reload waits: a save, a Reload or the planner's read of the board runs; a look on a live board does not
  /// hold it.
  bool get reloadHeld => saving || fetching || loading != null && !lookingLive;

  /// How long a Reload's bar stands after the planner answered, until its watch tells the read behind the answer.
  @visibleForTesting
  static Duration fetchTold = const Duration(seconds: 10);

  Timer? _fetchWait;

  /// Whether the watch tells a Reload's read, which then runs behind the refresh's answer.
  bool _tellsReads = false;

  /// Ends a Reload's own bar: the watch told the read, or a board, or it told nothing in time.
  void _endFetch() {
    _fetchWait?.cancel();
    _fetchWait = null;
    if (!fetching) return;
    fetching = false;
    if (!_disposed) notifyListeners();
  }

  VoidCallback? _unfollowReconnect;

  final Map<String, PendingMove> _pending = {};

  /// The saves of the planner's queue this board listed as pending since it opened, so one no longer listed has ended.
  final Set<String> _listedSaves = {};

  /// Past it, a save this window sent that the board neither lists nor shows ended is read whole.
  Timer? _settleDeadline;

  /// Whether the read past a save's deadline runs, so the boards it shows arm no further read.
  bool _settleReading = false;

  /// The reads made for saves still open since one last ended, which lengthen the wait before the next.
  int _settleTries = 0;

  /// Moves whose previews warned while another move was asked about, each asked in its turn.
  final List<MoveQuestion> _laterQuestions = [];

  /// The writes whose change the watch has yet to show: those still out, which record what the watch delivers
  /// meanwhile, and those answered.
  final List<_SaveWait> _writes = [];

  /// The revisions the saves answered since the watch opened were saved at, so the first board of a watch opened anew
  /// is judged against them.
  final Set<String> _landed = {};

  /// The planner's words for the last move of a card it refused, by the card's key, with the state the card stood in
  /// then; kept until the card moves again or the board shows it elsewhere.
  final Map<String, ({String words, String? state})> _cardRefusals = {};

  /// Whether a move, a save or a reload is in progress.
  bool saving = false;

  /// The move whose warnings wait for the person's choice, or null.
  MoveQuestion? question;

  /// Save, reload, or drop feedback, using daemon details on failures.
  String? moveProblem;

  /// The refused save, including typed details needed after a partial push.
  PlanningRefusal? moveRefusal;

  /// The last refusal, retained until a new read or board for reads or the next action for saves.
  PlanningRefusal? refusal;

  /// The latest read's start, retained across watch replacement so replayed progress cannot undo its refusal.
  DateTime? _readSince;

  /// The read [refusal] refused, or null where any read's progress may replace it.
  _RefusedRead? _refusedRead;

  /// The order of the last board received when [refusal] was kept; a board received later clears a read's refusal.
  int _refusalOrder = 0;

  /// Whether [refusal] answered the person's own action, which a board read cannot undo, so it waits for the next one.
  bool _actionRefusal = false;

  void _keepRefusal(Object error, {bool action = false}) {
    if (_actionRefusal && !action) return;
    refusal = error is PlanningRefusal ? error : null;
    _refusalOrder = _replyOrder;
    _refusedRead = _RefusedRead(_readSince);
    _actionRefusal = action;
  }

  void _clearRefusal({bool action = false}) {
    if (_actionRefusal && !action) return;
    _actionRefusal = false;
    refusal = null;
    _refusedRead = null;
  }

  /// The refusals a read that progresses proves wrong: the planner answers, and it reads the forge with the person's
  /// access.
  static const _disprovedByProgress = {
    'TimedOut',
    'PlannerUnreachable',
    'PlannerSilent',
    'NoAddress',
    'NoForgeAccess',
    'Unreachable',
  };

  /// The refusals that only say a Reload's fetch was not answered in time: the read it began goes on, so they refuse
  /// no read, and that read's own progress takes them back.
  static const _fetchTimeouts = {'TimedOut', 'PlannerSilent'};

  /// The words a Reload's refused fetch left in [moveProblem], so a read's progress can take them back.
  String? _reloadProblem;

  /// The read [_reloadProblem] refused, or null where a fetch only timed out and refused none.
  _RefusedRead? _reloadRead;

  /// Whether [error] only says a Reload's fetch was not answered in time.
  static bool _fetchTimedOut(Object? error) => error is PlanningRefusal && _fetchTimeouts.contains(error.name);

  /// Binds the words [moveProblem] holds for a Reload's refused fetch to the read a progress must belong to for taking
  /// them back: any read for a timeout, a later read for any other refusal progress disproves.
  void _bindReloadProblem(Object error) {
    _reloadProblem = error is PlanningRefusal && _disprovedByProgress.contains(error.name) ? moveProblem : null;
    _reloadRead = _fetchTimedOut(error) ? null : _RefusedRead(_readSince);
  }

  /// Keeps a Reload's refused fetch as the board's refusal; a timeout refuses no read, so any progress replaces it.
  void _keepReloadRefusal(Object error) {
    _keepRefusal(error);
    if (_fetchTimedOut(error) && !_actionRefusal) _refusedRead = null;
  }

  /// Replaces a read's refusal with a later read's progress; a refused action cannot be undone by a board read, nor
  /// does it hold back the Reload's own words.
  void _progressed({required bool began}) {
    final load = loading!;
    final kept = refusal;
    if (!_actionRefusal &&
        kept != null &&
        _disprovedByProgress.contains(kept.name) &&
        (_refusedRead?.replacedBy(load) ?? true)) {
      if (problem == planningFailureWords(kept)) problem = null;
      _clearRefusal();
    }
    final reloadProblem = _reloadProblem;
    if (reloadProblem != null && (_reloadRead?.replacedBy(load) ?? true)) {
      if (moveProblem == reloadProblem) moveProblem = null;
      _reloadProblem = null;
      _reloadRead = null;
    }
    if (began) {
      readProblem = null;
      readRefusal = null;
    }
  }

  void _beginAction() {
    // A read's refusal holds until a later read starts or a new board arrives.
    if (_actionRefusal) _clearRefusal(action: true);
    actionProblem = null;
    certifyAgain = null;
    heldSavesProblem = null;
    moveNotice = null;
  }

  /// Confirmation or revision-change feedback from the shared save.
  String? moveNotice;

  (TrackerSource, String, PlannerSource?)? _queuedProject;

  /// A board streamed during a save or reload, its order, and what its acceptance tells of the watch.
  (BoardSnapshot, int, VoidCallback)? _deferredSnapshot;

  int _replyOrder = 0;

  int _snapshotOrder = 0;

  /// The held saves as the planner's held-save read last named them.
  List<HeldSave> _heldSaves = const [];

  /// Whether this board has read the held-save list from its current source.
  bool heldSavesReported = false;

  /// The notes the planner gave on held saves it settled or resent itself, each shown once in the held saves' place
  /// until the person closes it.
  List<HeldNote> heldNotes = const [];

  /// The held saves this window dropped or resent itself: their leaving the list is the person's doing, not read.
  final Set<String> _ownHeldEnds = {};

  /// The held saves, by project and id, whose state was read once they left the list: each is read at most once, a
  /// failed read too, and its note shown once, also across a stream opened anew. The boards of one block share it.
  Set<String> notedSaves = {};

  /// The most held saves [notedSaves] remembers; the oldest are forgotten past it.
  static const notedMost = 1000;

  /// Closes the note on the held save [id].
  void closeHeldNote(String id) {
    if (!heldNotes.any((note) => note.id == id)) return;
    heldNotes = List.unmodifiable(heldNotes.where((note) => note.id != id));
    notifyListeners();
  }

  /// Reads once where each save stands that left the held list [before] without this window's drop or resend: the
  /// planner settled or resent it on its own, and a save it wrote whole may carry its note. A read that fails shows
  /// nothing and is not made again.
  void _heldLeft(TrackerSource source, String name, List<HeldSave> before) {
    final now = {for (final save in _heldSaves) save.id};
    for (final save in before) {
      final id = save.id;
      if (now.contains(id) || _ownHeldEnds.remove(id)) continue;
      if (!notedSaves.add('$name\u0000$id')) continue;
      while (notedSaves.length > notedMost) {
        notedSaves.remove(notedSaves.first);
      }
      unawaited(_readNote(source, name, id));
    }
  }

  Future<void> _readNote(TrackerSource source, String name, String id) async {
    final SaveState state;
    try {
      state = await source.readSave(name, id);
    } catch (_) {
      return;
    }
    final note = state.note;
    if (note == null || !_sameBoard(source, name) || _disposed) return;
    final shown = HeldNote(id, note);
    if (shown.words.trim().isEmpty) return;
    heldNotes = List.unmodifiable([...heldNotes, shown]);
    notifyListeners();
  }

  /// How many `saves` events the stream told; a save that left the board's pending saves is not taken as written
  /// while one of them is not yet read, since the list it names may hold that save.
  int _savesEvents = 0;

  /// How many of [_savesEvents] the last held-save read covers.
  int _savesEventsRead = 0;

  /// Whether the stream told a change of the held saves that no read of the list covers yet.
  bool get _heldSavesStale => _savesEvents != _savesEventsRead;

  /// The serial of the newest held-save read; an older read's answer is dropped.
  int _heldSavesRead = 0;

  /// The words of the last failed held-save read while they stand in [heldSavesProblem].
  String? _heldSavesReadFailure;

  /// Why the last read of the held saves failed, while no read has succeeded since and its words still stand in
  /// [heldSavesProblem]; null otherwise.
  String? get heldSavesReadProblem =>
      _heldSavesReadFailure != null && heldSavesProblem == _heldSavesReadFailure ? _heldSavesReadFailure : null;

  /// Whether the last held-save read failed, so the stream's next board reads the list again, whether or not a `saves`
  /// event comes with it.
  bool _heldSavesReadAgain = false;

  /// Reads `GET /projects/{project}/saves` into [heldSaves], then settles this window's saves against the list.
  Future<void> _readHeldSaves() async {
    final source = tracker;
    final name = project;
    final generation = _generation;
    final serial = ++_heldSavesRead;
    final events = _savesEvents;
    final List<HeldSave> saves;
    try {
      saves = await source.listHeldSaves(name);
    } catch (error) {
      if (!_sameBoard(source, name) || generation != _generation || serial != _heldSavesRead) return;
      _heldSavesReadAgain = true;
      final words = planningFailureWords(error);
      // A list that cannot be read keeps no card saving: a save the board shows ended ends, now or on a later board,
      // unsaid as written until a read of the list succeeds, and the held saves' problem says why the window cannot
      // tell whether it was held.
      final waited = _heldSavesStale;
      _savesEventsRead = events;
      final told = heldSavesProblem == words && _heldSavesReadFailure == words;
      heldSavesProblem = _heldSavesReadFailure = words;
      if (waited) _settleSaves();
      if (told && !waited) return;
      notifyListeners();
      return;
    }
    if (!_sameBoard(source, name) || generation != _generation || serial != _heldSavesRead) return;
    final before = heldSavesReported || _heldSaves.isNotEmpty ? _heldSaves : const <HeldSave>[];
    _heldSaves = List.unmodifiable(saves);
    _heldLeft(source, name, before);
    heldSavesReported = true;
    _heldSavesReadAgain = false;
    _savesEventsRead = events;
    // Only a failed read's own words leave; a refused resend or drop keeps saying why.
    if (heldSavesProblem != null && heldSavesProblem == _heldSavesReadFailure) heldSavesProblem = null;
    _heldSavesReadFailure = null;
    _settleSaves();
    notifyListeners();
  }

  /// Whether the board shown was made of a save's answer, not sent by the planner.
  bool _shownSynthetic = false;

  StreamSubscription<BoardSnapshot>? _watching;
  bool _following = true;

  /// Opens the project's stream where [selected]; else lets go of it with the reads and waits that follow it, the
  /// board shown staying as last read. The stream is let go at once, without waiting for its close: a wait on a
  /// close that some source ends in another zone would hold the next board's stream back with it.
  void watch(bool selected) {
    if (_disposed || _following == selected) return;
    _following = selected;
    if (selected) {
      _listen();
      return;
    }
    _generation++;
    _stopFollowingReconnect();
    live = false;
    catchingUp = false;
    reopening = false;
    _reopenQueued = false;
    loading = null;
    _failBoardWaits(const PlanningRefusal('NotFollowed', {}, 'the board of a project not shown is not read'));
    _endFetch();
    _settleDeadline?.cancel();
    _settleDeadline = null;
    // A write's wait for its board ends with the stream that was to bring it: the stream opened on return brings the
    // whole board, and a wait kept past it would hold back that stream's check of its first board for ever.
    for (final write in _writes) {
      write.deadline?.cancel();
      write.deadline = null;
      write.waiting = false;
    }
    _writes.clear();
    final watching = _watching;
    _watching = null;
    unawaited(watching?.cancel());
  }

  bool _disposed = false;

  /// Whether this board has released its listeners and watch.
  bool get disposed => _disposed;

  int _generation = 0;

  /// Invalidates retained actions even if a watch returns to the same source and project.
  int get generation => _generation;

  /// What the window does with this board's tasks: opens them.
  PlanningTaskChanges? taskChanges;

  /// Where the keys of this board's plans are certified; null where the window certifies none.
  PlanKeys? keys;

  /// What a start from a Needs you row of this board asks of the window; null until the window handed it.
  PlanningStartHooks? startHooks;

  /// Whether the window marked a row of Needs you seen, handed in by the boards that made this board.
  bool Function(PlanningAttention row)? rowSeen;

  /// Makes this board the one its boards show and follow, its stream opened and the one followed before let go;
  /// handed in by the boards that made it, null for a board of its own.
  VoidCallback? selectThis;

  /// Whether this board's stream failed and was not opened since, so the boards fall back to another provider of its
  /// project.
  bool get watchFailed => _watchFailed;
  bool _watchFailed = false;

  /// Whether this source has released its notifier and subscriptions.
  bool get isDisposed => _disposed;

  /// Subscribes only while this source exists; cancellation never touches a disposed notifier.
  VoidCallback follow(VoidCallback listener) {
    if (_disposed) return () {};
    addListener(listener);
    return () {
      if (!_disposed) removeListener(listener);
    };
  }

  void _listen() {
    if (_disposed || !_following) return;
    _watchFailed = false;
    final generation = ++_generation;
    heldSavesReported = false;
    // An event of an earlier watch is read by no read of this one; this watch's own events count from here.
    _savesEventsRead = _savesEvents;
    bool current() => !_disposed && generation == _generation;
    var ended = false;
    var reconnectVersion = 0;
    final source = tracker;
    final name = project;
    final reconnect = source is PlanningReconnect ? source as PlanningReconnect : null;
    // The saves answered from here on are what this watch's first board may predate.
    _landed.clear();
    var firstBoard = true;
    try {
      final watch = source.watchStories(name);
      // A watch that tells its own reconnect is followed alone; another watch of the project may reconnect meanwhile.
      final (Listenable?, bool Function()) told = switch (watch) {
        PlanningWatch(:final reconnecting) => (reconnecting, () => reconnecting.value),
        _ when reconnect != null => (reconnect, () => reconnect.isReconnecting(name)),
        _ => (null, () => false),
      };
      final (follows, reconnecting) = told;
      void changed() {
        if (!current() || !reconnecting()) return;
        reconnectVersion++;
        catchingUp = true;
        live = false;
        notifyListeners();
      }

      // The planner's read of the board, said while it reads, so a long first read shows how far it is.
      final progress = watch is PlanningWatch ? watch.loading : null;
      _tellsReads = watch is PlanningWatch && watch.tellsReads;
      void read() {
        if (!current() || loading == progress?.value) return;
        final load = progress?.value;
        final since = _readSince;
        final began = load != null && (since == null || load.since.isAfter(since));
        loading = load;
        if (load != null) {
          if (began) _readSince = load.since;
          _progressed(began: began);
        }
        // The read behind a Reload is told now: its bar is the watch's from here. A look the Reload may wait behind
        // is not that read.
        if (loading?.look != true) _endFetch();
        notifyListeners();
      }

      // A read that failed after the first board: said over the board, which stands, until the next one.
      final failed = watch is PlanningWatch ? watch.readFailed : null;
      final savesChanged = watch is PlanningWatch ? watch.savesChanged : null;
      // Counted at once, before a board that arrives with it is taken; read after the board.
      void saves() {
        if (!current()) return;
        if (savesChanged != null) _savesEvents++;
        scheduleMicrotask(() {
          if (current()) unawaited(_readHeldSaves());
        });
      }

      void readFailed() {
        if (!current()) return;
        final refusal = failed?.value;
        readRefusal = refusal;
        readProblem = refusal == null
            ? null
            : planningShown('The planner could not read the board again: ${planningFailureWords(refusal)}');
        if (refusal != null) _endFetch();
        notifyListeners();
      }

      progress?.addListener(read);
      failed?.addListener(readFailed);
      savesChanged?.addListener(saves);
      if (follows != null) follows.addListener(changed);
      _unfollowReconnect = () {
        progress?.removeListener(read);
        failed?.removeListener(readFailed);
        savesChanged?.removeListener(saves);
        follows?.removeListener(changed);
      };
      _watching = watch.listen(
        (reply) async {
          if (current()) {
            _lostError = null;
            _lostReopened = false;
          }
          _endFetch();
          final receivedVersion = reconnectVersion;
          final recovering = reconnecting();
          final order = ++_replyOrder;
          final first = firstBoard;
          firstBoard = false;
          if (savesChanged == null) {
            saves();
          } else if (_heldSavesReadAgain) {
            // A failed read of the list is made again on each board until one succeeds.
            scheduleMicrotask(() {
              if (current()) unawaited(_readHeldSaves());
            });
          }
          try {
            final prior = snapshot;
            final names = prior?.states.map((state) => state.name).toSet() ?? <String>{};
            final unknown = reply.stories.any(
              (story) => !names.contains(story.state) || story.issues.any((issue) => !names.contains(issue.state)),
            );
            // A whole board brings its own workflow, which a push elsewhere may have changed. The planner's stream
            // brings only whole boards here: its Board requires its states, a change frame carries them whenever they
            // changed and is merged into the whole board held. The workflow is read beside it only for a board that
            // names neither states nor faults, as a source without its workflow on the board sends.
            final workflow = reply.complete && (reply.states.isNotEmpty || reply.faults.isNotEmpty)
                ? reply
                : prior == null || unknown
                ? await tracker.planningWorkflow(project)
                : prior;
            if (!current()) return;
            final combined = _checked(BoardSnapshot.fromParts(workflow, reply));
            void settle() {
              if (!current()) return;
              if (order > _refusalOrder) _clearRefusal();
              problem = workflow.faults.isEmpty ? null : planningShown(workflow.faults.join('\n'));
              unsupported = false;
              if (!ended && receivedVersion == reconnectVersion && !recovering) catchingUp = false;
              live = !ended && !catchingUp;
              reopening = false;
            }

            if (saving) {
              // Held back, the board is not yet shown, so the watch stays stale until it is.
              // A board that read its workflow first may come after a newer one.
              if (order > (_deferredSnapshot?.$2 ?? 0)) {
                _deferredSnapshot = (combined, order, settle);
                _delivered(combined.revision);
              }
            } else {
              final shown = _accept(combined, order: order);
              settle();
              // A save whose change this board shows has ended; a board that was not shown shows none.
              if (shown) _delivered(combined.revision);
            }
            if (first) _checkFirstBoard(combined.revision);
            _answerBoardWaits(combined, order);
            notifyListeners();
          } catch (error) {
            if (!current()) return;
            _failBoardWaits(error);
            _keepRefusal(error);
            problem = planningFailureWords(error);
            live = false;
            reopening = false;
            notifyListeners();
          }
        },
        onError: (Object error) {
          if (!current()) return;
          _generation++;
          catchingUp = false;
          _stopFollowingReconnect();
          final watching = _watching;
          _watching = null;
          unsupported = planningUnsupported(error);
          _keepRefusal(error);
          problem = unsupported ? null : planningFailureWords(error);
          _watchFailed = true;
          _lostError = error;
          live = false;
          reopening = false;
          _failBoardWaits(error);
          // Let go before the boards are told, so a board they follow instead opens its stream after this one ended; a
          // retry can start without waiting on this terminal subscription's cancellation.
          unawaited(watching?.cancel());
          notifyListeners();
          _watchLost();
        },
        onDone: () {
          if (!current()) return;
          _watching = null;
          ended = true;
          const lost = PlanningRefusal('PlannerUnreachable', {}, 'the planner ended the board\'s stream');
          _lostError = lost;
          _failBoardWaits(lost);
          live = false;
          reopening = false;
          catchingUp = false;
          _stopFollowingReconnect();
          notifyListeners();
          _watchLost();
        },
      );
      // Told only once the watch stands, so a listener that closes or rebinds the board cancels this watch.
      changed();
    } catch (error) {
      _stopFollowingReconnect();
      catchingUp = false;
      _keepRefusal(error);
      unsupported = planningUnsupported(error);
      problem = unsupported ? null : planningFailureWords(error);
      _watchFailed = true;
      _lostError = error;
      live = false;
      reopening = false;
      _failBoardWaits(error);
      _watchLost();
    }
  }

  /// Reads the board once more, numbered after the first board of a watch opened anew, when a save answered since the
  /// watch opened is not the board's revision and no write still waits for its own: the planner may have read that
  /// board before the save, and nothing else would bring the save's.
  void _checkFirstBoard(String revision) {
    final waited = _writes.any((write) => write.waiting && write.awaited != null);
    if (_landed.isEmpty || _landed.contains(revision) || waited) return;
    unawaited(_readAfterFirstBoard(tracker, project));
  }

  Future<void> _readAfterFirstBoard(TrackerSource source, String name) async {
    try {
      await _readBeside(source, name);
    } catch (error) {
      if (_sameBoard(source, name)) {
        _addProblem('Saved, but planning could not be read again: ${planningFailureWords(error)}');
      }
    }
  }

  void _stopFollowingReconnect() {
    _unfollowReconnect?.call();
    _unfollowReconnect = null;
  }

  /// Story work read from this exact provider, retained while its watch is stale.
  final Map<String, StoryWorkStatus> storyWork = {};

  /// Failures to read story work, retained in the daemon’s words.
  final Map<String, String> workProblems = {};

  /// Per story, why its order's start waits for something the person does in Porelo, until the story is at work or
  /// the person starts anew.
  final Map<String, String> startWaits = {};

  /// The last story action’s refusal, when one was reported.
  String? actionProblem;

  /// What Certify again does where the window refused the key of a start the person pressed; null where nothing was
  /// refused. It stands only while the refusal does.
  Future<void> Function()? certifyAgain;

  /// Why the last Resend or Drop of a held save did not happen, or null; the held saves show it only while it is still
  /// the board's [actionProblem], so another action's words, or a later one's, never stand there.
  String? heldSavesProblem;

  /// Methods this machine explicitly cannot perform yet.
  final Map<String, String> unavailableActions = {};

  /// Whether a story action is awaiting its answer.
  bool actionBusy = false;

  final Map<String, BoardSnapshot> _workSnapshots = {};

  /// Stories whose older daemon cannot supply missing watch fields.
  final Set<String> workUnsupported = {};

  /// Whether a discussion of an idea is being asked for or handed to the planner.
  bool discussing = false;

  // Kept apart from the snapshot: a board read again by its workflow and stories names no repositories.
  List<String> _repositories = const [];

  // Kept apart from the snapshot as the repositories are, which a story list does not name either.
  List<RepositoryWarning> _repositoryWarnings = const [];

  final Map<String, _PendingPriority> _priorities = {};

  /// The items being read anew from the tracker, by id.
  final Set<String> _readingAnew = {};

  final Map<String, _PendingPriority> _issuePriorities = {};

  /// Why the planner holds back an item with [warnings], in the words of those that hold it; null when none does.
  /// Work is held by [BoardWarning.holds]; with [change], moves and edits are, by [BoardWarning.holdsChange].
  static String? heldBy(List<BoardWarning> warnings, {bool change = false}) {
    final words = [
      for (final warning in warnings)
        if (change ? warning.holdsChange : warning.holds)
          planningShown(warning.text.isEmpty ? warning.kind : warning.text, multiline: false),
    ];
    return words.isEmpty ? null : 'the planner holds it: ${words.join(' ')}';
  }

  /// The correction [warnings] offer that the window knows, with the warning offering it; null when none does.
  static (BoardWarning, OfferedCorrection)? offeredCorrection(List<BoardWarning> warnings, {required bool story}) {
    for (final warning in warnings) {
      final correction = warning.correction;
      if (correction == null) continue;
      // A Move sets an issue's state, a Priority a story's; any other is offered as none.
      if (correction.kind == (story ? OfferedCorrection.priority : OfferedCorrection.move)) {
        return (warning, correction);
      }
    }
    return null;
  }

  /// The correction other than a move whose preview waits for the person's Confirm or Cancel; null when none does.
  CorrectionQuestion? correctionQuestion;

  /// The issue made outside the project whose add is out, or null; its row offers no second add meanwhile.
  String? listing;

  /// Whether the board still shows [source]'s [name]: a save's end is told to the board it was made on, whatever
  /// watch failed or opened again meanwhile, and never to another project's.
  bool _sameBoard(TrackerSource source, String name) => !_disposed && identical(tracker, source) && project == name;

  BoardSnapshot _checked(BoardSnapshot reply) {
    if (!reply.complete || reply.revision.isEmpty) {
      throw StateError('The planner did not report a complete planning board and revision.');
    }
    return reply;
  }

  /// The board the open stream showed last, or holds back while a save runs; null while no stream is open or none came
  /// yet. The stream's board is the board: the window reads none beside it.
  BoardSnapshot? _streamedBoard(TrackerSource source, String name) {
    final held = _deferredSnapshot?.$1 ?? snapshot;
    return _sameBoard(source, name) && _watching != null && live && held != null && held.complete ? held : null;
  }

  /// Each wait for the stream's next board, answered with that board and its number once it is shown or held back.
  final List<Completer<(BoardSnapshot, int)>> _boardWaits = [];

  /// Answers every wait for the stream's next board with [board], numbered [order].
  void _answerBoardWaits(BoardSnapshot board, int order) {
    _firstAwaited = false;
    final waits = List.of(_boardWaits);
    _boardWaits.clear();
    for (final wait in waits) {
      if (!wait.isCompleted) wait.complete((board, order));
    }
  }

  /// Fails every wait for the stream's next board with [error]: the stream that was to bring it ended.
  void _failBoardWaits(Object error) {
    _firstAwaited = false;
    final waits = List.of(_boardWaits);
    _boardWaits.clear();
    for (final wait in waits) {
      if (!wait.isCompleted) wait.completeError(error);
    }
  }

  /// The board as the stream shows it, with its number: the one it showed last while it is open and live, unless
  /// [fresh]; else the first board of the stream opened anew, whose first frame is the whole board. A board that does
  /// not come within [readWait] fails the read as timed out.
  Future<(BoardSnapshot, int)> _read({bool fresh = false}) async {
    if (!fresh) {
      if (_streamedBoard(tracker, project) case final held?) return (held, _deferredSnapshot?.$2 ?? _snapshotOrder);
    }
    return _nextBoard(tracker, project, fresh: fresh);
  }

  /// Why the last stream failed or ended before it brought a board; null once a stream brought one.
  Object? _lostError;

  /// Why this board's stream failed or ended, while none stands and no stream brought a board since; null otherwise.
  Object? get lostError => _watching == null ? _lostError : null;

  /// Whether a save's own read opened the lost stream anew since a stream last brought a board: the saves waiting
  /// then share that one opening, and a stream that fails again on it is not opened once more by them.
  bool _lostReopened = false;

  /// Waits for the next board of [source]'s [name] on the stream, opening the stream anew where none is open or where
  /// [fresh] asks for a board read after now. A stream that failed or ended is opened anew only where [reopensLost],
  /// for a person's action: a read the board makes of itself after the loss, which would open it again on each
  /// failure and ask the planner without pause, fails with the loss instead.
  Future<(BoardSnapshot, int)> _nextBoard(
    TrackerSource source,
    String name, {
    bool fresh = false,
    bool reopensLost = true,
  }) {
    if (!_sameBoard(source, name)) return Future.error(StateError('The planning board was closed.'));
    if (!_following) {
      return Future.error(const PlanningRefusal('NotFollowed', {}, 'the board of a project not shown is not read'));
    }
    final lost = _lostError;
    if (!fresh && !reopensLost && _watching == null && lost != null) return Future.error(lost);
    final wait = Completer<(BoardSnapshot, int)>();
    _boardWaits.add(wait);
    // A stream opened anew for an earlier wait brings a board read after now too, so it is not opened once more.
    if (fresh && !_firstAwaited || _watching == null) _openAnew();
    return wait.future.timeout(
      readWait,
      onTimeout: () {
        _boardWaits.remove(wait);
        // A stream that brought no board in time is opened anew by the next read that asks for a fresh one.
        if (_boardWaits.isEmpty) _firstAwaited = false;
        throw PlanningRefusal('TimedOut', const {}, 'the planner did not answer within ${secondsOf(readWait)} s');
      },
    );
  }

  /// Whether a stream opened anew for a wait has yet to bring its first board.
  bool _firstAwaited = false;

  /// Lets go of the stream at once, without waiting for its close, and opens it anew; its first board is the board.
  void _openAnew() {
    if (_disposed || !_following) return;
    _firstAwaited = true;
    _stopFollowingReconnect();
    final watching = _watching;
    _watching = null;
    unawaited(watching?.cancel());
    _listen();
  }

  /// Takes the stream's board beside the moves: the next board of a stream opened anew where none is open and live, or
  /// where [fresh] asks for a board read after now, held back like any streamed board while a save runs. Where the
  /// stream failed or ended, the loss is the answer unless [reopensLost], for a read paced by its own wait. Answers
  /// whether that board is the one shown now; [workflow] is kept for the callers, since the stream's board carries its
  /// workflow. A board that does not come within [readWait] fails as timed out.
  Future<bool> _readBeside(
    TrackerSource source,
    String name, {
    bool workflow = false,
    bool fresh = false,
    bool reopensLost = false,
  }) async {
    if (!fresh && _streamedBoard(source, name) != null) return false;
    final (_, order) = await _nextBoard(source, name, fresh: fresh, reopensLost: reopensLost);
    if (!_sameBoard(source, name) || snapshot == null || saving) return false;
    return _snapshotOrder == order;
  }

  /// Shows the newer of a read's board and one streamed while the read waited, so pending moves are reconciled only
  /// against the board that stays.
  void _acceptNewest(BoardSnapshot reply, int order, {bool reconcile = true}) {
    final deferred = _deferredSnapshot;
    _deferredSnapshot = null;
    if (deferred != null && deferred.$2 > order) {
      _accept(deferred.$1, order: deferred.$2, reconcile: reconcile);
    } else {
      _accept(reply, order: order, reconcile: reconcile);
    }
    // The board shown is at least as new as the one the watch brought, so the watch has caught up.
    deferred?.$3();
  }

  /// Shows [accepted] unless a board numbered later is shown; answers whether it did. A board the planner sent at the
  /// revision of a [synthetic] one still shown replaces it whatever its number, since it carries what the synthetic
  /// board lacks. A [synthetic] board is one made of a save's answer.
  bool _accept(BoardSnapshot accepted, {required int order, bool reconcile = true, bool synthetic = false}) {
    final prior = snapshot;
    final completes = _shownSynthetic && !synthetic && prior != null && prior.revision == accepted.revision;
    if (order <= _snapshotOrder && !completes) return false;
    // A read of the lists names no lock or unlisted issues; the last whole board's still stand.
    final whole = accepted.unlistedReported && accepted.vaultLockedReported;
    final kept = prior == null || whole ? accepted : BoardSnapshot.keeping(accepted, prior);
    // A read of the story list names no breaches; at the revision a whole board named them for, they still stand.
    final reply = !kept.rulesReported && prior != null && prior.rulesReported && prior.revision == kept.revision
        ? BoardSnapshot.ruledBy(kept, prior)
        : kept;
    snapshot = reply;
    _shownSynthetic = synthetic;
    // A correction previewed on the board before is confirmed on none: the person asks again on this one.
    if (prior?.revision != reply.revision) correctionQuestion = null;
    if (reply.repositoriesReported) _repositories = List.unmodifiable(reply.repositories);
    if (reply.repositoryWarningsReported) _repositoryWarnings = reply.repositoryWarnings;
    for (final story in reply.stories) {
      runOf(story.id).observe(story.work);
    }
    if (order > _snapshotOrder) _snapshotOrder = order;
    storyWork.clear();
    _workSnapshots.clear();
    workProblems.clear();
    workUnsupported.clear();
    unawaited(_readWork(reply, _generation));
    _reconcilePriorities(reply);
    // A card the board shows elsewhere than where its move was refused no longer needs the words.
    _cardRefusals.removeWhere((key, refused) {
      final now = _stateOfKey(reply, key);
      return now != null && now != refused.state;
    });
    if (reconcile) _reconcileMoves(reply);
    _settleSaves();
    return true;
  }

  /// The priority rank, with unknown or missing values after known ones.
  static int rank(String? priority) => switch (priority) {
    'Highest' => 0,
    'High' => 1,
    'Medium' => 2,
    'Low' => 3,
    'Lowest' => 4,
    _ => 5,
  };

  /// What the found issues were collected from, and the issues.
  (List<Object?>, Set<String>)? _found;

  /// What the columns were sorted from, and the columns; a board of hundreds of stories is sorted once per change,
  /// not once per column and frame.
  (List<Object?>, Map<String, List<BoardStory>>)? _columns;

  /// What the stories outside the phases were sorted from, and the stories; sorted once per change, as [cards] are.
  (List<Object?>, List<BoardStory>)? _unplaced;

  void _changed() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    for (final write in _writes.toList()) {
      _endWrite(write);
    }
    _unansweredDeadline?.cancel();
    _settleDeadline?.cancel();
    _fetchWait?.cancel();
    live = false;
    reopening = false;
    catchingUp = false;
    _stopFollowingReconnect();
    _generation++;
    _failBoardWaits(StateError('The planning board was closed.'));
    unawaited(_watching?.cancel());
    super.dispose();
  }
}

/// Keeps boards for watched projects and selects an available planning provider.
class MachineBoards extends ChangeNotifier {
  /// Observes the client's providers without opening anything of its own; with [agents] each board it makes can order
  /// work from its Needs you rows, on every board of the same project, through [wizards] when the window has them, and
  /// [press] does the window's part of a start the person pressed.
  ///
  /// With [seen], the rows the person marked seen leave [needsYou] and each board's cards, following its changes.
  /// With [taskChanges], each board it makes can open its tasks before any planning screen was shown.
  ///
  /// Each board it makes follows the limits of its source when that is a [PlanningLimited], 1.0 otherwise, so a
  /// source the window makes after its `Limits()` read reaches every board made from it.
  MachineBoards(
    this.client, {
    PlanningPress? press,
    PlanningChooseDiscussion? chooseDiscussion,
    PlanningAgents? agents,
    PlanningWizards? wizards,
    this.keys,
    this.seen,
    this.taskChanges,
    this.preferencesOf,
    bool watching = true,
  }) {
    _watching = watching;
    if (agents != null) {
      startHooks = PlanningStartHooks(
        press: press,
        chooseDiscussion: chooseDiscussion,
        agents: agents,
        machines: machinesOf,
        unavailableMachines: unavailableMachinesOf,
        wizards: wizards,
      );
    }
    client.addListener(_sync);
    seen?.addListener(_changed);
    plans.addListener(_plansChanged);
    _sync();
  }

  /// The providers of planning and what the window tells them.
  final PlanningClient client;

  /// Every plan of this machine, read through the first of its sources that reads plans; read when asked, never by
  /// itself.
  late final plans = PlanningPlans(
    () => client.providers.map((provider) => provider.planner).whereType<PlannerSource>().firstOrNull,
  );

  /// The machine [plans] are read from, as the window's connection names it; empty where none is reached.
  String get plansProvider =>
      client.providers
          .where((provider) => provider.planner != null && provider.planner is! NoPlanner)
          .firstOrNull
          ?.name ??
      '';

  void _plansChanged() {
    if (!_disposed) notifyListeners();
  }

  /// What the person marked seen in Needs you, kept by the window; null when the window keeps no marks.
  final PlanningSeen? seen;

  /// What a start from a Needs you row asks of the window, handed to each board this makes; null without it.
  PlanningStartHooks? startHooks;

  /// Where the keys of the plans are certified, handed to each board this makes; null without it.
  final PlanKeys? keys;

  /// The window's task changes, which open a story's tasks, handed to each board this makes; null without them.
  final PlanningTaskChanges? taskChanges;

  /// Every board of [board]'s project, by its machine.
  Map<ProjectBoard, String> machinesOf(ProjectBoard board) => {
    for (final source in sources.where((source) => source.project == board.project)) source: machineOf(source),
  };

  /// The machines known now that have not supplied [board]'s project.
  List<String> unavailableMachinesOf(ProjectBoard board) => [
    for (final machine in providerNames)
      if (!sources.any((source) => source.project == board.project && machineOf(source) == machine)) machine,
  ];
  final Map<(String, String), ProjectBoard> _boards = {};
  final Map<ProjectBoard, ProjectWork> _works = {};

  /// The `needsYou` and `atWork` each board's project was listed with last.
  final Map<ProjectBoard, (int?, int?)> _listedCounts = {};
  bool _watching = true;
  ProjectBoard? _following;
  String? _selectedSource;

  /// Whether this machine's boards are shown, so its selected board holds the one stream; else none does.
  set watching(bool value) {
    if (_watching == value) return;
    _watching = value;
    _changed();
  }

  /// The running work of [board]'s project: read on each new board while it is shown, else once its listed count
  /// changed.
  ProjectWork? workOf(ProjectBoard board) => _works[board];

  /// Whether [board] is the one shown, the only one that holds a stream.
  bool isShown(ProjectBoard board) => _watching && identical(board, _following);

  /// The planner's list entry of [board]'s project, from [board]'s own provider, so counts never cross machines.
  PlanningProjectEntry? entryOf(ProjectBoard board) => client.providers
      .where((provider) => provider.name == sourceOf(board) && provider.connected)
      .expand((provider) => provider.projectEntries)
      .where((entry) => entry.name == board.project)
      .firstOrNull;

  /// How many items of [board]'s project need the person: for the one shown, the items its Needs-you rows show, those
  /// of its stories and those in no story, and its held saves, null while the board is not live or read whole or its
  /// held saves are not read yet; from the planner's list for every other.
  int? needsCount(ProjectBoard board) {
    if (!identical(board, _following)) return entryOf(board)?.needsYou;
    if (!board.live || board.snapshot?.complete != true || !board.heldSavesReported) return null;
    return board.stories.fold<int>(0, (sum, story) => sum + attentionIssues(board, story).length) +
        board.noStory.where((issue) => issue.needsYou == true || issue.readingStopped == true).length +
        board.heldSaves.length;
  }

  final Map<String, BoardPreferences> _preferences = {};

  /// Where a project's view choices come from when something keeps them; this boards' own otherwise.
  final BoardPreferences Function(String project)? preferencesOf;
  String? _selected;
  bool _disposed = false;
  final Map<String, bool> _connected = {};

  void _sync() {
    if (_disposed) return;
    final providers = client.providers;
    final wanted = <(String, String), PlanningProvider>{
      for (final provider in providers)
        for (final project in provider.projects)
          if (provider.connected || _boards.containsKey((provider.name, project))) (provider.name, project): provider,
    };
    for (final key in _boards.keys.toList()) {
      if (!wanted.containsKey(key) || !identical(_boards[key]!.tracker, wanted[key]!.tracker)) {
        final removed = _boards.remove(key)!;
        _works.remove(removed)?.dispose();
        _listedCounts.remove(removed);
        removed.removeListener(_changed);
        removed.dispose();
      }
    }
    for (final entry in wanted.entries) {
      if (_boards[entry.key] case final existing?) {
        final connected = providers.any((provider) => provider.name == entry.key.$1 && provider.connected);
        // A board that failed, such as for a repository not yet named, tries again with each change.
        if (identical(existing, _following) &&
            connected &&
            (!existing.live && existing.problem != null || _connected[entry.key.$1] == false)) {
          unawaited(existing.changeProject(entry.value.tracker, entry.key.$2, planner: entry.value.planner));
        }
        continue;
      }
      final board = ProjectBoard(
        entry.value.tracker,
        entry.key.$2,
        planner: entry.value.planner,
        watching: false,
        preferences: _preferences.putIfAbsent(
          entry.key.$2,
          () => preferencesOf?.call(entry.key.$2) ?? BoardPreferences(),
        ),
        limits: switch (entry.value.tracker) {
          PlanningLimited(:final limits) => limits,
          _ => PlanningLimits.ones,
        },
      );
      board.startHooks = startHooks;
      if (taskChanges case final changes?) board.taskChanges = changes;
      board.keys = keys;
      board.rowSeen = (row) => _seenRow(board, row);
      board.selectThis = () => select(board.project, source: sourceOf(board), retry: true);
      board.notedSaves = _notedSaves;
      board.addListener(_changed);
      _boards[entry.key] = board;
      _works[board] = ProjectWork(board.planner, board.project)..addListener(_changed);
    }
    _connected
      ..clear()
      ..addEntries(providers.map((provider) => MapEntry(provider.name, provider.connected)));
    _changed();
    // A project not shown has its work read only when a listed count changed, never on each list: its items when
    // `needsYou` changed to one above none, its runs and tasks when `atWork` changed while known.
    for (final board in sources) {
      final entry = entryOf(board);
      final (needs, runs) = (entry?.needsYou, entry?.atWork);
      final before = _listedCounts[board];
      _listedCounts[board] = (needs, runs);
      if (identical(board, _following)) continue;
      final needsChanged = needs != null && needs > 0 && needs != before?.$1;
      final runsChanged = runs != null && runs != before?.$2 && (before?.$2 != null || runs > 0);
      if (needsChanged || runsChanged) _works[board]?.renew();
    }
  }

  void _changed() {
    if (_disposed) return;
    final chosen = selected;
    final next = _watching && chosen?.unsupported != true ? chosen : null;
    if (!identical(next, _following)) {
      _following = next;
      for (final board in sources) {
        _works[board]?.followBoard(identical(board, next) ? board : null);
      }
      // The stream of the board shown before is let go before the one shown now is opened.
      for (final board in sources) {
        if (!identical(board, next)) board.watch(false);
      }
      next?.watch(true);
    }
    _count();
    notifyListeners();
  }

  /// The stories waiting for review on the selected board; null while it is not read or not live.
  ValueListenable<int?> get review => _review;

  final ValueNotifier<int?> _review = ValueNotifier(null);

  void _count() {
    final board = _following;
    final waiting = planningStoryReviewState(board?.snapshot);
    _review.value = board == null || !planningFiguresKnown(board) || board.snapshot?.complete != true
        ? null
        : waiting == null
        ? 0
        : board.stories.where((story) => story.state == waiting).length;
  }

  /// Boards whose save waits for the planner's answer, including providers no longer selected: a save other than a
  /// move, or a move being sent. A move the planner took into its queue is written whether the window stays or not.
  Iterable<ProjectBoard> get pendingBoards => _boards.values.where((board) => board.saving || board.sendsMoves);

  /// Whether any board holds a save still waiting for its answer, so a leave is asked first.
  bool get hasPendingMoves => pendingBoards.isNotEmpty;

  /// The provider names known now, for saying which did not supply a project.
  List<String> get providerNames => [for (final provider in client.providers) provider.name];

  /// Ended story runs and stopped readings of the shown board that need a person, without the rows the window marks
  /// seen in [seen]; the projects not shown give theirs through their [workOf].
  List<PlanningNeedsYou> get needsYou => [
    for (final board in sources)
      if (identical(board, _following))
        for (final story in board.stories)
          for (final row in storyAttention(board, story))
            if (!_seenRow(board, row))
              PlanningNeedsYou(
                row.issue == null
                    ? 'story ended ${machineOf(board)}/${board.project}/${story.id}'
                    : 'reading ${machineOf(board)}/${board.project}/${row.issue!.id}',
                machineOf(board),
                row,
              ),
  ];

  /// Whether the window marked [row] of [board] seen.
  bool _seenRow(ProjectBoard board, PlanningAttention row) {
    final machine = machineOf(board);
    if (row.endOn(machine) case final end?) return seen?.endSeen(end) ?? false;
    if (row.putAwayOn(machine) case final kept?) return seen?.putAwaySeen(kept) ?? false;
    return false;
  }

  /// The rows of one story that need a person, from its own board: the run's end, then each issue.
  static List<PlanningAttention> storyAttention(ProjectBoard board, BoardStory story) => [
    if (board.endedOf(story) case final ended?) PlanningAttention(board, story, ended: ended),
    for (final issue in attentionIssues(board, story))
      PlanningAttention(
        board,
        story,
        issue: issue,
        ended: issueEnd(board, story, issue.id),
        reason: board.workOf(story)?.issues.where((item) => item.issue == issue.id).firstOrNull?.reason ?? '',
      ),
  ];

  /// Every durable issue reason remains visible, including successful readers whose findings could not save.
  static List<BoardIssue> attentionIssues(ProjectBoard board, BoardStory story) {
    final work = board.workOf(story);
    final ids = <String>{
      for (final issue in story.issues)
        if (issue.readingStopped == true || issue.needsYou == true) issue.id,
      for (final issue in work?.issues ?? <RunIssue>[])
        if (planReasonNeedsAttention(issue.reason) || issue.needsYou == true || issue.readingStopped == true)
          issue.issue,
    };
    return [for (final id in ids) _attentionIssue(story, work, id)];
  }

  static BoardIssue _attentionIssue(BoardStory story, StoryRun? work, String id) {
    final issue = story.issues.where((issue) => issue.id == id).firstOrNull;
    final result = work?.issues.where((issue) => issue.issue == id).firstOrNull;
    return BoardIssue.from({
      'id': id,
      'repository': issue?.repository ?? '',
      'rounds': result?.rounds ?? issue?.rounds,
      'roundsMost': result?.roundsMost ?? issue?.roundsMost,
      'readingStopped': result?.readingStopped ?? issue?.readingStopped,
      'state': ?issue?.state,
      'attention': ?issue?.attention,
      'worker': ?issue?.worker?.wire,
    });
  }

  /// Pairs the issue with its latest raw task result, even when finished is true.
  static WorkEnded? issueEnd(ProjectBoard board, BoardStory story, String issue) => board
      .workOf(story)
      ?.tasks
      .reversed
      .where((task) => task.issues.contains(issue) && task.ended != null)
      .firstOrNull
      ?.ended;

  /// The machine identity owning this exact source.
  String machineOf(ProjectBoard board) =>
      _boards.entries.where((entry) => identical(entry.value, board)).firstOrNull?.key.$1 ?? board.tracker.label;

  /// Every source, including stale boards, for machine-scoped attention rows.
  List<ProjectBoard> get sources => List.unmodifiable(_boards.values);

  /// The project names with at least one provider that has not refused planning.
  List<String> get projects =>
      _boards.entries.where((entry) => !entry.value.unsupported).map((entry) => entry.key.$2).toSet().toList();

  /// The selected board, preferring the current machine whenever it offers planning.
  ProjectBoard? get selected {
    final available = projects;
    final name = available.contains(_selected)
        ? _selected
        : available.contains(client.chosenProject)
        ? client.chosenProject
        : available.firstOrNull;
    if (name == null) {
      return _boards.entries.where((entry) => entry.key.$1 == client.currentProvider).firstOrNull?.value ??
          _boards.values.firstOrNull;
    }
    return _provider(name);
  }

  ProjectBoard? _provider(String name) {
    // A provider chosen for the project stands until its stream fails; then another provider's board is followed.
    final pinned = _boards[(_selectedSource, name)];
    if (pinned != null && !pinned.watchFailed) return pinned;
    final candidates = _boards.values.where((board) => board.project == name && !board.unsupported).toList();
    final preferred = _boards[(client.currentProvider, name)];
    bool holdsPending(ProjectBoard board) => board.pending.isNotEmpty || board.saving;
    if (preferred != null && !preferred.unsupported && holdsPending(preferred)) return preferred;
    final pending = candidates.where(holdsPending).firstOrNull;
    if (pending != null) return pending;
    bool connected(ProjectBoard board) =>
        client.providers.any((provider) => provider.connected && provider.name == sourceOf(board));
    bool usable(ProjectBoard board) => connected(board) && !board.watchFailed;
    if (preferred != null && !preferred.unsupported && usable(preferred)) return preferred;
    final following = _following;
    // With every provider's stream failed, the board followed stays: going back to another failed one would open its
    // stream again and again.
    return candidates.where(usable).firstOrNull ??
        (following != null && candidates.contains(following) ? following : null) ??
        candidates.where(connected).firstOrNull ??
        (preferred != null && !preferred.unsupported ? preferred : candidates.firstOrNull);
  }

  /// The stable owner of a board, independent of the current machine selection.
  String? sourceOf(ProjectBoard board) =>
      _boards.entries.where((entry) => identical(entry.value, board)).firstOrNull?.key.$1;

  /// A detail destination stays on its original project and machine.
  ProjectBoard? at(String? source, String? project) => _boards[(source, project)];

  /// Errors from other providers of the selected project, retained even while a live provider supplies it.
  List<String> get providerProblems => problemsFor(selected);

  /// Errors from other providers of the board actually on screen, including a pinned destination.
  List<String> problemsFor(ProjectBoard? shown) => [
    for (final board in _boards.values)
      if (!identical(board, shown) && board.project == shown?.project && board.problem != null)
        '${board.tracker.label}: ${board.problem}',
  ];

  /// Selects a project without resetting its view choices, with [source] the provider whose board shows and follows it;
  /// without one, the current provider's board where its stream stands, else another provider's.
  void select(String name, {String? source, bool retry = false}) {
    _selected = name;
    _selectedSource = source;
    // A provider the person chose, with [retry], is tried again even where its stream failed before; a place that
    // only names it, as the board's breadcrumb does, leaves a failed one to the provider that took over.
    if (source != null && retry) _boards[(source, name)]?._watchFailed = false;
    _changed();
    // The board already followed opens no stream by being chosen again: one that failed or ended is opened anew.
    final chosen = source == null ? null : _boards[(source, name)];
    if (retry && chosen != null && identical(chosen, _following) && chosen._watching == null && !chosen.live) {
      unawaited(chosen.retry());
    }
  }

  /// The held saves whose state its boards read once they left the list, kept for every board these boards make, so a
  /// board made anew for a provider reached again shows no note twice.
  final Set<String> _notedSaves = {};

  /// The runs at work over every project, one planning provider each: the shown board's own count, and each other
  /// project's `atWork` from its planner's list; unknown while any of them is.
  int? get workingCount {
    var count = 0;
    if (_boards.isEmpty || projects.isEmpty) return null;
    for (final project in projects) {
      final board = _provider(project);
      final working = board == null
          ? null
          : identical(board, _following)
          ? board.workingCount
          : entryOf(board)?.atWork;
      if (working == null) return null;
      count += working;
    }
    return count;
  }

  @override
  void dispose() {
    _disposed = true;
    client.removeListener(_sync);
    seen?.removeListener(_changed);
    for (final work in _works.values) {
      work.dispose();
    }
    _works.clear();
    for (final board in _boards.values) {
      board.removeListener(_changed);
      board.dispose();
    }
    _boards.clear();
    _review.dispose();
    plans
      ..removeListener(_plansChanged)
      ..dispose();
    super.dispose();
  }
}

/// Preserves a daemon refusal in its own detail words, on one line and at most 4096 characters long.
String planningFailureWords(Object error) {
  final safe = planningShown(_failureWords(error), multiline: false);
  return safe.length > 4096 ? safe.substring(0, 4096) : safe;
}

/// The issues a partly written move moved, `id=state` comma-joined, as `id to state`; an id
/// without a state is shown alone.
String _planningMovedIssues(String issues) => issues
    .split(',')
    .map((pair) => pair.trim())
    .where((pair) => pair.isNotEmpty)
    .map((pair) {
      final at = pair.indexOf('=');
      return at < 0 ? pair : '${pair.substring(0, at)} to ${pair.substring(at + 1)}';
    })
    .join(', ');

/// The time, in the person's own zone, after which the planner sends itself a save the tracker limited, or null when
/// [error] is no such refusal.
String? planningSentLater(Object error) {
  if (error is! PlanningRefusal || error.name != 'Busy') return null;
  final until = error.parameters['until'];
  return until is String && DateTime.tryParse(until) != null ? planningLocalTime(until) : null;
}

String _failureWords(Object error) {
  if (error is PlanningRefusal) {
    if (planningSentLater(error) case final until?) {
      return 'The tracker limited the save; the planner sends it itself after $until. Do not send it again.';
    }
    if (error.name == 'NotYetBuilt') return 'The planner does not offer ${error.parameters['method']} yet.';
    // The labels' refusals name what they need in the screen's words, whatever words the planner sent.
    if (error.name == 'LabelNotAllowed') {
      final label = error.parameters['label'];
      return 'The planner sets only its topic and platform labels ${planningTopicLabels.join(', ')}'
          '${label is String && label.isNotEmpty ? '; $label is none of them' : ''}.';
    }
    if (error.name == 'LabelsNotKept') {
      final repository = error.parameters['repository'];
      final item = error.parameters['item'];
      return 'The tracker did not keep the labels of ${item is String && item.isNotEmpty ? item : 'the item'}'
          '${repository is String && repository.isNotEmpty ? ' in $repository' : ''}: the account may not set labels '
          'there.';
    }
    // The planning header names the directory and the planner's words; the board says only what it means for it.
    if (error.name == 'ItemsDirectoryRefused') return 'The board is not read while its planning directory is refused.';
    final words = [
      for (final key in ['detail', 'message', 'reason'])
        if (error.parameters[key] is String && (error.parameters[key] as String).trim().isNotEmpty)
          error.parameters[key] as String,
    ].firstOrNull;
    final retry = error.parameters['retryAfter'];
    if (words != null) return '$words${retry is int && retry > 0 ? ' — try again in $retry s' : ''}';
    if (error.name == 'PlanningAdapterError') {
      return '${error.parameters['error']}: ${error.parameters['parameters']}';
    }
    if (error.name == 'EnteredOnlyByWork') {
      return '${error.parameters['to']} is entered by hand only by an issue no run of this planner works.';
    }
    if (error.name == 'ItemChanged') {
      final changed = planningChangedItems(error);
      return 'Changed meanwhile: ${changed.isEmpty ? 'an item this needs' : changed.join(', ')}. '
          'Look at the board again and choose again.';
    }
    if (error.name == 'BasisIncomplete') {
      final missing = error.parameters['missing'];
      final ids = missing is List ? missing.whereType<String>().toList() : const <String>[];
      return 'The board shown does not hold ${ids.isEmpty ? 'an item this needs' : ids.join(', ')}. '
          'Look at the board again and choose again.';
    }
    // A held save's refusals name what the person can do now, whatever words the planner sent.
    if (error.name == 'NoSuchSave') return 'The save is no longer held. Look at the board again.';
    if (error.name == 'SaveNotHeld') return 'The save is not held: it runs, or was sent again.';
    if (error.name == 'SaveOfRun') return 'The save is a halted run\'s: its run\'s Stop or Start decides it.';
    if (error.name == 'SaveFromElsewhere') {
      final repository = error.parameters['repository'];
      final branch = error.parameters['branch'];
      return 'The save was kept from '
          '${repository is String && repository.isNotEmpty ? repository : 'another repository'}'
          '${branch is String && branch.isNotEmpty ? ' on $branch' : ''}, so it is never written here.';
    }
    if (error.name == 'PartlySaved') {
      final pushed = error.parameters['pushed'];
      final failed = error.parameters['failed'];
      final issues = error.parameters['issues'];
      return '${error.description.trim()}${pushed is String ? ' Pushed: $pushed.' : ''}'
          '${failed is String ? ' Not pushed: $failed.' : ''}'
          '${issues is String && issues.trim().isNotEmpty ? ' Moved: ${_planningMovedIssues(issues)}.' : ''}';
    }
    // The planner's refusals carry their sentence here alone.
    if (error.description.trim().isNotEmpty) return error.description;
    return '${error.name}: ${error.parameters}';
  }
  if (error is StateError) return error.message.toString();
  if (error is FormatException) return error.message;
  return '$error';
}

/// A priority chosen for a story, the revision it was chosen against, and whether the planner answered it.
class _PendingPriority {
  _PendingPriority(this.priority, this.revision);

  final String priority;

  String revision;

  bool answered = false;
}

/// The ids an `ItemChanged` refusal names, each once in its order, with ` (gone)` after one the planner no longer
/// holds; empty for any other error.
List<String> planningChangedItems(Object error) {
  if (error is! PlanningRefusal || error.name != 'ItemChanged') return const [];
  final gone = <String>{
    if (error.parameters['items'] case final List<dynamic> items)
      for (final item in items.whereType<Map<String, dynamic>>())
        if (item['gone'] == true && item['id'] is String) item['id'] as String,
  };
  final changed = error.parameters['changed'];
  return [
    if (changed is List)
      for (final id in changed.whereType<String>().toSet()) gone.contains(id) ? '$id (gone)' : id,
  ];
}

/// The read a refusal was kept beside, so progress told afterwards can be judged a new read or the refused one's.
///
/// The planner's progress names a read only by its start, so a read is new where it began after the refused read, or
/// no earlier than the moment the refusal was kept: the planner runs on this computer and shares its clock.
class _RefusedRead {
  /// Kept now beside the read that began at [since], or beside none where it is null.
  _RefusedRead(this.since) : at = DateTime.now();

  /// The refused read's start, or null where no read was told before the refusal.
  final DateTime? since;

  /// When the refusal was kept.
  final DateTime at;

  /// Whether [load] is a read other than the refused one.
  bool replacedBy(PlanningLoad load) {
    final refused = since;
    return refused == null || load.since.isAfter(refused) || !load.since.isBefore(at);
  }
}

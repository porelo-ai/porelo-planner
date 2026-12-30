import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        PlanHeldReason,
        PlanOverBound,
        PlanStock,
        ProjectWorkReply,
        ProjectWorkRun,
        ProjectWorkTask,
        StartsHold,
        WorkRule,
        WorkRules;

import '../board/planning_board.dart';
import 'work_rule.dart';
import '../shared/client.dart';
import '../shared/planning_limits.dart';
import '../board/board_models.dart';
import 'plan_keys.dart';
import 'planner_source.dart';
import 'board_runs.dart';
import 'work_models.dart';
import 'run_models.dart';

/// What the screen asks of a project's running work, as one read of the planner answered it (`getProjectWork`).
extension ProjectWorkReplyView on ProjectWorkReply {
  /// Each reason why the project's plan starts nothing now; empty where none stands.
  List<PlanHeldReason> get heldReasons => planHeld ?? const [];

  /// When the plan's placements were read; with VAULT_LOCKED they rest on this earlier read.
  DateTime? get placedTime => DateTime.tryParse(placedAt ?? '');

  /// Each running plan that starts nothing more as a usage bound of its own is reached.
  List<PlanOverBound> get overBound => plansOverBound ?? const [];

  /// The keys each run wants and has left.
  List<PlanRunKeys> get keys => [for (final run in runs) PlanRunKeys.ofRun(run)];

  /// The keys the one stock of each running plan wants and has left, each named by its plan's id.
  List<PlanRunKeys> get stocks => [for (final stock in planStocks ?? const <PlanStock>[]) PlanRunKeys.ofStock(stock)];

  /// The task started by [callerKey] and the run that started it; null for an empty key or one no task of this read
  /// carries, so a task of the same name on another machine is never taken for it.
  ({ProjectWorkRun run, ProjectWorkTask task})? taskOf(String callerKey) {
    if (callerKey.isEmpty) return null;
    for (final run in runs) {
      for (final task in run.tasks) {
        if (task.key == callerKey) return (run: run, task: task);
      }
    }
    return null;
  }
}

/// What the screen asks of one hold of the account's unattended starts.
extension StartsHoldView on StartsHold {
  /// When it began; null where Porelo gave no readable time.
  DateTime? get sinceTime => DateTime.tryParse(since ?? '');
}

/// What a project's running work is known to be.
sealed class ProjectWorkState {
  const ProjectWorkState();
}

/// The work is not known: the planner did not answer, or its stream of changes was lost. Never no work.
final class ProjectWorkUnknown extends ProjectWorkState {
  /// Takes why it is not known.
  const ProjectWorkUnknown(this.why);

  /// Why it is not known, in words.
  final String why;
}

/// The work as the planner's last read answered it.
final class ProjectWorkKnown extends ProjectWorkState {
  /// Takes the read.
  const ProjectWorkKnown(this.read, {this.begun = 0});

  /// The last read.
  final ProjectWorkReply read;

  /// The turn the read began at, as [nextWorkTurn] counts them.
  final int begun;
}

/// The work part of [board] in one text: its work rules and each story's run, by the story's id in id order, so a
/// change of anything else, or of the stories' order, leaves it equal; null while the planner told no runs yet.
String? workBasisOf(ProjectBoard board) {
  final (snapshot, read) = (board.snapshot, board.runs.read);
  if (snapshot == null || read == null) return null;
  final stories = [for (final MapEntry(:key, :value) in read.stories.entries) '$key\u0000${value.basis}']..sort();
  return [
    for (final rule in board.runs.rules?.rules ?? const <WorkRule>[]) rule.basis,
    '',
    ?read.unavailable,
    ...stories,
  ].join('\n');
}

/// A project's running work: read once the board it follows, the shown project's, is live and again only when that
/// board's own work changed, or once when [renew] is called for a project not shown. While a plan runs there it is read
/// again after a while too, since no change of a story tells that the plan's starts wait for the person or go on. It
/// says when it is not known, and keeps nothing beyond its own life.
class ProjectWork extends ChangeNotifier implements ValueListenable<ProjectWorkState> {
  /// The running work of [project] of [source], read once [followBoard] or [renew] asks for it.
  ProjectWork(this._source, this.project)
    : _value = _source is! NoPlanner
          ? const ProjectWorkUnknown('The running work was not read yet.')
          : const ProjectWorkUnknown('This planner reads no running work.');

  /// How long until the work is read again while a plan runs.
  static const _planPeriod = Duration(seconds: 20);

  Timer? _again;

  /// Whether a plan ran or was held at the last read that answered; a read that failed since says nothing of it.
  bool _planned = false;

  final PlannerSource _source;

  /// The source whose project is followed.
  PlannerSource get source => _source;

  /// The project followed.
  final String project;

  ProjectWorkState _value;

  bool _disposed = false;
  ProjectBoard? _board;
  BoardSnapshot? _snapshot;
  WorkRead? _readSeen;
  WorkRules? _rulesSeen;

  /// The work part of the followed board the last read was made for; null before one.
  String? _basis;

  /// The work the last read for [_basis] answered; null while that read is under way or was refused. A board that
  /// comes back live with the same work part shows it again without a read.
  ProjectWorkKnown? _known;

  /// Counts the reads begun, so an answer older than the newest read is dropped.
  int _reads = 0;

  /// The read under way, 0 for none.
  int _underWay = 0;

  /// Whether a read is under way whose answer is still to come.
  bool get reading => _underWay != 0 && _underWay == _reads;

  @override
  ProjectWorkState get value => _value;

  /// Reads once [board] is live, and again on a board whose work part changed: its work rules or its stories' work, so
  /// the shown project needs no stream beside its board's, and a change of issues, of a story's other fields, of the
  /// board's freshness or of its held saves reads nothing; null lets go of the board and keeps the last read. A board
  /// that is not live for a while is not known meanwhile, and reads again on its return only if its work part changed
  /// or no read answered before.
  void followBoard(ProjectBoard? board) {
    if (identical(_board, board)) return;
    _board?.removeListener(_boardChanged);
    _board = board;
    _snapshot = null;
    _basis = null;
    _known = null;
    board?.addListener(_boardChanged);
    if (board != null) _boardChanged();
  }

  void _boardChanged() {
    final board = _board;
    if (board == null) return;
    if (!board.live) {
      if (_snapshot == null) return;
      _snapshot = null;
      // A read under way or refused leaves nothing to show on return: the board's return reads again.
      if (_known == null) _basis = null;
      _reads++;
      _set(const ProjectWorkUnknown('The planning board is not live.'));
      return;
    }
    final (snapshot, read, rules) = (board.snapshot, board.runs.read, board.runs.rules);
    if (identical(_snapshot, snapshot) && identical(_readSeen, read) && identical(_rulesSeen, rules)) return;
    _snapshot = snapshot;
    _readSeen = read;
    _rulesSeen = rules;
    final basis = workBasisOf(board);
    if (basis == null) return;
    if (basis == _basis) {
      if (_known case final known? when !identical(_value, known)) _set(known);
      return;
    }
    _basis = basis;
    _known = null;
    renew();
  }

  /// Reads once: for a project not shown, when its listed count changed, and for the shown one, when its work changed.
  void renew() {
    if (!_disposed && _source is! NoPlanner) unawaited(_read(_source));
  }

  Future<void> _read(PlannerSource reader) async {
    final read = _underWay = ++_reads;
    final begun = nextWorkTurn();
    ProjectWorkState now;
    try {
      now = ProjectWorkKnown(await reader.readProjectWork(project), begun: begun);
    } on PlanningRefusal catch (refusal) {
      now = ProjectWorkUnknown(refusal.description.isEmpty ? refusal.name : refusal.description);
    } on Object catch (error) {
      // Whatever else went wrong, the work is not what an earlier read said.
      now = ProjectWorkUnknown('The running work could not be read: $error');
    }
    if (_disposed || read != _reads) return;
    _underWay = 0;
    _known = now is ProjectWorkKnown ? now : null;
    _set(now);
    if (now case ProjectWorkKnown(:final read)) _planned = read.plan != null || read.heldReasons.isNotEmpty;
    _readAgainWhilePlanned();
  }

  void _readAgainWhilePlanned() {
    _again?.cancel();
    _again = null;
    if (_disposed || _board == null || !_planned) return;
    final limits = switch (_source) {
      PlanningLimited(:final limits) => limits,
      _ => PlanningLimits.ones,
    };
    _again = Timer(limits.pollingOf(_planPeriod), () {
      // A board that is not live now may be again by the next time.
      _board?.live ?? false ? renew() : _readAgainWhilePlanned();
    });
  }

  void _set(ProjectWorkState now) {
    _value = now;
    notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _again?.cancel();
    _board?.removeListener(_boardChanged);
    super.dispose();
  }
}

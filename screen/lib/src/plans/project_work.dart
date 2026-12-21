import 'dart:async';

import 'package:flutter/foundation.dart';

import '../board/planning_board.dart';
import 'work_rule.dart';
import '../shared/client.dart';
import '../board/board_models.dart';
import 'plan_keys.dart';
import 'planner_source.dart';
import 'board_runs.dart';
import 'work_models.dart';

/// One task a project's running work names: started by a run of the planner, found by the key its offer was started
/// by.
@immutable
class ProjectWorkTask {
  /// Takes the task as the read names it.
  const ProjectWorkTask({
    required this.key,
    required this.task,
    required this.story,
    required this.run,
    required this.issues,
    required this.role,
    required this.state,
    required this.atWork,
  });

  /// The key its offer was started by, which Porelo records as the caller's key.
  final String key;

  /// Its name within the project.
  final String task;

  /// The story of the run that started it.
  final String story;

  /// The planner's id of the run that started it: the plan it works for.
  final String run;

  /// The issues it works.
  final List<String> issues;

  /// The role it was started with.
  final String role;

  /// The working state it works its issues in.
  final String state;

  /// False for a task that ended and is named because an item asking the person names one of its issues.
  final bool atWork;
}

/// One open item of a project that asks the person.
@immutable
class ProjectWorkNeed {
  /// Takes the item as the read names it.
  const ProjectWorkNeed({required this.issue, required this.story, required this.reason});

  /// The issue that asks.
  final String issue;

  /// Its story.
  final String story;

  /// The reason the board gives the issue.
  final String reason;
}

/// One hold of the account's unattended starts, as the plan shows it.
@immutable
class PlanStartsHold {
  /// Takes the hold as the read names it.
  const PlanStartsHold({
    required this.kind,
    required this.id,
    required this.liftable,
    this.since,
    this.by,
    this.reasons = const [],
  });

  /// Its kind by Porelo's word: emergency, host, or one not known, shown as it is.
  final String kind;

  /// Names the hold, which its lift names.
  final String id;

  /// Whether the person lifts it on the machine's page; a host's hold only the host lifts.
  final bool liftable;

  /// When it began; null where Porelo gave no readable time.
  final DateTime? since;

  /// Who set it, as `<kind>:<id>`; null where Porelo names nobody.
  final String? by;

  /// Why the host holds, lock and down, for kind host.
  final List<String> reasons;
}

/// One reason why a project's plan starts nothing now.
@immutable
class PlanHeldReason {
  /// Takes the reason as the read names it.
  const PlanHeldReason({required this.code, required this.text, this.holds = const []});

  /// Its code: STARTS_HELD, VAULT_LOCKED, USAGE_REACHED, NO_DEPUTY, RECORDS_UNREAD, or one not known.
  final String code;

  /// The reason in words.
  final String text;

  /// For STARTS_HELD, each hold of the account's starts.
  final List<PlanStartsHold> holds;
}

/// A project's running work as one read of the planner answered it (`getProjectWork`).
@immutable
/// One usage bound of a plan that is reached: the plan's total, or a model's.
class PlanBoundReachedRead {
  const PlanBoundReachedRead({this.model, required this.bound, this.used});

  /// The model the bound is for; null for the plan's total.
  final String? model;

  /// The bound in tokens.
  final int bound;

  /// The tokens used against it, or null where not known whole.
  final int? used;
}

/// A running plan that reached a usage bound of its own: one item that asks the person.
class PlanOverBoundRead {
  const PlanOverBoundRead({required this.plan, required this.reached});

  /// The plan's id.
  final String plan;

  /// The bounds it reached.
  final List<PlanBoundReachedRead> reached;
}

class ProjectWorkRead {
  const ProjectWorkRead._(
    this.tasks,
    this.needsYou,
    this.keys,
    this.planStocks, [
    this.planHeld = const [],
    this.placedAt,
    this.plansOverBound = const [],
  ]);

  /// Reads [answer]; an answer without its lists, or a task or item missing a field it must have, is no answer.
  factory ProjectWorkRead.from(Map<String, dynamic> answer) {
    final runs = answer['runs'];
    final needs = answer['needsYou'];
    if (runs is! List || needs is! List) {
      throw const FormatException('the running work names no runs or no items that ask the person');
    }
    String text(Map<dynamic, dynamic> record, String field) => switch (record[field]) {
      final String value when value.isNotEmpty => value,
      _ => throw FormatException('a part of the running work names no $field'),
    };
    final tasks = <ProjectWorkTask>[];
    for (final run in runs) {
      if (run is! Map) throw const FormatException('a run of the running work is no record');
      final story = text(run, 'story');
      final id = text(run, 'run');
      final listed = run['tasks'];
      if (listed is! List) throw const FormatException('a run of the running work names no tasks');
      for (final task in listed) {
        if (task is! Map) throw const FormatException('a task of the running work is no record');
        final issues = task['issues'];
        if (issues is! List || issues.any((issue) => issue is! String)) {
          throw const FormatException('a task of the running work names no issues');
        }
        tasks.add(
          ProjectWorkTask(
            key: text(task, 'key'),
            task: text(task, 'task'),
            story: story,
            run: id,
            issues: List.unmodifiable(issues.cast<String>()),
            role: text(task, 'role'),
            state: text(task, 'state'),
            atWork: task['atWork'] == true,
          ),
        );
      }
    }
    final needsYou = [
      for (final need in needs)
        if (need is Map)
          ProjectWorkNeed(issue: text(need, 'issue'), story: text(need, 'story'), reason: text(need, 'reason'))
        else
          throw const FormatException('an item of the running work is no record'),
    ];
    return ProjectWorkRead._(
      List.unmodifiable(tasks),
      List.unmodifiable(needsYou),
      planRunKeysOf(answer),
      planStocksOf(answer),
      List.unmodifiable(_planHeld(answer['planHeld'])),
      switch (answer['placedAt']) {
        null => null,
        final String at when DateTime.tryParse(at) != null => DateTime.parse(at),
        _ => throw const FormatException('the running work names its placements\' time in another form'),
      },
      List.unmodifiable(_overBound(answer['plansOverBound'])),
    );
  }

  /// The running plans that reached a usage bound of their own; none where the answer names none.
  static List<PlanOverBoundRead> _overBound(Object? listed) {
    if (listed == null) return const [];
    if (listed is! List) throw const FormatException('the running work names its plans over a bound in another form');
    return [
      for (final each in listed)
        if (each case {'plan': final String plan, 'reached': final List<dynamic> reached} when plan.isNotEmpty)
          PlanOverBoundRead(
            plan: plan,
            reached: List.unmodifiable([
              for (final bound in reached)
                if (bound case {'bound': final int most})
                  PlanBoundReachedRead(
                    model: bound['model'] is String ? bound['model'] as String : null,
                    bound: most,
                    used: bound['used'] is int ? bound['used'] as int : null,
                  )
                else
                  throw const FormatException('a bound of a plan over its bound names no bound'),
            ]),
          )
        else
          throw const FormatException('a plan over its bound names no plan'),
    ];
  }

  /// Each running plan that starts nothing more as a usage bound of its own is reached, by the plan's id.
  final List<PlanOverBoundRead> plansOverBound;

  /// The reasons why the plan starts nothing; none where the answer names none.
  static List<PlanHeldReason> _planHeld(Object? listed) {
    if (listed == null) return const [];
    if (listed is! List) throw const FormatException('the running work names its held plan in another form');
    String text(Object? value, String what) => switch (value) {
      final String word when word.trim().isNotEmpty => word,
      _ => throw FormatException('a reason of the held plan names no $what'),
    };
    return [
      for (final reason in listed)
        if (reason is Map)
          PlanHeldReason(
            code: text(reason['code'], 'code'),
            text: text(reason['text'], 'text'),
            holds: List.unmodifiable([
              for (final hold in (reason['holds'] as List?) ?? const [])
                if (hold is Map && hold['liftable'] is bool)
                  PlanStartsHold(
                    kind: text(hold['kind'], 'kind'),
                    id: text(hold['id'], 'id'),
                    liftable: hold['liftable'] as bool,
                    since: hold['since'] is String ? DateTime.tryParse(hold['since'] as String) : null,
                    by: hold['by'] is String ? hold['by'] as String : null,
                    reasons: List.unmodifiable([
                      for (final word in (hold['reasons'] as List?) ?? const []) text(word, 'reason'),
                    ]),
                  )
                else
                  throw const FormatException('a hold of the held plan is no hold'),
            ]),
          )
        else
          throw const FormatException('a reason of the held plan is no record'),
    ];
  }

  /// Each reason why the project's plan starts nothing now; empty where none stands.
  final List<PlanHeldReason> planHeld;

  /// When the plan's placements were read; with VAULT_LOCKED they rest on this earlier read.
  final DateTime? placedAt;

  /// Every task the read names, of every run.
  final List<ProjectWorkTask> tasks;

  /// Every open item that asks the person.
  final List<ProjectWorkNeed> needsYou;

  /// The keys each run wants and has left.
  final List<PlanRunKeys> keys;

  /// The keys the one stock of each running plan wants and has left, each named by its plan's id.
  final List<PlanRunKeys> planStocks;

  /// The task started by [callerKey]; null for an empty key or one no task of this read carries, so a task of the
  /// same name on another machine is never taken for it.
  ProjectWorkTask? taskOf(String callerKey) =>
      callerKey.isEmpty ? null : tasks.where((task) => task.key == callerKey).firstOrNull;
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
  final ProjectWorkRead read;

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

/// A project's running work, never polled: read once the board it follows, the shown project's, is live and again
/// only when that board's own work changed, or once when [renew] is called for a project not shown. It says when it
/// is not known, and keeps nothing beyond its own life.
class ProjectWork extends ChangeNotifier implements ValueListenable<ProjectWorkState> {
  /// The running work of [project] of [source], read once [followBoard] or [renew] asks for it.
  ProjectWork(this._source, this.project)
    : _value = _source is! NoPlanner
          ? const ProjectWorkUnknown('The running work was not read yet.')
          : const ProjectWorkUnknown('This planner reads no running work.');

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
    final read = ++_reads;
    final begun = nextWorkTurn();
    ProjectWorkState now;
    try {
      now = ProjectWorkKnown(await reader.readProjectWork(project), begun: begun);
    } on PlanningRefusal catch (refusal) {
      now = ProjectWorkUnknown(refusal.description.isEmpty ? refusal.name : refusal.description);
    } on FormatException catch (error) {
      now = ProjectWorkUnknown('The planner answered running work that cannot be read: ${error.message}');
    } on Object catch (error) {
      // Whatever else went wrong, the work is not what an earlier read said.
      now = ProjectWorkUnknown('The running work could not be read: $error');
    }
    if (_disposed || read != _reads) return;
    _known = now is ProjectWorkKnown ? now : null;
    _set(now);
  }

  void _set(ProjectWorkState now) {
    _value = now;
    notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _board?.removeListener(_boardChanged);
    super.dispose();
  }
}

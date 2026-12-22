import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart' show ProjectRow, ProjectRowState;

import '../shared/client.dart';
import '../shared/planning_machines.dart';

/// Reads the projects a planner lists.
typedef ReadProjects = Future<List<ProjectRow>> Function();

/// The projects one planner lists, kept for the header: null while the planner has not answered, never an empty list
/// for a planner not reached. A later read that fails leaves the last list as it was.
///
/// It is read at each new planner and renewed when asked to, but never twice within one [period], however often it
/// is asked: a read asked for earlier waits for the period's end and answers for every ask made until then.
class PlannerProjectList extends ChangeNotifier implements ValueListenable<List<ProjectRow>?> {
  /// Takes the shortest time between two reads; [polls] reads again after each period, as for a planner that tells no
  /// changes, where otherwise only a project still opening is read again after one. A planner that answers that Porelo
  /// has not listed the projects yet is asked again after [unlisted], the period where none is given.
  PlannerProjectList({required this.period, this.polls = false, Duration Function()? unlisted})
    : unlisted = unlisted ?? period;

  /// The shortest time between the start of one read and the start of the next, as the limits' polling gives it now.
  final Duration Function() period;

  /// The wait before the list is asked again of a planner that Porelo has not listed the projects to yet.
  final Duration Function() unlisted;

  /// Whether the list is read again after each period of itself.
  final bool polls;

  @override
  List<ProjectRow>? get value => _value;
  List<ProjectRow>? _value;

  /// Why [value] is null: being read, unreadable, or no answer.
  PlanningProjectsGap get gap => _gap;
  PlanningProjectsGap _gap = PlanningProjectsGap.noAnswer;

  ReadProjects? _read;

  /// Counts the planners used, so the answer of one let go is dropped.
  int _generation = 0;
  bool _reading = false;
  bool _again = false;
  bool _disposed = false;
  DateTime? _began;
  Timer? _timer;

  /// Reads from [read] from now on, at once; null where no planner is reached, which makes the list null.
  void use(ReadProjects? read) {
    if (_disposed) return;
    _read = read;
    _generation++;
    _reading = false;
    _again = false;
    _timer?.cancel();
    _timer = null;
    _began = null;
    _set(null, read == null ? PlanningProjectsGap.noAnswer : PlanningProjectsGap.notRead);
    if (read != null) _begin();
  }

  /// Asks for a new read, made at once unless one began within [period], else when that period ends.
  void renew() {
    if (_disposed || _read == null || _timer != null) return;
    if (_reading) {
      _again = true;
      return;
    }
    _beginWithin(period());
  }

  /// Begins a read once [wait] has passed since the last one began.
  void _beginWithin(Duration wait) {
    final began = _began;
    final left = began == null ? Duration.zero : wait - DateTime.now().difference(began);
    if (left <= Duration.zero) return _begin();
    _timer = Timer(left, () {
      _timer = null;
      if (_reading) {
        _again = true;
      } else {
        _begin();
      }
    });
  }

  void _begin() {
    final read = _read;
    if (read == null) return;
    final generation = _generation;
    _reading = true;
    _began = DateTime.now();
    var gap = PlanningProjectsGap.noAnswer;
    read()
        .then<List<ProjectRow>?>(
          (rows) => rows,
          onError: (Object error) {
            // An answer the screen cannot read is told apart from silence.
            if (error is PlanningRefusal && error.name == 'BadAnswer') gap = PlanningProjectsGap.unreadable;
            // Porelo has not listed yet: the planner is being asked again, and no person is without a project.
            if (error is PlanningRefusal && error.name == 'ProjectsNotAnswered') gap = PlanningProjectsGap.notRead;
            return null;
          },
        )
        .then((rows) {
          if (_disposed || generation != _generation) return;
          _reading = false;
          // A failed read of the same planner keeps what an earlier one gave, so its boards and their queued moves
          // stay; only a planner not read yet has no projects.
          if (rows != null || _value == null) _set(rows, gap);
          final opening = _value?.any((row) => row.state == ProjectRowState.opening) ?? false;
          if (_value == null && gap == PlanningProjectsGap.notRead) {
            // Porelo lists soon after the planner starts, which then reads each board: a whole period hides that read.
            _again = false;
            _beginWithin(unlisted());
          } else if (_again || polls || opening) {
            _again = false;
            renew();
          }
        });
  }

  void _set(List<ProjectRow>? rows, PlanningProjectsGap gap) {
    if (_same(_value, rows) && (rows != null || _gap == gap)) return;
    _value = rows == null ? null : List.unmodifiable(rows);
    _gap = gap;
    notifyListeners();
  }

  /// Whether two reads listed the same rows in the same order.
  static bool _same(List<ProjectRow>? before, List<ProjectRow>? now) {
    if (before == null || now == null) return before == now;
    return before.length == now.length && before.indexed.every((row) => row.$2.same(now[row.$1]));
  }

  @override
  void dispose() {
    _disposed = true;
    _timer?.cancel();
    super.dispose();
  }
}

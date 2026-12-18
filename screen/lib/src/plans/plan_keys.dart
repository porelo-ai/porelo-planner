import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart' show BlockRefusal, BlockUnanswered;

import '../shared/client.dart';
import '../shared/hooks.dart';
import '../board/planning_board.dart';
import 'story_work_order.dart';
import 'planner_source.dart';

/// What the window made when it certified keys: how many it made, the count asked for and until when they hold.
@immutable
class KeysCertified {
  const KeysCertified({required this.made, required this.count, required this.validBefore});

  /// The keys made by this call.
  final int made;

  /// The target of unused keys the call asked for.
  final int count;

  /// The instant the keys stop being valid.
  final DateTime validBefore;
}

/// The window's certify, as the screen asks it; the window's own type stands behind it once its package carries one.
///
/// A refusal reaches the caller as an exception whose words are the window's.
abstract interface class KeyCertifier {
  /// Makes keys on [machine] for [project] so that [count] unused ones stand in the stock [purpose], valid until
  /// [until]; the same [count] again makes nothing. [progress] is told each step the window says: the keys made so
  /// far and the keys it makes.
  Future<KeysCertified> certify({
    required String machine,
    required String project,
    required String purpose,
    required int count,
    required DateTime until,
    void Function(int done, int count)? progress,
  });
}

/// A plan's keys as the planner reads them for one run of a project's work: how many its offers want and how many are
/// left in its stock. A number the planner could not read is null, never none.
@immutable
class PlanRunKeys {
  const PlanRunKeys({required this.run, this.keysWanted, this.keysLeft});

  /// The planner's id of the run.
  final String run;

  /// The unused keys the plan's unattended offers want, or null where unreadable.
  final int? keysWanted;

  /// The unused keys left in the plan's stock, or null where unreadable.
  final int? keysLeft;

  /// Whether the plan waits for keys: both numbers are read and fewer are left than wanted.
  bool get waiting => keysWanted != null && keysLeft != null && keysLeft! < keysWanted!;
}

/// Reads the keys of the runs of a `getProjectWork` answer. A number that is absent, not a whole number or below
/// zero is unreadable (null), never none; a run without an id is left out.
List<PlanRunKeys> planRunKeysOf(Map<String, dynamic> answer) {
  int? count(Object? value) => value is int && value >= 0 ? value : null;
  return [
    if (answer['runs'] case final List<dynamic> runs)
      for (final run in runs.whereType<Map<String, dynamic>>())
        if (run['run'] case final String id when id.isNotEmpty)
          PlanRunKeys(run: id, keysWanted: count(run['keysWanted']), keysLeft: count(run['keysLeft'])),
  ];
}

/// What the screen keeps of one plan's keys while the window lives.
class PlanKeysState {
  PlanKeysState._(this.until, this.reserve);

  /// The latest end the keys are valid until.
  DateTime until;

  /// The unused keys the person asked for beyond the offers.
  int reserve;

  /// The window's words for its last refusal, or null while it did not refuse.
  String? refusal;

  /// Whether a certify of the plan is out.
  bool certifying = false;

  /// How far the window's certify that is out got: the keys made and the keys it makes, or null before its first step.
  (int, int)? progress;

  /// What the window's last certify of the plan made, or null while none ended.
  KeysCertified? certified;
}

/// How long the key of a start the person pressed holds: the screen knows no run length of the planner's work rules,
/// so a press is certified for a working day.
const pressRunLength = Duration(hours: 8);

/// An order the planner took, whose plan is not known yet.
class _Release {
  _Release(this.until, this.reserve, this.replaces);

  final DateTime until;
  final int reserve;
  final String? replaces;
}

/// Certifies the keys of the plans the planner took and of the starts a person presses, and says which plans wait.
///
/// Everything it keeps is kept for one source and project, since the same project may be planned on several machines;
/// the machine each certify goes to is the one that carries the project, asked of [machineOf] when it is made.
///
/// It calls the window's certify once for a plan after its release or Start work was taken, once for each press and
/// once for each Certify more, and for nothing else; a read, a reconnect or a raised number alone calls nothing.
class PlanKeys extends ChangeNotifier {
  /// Certifies through [certifier], on the machine [machineOf] names for a source and project; [now] tells the time.
  PlanKeys(this.certifier, {required this.machineOf, DateTime Function()? now}) : _now = now ?? DateTime.now;

  /// The window's certify.
  final KeyCertifier certifier;

  /// The machine that carries [project] as planned by a source, as the certifier names it, or null where none does.
  final String? Function(PlannerSource source, String project) machineOf;
  final DateTime Function() _now;

  final _pending = <(PlannerSource, String, String), _Release>{};
  final _runOf = <(PlannerSource, String, String), String?>{};
  final _read = <(PlannerSource, String, String), PlanRunKeys>{};
  final _plans = <(PlannerSource, String, String), PlanKeysState>{};
  bool _disposed = false;

  /// The stock of a plan's keys.
  static String planPurpose(String run) => 'planner/$run';

  /// The stock of a start a person pressed for one offer.
  static String pressPurpose(String offer) => 'planner/press/$offer';

  /// [minutes] from now, rounded up to the next quarter hour; null where the minutes are not known, so the person sets
  /// the end.
  DateTime? proposedEnd(double? minutes) {
    if (minutes == null) return null;
    final end = _now().add(Duration(milliseconds: (minutes * Duration.millisecondsPerMinute).ceil()));
    final quarter = const Duration(minutes: 15).inMicroseconds;
    final past = end.microsecondsSinceEpoch % quarter;
    final floored = DateTime.fromMicrosecondsSinceEpoch(end.microsecondsSinceEpoch - past);
    return past == 0 ? end : floored.add(const Duration(minutes: 15));
  }

  /// Why [end] cannot be a latest end, or null when it can.
  String? endProblem(DateTime? end) {
    if (end == null) return 'Set the latest end of the work.';
    return end.isAfter(_now()) ? null : 'The latest end must be later than now.';
  }

  /// Notes that the planner took the order of [story] in [project] of [source], which asked for keys valid until
  /// [until] and for [reserve] beyond the offers, and which replaced the run [replaces] the request named; the plan is
  /// certified once the planner's reads name its run and its keys wanted.
  void released({
    required PlannerSource source,
    required String project,
    required String story,
    required DateTime until,
    required int reserve,
    required String? replaces,
  }) {
    _pending[(source, project, story)] = _Release(until, reserve, replaces);
    _settle(source, project, story);
  }

  /// Notes that a read of [story]'s work names [run], or none.
  void workSeen(PlannerSource source, String project, String story, String? run) {
    _runOf[(source, project, story)] = run;
    _settle(source, project, story);
  }

  /// Notes the keys a read of the project's work gave one run.
  void keysRead(PlannerSource source, String project, PlanRunKeys keys) {
    _read[(source, project, keys.run)] = keys;
    for (final entry
        in _runOf.entries
            .where((each) => each.key.$1 == source && each.key.$2 == project && each.value == keys.run)
            .toList()) {
      _settle(source, project, entry.key.$3);
    }
    _changed();
  }

  /// What the planner last said of [run]'s keys, or null before any read.
  PlanRunKeys? keysOf(PlannerSource source, String project, String run) => _read[(source, project, run)];

  /// What the screen keeps of [run]'s plan, or null where it knows none: after a restart of the window, or for a run
  /// the planner took in an earlier life of it.
  PlanKeysState? planOf(PlannerSource source, String project, String run) => _plans[(source, project, run)];

  /// Whether [run] waits until the person presses Certify more.
  bool waiting(PlannerSource source, String project, String run) => keysOf(source, project, run)?.waiting ?? false;

  /// The latest end kept for [run], or null where none is kept or it has passed, so the end is asked anew.
  DateTime? endOf(PlannerSource source, String project, String run) {
    final end = planOf(source, project, run)?.until;
    return end != null && end.isAfter(_now()) ? end : null;
  }

  /// Certifies [run] up to the keys it wants plus its reserve, valid until [until], for the press of Certify more.
  Future<void> certifyMore({
    required PlannerSource source,
    required String project,
    required String run,
    required DateTime until,
  }) async {
    final wanted = keysOf(source, project, run)?.keysWanted;
    if (wanted == null) return;
    final plan = _plans[(source, project, run)] ??= PlanKeysState._(until, 0);
    // One certify of a plan at a time: a second press while one is out asks the person twice for one stock.
    if (plan.certifying) return;
    plan.until = until;
    await _certify(source, project, run, plan, wanted + plan.reserve);
  }

  void _settle(PlannerSource source, String project, String story) {
    final release = _pending[(source, project, story)];
    final run = _runOf[(source, project, story)];
    if (release == null || run == null || run == release.replaces) return;
    final wanted = _read[(source, project, run)]?.keysWanted;
    // A number the planner could not read is no number of none: the release waits for one.
    if (wanted == null) return;
    _pending.remove((source, project, story));
    final plan = _plans[(source, project, run)] = PlanKeysState._(release.until, release.reserve);
    unawaited(_certify(source, project, run, plan, wanted + release.reserve));
  }

  static String _noMachine(String project) => 'This window knows no machine that carries $project.';

  /// The window's own words for why it did not certify.
  static String _words(Object error) => switch (error) {
    BlockRefusal(:final words) => words,
    BlockUnanswered(:final words) => words,
    _ => planningFailureWords(error),
  };

  Future<void> _certify(PlannerSource source, String project, String run, PlanKeysState plan, int count) async {
    // The window refuses a count below one: with no offer wanting a key and no reserve there is nothing to make.
    if (count < 1) return;
    plan.certifying = true;
    plan.refusal = null;
    plan.progress = null;
    _changed();
    try {
      plan.certified = await certifier.certify(
        machine: machineOf(source, project) ?? (throw PlanningRefusal('NoMachine', const {}, _noMachine(project))),
        project: project,
        purpose: planPurpose(run),
        count: count,
        until: plan.until,
        progress: (done, count) {
          plan.progress = (done, count);
          _changed();
        },
      );
    } catch (error) {
      plan.refusal = _words(error);
    } finally {
      plan.certifying = false;
      plan.progress = null;
      _changed();
    }
  }

  /// Certifies one key for the start the person pressed for [offer], valid for [runLength] from now; a refusal is the
  /// window's words in a [PlanningRefusal] named `NotCertified`, so the start is shown as not certified.
  Future<void> certifyPress({
    required PlannerSource source,
    required String project,
    required String offer,
    required Duration runLength,
  }) async {
    try {
      await certifier.certify(
        machine: machineOf(source, project) ?? (throw PlanningRefusal('NoMachine', const {}, _noMachine(project))),
        project: project,
        purpose: pressPurpose(offer),
        count: 1,
        until: _now().add(runLength),
      );
    } catch (error) {
      throw PlanningRefusal('NotCertified', const {}, 'Not certified: ${_words(error)}');
    }
  }

  /// Certifies the key of each start a person pressed, once the planner's answer names its offer: a discussion, which
  /// belongs to no story, and a task worked With you. The tasks of a plan's order are not pressed one by one: their
  /// plan holds their keys.
  PlanningPress pressing({required Duration Function(PlanningTaskOrder) runLength}) =>
      (source, project, story, order) async {
        final offer = order.offer;
        if (offer != null && (story.isEmpty || order.mode == 'AGENT')) {
          await certifyPress(source: source, project: project, offer: offer, runLength: runLength(order));
        }
      };

  void _changed() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    super.dispose();
  }
}

final _endForm = RegExp(r'^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})$');

/// [time] as a person types a latest end: `yyyy-MM-dd HH:mm`, local time.
String planEndWords(DateTime time) {
  String two(int value) => value.toString().padLeft(2, '0');
  final year = time.year.toString().padLeft(4, '0');
  return '$year-${two(time.month)}-${two(time.day)} ${two(time.hour)}:${two(time.minute)}';
}

/// The latest end [text] writes in local time, or null where it is no date and time of that form.
DateTime? planEndFrom(String text) {
  final match = _endForm.firstMatch(text.trim());
  if (match == null) return null;
  final parts = [for (var each = 1; each <= 5; each++) int.parse(match.group(each)!)];
  final time = DateTime(parts[0], parts[1], parts[2], parts[3], parts[4]);
  // A date that does not exist, such as the 31st of April, rolls over; it is no end the person typed.
  return time.year == parts[0] && time.month == parts[1] && time.day == parts[2] ? time : null;
}

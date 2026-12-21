import 'dart:async';
import 'dart:math';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart' show BlockRefusal, BlockRelease, BlockUnanswered;

import '../shared/client.dart';
import '../shared/reading.dart';
import '../board/planning_board.dart';
import 'story_work_order.dart';
import 'planner_source.dart';
import 'project_work.dart';
import 'plan_release.dart';
import 'start_hooks.dart';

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
  /// [until]; the same [count] again makes nothing. [release] is what the person released, whose purpose, tasks and
  /// end equal [purpose], [count] and [until]; null for a plan of the page Plans, which hands none yet. [progress] is
  /// told each step the window says: the keys made so far and the keys it makes.
  Future<KeysCertified> certify({
    required String machine,
    required String project,
    required String purpose,
    required int count,
    required DateTime until,
    BlockRelease? release,
    void Function(int done, int count)? progress,
  });

  /// The latest end a release may have, or null while the window does not know it.
  DateTime? latestReleaseEnd();
}

/// One repository a stock's release has to name, as the planner reads it: the tasks that wait there and the keys left
/// that fit it, null where unread.
@immutable
class ReleaseRepositoryRead {
  /// Takes the values read.
  const ReleaseRepositoryRead({required this.repository, required this.wanted, this.left});

  /// The repository's name.
  final String repository;

  /// The tasks that wait for a key there.
  final int wanted;

  /// The keys left that fit it, or null where Porelo did not say.
  final int? left;

  /// Whether fewer keys fit it than its tasks want.
  bool get short => left != null && left! < wanted;
}

/// The keys of one stock as the planner reads them with a project's work: how many its offers want and how many are
/// left in it. A number the planner could not read is null, never none.
@immutable
class PlanRunKeys {
  const PlanRunKeys({
    required this.run,
    this.keysWanted,
    this.keysLeft,
    this.plan,
    this.releaseRepositories,
    this.wholeProject,
    this.issue,
    this.lastReleaseEnd,
  });

  /// The id the stock is named by: the planner's id of the run, or the plan's for the one stock of a running plan.
  final String run;

  /// The running plan whose stock the run draws from, so it has none of its own; null for a run with its own stock
  /// and for one whose plan ended, which starts nothing more.
  final String? plan;

  /// The unused keys the plan's unattended offers want, or null where unreadable.
  final int? keysWanted;

  /// The unused keys left in the plan's stock, or null where unreadable.
  final int? keysLeft;

  /// What the release of the stock has to name, by repository, or null where the planner does not know it yet.
  final List<ReleaseRepositoryRead>? releaseRepositories;

  /// Whether a task that waits reads every repository of the project, or null where not known.
  final bool? wholeProject;

  /// The one issue the run's work is for, or null for the work of a story.
  final String? issue;

  /// The end of the latest release the planner saw for the run, or null where it saw none.
  final DateTime? lastReleaseEnd;

  /// Whether the work waits for a release: both numbers are read and fewer are left than wanted, or a repository it
  /// needs has fewer that fit it than its tasks want.
  bool get waiting =>
      keysWanted != null && keysLeft != null && keysLeft! < keysWanted! ||
      (releaseRepositories?.any((each) => each.short) ?? false);

  /// The repositories whose tasks find fewer keys that fit them than they want.
  List<ReleaseRepositoryRead> get short => [...?releaseRepositories?.where((each) => each.short)];
}

/// Reads the keys of the runs of a `getProjectWork` answer. A number that is absent, not a whole number or below
/// zero is unreadable (null), never none; a run without an id is left out.
List<PlanRunKeys> planRunKeysOf(Map<String, dynamic> answer) => _keysIn(answer['runs'], 'run');

/// Reads the one stock of each running plan of a `getProjectWork` answer, as [planRunKeysOf] reads its runs.
List<PlanRunKeys> planStocksOf(Map<String, dynamic> answer) => _keysIn(answer['planStocks'], 'plan');

List<PlanRunKeys> _keysIn(Object? listed, String name) {
  int? count(Object? value) => value is int && value >= 0 ? value : null;
  List<ReleaseRepositoryRead>? repositories(Object? value) => value is List
      ? [
          for (final each in value.whereType<Map<String, dynamic>>())
            if ((each['repository'], count(each['wanted'])) case (final String repository, final int wanted)
                when repository.isNotEmpty)
              ReleaseRepositoryRead(repository: repository, wanted: wanted, left: count(each['left'])),
        ]
      : null;
  return [
    if (listed case final List<dynamic> stocks)
      for (final stock in stocks.whereType<Map<String, dynamic>>())
        if (stock[name] case final String id when id.isNotEmpty)
          PlanRunKeys(
            run: id,
            plan: switch (stock['plan']) {
              final String plan when name == 'run' && plan.isNotEmpty => plan,
              _ => null,
            },
            keysWanted: count(stock['keysWanted']),
            keysLeft: count(stock['keysLeft']),
            releaseRepositories: repositories(stock['releaseRepositories']),
            wholeProject: stock['wholeProject'] is bool ? stock['wholeProject'] as bool : null,
            issue: switch (stock['issue']) {
              final String issue when issue.isNotEmpty => issue,
              _ => null,
            },
            lastReleaseEnd: switch (stock['lastReleaseEnd']) {
              final String end => DateTime.tryParse(end),
              _ => null,
            },
          ),
  ];
}

int _turns = 0;

/// The next turn, later than every one before: a read of a project's work takes one as it begins and a released plan
/// one as its release is answered, so a read that began before that answer is told from one that began after it.
int nextWorkTurn() => ++_turns;

/// What the screen keeps of one stock's keys while the window lives: a released plan's, or a run's of its own.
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

  /// What the person released last for a run's own stock, or null for a plan of the page Plans and before any release
  /// was pressed in this life of the window.
  PlanRelease? release;
}

/// How long the key of a start the person pressed holds: the screen knows no run length of the planner's work rules,
/// so a press is certified for a working day.
const pressRunLength = Duration(hours: 8);

/// An order the planner took, whose run is not known yet, with what the person released for it.
class _Release {
  _Release(this.release, this.replaces);

  final PlanRelease release;
  final String? replaces;
}

/// Certifies the keys of the plans the planner took and of the starts a person presses, and says which plans wait.
///
/// Everything it keeps is kept for one source and project, since the same project may be planned on several machines;
/// the machine each certify goes to is the one that carries the project, asked of [machineOf] when it is made.
///
/// It calls the window's certify once for a plan after its release or Start work was taken, once for each press and
/// once for each Certify more, and for nothing else; a read, a reconnect or a raised number alone calls nothing.
///
/// A released plan has one stock, named by the plan's id, which every run that names the plan draws from; a run that
/// names none has its own, named by the run's id. What is kept and read is kept by that id.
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

  /// The turn each released plan was answered at, while it waits for a read that began later to name its keys.
  final _releases = <(PlannerSource, String, String), int>{};

  /// The turn the newest read of each project's work began at, so an older one that comes later changes nothing.
  final _readAt = <(PlannerSource, String), int>{};

  /// The plans each project's newest read named a stock of.
  final _stocks = <(PlannerSource, String), Set<String>>{};
  bool _disposed = false;

  /// The stock named by [id]: a running plan's, or that of a run with its own.
  static String planPurpose(String id) => 'planner/$id';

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

  /// The latest end a release may have, or null while the window does not know it.
  DateTime? latestEnd() => certifier.latestReleaseEnd();

  /// Why [end] cannot be the end of a release, or null when it can: as [endProblem], and no later than the window's
  /// latest end, which has to be known.
  String? releaseEndProblem(DateTime? end) {
    if (endProblem(end) case final problem?) return problem;
    final latest = latestEnd();
    if (latest == null) return 'This window does not know how long a release may hold, so nothing can be released.';
    return end!.isAfter(latest) ? 'The latest end can be ${planEndWords(latest.toLocal())} at most.' : null;
  }

  /// Why the latest end and the reserve typed for a plan's keys cannot be taken, in words, or null when they can.
  String? typedProblem(String until, String reserve) {
    final end = planEndFrom(until);
    if (until.trim().isNotEmpty && end == null) return 'Write the latest end as year-month-day hour:minute.';
    if (endProblem(end) case final problem?) return problem;
    return planReserveFrom(reserve) == null ? 'The reserve must be a whole number from 0 to 1000.' : null;
  }

  /// Notes that the planner answered the release of [plan] in [project] of [source], for which the person asked for
  /// keys valid until [until] and for [reserve] beyond the offers. The plan's one stock is certified once a read of
  /// the project's work that began after this names its keys wanted: one that began while the planner still ordered
  /// the plan's stories names too few. That read is asked for here.
  Future<void> planReleased({
    required PlannerSource source,
    required String project,
    required String plan,
    required DateTime until,
    required int reserve,
  }) async {
    final key = (source, project, plan);
    final kept = _plans[key] ??= PlanKeysState._(until, reserve);
    kept
      ..until = until
      ..reserve = reserve;
    _releases[key] = nextWorkTurn();
    await _readWork(source, project);
  }

  /// Reads the work of [project] once; a read that fails leaves what is known, and a later read of the work, which
  /// its change brings, says what this one would have.
  Future<void> _readWork(PlannerSource source, String project) async {
    final begun = nextWorkTurn();
    try {
      workRead(source, project, await source.readProjectWork(project), begun: begun);
    } on Object {
      return;
    }
  }

  /// Notes a read of the project's work that [begun] at that turn: the keys of its runs and the stock of each running
  /// plan. A read that began before one noted already changes nothing.
  void workRead(PlannerSource source, String project, ProjectWorkRead read, {required int begun}) {
    if (_disposed || begun < (_readAt[(source, project)] ?? 0)) return;
    _readAt[(source, project)] = begun;
    final stocks = {for (final stock in read.planStocks) stock.run};
    for (final gone in (_stocks[(source, project)] ?? const <String>{}).difference(stocks)) {
      _read.remove((source, project, gone));
    }
    _stocks[(source, project)] = stocks;
    for (final stock in read.planStocks) {
      _read[(source, project, stock.run)] = stock;
      _settlePlan(source, project, stock.run);
    }
    for (final run in read.keys) {
      keysRead(source, project, run);
    }
    _changed();
  }

  /// The id of the stock [run] draws its keys from: its running plan's, or its own.
  String stockOf(PlannerSource source, String project, String run) => keysOf(source, project, run)?.plan ?? run;

  /// Notes that the planner took the order of [story] in [project] of [source], for which the person pressed
  /// [release], and which replaced the run [replaces] the request named; exactly that release goes to the window once
  /// the planner's reads name the run, whatever they say of its keys.
  void released({
    required PlannerSource source,
    required String project,
    required String story,
    required PlanRelease release,
    required String? replaces,
  }) {
    _pending[(source, project, story)] = _Release(release, replaces);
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

  /// Certifies the released [plan] for the keys the planner wants, once a read after its release named them.
  void _settlePlan(PlannerSource source, String project, String plan) {
    final key = (source, project, plan);
    final released = _releases[key];
    if (released == null || (_readAt[(source, project)] ?? 0) < released) return;
    final kept = _plans[key];
    final wanted = _read[key]?.keysWanted;
    // One certify of a plan at a time: one that is out settles the release when it ends.
    if (kept == null || kept.certifying || wanted == null) return;
    _releases.remove(key);
    unawaited(_certify(source, project, plan, kept, wanted + kept.reserve));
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

  /// Certifies [run] up to the keys it wants plus its reserve, valid until [until], for the press of Certify more of a
  /// plan of the page Plans; a run with a stock of its own hands [release] instead, which the window gets as it is.
  Future<void> certifyMore({
    required PlannerSource source,
    required String project,
    required String run,
    required DateTime until,
    PlanRelease? release,
  }) async {
    final wanted = keysOf(source, project, run)?.keysWanted;
    if (wanted == null && release == null) return;
    final plan = _plans[(source, project, run)] ??= PlanKeysState._(until, 0);
    // One certify of a plan at a time: a second press while one is out asks the person twice for one stock.
    if (plan.certifying) return;
    plan.until = until;
    // The person's press does what a release still waiting for a read would do.
    _releases.remove((source, project, run));
    if (release != null) {
      plan.release = release;
      await _certify(source, project, run, plan, release.tasks, release: release);
    } else {
      await _certify(source, project, run, plan, wanted! + plan.reserve);
    }
  }

  /// The release of [run]'s own stock for Needs you: the work words kept from the last press, else [work]; the
  /// repositories, the tasks wanted and whether it reads the whole project as the planner reads them now, or only
  /// [repository] where that one alone is missing; null where the planner names no release yet.
  PlanRelease? releaseOf(
    PlannerSource source,
    String project,
    String run, {
    required String work,
    required DateTime until,
    String? repository,
  }) {
    final read = keysOf(source, project, run);
    final repositories = read?.releaseRepositories;
    final wanted = read?.keysWanted;
    if (read == null || repositories == null || wanted == null) return null;
    final words = planOf(source, project, run)?.release?.work ?? work;
    if (repository != null) {
      final named = repositories.where((each) => each.repository == repository).firstOrNull;
      return PlanRelease(
        work: words,
        repositories: [repository],
        wholeProject: false,
        tasks: (named?.wanted ?? 1).clamp(1, releaseTasksMost),
        until: until,
      );
    }
    return PlanRelease(
      work: words,
      repositories: [for (final each in repositories) each.repository],
      wholeProject: read.wholeProject ?? false,
      tasks: wanted.clamp(1, releaseTasksMost),
      until: until,
    );
  }

  void _settle(PlannerSource source, String project, String story) {
    final release = _pending[(source, project, story)];
    final run = _runOf[(source, project, story)];
    if (release == null || run == null || run == release.replaces) return;
    final read = _read[(source, project, run)];
    // The release waits for a read of the run, which says whether it draws on a plan's stock.
    if (read == null) return;
    _pending.remove((source, project, story));
    // A run that names a plan has no stock of its own to certify.
    if (read.plan != null) return;
    final plan = _plans[(source, project, run)] = PlanKeysState._(release.release.until, 0)..release = release.release;
    unawaited(_certify(source, project, run, plan, release.release.tasks, release: release.release));
  }

  static String _noMachine(String project) => 'This window knows no machine that carries $project.';

  /// The window's own words for why it did not certify.
  static String _words(Object error) => switch (error) {
    BlockRefusal(:final words) => words,
    BlockUnanswered(:final words) => words,
    _ => planningFailureWords(error),
  };

  Future<void> _certify(
    PlannerSource source,
    String project,
    String run,
    PlanKeysState plan,
    int count, {
    PlanRelease? release,
  }) async {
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
        // The window refuses a stock above its limit whole, so the plan takes what one stock may hold.
        count: min(count, planKeysMost),
        until: plan.until,
        release: release?.toBlock(planPurpose(run)),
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
    if (_disposed || !(_stocks[(source, project)]?.contains(run) ?? false)) return;
    _settlePlan(source, project, run);
    // The plans of every project stand on one page, where no board's change reads a project's work again: the numbers
    // beside what was made are read once after it.
    if (!plan.certifying) await _readWork(source, project);
  }

  /// Certifies one key for the start the person pressed for [offer], valid for [runLength] from now, released for
  /// the offer's [repository], or for the whole project where it names none, as a discussion; a refusal is the
  /// window's words in a [PlanningRefusal] named `NotCertified`, so the start is shown as not certified.
  Future<void> certifyPress({
    required PlannerSource source,
    required String project,
    required String offer,
    required Duration runLength,
    String? repository,
  }) async {
    final until = _now().add(runLength);
    try {
      await certifier.certify(
        machine: machineOf(source, project) ?? (throw PlanningRefusal('NoMachine', const {}, _noMachine(project))),
        project: project,
        purpose: pressPurpose(offer),
        count: 1,
        until: until,
        release: PlanRelease(
          work: '',
          repositories: [?repository],
          wholeProject: repository == null,
          tasks: 1,
          until: until,
        ).toBlock(pressPurpose(offer)),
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
          await certifyPress(
            source: source,
            project: project,
            offer: offer,
            runLength: runLength(order),
            repository: order.repository,
          );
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

/// The most keys the window certifies for one stock.
const planKeysMost = 1000;

/// The reading rounds the planner allows an issue where an order names none, as a release does.
const _readingRounds = 2;

/// The reserve proposed for a plan of [issues] issues. Each may take, beyond its first task, which the keys wanted
/// count already, its first reading and for each further round a rework and a reading; no more than the field takes.
int planReserveProposed(int issues) => min(issues * (1 + 2 * _readingRounds), planKeysMost);

/// The reserve of keys [text] writes, or null where it is not a whole number from 0 to 1000.
int? planReserveFrom(String text) {
  final value = int.tryParse(text.trim());
  return value != null && value >= 0 && value <= planKeysMost ? value : null;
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

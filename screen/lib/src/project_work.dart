import 'dart:async';

import 'package:flutter/foundation.dart';

import 'planning.dart';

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
class ProjectWorkRead {
  const ProjectWorkRead._(this.tasks, this.needsYou, this.keys, [this.planHeld = const [], this.placedAt]);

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
      List.unmodifiable(_planHeld(answer['planHeld'])),
      switch (answer['placedAt']) {
        null => null,
        final String at when DateTime.tryParse(at) != null => DateTime.parse(at),
        _ => throw const FormatException('the running work names its placements\' time in another form'),
      },
    );
  }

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
  const ProjectWorkKnown(this.read);

  /// The last read.
  final ProjectWorkRead read;
}

/// A source that reads a project's running work offers this beside [PlanningSource].
abstract interface class PlanningProjectWork {
  /// The running work of [project] at this read.
  Future<ProjectWorkRead> readProjectWork(String project);
}

/// A project's running work, read again each time the project's change stream tells of a change and never polled; it
/// says when it is not known. It keeps nothing beyond its own life.
class ProjectWork extends ChangeNotifier implements ValueListenable<ProjectWorkState> {
  /// Follows [project] of [source] once [start] is called; a lost stream is opened again after [again], and after
  /// twice as long for each further loss in a row, up to [againMost].
  ProjectWork(
    this._source,
    this.project, {
    this.again = const Duration(seconds: 5),
    this.againMost = const Duration(minutes: 5),
  });

  final PlanningSource _source;

  /// The source whose project is followed.
  PlanningSource get source => _source;

  /// The project followed.
  final String project;

  /// How long a lost stream waits before it is opened again, the first time.
  final Duration again;

  /// The longest a lost stream waits before it is opened again.
  final Duration againMost;

  ProjectWorkState _value = const ProjectWorkUnknown('The running work was not read yet.');

  StreamSubscription<PlanningSnapshot>? _changes;
  Listenable? _reconnects;
  VoidCallback? _reconnectListener;
  Timer? _again;
  Duration _wait = Duration.zero;
  bool _disposed = false;

  /// Counts the reads begun, so an answer older than the newest read is dropped.
  int _reads = 0;

  @override
  ProjectWorkState get value => _value;

  /// Starts following the project.
  void start() {
    final source = _source;
    if (source is! PlanningProjectWork) {
      // Unknown already, so a listener that is building is told nothing.
      _value = const ProjectWorkUnknown('This planner reads no running work.');
      return;
    }
    _follow(source as PlanningProjectWork);
  }

  void _follow(PlanningProjectWork reader) {
    if (_disposed) return;
    // The stream answers the board at once and again on each change, so each answer is a reason to read.
    final watch = _source.watchStories(project);
    final source = _source;
    final reconnect = source is PlanningReconnect ? source as PlanningReconnect : null;
    // A stream that reconnects inside itself neither fails nor ends meanwhile, so its own word on it is followed.
    final (Listenable?, bool Function()) own = switch (watch) {
      PlanningWatch(:final reconnecting) => (reconnecting, () => reconnecting.value),
      _ when reconnect != null => (reconnect, () => reconnect.isReconnecting(project)),
      _ => (null, () => false),
    };
    final (told, reconnecting) = own;
    if (told != null) {
      void changed() {
        if (_disposed || !reconnecting()) return;
        // A read under way answers for a connection that is gone.
        _reads++;
        _set(const ProjectWorkUnknown('The connection to the planner was lost and is being opened again.'));
      }

      told.addListener(changed);
      _reconnects = told;
      _reconnectListener = changed;
    }
    _changes = watch.listen(
      (_) {
        _wait = Duration.zero;
        unawaited(_read(reader));
      },
      onError: (Object error) => _lost(reader, error),
      onDone: () => _lost(reader, null),
      cancelOnError: true,
    );
  }

  void _unfollow() {
    if (_reconnectListener case final listener?) _reconnects?.removeListener(listener);
    _reconnects = null;
    _reconnectListener = null;
    final changes = _changes;
    _changes = null;
    if (changes != null) unawaited(changes.cancel());
  }

  Future<void> _read(PlanningProjectWork reader) async {
    final read = ++_reads;
    ProjectWorkState now;
    try {
      now = ProjectWorkKnown(await reader.readProjectWork(project));
    } on PlanningRefusal catch (refusal) {
      now = ProjectWorkUnknown(refusal.description.isEmpty ? refusal.name : refusal.description);
    } on FormatException catch (error) {
      now = ProjectWorkUnknown('The planner answered running work that cannot be read: ${error.message}');
    } on Object catch (error) {
      // Whatever else went wrong, the work is not what an earlier read said.
      now = ProjectWorkUnknown('The running work could not be read: $error');
    }
    if (_disposed || read != _reads) return;
    _set(now);
  }

  void _lost(PlanningProjectWork reader, Object? error) {
    if (_disposed) return;
    _unfollow();
    // A read under way answers for a stream that is gone.
    _reads++;
    _set(
      ProjectWorkUnknown(switch (error) {
        PlanningRefusal(:final description) when description.isNotEmpty => description,
        null => 'The planner\'s stream of changes ended.',
        _ => 'The planner\'s stream of changes was lost: $error',
      }),
    );
    // Each loss in a row waits twice as long, so a project the planner will not serve is not asked for at a fixed pace.
    _wait = _wait == Duration.zero ? again : (_wait * 2 > againMost ? againMost : _wait * 2);
    _again = Timer(_wait, () => _follow(reader));
  }

  void _set(ProjectWorkState now) {
    _value = now;
    notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _again?.cancel();
    _unfollow();
    super.dispose();
  }
}

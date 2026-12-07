import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';

/// An offer handed to Start whose task is not kept yet: what keeping it needs, should the window end before Start
/// answered. The task is found again by the offer, which Start was given as the task's key.
@immutable
class PendingStart {
  /// What keeping [offer]'s task needs.
  const PendingStart({
    required this.offer,
    required this.machine,
    required this.provider,
    required this.project,
    required this.story,
    this.discussion = false,
    this.result,
    this.role,
    this.endKind,
    this.issues = const [],
  });

  /// The offer, which is also the task's key, and the machine it was handed to Start on.
  final String offer, machine;

  /// The provider, project and story a report of its task names; a discussion is no story's task, and its story may
  /// be empty.
  final String provider, project, story;

  /// Whether it starts a discussion, of which nothing is kept once its task is found: it is no story's task.
  final bool discussion;

  /// The file a planned stage hands back, kept with its task once found again; null for work that pushes.
  final String? result;

  /// The order's role by the name its project gave it, how that role ends and the issues, kept with its task once
  /// found again so its row says what it works on.
  final String? role, endKind;

  /// The issues the order's task works on.
  final List<String> issues;
}

/// An offer whose start Porelo refused after it was handed to Start, kept until its planner took the refusal: what the
/// report names, and the refusal within the bounds the planner takes ([RefusedStart.bounded]).
@immutable
class RefusedStart {
  /// What the report of [offer]'s refused start names; [name], [parameters] and [detail] are taken as given.
  const RefusedStart({
    required this.offer,
    required this.machine,
    required this.provider,
    required this.project,
    required this.story,
    required this.task,
    required this.name,
    this.parameters = const {},
    this.detail = '',
  });

  /// The refusal of [offer]'s start cut to the planner's bounds: a name of 1 to 64 letters and digits (`StartRefused`
  /// where Porelo's is none such), at most 16 parameters with keys of 1 to 64 characters and values of at most 500, each
  /// value not a string as its JSON text, and a detail of at most 1000 characters with no control character but a line
  /// break.
  factory RefusedStart.bounded({
    required String offer,
    required String machine,
    required String provider,
    required String project,
    required String story,
    required String task,
    required String name,
    Map<String, Object?> parameters = const {},
    String detail = '',
  }) => RefusedStart(
    offer: offer,
    machine: machine,
    provider: provider,
    project: project,
    story: story,
    task: task,
    name: _refusalName.hasMatch(name) ? name : 'StartRefused',
    parameters: Map.unmodifiable({
      for (final MapEntry(:key, :value)
          in parameters.entries.where((each) => each.value != null && _parameterKey(each.key)).take(16))
        key: _cut(_withoutControls(value is String ? value : jsonEncode(value), lineBreaks: false), 500),
    }),
    detail: _cut(_withoutControls(detail, lineBreaks: true), 1000),
  );

  /// The offer handed to Start, and the machine it was handed on.
  final String offer, machine;

  /// The provider, project and story the report names, and the task as Start was handed it: the order's repository.
  final String provider, project, story, task;

  /// Porelo's name of the refusal.
  final String name;

  /// Porelo's parameters of the refusal, each as text.
  final Map<String, String> parameters;

  /// The refusal in words.
  final String detail;

  /// Whether this is within the planner's bounds, as [RefusedStart.bounded] makes it.
  bool get withinBounds =>
      _refusalName.hasMatch(name) &&
      parameters.length <= 16 &&
      parameters.entries.every(
        (each) =>
            _parameterKey(each.key) &&
            each.value.length <= 500 &&
            _withoutControls(each.value, lineBreaks: false) == each.value,
      ) &&
      detail.length <= 1000 &&
      _withoutControls(detail, lineBreaks: true) == detail;

  static final _refusalName = RegExp(r'^[A-Za-z0-9]{1,64}$');

  static bool _parameterKey(String key) => key.isNotEmpty && key.length <= 64;

  // The planner refuses a control character as a shape fault; only the detail may keep its line breaks.
  static String _withoutControls(String text, {required bool lineBreaks}) =>
      text.replaceAll(lineBreaks ? RegExp(r'[\x00-\x09\x0b-\x1f\x7f-\x9f]') : RegExp(r'[\x00-\x1f\x7f-\x9f]'), ' ');

  // Cut by UTF-16 units, the larger count of the two a reader may take, never inside a surrogate pair.
  static String _cut(String text, int most) {
    if (text.length <= most) return text;
    final cut = text.substring(0, most);
    final last = cut.codeUnitAt(most - 1);
    return last >= 0xd800 && last <= 0xdbff ? cut.substring(0, most - 1) : cut;
  }
}

/// A task this window started for a planner's offer, kept by its machine and container with what a report needs.
@immutable
class PlannedOffer {
  /// Takes what is kept; an entry an earlier build kept has no provider, project, story or task.
  const PlannedOffer({
    required this.machine,
    required this.container,
    required this.offer,
    this.provider,
    this.project,
    this.story,
    this.task,
    this.startedReported = false,
    this.listed = false,
    this.ended,
    this.run,
    this.landedReported = false,
    this.result,
    this.resultHanded,
    this.role,
    this.endKind,
    this.issues = const [],
  });

  /// The machine's name, as the window shows it.
  final String machine;

  /// The container Start made.
  final String container;

  /// The planner's offer the task was started for.
  final String offer;

  /// The name of the provider of planning that gave the offer.
  final String? provider;

  /// The project and story the task was started for.
  final String? project, story;

  /// The task's name within the project, as the machine lists it.
  final String? task;

  /// Whether its start was reported.
  final bool startedReported;

  /// Whether its machine's known list has shown the task, so a later list without it means the task is gone.
  final bool listed;

  /// The end of its agent last reported, or seen when it started, as the window keys an end; null for none.
  final String? ended;

  /// The run of the container the task was started in, as the machine lists it: a later task under the same container
  /// name lists another. Null where the machine did not say, or an earlier build kept none.
  final String? run;

  /// Whether where its work landed was reported, with its end or after it.
  final bool landedReported;

  /// The file a planned stage hands back, as its order named it (`analysis.json`, `estimate.json`); null for work that
  /// pushes, whose end is reported alone.
  final String? result;

  /// The end, as the window keys it, whose result or missing result the planner has taken; its end is reported only
  /// after that. Null while none was.
  final String? resultHanded;

  /// The order's role by the name its project gave it, shown as it is; null where none was kept.
  final String? role;

  /// How that role ends, in the planner's word (`PUSHES_WORK`, `REPORTS_FINDINGS`, `GIVES_POINTS`,
  /// `HANDS_BACK_RESULT`, or one a later planner adds); null where none was kept.
  final String? endKind;

  /// The issues the order's task works on, in the order's order; none where an earlier build kept none.
  final List<String> issues;

  /// The stage the task works at, in the board's word, only where its order says one: `In analysis` and `Estimation`
  /// for a stage that hands back its analysis or estimate, `Reading` for a role that ends by reporting findings or
  /// giving points; null for any other, whose order names no stage, and where no role was kept. **Never read from
  /// the role's name**, which is the project's own word.
  String? get stage => switch ((result, endKind)) {
    ('analysis.json', _) => 'In analysis',
    ('estimate.json', _) => 'Estimation',
    (_, 'REPORTS_FINDINGS' || 'GIVES_POINTS') => 'Reading',
    _ => null,
  };

  /// Whether its task writes code that is pushed and built: one whose role ends another way than by pushing work
  /// does not; one whose end kind was not kept, or is a word this build does not know, is taken to, and the rights
  /// its machine lists decide.
  bool get writesCode => !const {'REPORTS_FINDINGS', 'GIVES_POINTS', 'HANDS_BACK_RESULT'}.contains(endKind);

  /// What it works on, for its tile and row: `<issues> of <story>, in analysis`, or `<issues> of <story>` where its
  /// order names no stage; null where an earlier build kept no issues or role.
  String? get worksOn {
    if (issues.isEmpty || story == null) return null;
    final where = '${issues.join(', ')} of $story';
    return switch (stage) {
      final at? => '$where, ${at.toLowerCase()}',
      null => where,
    };
  }

  /// Whether it can be reported: an earlier build kept no project or task for it.
  bool get reportable => provider != null && project != null && story != null && task != null;

  /// The same, with what was reported since.
  PlannedOffer copyWith({
    bool? startedReported,
    bool? listed,
    String? ended,
    bool? landedReported,
    String? resultHanded,
  }) => PlannedOffer(
    machine: machine,
    container: container,
    offer: offer,
    provider: provider,
    project: project,
    story: story,
    task: task,
    startedReported: startedReported ?? this.startedReported,
    listed: listed ?? this.listed,
    ended: ended ?? this.ended,
    run: run,
    landedReported: landedReported ?? this.landedReported,
    result: result,
    resultHanded: resultHanded ?? this.resultHanded,
    role: role,
    endKind: endKind,
    issues: issues,
  );
}

/// The offers the block handed to Start, its started tasks and its refused starts, kept in the window's store over a
/// restart under one key.
///
/// A machine is kept by the name the person knows it by, which is also what a report names.
class KeptStarts {
  /// Reads what [store] keeps; what cannot be read there is none, and said to [onProblem].
  KeptStarts(this.store, {void Function(String words)? onProblem}) {
    final text = store.read(key);
    if (text == null) return;
    try {
      _readPlanningOffers((jsonDecode(text) as Map).cast<String, Object?>());
    } on Object catch (error) {
      onProblem?.call('The kept planned starts cannot be read: ${error.runtimeType}.');
      // Started over them, an offer already handed to Start could be started twice.
      _unreadable = true;
    }
  }

  /// The window's store.
  final BlockStore store;

  /// The key the starts are kept under.
  static const key = 'starts';

  /// How many started tasks' offers are kept; the oldest goes past it.
  static const mostOffers = 2000;

  /// Says when what is kept changed.
  final changes = ValueNotifier<int>(0);

  bool _unreadable = false;
  Future<void> _tail = Future<void>.value();

  /// Writes what is kept now, after the writes before it; fails where the store does.
  ///
  /// The text is made when it is written, so a write never carries what an earlier one's failure took back by [undo].
  Future<void> _write({void Function()? undo}) {
    changes.value++;
    if (_unreadable) {
      return Future.error(
        const BlockRefusal('StartsUnreadable', 'The kept planned starts cannot be read, so none is written over them.'),
      );
    }
    final done = _tail.then((_) async {
      try {
        await store.write(key, jsonEncode(_storedPlanningOffers));
      } on Object {
        undo?.call();
        rethrow;
      }
    });
    _tail = done.then((_) {}, onError: (Object _) {});
    return done;
  }

  final _planningOffers = <(String, String), PlannedOffer>{};

  /// The offers handed to Start, oldest first, so a follow-up is never started twice.
  final _handedOffers = <String>{};

  /// How many handed offers are kept: far more than a story's runs hand out between two restarts.
  static const mostHandedOffers = 2000;

  /// The offer a planner gave a task this window started, by the machine and the container it runs in.
  String? planningOffer(String machine, String container) => _planningOffers[(machine, container)]?.offer;

  /// What is kept of the task in [container] on [machine], or null for a task this window started for no offer.
  PlannedOffer? offerOf(String machine, String container) => _planningOffers[(machine, container)];

  /// Every task this window started for a planner's offer and still keeps.
  List<PlannedOffer> get plannedOffers => List.unmodifiable(_planningOffers.values);

  /// Keeps [offer] beside the machine and container of the task started for it, with the provider, project, story and
  /// task a report names, the end its agent showed when it started ([ended]), which is no new end, and the container's
  /// [run], which tells it from a later task under the same container name.
  Future<void> rememberPlanningOffer({
    required String machine,
    required String container,
    required String offer,
    String? provider,
    String? project,
    String? story,
    String? task,
    String? ended,
    String? run,
    String? result,
    String? role,
    String? endKind,
    List<String> issues = const [],
  }) async {
    if (!_validOffer(machine, container, offer)) {
      throw ArgumentError('A machine, a container and an offer of at most 200 characters must be given.');
    }
    final named = [provider, project, story, task];
    if (named.any((value) => value != null) && !named.every((value) => value != null && _validLabel(value))) {
      throw ArgumentError('A provider, a project, a story and a task must all be given, or none.');
    }
    if (ended != null && !_validEnd(ended)) throw ArgumentError('An end must be a short line.');
    if (run != null && !_validLabel(run)) throw ArgumentError('A run must be a short name.');
    if (result != null && !_validResultName(result)) throw ArgumentError('A result must be a plain file name.');
    // Only said on the task's row: a role or issues this build cannot keep are dropped, never let refuse the keeping
    // of a task Start has already made, whose end would then go unreported.
    final keptRole = role != null && _validRole(role) ? role : null;
    final keptEndKind = endKind != null && _validEndKind(endKind) ? endKind : null;
    final keptIssues = issues.length <= _mostIssues && issues.every(_validLabel) ? issues : const <String>[];
    // A task started again is found through its own offer, not through where an earlier one of its name ran.
    if (project != null && task != null) _gone.remove((project, task));
    _planningOffers[(machine, container)] = PlannedOffer(
      machine: machine,
      container: container,
      offer: offer,
      provider: provider,
      project: project,
      story: story,
      task: task,
      ended: ended,
      run: run,
      result: result,
      role: keptRole,
      endKind: keptEndKind,
      issues: List.unmodifiable(keptIssues),
    );
    _kept(offer);
    while (_planningOffers.length > mostOffers) {
      _planningOffers.remove(_planningOffers.keys.first);
    }
    await _write();
  }

  /// What is kept of the task in [container] on [machine] that this window started for a planner.
  PlannedOffer? plannedOffer(String machine, String container) => _planningOffers[(machine, container)];

  /// Notes that its machine's known list showed the task in [container] on [machine] kept for [offer].
  Future<void> planningOfferListed(String machine, String container, {required String offer}) async {
    final kept = _planningOffers[(machine, container)];
    if (kept == null || kept.offer != offer || kept.listed) return;
    _planningOffers[(machine, container)] = kept.copyWith(listed: true);
    await _write();
  }

  /// Notes what was reported of the task in [container] on [machine]: that it started, or the end last reported.
  Future<void> planningOfferReported(
    String machine,
    String container, {
    required String offer,
    bool? started,
    String? ended,
    bool? landed,
    String? resultHanded,
  }) async {
    final kept = _planningOffers[(machine, container)];
    // A later task may have taken the container's name while this one's report waited.
    if (kept == null || kept.offer != offer) return;
    if (ended != null && !_validEnd(ended)) throw ArgumentError('An end must be a short line.');
    if (resultHanded != null && !_validEnd(resultHanded)) throw ArgumentError('An end must be a short line.');
    _planningOffers[(machine, container)] = kept.copyWith(
      startedReported: started,
      ended: ended,
      landedReported: landed,
      resultHanded: resultHanded,
    );
    await _write();
  }

  /// Whether [offer] was handed to Start by this window, so it is never started again.
  bool planningOfferHanded(String offer) => _handedOffers.contains(offer);

  /// Notes that [offer] is handed to Start, before Start is asked, with what keeping its task needs ([pending]) until
  /// it is kept or its start refused.
  Future<void> handPlanningOffer(String offer, {PendingStart? pending}) async {
    if (pending != null) {
      if (pending.offer != offer || !_validPending(pending)) throw ArgumentError('A pending start must be complete.');
      _pendingStarts[offer] = pending;
    }
    final first = _handedOffers.add(offer);
    if (!first && pending == null) return;
    while (_handedOffers.length > mostHandedOffers) {
      _pendingStarts.remove(_handedOffers.first);
      _refusedStarts.remove(_handedOffers.first);
      _handedOffers.remove(_handedOffers.first);
    }
    // Not on disk: Start is not asked, and the offer may be handed again.
    void undo() {
      if (first) _handedOffers.remove(offer);
      _pendingStarts.remove(offer);
    }

    if (_unreadable) undo();
    await _write(undo: undo);
  }

  final _pendingStarts = <String, PendingStart>{};

  /// The offers handed to Start whose task is not kept yet, oldest first.
  List<PendingStart> get pendingStarts => List.unmodifiable(_pendingStarts.values);

  /// Forgets what keeping [offer]'s task needed: its start was refused. The offer stays handed.
  Future<void> forgetPendingStart(String offer) async {
    if (_pendingStarts.remove(offer) != null) await _write();
  }

  /// Lets [offer] be handed to Start again: a window before this one handed it and ended before Start made its task.
  Future<void> releasePlanningOffer(String offer) async {
    final pending = (_pendingStarts.remove(offer) != null) | (_refusedStarts.remove(offer) != null);
    if (_handedOffers.remove(offer) || pending) await _write();
  }

  final _refusedStarts = <String, RefusedStart>{};

  /// How many refused starts are kept for their planner at most, the oldest let go first: each may be some kilobytes,
  /// and the store's value is written whole on every change.
  static const mostRefusedStarts = 100;

  /// The offers whose start Porelo refused and whose planner has not taken the refusal yet, oldest first.
  List<RefusedStart> get refusedStarts => List.unmodifiable(_refusedStarts.values);

  /// Keeps that Porelo refused the start of [refused]'s offer, which this window handed to Start, until its planner
  /// took that refusal; the first refusal of an offer is the one kept.
  Future<void> keepRefusedStart(RefusedStart refused) async {
    if (!_validRefused(refused) || !_handedOffers.contains(refused.offer)) {
      throw ArgumentError('A refused start must be complete, within bounds, of an offer handed to Start.');
    }
    if (_refusedStarts.containsKey(refused.offer)) return;
    _refusedStarts[refused.offer] = refused;
    // In one write, so a window that ends between never loses the refusal.
    _pendingStarts.remove(refused.offer);
    while (_refusedStarts.length > mostRefusedStarts) {
      _refusedStarts.remove(_refusedStarts.keys.first);
    }
    await _write();
  }

  /// Forgets the refused start of [offer]: its planner took the refusal, or holds nothing of the offer.
  Future<void> forgetRefusedStart(String offer) async {
    if (_refusedStarts.remove(offer) != null) await _write();
  }

  static bool _validRefused(RefusedStart refused) =>
      _validOffer(refused.machine, 'container', refused.offer) &&
      [refused.provider, refused.project, refused.story, refused.task].every(_validLabel) &&
      refused.withinBounds;

  static bool _validPending(PendingStart pending) =>
      _validOffer(pending.machine, 'container', pending.offer) &&
      [pending.provider, pending.project].every(_validLabel) &&
      (pending.discussion || _validLabel(pending.story)) &&
      (pending.result == null || _validResultName(pending.result!));

  void _kept(String offer) => _pendingStarts.remove(offer);

  /// Drops the offer kept for the task in [container] on [machine] alone, once a later task holds that container's
  /// name.
  Future<void> forgetEarlierPlanningOffer(String machine, String container) async {
    if (_planningOffers.remove((machine, container)) != null) await _write();
  }

  /// Drops the offer kept for the task in [container] on [machine], once that task is removed or the planner voided
  /// its offer.
  Future<void> forgetPlanningOffer(String machine, String container) async {
    if (_planningOffers.remove((machine, container)) != null) await _write();
  }

  /// How many gone tasks' machines are kept, the oldest dropped first.
  static const mostGone = 200;

  // The machine each gone task ran on, by project and task name, oldest first.
  final _gone = <(String, String), String>{};

  /// The machine a task of [project] named [task] ran on and is gone from, or null where none is known.
  String? goneFrom(String project, String task) => _gone[(project, task)];

  /// Drops the offer kept for the task in [container] on [machine], whose machine's list showed it before and no longer
  /// does, and keeps where it ran so the window can still say which machine it is gone from. One write.
  Future<void> forgetGonePlanningOffer(String machine, String container) async {
    final kept = _planningOffers.remove((machine, container));
    if (kept == null) return;
    if (kept.project case final project? when kept.task != null) {
      final key = (project, kept.task!);
      _gone
        ..remove(key)
        ..[key] = machine;
      while (_gone.length > mostGone) {
        _gone.remove(_gone.keys.first);
      }
    }
    await _write();
  }

  // The planner sends an offer of at most 200 characters; a longer one was not written by this window.
  static bool _validOffer(String machine, String container, String offer) =>
      [machine, container, offer].every(_validName) && offer.length <= 200;

  static bool _validName(String value) => value.trim().isNotEmpty && !value.contains(RegExp(r'[\x00-\x1f]'));

  // A provider, a project, a story and a task are short names; a longer one was not written by this window.
  static bool _validLabel(String value) => _validName(value) && value.length <= 200;

  static bool _validEnd(String value) => value.length <= 400 && !value.contains(RegExp(r'[\x00-\x1f]'));

  /// The most issues one planned task keeps.
  static const _mostIssues = 64;

  /// A role's name as a project gives it: free text shown as it is, so nothing in it may be a control, a line
  /// break or a character that turns the direction of the text around it.
  static bool _validRole(String value) =>
      value.trim().isNotEmpty &&
      value.runes.length <= 64 &&
      !value.contains(RegExp(r'[\x00-\x1f\x7f-\x9f\u061c\u200b-\u200f\u2028-\u202e\u2060-\u2069\ufeff]'));

  /// How a role ends, in the planner's word.
  static bool _validEndKind(String value) => RegExp(r'^[A-Z][A-Z_]{0,31}$').hasMatch(value);

  /// A result file's name as an order names it: a plain file name, never a path.
  static bool _validResultName(String value) => RegExp(r'^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$').hasMatch(value);

  void _readPlanningOffers(Map<String, Object?> stored) {
    _planningOffers.clear();
    if (stored['planningOffers'] case final List<dynamic> offers) {
      for (final value in offers) {
        if (value
            case {'machine': final String machine, 'container': final String container, 'offer': final String offer}
            when _validOffer(machine, container, offer)) {
          final named = [
            for (final key in ['provider', 'project', 'story', 'task']) value[key],
          ];
          final reportable = named.every((each) => each is String && _validLabel(each));
          final ended = value['ended'];
          final run = value['run'];
          final result = value['result'];
          final resultHanded = value['resultHanded'];
          final role = value['role'];
          final endKind = value['endKind'];
          final issues = value['issues'];
          _planningOffers[(machine, container)] = PlannedOffer(
            machine: machine,
            container: container,
            offer: offer,
            provider: reportable ? named[0] as String : null,
            project: reportable ? named[1] as String : null,
            story: reportable ? named[2] as String : null,
            task: reportable ? named[3] as String : null,
            startedReported: reportable && value['startedReported'] == true,
            listed: reportable && value['listed'] == true,
            ended: reportable && ended is String && _validEnd(ended) ? ended : null,
            run: reportable && run is String && _validLabel(run) ? run : null,
            landedReported: reportable && value['landedReported'] == true,
            result: reportable && result is String && _validResultName(result) ? result : null,
            resultHanded: reportable && resultHanded is String && _validEnd(resultHanded) ? resultHanded : null,
            role: reportable && role is String && _validRole(role) ? role : null,
            endKind: reportable && endKind is String && _validEndKind(endKind) ? endKind : null,
            issues:
                reportable &&
                    issues is List<dynamic> &&
                    issues.length <= _mostIssues &&
                    issues.every((issue) => issue is String && _validLabel(issue))
                ? List.unmodifiable(issues.cast<String>())
                : const [],
          );
        }
      }
    }
    _gone.clear();
    if (stored['planningGone'] case final List<dynamic> gone) {
      for (final value in gone) {
        if (value case {'project': final String project, 'task': final String task, 'machine': final String machine}
            when [project, task, machine].every(_validLabel)) {
          _gone[(project, task)] = machine;
        }
      }
      while (_gone.length > mostGone) {
        _gone.remove(_gone.keys.first);
      }
    }
    _handedOffers.clear();
    if (stored['planningOffersHanded'] case final List<dynamic> handed) {
      _handedOffers.addAll(handed.whereType<String>().where(_validLabel));
    }
    _pendingStarts.clear();
    if (stored['planningStartsPending'] case final List<dynamic> pending) {
      for (final value in pending) {
        if (value case {
          'offer': final String offer,
          'machine': final String machine,
          'provider': final String provider,
          'project': final String project,
          'story': final String story,
        }) {
          final kept = PendingStart(
            offer: offer,
            machine: machine,
            provider: provider,
            project: project,
            story: story,
            discussion: value['discussion'] == true,
            result: switch (value['result']) {
              final String result when _validResultName(result) => result,
              _ => null,
            },
            role: switch (value['role']) {
              final String role when _validRole(role) => role,
              _ => null,
            },
            endKind: switch (value['endKind']) {
              final String endKind when _validEndKind(endKind) => endKind,
              _ => null,
            },
            issues: switch (value['issues']) {
              final List<dynamic> issues
                  when issues.length <= _mostIssues && issues.every((each) => each is String && _validLabel(each)) =>
                List.unmodifiable(issues.cast<String>()),
              _ => const [],
            },
          );
          if (_handedOffers.contains(offer) && _validPending(kept)) _pendingStarts[offer] = kept;
        }
      }
    }
    _refusedStarts.clear();
    if (stored['planningStartsRefused'] case final List<dynamic> refused) {
      for (final value in refused) {
        if (value
            case {
              'offer': final String offer,
              'machine': final String machine,
              'provider': final String provider,
              'project': final String project,
              'story': final String story,
              'task': final String task,
              'name': final String name,
              'parameters': final Map<String, dynamic> parameters,
              'detail': final String detail,
            }
            when parameters.values.every((each) => each is String)) {
          final kept = RefusedStart(
            offer: offer,
            machine: machine,
            provider: provider,
            project: project,
            story: story,
            task: task,
            name: name,
            parameters: Map.unmodifiable(parameters.cast<String, String>()),
            detail: detail,
          );
          if (_handedOffers.contains(offer) && _validRefused(kept)) _refusedStarts[offer] = kept;
        }
      }
    }
  }

  Map<String, Object?> get _storedPlanningOffers => {
    'planningOffers': [
      for (final kept in _planningOffers.values)
        {
          'machine': kept.machine,
          'container': kept.container,
          'offer': kept.offer,
          if (kept.reportable) ...{
            'provider': kept.provider,
            'project': kept.project,
            'story': kept.story,
            'task': kept.task,
            'startedReported': kept.startedReported,
            if (kept.listed) 'listed': true,
            'ended': ?kept.ended,
            'run': ?kept.run,
            if (kept.landedReported) 'landedReported': true,
            'result': ?kept.result,
            'resultHanded': ?kept.resultHanded,
            'role': ?kept.role,
            'endKind': ?kept.endKind,
            if (kept.issues.isNotEmpty) 'issues': kept.issues,
          },
        },
    ],
    'planningGone': [
      for (final MapEntry(key: (project, task), value: machine) in _gone.entries)
        {'project': project, 'task': task, 'machine': machine},
    ],
    'planningOffersHanded': _handedOffers.toList(),
    'planningStartsPending': [
      for (final pending in _pendingStarts.values)
        {
          'offer': pending.offer,
          'machine': pending.machine,
          'provider': pending.provider,
          'project': pending.project,
          'story': pending.story,
          'discussion': pending.discussion,
          'result': ?pending.result,
          'role': ?pending.role,
          'endKind': ?pending.endKind,
          if (pending.issues.isNotEmpty) 'issues': pending.issues,
        },
    ],
    'planningStartsRefused': [
      for (final refused in _refusedStarts.values)
        {
          'offer': refused.offer,
          'machine': refused.machine,
          'provider': refused.provider,
          'project': refused.project,
          'story': refused.story,
          'task': refused.task,
          'name': refused.name,
          'parameters': refused.parameters,
          'detail': refused.detail,
        },
    ],
  };
}

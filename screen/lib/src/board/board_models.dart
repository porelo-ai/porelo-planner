/// The tracker's records as the board shows them: states, stories, issues, their warnings and the whole board.
library;

import 'dart:convert';

import 'package:flutter/foundation.dart' show immutable;

import '../plans/run_models.dart';
import '../plans/work_reply.dart';
import '../shared/reading.dart';
import 'move_models.dart';

/// The line the planner ends a story's body with when it made the story from issues that stand: a hidden mark of the
/// request, which the screen, rendering no HTML, would show as text.
final _marker = RegExp(r'\n*^[ \t]*<!-- porelo-planner story from issues [0-9a-f]{64} -->[ \t]*$\n?', multiLine: true);

/// [text] without the planner's marker line; a comment a person wrote stays.
String _withoutMarker(String text) => text.replaceAll(_marker, '\n');

/// What the store could not read in a story or an issue it still shows: an open [kind] and one sentence saying what
/// is wrong.
@immutable
class BoardWarning {
  /// Takes a warning's parts.
  const BoardWarning(this.kind, this.text, {this.holds = false, bool? holdsChange, this.correction})
    : holdsChange = holdsChange ?? holds;

  /// Reads one warning; a field that is no text reads as empty, a hold that is not true as none, and a correction the
  /// window cannot read as none offered.
  BoardWarning.from(Map<String, dynamic> map)
    : kind = readText(map, 'kind'),
      text = readText(map, 'text'),
      holds = map['holds'] == true,
      holdsChange = map['holdsChange'] == true,
      correction = OfferedCorrection.read(map['correction']);

  /// The kind of an id that names another item too, whose own page no read by that id finds.
  static const idTwice = 'IdTwice';

  /// The kind of an item read only as far as one page of the tracker carries.
  static const pastOnePage = 'PastOnePage';

  /// The kind of a text without the sections the planner reads, which the person repairs where the item is kept.
  static const bodyNotSectioned = 'BodyNotSectioned';

  /// The one change the store offers to set it right, or null when it offers none.
  final OfferedCorrection? correction;

  /// The planner's name of what is wrong, such as StateOutsideWorkflow; one the window does not know is shown as any.
  final String kind;

  /// The sentence the person reads, empty when unsaid.
  final String text;

  /// Whether the planner holds back work on the item for it.
  final bool holds;

  /// Whether the planner holds the item's edits and moves for it, but a move out of a state the workflow does not
  /// have; a warning that holds work alone, such as a close on the tracker under an open state, leaves them.
  final bool holdsChange;

  /// The kind of an issue its tracker has closed while its state is an open one.
  static const closedUnderOpenState = 'ClosedUnderOpenState';

  /// The kind of an issue its tracker has open while its state is a closed one.
  static const openUnderClosedState = 'OpenUnderClosedState';

  /// Whether one of [warnings] holds work on its item.
  static bool holding(List<BoardWarning> warnings) => warnings.any((warning) => warning.holds);

  /// Whether one of [warnings] holds its item's edits and moves.
  static bool holdingChange(List<BoardWarning> warnings) => warnings.any((warning) => warning.holdsChange);

  /// Whether one of [warnings] says its item's tracker disagrees with the state it shows, which a move into the state
  /// it shows sets right by closing or reopening it.
  static bool repairable(List<BoardWarning> warnings) =>
      warnings.any((warning) => warning.kind == closedUnderOpenState || warning.kind == openUnderClosedState);

  /// Whether one of [warnings] says the item's id names another item too.
  static bool namesTwice(List<BoardWarning> warnings) => warnings.any((warning) => warning.kind == idTwice);

  /// The kinds that say an item is shown without some of the issues it names.
  static const _leaveOutIssues = {'IssueOutsideProject', 'AlsoNeedsNotOnBoard', pastOnePage, 'BodyTooLong'};

  /// Whether one of [warnings] says its story is shown without some of the issues it names.
  static bool leavingOutIssues(List<BoardWarning> warnings) =>
      warnings.any((warning) => _leaveOutIssues.contains(warning.kind));

  /// The warnings of an item, none when the planner named none, as an older one does.
  static List<BoardWarning> read(Object? value) => [
    for (final warning in readRecords(value, BoardWarning.from))
      if (warning.kind.isNotEmpty || warning.text.isNotEmpty) warning,
  ];
}

/// The one change a store offers to set a warning right, which the person picks among its [choices] and confirms.
@immutable
class OfferedCorrection {
  /// Takes a correction's parts.
  const OfferedCorrection(this.kind, this.choices);

  /// Reads a warning's correction; null for none and for one the window cannot read, which it then offers as none.
  static OfferedCorrection? read(Object? value) {
    if (value is! Map<String, dynamic>) return null;
    final kind = value['kind'];
    final choices = value['choices'];
    if (kind is! String || !_kind.hasMatch(kind) || choices is! List) return null;
    // A Labels alone offers no choice; any other kind without one could never be picked.
    if ((choices.isEmpty && kind != labels) || choices.length > mostChoices) return null;
    final read = <String>[];
    for (final choice in choices) {
      if (choice is! String || !_choice.hasMatch(choice) || read.contains(choice)) return null;
      read.add(choice);
    }
    return OfferedCorrection(kind, List.unmodifiable(read));
  }

  static final _kind = RegExp(r'^[A-Z][A-Za-z]{0,63}$');

  /// A choice as the planner takes it back: a state's or a priority's name.
  static final _choice = RegExp(r'^[A-Za-z][A-Za-z0-9 _-]{0,63}$');

  /// The most choices the window reads of one correction.
  static const mostChoices = 64;

  /// An issue moved into the state picked, previewed and saved as any move of it.
  static const move = 'Move';

  /// A story's priority set to the one picked, previewed and saved as a correction.
  static const priority = 'Priority';

  /// A repository's labels brought to the topic labels, previewed and saved as a correction; it offers no choice.
  static const labels = 'Labels';

  /// An open name of the change; the window offers only those it knows.
  final String kind;

  /// The values the person picks from, in the planner's order.
  final List<String> choices;

  /// Whether the window knows how to offer it.
  bool get known => kind == move || kind == priority || kind == labels;
}

/// Whether [name] is a label's name as a forge keeps it: 1 to 50 characters, none a control, format, bidi or
/// zero-width character, a soft hyphen, a combining grapheme joiner, the Mongolian vowel separator or a tag character.
bool planningLabelName(String name) => name.isNotEmpty && name.runes.length <= 50 && !name.contains(_notInLabelName);

final _notInLabelName = RegExp(
  r'[\x00-\x1f\x7f-\x9f\xad\u034f\u061c\u180e\u200b-\u200f\u202a-\u202e\u2060-\u2064\u2066-\u206f\ufeff\u2028\u2029\u{e0000}-\u{e007f}]',
  unicode: true,
);

/// What is wrong in one of the project's repositories itself, rather than in a story or an issue: for
/// [topicLabels], the topic labels it lacks or carries otherwise, and GitHub's defaults it still carries. It holds
/// back no item and no work.
@immutable
class RepositoryWarning {
  /// Takes a warning's parts.
  const RepositoryWarning(
    this.repository,
    this.kind, {
    this.missing = const [],
    this.defaults = const [],
    this.differing = const [],
    this.correction,
  });

  /// Reads one warning; null for one the window cannot read: a repository or kind that is no name, a label list
  /// that is no list of label names, names one twice or is longer than its bound.
  static RepositoryWarning? read(Object? value) {
    if (value is! Map<String, dynamic>) return null;
    final repository = value['repository'];
    final kind = value['kind'];
    if (repository is! String || !_repository.hasMatch(repository) || repository.contains('..')) return null;
    if (kind is! String || !_kind.hasMatch(kind)) return null;
    final missing = _labels(value['missing'], mostTopicLabels);
    final defaults = _labels(value['defaults'], mostDefaultLabels);
    final differing = _labels(value['differing'], mostTopicLabels);
    if (missing == null || defaults == null || differing == null) return null;
    return RepositoryWarning(
      repository,
      kind,
      missing: missing,
      defaults: defaults,
      differing: differing,
      correction: OfferedCorrection.read(value['correction']),
    );
  }

  /// The warnings a whole board names; one the window cannot read is left out, and a list longer than
  /// [mostWarnings] is read as none, since it is no list the planner sends.
  static List<RepositoryWarning> readAll(Object? value) {
    if (value is! List || value.length > mostWarnings) return const [];
    return List.unmodifiable([for (final each in value) ?read(each)]);
  }

  static List<String>? _labels(Object? value, int most) {
    if (value is! List || value.length > most) return null;
    final read = <String>[];
    for (final label in value) {
      if (label is! String || !planningLabelName(label) || read.contains(label)) return null;
      read.add(label);
    }
    return List.unmodifiable(read);
  }

  static final _repository = RegExp(r'^[a-z0-9][a-z0-9._-]{0,99}$');
  static final _kind = RegExp(r'^[A-Z][A-Za-z]{0,63}$');

  /// The kind of a repository whose labels differ from the topic labels.
  static const topicLabels = 'TopicLabels';

  /// The most warnings the window reads of one board.
  static const mostWarnings = 100;

  /// How many labels the planner sets, topics and platforms, the most a list of them holds.
  static const mostTopicLabels = 9;

  /// How many default labels GitHub gives a repository, the most a list of them holds.
  static const mostDefaultLabels = 8;

  /// The repository's name.
  final String repository;

  /// The planner's name of what is wrong; one the window does not know is shown with its repository alone.
  final String kind;

  /// The topic labels the repository lacks.
  final List<String> missing;

  /// GitHub's default labels the repository still carries.
  final List<String> defaults;

  /// The topic labels the repository carries with another color or description.
  final List<String> differing;

  /// The change the store offers to set it right, or null when it offers none.
  final OfferedCorrection? correction;

  /// What is wrong, in the screen's words.
  String get words {
    if (kind != topicLabels) return kind;
    return [
      'Its labels differ from the topic labels',
      if (missing.isNotEmpty) 'it lacks ${missing.join(', ')}',
      if (defaults.isNotEmpty) "it still carries GitHub's ${defaults.join(', ')}",
      if (differing.isNotEmpty)
        '${differing.join(', ')} ${differing.length == 1 ? 'has' : 'have'} another color or description',
    ].join('; ');
  }
}

/// One call a repository's Labels correction makes on its forge, as its preview names it.
@immutable
class LabelCall {
  /// Takes a call's parts; a [delete] has no color and no description.
  const LabelCall(this.action, this.label, {this.color, this.description});

  /// Reads one call; null for one the window cannot read.
  static LabelCall? read(Object? value) {
    if (value is! Map<String, dynamic>) return null;
    final action = value['action'];
    final label = value['label'];
    final color = value['color'];
    final description = value['description'];
    if (action is! String || !actions.contains(action) || label is! String || !planningLabelName(label)) {
      return null;
    }
    if (action == delete) return color == null && description == null ? LabelCall(action, label) : null;
    if (color is! String || !_color.hasMatch(color) || description is! String || description.runes.length > 100) {
      return null;
    }
    return LabelCall(action, label, color: color, description: description);
  }

  /// Reads a preview's calls; null when one of them cannot be read or there are more than [mostCalls], so a
  /// correction is never confirmed over calls the person was not shown.
  static List<LabelCall>? readAll(Object? value) {
    if (value is! List || value.length > mostCalls) return null;
    final read = <LabelCall>[];
    for (final each in value) {
      final call = LabelCall.read(each);
      if (call == null) return null;
      read.add(call);
    }
    return List.unmodifiable(read);
  }

  static final _color = RegExp(r'^[0-9a-f]{6}$');

  /// A default label deleted.
  static const delete = 'Delete';

  /// A missing topic label created.
  static const create = 'Create';

  /// A topic label's color and description set to the topic labels'.
  static const update = 'Update';

  /// Every action the window reads.
  static const actions = {delete, create, update};

  /// The most calls one correction makes: every default deleted and every topic label created or updated.
  static const mostCalls = RepositoryWarning.mostDefaultLabels + RepositoryWarning.mostTopicLabels;

  /// What the call does.
  final String action;

  /// The label it names.
  final String label;

  /// The color and the description it writes, null for a [delete].
  final String? color, description;

  /// The call in the screen's words.
  String get words => switch (action) {
    delete => 'Delete the label $label, which takes it off every issue that carries it',
    create => 'Create the label $label, color $color: $description',
    _ => 'Set the label $label to color $color: $description',
  };
}

/// One state, with the machine's kind preserved even when unknown.
class BoardState {
  /// Reads the configured state and preserves unknown kinds for display.
  BoardState.from(Map<String, dynamic> map)
    : name = readText(map, 'name'),
      kind = readText(map, 'kind'),
      measured = map['measured'] == true,
      box = map['box'] is String && (map['box'] as String).trim().isNotEmpty ? map['box'] as String : null;

  /// The name reported by the daemon.
  final String name;

  /// The kind reported by the daemon.
  final String kind;

  /// Whether finished work waits in it for the person's review, as the project's workflow marks it.
  bool get review => kind == 'REVIEW';

  /// Whether an open item waits in it for a person, the state that waits for review included: no run works there, and
  /// a person's move may enter it.
  bool get waits => kind == 'WAITING' || review;

  /// Whether moving an issue into it needs a stage record; the planner derives an open story's state from these.
  final bool measured;

  /// The label of the box at the top of its phase's column a story is dropped on to enter it; null for none.
  final String? box;
}

/// A configured column and the names of its states.
class BoardPhase {
  /// Reads a phase in its reported order.
  BoardPhase.from(Map<String, dynamic> map) : name = readText(map, 'name'), states = readStrings(map['states']);

  /// The column's name.
  final String name;

  /// Its states, in order.
  final List<String> states;
}

/// Who works an issue: an agent through the tasks the planner starts, or a person by hand.
enum IssueWorker {
  /// An agent, through the tasks the planner starts.
  agent('AGENT'),

  /// A person, by hand.
  manual('MANUAL');

  const IssueWorker(this.wire);

  /// The planner's name for it.
  final String wire;

  /// The worker the planner names, or null for anything else.
  static IssueWorker? read(Object? value) => values.where((worker) => worker.wire == value).firstOrNull;
}

/// One issue on the board, with or without a story.
class BoardIssue {
  /// Applies destinations explicitly confirmed by the save answer.
  BoardIssue.withState(BoardIssue source, this.state)
    : id = source.id,
      version = source.version,
      repository = source.repository,
      title = source.title,
      size = source.size,
      blockedBy = source.blockedBy,
      blockedByReported = source.blockedByReported,
      waitsOn = source.waitsOn,
      waitsOnReported = source.waitsOnReported,
      link = source.link,
      parent = source.parent,
      rounds = source.rounds,
      roundsMost = source.roundsMost,
      readingStopped = source.readingStopped,
      atWork = source.atWork,
      needsYou = source.needsYou,
      noRunHere = source.noRunHere,
      attention = source.attention,
      worker = source.worker,
      workerMalformed = source.workerMalformed,
      findings = source.findings,
      whatMustBeTrue = source.whatMustBeTrue,
      subAgents = source.subAgents,
      warnings = source.warnings,
      labels = source.labels,
      priority = source.priority,
      // A moved issue's minutes are the planner's to say again, on the board read after the save.
      minutesLeft = state == source.state ? source.minutesLeft : null;

  /// Reads fields leniently.
  BoardIssue.from(Map<String, dynamic> map)
    : id = readText(map, 'id'),
      version = readText(map, 'version'),
      repository = readText(map, 'repository'),
      title = readText(map, 'title'),
      state = readText(map, 'state'),
      size = readText(map, 'size'),
      blockedBy = readStrings(map['blockedBy']),
      blockedByReported = stringsReported(map['blockedBy']),
      waitsOn = readRecords(map['waitsOn'], ItemWait.from),
      waitsOnReported = mapsReported(map['waitsOn']),
      link = readText(map, 'link'),
      parent = map['parent'] is String && (map['parent'] as String).isNotEmpty ? map['parent'] as String : null,
      rounds = validRound(map['rounds']) ? map['rounds'] as int : null,
      roundsMost = validRound(map['roundsMost'], minimum: 1) ? map['roundsMost'] as int : null,
      readingStopped = map['readingStopped'] is bool ? map['readingStopped'] as bool : null,
      atWork = map['atWork'] is bool ? map['atWork'] as bool : null,
      needsYou = map['needsYou'] is bool ? map['needsYou'] as bool : null,
      noRunHere = map['noRunHere'] == true,
      attention = map['attention'] is String ? map['attention'] as String : '',
      worker = IssueWorker.read(map['worker']),
      workerMalformed = map.containsKey('worker') && IssueWorker.read(map['worker']) == null,
      findings = readRecords(map['findings'], RunFinding.from),
      whatMustBeTrue = map['whatMustBeTrue'] is String ? map['whatMustBeTrue'] as String : null,
      subAgents = map['subAgents'] is List ? readRecords(map['subAgents'], RunWorker.from) : null,
      warnings = BoardWarning.read(map['warnings']),
      labels = readStrings(map['labels']),
      priority = map['priority'] is String && (map['priority'] as String).isNotEmpty ? map['priority'] as String : null,
      minutesLeft = readMinutes(map['minutesLeft']);

  /// The issue's identifier.
  final String id;

  /// Its repository.
  final String repository;

  /// Its title.
  final String title;

  /// Its reported state.
  final String state;

  /// Its size, empty when unsaid.
  final String size;

  /// The version it stands at, which a write that changes it sends back as seen; empty when unsaid.
  final String version;

  /// The identifiers blocking it.
  final List<String> blockedBy;

  /// Whether blockers were actually reported.
  final bool blockedByReported;

  /// The issues it waits on that the board does not hold, such as those of another repository.
  final List<ItemWait> waitsOn;

  /// Whether the planner said what it waits on; an older planner says nothing, which is not "nothing".
  final bool waitsOnReported;

  /// The waits that still hold it back: not known to be done.
  List<ItemWait> get waitsHolding => waitsOn.where((wait) => wait.done != true).toList();

  /// The atWork, needsYou reported by the daemon.
  final bool? atWork, needsYou;

  /// Whether an agent's issue stands in a working state with no run of the planner, so it is worked elsewhere.
  final bool noRunHere;

  /// Why the planner raised it, the run's reason; empty when unsaid and `NONE` when not raised.
  final String attention;

  /// Who works it, or null when the planner named no worker it describes.
  final IssueWorker? worker;

  /// Whether the planner named a worker that is neither `AGENT` nor `MANUAL`; an older planner names none at all.
  final bool workerMalformed;

  /// The findings reported by the daemon.
  final List<RunFinding> findings;

  /// The whatMustBeTrue reported by the daemon.
  final String? whatMustBeTrue;

  /// The subAgents reported by the daemon.
  final List<RunWorker>? subAgents;

  /// What the store could not read in it, which its row shows; none when the planner named none.
  final List<BoardWarning> warnings;

  /// Its labels on the tracker, the topic labels and any of the person's own, in the planner's order; none when the
  /// planner named none.
  final List<String> labels;

  /// Its reported priority; null when the planner named none.
  final String? priority;

  /// For an issue left to build, the minutes expected of it less those its work took so far; null when not left to
  /// build, when nothing gives an expectation, or when the planner did not say.
  final double? minutesLeft;

  /// Its web link.
  final String link;

  /// The issue it is a sub-issue of, or null for a head issue.
  final String? parent;

  /// Whether a person moves it by hand, into and through the working states too.
  bool get byHand => worker == IssueWorker.manual;

  /// The reading round as reported, or null when unsaid.
  final int? rounds;

  /// The machine's reading round limit, or null when unsaid.
  final int? roundsMost;

  /// Whether the machine stopped this issue in Reading, or null when unsaid.
  final bool? readingStopped;
}

/// One story, whose state is always the machine's answer.
class BoardStory {
  /// Applies destinations explicitly confirmed by the save answer.
  BoardStory.withMoves(BoardStory source, Map<String, String> moves, String? destination)
    : id = source.id,
      version = source.version,
      title = source.title,
      state = destination ?? source.state,
      // The day it was closed is known again only from the planner's read after a move of the story itself.
      closedAt = destination == null ? source.closedAt : null,
      priority = source.priority,
      // The least priority is the planner's, read anew after the save; a move of its issues may change it.
      leastPriority = source.leastPriority,
      size = source.size,
      description = source.description,
      descriptionFormat = source.descriptionFormat,
      issues = [for (final issue in source.issues) BoardIssue.withState(issue, moves[issue.id] ?? issue.state)],
      issuesReported = source.issuesReported,
      link = source.link,
      work = source.work,
      workReported = source.workReported,
      warnings = source.warnings,
      labels = source.labels;

  /// Reads fields leniently and preserves unknown priorities.
  BoardStory.from(Map<String, dynamic> map)
    : id = readText(map, 'id'),
      version = readText(map, 'version'),
      title = readText(map, 'title'),
      state = readText(map, 'state'),
      closedAt = map['closedAt'] is String ? DateTime.tryParse(map['closedAt'] as String) : null,
      priority = map['priority'] is String ? map['priority'] as String : null,
      leastPriority = map['leastPriority'] is String ? map['leastPriority'] as String : null,
      size = readText(map, 'size'),
      description = _withoutMarker(readText(map, 'description')),
      descriptionFormat = readText(map, 'descriptionFormat'),
      issues = readRecords(map['issues'], BoardIssue.from),
      issuesReported = mapsReported(map['issues']),
      link = readText(map, 'link'),
      work = map['work'] is Map<String, dynamic> ? StoryRun.from(map['work'] as Map<String, dynamic>) : null,
      workReported = map.containsKey('work'),
      warnings = BoardWarning.read(map['warnings']),
      labels = readStrings(map['labels']);

  /// Its identifier.
  final String id;

  /// The version it stands at, which a write that changes it sends back as seen; empty when unsaid.
  final String version;

  /// Its title.
  final String title;

  /// Its reported state.
  final String state;

  /// When it was closed as Finished, the day its test passed; null while it is open, rejected or unsaid.
  final DateTime? closedAt;

  /// Its reported priority, empty when unsaid.
  final String? priority;

  /// The lowest priority it may be set to, the highest of its open issues before review as the planner judges it;
  /// null when none of them has one or when unsaid.
  final String? leastPriority;

  /// Its reported size, empty when unsaid or when it has none.
  final String size;

  /// Full story text from GetStory.
  final String description;

  /// The format the store wrote [description] in, such as MARKDOWN; empty when unsaid, which reads as plain text.
  final String descriptionFormat;

  /// Its issues, empty when unsaid.
  final List<BoardIssue> issues;

  /// Whether the daemon actually sent an issue list.
  final bool issuesReported;

  /// Whether [issues] holds every issue the story names: reported, none left out as a warning of the story tells or
  /// read in part only, and none under an id that names another issue too.
  bool get issuesWhole {
    if (!issuesReported || BoardWarning.leavingOutIssues(warnings)) return false;
    final ids = {for (final issue in issues) issue.id};
    return !issues.any(
      // A sub-issue below another of them is no issue the story names itself.
      (issue) =>
          !ids.contains(issue.parent) &&
          issue.warnings.any((each) => each.kind == BoardWarning.idTwice || each.kind == BoardWarning.pastOnePage),
    );
  }

  /// Its web link.
  final String link;

  /// Whether the watch supplied work status, including an explicitly absent work record.
  final bool workReported;

  /// What the store could not read in it, which its card shows; none when the planner named none.
  final List<BoardWarning> warnings;

  /// Its labels on the tracker, the topic labels and any of the person's own, in the planner's order; none when the
  /// planner named none.
  final List<String> labels;

  /// Whether the watch supplied the ended outcome, including an explicitly cleared outcome.
  bool get endedReported => workReported;

  /// Its work, when reported.
  /// The work record returned by the daemon.
  final StoryRun? work;

  /// Why the story stopped before reaching its done state.
  /// The first recorded outcome requiring attention, if any.
  WorkEnded? get ended => work?.ended;

  /// The issues a move of this story to [to] closes with it, as the planner carries them: none for a reopen, those in
  /// the review state for the first closed state, and every open one for a later closed state; an issue held back
  /// by a warning, its own or a parent's among the story's, is never carried. Null when its issues are not all known
  /// in the workflow.
  List<BoardIssue>? closedIssues(List<BoardState> states, String to) {
    int place(BoardIssue issue) => states.indexWhere((state) => state.name == issue.state);
    if (!issuesReported || issues.any((issue) => place(issue) < 0)) return null;
    if (!states.any((state) => state.name == to && state.kind == 'CLOSED')) return const [];
    if (_completes(states, to)) {
      return [
        for (final issue in issues)
          if (states[place(issue)].review && !_held(issue)) issue,
      ];
    }
    return [
      for (final issue in issues)
        if (states[place(issue)].kind != 'CLOSED' && !_held(issue)) issue,
    ];
  }

  /// Whether a warning holds [issue] back, its own or one of a parent the story holds too, as the planner leaves such
  /// an issue to its own move.
  bool _held(BoardIssue issue) {
    final seen = <String>{};
    BoardIssue? at = issue;
    while (at != null && seen.add(at.id)) {
      if (BoardWarning.holdingChange(at.warnings)) return true;
      final parent = at.parent;
      at = parent == null ? null : issues.where((other) => other.id == parent).firstOrNull;
    }
    return false;
  }

  /// Whether [to] completes the work: the workflow's first closed state, whatever a later one is named.
  static bool _completes(List<BoardState> states, String to) =>
      states.where((state) => state.kind == 'CLOSED').firstOrNull?.name == to;

  /// The issues that are part of the story's work: every one but those rejected, which nobody builds.
  List<BoardIssue> get workIssues => [
    for (final issue in issues)
      if (issue.state != 'Rejected') issue,
  ];

  /// The number of issues rejected, which the card counts beside the story's other issues.
  int get rejectedIssues => issues.length - workIssues.length;

  /// The number of [workIssues] in Review or Finished, when the list and every issue state were reported.
  int? get completedIssues => issuesReported && issues.every((issue) => issue.state.isNotEmpty)
      ? issues.where((issue) => issue.state == 'Review' || issue.state == 'Finished').length
      : null;
}

/// An open issue of one of the project's repositories that is no item of the project, as one made by hand on the
/// tracker is; the screen only shows it.
class UnlistedIssue {
  /// Reads the fields the planner reports.
  UnlistedIssue.from(Map<String, dynamic> map)
    : id = readText(map, 'id'),
      version = readText(map, 'version'),
      repository = readText(map, 'repository'),
      title = readText(map, 'title'),
      story = readText(map, 'kind') == 'story',
      link = readText(map, 'link'),
      author = readText(map, 'author'),
      authorAssociation = readText(map, 'authorAssociation');

  /// Its tracker reference, `<repository>#<number>`.
  final String id;

  /// The version it stands at, which its add sends back as seen; empty when unsaid.
  final String version;

  /// Its repository.
  final String repository;

  /// Its title, the tracker's text, shown as plain text.
  final String title;

  /// Whether the planner names it a story; any other kind reads as an issue.
  final bool story;

  /// Its web link; empty when none was reported.
  final String link;

  /// The login of the account that opened it, shown as plain text; empty when the planner named none.
  final String author;

  /// How that account stands to the issue's repository, as the tracker names it, shown as plain text; empty when the
  /// planner named none.
  final String authorAssociation;
}

/// One breach of the stories' rules a whole board names: shown to the person, never holding a move back.
class RuleBreach {
  /// Reads the fields the planner reports.
  RuleBreach.from(Map<String, dynamic> map)
    : item = readText(map, 'item'),
      rule = readText(map, 'rule'),
      words = readText(map, 'words');

  /// The story's or the issue's id.
  final String item;

  /// The rule broken, as the planner names it.
  final String rule;

  /// The breach in the planner's words.
  final String words;
}

/// The longest directory the planner takes, in bytes of UTF-8.
const planningDirectoryMostBytes = 4095;

/// The planner's words for a path longer than [planningDirectoryMostBytes].
const planningDirectoryTooLong = 'The path is longer than 4095 bytes in UTF-8.';

/// The planner's words for a path outside its rule otherwise.
const planningDirectoryNotNormal = 'The path is not an absolute path in normal form.';

/// Whether [path] is a directory as the planner takes one; see [planningDirectoryFault].
bool planningDirectory(String path) => planningDirectoryFault(path) == null;

/// Why [path] is no directory the planner takes, in the planner's own words, or null when it is one: an absolute path
/// in normal form of at most 4095 bytes in UTF-8, with no `.` or `..` segment, no empty segment and no trailing
/// separator but the root's; no control character (C0, C1), line or paragraph separator, bidirectional control or
/// unpaired surrogate; no white space at either end, which is refused, never trimmed. It starts with `/`.
String? planningDirectoryFault(String path) {
  if (utf8.encode(path).length > planningDirectoryMostBytes) return planningDirectoryTooLong;
  if (path.isEmpty || path.runes.any(_unplain) || _blank(path.runes.first) || _blank(path.runes.last)) {
    return planningDirectoryNotNormal;
  }
  if (!path.startsWith('/')) return planningDirectoryNotNormal;
  final rest = path.substring(1);
  if (rest.isEmpty) return null;
  final normal = rest.split('/').every((step) => step.isNotEmpty && step != '.' && step != '..');
  return normal ? null : planningDirectoryNotNormal;
}

bool _unplain(int c) =>
    c < 0x20 ||
    (c >= 0x7f && c <= 0x9f) ||
    c == 0x2028 ||
    c == 0x2029 ||
    (c >= 0x202a && c <= 0x202e) ||
    (c >= 0x2066 && c <= 0x2069) ||
    // An unpaired surrogate is answered as its own rune.
    (c >= 0xd800 && c <= 0xdfff);

bool _blank(int c) =>
    c == 0x20 ||
    (c >= 0x09 && c <= 0x0d) ||
    c == 0x85 ||
    c == 0xa0 ||
    c == 0x1680 ||
    (c >= 0x2000 && c <= 0x200a) ||
    c == 0x2028 ||
    c == 0x2029 ||
    c == 0x202f ||
    c == 0x205f ||
    c == 0x3000;

/// What keeps a project's stories and issues, as the planner names it.
enum TrackerKind {
  /// GitHub's tracker.
  github,

  /// A directory of this computer, which the person may choose.
  local,
}

/// Where the planner keeps a project's stories and issues: GitHub's tracker or a directory of this computer the person
/// may choose.
@immutable
class BoardTracker {
  /// Kept by GitHub's tracker.
  const BoardTracker.github() : kind = TrackerKind.github, items = null, defaultItems = null;

  /// Kept in [items], a directory of this computer, beside the project's [defaultItems].
  const BoardTracker.local(String this.items, String this.defaultItems) : kind = TrackerKind.local;

  /// Reads the planner's `tracker`; null where it is absent or malformed: an unknown kind, a directory beside a kind
  /// that keeps none, or a local one without both directories as [planningDirectory] takes them.
  static BoardTracker? from(Object? json) {
    if (json is! Map<String, dynamic>) return null;
    return switch ((json['kind'], json['items'], json['default'])) {
      ('github', null, null) => const BoardTracker.github(),
      ('local', final String items, final String standard)
          when planningDirectory(items) && planningDirectory(standard) =>
        BoardTracker.local(items, standard),
      _ => null,
    };
  }

  /// What keeps them.
  final TrackerKind kind;

  /// The directory the planner uses for a local project, its default included; null for every other kind.
  final String? items;

  /// The local project's default directory, which a choice of null goes back to; null for every other kind.
  final String? defaultItems;

  /// Whether a local project keeps another directory than its default, so going back to the default means something.
  bool get awayFromDefault => local && items != defaultItems;

  /// Whether the planner keeps them in a directory of this computer.
  bool get local => kind == TrackerKind.local;

  @override
  bool operator ==(Object other) =>
      other is BoardTracker && other.kind == kind && other.items == items && other.defaultItems == defaultItems;

  @override
  int get hashCode => Object.hash(kind, items, defaultItems);

  @override
  String toString() => local ? 'BoardTracker.local($items, $defaultItems)' : 'BoardTracker.${kind.name}()';
}

/// What the planner says of this computer's installation.
enum InstallationKind {
  /// The Matrix homeserver is installed; the planner makes plans.
  ready,

  /// The Matrix homeserver is not installed, or not completely; a story's tasks run without a plan.
  homeserverMissing,

  /// Cannot be read now; the planner makes no plan write.
  unreadable,
}

/// Whether this computer has what plans need, as the planner reads it from Porelo.
@immutable
class MachineInstallation {
  /// An installation with the Matrix homeserver, which makes plans.
  const MachineInstallation.ready() : kind = InstallationKind.ready, reason = '';

  /// An installation without the Matrix homeserver.
  const MachineInstallation.homeserverMissing() : kind = InstallationKind.homeserverMissing, reason = '';

  /// An installation that cannot be read, for [reason].
  const MachineInstallation.unreadable(this.reason) : kind = InstallationKind.unreadable;

  /// Reads the planner's `installation`; null where it is absent, so that a read that names none leaves the one named
  /// before standing; a kind the screen does not know hides no plan.
  static MachineInstallation? from(Object? json) {
    if (json is! Map<String, dynamic>) return null;
    return switch (json['kind']) {
      'HOMESERVER_MISSING' => const MachineInstallation.homeserverMissing(),
      'UNREADABLE' => MachineInstallation.unreadable(readText(json, 'reason')),
      _ => const MachineInstallation.ready(),
    };
  }

  /// Which it is.
  final InstallationKind kind;

  /// Under an unreadable installation, why it cannot be read; empty otherwise.
  final String reason;

  /// Whether plans need the Matrix homeserver this computer lacks.
  bool get plansNeedHomeserver => kind == InstallationKind.homeserverMissing;

  @override
  bool operator ==(Object other) => other is MachineInstallation && other.kind == kind && other.reason == reason;

  @override
  int get hashCode => Object.hash(kind, reason);

  @override
  String toString() => 'MachineInstallation.${kind.name}($reason)';
}

/// A workflow or a whole board reply; absent fields stay empty.
/// How fresh the planner says its board is: when the tracker last confirmed it, and why its last look failed.
class BoardFreshness {
  /// No word of the planner: a planner that does not say it, or a story list read.
  const BoardFreshness.unreported() : confirmedAt = null, failure = null, reported = false;

  /// Reads the board's `confirmedAt` and `lookFailure`; a board that carries neither key said nothing.
  BoardFreshness.from(Map<String, dynamic> map)
    : confirmedAt = _confirmedAt(map),
      failure = map['lookFailure'] is Map<String, dynamic>
          ? LookFailure.from(map['lookFailure'] as Map<String, dynamic>)
          : null,
      // A garbled time says nothing, rather than that the board is unconfirmed.
      reported =
          (map.containsKey('confirmedAt') && (map['confirmedAt'] == null || _confirmedAt(map) != null)) ||
          map['lookFailure'] is Map<String, dynamic>;

  static DateTime? _confirmedAt(Map<String, dynamic> map) =>
      map['confirmedAt'] is String ? DateTime.tryParse(map['confirmedAt'] as String)?.toUtc() : null;

  /// When the tracker last confirmed the board; null while the source has not confirmed it.
  final DateTime? confirmedAt;

  /// Why the planner's last look at the tracker failed, while the board stands as held; null after a look that worked.
  final LookFailure? failure;

  /// Whether the planner said either, as a whole board does.
  final bool reported;
}

/// Why the planner's last look at its tracker failed; the board stays as it was held.
class LookFailure {
  /// Reads one from the board's `lookFailure`.
  LookFailure.from(Map<String, dynamic> map)
    : kind = map['kind'] is String ? map['kind'] as String : '',
      message = map['message'] is String ? map['message'] as String : '',
      retryAt = map['retryAt'] is String ? DateTime.tryParse(map['retryAt'] as String)?.toUtc() : null;

  /// `RateLimited`, `Unreachable` or `Refused`; another word is shown as a refusal.
  final String kind;

  /// The tracker's own words.
  final String message;

  /// When the planner asks again, for a rate limit; null when it did not say.
  final DateTime? retryAt;
}

class BoardSnapshot {
  /// Applies destinations explicitly confirmed by the save answer.
  BoardSnapshot.saved(BoardSnapshot source, this.revision, Map<String, String> moves, Map<String, String> destinations)
    : states = source.states,
      phases = source.phases,
      tracker = source.tracker,
      installation = source.installation,
      work = source.work,
      faults = source.faults,
      vaultLocked = source.vaultLocked,
      vaultLockedReported = source.vaultLockedReported,
      freshness = source.freshness,
      unlisted = source.unlisted,
      unlistedReported = source.unlistedReported,
      repositories = source.repositories,
      repositoriesReported = source.repositoriesReported,
      repositoryWarnings = source.repositoryWarnings,
      repositoryWarningsReported = source.repositoryWarningsReported,
      pendingSaves = source.pendingSaves,
      pendingSavesReported = source.pendingSavesReported,
      // A save may mend or break a rule; none is shown until the next whole board names them anew.
      rules = const [],
      rulesReported = false,
      reasons = source.reasons,
      statesReported = source.statesReported,
      phasesReported = source.phasesReported,
      storiesReported = source.storiesReported,
      stories = [for (final story in source.stories) BoardStory.withMoves(story, moves, destinations[story.id])],
      noStory = [for (final issue in source.noStory) BoardIssue.withState(issue, moves[issue.id] ?? issue.state)],
      noStoryReported = source.noStoryReported;

  /// Reads a snapshot without deriving story states.
  BoardSnapshot.from(Map<String, dynamic> map)
    : work = readRecords(map['work'], WorkRule.from),
      tracker = BoardTracker.from(map['tracker']),
      installation = MachineInstallation.from(map['installation']),
      faults = readStrings(map['faults']),
      vaultLocked = map['vaultLocked'] == true,
      // A whole board carries its stories and workflow even when the unlocked vault is omitted.
      vaultLockedReported = map['vaultLocked'] is bool || map['stories'] is List && map['states'] is List,
      freshness = BoardFreshness.from(map),
      unlisted = readRecords(map['unlisted'], UnlistedIssue.from),
      unlistedReported = map['unlisted'] is List || map['stories'] is List && map['states'] is List,
      pendingSaves = [
        for (final save in readRecords(map['pendingSaves'], PendingSave.from))
          if (save.id.isNotEmpty) save,
      ],
      pendingSavesReported = map['pendingSaves'] is List,
      rules = [
        for (final breach in readRecords(map['rules'], RuleBreach.from))
          if (breach.item.isNotEmpty && breach.words.isNotEmpty) breach,
      ],
      rulesReported = map['rules'] is List,
      reasons = map['reasons'] == true,
      repositories = readStrings(map['repositories']),
      repositoriesReported = stringsReported(map['repositories']),
      repositoryWarnings = RepositoryWarning.readAll(map['repositoryWarnings']),
      repositoryWarningsReported = map['repositoryWarnings'] is List,
      states = readRecords(map['states'], BoardState.from),
      phases = readRecords(map['phases'], BoardPhase.from),
      stories = readRecords(map['stories'], BoardStory.from),
      revision = readText(map, 'revision'),
      statesReported = mapsReported(map['states']),
      phasesReported = mapsReported(map['phases']),
      storiesReported = mapsReported(map['stories']),
      noStory = readRecords(map['noStory'], BoardIssue.from),
      noStoryReported = mapsReported(map['noStory']);

  /// Combines the separate workflow and story reads without deriving any states.
  BoardSnapshot.fromParts(BoardSnapshot workflow, BoardSnapshot board)
    : work = workflow.work,
      // A whole board names it; a story list leaves the workflow's standing.
      tracker = board.tracker ?? workflow.tracker,
      // A whole board names it; a story list leaves the workflow's standing.
      installation = board.installation ?? workflow.installation,
      faults = workflow.faults,
      // A whole board says it; a list read leaves the workflow's standing.
      vaultLocked = board.vaultLockedReported ? board.vaultLocked : workflow.vaultLocked,
      vaultLockedReported = board.vaultLockedReported || workflow.vaultLockedReported,
      // A whole board says it; a list read leaves the workflow's standing.
      freshness = board.freshness.reported ? board.freshness : workflow.freshness,
      // A whole board names them; a list read leaves the last whole board's standing.
      unlisted = board.unlistedReported ? board.unlisted : workflow.unlisted,
      unlistedReported = board.unlistedReported || workflow.unlistedReported,
      // A whole board names them; a list read leaves the last whole board's standing.
      pendingSaves = board.pendingSavesReported ? board.pendingSaves : workflow.pendingSaves,
      pendingSavesReported = board.pendingSavesReported || workflow.pendingSavesReported,
      repositories = board.repositoriesReported ? board.repositories : workflow.repositories,
      repositoriesReported = board.repositoriesReported || workflow.repositoriesReported,
      // Only a whole board names them; a story list leaves the last whole board's standing.
      repositoryWarnings = board.repositoryWarningsReported ? board.repositoryWarnings : workflow.repositoryWarnings,
      repositoryWarningsReported = board.repositoryWarningsReported || workflow.repositoryWarningsReported,
      // Only a whole board names the breaches; a story list read beside the workflow names none.
      rules = board.rules,
      rulesReported = board.rulesReported,
      // The workflow says whether its store keeps reasons; a story list does not.
      reasons = board.statesReported ? board.reasons : workflow.reasons,
      states = workflow.states,
      phases = workflow.phases,
      stories = board.stories,
      revision = board.revision,
      statesReported = workflow.statesReported,
      phasesReported = workflow.phasesReported,
      storiesReported = board.storiesReported,
      // A whole board names them; a story list leaves those the board before it named at the same revision.
      noStory = board.noStoryReported
          ? board.noStory
          : workflow.noStoryReported && workflow.revision == board.revision
          ? workflow.noStory
          : const [],
      noStoryReported = board.noStoryReported || workflow.noStoryReported && workflow.revision == board.revision;

  /// [source] with the breaches a whole board named at its revision, since the breaches follow from the board alone.
  BoardSnapshot.ruledBy(BoardSnapshot source, BoardSnapshot whole)
    : work = source.work,
      tracker = source.tracker,
      installation = source.installation,
      faults = source.faults,
      vaultLocked = source.vaultLocked,
      vaultLockedReported = source.vaultLockedReported,
      freshness = source.freshness,
      unlisted = source.unlisted,
      unlistedReported = source.unlistedReported,
      pendingSaves = source.pendingSaves,
      pendingSavesReported = source.pendingSavesReported,
      repositories = source.repositories,
      repositoriesReported = source.repositoriesReported,
      repositoryWarnings = source.repositoryWarnings,
      repositoryWarningsReported = source.repositoryWarningsReported,
      rules = whole.rules,
      rulesReported = whole.rulesReported,
      reasons = source.reasons,
      states = source.states,
      phases = source.phases,
      stories = source.stories,
      revision = source.revision,
      statesReported = source.statesReported,
      phasesReported = source.phasesReported,
      storiesReported = source.storiesReported,
      noStory = source.noStory,
      noStoryReported = source.noStoryReported;

  /// [source] with the lock and the unlisted issues of [prior] where [source] reports none of them,
  /// since a read of the lists leaves what the last whole board named standing.
  BoardSnapshot.keeping(BoardSnapshot source, BoardSnapshot prior)
    : work = source.work,
      tracker = source.tracker,
      installation = source.installation ?? prior.installation,
      faults = source.faults,
      vaultLocked = source.vaultLockedReported ? source.vaultLocked : prior.vaultLocked,
      vaultLockedReported = source.vaultLockedReported || prior.vaultLockedReported,
      freshness = source.freshness.reported ? source.freshness : prior.freshness,
      unlisted = source.unlistedReported ? source.unlisted : prior.unlisted,
      unlistedReported = source.unlistedReported || prior.unlistedReported,
      pendingSaves = source.pendingSavesReported ? source.pendingSaves : prior.pendingSaves,
      pendingSavesReported = source.pendingSavesReported || prior.pendingSavesReported,
      repositories = source.repositories,
      repositoriesReported = source.repositoriesReported,
      repositoryWarnings = source.repositoryWarnings,
      repositoryWarningsReported = source.repositoryWarningsReported,
      rules = source.rules,
      rulesReported = source.rulesReported,
      reasons = source.reasons,
      states = source.states,
      phases = source.phases,
      stories = source.stories,
      revision = source.revision,
      statesReported = source.statesReported,
      phasesReported = source.phasesReported,
      storiesReported = source.storiesReported,
      noStory = source.noStory,
      noStoryReported = source.noStoryReported;

  /// [source] with [issues] as its issues in no story, read beside it at its revision.
  BoardSnapshot.withNoStory(BoardSnapshot source, this.noStory)
    : work = source.work,
      tracker = source.tracker,
      installation = source.installation,
      faults = source.faults,
      vaultLocked = source.vaultLocked,
      vaultLockedReported = source.vaultLockedReported,
      freshness = source.freshness,
      unlisted = source.unlisted,
      unlistedReported = source.unlistedReported,
      pendingSaves = source.pendingSaves,
      pendingSavesReported = source.pendingSavesReported,
      repositories = source.repositories,
      repositoriesReported = source.repositoriesReported,
      repositoryWarnings = source.repositoryWarnings,
      repositoryWarningsReported = source.repositoryWarningsReported,
      rules = source.rules,
      rulesReported = source.rulesReported,
      reasons = source.reasons,
      states = source.states,
      phases = source.phases,
      stories = source.stories,
      revision = source.revision,
      statesReported = source.statesReported,
      phasesReported = source.phasesReported,
      storiesReported = source.storiesReported,
      noStoryReported = true;

  /// The work reported by the daemon.
  final List<WorkRule> work;

  /// Where the planner keeps the project's stories and issues; null when it did not say.
  final BoardTracker? tracker;

  /// This computer's installation as the planner names it; null when it did not say, which hides no plan.
  final MachineInstallation? installation;

  /// Whether the planner says plans need the Matrix homeserver this computer lacks.
  bool get plansNeedHomeserver => installation?.plansNeedHomeserver ?? false;

  /// The faults reported by the daemon.
  final List<String> faults;

  /// Whether the planner said the Porelo-Vault it takes the forge token from is locked: the board is the one last read,
  /// and nothing is saved until the vault is open.
  final bool vaultLocked;

  /// Whether the planner said whether that vault is locked, as a whole board does.
  final bool vaultLockedReported;

  /// When the tracker last confirmed the board, and why the last look failed.
  final BoardFreshness freshness;

  /// The open issues of the project's repositories that are no items of the project; empty when none were reported.
  final List<UnlistedIssue> unlisted;

  /// Whether the planner sent the unlisted issues, as a whole board does.
  final bool unlistedReported;

  /// The saves of the planner's queue for this project not yet ended, oldest first; empty when none were reported.
  final List<PendingSave> pendingSaves;

  /// Whether the planner sent the pending saves, as a whole board does.
  final bool pendingSavesReported;

  /// The project's repositories, its own first, as a whole board names them; empty when none were reported.
  final List<String> repositories;

  /// What the store found wrong in the project's repositories themselves; empty when none were reported.
  final List<RepositoryWarning> repositoryWarnings;

  /// Whether the planner sent the repositories' warnings, as a whole board does.
  final bool repositoryWarningsReported;

  /// Each breach of the stories' rules the whole board named; empty when it named none or this is no whole board.
  final List<RuleBreach> rules;

  /// Whether a whole board named the breaches, so [rules] says what this revision breaks.
  final bool rulesReported;

  /// Whether the store keeps a move's reason with the item it closes; false when the planner did not say.
  final bool reasons;

  /// Whether the planner sent the repository list, which a streamed whole board must carry.
  final bool repositoriesReported;

  /// Whether the daemon sent the state list.
  final bool statesReported;

  /// Whether the daemon sent the phase list.
  final bool phasesReported;

  /// Whether the daemon sent the story list.
  final bool storiesReported;

  /// Whether this is a complete whole-board reply.
  bool get complete => statesReported && phasesReported && storiesReported;

  /// The workflow's state order.
  final List<BoardState> states;

  /// The workflow's phase order.
  final List<BoardPhase> phases;

  /// The complete story list when present.
  final List<BoardStory> stories;

  /// The issues in no story at this revision, as a whole board names them; empty when none were reported.
  final List<BoardIssue> noStory;

  /// Whether the planner sent the issues in no story, so an issue [noStory] lacks is in none.
  final bool noStoryReported;

  /// The daemon's opaque revision.
  final String revision;

  /// The versions this board shows of [ids], by id: each story, issue of a story, issue made outside the project and
  /// issue in no story it holds with a version; an id it does not show is left out, so the planner names it as
  /// missing.
  Map<String, String> versionsOf(Iterable<String> ids) {
    final wanted = ids.toSet();
    final versions = <String, String>{};
    void add(String id, String version) {
      if (wanted.contains(id) && version.isNotEmpty) versions.putIfAbsent(id, () => version);
    }

    for (final story in stories) {
      add(story.id, story.version);
      for (final issue in story.issues) {
        add(issue.id, issue.version);
      }
    }
    for (final issue in unlisted) {
      add(issue.id, issue.version);
    }
    for (final issue in noStory) {
      add(issue.id, issue.version);
    }
    return versions;
  }
}

/// An issue an issue waits on that the board does not hold.
class ItemWait {
  /// Reads fields leniently: anything but a reference, a flag or a link is taken as unsaid.
  ItemWait.from(Map<String, dynamic> map)
    : reference = map['reference'] is String && (map['reference'] as String).trim().isNotEmpty
          ? map['reference'] as String
          : null,
      done = map['done'] is bool ? map['done'] as bool : null,
      link = map['link'] is String ? map['link'] as String : null;

  /// The issue as `owner/repository#number`, or null when the person may not read it.
  final String? reference;

  /// Whether it is done, or null when it could not be read.
  final bool? done;

  /// Where a person reads it, or null when not known.
  final String? link;

  /// The wait in a person's words.
  String get spoken => reference ?? 'something not readable';

  /// Its state in a person's words.
  String get stateSpoken => switch (done) {
    true => 'done',
    false => 'open',
    null => 'not read',
  };
}

/// The standalone story and its source text.
class StoryDetail {
  /// Reads the fields reported by the daemon.
  StoryDetail.from(Map<String, dynamic> map)
    : story = map['story'] is Map<String, dynamic> ? BoardStory.from(map['story'] as Map<String, dynamic>) : null,
      revision = readText(map, 'revision');

  /// The full story returned by the daemon.
  final BoardStory? story;

  /// The revision reported by the daemon.
  final String revision;
}

/// A separately read issue list; an omitted list is never an empty list.
class IssueList {
  /// Reads the list and its presence.
  IssueList.from(Map<String, dynamic> map)
    : issues = readRecords(map['issues'], BoardIssue.from),
      reported = mapsReported(map['issues']),
      supplied = map['issues'] != null,
      revision = readText(map, 'revision');

  /// The revision reported by the daemon.
  final String revision;

  /// The issues supplied.
  final List<BoardIssue> issues;

  /// Whether the daemon supplied a complete list.
  final bool reported;

  /// Whether any issue-list payload was supplied.
  final bool supplied;
}

/// The standalone issue, its sub-issues, acceptance criteria, last findings and sub-agents.
class IssueDetail {
  /// Reads additive fields leniently without inventing absent reports.
  factory IssueDetail.from(Map<String, dynamic> map) => IssueDetail._(
    map['issue'] is Map<String, dynamic> ? map['issue'] as Map<String, dynamic> : <String, dynamic>{},
    readText(map, 'revision'),
  );
  IssueDetail._(Map<String, dynamic> map, this.revision)
    : issue = map.isEmpty ? null : BoardIssue.from(map),
      whatMustBeTrue = map['whatMustBeTrue'] is String ? [map['whatMustBeTrue'] as String] : [],
      criteriaReported = map['whatMustBeTrue'] is String,
      criteriaSupplied = map['whatMustBeTrue'] != null,
      findings = readRecords(map['findings'], RunFinding.from),
      findingsReported = mapsReported(map['findings']),
      findingsSupplied = map['findings'] != null,
      subAgents = readRecords(map['subAgents'], RunWorker.from),
      subAgentsReported = mapsReported(map['subAgents']),
      subAgentsSupplied = map['subAgents'] != null,
      subIssues = readStrings(map['subIssues']),
      subIssuesReported = stringsReported(map['subIssues']),
      text = readText(map, 'text'),
      textFormat = readText(map, 'textFormat'),
      textReported = map['text'] is String;

  /// The revision reported by the daemon.
  final String revision;

  /// The issue's text, empty when its file is gone.
  final String text;

  /// Whether the planner sent the text, an empty one included.
  final bool textReported;

  /// The format the store wrote [text] in, such as MARKDOWN; empty when unsaid, which reads as plain text.
  final String textFormat;

  /// The issue when supplied.
  /// The issue record returned by the daemon.
  final BoardIssue? issue;

  /// Its acceptance criteria.
  final List<String> whatMustBeTrue;

  /// Whether acceptance criteria were supplied completely.
  final bool criteriaReported;

  /// Whether any acceptance criteria payload was supplied.
  final bool criteriaSupplied;

  /// The reader's last findings, in the reported order.
  final List<RunFinding> findings;

  /// Whether the findings report is complete.
  final bool findingsReported;

  /// Whether any findings payload was supplied.
  final bool findingsSupplied;

  /// The reported sub-agents.
  final List<RunWorker> subAgents;

  /// Whether the sub-agent list is complete.
  final bool subAgentsReported;

  /// Whether any sub-agent payload was supplied.
  final bool subAgentsSupplied;

  /// The sub-issue identifiers from the standalone issue read, in reported order.
  final List<String> subIssues;

  /// Whether the planner supplied every sub-issue identifier, including an explicitly empty list.
  final bool subIssuesReported;

  /// BLOCKING first, NOTE next, then unknown severities; report order within each group.
  List<RunFinding> get orderedFindings => [
    ...findings.where((finding) => finding.severity == 'BLOCKING'),
    ...findings.where((finding) => finding.severity == 'NOTE'),
    ...findings.where((finding) => !{'BLOCKING', 'NOTE'}.contains(finding.severity)),
  ];
}

/// What the board shows of the tracker's records - states, stories, issues, their warnings - and the whole board.
library;

import 'package:porelo_contracts_planner/planner.dart'
    show
        AttachmentLimits,
        Board,
        Correction,
        Issue,
        IssueDetail,
        IssueWorker,
        ItemWarning,
        LabelCall,
        LabelCallAction,
        LookFailure,
        PendingSave,
        Phase,
        RepositoryWarning,
        RuleBreach,
        State,
        StateKind,
        Story,
        StoryDetail,
        StoryList,
        Tracker,
        TrackerKind,
        UnlistedIssue,
        Wait,
        Workflow;

import '../shared/directory_path.dart';
import '../shared/reading.dart';
import '../shared/shown_names.dart';

/// The line the planner ends a story's body with when it made the story from issues that stand: a hidden mark of the
/// request, which the screen, rendering no HTML, would show as text.
final _marker = RegExp(r'\n*^[ \t]*<!-- porelo-planner story from issues [0-9a-f]{64} -->[ \t]*$\n?', multiLine: true);

/// The kinds of a warning on a story or an issue the screen does something of its own for; any other is shown by its
/// sentence alone.
abstract final class ItemWarningKind {
  /// An id that names another item too, whose own page no read by that id finds.
  static const idTwice = 'IdTwice';

  /// An item read only as far as one page of the tracker carries.
  static const pastOnePage = 'PastOnePage';

  /// A text without the sections the planner reads, which the person repairs where the item is kept.
  static const bodyNotSectioned = 'BodyNotSectioned';

  /// An issue its tracker has closed while its state is an open one.
  static const closedUnderOpenState = 'ClosedUnderOpenState';

  /// An issue its tracker has open while its state is a closed one.
  static const openUnderClosedState = 'OpenUnderClosedState';

  /// The kinds that say an item is shown without some of the issues it names.
  static const _leaveOutIssues = {'IssueOutsideProject', 'AlsoNeedsNotOnBoard', pastOnePage, 'BodyTooLong'};
}

/// What the store could not read in a story or an issue it still shows.
extension ItemWarningView on ItemWarning {
  /// The one change the store offers to set it right; null when it offers none, or one the window cannot read.
  Correction? get offered => correction?.readable;
}

/// The warnings of one item.
extension ItemWarningsView on List<ItemWarning> {
  /// Whether one of them holds work on its item.
  bool get holding => any((warning) => warning.holds);

  /// Whether one of them holds its item's edits and moves, but a move out of a state the workflow does not have; a
  /// warning that holds work alone, such as a close on the tracker under an open state, leaves them.
  bool get holdingChange => any((warning) => warning.holdsChange);

  /// Whether one of them says its item's tracker disagrees with the state it shows, which a move into the state it
  /// shows sets right by closing or reopening it.
  bool get repairable => any(
    (warning) =>
        warning.kind == ItemWarningKind.closedUnderOpenState || warning.kind == ItemWarningKind.openUnderClosedState,
  );

  /// Whether one of them says the item's id names another item too.
  bool get namesTwice => any((warning) => warning.kind == ItemWarningKind.idTwice);

  /// Whether one of them says its story is shown without some of the issues it names.
  bool get leavingOutIssues => any((warning) => ItemWarningKind._leaveOutIssues.contains(warning.kind));
}

/// The kinds of a correction the window knows how to offer.
abstract final class CorrectionKind {
  /// An issue moved into the state picked, previewed and saved as any move of it.
  static const move = 'Move';

  /// A story's priority set to the one picked, previewed and saved as a correction.
  static const priority = 'Priority';

  /// A repository's labels brought to the topic labels, previewed and saved as a correction; it offers no choice.
  static const labels = 'Labels';
}

/// The one change a store offers to set a warning right, which the person picks among its choices and confirms.
extension CorrectionView on Correction {
  static final _kind = RegExp(r'^[A-Z][A-Za-z]{0,63}$');

  /// A choice as the planner takes it back: a state's or a priority's name.
  static final _choice = RegExp(r'^[A-Za-z][A-Za-z0-9 _-]{0,63}$');

  /// The most choices the window reads of one correction.
  static const mostChoices = 64;

  /// This correction, or null for one the window cannot offer: a kind or a choice that is no name, a choice named
  /// twice, too many of them, or none where its kind needs one.
  Correction? get readable =>
      _kind.hasMatch(kind) &&
          // A Labels alone offers no choice; any other kind without one could never be picked.
          (choices.isNotEmpty || kind == CorrectionKind.labels) &&
          choices.length <= mostChoices &&
          choices.every(_choice.hasMatch) &&
          choices.toSet().length == choices.length
      ? this
      : null;
}

/// Whether [name] is a label's name as a tracker keeps it: 1 to 1,000 characters, of which one may take fewer, none
/// a control, format, bidi or zero-width character, a soft hyphen, a combining grapheme joiner, the Mongolian vowel
/// separator or a tag character.
bool planningLabelName(String name) => name.isNotEmpty && name.runes.length <= 1000 && !name.contains(_notInLabelName);

final _notInLabelName = RegExp(
  r'[\x00-\x1f\x7f-\x9f\xad\u034f\u061c\u180e\u200b-\u200f\u202a-\u202e\u2060-\u2064\u2066-\u206f\ufeff\u2028\u2029\u{e0000}-\u{e007f}]',
  unicode: true,
);

/// What is wrong in one of the project's repositories itself, rather than in a story or an issue: for
/// [topicLabels], the topic labels it lacks or carries otherwise, and the tracker's defaults it still carries. It holds
/// back no item and no work.
extension RepositoryWarningView on RepositoryWarning {
  static final _repository = RegExp(r'^[a-z0-9][a-z0-9._-]{0,99}$');
  static final _kind = RegExp(r'^[A-Z][A-Za-z]{0,63}$');

  /// The kind of a repository whose labels differ from the topic labels.
  static const topicLabels = 'TopicLabels';

  /// The most warnings the window reads of one board.
  static const mostWarnings = 100;

  /// How many labels the planner sets, topics and platforms, the most a list of them holds.
  static const mostTopicLabels = 9;

  /// The most default labels a list of them holds, a bound of the answer and no tracker's own number.
  static const mostDefaultLabels = 1000;

  static bool _labels(List<String> labels, int most) =>
      labels.length <= most && labels.every(planningLabelName) && labels.toSet().length == labels.length;

  /// Whether the window can show it: not where its repository or kind is no name, or a label list holds anything but
  /// label names, names one twice or is longer than its bound.
  bool get readable =>
      _repository.hasMatch(repository) &&
      !repository.contains('..') &&
      _kind.hasMatch(kind) &&
      _labels(missing, mostTopicLabels) &&
      _labels(defaults, mostDefaultLabels) &&
      _labels(differing, mostTopicLabels);

  /// The change the store offers to set it right; null when it offers none, or one the window cannot read.
  Correction? get offered => correction?.readable;

  /// What is wrong, in the screen's words, with [tracker] the name to show of the tracker the repository lies on.
  String words(String tracker) {
    if (kind != topicLabels) return kind;
    return [
      'Its labels differ from the topic labels',
      if (missing.isNotEmpty) 'it lacks ${missing.join(', ')}',
      if (defaults.isNotEmpty) "it still carries $tracker's ${defaults.join(', ')}",
      if (differing.isNotEmpty)
        '${differing.join(', ')} ${differing.length == 1 ? 'has' : 'have'} another color or description',
    ].join('; ');
  }
}

/// One call a repository's Labels correction makes on its forge, as its preview names it.
extension LabelCallView on LabelCall {
  static final _color = RegExp(r'^[0-9a-f]{6}$');

  /// The most calls one correction makes: every default deleted and every topic label created or updated.
  static const mostCalls = RepositoryWarningView.mostDefaultLabels + RepositoryWarningView.mostTopicLabels;

  /// Whether the window can show it: an action it knows on a label's name, with a color and a description where it
  /// writes them and none for a delete.
  bool get readable => switch (action) {
    LabelCallAction.delete => planningLabelName(label) && color == null && description == null,
    LabelCallAction.create || LabelCallAction.update =>
      planningLabelName(label) &&
          _color.hasMatch(color ?? '') &&
          description != null &&
          description!.runes.length <= 100,
    _ => false,
  };

  /// The call in the screen's words.
  String get words => switch (action) {
    LabelCallAction.delete => 'Delete the label $label, which takes it off every issue that carries it',
    LabelCallAction.create => 'Create the label $label, color $color: $description',
    _ => 'Set the label $label to color $color: $description',
  };
}

/// One state of the workflow; one of a kind the screen does not know is shown and taken for none of the known ones.
extension StateView on State {
  /// Whether finished work waits in it for the person's review, as the project's workflow marks it.
  bool get review => kind == StateKind.review;

  /// Whether an open item waits in it for a person, the state that waits for review included: no run works there, and
  /// a person's move may enter it.
  bool get waits => kind == StateKind.waiting || review;

  /// Whether a story without issues stands in it while the person's assistant works out its first ones.
  bool get isPreAnalysis => preAnalysis ?? false;

  /// Whether work is started toward it: a working state other than the pre-analysis, which only its own start enters.
  bool get startsWork => kind == StateKind.working && !isPreAnalysis;

  /// The label of the box at the top of its phase's column a story is dropped on to enter it; null for none.
  String? get boxLabel => box?.trim().isEmpty ?? true ? null : box;
}

/// One issue on the board, with or without a story.
extension IssueView on Issue {
  /// It in [state], as a save's answer confirms it.
  Issue withState(String state) => Issue(
    version: version,
    id: id,
    sortKey: sortKey,
    shortName: shortName,
    repository: repository,
    title: title,
    state: state,
    stateSince: state == this.state ? stateSince : null,
    size: size,
    priority: priority,
    labels: labels,
    // A moved issue's minutes are the planner's to say again, on the board read after the save.
    minutesLeft: state == this.state ? minutesLeft : null,
    blockedBy: blockedBy,
    waitsOn: waitsOn,
    parent: parent,
    link: link,
    worker: worker,
    warnings: warnings,
  );

  /// Its size, empty when it has none.
  String get sizeName => size ?? '';

  /// Its web link, empty when it has none.
  String get address => link ?? '';

  /// For an issue left to build, the minutes expected of it less those its work took so far; null when not left to
  /// build, when nothing gives an expectation, or when the figure is none.
  double? get minutesOpen => readMinutes(minutesLeft);

  /// The waits that still hold it back: not known to be done.
  List<Wait> get waitsHolding => waitsOn.where((wait) => wait.done != true).toList();

  /// Whether the planner names a worker the screen knows: an agent or a person.
  bool get workerKnown => worker == IssueWorker.agent || worker == IssueWorker.manual;

  /// Whether a person moves it by hand, into and through the working states too.
  bool get byHand => worker == IssueWorker.manual;
}

/// The standalone issue, with its text.
extension IssueDetailView on IssueDetail {
  /// The issue as the board's lists carry it.
  Issue get onBoard => Issue(
    version: version,
    id: id,
    // An item read by itself stands in no list, so it has no key to sort it by.
    sortKey: id,
    shortName: shortName,
    repository: repository,
    title: title,
    state: state,
    stateSince: stateSince,
    size: size,
    priority: priority,
    labels: labels,
    minutesLeft: minutesLeft,
    blockedBy: blockedBy,
    waitsOn: waitsOn,
    parent: parent,
    link: link,
    worker: worker,
    warnings: warnings,
  );
}

/// One story, whose state is always the machine's answer.
extension StoryView on Story {
  /// It in [destination], or where it is for null, with its issues in the states [moves] gives them, as a save's
  /// answer confirms them.
  Story withMoves(Map<String, String> moves, String? destination) => Story(
    version: version,
    id: id,
    sortKey: sortKey,
    shortName: shortName,
    title: title,
    state: destination ?? state,
    // The day it was closed is known again only from the planner's read after a move of the story itself.
    closedAt: destination == null ? closedAt : null,
    priority: priority,
    // The least priority is the planner's, read anew after the save; a move of its issues may change it.
    leastPriority: leastPriority,
    size: size,
    labels: labels,
    link: link,
    issues: [for (final issue in issues) issue.withState(moves[issue.id] ?? issue.state)],
    warnings: warnings,
    preAnalysis: destination == null ? preAnalysis : null,
  );

  /// When it was closed as Finished, the day its test passed; null while it is open or rejected.
  DateTime? get closedOn => DateTime.tryParse(closedAt ?? '');

  /// Its size, empty when it has none.
  String get sizeName => size ?? '';

  /// Its web link, empty when it has none.
  String get address => link ?? '';

  /// Whether it surely has no issue left that gives it its state, as the planner judges it: each one it names itself is
  /// closed in a closed state of [states] after the first, as not planned, or it names none.
  bool noIssueLeft(List<State> states) {
    if (!issuesWhole) return false;
    final ids = {for (final issue in issues) issue.id};
    final notPlanned = {for (final state in states.where((each) => each.kind == StateKind.closed).skip(1)) state.name};
    return issues.every((issue) => ids.contains(issue.parent) || notPlanned.contains(issue.state));
  }

  /// Whether its issues are every issue the story names: none left out as a warning of the story tells or read in part
  /// only, and none under an id that names another issue too.
  bool get issuesWhole {
    if (warnings.leavingOutIssues) return false;
    final ids = {for (final issue in issues) issue.id};
    return !issues.any(
      // A sub-issue below another of them is no issue the story names itself.
      (issue) =>
          !ids.contains(issue.parent) &&
          issue.warnings.any(
            (each) => each.kind == ItemWarningKind.idTwice || each.kind == ItemWarningKind.pastOnePage,
          ),
    );
  }

  /// The issues a move of this story to [to] closes with it, as the planner carries them: none for a reopen, those in
  /// the review state for the first closed state, and every open one for a later closed state; an issue held back
  /// by a warning, its own or a parent's among the story's, is never carried. Null when its issues are not all known
  /// in the workflow.
  List<Issue>? closedIssues(List<State> states, String to) {
    int place(Issue issue) => states.indexWhere((state) => state.name == issue.state);
    if (issues.any((issue) => place(issue) < 0)) return null;
    if (!states.any((state) => state.name == to && state.kind == StateKind.closed)) return const [];
    if (_completes(states, to)) {
      return [
        for (final issue in issues)
          if (states[place(issue)].review && !_heldBack(issue)) issue,
      ];
    }
    return [
      for (final issue in issues)
        if (states[place(issue)].kind != StateKind.closed && !_heldBack(issue)) issue,
    ];
  }

  /// Whether a warning holds [issue] back, its own or one of a parent the story holds too, as the planner leaves such
  /// an issue to its own move.
  bool _heldBack(Issue issue) {
    final seen = <String>{};
    Issue? at = issue;
    while (at != null && seen.add(at.id)) {
      if (at.warnings.holdingChange) return true;
      final parent = at.parent;
      at = parent == null ? null : issues.where((other) => other.id == parent).firstOrNull;
    }
    return false;
  }

  /// Whether [to] completes the work: the workflow's first closed state, whatever a later one is named.
  static bool _completes(List<State> states, String to) =>
      states.where((state) => state.kind == StateKind.closed).firstOrNull?.name == to;

  /// The issues that are part of the story's work: every one but those rejected, which nobody builds.
  List<Issue> get workIssues => [
    for (final issue in issues)
      if (issue.state != 'Rejected') issue,
  ];

  /// The number of issues rejected, which the card counts beside the story's other issues.
  int get rejectedIssues => issues.length - workIssues.length;

  /// The number of [workIssues] in Review or Finished, when every issue's state is known.
  int? get completedIssues => issues.every((issue) => issue.state.isNotEmpty)
      ? issues.where((issue) => issue.state == 'Review' || issue.state == 'Finished').length
      : null;
}

/// The standalone story, with its text.
extension StoryDetailView on StoryDetail {
  /// The story as the board's lists carry it.
  Story get onBoard => Story(
    version: version,
    id: id,
    // An item read by itself stands in no list, so it has no key to sort it by.
    sortKey: id,
    shortName: shortName,
    title: title,
    state: state,
    closedAt: closedAt,
    priority: priority,
    leastPriority: leastPriority,
    size: size,
    labels: labels,
    link: link,
    issues: issues,
    warnings: warnings,
  );

  /// Its text without the planner's marker line; a comment a person wrote stays.
  String get told => description.replaceAll(_marker, '\n');
}

/// An open issue of one of the project's repositories that is no item of the project, as one made by hand on the
/// tracker is; the screen only shows it.
extension UnlistedIssueView on UnlistedIssue {
  /// Whether the planner names it a story; any other kind reads as an issue.
  bool get story => kind == 'story';

  /// The login of the account that opened it, shown as plain text; empty when the planner named none.
  String get authorName => author ?? '';

  /// How that account stands to the issue's repository, as the tracker names it, shown as plain text; empty when the
  /// planner named none.
  String get authorStanding => authorAssociation ?? '';
}

/// What a tracker is called that has no name of its own to show, as a directory of this computer has none.
const planningUnnamedTracker = 'the tracker';

/// Where the planner keeps a project's stories and issues: a tracker behind an adapter or a directory of this computer
/// the person may choose.
extension TrackerView on Tracker {
  /// Whether the planner keeps them in a directory of this computer.
  bool get local => kind == TrackerKind.local;

  /// The name to show for it: the one its adapter gives, else the adapter's own; [planningUnnamedTracker] for one with
  /// neither. Cut to the 64 characters an adapter's name may have.
  String get shownName => [displayName, adapter]
      .map((name) => String.fromCharCodes(planningShown(name ?? '', multiline: false).trim().runes.take(64)))
      .firstWhere((name) => name.isNotEmpty, orElse: () => planningUnnamedTracker);

  /// The local project's default directory, which a choice of null goes back to; null for every other kind.
  String? get defaultItems => default_;

  /// Whether a local project keeps another directory than its default, so going back to the default means something.
  bool get awayFromDefault => local && items != defaultItems;

  /// This tracker, or null where the screen cannot name it: an unknown kind, an adapter's without the adapter, a
  /// directory beside a kind that keeps none, or a local one without both directories as [planningDirectory] takes
  /// them.
  Tracker? get named => switch ((kind, items, default_)) {
    (TrackerKind.adapter, null, null) when adapter?.trim().isNotEmpty ?? false => this,
    (TrackerKind.local, final String items, final String standard)
        when planningDirectory(items) && planningDirectory(standard) =>
      this,
    _ => null,
  };
}

/// How fresh the planner says its board is: when the tracker last confirmed it, and why its last look failed.
class BoardFreshness {
  /// No word of the planner, as beside a story list read.
  const BoardFreshness.unreported() : confirmedAt = null, failure = null, reported = false;

  /// Takes the board's [confirmed] and [failure]; a garbled time says nothing, rather than that the board is
  /// unconfirmed.
  BoardFreshness(String? confirmed, this.failure)
    : confirmedAt = DateTime.tryParse(confirmed ?? '')?.toUtc(),
      reported = confirmed == null || DateTime.tryParse(confirmed) != null || failure != null;

  /// When the tracker last confirmed the board; null while the source has not confirmed it.
  final DateTime? confirmedAt;

  /// Why the planner's last look at the tracker failed, while the board stands as held; null after a look that worked.
  final LookFailure? failure;

  /// Whether the planner said either, as a whole board does.
  final bool reported;
}

/// Why the planner's last look at its tracker failed; the board stays as it was held.
extension LookFailureView on LookFailure {
  /// When the planner asks again, for a rate limit; null when it did not say.
  DateTime? get retryTime => DateTime.tryParse(retryAt ?? '')?.toUtc();
}

/// The board as the screen holds it, joined of what the planner answers: a whole board, or a workflow and a story list
/// read apart. What an answer does not carry is told apart from what it carries empty.
class BoardSnapshot {
  const BoardSnapshot._({
    required this.revision,
    this.tracker,
    this.faults = const [],
    this._vaultLocked,
    this.freshness = const BoardFreshness.unreported(),
    this._unlisted,
    this._pendingSaves,
    this._rules,
    this.reasons = false,
    this._priorities,
    this._attachments,
    this._repositories,
    this._repositoryWarnings,
    this._states,
    this._phases,
    this._stories,
    this._noStory,
  });

  /// Takes a whole board; it leaves out an unlocked vault and an empty list of unlisted issues.
  BoardSnapshot.of(Board board)
    : this._(
        revision: board.revision,
        tracker: board.tracker.named,
        faults: board.faults,
        vaultLocked: board.vaultLocked ?? false,
        freshness: BoardFreshness(board.confirmedAt, board.lookFailure),
        unlisted: board.unlisted ?? const [],
        pendingSaves: board.pendingSaves,
        rules: [
          for (final breach in board.rules ?? const <RuleBreach>[])
            if (breach.item.isNotEmpty && breach.words.isNotEmpty) breach,
        ],
        reasons: board.reasons,
        priorities: board.priorities,
        attachments: (limits: board.attachments),
        repositories: board.repositories,
        repositoryWarnings: _readable(board.repositoryWarnings),
        states: board.states,
        phases: board.phases,
        stories: board.stories,
        noStory: board.noStory,
      );

  /// Takes the workflow alone, without a story.
  BoardSnapshot.workflow(Workflow workflow)
    : this._(
        revision: workflow.revision,
        tracker: workflow.tracker.named,
        faults: workflow.faults,
        freshness: BoardFreshness(workflow.confirmedAt, workflow.lookFailure),
        reasons: workflow.reasons,
        states: workflow.states,
        phases: workflow.phases,
      );

  /// Takes a list of stories alone.
  BoardSnapshot.list(StoryList list) : this._(revision: list.revision, stories: list.stories);

  /// [source] at [revision] with the destinations a save's answer confirmed: [moves] of issues, [destinations] of
  /// stories.
  BoardSnapshot.saved(
    BoardSnapshot source,
    String revision,
    Map<String, String> moves,
    Map<String, String> destinations,
  ) : this._(
        revision: revision,
        tracker: source.tracker,
        faults: source.faults,
        vaultLocked: source._vaultLocked,
        freshness: source.freshness,
        unlisted: source._unlisted,
        pendingSaves: source._pendingSaves,
        // A save may mend or break a rule; none is shown until the next whole board names them anew.
        reasons: source.reasons,
        priorities: source._priorities,
        attachments: source._attachments,
        repositories: source._repositories,
        repositoryWarnings: source._repositoryWarnings,
        states: source._states,
        phases: source._phases,
        stories: source._stories?.map((story) => story.withMoves(moves, destinations[story.id])).toList(),
        noStory: source._noStory?.map((issue) => issue.withState(moves[issue.id] ?? issue.state)).toList(),
      );

  /// Combines the separate workflow and story reads without deriving any states; what a whole board alone names
  /// leaves the workflow's standing where [board] is a story list.
  BoardSnapshot.fromParts(BoardSnapshot workflow, BoardSnapshot board)
    : this._(
        revision: board.revision,
        tracker: board.tracker ?? workflow.tracker,
        faults: workflow.faults,
        vaultLocked: board._vaultLocked ?? workflow._vaultLocked,
        freshness: board.freshness.reported ? board.freshness : workflow.freshness,
        unlisted: board._unlisted ?? workflow._unlisted,
        pendingSaves: board._pendingSaves ?? workflow._pendingSaves,
        priorities: board._priorities ?? workflow._priorities,
        attachments: board._attachments ?? workflow._attachments,
        repositories: board._repositories ?? workflow._repositories,
        repositoryWarnings: board._repositoryWarnings ?? workflow._repositoryWarnings,
        // Only a whole board names the breaches; a story list read beside the workflow names none.
        rules: board._rules,
        // The workflow says whether its store keeps reasons; a story list does not.
        reasons: board.statesReported ? board.reasons : workflow.reasons,
        states: workflow._states,
        phases: workflow._phases,
        stories: board._stories,
        // A story list leaves those the board before it named at the same revision.
        noStory: board._noStory ?? (workflow.revision == board.revision ? workflow._noStory : null),
      );

  /// [source] with the breaches a whole board named at its revision, since the breaches follow from the board alone.
  BoardSnapshot.ruledBy(BoardSnapshot source, BoardSnapshot whole) : this._again(source, rules: whole._rules);

  /// [source] with the lock, the unlisted issues, the pending saves and the freshness of [prior] where [source] reports
  /// none of them, since a read of the lists leaves what the last whole board named standing.
  BoardSnapshot.keeping(BoardSnapshot source, BoardSnapshot prior)
    : this._again(
        source,
        vaultLocked: prior._vaultLocked,
        freshness: prior.freshness,
        unlisted: prior._unlisted,
        pendingSaves: prior._pendingSaves,
        attachments: prior._attachments,
        rules: source._rules,
      );

  /// [source] with its [rules], and with what is given beside them where it reports none.
  BoardSnapshot._again(
    BoardSnapshot source, {
    required List<RuleBreach>? rules,
    bool? vaultLocked,
    BoardFreshness? freshness,
    List<UnlistedIssue>? unlisted,
    List<PendingSave>? pendingSaves,
    ({AttachmentLimits? limits})? attachments,
  }) : this._(
         revision: source.revision,
         tracker: source.tracker,
         faults: source.faults,
         vaultLocked: source._vaultLocked ?? vaultLocked,
         freshness: source.freshness.reported ? source.freshness : freshness ?? source.freshness,
         unlisted: source._unlisted ?? unlisted,
         pendingSaves: source._pendingSaves ?? pendingSaves,
         rules: rules,
         reasons: source.reasons,
         priorities: source._priorities,
         attachments: source._attachments ?? attachments,
         repositories: source._repositories,
         repositoryWarnings: source._repositoryWarnings,
         states: source._states,
         phases: source._phases,
         stories: source._stories,
         noStory: source._noStory,
       );

  /// The warnings the window can show; a list longer than its bound is read as none, since it is no list the planner
  /// sends.
  static List<RepositoryWarning> _readable(List<RepositoryWarning> warnings) =>
      warnings.length > RepositoryWarningView.mostWarnings
      ? const []
      : List.unmodifiable(warnings.where((warning) => warning.readable));

  final bool? _vaultLocked;
  final List<UnlistedIssue>? _unlisted;
  final List<PendingSave>? _pendingSaves;
  final List<RuleBreach>? _rules;
  final List<String>? _priorities;
  final ({AttachmentLimits? limits})? _attachments;
  final List<String>? _repositories;
  final List<RepositoryWarning>? _repositoryWarnings;
  final List<State>? _states;
  final List<Phase>? _phases;
  final List<Story>? _stories;
  final List<Issue>? _noStory;

  /// The planner's opaque revision.
  final String revision;

  /// Where the planner keeps the project's stories and issues; null when it did not say, or named none the screen
  /// knows.
  final Tracker? tracker;

  /// The workflow's faults.
  final List<String> faults;

  /// When the tracker last confirmed the board, and why the last look failed.
  final BoardFreshness freshness;

  /// Whether the store keeps a move's reason with the item it closes; false when the planner did not say.
  final bool reasons;

  /// Whether the planner said the Porelo-Vault it takes the forge token from is locked: the board is the one last read,
  /// and nothing is saved until the vault is open.
  bool get vaultLocked => _vaultLocked ?? false;

  /// Whether the planner said whether that vault is locked, as a whole board does.
  bool get vaultLockedReported => _vaultLocked != null;

  /// The open issues of the project's repositories that are no items of the project; empty when none were reported.
  List<UnlistedIssue> get unlisted => _unlisted ?? const [];

  /// Whether the planner sent the unlisted issues, as a whole board does.
  bool get unlistedReported => _unlisted != null;

  /// The saves of the planner's queue for this project not yet ended, oldest first; empty when none were reported.
  List<PendingSave> get pendingSaves => _pendingSaves ?? const [];

  /// Whether the planner sent the pending saves, as a whole board does.
  bool get pendingSavesReported => _pendingSaves != null;

  /// Each breach of the stories' rules the whole board named, shown to the person and never holding a move back; empty
  /// when it named none or this is no whole board.
  List<RuleBreach> get rules => _rules ?? const [];

  /// Whether a whole board named the breaches, so [rules] says what this revision breaks.
  bool get rulesReported => _rules != null;

  /// The priorities the tracker offers, the highest first; empty where it has none or none were reported.
  List<String> get priorities => _priorities ?? const [];

  /// Whether the planner sent the priorities, as a whole board does.
  bool get prioritiesReported => _priorities != null;

  /// What the board takes as attachments; null where it takes none or did not say.
  AttachmentLimits? get attachments => _attachments?.limits;

  /// Whether the planner said what the board takes as attachments, as a whole board does.
  bool get attachmentsReported => _attachments != null;

  /// The project's repositories, its own first, as a whole board names them; empty when none were reported.
  List<String> get repositories => _repositories ?? const [];

  /// Whether the planner sent the repository list, as a whole board does.
  bool get repositoriesReported => _repositories != null;

  /// What the store found wrong in the project's repositories themselves; empty when none were reported.
  List<RepositoryWarning> get repositoryWarnings => _repositoryWarnings ?? const [];

  /// Whether the planner sent the repositories' warnings, as a whole board does.
  bool get repositoryWarningsReported => _repositoryWarnings != null;

  /// The workflow's state order.
  List<State> get states => _states ?? const [];

  /// Whether the planner sent the state list.
  bool get statesReported => _states != null;

  /// The workflow's phase order, each a configured column with the names of its states.
  List<Phase> get phases => _phases ?? const [];

  /// The complete story list when present.
  List<Story> get stories => _stories ?? const [];

  /// How each story is named where its whole id takes too much room, by id.
  Map<String, String> get storyNames =>
      _storyNames[this] ??= shownNames([for (final story in stories) (story.id, story.shortName)]);

  static final _storyNames = Expando<Map<String, String>>('story names');

  /// Whether this is a complete whole-board reply.
  bool get complete => _states != null && _phases != null && _stories != null;

  /// The issues in no story at this revision, as a whole board names them; empty when none were reported.
  List<Issue> get noStory => _noStory ?? const [];

  /// Whether the planner sent the issues in no story, so an issue [noStory] lacks is in none.
  bool get noStoryReported => _noStory != null;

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
extension WaitView on Wait {
  /// The issue as its tracker names it outside the project, or null when the person may not read it.
  String? get referenceNamed => reference?.trim().isEmpty ?? true ? null : reference;

  /// The wait in a person's words.
  String get spoken => referenceNamed ?? 'something not readable';

  /// Its state in a person's words.
  String get stateSpoken => switch (done) {
    true => 'done',
    false => 'open',
    null => 'not read',
  };
}

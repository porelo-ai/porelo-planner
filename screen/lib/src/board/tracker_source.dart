import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        AttachmentRemoved,
        AttachmentSaved,
        CorrectionPreview,
        CorrectionRequest,
        CorrectionSaved,
        HeldSave,
        IssueAdded,
        IssueList,
        IssueReply,
        IssueWorker,
        Move,
        MovePreview,
        SaveQueued,
        SaveState,
        StoryReply,
        Tracker,
        WorkerSaved;

import '../shared/client.dart';
import 'board_models.dart';
import '../shared/planning_load.dart';

/// Optional watch status for sources that reconnect without ending their board stream.
///
/// Listeners are notified when [isReconnecting] changes for any project. A lost watch stays reconnecting until
/// a complete board arrives, including at an unchanged revision, or until that watch ends or is canceled.
/// Sources without this interface continue to report failures and completion through [TrackerSource.watchStories].
abstract interface class PlanningReconnect implements Listenable {
  /// Whether a watch of [project] is recovering from a lost connection and has not yet received its next board.
  bool isReconnecting(String project);
}

/// A watch of one project's boards that tells its own reconnect, apart from any other watch of the same project.
///
/// [TrackerSource.watchStories] may answer one; a board follows [reconnecting] rather than
/// [PlanningReconnect.isReconnecting], which is true while any watch of the project reconnects.
class PlanningWatch extends StreamView<BoardSnapshot> {
  /// Takes the watch's boards, whether this watch is recovering from a lost connection, and how far the planner's
  /// read of the board is where it tells it.
  PlanningWatch(
    super.stream,
    this.reconnecting, {
    ValueListenable<PlanningLoad?>? loading,
    this.tellsReads = false,
    ValueListenable<PlanningRefusal?>? readFailed,
    this.savesChanged,
  }) : loading = loading ?? ValueNotifier<PlanningLoad?>(null),
       readFailed = readFailed ?? ValueNotifier<PlanningRefusal?>(null);

  /// Changes once for every held-save list notification, even when its count stays the same.
  final ValueListenable<int>? savesChanged;

  /// Why the provider's last read after the first board failed, while the board shown stands; null once a board came.
  final ValueListenable<PlanningRefusal?> readFailed;

  /// Whether the provider tells every whole read of the board on this watch, to its end, a Reload's included: its
  /// refresh then answers before the read, and the read's progress and end come only here.
  final bool tellsReads;

  /// Whether this watch is recovering from a lost connection and has not yet received its next board.
  final ValueListenable<bool> reconnecting;

  /// How far the planner's read of the board is while it reads, as it last told it; null once a board came, or where
  /// the planner tells nothing of its read.
  final ValueListenable<PlanningLoad?> loading;
}

/// The board of a project's tracker at one provider: its reads and writes, each answering with the tracker's records.
///
/// A refusal arrives as a [PlanningRefusal], a call the provider does not offer as a [PlanningUnsupported].
///
/// A method that saves takes a `requestKey`, drawn once for one press and the same when that save is sent again: the
/// planner answers a key it took with the first answer and writes nothing, and refuses one sent with other content as
/// `RequestKeyReused`. [readSave] tells by it what became of a save whose answer was lost.
abstract interface class TrackerSource {
  /// The provider's name for a person, shown beside its answers.
  String get label;

  /// Watches whole-board replacements, including the first reply immediately.
  Stream<BoardSnapshot> watchStories(String project);

  /// Reads a project's workflow.
  Future<BoardSnapshot> planningWorkflow(String project);

  /// Has the provider fetch [project]'s repositories now instead of at its next poll; answers the revision after it,
  /// or null for a tracked project that holds no board yet, whose read goes on and whose board comes on the watch.
  Future<String?> refreshProject(String project);

  /// Has the planner read one story with its issues, or one issue, anew from the tracker, so a change made there by
  /// hand shows without a read of the whole project; answers the board's revision after it. The board itself comes on
  /// the watch. A store the planner reads only whole refuses it (NotOffered).
  Future<String> refreshItem(String project, String item);

  /// Answers what [moves] would do against the board as the planner holds it, the items they change with their
  /// versions and what they can do harm by, writing nothing.
  Future<MovePreview> previewMoves(String project, List<Move> moves);

  /// Queues [moves] as one save, only as the preview answered by [digest] showed them, sending its targets back as
  /// [seen]; [confirm] lets a story stand where its issues do not fit, as that preview warned. The planner judges the
  /// batch at once and writes it later, in the order taken; the board's pending saves and held saves tell its end.
  Future<SaveQueued> saveMoves(
    String project,
    List<Move> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  });

  /// Answers what [correction] of a warning would write against the board as the planner holds it and the items it
  /// changes with their versions, writing nothing. A Move is previewed by [previewMoves]
  /// instead, as any move of the issue.
  Future<CorrectionPreview> previewCorrection(String project, CorrectionRequest correction);

  /// Saves [correction] only as the preview answered by [digest] showed it, sending its targets back as [seen]; a
  /// correction writes no state, so it stops no run.
  Future<CorrectionSaved> saveCorrection(
    String project,
    CorrectionRequest correction,
    Map<String, String> seen, {
    required String digest,
    String? requestKey,
  });

  /// Adds an idea as a new issue in state New of [repository], against the versions [seen]; [size] is one of
  /// `XS` to `XL`, or null when it is not known yet; [proposedBy] names the caller that proposed it, null when a
  /// person did. A line the planner warns of (`TextNeedsConfirm`) is written only when [confirm] says the person
  /// confirmed it.
  Future<IssueAdded> createIssue(
    String project,
    String repository,
    String title,
    String mustBeTrue,
    String? size,
    Map<String, String> seen, {
    String worker = IssueWorker.agent,
    String? proposedBy,
    bool confirm = false,
    String? requestKey,
  });

  /// Sets who works [issue], against the versions [seen]; a sub-issue is refused, as it takes its parent's.
  Future<WorkerSaved> setWorker(
    String project,
    String issue,
    String worker,
    Map<String, String> seen, {
    String? requestKey,
  });

  /// Sets [story]'s priority, one of [planningPriorities], against the versions [seen]; saved as a move is, it
  /// answers the board's revision after the save, the same one when the story had that priority already.
  Future<String> setPriority(
    String project,
    String story,
    String priority,
    Map<String, String> seen, {
    String? requestKey,
  });

  /// Sets [issue]'s priority, one of [planningPriorities], checked against the versions [seen]; a priority above its
  /// story's raises the story in the same save. Answers the board's revision.
  Future<String> setIssuePriority(
    String project,
    String issue,
    String priority,
    Map<String, String> seen, {
    String? requestKey,
  });

  /// Sets the topic labels [item], a story when [story] holds and an issue otherwise, carries after the save, each of
  /// [planningTopicLabels], against the versions [seen]; a label of the person's own on it stays. It answers the
  /// board's revision after the save, the same one when the item carried those labels already.
  Future<String> setLabels(
    String project,
    String item,
    List<String> labels,
    Map<String, String> seen, {
    required bool story,
    String? requestKey,
  });

  /// Reads one story and its source text.
  Future<StoryReply> getStory(String project, String story);

  /// Reads exactly the issues of one story.
  Future<IssueList> listStoryIssues(String project, String story);

  /// Replaces a story's whole issue list, preserving its supplied order, against the versions [seen].
  Future<String> setStoryIssues(
    String project,
    String story,
    List<String> issues,
    Map<String, String> seen, {
    String? requestKey,
  });

  /// Keeps [directory], a path [planningDirectory] takes, as where the planner keeps local [project]'s stories and
  /// issues, or the default directory again for null, against the versions [seen], which name no target; answers
  /// where it keeps them now. A directory the planner cannot use is refused as `ItemsDirectoryRefused` in one of its
  /// fixed phrases, naming it in `parameters['directory']` where it follows the rule, and a project not kept locally
  /// as not offered.
  Future<Tracker> setItemsDirectory(String project, String? directory, Map<String, String> seen);

  /// Adds an issue the board offers as made outside the project to the project, against the versions [seen];
  /// answers the board's revision after the save.
  Future<String> addUnlistedIssue(String project, String issue, Map<String, String> seen, {String? requestKey});

  /// Sends a save of the board's held saves that is resendable again, as its id [save] names it; answers the board's
  /// revision once it is written. A save that runs, was sent again or is gone is refused, as is one the planner
  /// does not resend.
  Future<String> resendSave(String project, String save);

  /// Reads the held saves in the planner's line order.
  Future<List<HeldSave>> listHeldSaves(String project);

  /// Reads where the save [save] stands, by its id or by the `requestKey` it was sent with. One the planner does not
  /// hold is refused as `NeverTaken` when it surely never came and may be sent, as `NoLongerKept` when it was taken and
  /// has left, and as `SaveNotTold` when the planner cannot tell which.
  Future<SaveState> readSave(String project, String save);

  /// Drops a save of the board's held saves, as its id [save] names it, writing nothing; one that runs, was sent again
  /// or is gone is refused.
  Future<void> dropSave(String project, String save);

  /// Reads one issue and its last reader report.
  Future<IssueReply> getIssue(String project, String issue);

  /// Attaches [file] to [item], an issue or a story, as [name] of the media type [type], against the item's [version].
  /// It takes no key: one sent again after a lost answer may attach the file twice, so the item is read first.
  Future<AttachmentSaved> attachFile(
    String project,
    String item,
    Uint8List file, {
    required String name,
    required String type,
    required String version,
  });

  /// Fetches the file [attachment] of [item], an id that holds only for the version it was read with; which file came
  /// is told by its address alone.
  Future<AttachmentFile> fetchAttachment(String project, String item, String attachment);

  /// Takes [attachment] out of [item]'s text, against the item's [version]; the file stays at the tracker.
  Future<AttachmentRemoved> removeAttachment(String project, String item, String attachment, {required String version});
}

/// A fetched file: its bytes, and its address at the tracker without a query and a fragment, null where the answer
/// named none.
typedef AttachmentFile = ({Uint8List bytes, String? location});

/// The priorities a story may have, the highest first, as the planner names them.
const planningPriorities = ['Highest', 'High', 'Medium', 'Low', 'Lowest'];

/// The planner's labels every repository of a project carries, the only labels the planner sets on an item: the seven
/// topics, then the platforms of [planningPlatformLabels].
const planningTopicLabels = [
  'documentation',
  'security',
  'tests',
  'build',
  'dependencies',
  'performance',
  'usability',
  ...planningPlatformLabels,
];

/// The platform labels among [planningTopicLabels], which the Labels dialog shows apart from the topics; `windows`
/// includes WSL.
const planningPlatformLabels = ['windows', 'macos'];

/// The topic label [label] is, or null when it is none: a forge matches a label's name in any case, so `Tests` is the
/// topic label `tests`.
String? planningTopicLabelOf(String label) {
  final folded = label.toLowerCase();
  return planningTopicLabels.contains(folded) ? folded : null;
}

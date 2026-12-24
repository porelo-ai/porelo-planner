import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        AttachmentRemoved,
        AttachmentSaved,
        CorrectionConfirm,
        CorrectionPreview,
        CorrectionRequest,
        CorrectionSaved,
        EditSaved,
        HeldSave,
        IssueAdded,
        IssueFieldsRequest,
        IssueList,
        IssueReply,
        IssueTextRequest,
        IssueWorker,
        ItemsDirectoryRequest,
        ListIssueRequest,
        Move,
        MovePreview,
        Moves,
        MovesPreviewRequest,
        NewIssueRequest,
        PlannerClient,
        PriorityRequest,
        QueuedItemState,
        SaveQueued,
        SaveState,
        StoryIssuesRequest,
        StoryReply,
        StoryTextRequest,
        Tracker,
        WorkerRequest,
        WorkerSaved,
        Workflow;

import '../shared/client.dart';
import '../shared/directory_path.dart';
import '../shared/http/planner_connection.dart';
import '../shared/http/planner_wire.dart';
import '../shared/http/planning_json.dart';
import 'board_json.dart';
import '../shared/planning_limits.dart';
import 'board_models.dart';
import 'move_models.dart';
import 'planning_watch.dart';
import 'tracker_source.dart';
import '../shared/planning_load.dart';

class _Moves extends ChangeNotifier {
  void moved() => notifyListeners();
}

/// The board's reads and writes over HTTP, as the planner's REST description gives them.
class HttpTrackerSource extends ChangeNotifier implements TrackerSource, PlanningReconnect, PlanningLimited {
  /// Reads and writes over [connection], whose close ends the watches this source holds.
  HttpTrackerSource(this.connection) {
    _watches = PlannerWatches(
      eventsOf: connection.eventsOf,
      http: connection.http,
      loadStale: connection.loadStale,
      silence: connection.silence,
      backoff: connection.backoff,
      backoffMost: connection.backoffMost,
      changed: notifyListeners,
      boardMoved: _boardsMoved.moved,
      passOn: connection.events.tell,
    );
    connection.onClose(() {
      _closed = true;
      // The watches end first, so none opens its stream again on the client that is closed.
      _watches.close(const PlanningRefusal('PlannerUnreachable', {}, 'the connection to the planner was closed'));
    });
  }

  /// The way to the planner.
  final PlannerConnection connection;

  PlannerWire get _wire => connection.wire;

  @override
  String get label => connection.label;

  @override
  PlanningLimits get limits => connection.limits;

  late final PlannerWatches _watches;
  final _boardsMoved = _Moves();

  /// Tells when the planner's stream of a project brought a new board, so what it counts of the person's items may
  /// have changed.
  Listenable get boardsMoved => _boardsMoved;

  @override
  bool isReconnecting(String project) => _watches.isReconnecting(project);

  /// Whether the connection was closed, so a board read waiting for the planner's read asks no more.
  bool _closed = false;

  @override
  String toString() => 'HttpTrackerSource($label, ${connection.machine})';

  /// Whether a board read of [project] that the planner answered BoardLoading still has someone to show its progress
  /// to: the source is open and a watch of the project stands.
  bool _stillWatched(String project) => !_closed && _watches.watched(project);

  /// Answers the board at once and again on each new revision, from the planner's event stream, opened again after
  /// a lost connection until the watch is cancelled; a refusal, or a connection not restored within [silence], ends
  /// it with an error.
  @override
  Stream<BoardSnapshot> watchStories(String project) {
    return _watches.open(project);
  }

  @override
  Future<BoardSnapshot> planningWorkflow(String project) => _workflow(project);

  @override
  Future<StoryReply> getStory(String project, String story) async {
    final reply = await _wire.ofProject(
      project,
      (client) => client.getStory(project, _storyId(story)),
      revision: (answer) => answer.revision,
    );
    BoardJson.workersNamed(reply.story.issues);
    return reply;
  }

  @override
  Future<IssueList> listStoryIssues(String project, String story) async {
    final list = await _wire.ofProject(
      project,
      (client) => client.listStoryIssues(project, _storyId(story)),
      revision: (answer) => answer.revision,
    );
    BoardJson.workersNamed(list.issues);
    return list;
  }

  @override
  Future<String> setStoryIssues(
    String project,
    String story,
    List<String> issues,
    Map<String, String> seen, {
    String? requestKey,
  }) => _edited(
    project,
    (client) => client.setStoryIssues(
      project,
      _storyId(story),
      StoryIssuesRequest(
        requestKey: requestKey,
        issues: issues.map(_issueId).toList(),
        seen: PlanningJson.seenOf(seen),
      ),
    ),
  );

  @override
  Future<String> addUnlistedIssue(String project, String issue, Map<String, String> seen, {String? requestKey}) =>
      _edited(
        project,
        (client) => client.addUnlistedIssue(
          project,
          ListIssueRequest(
            requestKey: requestKey,
            issue: PlanningJson.checked('issue', issue, PlanningJson.trackerId),
            seen: PlanningJson.seenOf(seen),
          ),
        ),
      );

  @override
  Future<String> resendSave(String project, String save) =>
      _edited(project, (client) => client.resendSave(project, PlanningJson.checked('save', save, PlanningJson.saveId)));

  @override
  Future<List<HeldSave>> listHeldSaves(String project) async {
    final answer = await _wire.ofProject(project, (client) => client.listHeldSaves(project));
    // One without an id can be neither resent nor dropped.
    return List.unmodifiable(answer.saves.where((held) => held.id.isNotEmpty));
  }

  @override
  Future<SaveState> readSave(String project, String save) => _wire.ofProject(
    project,
    (client) => client.getSave(project, PlanningJson.checked('save', save, PlanningJson.saveName)),
  );

  @override
  Future<void> dropSave(String project, String save) => _wire.ofProject(
    project,
    (client) => client.dropSave(project, PlanningJson.checked('save', save, PlanningJson.saveId)),
  );

  @override
  Future<Tracker> setItemsDirectory(String project, String? directory, Map<String, String> seen) async {
    if (directory != null) {
      if (planningDirectoryFault(directory) case final fault?) {
        throw PlanningRefusal('ItemsDirectoryRefused', {'project': project}, fault);
      }
    }
    final answer = await _wire.ofProject(
      project,
      (client) => client.setItemsDirectory(
        project,
        ItemsDirectoryRequest(directory: directory, seen: PlanningJson.seenOf(seen)),
      ),
    );
    final tracker = answer.named;
    if (tracker == null) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a tracker it cannot name');
    }
    return tracker;
  }

  @override
  Future<IssueReply> getIssue(String project, String issue) async {
    final reply = await _wire.ofProject(
      project,
      (client) => client.getIssue(project, _issueId(issue)),
      revision: (answer) => answer.revision,
    );
    BoardJson.workersNamed([reply.issue.onBoard]);
    return reply;
  }

  @override
  Future<MovePreview> previewMoves(String project, List<Move> moves) async {
    // A preview the window cannot read must never let a move go out unasked.
    const unread = 'The planner did not answer a readable preview of the move.';
    final preview = await _wire.ofProject(
      project,
      (client) => BoardJson.orSaid(unread, client.previewMoves(project, MovesPreviewRequest(moves: moves))),
      revision: (answer) => answer.revision,
    );
    if (!PlanningJson.digestHex.hasMatch(preview.digest) ||
        !preview.targets.sound ||
        preview.targets.any((target) => !PlanningJson.versionId.hasMatch(target.version))) {
      throw const PlanningRefusal('BadAnswer', {}, unread);
    }
    return preview;
  }

  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<Move> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    const unread = 'The planner did not confirm the queued save and its items.';
    final queued = await _wire.ofProject(
      project,
      (client) => BoardJson.orSaid(
        unread,
        client.saveMoves(
          project,
          Moves(
            requestKey: requestKey,
            moves: moves,
            seen: PlanningJson.seenOf(seen),
            digest: digest,
            confirm: confirm,
          ),
        ),
      ),
    );
    final save = queued.save;
    // A save that changes nothing names no save and every item UNCHANGED; any item QUEUED names its save.
    if ((save != null && !PlanningJson.saveId.hasMatch(save)) ||
        queued.items.any(
          (item) =>
              !PlanningJson.issueId.hasMatch(item.id) ||
              (item.state != QueuedItemState.queued && item.state != QueuedItemState.unchanged),
        ) ||
        (save == null && queued.items.any((item) => item.state == QueuedItemState.queued))) {
      throw const PlanningRefusal('BadAnswer', {}, unread);
    }
    return queued;
  }

  @override
  Future<CorrectionPreview> previewCorrection(String project, CorrectionRequest correction) async {
    // A preview the window cannot read, or one of another change than asked, must never let a correction go out.
    const unread = 'The planner did not answer a readable preview of the correction.';
    final preview = await _wire.ofProject(
      project,
      (client) => BoardJson.orSaid(unread, client.previewCorrection(project, BoardJson.correction(correction))),
      revision: (answer) => answer.revision,
    );
    if (!PlanningJson.digestHex.hasMatch(preview.digest) ||
        !preview.targets.sound ||
        preview.targets.any((target) => !PlanningJson.versionId.hasMatch(target.version)) ||
        // Every call a repository's correction makes is shown before the person confirms it.
        preview.calls.length > LabelCallView.mostCalls ||
        !preview.calls.every((call) => call.readable) ||
        !preview.answers(correction)) {
      throw const PlanningRefusal('BadAnswer', {}, unread);
    }
    return preview;
  }

  @override
  Future<CorrectionSaved> saveCorrection(
    String project,
    CorrectionRequest correction,
    Map<String, String> seen, {
    required String digest,
    String? requestKey,
  }) => _wire.ofProject(project, (client) {
    final checked = BoardJson.correction(correction);
    return client.saveCorrection(
      project,
      CorrectionConfirm(
        requestKey: requestKey,
        seen: PlanningJson.seenOf(seen),
        story: checked.story,
        issue: checked.issue,
        repository: checked.repository,
        warning: checked.warning,
        choice: checked.choice,
        digest: PlanningJson.checked('digest', digest, PlanningJson.digestHex),
      ),
    );
  }, revision: (answer) => answer.revision);

  @override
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
  }) async {
    const unread = 'The planner did not confirm the new issue\'s id.';
    final added = await _wire.ofProject(
      project,
      (client) => BoardJson.orSaid(
        unread,
        client.createIssue(
          project,
          NewIssueRequest(
            requestKey: requestKey,
            repository: PlanningJson.checked('repository', repository, PlanningJson.projectName),
            title: title,
            mustBeTrue: mustBeTrue,
            size: size,
            worker: worker,
            seen: PlanningJson.seenOf(seen),
            proposedBy: proposedBy,
            confirm: confirm ? true : null,
          ),
        ),
      ),
      revision: (answer) => answer.revision,
    );
    if (!PlanningJson.issueId.hasMatch(added.id)) throw const PlanningRefusal('BadAnswer', {}, unread);
    return added;
  }

  @override
  Future<String> setPriority(
    String project,
    String story,
    String priority,
    Map<String, String> seen, {
    String? requestKey,
  }) async {
    if (!planningPriorities.contains(priority)) {
      throw PlanningRefusal('PriorityNotAllowed', {'story': story}, 'the priority is none of $planningPriorities');
    }
    final saved = await _wire.ofProject(
      project,
      (client) => client.setPriority(
        project,
        _storyId(story),
        PriorityRequest(requestKey: requestKey, priority: priority, seen: PlanningJson.seenOf(seen)),
      ),
      revision: (answer) => answer.revision,
    );
    return saved.revision;
  }

  @override
  Future<String> setIssuePriority(
    String project,
    String issue,
    String priority,
    Map<String, String> seen, {
    String? requestKey,
  }) async {
    if (!planningPriorities.contains(priority)) {
      throw PlanningRefusal('PriorityNotAllowed', {'issue': issue}, 'the priority is none of $planningPriorities');
    }
    return _edited(
      project,
      (client) => client.setIssueFields(
        project,
        _issueId(issue),
        IssueFieldsRequest(requestKey: requestKey, priority: priority, seen: PlanningJson.seenOf(seen)),
      ),
    );
  }

  @override
  Future<String> setLabels(
    String project,
    String item,
    List<String> labels,
    Map<String, String> seen, {
    required bool story,
    String? requestKey,
  }) async {
    final id = story ? _storyId(item) : _issueId(item);
    final asked = <String>{};
    for (final label in labels) {
      // The planner sets only the topic labels; a name outside them or given twice is never sent.
      if (!planningTopicLabels.contains(label) || !asked.add(label)) {
        throw PlanningRefusal('LabelNotAllowed', {
          'item': item,
          'label': planningTopicLabels.contains(label) ? label : PlanningJson.labelShown(label),
        }, 'the label is none of $planningTopicLabels, or named twice');
      }
    }
    final versions = PlanningJson.seenOf(seen);
    return _edited(
      project,
      (client) => story
          ? client.setStoryText(project, id, StoryTextRequest(requestKey: requestKey, labels: labels, seen: versions))
          : client.setIssueText(project, id, IssueTextRequest(requestKey: requestKey, labels: labels, seen: versions)),
    );
  }

  @override
  Future<WorkerSaved> setWorker(
    String project,
    String issue,
    String worker,
    Map<String, String> seen, {
    String? requestKey,
  }) => _wire.ofProject(
    project,
    (client) => client.setWorker(
      project,
      _issueId(issue),
      WorkerRequest(requestKey: requestKey, worker: worker, seen: PlanningJson.seenOf(seen)),
    ),
    revision: (answer) => answer.revision,
  );

  @override
  Future<String?> refreshProject(String project) async {
    final answer = await _wire.ofProject(
      project,
      (client) => client.refreshProject(project),
      // Null only for a tracked project that holds no board yet, whose read goes on and whose board comes on the watch.
      revision: (answer) => answer.revision ?? 'none yet',
      wait: connection.timeout,
    );
    return answer.revision;
  }

  /// It may read the whole project first, when no board is held yet or the project's files changed: it waits as long as
  /// a write does.
  @override
  Future<String> refreshItem(String project, String item) async {
    final answer = await _wire.ofProject(
      project,
      (client) => client.refreshItem(project, PlanningJson.checked('item', item, PlanningJson.itemId)),
      revision: (answer) => answer.revision,
    );
    return answer.revision;
  }

  @override
  Future<AttachmentSaved> attachFile(
    String project,
    String item,
    Uint8List file, {
    required String name,
    required String type,
    required String version,
  }) => _wire.ofProject(
    project,
    (client) => client.attachFile(
      project,
      PlanningJson.checked('item', item, PlanningJson.itemId),
      file,
      name: name,
      type: type,
      version: PlanningJson.checked('version', version, PlanningJson.versionId),
    ),
    revision: (answer) => answer.revision,
  );

  @override
  Future<AttachmentFile> fetchAttachment(String project, String item, String attachment) => _wire.fileOfProject(
    project,
    (client) => client.fetchAttachment(project, PlanningJson.checked('item', item, PlanningJson.itemId), attachment),
  );

  @override
  Future<AttachmentRemoved> removeAttachment(
    String project,
    String item,
    String attachment, {
    required String version,
  }) => _wire.ofProject(
    project,
    (client) => client.removeAttachment(
      project,
      PlanningJson.checked('item', item, PlanningJson.itemId),
      attachment,
      version: PlanningJson.checked('version', version, PlanningJson.versionId),
    ),
    revision: (answer) => answer.revision,
  );

  /// Makes a write that answers the board's revision after it.
  Future<String> _edited(String project, Future<EditSaved> Function(PlannerClient client) make) async =>
      (await _wire.ofProject(project, make, revision: (answer) => answer.revision)).revision;

  static String _storyId(String story) => PlanningJson.checked('story', story, PlanningJson.storyId);

  static String _issueId(String issue) => PlanningJson.checked('issue', issue, PlanningJson.issueId);

  /// The workflow alone: the window takes the board's stories from its stream and pages none.
  Future<BoardSnapshot> _workflow(String project) async {
    Workflow? answer;
    PlanningLoad? told;
    var movedAt = DateTime.now();
    while (answer == null) {
      try {
        answer = await _wire.ofProject<Workflow>(
          project,
          (client) => client.getWorkflow(project),
          revision: (answer) => answer.revision,
        );
      } on PlanningRefusal catch (refusal) {
        if (refusal.name != 'BoardLoading') rethrow;
        // The planner reads the board whole and holds none yet: the read is shown going on, and asked again after
        // the wait the planner names, until its board comes or the read is told no more.
        // Nobody shows the read any more: the caller is gone, so the answer is its own and nothing asks again.
        if (!_stillWatched(project)) rethrow;
        final load = PlanningJson.loadOf(refusal);
        final now = DateTime.now();
        if (load != null && !PlanningJson.sameLoad(load, told)) movedAt = now;
        if (now.difference(movedAt) >= connection.loadStale) rethrow;
        told = load ?? told;
        if (told != null) _watches.toldLoading(project, told);
        await Future<void>.delayed(PlanningJson.retryAfter(refusal));
        if (!_stillWatched(project)) rethrow;
      }
    }
    final snapshot = BoardSnapshot.workflow(answer);
    if (snapshot.tracker == null) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a workflow without a tracker it can name');
    }
    return snapshot;
  }
}

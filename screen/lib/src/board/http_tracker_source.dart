import 'dart:async';

import 'package:flutter/foundation.dart';

import '../shared/client.dart';
import '../shared/directory_path.dart';
import '../shared/http/planner_connection.dart';
import '../shared/http/planning_json.dart';
import 'board_json.dart';
import '../shared/http/project_calls.dart';
import '../shared/planning_limits.dart';
import 'board_models.dart';
import 'held_models.dart';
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
      calls: _calls,
      http: connection.http,
      loadStale: connection.loadStale,
      silence: connection.silence,
      backoff: connection.backoff,
      backoffMost: connection.backoffMost,
      changed: notifyListeners,
      boardMoved: _boardsMoved.moved,
      passOn: connection.events.tell,
      filesTold: connection.events.filesTold,
    );
    connection.onClose(() {
      _closed = true;
      // The watches end first, so none opens its stream again on the client that is closed.
      _watches.close(const PlanningRefusal('PlannerUnreachable', {}, 'the connection to the planner was closed'));
    });
  }

  /// The way to the planner.
  final PlannerConnection connection;

  ProjectCalls get _calls => connection.calls;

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
  Future<StoryDetail> getStory(String project, String story) async {
    final answer = await _calls.read(project, ['stories', PlanningJson.checked('story', story, PlanningJson.storyId)]);
    final StoryDetail detail;
    try {
      detail = StoryDetail.from(answer);
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered a story that cannot be read: ${error.message}',
      );
    }
    BoardJson.workersNamed(detail.story?.issues ?? const []);
    return detail;
  }

  @override
  Future<IssueList> listStoryIssues(String project, String story) async {
    final list = IssueList.from(
      await _calls.read(project, ['stories', PlanningJson.checked('story', story, PlanningJson.storyId), 'issues']),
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
  }) async {
    final answer = await _calls.write(
      project,
      ['stories', PlanningJson.checked('story', story, PlanningJson.storyId), 'issues'],
      {
        'requestKey': ?requestKey,
        'issues': [for (final issue in issues) PlanningJson.checked('issue', issue, PlanningJson.issueId)],
        'seen': PlanningJson.seenOf(seen),
      },
      method: 'PUT',
    );
    return answer['revision'] as String;
  }

  @override
  Future<String> addUnlistedIssue(String project, String issue, Map<String, String> seen, {String? requestKey}) async {
    final answer = await _calls.write(
      project,
      ['items'],
      {
        'requestKey': ?requestKey,
        'issue': PlanningJson.checked('issue', issue, PlanningJson.trackerId),
        'seen': PlanningJson.seenOf(seen),
      },
    );
    return answer['revision'] as String;
  }

  @override
  Future<String> resendSave(String project, String save) async {
    final answer = await _calls.write(project, [
      'saves',
      PlanningJson.checked('save', save, PlanningJson.saveId),
      'resend',
    ], null);
    return answer['revision'] as String;
  }

  /// Reads `GET /projects/{project}/saves`: the held saves in the planner's line order; an answer that cannot be read
  /// is the planner's `BadAnswer`.
  @override
  Future<List<HeldSave>> listHeldSaves(String project) async {
    final answer = await _calls.read(project, ['saves'], revision: false);
    try {
      final rows = answer['saves'];
      if (rows is! List) throw const FormatException('the answer names no list of saves');
      final saves = <HeldSave>[];
      for (final row in rows) {
        if (row is! Map<String, dynamic>) throw const FormatException('a held save is no object');
        final held = HeldSave.from(row);
        if (held.id.isNotEmpty) saves.add(held);
      }
      return List.unmodifiable(saves);
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered held saves that cannot be read: ${error.message}',
      );
    }
  }

  /// Reads `GET /projects/{project}/saves/{save}`; an answer that is no save state is the planner's `BadAnswer`.
  @override
  Future<SaveState> readSave(String project, String save) async {
    final answer = await _calls.read(project, [
      'saves',
      PlanningJson.checked('save', save, PlanningJson.saveName),
    ], revision: false);
    if (answer['id'] is! String || answer['state'] is! String) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a save state that cannot be read');
    }
    return SaveState.from(answer);
  }

  @override
  Future<void> dropSave(String project, String save) async {
    await _calls.write(
      project,
      ['saves', PlanningJson.checked('save', save, PlanningJson.saveId)],
      null,
      method: 'DELETE',
      answers: false,
    );
  }

  @override
  Future<BoardTracker> setItemsDirectory(String project, String? directory, Map<String, String> seen) async {
    if (directory != null) {
      if (planningDirectoryFault(directory) case final fault?) {
        throw PlanningRefusal('ItemsDirectoryRefused', {'project': project}, fault);
      }
    }
    final answer = await _calls.write(
      project,
      ['tracker', 'items'],
      {'directory': directory, 'seen': PlanningJson.seenOf(seen)},
      method: 'PUT',
      revision: false,
    );
    final tracker = BoardTracker.from(answer);
    if (tracker == null) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a tracker it cannot name');
    }
    return tracker;
  }

  @override
  Future<IssueDetail> getIssue(String project, String issue) async {
    final detail = IssueDetail.from(
      await _calls.read(project, ['issues', PlanningJson.checked('issue', issue, PlanningJson.issueId)]),
    );
    BoardJson.workersNamed([?detail.issue]);
    return detail;
  }

  @override
  Future<MovePreview> previewMoves(String project, List<BoardMove> moves) async {
    final answer = await _calls.write(
      project,
      ['moves', 'preview'],
      {
        'moves': [for (final move in moves) move.toMap()],
      },
    );
    final preview = MovePreview.from(answer);
    // A preview the window cannot read must never let a move go out unasked.
    if (!PlanningJson.digestHex.hasMatch(preview.digest) ||
        planningTargets(answer['targets']) == null ||
        preview.targets.values.any((version) => !PlanningJson.versionId.hasMatch(version)) ||
        answer['issues'] is! List ||
        answer['warnings'] is! List ||
        (answer['warnings'] as List).any((warning) => warning is! Map<String, dynamic>)) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not answer a readable preview of the move.');
    }
    return preview;
  }

  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<BoardMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    final answer = await _calls.write(
      project,
      ['moves'],
      {
        'requestKey': ?requestKey,
        'seen': PlanningJson.seenOf(seen),
        'moves': [for (final move in moves) move.toMap()],
        'digest': digest,
        'confirm': confirm,
      },
      revision: false,
    );
    final save = answer['save'];
    final items = answer['items'];
    // A save that changes nothing names no save and every item UNCHANGED; any item QUEUED names its save.
    if ((save != null && (save is! String || !PlanningJson.saveId.hasMatch(save))) ||
        items is! List ||
        items.any(
          (item) =>
              item is! Map<String, dynamic> ||
              item['id'] is! String ||
              !PlanningJson.issueId.hasMatch(item['id'] as String) ||
              (item['state'] != 'QUEUED' && item['state'] != 'UNCHANGED'),
        ) ||
        (save == null && items.any((item) => (item as Map<String, dynamic>)['state'] == 'QUEUED'))) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not confirm the queued save and its items.');
    }
    // Every task a confirmed save stopped must be ended, so an answer that names them unreadably is refused whole.
    if (!PlanningJson.stoppedReadable(answer['stopped'])) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not say which runs the save stopped.');
    }
    return SaveQueued.from(answer);
  }

  @override
  Future<CorrectionPreview> previewCorrection(String project, ItemCorrection correction) async {
    final answer = await _calls.write(project, ['corrections', 'preview'], BoardJson.correction(correction));
    final preview = CorrectionPreview.from(answer);
    // A preview the window cannot read, or one of another change than asked, must never let a correction go out.
    if (!PlanningJson.digestHex.hasMatch(preview.digest) ||
        planningTargets(answer['targets']) == null ||
        preview.targets.values.any((version) => !PlanningJson.versionId.hasMatch(version)) ||
        answer['to'] is! String ||
        answer['from'] is! String ||
        // Every call a repository's correction makes is shown before the person confirms it.
        LabelCall.readAll(answer['calls']) == null ||
        !preview.answers(correction)) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not answer a readable preview of the correction.');
    }
    return preview;
  }

  @override
  Future<CorrectionSaved> saveCorrection(
    String project,
    ItemCorrection correction,
    Map<String, String> seen, {
    required String digest,
    String? requestKey,
  }) async {
    final answer = await _calls.write(
      project,
      ['corrections'],
      {
        'requestKey': ?requestKey,
        ...BoardJson.correction(correction),
        'seen': PlanningJson.seenOf(seen),
        'digest': PlanningJson.checked('digest', digest, PlanningJson.digestHex),
      },
    );
    if ((answer['revision'] as String).trim().isEmpty) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not confirm the saved revision.');
    }
    return CorrectionSaved.from(answer);
  }

  @override
  Future<IssueAdded> createIssue(
    String project,
    String repository,
    String title,
    String mustBeTrue,
    String? size,
    Map<String, String> seen, {
    IssueWorker worker = IssueWorker.agent,
    String? proposedBy,
    bool confirm = false,
    String? requestKey,
  }) async {
    final answer = await _calls.write(
      project,
      ['issues'],
      {
        'requestKey': ?requestKey,
        'repository': PlanningJson.checked('repository', repository, PlanningJson.projectName),
        'title': title,
        'mustBeTrue': mustBeTrue,
        'size': ?size,
        'worker': worker.wire,
        'seen': PlanningJson.seenOf(seen),
        'proposedBy': ?proposedBy,
        if (confirm) 'confirm': true,
      },
    );
    final id = answer['id'];
    if (id is! String || !PlanningJson.issueId.hasMatch(id)) {
      throw const PlanningRefusal('BadAnswer', {}, 'The planner did not confirm the new issue\'s id.');
    }
    return IssueAdded(id: id, revision: answer['revision'] as String);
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
    final answer = await _calls.write(
      project,
      ['stories', PlanningJson.checked('story', story, PlanningJson.storyId), 'priority'],
      {'requestKey': ?requestKey, 'priority': priority, 'seen': PlanningJson.seenOf(seen)},
      method: 'PUT',
    );
    return answer['revision'] as String;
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
    final answer = await _calls.write(
      project,
      ['issues', PlanningJson.checked('issue', issue, PlanningJson.issueId), 'fields'],
      {'requestKey': ?requestKey, 'priority': priority, 'seen': PlanningJson.seenOf(seen)},
      method: 'PUT',
    );
    return answer['revision'] as String;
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
    final id = story
        ? PlanningJson.checked('story', item, PlanningJson.storyId)
        : PlanningJson.checked('issue', item, PlanningJson.issueId);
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
    final answer = await _calls.write(
      project,
      [story ? 'stories' : 'issues', id, 'text'],
      {'requestKey': ?requestKey, 'labels': labels, 'seen': PlanningJson.seenOf(seen)},
      method: 'PUT',
    );
    return answer['revision'] as String;
  }

  @override
  Future<WorkerSaved> setWorker(
    String project,
    String issue,
    IssueWorker worker,
    Map<String, String> seen, {
    String? requestKey,
  }) async {
    final answer = await _calls.write(
      project,
      ['issues', PlanningJson.checked('issue', issue, PlanningJson.issueId), 'worker'],
      {'requestKey': ?requestKey, 'worker': worker.wire, 'seen': PlanningJson.seenOf(seen)},
      method: 'PUT',
    );
    return WorkerSaved(revision: answer['revision'] as String);
  }

  @override
  Future<String?> refreshProject(String project) async {
    // Its revision is checked here: null only for a tracked project that holds no board yet, whose read goes on and
    // whose board comes on the watch.
    final answer = await _calls.http.call('POST', _calls.uri(project, const ['refresh']), null, revision: false);
    final revision = answer['revision'];
    if (!answer.containsKey('revision') || revision != null && (revision is! String || revision.trim().isEmpty)) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner\'s answer is not a JSON object with a revision');
    }
    return revision as String?;
  }

  @override
  Future<String> refreshItem(String project, String item) async {
    final uri = _calls.uri(project, ['items', PlanningJson.checked('item', item, PlanningJson.itemId), 'refresh']);
    // It may read the whole project first, when no board is held yet or the project's files changed: it waits as
    // long as a write does.
    final answer = await _calls.http.call('POST', uri, null, wait: connection.writeTimeout);
    return answer['revision'] as String;
  }

  /// The workflow alone: the window takes the board's stories from its stream and pages none.
  Future<BoardSnapshot> _workflow(String project) async {
    Map<String, dynamic>? answer;
    PlanningLoad? told;
    var movedAt = DateTime.now();
    while (answer == null) {
      try {
        answer = await _calls.read(project, ['workflow']);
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
    final workflow = answer;
    final BoardSnapshot snapshot;
    try {
      snapshot = BoardSnapshot.from({...workflow, 'stories': <Object>[]});
    } on FormatException catch (error) {
      // A task whose role cannot be read, which the contract requires, refuses the whole board.
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered a board that cannot be read: ${error.message}',
      );
    }
    if (snapshot.tracker == null) {
      throw const PlanningRefusal('BadAnswer', {}, 'the planner answered a workflow without a tracker it can name');
    }
    return snapshot;
  }
}

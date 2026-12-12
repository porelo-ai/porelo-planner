import 'dart:async';

import 'package:flutter/foundation.dart';

import '../client.dart';
import '../models.dart';
import '../plan/plan_durations.dart';
import '../plan/plan_events.dart';
import '../plan/plan_read.dart';
import '../project_work.dart';
import '../story_work_order.dart';
import 'planning_data.dart';
import 'planning_moves.dart';
import 'refusal.dart';
import 'story_work.dart';

/// One provider's planning kept in memory: a whole board per project, answering as the daemon answers.
///
/// A test or a rehearsal sets what the provider does next: refuse, hold a save, fail a watch or change a board.
class MockPlanningSource implements PlanningSource, PlanningProjectWork, PlanningPlan {
  /// Takes the provider's name for a person.
  MockPlanningSource([this.label = 'mock']);

  /// The running work each project answers, as `getProjectWork` answers it; a project without one is refused.
  final Map<String, Map<String, dynamic>> projectWork = {};

  /// The plan each project answers, as getPlan answers it with its placements; a project without one is refused.
  final Map<String, Map<String, dynamic>> plans = {};

  /// How often a plan was read; while [planUnreachable] a read is refused as the planner's being away, and while
  /// [planReadError] is set a read throws it.
  int planReads = 0;
  bool planUnreachable = false;
  Object? planReadError;

  /// Each story order sent, in the order sent.
  final List<List<String>> planOrders = [];

  @override
  Future<PlanRead> readPlan(String project) async {
    planReads++;
    if (planUnreachable) throw PlanningRefusal('PlannerUnreachable', const {}, 'The planner cannot be reached.');
    if (planReadError case final error?) throw error;
    return switch (plans[project]) {
      final answer? => PlanRead.from(answer),
      null => throw PlanningRefusal('NoPlan', const {}, 'The mock serves no plan of $project.'),
    };
  }

  /// Takes [stories] as the plan's order as the planner does: a stale [seen] is refused as `PlanChanged`; the plan's
  /// stories are kept in that order, one revision on. The mock places nothing anew.
  @override
  Future<void> orderPlan(String project, List<String> stories, int seen) async {
    final answer = plans[project];
    if (answer == null) throw PlanningRefusal('NoPlan', const {}, 'The mock serves no plan of $project.');
    if (answer['revision'] != seen) {
      throw PlanningRefusal('PlanChanged', const {}, 'The plan changed since the revision seen.');
    }
    planOrders.add([...stories]);
    final byId = {
      for (final story in (answer['stories'] as List).cast<Map<String, dynamic>>()) story['story'] as String: story,
    };
    answer
      ..['stories'] = [for (final id in stories) ?byId[id]]
      ..['revision'] = seen + 1;
  }

  /// The rows of the view `durations` each project answers: repository (null for the project's own), size and the
  /// 80th percentile in minutes.
  final Map<String, List<List<Object?>>> durations = {};

  @override
  Future<PlanDurations> readDurations(String project) async {
    if (durationsRefused[project] case final refused?) throw refused;
    return PlanDurations.fromRows(durations[project] ?? const []);
  }

  /// The events each project's plan answers, oldest first, as getPlanEvents answers them.
  final Map<String, List<Map<String, dynamic>>> planEvents = {};

  /// The oldest revision each project still keeps; an older `since` is refused as `RevisionGone`.
  final Map<String, int> planEventsOldest = {};

  /// How many events a page holds.
  int planEventsPage = 50;

  /// A refusal each project's events are answered with instead of its events.
  final Map<String, PlanningRefusal> planEventsRefused = {};

  /// A refusal each project's durations are answered with instead of its durations.
  final Map<String, PlanningRefusal> durationsRefused = {};

  /// Answers the events of [project] from [since], [planEventsPage] at a time, as the planner pages them.
  @override
  Future<PlanEventsPage> readPlanEvents(String project, {required int since}) async {
    if (planEventsRefused[project] case final refused?) throw refused;
    final oldest = planEventsOldest[project];
    if (since < 1) throw PlanningRefusal('InvalidName', const {}, 'A revision is a whole number from 1 on.');
    if (oldest != null && since < oldest) {
      throw PlanningRefusal('RevisionGone', {'oldest': oldest}, 'The mock keeps the plan from revision $oldest.');
    }
    final kept = [
      for (final event in planEvents[project] ?? const <Map<String, dynamic>>[])
        if (since <= (event['revision'] as int)) event,
    ];
    final page = kept.take(planEventsPage).toList();
    return PlanEventsPage.from({'events': page, if (kept.length > page.length) 'next': kept[page.length]['revision']});
  }

  /// Renames the plan of [project] as the planner does: a stale [seen] is refused as `PlanChanged`, a name outside
  /// its rules as `InvalidInput`; the rename takes the plan one revision on.
  @override
  Future<PlanRead> renamePlan(String project, String name, int seen) async {
    final answer = plans[project];
    if (answer == null) throw PlanningRefusal('NoPlan', const {}, 'The mock serves no plan of $project.');
    if (answer['revision'] != seen) {
      throw PlanningRefusal('PlanChanged', const {}, 'The plan changed since the revision seen.');
    }
    final kept = name.trim();
    if (!planNameAllowed(kept)) {
      throw PlanningRefusal('InvalidInput', const {}, "A plan's name is 1 to 120 characters on one line.");
    }
    answer
      ..['name'] = kept
      ..['revision'] = seen + 1;
    return PlanRead.from({...answer}..remove('placements'));
  }

  @override
  Future<ProjectWorkRead> readProjectWork(String project) async => switch (projectWork[project]) {
    final answer? => ProjectWorkRead.from(answer),
    null => throw PlanningRefusal('NoProjectWork', const {}, 'The mock serves no running work of $project.'),
  };

  @override
  final String label;

  /// Whether this provider predates planning, so every planning call is unsupported.
  bool unsupported = false;

  /// Whole boards that a test can replace independently per project.
  final Map<String, Map<String, dynamic>> boards = {};
  final _changes = StreamController<(String, Map<String, dynamic>)>.broadcast();

  /// A failure of every planning call, supplied by a test.
  Object? failure;

  /// A refusal of saves without failing the board's watch.
  Object? moveFailure;

  /// A story whose saves are refused while unrelated saves go through.
  String? refusedStory;

  /// Detail attached to that refused story.
  String refusalDetail = '';

  /// A save held until the test completes it, so a write is in flight without a timer.
  Completer<void>? moveGate;

  /// A save answer held until the test completes it.
  Completer<void>? moveHeld;

  /// Saves received, each with its project, moves, versions seen, digest and confirmation.
  final List<Map<String, dynamic>> moveCalls = [];

  /// The number of watches open now.
  int watchers = 0;

  /// A refusal of every detail read, independent of the board watch.
  Object? detailFailure;

  /// Failures of single detail reads, by part: `Story`, `Issue list` or `Issue`.
  final Map<String, Object> partFailures = {};

  /// A story read a test answers itself, such as a delayed one.
  Future<PlanStoryDetail> Function(String project, String story)? readStory;

  /// An issue-list read a test answers itself.
  Future<PlanIssueList> Function(String project, String story)? readIssues;

  /// Revision-checked work decisions on the same boards, with their calls observable.
  late final work = MockStoryWork(board, push);

  /// Told each start this provider confirmed, with its project and the work it started.
  void Function(String project, Map<String, dynamic> work)? onStarted;

  /// Told each task the mock's planner started itself: its project, story, offer, task and container.
  void Function(String project, String story, String offer, String task, String container)? onTaskStarted;

  /// The current board of [project], a fresh one on first read.
  Map<String, dynamic> board(String project) {
    if (unsupported) throw const PlanningUnsupported('this backend has no planning');
    if (failure case final failure?) throw failure;
    return boards.putIfAbsent(project, mockPlanningBoard);
  }

  /// Replaces [project]'s whole board and shows it on exactly that project's watches.
  void push(String project, Map<String, dynamic> board) {
    boards[project] = board;
    _changes.add((project, board));
  }

  /// Names [least] as the lowest priority [story] of [project] may be set to, as the planner reports it from the
  /// story's open issues, and shows the board.
  void leastPriorityOf(String project, String story, String least) {
    final current = board(project);
    push(project, {
      ...current,
      'stories': [
        for (final record in (current['stories'] as List).cast<Map<String, dynamic>>())
          record['id'] == story ? {...record, 'leastPriority': least} : record,
      ],
    });
  }

  /// Fails every watch with [error].
  void fail(Object error) => _changes.addError(error);

  /// Ends every watch without another board.
  Future<void> end() => _changes.close();

  /// Whether the watches have ended.
  bool get ended => _changes.isClosed;

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    final proposal = await proposeStoryWork(request.project, request.story, request.to, issues: request.issues);
    final answer = work.call('StartStoryWork', request.toMap());
    // The mock's planner starts each offer itself, as the planner does, unless the test said otherwise.
    final starts = <Map<String, dynamic>>[];
    for (final each in (answer['tasks'] as List).cast<Map<String, dynamic>>()) {
      final offer = each['offer'] as String;
      if (work.startAnswers[offer] case final said?) {
        starts.add(said);
        continue;
      }
      if (work.holdStarts) {
        starts.add({'offer': offer, 'key': offer, 'state': 'waiting', 'waitsOn': 'startsHeld'});
        continue;
      }
      final result = work.startTask(request.project, request.story, PlanningTaskOrder.from(each));
      onStarted?.call(request.project, result['work'] as Map<String, dynamic>);
      onTaskStarted?.call(
        request.project,
        request.story,
        offer,
        result['task'] as String,
        result['container'] as String,
      );
      starts.add({
        'offer': offer,
        'key': offer,
        'state': 'started',
        'container': result['container'],
        'machine': 'mock',
      });
    }
    return StoryWorkOrder.from({...answer, 'starts': starts}, request: request, proposal: proposal);
  }

  /// Where a local project's planning goes back to when its directory is chosen as null.
  String defaultItemsDirectory = '/home/mock/.local/share/porelo-planner/items';

  /// The directories the planner refuses, each with its words, as a missing one or a link is refused.
  final Map<String, String> refusedDirectories = {};

  /// Every directory asked for, each with its project and the versions seen, in order; null for the default.
  final List<(String, String?, Map<String, String>)> directoryCalls = [];

  /// Keeps the directory of a local project's board, as the planner does, and shows the board with it; a project
  /// whose board names no local tracker is not offered the call.
  @override
  Future<PlanningTracker> setItemsDirectory(String project, String? directory, Map<String, String> seen) async {
    final current = board(project);
    directoryCalls.add((project, directory, Map.unmodifiable(seen)));
    if (PlanningTracker.from(current['tracker'])?.local != true) {
      throw PlanningRefusal('NotOffered', {'project': project}, 'This planner keeps no directory for $project.', true);
    }
    if (directory != null) {
      if (planningDirectoryFault(directory) case final fault?) {
        throw PlanningRefusal('ItemsDirectoryRefused', {'project': project}, fault);
      }
    }
    if (refusedDirectories[directory] case final words?) {
      throw PlanningRefusal('ItemsDirectoryRefused', {'project': project, 'directory': directory!}, words);
    }
    final items = directory ?? defaultItemsDirectory;
    push(project, {
      ...current,
      'tracker': {'kind': 'local', 'items': items, 'default': defaultItemsDirectory},
    });
    return PlanningTracker.local(items, defaultItemsDirectory);
  }

  /// The projects asked to fetch their repositories, in order.
  final List<String> refreshes = [];

  @override
  Future<String?> refreshProject(String project) async {
    final current = board(project);
    refreshes.add(project);
    return current['revision'] as String? ?? '';
  }

  /// The items asked to be read anew, each with its project, in order.
  final List<(String, String)> itemRefreshes = [];

  /// Reads nothing anew, since the mock holds the board itself; answers the board's revision.
  @override
  Future<String> refreshItem(String project, String item) async {
    final current = board(project);
    itemRefreshes.add((project, item));
    return current['revision'] as String? ?? '';
  }

  /// The ideas offered a discussion, each with its project, in order.
  final List<(String, String)> ideas = [];

  @override
  Future<PlanningDiscussion> discussIdea(String project, String idea, {String? agent, String? model}) async {
    board(project);
    ideas.add((project, idea));
    final offer = work.nextOffer();
    return PlanningDiscussion(
      _discussion(offer, idea, agent ?? 'codex', model ?? 'mock-model'),
      PlanningStartedTask.from(work.startOf(offer)),
    );
  }

  PlanningTaskOrder _discussion(String offer, String idea, String agent, String model) {
    return PlanningTaskOrder.from({
      'offer': offer,
      'kind': 'discussion',
      'opensTerminal': true,
      'issues': <String>[],
      'agent': agent,
      'model': model,
      'mode': 'AGENT',
      // It reads every repository of the project and reports the idea back, with no workspace of its own.
      'readOnly': true,
      'allRepositories': true,
      'rights': ['report'],
      'readLanded': <String>[],
      'projectServices': true,
      'screenGiven': true,
      'prompt': 'Discuss this idea with the person, change nothing, and once they agree report it back.\n\n$idea',
    });
  }

  /// Previews asked of it, each with its project and moves.
  final List<Map<String, dynamic>> previewCalls = [];

  @override
  Future<PlanningMovePreview> previewMoves(String project, List<PlanningMove> moves) async {
    final listed = moves.map((move) => move.toMap()).toList();
    previewCalls.add({'project': project, 'moves': listed});
    return PlanningMovePreview.from(previewPlanningMove(board(project), {'moves': listed}));
  }

  @override
  Future<PlanningMoveResult> saveMoves(
    String project,
    List<PlanningMove> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
  }) async {
    final listed = moves.map((move) => move.toMap()).toList();
    moveCalls.add({'project': project, 'moves': listed, 'seen': seen, 'digest': digest, 'confirm': confirm});
    final previewed = previewPlanningMove(board(project), {'moves': listed});
    mockCheckSeen(board(project), seen, [
      for (final target in (previewed['targets'] as List).cast<Map<String, dynamic>>()) target['id'] as String,
    ]);
    if (previewed['digest'] != digest) throw mockRefusal('PreviewChanged', const {});
    if (moveGate case final gate?) await gate.future;
    if (moveHeld case final held?) await held.future;
    if (refusedStory != null && listed.any((move) => move['story'] == refusedStory)) {
      throw mockRefusal('org.fuin.porelo.Tasks1.WorkNotAllowed', {'story': refusedStory, 'detail': refusalDetail});
    }
    if (moveFailure case final failure?) throw failure;
    final moved = applyPlanningMove(board(project), {'moves': listed, 'confirm': confirm});
    // Shown on the watch as the planner shows a save; the answer comes apart from it.
    push(project, moved);
    return PlanningMoveResult.from({'revision': moved['revision'], 'moved': moved['moved']});
  }

  /// New issues asked of it, each with its project, repository, title, what must be true, size, worker and versions
  /// seen.
  final List<Map<String, dynamic>> issueCalls = [];

  /// Adds an idea outside any story, numbered after its repository's issues, and shows the saved board.
  @override
  Future<PlanningIssueAdded> createIssue(
    String project,
    String repository,
    String title,
    String mustBeTrue,
    String? size,
    Map<String, String> seen, {
    IssueWorker worker = IssueWorker.agent,
    String? task,
    bool confirm = false,
  }) async {
    issueCalls.add({
      'project': project,
      'repository': repository,
      'title': title,
      'mustBeTrue': mustBeTrue,
      'size': size,
      'worker': worker.wire,
      'seen': seen,
      'task': task,
    });
    final current = board(project);
    // A new issue in no story changes no item that stands.
    mockCheckSeen(current, seen, const []);
    if (moveFailure case final failure?) throw failure;
    final numbers = <String, int>{};
    final counts = <String, int>{};
    final issues = [
      for (final story in (current['stories'] as List).cast<Map<String, dynamic>>())
        ...(story['issues'] as List? ?? const []).cast<Map<String, dynamic>>(),
      ...(current['issues'] as List? ?? const []).cast<Map<String, dynamic>>(),
    ];
    for (final issue in issues) {
      if (issue['repository'] != repository) continue;
      final match = RegExp(r'^([A-Z]{1,4})([0-9]{1,5})').firstMatch(issue['id'] as String);
      if (match == null) continue;
      final number = int.parse(match.group(2)!);
      if (number > (numbers[match.group(1)!] ?? 0)) numbers[match.group(1)!] = number;
      counts.update(match.group(1)!, (count) => count + 1, ifAbsent: () => 1);
    }
    if (numbers.isEmpty) throw mockRefusal('IssueNotAllowed', {'field': '', 'reason': 'no prefix for $repository'});
    // An issue moved in from another repository keeps its prefix, so the repository's own is the one most carry.
    final prefix = counts.entries.reduce((most, each) => each.value > most.value ? each : most).key;
    final id = '$prefix${(numbers[prefix]! + 1).toString().padLeft(2, '0')}';
    final next = '${current['revision']}:added';
    push(project, {
      ...current,
      'revision': next,
      'issues': [
        ...(current['issues'] as List? ?? const []).cast<Map<String, dynamic>>(),
        {
          'id': id,
          'repository': repository,
          'title': title,
          'state': 'New',
          'size': size,
          'blockedBy': <String>[],
          'waitsOn': <Map<String, dynamic>>[],
          'parent': null,
          'link': 'https://example.org/issues/$id',
          'worker': worker.wire,
          'whatMustBeTrue': mustBeTrue,
          'subIssues': <String>[],
          'text': '**What must be true.** $mustBeTrue\n',
          'atWork': false,
          'needsYou': false,
          'readingStopped': false,
          'noRunHere': false,
          'attention': 'NONE',
        },
      ],
    });
    return PlanningIssueAdded(id: id, revision: next);
  }

  /// Priorities asked of it, each with its project, story, priority and versions seen.
  final List<Map<String, dynamic>> priorityCalls = [];

  /// Sets the story's priority as the planner does and shows the board at a new revision; the same priority answers
  /// the revision it was asked at.
  @override
  Future<String> setPriority(String project, String story, String priority, Map<String, String> seen) async {
    priorityCalls.add({'project': project, 'story': story, 'priority': priority, 'seen': seen});
    if (moveGate case final gate?) await gate.future;
    final current = board(project);
    mockCheckSeen(current, seen, [story]);
    if (!planningPriorities.contains(priority)) throw mockRefusal('PriorityNotAllowed', {'story': story});
    if (moveFailure case final failure?) throw failure;
    final stories = (current['stories'] as List).cast<Map<String, dynamic>>();
    final found = stories.where((record) => record['id'] == story).firstOrNull;
    if (found == null) throw mockRefusal('NoSuchStory', {'story': story});
    if (found['priority'] == priority) return current['revision'] as String;
    // As the planner: never below the highest priority of the story's open issues, which the board names.
    final least = found['leastPriority'];
    if (least is String && planningPriorities.indexOf(priority) > planningPriorities.indexOf(least)) {
      throw mockRefusal('MoveNotAllowed', {
        'item': story,
        'reason': '$story cannot have a lower priority than its open issues.',
      });
    }
    final next = '${current['revision']}:priority';
    push(project, {
      ...current,
      'revision': next,
      'stories': [
        for (final record in stories)
          if (identical(record, found)) {...record, 'priority': priority} else record,
      ],
    });
    return next;
  }

  /// Issue priorities asked of it, each with its project, issue, priority and versions seen.
  final List<Map<String, dynamic>> issuePriorityCalls = [];

  /// Sets an issue's priority as the planner does, raising its story when the issue's is higher, and shows the board
  /// at a new revision; the same priority answers the revision it was asked at.
  @override
  Future<String> setIssuePriority(String project, String issue, String priority, Map<String, String> seen) async {
    issuePriorityCalls.add({'project': project, 'issue': issue, 'priority': priority, 'seen': seen});
    if (moveGate case final gate?) await gate.future;
    final current = board(project);
    mockCheckSeen(current, seen, [issue]);
    if (!planningPriorities.contains(priority)) throw mockRefusal('PriorityNotAllowed', {'issue': issue});
    if (moveFailure case final failure?) throw failure;
    final stories = (current['stories'] as List).cast<Map<String, dynamic>>();
    final loose = (current['issues'] as List? ?? const []).cast<Map<String, dynamic>>();
    final story = stories
        .where((record) => (record['issues'] as List? ?? const []).any((each) => (each as Map)['id'] == issue))
        .firstOrNull;
    final issues = story == null ? loose : (story['issues'] as List).cast<Map<String, dynamic>>();
    final found = issues.where((record) => record['id'] == issue).firstOrNull;
    if (found == null) throw mockRefusal('NoSuchIssue', {'issue': issue});
    if (found['priority'] == priority) return current['revision'] as String;
    // As the planner: a priority above its story's raises the story in the same save.
    final raised =
        story != null &&
        (story['priority'] is! String ||
            planningPriorities.indexOf(priority) < planningPriorities.indexOf(story['priority'] as String));
    List<Map<String, dynamic>> withPriority(List<Map<String, dynamic>> list) => [
      for (final each in list)
        if (identical(each, found)) {...each, 'priority': priority} else each,
    ];
    final next = '${current['revision']}:issue-priority';
    push(project, {
      ...current,
      'revision': next,
      'stories': [
        for (final record in stories)
          if (identical(record, story))
            {...record, if (raised) 'priority': priority, 'issues': withPriority(issues)}
          else
            record,
      ],
      if (story == null) 'issues': withPriority(loose),
    });
    return next;
  }

  /// Correction previews asked of it, each with its project and correction.
  final List<Map<String, dynamic>> correctionPreviews = [];

  /// Correction saves asked of it, each with its project, correction, versions seen and digest.
  final List<Map<String, dynamic>> correctionCalls = [];

  @override
  Future<PlanningCorrectionPreview> previewCorrection(String project, PlanningCorrection correction) async {
    correctionPreviews.add({'project': project, 'correction': correction.toMap()});
    return PlanningCorrectionPreview.from(previewPlanningCorrection(board(project), correction.toMap()));
  }

  /// Saves the correction as the planner does and shows the board at a new revision.
  @override
  Future<PlanningCorrectionSaved> saveCorrection(
    String project,
    PlanningCorrection correction,
    Map<String, String> seen, {
    required String digest,
  }) async {
    correctionCalls.add({'project': project, 'correction': correction.toMap(), 'seen': seen, 'digest': digest});
    if (moveGate case final gate?) await gate.future;
    final next = applyPlanningCorrection(board(project), correction.toMap(), seen, digest);
    if (moveFailure case final failure?) throw failure;
    push(project, next);
    return PlanningCorrectionSaved.from({'revision': next['revision']});
  }

  /// Labels changes asked of it, each with its project, item, whether it is a story, the labels and versions seen.
  final List<Map<String, dynamic>> labelsCalls = [];

  /// A refusal of the next labels changes, set by a test.
  Object? labelsFailure;

  @override
  Future<String> setLabels(
    String project,
    String item,
    List<String> labels,
    Map<String, String> seen, {
    required bool story,
  }) async {
    labelsCalls.add({'project': project, 'item': item, 'story': story, 'labels': labels, 'seen': seen});
    if (labelsFailure ?? moveFailure case final failure?) throw failure;
    final current = board(project);
    final next = applyPlanningLabels(current, item, labels, seen, story: story);
    if (next['revision'] != current['revision']) push(project, next);
    return next['revision'] as String;
  }

  /// Worker changes asked of it, each with its project, issue, worker and versions seen.
  final List<Map<String, dynamic>> workerCalls = [];

  @override
  Future<PlanningWorkerSaved> setWorker(
    String project,
    String issue,
    IssueWorker worker,
    Map<String, String> seen,
  ) async {
    workerCalls.add({'project': project, 'issue': issue, 'worker': worker.wire, 'seen': seen});
    if (moveFailure case final failure?) throw failure;
    final current = board(project);
    final next = applyPlanningWorker(current, issue, worker.wire, seen);
    if (next['revision'] != current['revision']) push(project, next);
    return PlanningWorkerSaved(revision: next['revision'] as String);
  }

  @override
  Future<PlanStoryDetail> getStory(String project, String story) async {
    if (detailFailure case final failure?) throw failure;
    if (partFailures['Story'] case final failure?) throw failure;
    if (readStory case final read?) return read(project, story);
    final record = mockPlanningStory(board(project), story);
    if (record == null) throw mockRefusal('NoSuchStory', {'story': story});
    // The format the planner names for the stores it stands in for.
    return PlanStoryDetail.from({
      'story': {...record, 'descriptionFormat': 'MARKDOWN'},
      'revision': board(project)['revision'],
    });
  }

  @override
  Future<PlanIssueList> listStoryIssues(String project, String story) async {
    if (detailFailure case final failure?) throw failure;
    if (partFailures['Issue list'] case final failure?) throw failure;
    if (readIssues case final read?) return read(project, story);
    final record = mockPlanningStory(board(project), story);
    if (record == null) throw mockRefusal('NoSuchStory', {'story': story});
    // A story whose record names no issues has its list unreported, never an empty one.
    final listed = record['issues'] as List?;
    return PlanIssueList.from({
      'issues': listed == null
          ? null
          : [
              for (final issue in listed.cast<Map<String, dynamic>>()) {...issue, 'version': mockItemVersion(issue)},
            ],
      'revision': board(project)['revision'],
    });
  }

  @override
  Future<PlanIssueList> listIssues(String project) async {
    final current = board(project);
    return PlanIssueList.from({'revision': current['revision'], 'issues': mockPlanningNoStoryIssues(current)});
  }

  @override
  Future<String> setStoryIssues(String project, String story, List<String> issues, Map<String, String> seen) async {
    if (moveFailure case final failure?) throw failure;
    final current = board(project);
    final next = applyPlanningStoryIssues(current, story, issues, seen);
    if (next['revision'] != current['revision']) push(project, next);
    return next['revision'] as String;
  }

  /// The adds of an issue made outside the project the screen asked for, each with its project and versions seen.
  final listCalls = <Map<String, Object>>[];

  @override
  Future<String> resendSave(String project, String save) async {
    board(project);
    // The mock board keeps no outbox, as the planner's mock mode keeps none.
    throw mockRefusal('NoSuchSave', {'save': save});
  }

  @override
  Future<void> dropSave(String project, String save) async {
    board(project);
    throw mockRefusal('NoSuchSave', {'save': save});
  }

  @override
  Future<String> addUnlistedIssue(String project, String issue, Map<String, String> seen) async {
    listCalls.add({'project': project, 'issue': issue, 'seen': seen});
    if (moveGate case final gate?) await gate.future;
    if (moveFailure case final failure?) throw failure;
    final current = board(project);
    final next = applyPlanningAddUnlisted(current, issue, seen);
    push(project, next);
    return next['revision'] as String;
  }

  @override
  Future<PlanIssueDetail> getIssue(String project, String issue) async {
    if (detailFailure case final failure?) throw failure;
    if (partFailures['Issue'] case final failure?) throw failure;
    final record = mockPlanningIssue(board(project), issue);
    if (record == null) throw mockRefusal('NoSuchIssue', {'issue': issue});
    return PlanIssueDetail.from({
      'issue': {...record, 'textFormat': 'MARKDOWN'},
      'revision': board(project)['revision'],
    });
  }

  @override
  Future<PlanningSnapshot> planningWorkflow(String project) async {
    final current = board(project);
    return PlanningSnapshot.from({
      'states': current['states'],
      'phases': current['phases'],
      'work': current['work'] ?? <dynamic>[],
      'faults': current['faults'] ?? <dynamic>[],
      'reasons': current['reasons'] ?? false,
      'tracker': ?current['tracker'],
      'heldSaves': current['heldSaves'] ?? <dynamic>[],
    });
  }

  @override
  Future<PlanningSnapshot> stories(String project) async {
    final current = board(project);
    return PlanningSnapshot.from({
      'stories': mockVersionedStories(current),
      'revision': current['revision'],
      'open': current['open'],
      'heldSaves': current['heldSaves'] ?? <dynamic>[],
    });
  }

  @override
  Stream<PlanningSnapshot> watchStories(String project) {
    final replies = StreamController<PlanningSnapshot>();
    StreamSubscription<(String, Map<String, dynamic>)>? subscription;
    replies.onListen = () {
      watchers++;
      try {
        final first = board(project);
        subscription = _changes.stream.listen(
          (change) {
            if (change.$1 == project) replies.add(PlanningSnapshot.from(planningSummary(change.$2)));
          },
          onError: replies.addError,
          onDone: replies.close,
        );
        replies.add(PlanningSnapshot.from(planningSummary(first)));
      } catch (error, stack) {
        replies.addError(error, stack);
      }
    };
    replies.onCancel = () {
      watchers--;
      // A broadcast listener detaches at once; its cached future may belong to another test clock.
      unawaited(subscription?.cancel());
    };
    return replies.stream;
  }

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async =>
      StoryWorkProposal.from(
        work.call('ProposeStoryWork', {'project': project, 'story': story, 'to': to, 'issues': ?issues}),
      );

  @override
  Future<StoryWorkStatus> getStoryWork(String project, String story) async =>
      StoryWorkStatus.from(work.call('GetStoryWork', {'project': project, 'story': story}));

  @override
  Future<StoryWorkStatus> stopStoryWork(String project, String story, {String? run}) async =>
      StoryWorkStatus.from(work.call('StopStoryWork', {'project': project, 'story': story, 'run': ?run}));

  /// Takes an event of a task as the planner's follow of it would, so a test drives a run through its tasks.
  Future<TaskEventResolution> taskEvent(
    String project,
    String task,
    PlanningTaskEvent event, {
    required String offer,
    required String container,
    required String machine,
    PlanningTaskEnded? ended,
    List<PlanningLanding> landed = const [],
    PlanningStartRefusal? refusal,
  }) async {
    checkLanded(event, landed);
    checkRefused(event, container, refusal);
    return TaskEventResolution.from(
      work.call('TaskEvent', {
        'project': project,
        'task': task,
        'event': event.name.toUpperCase(),
        'offer': offer,
        if (event != PlanningTaskEvent.refused) 'container': container,
        'machine': machine,
        if (ended != null) 'ended': ended.toMap(),
        if (event == PlanningTaskEvent.landed) 'landed': [for (final landing in landed) landing.toMap()],
        if (refusal != null) 'refusal': refusal.toMap(),
      }),
    );
  }

  @override
  Future<PlanningIssueDetail> getPlanningIssue(String project, String issue) async =>
      PlanningIssueDetail.from(work.call('GetIssue', {'project': project, 'issue': issue}));

  @override
  Future<ReadingResolution> resolveIssueReading(
    String project,
    String story,
    String issue,
    int round,
    String choice,
    Map<String, String> seen, {
    String? comment,
    PlanningRework? rework,
  }) async => ReadingResolution.from(
    work.call('ResolveIssueReading', {
      'project': project,
      'story': story,
      'issue': issue,
      'round': round,
      'choice': choice,
      'seen': seen,
      'comment': comment ?? '',
      ...?rework?.wire,
    }),
  );
}

/// A planning client whose providers a test supplies, recording what the window tells them.
class MockPlanningClient extends ChangeNotifier implements PlanningClient {
  /// Answers [providers] as they are now; [changes] says when they changed, as [notifyListeners] also does.
  MockPlanningClient(
    this._providers, {
    this.changes,
    String? Function()? currentProvider,
    String? Function()? chosenProject,
  }) : _current = currentProvider,
       _chosen = chosenProject;

  /// One connected provider named [name], serving [projects] from [source].
  factory MockPlanningClient.of(
    MockPlanningSource source, {
    String name = 'mock',
    List<String> projects = const ['demo'],
  }) {
    final provider = PlanningProvider(name: name, connected: true, projects: projects, source: source);
    return MockPlanningClient(() => [provider], currentProvider: () => name);
  }

  final List<PlanningProvider> Function() _providers;
  final String? Function()? _current;
  final String? Function()? _chosen;

  /// What else announces a change of the providers, such as the machines they stand for.
  final Listenable? changes;

  @override
  void addListener(VoidCallback listener) {
    super.addListener(listener);
    changes?.addListener(listener);
  }

  @override
  void removeListener(VoidCallback listener) {
    super.removeListener(listener);
    changes?.removeListener(listener);
  }

  /// Tells the listeners that the providers, or the window's choice among them, changed.
  void changed() => notifyListeners();

  @override
  List<PlanningProvider> get providers => _providers();

  @override
  String? get currentProvider => _current?.call();

  @override
  String? get chosenProject => _chosen?.call();
}

/// Whether [name], its blanks at the ends taken off, is a plan's name as the planner takes it: 1 to 120 code points,
/// no control character, no line or paragraph separator and no unpaired surrogate.
bool planNameAllowed(String name) {
  if (name.isEmpty) return false;
  var points = 0;
  for (final point in name.runes) {
    points++;
    if (point < 0x20 || (point >= 0x7F && point <= 0x9F) || point == 0x2028 || point == 0x2029) return false;
    if (point >= 0xD800 && point <= 0xDFFF) return false;
  }
  return points <= 120;
}

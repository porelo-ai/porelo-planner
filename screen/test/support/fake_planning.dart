import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show
        AssistantStart,
        AssistantStarted,
        AttachmentRemoved,
        AttachmentSaved,
        CorrectionPreview,
        CorrectionRequest,
        CorrectionSaved,
        HeldSave,
        Issue,
        IssueAdded,
        IssueList,
        IssueReply,
        IssueWorkReply,
        IssueWorker,
        Move,
        MovePreview,
        Moves,
        ReadingReply,
        RunAtWork,
        SaveQueued,
        SaveState,
        StoryReply,
        StoryWorkOrder,
        StoryWorkProposal,
        StoryWorkReply,
        StoryWorkRequest,
        Tracker,
        WorkRules,
        WorkerSaved;
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/planning_fake.dart'
    show
        applyPlanningCorrection,
        applyPlanningLabels,
        applyPlanningWorker,
        mockCheckSeen,
        mockItemVersion,
        mockItemVersions,
        mockVersionedStories,
        mockWorkOf,
        previewPlanningCorrection;
import 'package:porelo_planning/src/plans.dart';

import 'whole_answers.dart';

/// A small board: one waiting, one working and one closed state, and two stories with an issue each.
Map<String, dynamic> smallBoard({String revision = 'r1'}) => {
  'work': <Object>[],
  'states': [
    {'name': 'Backlog', 'kind': 'WAITING'},
    {'name': 'Building', 'kind': 'WORKING'},
    {'name': 'Review', 'kind': 'REVIEW'},
    {'name': 'Finished', 'kind': 'CLOSED', 'box': 'Prepare finished'},
  ],
  'phases': [
    {
      'name': 'Plan',
      'states': ['Backlog'],
    },
    {
      'name': 'Build',
      'states': ['Building', 'Review'],
    },
    {
      'name': 'Done',
      'states': ['Finished'],
    },
  ],
  'stories': [
    {
      'id': 'S1',
      'title': 'First story',
      'state': 'Backlog',
      'priority': 'High',
      'issues': [
        {
          'id': 'I1',
          'repository': 'repo',
          'title': 'First issue',
          'state': 'Backlog',
          'blockedBy': <String>[],
          'worker': 'AGENT',
        },
      ],
    },
    {
      'id': 'S2',
      'title': 'Second story',
      'state': 'Review',
      'priority': 'Medium',
      'issues': [
        {
          'id': 'I2',
          'repository': 'repo',
          'title': 'Second issue',
          'state': 'Review',
          'blockedBy': <String>[],
          'worker': 'AGENT',
        },
      ],
    },
  ],
  'revision': revision,
  'repositories': ['repo', 'porelo-other'],
};

/// The runs of a planner that tells none at work.
final noRuns = ValueNotifier<WorkRead?>(const WorkRead(revision: 'initial'));

/// The rules of a project that has none.
final noRules = ValueNotifier<WorkRulesRead?>(const WorkRulesRead(WorkRules(rules: [], faults: [])));

/// What needs a person of [issue] as [board]'s runs tell it.
AttentionIssue raisedOf(ProjectBoard board, Issue issue) =>
    AttentionIssue(issue.id, issue: issue, work: board.runs.issueWork(issue.id));

/// A provider that answers from a board held in memory and records what it was asked to change.
///
/// What it does not serve it refuses as a provider without that call would: [PlanningUnsupported].
class FakePlanningSource implements TrackerSource, PlannerSource {
  /// Serves [board] under [label].
  FakePlanningSource(this.board, {this.label = 'fake'});

  @override
  final String label;

  /// The board as the provider holds it now.
  Map<String, dynamic> board;

  /// Every save asked of it: the project, the moves and the board's revision when it arrived; a save that passed its
  /// check of the versions seen was made on that board.
  final List<(String, List<Move>, String)> saves = [];

  /// The versions seen every save sent, in the order of [saves].
  final List<Map<String, String>> seens = [];

  final _changes = StreamController<Map<String, dynamic>>.broadcast();

  BoardSnapshot _stories() => boardRead({
    'states': board['states'],
    'phases': ?board['phases'],
    'stories': mockVersionedStories(board),
    'noStory': _noStory(board),
    'revision': board['revision'],
    'priorities': ?board['priorities'],
    'tracker': ?board['tracker'],
    'repositories': ?board['repositories'],
    'repositoryWarnings': ?board['repositoryWarnings'],
    // The fake writes each save before it answers, so its queue never holds one.
    'pendingSaves': const <Object>[],
  });

  /// Replaces the board, as another person's change would, and tells every watch.
  void replace(Map<String, dynamic> next) {
    board = next;
    _changes.add(next);
    _work.value = mockWorkOf(next);
    rules.value = _rulesOf(next);
  }

  late final _work = ValueNotifier<WorkRead?>(mockWorkOf(board));

  /// Tells the runs of [board] as it is now.
  void tellWork() => _work.value = mockWorkOf(board);

  @override
  ValueListenable<WorkRead?> watchWork(String project) => _work;

  /// The work rules it answers, those of [board] until a test sets others; null for a provider that cannot read them.
  late final rules = ValueNotifier<WorkRulesRead?>(_rulesOf(board));

  static WorkRulesRead _rulesOf(Map<String, dynamic> board) =>
      WorkRulesRead(WorkRules.fromJson({'rules': board['work'] ?? const <Object>[], 'faults': const <Object>[]}));

  @override
  ValueListenable<WorkRulesRead?> watchRules(String project) => rules;

  /// Ends every watch.
  Future<void> close() => _changes.close();

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    if (storiesFailure case final failure?) return Stream.error(failure);
    late final StreamController<BoardSnapshot> replies;
    StreamSubscription<Map<String, dynamic>>? changes;
    replies = StreamController<BoardSnapshot>(
      onListen: () {
        replies.add(_stories());
        _work.value = mockWorkOf(board);
        changes = _changes.stream.listen((_) => replies.add(_stories()), onDone: replies.close);
      },
      onCancel: () => changes?.cancel(),
    );
    return replies.stream;
  }

  @override
  Future<BoardSnapshot> planningWorkflow(String project) async =>
      boardRead({'states': board['states'], 'phases': board['phases']});

  /// What every stream of the board opened while set fails with, in place of its first board.
  Object? storiesFailure;

  /// Every preview asked of it: the project, the moves and the board's revision when it arrived.
  final List<(String, List<Move>, String)> previews = [];

  /// The warnings its next previews answer, as the planner words them; none by default.
  List<Map<String, dynamic>> warnings = const [];

  /// The digest and confirm of every save, in the order of [saves].
  final List<(String, bool)> confirmations = [];

  /// The digest its previews answer at [revision]: changed with the board, as the planner's is.
  static String digestAt(Object? revision) =>
      '$revision'.codeUnits.fold(0, (a, b) => a * 31 + b).toRadixString(16).padLeft(64, '0').substring(0, 64);

  /// The items [moves] change on the board held now, each with the version it stands at: a moved issue, or a moved
  /// story and every issue it holds.
  Map<String, String> _targets(List<Move> moves) {
    final versions = mockItemVersions(board);
    final ids = <String>{
      for (final move in moves)
        if (move.issue case final issue?)
          issue
        else ...[
          ?move.story,
          for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
            if (story['id'] == move.story)
              for (final issue in (story['issues'] as List).cast<Map<String, dynamic>>()) issue['id'] as String,
        ],
    };
    return {for (final id in ids) id: ?versions[id]};
  }

  @override
  Future<MovePreview> previewMoves(String project, List<Move> moves) async {
    previews.add((project, moves, board['revision'] as String));
    return MovePreview.fromJson(
      wholeMovePreview({
        'revision': board['revision'],
        'targets': [
          for (final target in _targets(moves).entries) {'id': target.key, 'version': target.value},
        ],
        'digest': digestAt(board['revision']),
        'issues': <Object?>[],
        'stories': <Object?>[],
        'warnings': warnings,
      }),
    );
  }

  /// Every correction save asked of it: the project, the correction, the versions seen and the digest.
  final List<(String, CorrectionRequest, Map<String, String>, String)> corrections = [];

  @override
  Future<CorrectionPreview> previewCorrection(String project, CorrectionRequest correction) async =>
      CorrectionPreview.fromJson(wholeCorrectionPreview(previewPlanningCorrection(board, correction.toJson())));

  @override
  Future<CorrectionSaved> saveCorrection(
    String project,
    CorrectionRequest correction,
    Map<String, String> seen, {
    required String digest,
    String? requestKey,
  }) async {
    corrections.add((project, correction, seen, digest));
    replace(applyPlanningCorrection(board, correction.toJson(), seen, digest));
    return CorrectionSaved(revision: board['revision'] as String, versions: const {});
  }

  /// Writes the moves at once, as a planner whose queue was empty writes them before the board is announced, and
  /// answers the save queued.
  @override
  Future<SaveQueued> saveMoves(
    String project,
    List<Move> moves,
    Map<String, String> seen, {
    required String digest,
    bool confirm = false,
    String? requestKey,
  }) async {
    saves.add((project, moves, board['revision'] as String));
    seens.add(seen);
    confirmations.add((digest, confirm));
    mockCheckSeen(board, seen, _targets(moves).keys);
    if (digest != digestAt(board['revision'])) throw const PlanningRefusal('PreviewChanged');
    final moved = <String>[];
    final stories = [
      for (final story in (board['stories'] as List).cast<Map<String, dynamic>>())
        {
          ...story,
          'issues': [
            for (final issue in (story['issues'] as List).cast<Map<String, dynamic>>())
              if (moves.where((move) => move.issue == issue['id']).firstOrNull case final move?)
                {...issue, 'state': move.to}
              else if (moves.where((move) => move.story == story['id']).firstOrNull case final move?)
                {...issue, 'state': move.to}
              else
                issue,
          ],
        },
    ];
    for (final move in moves) {
      if (move.issue case final issue?) moved.add(issue);
      if (move.story != null) {
        final story = stories.firstWhere((story) => story['id'] == move.story);
        moved.addAll([
          for (final issue in (story['issues'] as List).cast<Map<String, dynamic>>()) issue['id'] as String,
        ]);
        story['state'] = move.to;
      }
    }
    final next = 'r${saves.length + 1}';
    replace({...board, 'stories': stories, 'revision': next});
    return SaveQueued.fromJson(
      wholeSaveQueued({
        'save': 'save-${saves.length}',
        'items': [
          for (final id in {for (final move in moves) move.id, ...moved}) {'id': id, 'state': 'QUEUED'},
        ],
      }),
    );
  }

  /// Every new issue asked of it: the project, repository, title, what must be true, size and the board's revision
  /// when it arrived.
  final List<(String, String, String, String, String?, String)> added = [];

  /// The worker of every new issue asked of it, in the order of [added].
  final List<String> addedWorkers = [];

  /// Every worker change asked of it: the project, issue, worker and the board's revision when it arrived.
  final List<(String, String, String, String)> workers = [];

  @override
  Future<WorkerSaved> setWorker(
    String project,
    String issue,
    String worker,
    Map<String, String> seen, {
    String? requestKey,
  }) async {
    workers.add((project, issue, worker, board['revision'] as String));
    final next = applyPlanningWorker(board, issue, worker, seen);
    if (next['revision'] != board['revision']) replace(next);
    return WorkerSaved(revision: next['revision'] as String, versions: const {});
  }

  /// A refusal of the next new issue, set by a test.
  Object? addFailure;

  /// Whether each new issue asked of it was sent confirmed.
  final List<bool> addedConfirmed = [];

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
    addedConfirmed.add(confirm);
    added.add((project, repository, title, mustBeTrue, size, board['revision'] as String));
    addedWorkers.add(worker);
    if (addFailure case final failure?) throw failure;
    mockCheckSeen(board, seen, const []);
    final next = 'r${saves.length + added.length + 1}';
    replace({...board, 'revision': next});
    return IssueAdded(id: 'I${added.length + 2}', revision: next, versions: const {});
  }

  /// Every priority asked of it: the project, story, priority and the board's revision when it arrived.
  final List<(String, String, String, String)> priorities = [];

  /// A refusal of the next priority, set by a test.
  Object? priorityFailure;

  /// Held until a test completes it, so a priority answers only once the test lets it.
  Completer<void>? priorityHeld;

  @override
  Future<String> setPriority(
    String project,
    String story,
    String priority,
    Map<String, String> seen, {
    String? requestKey,
  }) async {
    priorities.add((project, story, priority, board['revision'] as String));
    if (priorityHeld case final held?) await held.future;
    if (priorityFailure case final failure?) throw failure;
    mockCheckSeen(board, seen, [story]);
    final next = 'r${saves.length + added.length + priorities.length + 1}';
    replace({
      ...board,
      'revision': next,
      'stories': [
        for (final record in (board['stories'] as List).cast<Map<String, dynamic>>())
          record['id'] == story ? {...record, 'priority': priority} : record,
      ],
    });
    return next;
  }

  /// Every issue priority asked of it: the project, issue, priority and the revision it was asked at.
  final List<(String, String, String, String)> issuePriorities = [];

  /// A refusal of the next issue priority, set by a test.
  Object? issuePriorityFailure;

  @override
  Future<String> setIssuePriority(
    String project,
    String issue,
    String priority,
    Map<String, String> seen, {
    String? requestKey,
  }) async {
    issuePriorities.add((project, issue, priority, board['revision'] as String));
    if (issuePriorityFailure case final failure?) throw failure;
    mockCheckSeen(board, seen, [issue]);
    final next = 'r${saves.length + added.length + priorities.length + issuePriorities.length + 1}';
    replace({
      ...board,
      'revision': next,
      'stories': [
        for (final record in (board['stories'] as List).cast<Map<String, dynamic>>())
          {
            ...record,
            'issues': [
              for (final each in (record['issues'] as List? ?? const []).cast<Map<String, dynamic>>())
                each['id'] == issue ? {...each, 'priority': priority} : each,
            ],
          },
      ],
    });
    return next;
  }

  /// Every item asked to be read anew: the project and the item.
  final List<(String, String)> itemRefreshes = [];

  /// A refusal of the next read anew, set by a test.
  Object? itemRefreshFailure;

  @override
  Future<String> refreshItem(String project, String item) async {
    itemRefreshes.add((project, item));
    if (itemRefreshFailure case final failure?) throw failure;
    return board['revision'] as String;
  }

  /// Every labels change asked of it: the project, item, whether it is a story, and the labels.
  final List<(String, String, bool, List<String>)> labelChanges = [];

  @override
  Future<String> setLabels(
    String project,
    String item,
    List<String> labels,
    Map<String, String> seen, {
    required bool story,
    String? requestKey,
  }) async {
    labelChanges.add((project, item, story, labels));
    final next = applyPlanningLabels(board, item, labels, seen, story: story);
    if (next['revision'] != board['revision']) replace(next);
    return next['revision'] as String;
  }

  Never _notServed(String call) => throw PlanningUnsupported('this provider has no $call');

  @override
  Future<StoryReply> getStory(String project, String story) async => _notServed('GetStory');

  @override
  Future<IssueList> listStoryIssues(String project, String story) async => _notServed('ListStoryIssues');

  @override
  Future<String> setStoryIssues(
    String project,
    String story,
    List<String> issues,
    Map<String, String> seen, {
    String? requestKey,
  }) async => _notServed('SetStoryIssues');

  @override
  Future<String> addUnlistedIssue(String project, String issue, Map<String, String> seen, {String? requestKey}) async =>
      _notServed('ListIssue');

  @override
  Future<Tracker> setItemsDirectory(String project, String? directory, Map<String, String> seen) async =>
      _notServed('SetItemsDirectory');

  @override
  Future<String> resendSave(String project, String save) async => _notServed('ResendSave');

  /// The held saves the test's board names under `heldSaves`, as the planner's own read answers them.
  @override
  Future<List<HeldSave>> listHeldSaves(String project) async => [
    for (final held in (board['heldSaves'] as List? ?? const []).cast<Map<String, dynamic>>()) HeldSave.fromJson(held),
  ];

  @override
  Future<void> dropSave(String project, String save) async => _notServed('DropSave');

  @override
  Future<SaveState> readSave(String project, String save) async => _notServed('GetSave');

  @override
  Future<AttachmentSaved> attachFile(
    String project,
    String item,
    Uint8List file, {
    required String name,
    required String type,
    required String version,
  }) async => _notServed('AttachFile');

  @override
  Future<AttachmentFile> fetchAttachment(String project, String item, String attachment) async =>
      _notServed('FetchAttachment');

  @override
  Future<AttachmentRemoved> removeAttachment(
    String project,
    String item,
    String attachment, {
    required String version,
  }) async => _notServed('RemoveAttachment');

  @override
  Future<IssueReply> getIssue(String project, String issue) async => _notServed('GetIssue');

  @override
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues}) async =>
      _notServed('ProposeStoryWork');

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async => _notServed('StartStoryWork');

  /// Its [board] is what the repositories hold, so a fetch only answers its revision.
  @override
  Future<String?> refreshProject(String project) async => board['revision'] as String;

  @override
  Future<AssistantStart> getAssistantStart(String project) async => _notServed('GetAssistantStart');

  @override
  Future<AssistantStarted> startAssistant(
    String project,
    String words, {
    String? agent,
    String? model,
    AssistantStory? story,
    String? requestKey,
  }) async => _notServed('StartAssistant');

  @override
  Future<StoryWorkReply> getStoryWork(String project, String story) async => _notServed('GetStoryWork');

  @override
  Future<List<RunAtWork>> movesOverWork(String project, List<Move> moves) async => const [];

  @override
  Future<StoryWorkReply> stopStoryWork(
    String project,
    String story, {
    String? run,
    List<String>? tasks,
    List<String>? offers,
    Moves? move,
  }) async => _notServed('StopStoryWork');

  @override
  Future<StoryWorkReply> resaveWork(String project, String story, String save) async => _notServed('ResaveWork');

  @override
  Future<IssueWorkReply> getPlanningIssue(String project, String issue) async => _notServed('GetIssue');

  @override
  Future<ReadingReply> resolveIssueReading(
    String project,
    String story,
    String issue,
    int round,
    String choice,
    Map<String, String> seen, {
    String? comment,
    PlanningRework? rework,
  }) async => _notServed('ResolveIssueReading');

  /// The plans' calls, none of which it serves.
  @override
  dynamic noSuchMethod(Invocation invocation) => _notServed('$invocation');
}

/// A client with the providers a test gives it, telling its boards when they change.
class FakePlanningClient extends ChangeNotifier implements PlanningClient {
  /// Starts with [providers], the first one current.
  FakePlanningClient(this._providers) : currentProvider = _providers.firstOrNull?.name;

  List<PlanningProvider> _providers;

  @override
  List<PlanningProvider> get providers => _providers;

  /// Replaces the providers, as a machine added, lost or reconnected would.
  set providers(List<PlanningProvider> next) {
    _providers = next;
    notifyListeners();
  }

  @override
  String? currentProvider;

  @override
  String? chosenProject;
}

/// One connected provider named [name] serving [source] for [project].
PlanningProvider provider<S extends TrackerSource>(
  String name,
  S source, {
  String project = 'demo',
  bool connected = true,
}) => PlanningProvider(
  name: name,
  connected: connected,
  projects: [project],
  tracker: source,
  planner: source is PlannerSource ? source as PlannerSource : null,
);

/// The versions of every item [board] holds, as a window that saw all of it sends them back.
Map<String, String> seenOn(Map<String, dynamic> board) => mockItemVersions(board);

/// [board] as the planner shows it, each story and each of its issues with the version it stands at.
BoardSnapshot versioned(Map<String, dynamic> board) =>
    boardRead({...board, 'stories': mockVersionedStories(board), 'noStory': _noStory(board)});

/// The issues [board] holds in no story, each with the version it stands at, as a whole board names them.
List<Map<String, dynamic>> _noStory(Map<String, dynamic> board) => [
  for (final issue in (board['issues'] as List? ?? const []).cast<Map<String, dynamic>>())
    {...issue, 'version': mockItemVersion(issue)},
];

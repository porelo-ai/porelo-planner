import 'dart:async';

import 'package:fake_async/fake_async.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/planning.dart';

import 'support/fake_time.dart';
import 'support/story_work_support.dart';

/// A repository whose labels the store offers to bring to the topic labels: one default to delete, one topic label
/// to create and one to update.
Map<String, dynamic> _labels([String repository = 'repo-a']) => {
  'repository': repository,
  'kind': 'TopicLabels',
  'missing': ['documentation'],
  'defaults': ['bug'],
  'differing': ['tests'],
  'correction': {'kind': 'Labels', 'choices': <String>[]},
};

/// A source that counts the board's reads, so a test sees the board read again.
class _Counting extends MockPlanningSource {
  int reads = 0;

  /// The watches opened on it so far.
  int opened = 0;

  @override
  Stream<PlanningSnapshot> watchStories(String project) {
    opened++;
    final inner = super.watchStories(project);
    late final StreamSubscription<PlanningSnapshot> watch;
    late final StreamController<PlanningSnapshot> replies;
    replies = StreamController<PlanningSnapshot>(
      onListen: () {
        watch = inner.listen(replies.add, onError: replies.addError, onDone: replies.close);
      },
      // A future of the running zone, so that cancelling a watch under fake time ends there.
      onCancel: () {
        unawaited(watch.cancel());
        return Future<void>.value();
      },
    );
    return replies.stream;
  }

  @override
  Future<PlanningSnapshot> stories(String project) {
    reads++;
    return super.stories(project);
  }
}

/// A source that counts the board's reads and, while [unshown], keeps a save from every watch.
class _Unshown extends _Counting {
  bool unshown = false;

  /// Holds back the answer of a correction the planner already saved and showed, while set.
  Completer<void>? answerGate;

  @override
  Future<PlanningCorrectionSaved> saveCorrection(
    String project,
    PlanningCorrection correction,
    Map<String, String> seen, {
    required String digest,
  }) async {
    final saved = await super.saveCorrection(project, correction, seen, digest: digest);
    if (answerGate case final gate?) await gate.future;
    return saved;
  }

  @override
  void push(String project, Map<String, dynamic> board) {
    if (unshown) {
      boards[project] = board;
    } else {
      super.push(project, board);
    }
  }
}

/// Shows a board without stories whose repositories carry [warnings].
Future<PlanningBoards> _show(
  WidgetTester tester,
  MockPlanningSource backend,
  List<Object> warnings, {
  double width = 2400,
}) async {
  tester.view
    ..physicalSize = Size(width, 2000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  backend.boards['demo'] = {
    'states': [
      {'name': 'Ready', 'kind': 'WAITING'},
      {'name': 'Finished', 'kind': 'CLOSED'},
    ],
    'phases': [
      {
        'name': 'Work',
        'states': ['Ready', 'Finished'],
      },
    ],
    'stories': <Object>[],
    'issues': <Object>[],
    'repositories': ['repo-a', 'repo-b'],
    'repositoryWarnings': warnings,
    'revision': 'r1',
  };
  final client = MockPlanningClient(
    () => [
      PlanningProvider(name: 'local', connected: true, projects: ['demo'], source: backend),
    ],
    currentProvider: () => 'local',
  );
  final boards = PlanningBoards(client);
  addTearDown(() async {
    boards.dispose();
    client.dispose();
    await backend.end();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: planningView(boards: boards, host: TestHost()),
      ),
    ),
  );
  await settle(tester);
  return boards;
}

Future<void> _answered(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
  await settle(tester);
}

const _offer = Key('planning-correct-repository repo-a TopicLabels');

void main() {
  // Harm: labels deleted, created or rewritten on a repository's forge without the person seeing each call, or a
  // save bound to versions a repository does not have, so it is refused or applied over another preview.
  testWidgets('a repository\'s labels are previewed call by call and saved only on confirm, with no versions', (
    tester,
  ) async {
    final backend = MockPlanningSource();
    final boards = await _show(tester, backend, [_labels()]);
    expect(
      find.byKey(const Key('planning-repository-warning repo-a TopicLabels')),
      findsOneWidget,
      reason: 'the warning stands in the header',
    );

    await tester.tap(find.byKey(_offer));
    await _answered(tester);

    expect(backend.correctionPreviews.single['correction'], {'repository': 'repo-a', 'warning': 'TopicLabels'});
    expect(backend.correctionCalls, isEmpty, reason: 'nothing is saved before the person confirms');
    expect(find.byKey(const Key('planning-correction')), findsOneWidget, reason: 'the preview is shown');
    expect(
      [for (final line in tester.widgetList<Text>(find.byKey(const Key('planning-correction-change')))) line.data],
      [
        'Delete the label bug, which takes it off every issue that carries it',
        'Create the label documentation, color 0075ca: Guides, references and decisions',
        'Set the label tests to color fbca04: Tests and what runs them',
      ],
      reason: 'every call it makes on the forge, in its order, a Delete saying it takes the label off every issue',
    );
    final asked = boards.selected!.correctionQuestion!;

    await tester.tap(find.byKey(const Key('planning-correction-confirm')));
    await _answered(tester);

    final saved = backend.correctionCalls.single;
    expect(saved['correction'], {'repository': 'repo-a', 'warning': 'TopicLabels'});
    expect(saved['seen'], isEmpty, reason: 'a repository has no item version');
    expect(saved['digest'], asked.preview.digest, reason: 'the save is bound to the preview the person saw');
    expect(
      find.byKey(const Key('planning-repository-warning repo-a TopicLabels')),
      findsNothing,
      reason: 'the warning it set right is gone',
    );
  });

  // Harm: a repository's labels set right change the board at the revision it stands at, and the planner shows the
  // change before it answers: a wait for a new revision, or for a board after the answer, holds the moves queued
  // behind the correction until the deadline. A change the watch did not show is brought by the watch opened anew, as
  // a read beside the watch lacks the repositories' warnings and would leave the corrected one shown.
  for (final shown in [true, false]) {
    test(
      'a repository correction ends on '
      '${shown ? 'the board the watch brought before its answer' : 'the watch opened anew after the deadline'}',
      () => fakeAsync((async) {
        final backend = _Unshown();
        backend.boards['demo'] = {
          'states': [
            {'name': 'Ready', 'kind': 'WAITING'},
            {'name': 'Finished', 'kind': 'CLOSED'},
          ],
          'phases': [
            {
              'name': 'Work',
              'states': ['Ready', 'Finished'],
            },
          ],
          'stories': <Object>[],
          'issues': [
            {
              'id': 'B1',
              'repository': 'repo-a',
              'title': 'Work in no story',
              'state': 'Ready',
              'blockedBy': <String>[],
              'worker': 'AGENT',
            },
          ],
          'repositories': ['repo-a'],
          'repositoryWarnings': [_labels()],
          'revision': 'r1',
        };
        final board = PlanningBoard(backend, 'demo', readWait: const Duration(milliseconds: 40));
        addTearDown(() async {
          board.dispose();
          await backend.end();
        });
        turns(async);
        unawaited(board.correctRepository('repo-a', 'TopicLabels'));
        turns(async);
        backend.unshown = !shown;
        backend.answerGate = Completer<void>();
        final confirming = board.confirmCorrection();
        turns(async);
        expect(backend.correctionCalls, hasLength(1), reason: 'the correction was saved');
        if (shown) expect(board.repositoryWarnings, isEmpty, reason: 'the watch brought the board before the answer');
        unawaited(board.moveIssue('B1', 'Finished'));
        turns(async);
        expect(board.queuedMoves, ['issue B1'], reason: 'the move waits for the correction');
        // The queued move is shown, so the board it leaves is the one the watch brings.
        backend.unshown = false;
        backend.answerGate!.complete();
        turns(async);
        unawaited(confirming);
        expect(backend.reads, 0, reason: 'nothing is read at the answer');
        if (shown) {
          expect(backend.moveCalls, hasLength(1), reason: 'the board before the answer freed the queue');
        } else {
          expect(backend.moveCalls, isEmpty, reason: 'the queue waits for the board that shows the correction');
          expect(board.repositoryWarnings, isNotEmpty, reason: 'the watch has until the deadline');
          expect(backend.opened, 1);
          async.elapse(const Duration(milliseconds: 41));
          turns(async);
          expect(backend.opened, 2, reason: 'the watch was opened anew once');
          expect(backend.moveCalls, hasLength(1), reason: 'the new watch\'s board freed the queue');
        }
        async.elapse(const Duration(milliseconds: 200));
        turns(async);
        expect(backend.reads, 0, reason: 'a read beside the watch cannot bring the warnings');
        expect(backend.opened, shown ? 1 : 2, reason: 'the watch opened anew only for the board that never came');
        expect(board.repositoryWarnings, isEmpty, reason: 'the warning it set right is gone');
        expect(board.actionProblem, isNull);
      }),
    );
  }

  // Harm: a repository warning with its offer overflows a narrow window.
  testWidgets('a repository warning and its offer fit a window 390 pixels wide', (tester) async {
    await _show(tester, MockPlanningSource(), [_labels('a-repository-with-a-rather-long-name')], width: 390);
    expect(tester.takeException(), isNull, reason: 'nothing overflows');
    expect(
      find.byKey(const Key('planning-correct-repository a-repository-with-a-rather-long-name TopicLabels')),
      findsOneWidget,
    );
  });

  // Harm: a greyed offer tells why only on hover, which a person on a touch screen never sees.
  testWidgets('an offer that cannot be taken says why in text beside it', (tester) async {
    final backend = MockPlanningSource();
    await _show(tester, backend, [_labels()]);
    await tester.tap(find.byKey(_offer));
    await _answered(tester);
    expect(tester.widget<TextButton>(find.byKey(_offer)).onPressed, isNull, reason: 'the preview waits');
    expect(
      find.descendant(
        of: find.byKey(const Key('planning-repository-warning repo-a TopicLabels')),
        matching: find.text('another change is being saved; set it right once it is saved'),
      ),
      findsOneWidget,
    );
  });

  // Harm: a correction the person cancels is written on the forge anyway.
  testWidgets('a cancelled repository correction sends nothing', (tester) async {
    final backend = MockPlanningSource();
    await _show(tester, backend, [_labels()]);

    await tester.tap(find.byKey(_offer));
    await _answered(tester);
    await tester.tap(find.byKey(const Key('planning-correction-cancel')));
    await _answered(tester);

    expect(backend.correctionCalls, isEmpty);
    expect(find.byKey(const Key('planning-correction')), findsNothing);
  });

  // Harm: a second run, once the warning is gone, is taken as saved, or keeps being offered over a board the person
  // did not see.
  testWidgets('a repository correction refused as no longer standing is said and the board read again', (tester) async {
    final backend = _Counting();
    final boards = await _show(tester, backend, [_labels()]);
    await tester.tap(find.byKey(_offer));
    await _answered(tester);
    backend.moveFailure = mockRefusal('CorrectionRefused', {
      'item': 'repo-a',
      'warning': 'TopicLabels',
      'reason': 'The warning no longer stands on it.',
    });
    final reads = backend.reads;

    await tester.tap(find.byKey(const Key('planning-correction-confirm')));
    await _answered(tester);

    final said = boards.selected!.actionProblem;
    expect(said, startsWith('repo-a was not set right: '), reason: 'said as the screen words it');
    expect(said, isNot(contains('urn:')));
    expect(backend.reads, greaterThan(reads), reason: 'the board is read again');
    expect(boards.selected!.correctionQuestion, isNull, reason: 'nothing is left asked about');
  });

  // Harm: a correction of a kind the window cannot show is offered as a write on the forge.
  testWidgets('a repository warning without a Labels correction is shown without an offer', (tester) async {
    final backend = MockPlanningSource();
    await _show(tester, backend, [
      {..._labels(), 'correction': null},
      {
        ..._labels('repo-b'),
        'correction': {
          'kind': 'Rewrite',
          'choices': ['all'],
        },
      },
    ]);
    await tester.tap(find.byKey(const Key('planning-repository-warnings-fold')));
    await tester.pumpAndSettle();

    expect(find.byKey(const Key('planning-repository-warning repo-a TopicLabels')), findsOneWidget);
    expect(find.byKey(const Key('planning-repository-warning repo-b TopicLabels')), findsOneWidget);
    expect(find.byKey(_offer), findsNothing, reason: 'no correction');
    expect(
      find.byKey(const Key('planning-correct-repository repo-b TopicLabels')),
      findsNothing,
      reason: 'an unknown kind',
    );
  });

  // Harm: a correction without a choice is offered for an item, whose correction is then sent with none; or an
  // answer outside its bounds reaches the header.
  test('only a Labels offers no choice, and a repository warning is read only within its bounds', () {
    expect(PlanCorrection.read({'kind': 'Labels', 'choices': <String>[]})?.choices, isEmpty);
    expect(PlanCorrection.read({'kind': 'Priority', 'choices': <String>[]}), isNull, reason: 'a Priority picks one');
    expect(PlanCorrection.read({'kind': 'Move', 'choices': <String>[]}), isNull, reason: 'a Move picks one');

    expect(PlanRepositoryWarning.read(_labels())?.words, contains('it lacks documentation'));
    // A repository lacking every one of the planner's labels, the platforms included, is still told.
    expect(
      PlanRepositoryWarning.read({..._labels(), 'missing': planningTopicLabels, 'differing': <String>[]})?.missing,
      planningTopicLabels,
      reason: 'all nine labels missing are read',
    );
    for (final (value, why) in [
      ({..._labels(), 'repository': '/home/x:pw'}, 'a repository that is no name'),
      ({..._labels(), 'kind': 'topic labels'}, 'a kind that is no name'),
      (
        {
          ..._labels(),
          'missing': ['documentation', 'documentation'],
        },
        'a label twice',
      ),
      (
        {
          ..._labels(),
          'defaults': ['bug\u202e'],
        },
        'a label that is no name',
      ),
      (
        {
          ..._labels(),
          'defaults': ['x' * 51],
        },
        'a label too long',
      ),
      (
        {
          ..._labels(),
          'missing': [for (var at = 0; at <= PlanRepositoryWarning.mostTopicLabels; at++) 'l$at'],
        },
        'more labels than there are topic labels',
      ),
      ({..._labels(), 'differing': null}, 'no list'),
    ]) {
      expect(PlanRepositoryWarning.read(value), isNull, reason: why);
    }
    expect(
      PlanRepositoryWarning.readAll([for (var at = 0; at <= PlanRepositoryWarning.mostWarnings; at++) _labels()]),
      isEmpty,
      reason: 'more warnings than a board sends',
    );
    expect(PlanRepositoryWarning.readAll([_labels(), 'no warning', _labels('repo-b')]).map((each) => each.repository), [
      'repo-a',
      'repo-b',
    ], reason: 'one that cannot be read is left out');
  });
}

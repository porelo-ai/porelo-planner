import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show IssueAdded, IssueWorker;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';

class _Source extends FakePlanningSource {
  _Source([Map<String, dynamic>? board]) : super(board ?? smallBoard());

  final watches = <String, StreamController<BoardSnapshot>>{};

  void send(String project) => watches[project]!.add(versioned(board));

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    final watch = StreamController<BoardSnapshot>();
    watches[project] = watch;
    return watch.stream;
  }

  @override
  Future<void> close() async {
    for (final watch in watches.values) {
      if (!watch.isClosed) await watch.close();
    }
    await super.close();
  }
}

/// A source that holds the answer to a new issue until [answer] completes.
class _HeldSource extends _Source {
  final answer = Completer<void>();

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
    await answer.future;
    return super.createIssue(
      project,
      repository,
      title,
      mustBeTrue,
      size,
      seen,
      worker: worker,
      proposedBy: proposedBy,
      confirm: confirm,
      requestKey: requestKey,
    );
  }
}

Future<MachinePlans> _show(WidgetTester tester, _Source source) async {
  tester.view
    ..physicalSize = const Size(1280, 1000)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final client = FakePlanningClient([provider('local', source)]);
  final plans = MachinePlans(client);
  final host = TestHost();
  addTearDown(() async {
    plans.dispose();
    client.dispose();
    host.dispose();
    await source.close();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: planningView(plans: plans, host: host),
      ),
    ),
  );
  source.send('demo');
  await settle(tester);
  return plans;
}

Future<void> _openForm(WidgetTester tester) async {
  await tester.tap(find.byKey(const Key('planning-board-menu')));
  await settle(tester);
  await tester.tap(find.byKey(const ValueKey<String>('planning-new-issue')));
  await settle(tester);
}

Future<void> _pick(WidgetTester tester, String repository) async {
  await tester.tap(find.byKey(const Key('new-issue-repository')));
  await settle(tester);
  await tester.tap(find.text(repository).last);
  await settle(tester);
}

FilledButton _createButton(WidgetTester tester) =>
    tester.widget<FilledButton>(find.byKey(const Key('new-issue-create')));

Future<void> _fill(WidgetTester tester) async {
  await tester.enterText(find.byKey(const Key('new-issue-title')), 'An idea');
  await tester.enterText(find.byKey(const Key('new-issue-must-be-true')), 'It holds.');
  await settle(tester);
}

/// A source that warns of a who-asked line until the new issue is sent confirmed.
class _WarningSource extends _Source {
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
  }) {
    if (!confirm) {
      addedConfirmed.add(confirm);
      return Future.error(
        const PlanningRefusal('TextNeedsConfirm', {
          'item': 'new',
          'warnings': ['mustBeTrue line 1: Asked for by the release lead.'],
        }, 'A line names who asked for it.'),
      );
    }
    return super.createIssue(
      project,
      repository,
      title,
      mustBeTrue,
      size,
      seen,
      worker: worker,
      proposedBy: proposedBy,
      confirm: confirm,
      requestKey: requestKey,
    );
  }
}

void main() {
  // Harm: a line naming who asked is written without the person seeing it, or the form loses the text when warned.
  testWidgets('a warned line is shown with its place and the issue is added only once confirmed', (tester) async {
    final source = _WarningSource();
    await _show(tester, source);
    await _openForm(tester);
    await _pick(tester, 'repo');
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);

    expect(find.byKey(const Key('new-issue-text-warnings')), findsOneWidget, reason: 'the warning is shown');
    expect(find.textContaining('mustBeTrue line 1'), findsOneWidget, reason: 'with its place');
    expect(find.text('Add anyway'), findsOneWidget);
    expect(source.added, isEmpty, reason: 'nothing written yet');

    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);
    expect(source.addedConfirmed, [false, true], reason: 'sent again, confirmed');
    expect(source.added, hasLength(1), reason: 'written once confirmed');
    expect(find.byKey(const Key('new-issue-text-warnings')), findsNothing, reason: 'the form closed');
  });

  // Harm: a confirmation given for one text is carried over to a text the planner has not checked.
  testWidgets('a change of the text drops the confirmation', (tester) async {
    final source = _WarningSource();
    await _show(tester, source);
    await _openForm(tester);
    await _pick(tester, 'repo');
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);
    await tester.enterText(find.byKey(const Key('new-issue-must-be-true')), 'It holds, changed.');
    await settle(tester);

    expect(find.text('Add issue'), findsOneWidget, reason: 'asked anew');
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);
    expect(source.addedConfirmed, [false, false], reason: 'the changed text is sent unconfirmed');
  });

  // Harm: a dated line is refused without the person learning why.
  testWidgets('a dated line is refused in the planner\'s words', (tester) async {
    final source = _Source()
      ..addFailure = const PlanningRefusal('TextDated', {
        'item': 'new',
        'part': 'mustBeTrue',
        'line': 1,
      }, 'Line 1 of mustBeTrue carries a date.');
    await _show(tester, source);
    await _openForm(tester);
    await _pick(tester, 'repo');
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);
    expect(tester.widget<Text>(find.byKey(const Key('new-issue-error'))).data, contains('carries a date'));
    expect(find.byKey(const Key('new-issue-text-warnings')), findsNothing, reason: 'not offered to confirm');
  });

  // Harm: an issue a forge accepts is shortened by the form before it is sent.
  testWidgets('the full title and text at their bounds reach the planner', (tester) async {
    final source = _Source();
    await _show(tester, source);
    await _openForm(tester);
    await _pick(tester, 'repo');
    final title = List.filled(1000, 'T').join();
    final text = List.filled(262144, 'W').join();
    await tester.enterText(find.byKey(const Key('new-issue-title')), title);
    await tester.enterText(find.byKey(const Key('new-issue-must-be-true')), text);
    await settle(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);
    expect(source.added.single.$3, title, reason: 'the entire 1,000-character title is sent');
    expect(source.added.single.$4, text, reason: 'the entire 262,144-character text is sent');
  });

  // Harm: the form sends a title or text above the planner's bounds and loses the person's submission.
  testWidgets('the form refuses one extra character in the title and text', (tester) async {
    final source = _Source();
    await _show(tester, source);
    await _openForm(tester);
    await _pick(tester, 'repo');
    final title = List.filled(1000, 'T').join();
    final text = List.filled(262144, 'W').join();
    await tester.enterText(find.byKey(const Key('new-issue-title')), '${title}X');
    await tester.enterText(find.byKey(const Key('new-issue-must-be-true')), '${text}X');
    await settle(tester);
    expect(
      tester.widget<TextField>(find.byKey(const Key('new-issue-title'))).controller!.text,
      title,
      reason: 'the extra title character is refused',
    );
    expect(
      tester.widget<TextField>(find.byKey(const Key('new-issue-must-be-true'))).controller!.text,
      text,
      reason: 'the extra text character is refused',
    );
    expect(source.added, isEmpty, reason: 'editing alone submits nothing');
  });

  // Harm: a title the form takes as 1,000 characters but the planner counts as more is sent and refused.
  testWidgets('the form sends no title of more code points than the planner takes', (tester) async {
    final source = _Source();
    await _show(tester, source);
    await _openForm(tester);
    await _pick(tester, 'repo');
    final title = List.filled(1000, 'e\u0301').join();
    await tester.enterText(find.byKey(const Key('new-issue-title')), title);
    await tester.enterText(find.byKey(const Key('new-issue-must-be-true')), 'It holds.');
    await settle(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')), warnIfMissed: false);
    await settle(tester);
    expect(source.added, isEmpty, reason: '1,000 accented letters are 2,000 code points');
  });

  // Harm: an idea sent against another board than the one shown could take a number someone took since.
  testWidgets('the form sends the new issue with the revision of the board it was written on', (tester) async {
    final source = _Source();
    await _show(tester, source);

    await _openForm(tester);
    await _pick(tester, 'repo');
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);

    expect(source.added, [
      ('demo', 'repo', 'An idea', 'It holds.', null, 'r1'),
    ], reason: 'one call, the board revision');
    expect(find.byKey(const Key('new-issue-create')), findsNothing, reason: 'the form closes once it is written');
    expect(find.text('Added I3 in state New.'), findsOneWidget, reason: 'the person learns the new id');
  });

  // Harm: a repository without an issue on the board could get no idea at all, and one chosen is the one written to.
  testWidgets('every repository of the board can be chosen, one that no story\'s issue names too', (tester) async {
    final source = _Source();
    await _show(tester, source);

    await _openForm(tester);
    await tester.tap(find.byKey(const Key('new-issue-repository')));
    await settle(tester);
    expect(find.text('porelo-other'), findsWidgets, reason: 'offered though no story names an issue of it');
    await tester.tap(find.text('porelo-other').last);
    await settle(tester);
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);

    expect(source.added.single.$2, 'porelo-other', reason: 'the chosen repository is sent');
  });

  // Harm: a new issue goes to a person, or to an agent, other than the one the form shows.
  testWidgets('a new issue is an agent\'s unless the person chooses Manual', (tester) async {
    final source = _Source();
    await _show(tester, source);

    await _openForm(tester);
    await _pick(tester, 'repo');
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);

    await _openForm(tester);
    await _pick(tester, 'repo');
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-worker')));
    await settle(tester);
    await tester.tap(find.text('Manual').last);
    await settle(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);

    expect(source.addedWorkers, [IssueWorker.agent, IssueWorker.manual], reason: 'Agent unchanged, then Manual');
  });

  // Harm: an idea numbered on a board that is no longer live is written against what the planner no longer holds.
  testWidgets('the new issue is refused in words while the board is not live', (tester) async {
    final source = _Source();
    final plans = await _show(tester, source);
    await source.watches['demo']!.close();
    await settle(tester);
    expect(plans.boards.selected!.live, isFalse, reason: 'the ended watch leaves the board not live');

    await tester.tap(find.byKey(const Key('planning-board-menu')));
    await settle(tester);

    expect(find.text('Unavailable: the planning board is not live'), findsOneWidget, reason: 'the reason in words');
    await tester.tap(find.byKey(const ValueKey<String>('planning-new-issue')), warnIfMissed: false);
    await settle(tester);
    expect(find.byKey(const Key('new-issue-title')), findsNothing, reason: 'no form opens');
    expect(
      await plans.boards.selected!.createIssue('repo', 'An idea', 'It holds.', null),
      isNull,
      reason: 'the board itself refuses it too',
    );
    expect(source.added, isEmpty, reason: 'nothing reaches the planner');
  });

  // Harm: a refusal that is not shown leaves the person believing the idea was written.
  testWidgets('a refusal shows the planner\'s words and keeps what was written', (tester) async {
    final source = _Source()
      ..addFailure = const PlanningRefusal('IssueNotAllowed', {
        'field': 'title',
        'reason': 'The title must have 1 to 120 characters.',
      }, 'The title must have 1 to 120 characters.');
    await _show(tester, source);

    await _openForm(tester);
    await _pick(tester, 'repo');
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);

    expect(
      tester.widget<Text>(find.byKey(const Key('new-issue-error'))).data,
      'The title must have 1 to 120 characters.',
      reason: 'the words in the form',
    );
    expect(find.byKey(const Key('planning-action-error')), findsOneWidget, reason: 'and on the board, as its refusals');
    expect(find.text('An idea'), findsOneWidget, reason: 'the title stays written');
  });

  // Harm: an issue is added to a repository the person never chose.
  testWidgets('with several repositories none is chosen until the person picks one', (tester) async {
    final source = _Source();
    await _show(tester, source);

    await _openForm(tester);
    await _fill(tester);
    expect(_createButton(tester).onPressed, isNull, reason: 'no repository is chosen, so nothing can be added');

    await _pick(tester, 'porelo-other');
    expect(_createButton(tester).onPressed, isNotNull, reason: 'a picked repository completes the form');
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);

    expect(source.added.single.$2, 'porelo-other', reason: 'the issue goes to the picked repository');
  });

  // Harm: a board of one repository would ask for a choice that has only one answer before anything can be added.
  testWidgets('the only repository of a board is chosen without asking', (tester) async {
    final source = _Source({
      ...smallBoard(),
      'repositories': ['repo'],
    });
    await _show(tester, source);

    await _openForm(tester);
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);

    expect(source.added.single.$2, 'repo', reason: 'the one repository is sent');
  });

  // Harm: an added issue or a refusal is never seen when the form can be closed while it is sent.
  testWidgets('the form cannot be closed while the new issue is sent, and shows the answer once it comes', (
    tester,
  ) async {
    final source = _HeldSource();
    await _show(tester, source);

    await _openForm(tester);
    await _pick(tester, 'repo');
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);
    await Navigator.of(tester.element(find.byKey(const Key('new-issue-create')))).maybePop();
    await settle(tester);
    expect(find.byKey(const Key('new-issue-create')), findsOneWidget, reason: 'a dismiss leaves the sending form open');

    source.answer.complete();
    await settle(tester);

    expect(find.text('Added I3 in state New.'), findsOneWidget, reason: 'the answer is shown once it comes');
  });

  // Harm: the planner is lost while the issue is out, and the form says it was not added, so it is made twice.
  testWidgets('an issue out when the planner is lost is told as unknown, not as refused', (tester) async {
    final source = _HeldSource();
    final plans = await _show(tester, source);
    await _openForm(tester);
    await _pick(tester, 'repo');
    await _fill(tester);
    await tester.tap(find.byKey(const Key('new-issue-create')));
    await settle(tester);

    (plans.boards.client as FakePlanningClient).providers = const [];
    source.answer.completeError(const PlanningRefusal('PlannerUnreachable', {}, 'the planner is away'));
    await settle(tester);

    final words = tester.widget<Text>(find.byKey(const Key('new-issue-error')));
    expect(words.data, contains('lost before it told whether the issue was written'));
    expect(words.style?.color, isNull, reason: 'no failure');
  });
}

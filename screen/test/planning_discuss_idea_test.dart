import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show IdeaDiscussionStarted, PlanningStartTask, StartedTask, StartedTaskState, StartedTaskWaitsOn;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/read_work.dart';
import 'support/story_work_support.dart';

/// The stand-in planner, holding its discussion answer until a test lets it go.
class _Source extends MockPlanningSource {
  Completer<void>? gate;
  Object? refusal;

  /// The start the planner answers instead of a started one, without its offer.
  Map<String, dynamic>? start;

  /// The start the planner answers, built by hand, for one the planner's own words never make.
  StartedTask Function(String offer)? built;

  /// The agent and model each discussion was asked with.
  final asked = <(String?, String?)>[];
  final answered = <PlanningStartTask>[];

  @override
  Future<IdeaDiscussionStarted> discussIdea(
    String project,
    String idea, {
    String? agent,
    String? model,
    String? requestKey,
  }) async {
    asked.add((agent, model));
    final order = await super.discussIdea(project, idea, agent: agent, model: model, requestKey: requestKey);
    if (refusal case final refusal?) throw refusal;
    if (gate case final gate?) await gate.future;
    answered.add(order.task);
    final offer = order.task.offer;
    if (built case final build?) return IdeaDiscussionStarted(task: order.task, start: build(offer));
    return start == null
        ? order
        : IdeaDiscussionStarted(task: order.task, start: readStart({...start!, 'offer': offer, 'key': offer}));
  }
}

typedef _Press = ({PlannerSource source, String project, String story, PlanningStartTask task});

/// What the window's discussion form answers, and what it was asked for.
class _Form {
  PlanningDiscussionChoice? answer = (agent: 'claude', model: null);
  final shown = <String>[];

  Future<PlanningDiscussionChoice?> choose(PlannerSource source, String project) async {
    shown.add(project);
    return answer;
  }
}

Future<(_Source, _Form, List<_Press>)> _showBoard(WidgetTester tester, {bool withHooks = false}) async {
  tester.view
    ..physicalSize = const Size(1280, 800)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final source = _Source();
  final client = MockPlanningClient.of(source);
  // A window that gave the boards hooks of its own has them without a chooseDiscussion; the screen's still counts.
  final plans = withHooks ? MachinePlans(client, agents: FakeAgents()) : MachinePlans(client);
  final form = _Form();
  final presses = <_Press>[];
  addTearDown(() async {
    plans.dispose();
    client.dispose();
    await source.end();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningScreen(
          plans: plans,
          host: TestHost(),
          press: (source, project, story, task) async =>
              presses.add((source: source, project: project, story: story, task: task)),
          chooseDiscussion: form.choose,
          taskChanges: const NoTasks(),
          agents: FakeAgents(),
        ),
      ),
    ),
  );
  await settle(tester);
  return (source, form, presses);
}

Future<void> _chooseDiscuss(WidgetTester tester) async {
  await tester.tap(find.byKey(const Key('planning-discuss-idea')), warnIfMissed: false);
  await settle(tester);
}

Future<void> _discuss(WidgetTester tester, String idea) async {
  await _chooseDiscuss(tester);
  await tester.enterText(find.byKey(const Key('planning-idea-words')), idea);
  await tester.pump();
  await tester.tap(find.byKey(const Key('planning-idea-discuss')));
  await settle(tester);
}

const _waiting = {'state': 'waiting', 'waitsOn': 'noCertifiedKey'};

void main() {
  // Harm: a discussion starts with an agent the person did not choose, two tasks start for one idea, or the window
  // starts the task beside the planner.
  testWidgets('discussing an idea asks the form first, then the planner once, and the window starts nothing', (
    tester,
  ) async {
    final (source, form, presses) = await _showBoard(tester);
    source.gate = Completer<void>();
    await _discuss(tester, 'A board that remembers.');
    expect(form.shown, ['demo'], reason: 'the form comes before the planner is asked');
    expect(source.ideas, [('demo', 'A board that remembers.')], reason: 'the idea is asked for once, as typed');
    expect(source.asked, [('claude', null)], reason: 'the chosen agent, and no model where the rules name it');

    await _chooseDiscuss(tester);
    expect(find.byKey(const Key('planning-idea-words')), findsNothing, reason: 'a pending discussion opens no other');
    expect(source.ideas, hasLength(1), reason: 'a second press while the first is pending asks for nothing');
    await tester.tapAt(Offset.zero);
    await settle(tester);

    source.gate!.complete();
    await settle(tester);
    expect(presses, isEmpty, reason: 'the planner started the discussion itself; nothing is pressed');
    expect(find.byKey(const Key('planning-action-error')), findsNothing);
  });

  // Harm: the idea a person typed is dropped without a word because the board drew itself anew under the dialog.
  testWidgets('an idea sent while the board was drawn anew under the dialog still reaches the planner', (tester) async {
    final (source, _, _) = await _showBoard(tester);
    await _chooseDiscuss(tester);
    await tester.enterText(find.byKey(const Key('planning-idea-words')), 'A board that remembers.');
    final button = tester.element(find.byKey(const Key('planning-discuss-idea'), skipOffstage: false));
    final board = source.board('demo');
    source.push('demo', {
      ...board,
      'phases': [
        for (final phase in (board['phases'] as List).cast<Map<String, dynamic>>())
          {...phase, 'name': '${phase['name']} anew'},
      ],
      'revision': 'r-anew',
    });
    await settle(tester);
    expect(button.mounted, isFalse, reason: 'the button the dialog was opened from is gone');
    await tester.tap(find.byKey(const Key('planning-idea-discuss')));
    await settle(tester);
    expect(source.ideas, [('demo', 'A board that remembers.')]);
  });

  // Harm: a discussion the person turned away in the form is still ordered, or shown as a fault.
  testWidgets('a discussion whose form the person turned away asks the planner nothing and shows no error', (
    tester,
  ) async {
    final (source, form, presses) = await _showBoard(tester);
    form.answer = null;
    await _discuss(tester, 'An idea');
    expect(form.shown, hasLength(1));
    expect(source.ideas, isEmpty, reason: 'nothing is asked of the planner');
    expect(presses, isEmpty);
    expect(find.byKey(const Key('planning-action-error')), findsNothing, reason: 'turning the form away is no fault');
  });

  // Harm: a discussion waiting for the person's key never starts, or is pressed for a story.
  testWidgets('a discussion that waits for a certified key is pressed once, with no story', (tester) async {
    final (source, _, presses) = await _showBoard(tester);
    source.start = _waiting;
    await _discuss(tester, 'An idea');
    final press = presses.single;
    expect(
      [press.source, press.project, press.story, press.task],
      [source, 'demo', '', source.answered.single],
      reason: 'the order the planner answered, on its provider, with no story',
    );
    expect([press.task.kind, press.task.role], ['discussion', null]);
  });

  // Harm: a window that handed the boards start hooks without the form leaves the form out for ever, and the
  // discussion is ordered with an agent the person never chose.
  testWidgets('the form of the screen is asked though the boards were made with hooks that name none', (tester) async {
    final (source, form, _) = await _showBoard(tester, withHooks: true);
    await _discuss(tester, 'An idea');
    expect(form.shown, ['demo'], reason: 'the form comes before the planner is asked');
    expect(source.asked, [('claude', null)], reason: 'the chosen agent');
  });

  // Harm: a discussion that waits for the vault or for a lifted hold looks as if nothing happened, and the person
  // asks again.
  for (final (wait, words) in [
    ('vaultLocked', 'Porelo-Vault is locked'),
    ('memoryShort', 'too little of your memory on the host is free'),
    ('startsHeld', 'holds the starts'),
    ('functionNotOffered', 'does not offer Gate, Machine'),
  ]) {
    testWidgets('a discussion that waits on $wait says so on the board', (tester) async {
      final (source, _, presses) = await _showBoard(tester);
      source.start = {
        'state': 'waiting',
        'waitsOn': wait,
        if (wait == 'functionNotOffered') 'functions': ['Gate', 'Machine'],
      };
      await _discuss(tester, 'An idea');
      expect(presses, isEmpty, reason: 'no key of the person lifts it');
      expect(
        tester.widget<Text>(find.byKey(const Key('planning-discussion-waits'))).data,
        contains(words),
        reason: 'the board says what the discussion waits for',
      );
    });
  }

  // Harm: a discussion that waits for the person's key tells them it waits, though the window pressed that key.
  testWidgets('a discussion that waits for a key says nothing of waiting, for the window pressed it', (tester) async {
    final (source, _, presses) = await _showBoard(tester);
    source.start = _waiting;
    await _discuss(tester, 'An idea');
    expect(presses, hasLength(1));
    expect(find.byKey(const Key('planning-discussion-waits')), findsNothing, reason: 'nothing waits on the person');
  });

  // Harm: a key is certified for a start that is not waiting for one, because it names a wait it does not have.
  test('a start that is not waiting is pressed for no key whatever wait it names', () async {
    final source = _Source()
      ..built = ((offer) => StartedTask(
        offer: offer,
        key: offer,
        state: StartedTaskState.started,
        container: 'c',
        machine: 'm',
        waitsOn: StartedTaskWaitsOn.noCertifiedKey,
      ));
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(board.dispose);
    final presses = <String>[];

    await board.runs.discussIdea('An idea', press: (source, project, story, task) async => presses.add(project));

    expect(presses, isEmpty, reason: 'only a waiting start waits for a key');
  });

  // Harm: a key the window refused cannot be asked for again, so the person starts the discussion anew.
  testWidgets('a key the window refused is certified again on the person\'s word, and the refusal goes', (
    tester,
  ) async {
    tester.view
      ..physicalSize = const Size(1280, 800)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final source = _Source()..start = _waiting;
    final client = MockPlanningClient.of(source);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await source.end();
    });
    var presses = 0;
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanningScreen(
            plans: plans,
            host: TestHost(),
            press: (source, project, story, task) async {
              if (++presses == 1) throw const PlanningRefusal('NotCertified', {}, 'Not certified: declined.');
            },
            taskChanges: const NoTasks(),
            agents: FakeAgents(),
          ),
        ),
      ),
    );
    await settle(tester);
    await _discuss(tester, 'An idea');
    expect(find.byKey(const Key('planning-action-error')), findsOneWidget, reason: 'the refusal is shown');

    await tester.tap(find.byKey(const Key('planning-certify-again')));
    await settle(tester);

    expect(presses, 2, reason: 'the key was asked for again');
    expect(find.byKey(const Key('planning-action-error')), findsNothing, reason: 'the refusal went with the retry');
    expect(find.byKey(const Key('planning-certify-again')), findsNothing, reason: 'nothing is left to certify');
  });

  // Harm: a refused discussion looks as if it started, and the person waits for a task that never comes.
  testWidgets('a refused discussion shows the planner\'s words and presses nothing', (tester) async {
    final (source, _, presses) = await _showBoard(tester);
    source.refusal = mockRefusal('org.fuin.porelo.Tasks1.NoDiscussion', {'detail': 'no sound work rule'});
    await _discuss(tester, 'An idea');
    expect(presses, isEmpty, reason: 'a refusal starts nothing');
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-action-error'))).data,
      contains('no sound work rule'),
      reason: 'the refusal is shown in the planner\'s words',
    );
  });

  // Harm: a start the planner refused reads as started, so the person waits for a discussion that never comes.
  testWidgets('a discussion whose start the planner refused shows Porelo\'s words', (tester) async {
    final (source, _, presses) = await _showBoard(tester);
    source.start = {
      'state': 'refused',
      'refusal': {'name': 'NoSuchAgent', 'parameters': <String, dynamic>{}, 'detail': 'No agent claude is installed.'},
    };
    await _discuss(tester, 'An idea');
    expect(presses, isEmpty);
    expect(
      tester.widget<Text>(find.byKey(const Key('planning-action-error'))).data,
      contains('No agent claude is installed.'),
    );
  });

  // Harm: a caller asking twice while the first is pending starts two tasks for one idea.
  test('a board asks for one discussion at a time', () async {
    final source = _Source()..gate = Completer<void>();
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(board.dispose);
    final first = board.runs.discussIdea('An idea');
    final second = board.runs.discussIdea('An idea');
    source.gate!.complete();
    await Future.wait([first, second]);
    expect(source.ideas, hasLength(1), reason: 'the second call came while the first was pending');
  });

  // Harm: a discussion asked for on one project is pressed after the person moved to another.
  test('a board switched to another project presses no discussion asked for before', () async {
    final source = _Source()
      ..gate = Completer<void>()
      ..start = _waiting;
    final board = ProjectBoard(source, 'demo')..runs.planner = source;
    addTearDown(board.dispose);
    final presses = <String>[];
    final pending = board.runs.discussIdea(
      'An idea',
      press: (source, project, story, task) async => presses.add(project),
    );
    await pumpEventQueue();
    await board.changeProject(source, 'other', bound: () => board.runs.planner = source);
    expect(board.runs.discussing, isFalse, reason: 'the other project may discuss an idea of its own');
    source.gate!.complete();
    await pending;
    expect(presses, isEmpty, reason: 'the idea was asked for on a project no longer shown');
    expect(board.runs.discussing, isFalse, reason: 'the stale answer leaves the new project as it was');
  });
}

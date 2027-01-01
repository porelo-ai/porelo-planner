import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show AssistantStart, AssistantStarted, StartedTask, StartedTaskState, StartedTaskWaitsOn, TaskRefusal;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/block/block_work.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/assistant_start.dart' show AssistantStartState;

import 'support/fake_machine_starts.dart';
import 'support/story_work_support.dart';

const _state = 'First look', _bare = 'ST21', _other = 'ST11';

/// The stand-in planner, which keeps what each start was asked for.
class _Source extends MockPlanningSource {
  final asked = <(String words, AssistantStory? story)>[];

  Object? refusal;

  /// What each start waits for; null starts it.
  String? waits;

  /// The words the project gives its pre-analyses; null for none.
  String? words;

  /// The newest start, as the planner tells it.
  StartedTask? last;

  @override
  Future<AssistantStart> getAssistantStart(String project) async =>
      AssistantStart(projectFileLines: const [], last: last, preAnalysisWords: words);

  @override
  Future<AssistantStarted> startAssistant(
    String project,
    String words, {
    String? agent,
    String? model,
    AssistantStory? story,
    String? requestKey,
  }) async {
    asked.add((words, story));
    if (refusal case final refusal?) throw refusal;
    final started = await super.startAssistant(
      project,
      words,
      agent: agent,
      model: model,
      story: story,
      requestKey: requestKey,
    );
    final start = waits == null ? started.start : _waits(started.start.key, waits!);
    last = start;
    return AssistantStarted(task: started.task, start: start);
  }
}

List<Map<String, dynamic>> _maps(Map<String, dynamic> board, String name) =>
    (board[name] as List).cast<Map<String, dynamic>>();

/// Three new stories of the sample board, with a pre-analysis under a name of its own, and an issue in ST13.
Map<String, dynamic> _board() {
  final board = mockPlanningBoard();
  _maps(board, 'states').insert(1, {'name': _state, 'kind': 'WORKING', 'measured': false, 'preAnalysis': true});
  _maps(board, 'phases').first['states'] = ['New', _state, 'Accepted'];
  final stories = _maps(board, 'stories');
  final issue = _maps(stories.firstWhere((each) => _maps(each, 'issues').isNotEmpty), 'issues').first;
  stories.singleWhere((each) => each['id'] == 'ST13')['issues'] = [
    {...issue, 'id': 'N1', 'state': 'New', 'blockedBy': <Object>[], 'waitsOn': <Object>[]},
  ];
  // Few enough that every card is built.
  board['stories'] = [
    for (final story in stories)
      if (const {_bare, _other, 'ST13'}.contains(story['id'])) story,
  ];
  return board;
}

class _Shown {
  final source = _Source();
  final window = FakeBlockHost();
  final starts = FakeMachineStarts();
  final wizards = MockWizards();
  late final MachinePlans plans;

  ProjectBoard get board => plans.boards.following!;

  /// Has the board say that the pre-analysis of [story] stands at [start], or null that none is recorded and it is new.
  void tell(String story, StartedTask? start, {String? state}) {
    final now = source.board(board.project);
    source.push(board.project, {
      ...now,
      'revision': '${now['revision']}+',
      'stories': [
        for (final each in _maps(now, 'stories'))
          each['id'] != story
              ? each
              : start == null
              ? ({...each, 'state': 'New'}..remove('preAnalysis'))
              : {...each, 'state': ?state, 'preAnalysis': start.toJson()},
      ],
    });
  }

  /// Has the board show [story] in the pre-analysis [start] is for, as one this window did not begin.
  void enter(String story, StartedTask start) => tell(story, start, state: _state);

  String stateOf(String story) => board.stories.singleWhere((each) => each.id == story).state;
}

Future<_Shown> _show(WidgetTester tester, {bool wizard = true, PlanningPress? press}) async {
  tester.view
    ..physicalSize = const Size(1600, 1400)
    ..devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final shown = _Shown();
  final client = MockPlanningClient.of(shown.source);
  final agents = FakeAgents([const BlockAgent('claude', choice: Text('Claude Code'))]);
  const machine = BlockMachine(
    id: 'box-id',
    name: 'Box',
    kind: 'host',
    isThisComputer: false,
    current: true,
    watched: true,
    reached: true,
    reach: '',
  );
  shown.plans = MachinePlans(
    client,
    agents: agents,
    wizards: wizard ? shown.wizards : null,
    press: press,
    starts: (_, _) => shown.starts,
  );
  addTearDown(() async {
    shown.plans.dispose();
    client.dispose();
    shown.window.dispose();
    await shown.source.end();
  });
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(
        body: PlanningScreen(
          plans: shown.plans,
          host: TestHost(),
          press: press,
          taskChanges: BlockWork(shown.window, (_, _) => machine),
          agents: agents,
          wizards: wizard ? shown.wizards : null,
        ),
      ),
    ),
  );
  await settle(tester);
  shown.source.push(shown.board.project, _board());
  await settle(tester);
  return shown;
}

Future<void> _accept(WidgetTester tester, String story) async {
  final card = find.byKey(Key('planning-card $story'));
  await tester.ensureVisible(card);
  await settle(tester);
  final drag = await tester.startGesture(tester.getTopLeft(card) + const Offset(20, 50));
  await tester.pump(const Duration(milliseconds: 50));
  await drag.moveBy(const Offset(0, 20));
  await tester.pump();
  await drag.moveTo(tester.getCenter(find.byKey(const Key('planning-box Accepted'))));
  await tester.pump();
  await drag.up();
  await settle(tester);
}

Future<void> _press(WidgetTester tester, String key) async {
  await tester.tap(find.byKey(Key(key)));
  await settle(tester);
}

Future<void> _startIt(WidgetTester tester) async {
  for (final button in ['next', 'next', 'start']) {
    await _press(tester, 'mock-wizard-$button');
  }
}

String _typed(WidgetTester tester) => tester
    .widget<EditableText>(
      find.descendant(of: find.byKey(const Key('assistant-words')), matching: find.byType(EditableText)),
    )
    .controller
    .text;

StartedTask _waits(String key, String on) => StartedTask(
  offer: key,
  key: key,
  state: StartedTaskState.waiting,
  waitsOn: on,
  signInAgent: on == StartedTaskWaitsOn.signInNeeded ? 'claude' : null,
);

Finder _terminalOf(String story) => find.byKey(Key('planning-pre-analysis-terminal $story'));

void main() {
  // Harm: a story stands in Accepted with no issue anybody could build, or moves although the person cancelled.
  testWidgets('a story without issues dropped on Accept opens the start of the assistant and stays', (tester) async {
    final shown = await _show(tester);
    await _accept(tester, _bare);
    expect(shown.stateOf(_bare), 'New', reason: 'the drop alone moves nothing');
    expect(shown.wizards.titles, ['Start assistant in demo'], reason: 'the start of the assistant opens');
    expect(_typed(tester), 'Analyze the story ST21 with me.', reason: 'the request names the story');
    await _press(tester, 'mock-wizard-cancel');
    expect([shown.stateOf(_bare), shown.source.asked], ['New', isEmpty], reason: 'Cancel leaves all as it was');
  });

  // Harm: the assistant is asked something else than the project decided, or reads the variable instead of the story.
  testWidgets('the project\'s own words open the start, with the story for the variable wherever it stands', (
    tester,
  ) async {
    final shown = await _show(tester);
    for (final (words, opened) in [
      ('Ask me about {story}. Make no issue of {story} yet.', 'Ask me about ST21. Make no issue of ST21 yet.'),
      ('Talk with me first.', 'Talk with me first.'),
      (null, 'Analyze the story ST21 with me.'),
    ]) {
      shown.source.words = words;
      await _accept(tester, _bare);
      expect(_typed(tester), opened);
      await _press(tester, 'mock-wizard-cancel');
    }
  });

  // Harm: what the person typed is swapped for the project's words, or changed on its way to the assistant.
  testWidgets('words the person typed are sent and shown again as typed', (tester) async {
    final shown = await _show(tester);
    shown.source
      ..words = 'Ask me about {story}.'
      ..refusal = const PlanningRefusal('MoveNotAllowed', {'item': _bare, 'reason': 'Not now.'});
    await _accept(tester, _bare);
    await tester.enterText(find.byKey(const Key('assistant-words')), 'Write {story} as it stands');
    await _startIt(tester);
    expect(shown.source.asked.single.$1, 'Write {story} as it stands');
    await _accept(tester, _bare);
    expect(_typed(tester), 'Write {story} as it stands');
  });

  // Harm: a story whose issues nobody builds stands in Accepted, or one that has an issue left asks for an assistant.
  testWidgets('a story is pre-analyzed once every issue it has is rejected, as the planner judges it', (tester) async {
    final shown = await _show(tester);
    Map<String, dynamic> withIssues(List<String> states, bool below) {
      final now = shown.source.board(shown.board.project);
      final issue = _maps(_maps(now, 'stories').singleWhere((each) => each['id'] == 'ST13'), 'issues').first;
      return {
        ...now,
        'revision': '${now['revision']}+',
        'stories': [
          for (final each in _maps(now, 'stories'))
            each['id'] != 'ST13'
                ? each
                : {
                    ...each,
                    'issues': [
                      for (final (at, state) in states.indexed)
                        {...issue, 'id': 'N${at + 1}', 'state': state, if (below && at > 0) 'parent': 'N1'},
                    ],
                  },
        ],
      };
    }

    final closed = [
      for (final state in shown.board.states)
        if (state.kind == 'CLOSED') state.name,
    ];
    expect(closed.length, greaterThan(1));
    for (final (states, below, asked) in [
      (['New'], false, false),
      ([closed.first], false, false),
      ([closed[1], 'New'], false, false),
      // The planner judges the issues the story names itself, not those below them.
      ([closed[1], 'New'], true, true),
      ([closed[1], closed[1]], false, true),
    ]) {
      shown.source.push(shown.board.project, withIssues(states, below));
      await settle(tester);
      final story = shown.board.stories.singleWhere((each) => each.id == 'ST13');
      expect(shown.board.startsPreAnalysis(story, shown.board.state('Accepted')!), asked, reason: '$states');
    }
    await _accept(tester, 'ST13');
    expect(shown.wizards.titles, hasLength(1));
    await _startIt(tester);
    final story = shown.board.stories.singleWhere((each) => each.id == 'ST13');
    expect(shown.board.inPreAnalysis(story), isTrue);
    expect(
      shown.board.storyMayEnter(story, shown.board.state('Accepted')),
      isFalse,
      reason: 'its assistant still works out its issues',
    );
  });

  // Harm: accepting a planned story asks the person for an assistant it does not need.
  testWidgets('a story with issues dropped on Accept is accepted at once', (tester) async {
    final shown = await _show(tester);
    await _accept(tester, 'ST13');
    final story = shown.board.stories.singleWhere((each) => each.id == 'ST13');
    expect([shown.board.displayedState(story), shown.wizards.titles], ['Accepted', isEmpty]);
  });

  // Harm: a story whose issues were all rejected can be accepted by no way: the planner refuses the plain move.
  testWidgets('a story with only rejected issues dropped on Accept opens the start of the assistant', (tester) async {
    final shown = await _show(tester);
    final board = shown.source.board(shown.board.project);
    shown.source.push(shown.board.project, {
      ...board,
      'revision': '${board['revision']}+',
      'stories': [
        for (final each in _maps(board, 'stories'))
          each['id'] != 'ST13'
              ? each
              : {
                  ...each,
                  'issues': [
                    for (final issue in _maps(each, 'issues')) {...issue, 'state': 'Rejected'},
                  ],
                },
      ],
    });
    await settle(tester);
    await _accept(tester, 'ST13');
    expect(
      [shown.stateOf('ST13'), shown.wizards.titles],
      [
        'New',
        ['Start assistant in demo'],
      ],
    );
  });

  // Harm: the second of two pre-analyses is never asked for, or a card leads into the other story's terminal.
  testWidgets('two pre-analyses run at once, and each card opens its own terminal again and again', (tester) async {
    final shown = await _show(tester);
    final versions = {for (final story in shown.board.stories) story.id: story.version};
    for (final story in [_bare, _other]) {
      await _accept(tester, story);
      await _startIt(tester);
      final key = shown.board.runs.assistant.key!;
      final task = BlockTask(machine: 'box-id', project: 'demo', name: 'mock-assistant-$key');
      final row = BlockTaskRow(task: task, name: 'assistant', running: true, callerKey: key);
      shown.window.tasks('box-id').value = [...?shown.window.tasks('box-id').value, row];
      shown.starts.tasks.value = [...?shown.starts.tasks.value, row];
      await settle(tester);
      expect(shown.board.runs.assistant.state, AssistantStartState.ready, reason: 'its terminal was not opened yet');
    }
    expect(
      [
        for (final (words, story) in shown.source.asked) [words, story?.id, story?.seen],
      ],
      [
        for (final story in [_bare, _other])
          [
            'Analyze the story $story with me.',
            story,
            {story: versions[story]},
          ],
      ],
      reason: 'each start names its story and the version the person saw',
    );
    for (final story in [_bare, _other, _bare]) {
      await _press(tester, 'planning-pre-analysis-terminal $story');
    }
    final container = {for (final story in shown.board.stories) story.id: story.preAnalysis?.container};
    expect(
      [for (final (task, startedNow) in shown.window.openedTerminals) (task.name, startedNow)],
      [
        for (final story in [_bare, _other, _bare]) (container[story], false),
      ],
      reason: 'started anew, a second terminal would open beside the one that runs',
    );
  });

  // Harm: a second pre-analysis takes the first one's key and refusal away, which then waits for good without a word.
  testWidgets('a pre-analysis that waits is certified and refused by itself after another one started', (tester) async {
    final shown = await _show(tester);
    final runs = shown.board.runs;
    final pressed = <String>[];
    Future<void> begin(String story) => runs.beginAssistant(
      (words: 'Words for $story', agent: null, agentWords: '', model: ''),
      story: (id: story, seen: {story: shown.board.stories.singleWhere((each) => each.id == story).version}),
      press: (_, _, _, task) async => pressed.add(task.offer),
    );
    await begin(_bare);
    await settle(tester);
    final first = runs.preAnalysisOf(_bare)!;
    final key = first.key!;
    await begin(_other);
    final second = runs.assistant.key!;
    shown.starts.tasks.value = [
      BlockTaskRow(
        task: BlockTask(machine: 'box-id', project: 'demo', name: 'mock-assistant-$second'),
        name: 'assistant',
        running: true,
        callerKey: second,
      ),
    ];
    await settle(tester);
    shown.tell(
      _bare,
      StartedTask(offer: key, key: key, state: StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.noCertifiedKey),
    );
    await settle(tester);
    expect(second, isNot(key), reason: 'the line shows the newest');
    expect(runs.preAnalysisOf(_bare)?.waitWords, contains('needs a key that you certify'));
    await runs.preAnalysisOf(_bare)!.remedy!.run();
    expect(pressed, [key], reason: 'the key of its own task is certified');
    expect(runs.preAnalysisOf(_bare)!.state, AssistantStartState.starting, reason: 'it goes on by itself');
    shown.tell(
      _bare,
      StartedTask(
        offer: key,
        key: key,
        state: StartedTaskState.refused,
        refusal: const TaskRefusal(name: 'NoSpace', parameters: {}, detail: 'The disk is full.'),
      ),
    );
    await settle(tester);
    expect(runs.preAnalysisOf(_bare)!.state, AssistantStartState.failed);
    expect(
      [runs.assistant.key, runs.assistant.state],
      [second, AssistantStartState.ready],
      reason: 'the newest goes on',
    );
    shown.tell(_bare, null);
    await settle(tester);
    await _accept(tester, _bare);
    expect([_typed(tester), shown.wizards.head], ['Words for $_bare', isNotNull], reason: 'the next try says why');
  });

  // Harm: an older start waits for a key or a sign-in, and its card is silent or its button acts for the newer one.
  testWidgets('the card of each waiting pre-analysis says why and its button acts for its own start', (tester) async {
    final shown = await _show(tester);
    final runs = shown.board.runs;
    final pressed = <String>[];
    Object? refused = StateError('The person cancelled.');
    Future<void> begin(String story, String on) async {
      shown.source.waits = on;
      await runs.beginAssistant(
        (words: 'Words', agent: null, agentWords: '', model: ''),
        story: (id: story, seen: {story: shown.board.stories.singleWhere((each) => each.id == story).version}),
        press: (_, _, _, task) async {
          pressed.add(task.offer);
          if (refused case final refusal?) throw refusal;
        },
      );
      shown.tell(story, shown.source.last);
      await settle(tester);
    }

    Finder on(String story, String words) =>
        find.descendant(of: find.byKey(Key('planning-card $story')), matching: find.textContaining(words));
    await begin(_bare, StartedTaskWaitsOn.noCertifiedKey);
    final key = runs.preAnalysisOf(_bare)!.key;
    await begin(_other, StartedTaskWaitsOn.signInNeeded);
    expect(on(_bare, 'needs a key that you certify'), findsOneWidget, reason: 'the older one says its own reason');
    expect(on(_other, 'is not signed in on this machine'), findsOneWidget);
    expect([_terminalOf(_bare), _terminalOf(_other)], everyElement(findsNothing), reason: 'no task runs yet');
    pressed.clear();
    await tester.tap(on(_bare, 'Certify again'));
    await settle(tester);
    expect(on(_bare, 'Certify again'), findsOneWidget, reason: 'a key refused again is offered again');
    refused = null;
    await tester.tap(on(_bare, 'Certify again'));
    await settle(tester);
    expect(
      [pressed, shown.starts.signedIn],
      [
        [key, key],
        isEmpty,
      ],
      reason: 'the older start gets its key',
    );
    expect(on(_bare, 'The assistant waits'), findsNothing);
    await tester.tap(on(_other, 'Sign in to claude'));
    await settle(tester);
    expect(
      [pressed.length, shown.starts.signedIn],
      [
        2,
        ['claude'],
      ],
    );
    shown.tell(_other, _waits(runs.assistant.key!, StartedTaskWaitsOn.startsHeld));
    await settle(tester);
    expect(on(_other, 'Lift the hold in Porelo'), findsOneWidget);
    expect(
      find.byKey(const Key('planning-pre-analysis-remedy $_other')),
      findsNothing,
      reason: 'the line has no button for it either',
    );
  });

  // Harm: the certificate was canceled, and a window opened anew says nothing of the key the story waits for.
  testWidgets('a pre-analysis that waits for its key offers to certify it in a window opened anew', (tester) async {
    final pressed = <(String, String)>[];
    final shown = await _show(
      tester,
      press: (_, project, story, task) async => pressed.add((task.offer, '$project/$story/${task.repositoryKey}')),
    );
    final waiting = _waits('earlier', StartedTaskWaitsOn.noCertifiedKey);
    shown.source.last = waiting;
    shown.enter(_bare, waiting);
    await settle(tester);
    final card = find.byKey(const Key('planning-card $_bare'));
    expect(find.descendant(of: card, matching: find.textContaining('needs a key that you certify')), findsOneWidget);
    await tester.tap(find.descendant(of: card, matching: find.text('Certify again')));
    await settle(tester);
    expect(pressed, [('earlier', 'demo//null')], reason: 'the key is made for that start, over the whole project');
    expect(find.descendant(of: card, matching: find.textContaining('The assistant waits')), findsNothing);
  });

  // Harm: an assistant begun in another window ends what this one knows of the story's start, its words included.
  testWidgets('a pre-analysis that waits is followed on when another window starts an assistant', (tester) async {
    final shown = await _show(tester);
    final runs = shown.board.runs;
    await _accept(tester, _bare);
    await _startIt(tester);
    final key = runs.assistant.key!;
    shown.source.last = _waits(key, StartedTaskWaitsOn.startsHeld);
    shown.tell(_bare, shown.source.last);
    await settle(tester);
    expect(runs.assistant.waitWords, contains('Lift the hold'));
    shown.source.last = _waits('elsewhere', StartedTaskWaitsOn.vaultLocked);
    await tester.pump(const Duration(seconds: 20));
    await settle(tester);
    expect([runs.assistant.key, runs.assistant.waitWords], ['elsewhere', contains('is locked')]);
    final own = runs.preAnalysisOf(_bare)!;
    expect(
      [own.key, own.state, own.typed?.words],
      [key, AssistantStartState.waiting, 'Analyze the story $_bare with me.'],
    );
    shown.tell(_bare, _waits(key, StartedTaskWaitsOn.memoryShort));
    await settle(tester);
    expect(own.waitWords, contains('too little of your memory'), reason: 'the board tells how it goes on');
  });

  // Harm: the person presses the card's way into the terminal and nothing says why none opens.
  testWidgets('a terminal the window cannot open is said on the board', (tester) async {
    final shown = await _show(tester);
    await _accept(tester, _bare);
    await _startIt(tester);
    await _press(tester, 'planning-pre-analysis-terminal $_bare');
    expect(shown.window.openedTerminals, isEmpty);
    expect(shown.board.actionProblem, contains('does not know task mock-assistant-'));
  });

  // Harm: a refused move reads as started, or its second try starts an assistant that belongs to no story.
  testWidgets('a refused pre-analysis says why, and is tried again for the same story alone', (tester) async {
    final shown = await _show(tester);
    shown.source.refusal = const PlanningRefusal('MoveNotAllowed', {
      'item': _bare,
      'reason': 'The field Status has no option First look.',
    });
    await _accept(tester, _bare);
    await tester.enterText(find.byKey(const Key('assistant-words')), 'My own words');
    await _startIt(tester);
    expect(find.text('The field Status has no option First look.'), findsOneWidget);
    expect(shown.stateOf(_bare), 'New');
    await _accept(tester, _other);
    expect([_typed(tester), shown.wizards.head], ['Analyze the story ST11 with me.', null], reason: 'another story');
    await _press(tester, 'mock-wizard-cancel');
    shown.source.refusal = null;
    await _press(tester, 'planning-start-assistant');
    expect(_typed(tester), 'My own words');
    await _startIt(tester);
    expect([shown.source.asked.last.$2?.id, shown.stateOf(_bare)], [_bare, _state]);
  });

  // Harm: the story is accepted past its pre-analysis although its assistant still works, or reads as unworked.
  testWidgets('a story in pre-analysis is not accepted without issues and starts no work', (tester) async {
    final shown = await _show(tester);
    expect(find.byKey(const Key('planning-box $_state')), findsNothing, reason: 'nothing is dropped on the state');
    await _accept(tester, _bare);
    await _startIt(tester);
    await _accept(tester, _bare);
    final board = shown.board;
    expect([shown.stateOf(_bare), shown.wizards.titles.length], [_state, 1]);
    expect(
      find.descendant(of: find.byKey(const Key('planning-card $_bare')), matching: find.text('Work not reported')),
      findsNothing,
    );
    expect(_terminalOf(_bare), findsOneWidget);
    expect(board.states.where((each) => each.startsWork).map((each) => each.name), isNot(contains(_state)));
    expect(planningStateKind(board.state(_state)!, const {}), StateGroup.analysis, reason: 'nobody builds it');
    expect(board.runs.workingCount, 0, reason: 'its missing run is no lost record');
    final work = planningStoryWork(board, board.stories.singleWhere((each) => each.id == 'ST13'), 'In analysis');
    addTearDown(work.dispose);
    work.changeTarget(_state);
    expect(work.to, 'In analysis', reason: 'Start work never goes there');
  });

  // Harm: the drop does nothing and the person waits for an assistant this window never starts.
  testWidgets('a window that starts no assistant says so, and the story stays', (tester) async {
    final shown = await _show(tester, wizard: false);
    await _accept(tester, _bare);
    expect(shown.board.actionProblem, 'This window cannot show the steps of an assistant\'s start.');
    expect(shown.stateOf(_bare), 'New');
  });
}

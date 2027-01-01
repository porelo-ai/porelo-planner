import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show AssistantStart, AssistantStarted, StartedTask, StartedTaskState, StartedTaskWaitsOn;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/assistant_start.dart' show AssistantStartState;

import 'support/fake_machine_starts.dart';
import 'support/story_work_support.dart';

class _Source extends MockPlanningSource {
  StartedTask? last;
  int reads = 0;
  Completer<void>? gate;
  Completer<void>? asked;
  bool needsSignIn = false;
  bool needsKey = false;

  @override
  Future<AssistantStarted> startAssistant(
    String project,
    String words, {
    String? agent,
    String? model,
    AssistantStory? story,
    String? requestKey,
  }) async {
    await asked?.future;
    final order = await super.startAssistant(
      project,
      words,
      agent: agent,
      model: model,
      story: story,
      requestKey: requestKey,
    );
    if (!needsSignIn && !needsKey) return order;
    return AssistantStarted(
      task: order.task,
      start: StartedTask(
        offer: order.task.offer,
        key: order.task.offer,
        state: StartedTaskState.waiting,
        waitsOn: needsKey ? StartedTaskWaitsOn.noCertifiedKey : StartedTaskWaitsOn.signInNeeded,
        signInAgent: needsKey ? null : 'claude',
      ),
    );
  }

  @override
  Future<AssistantStart> getAssistantStart(String project) async {
    reads++;
    final answer = AssistantStart(projectFileLines: const [], last: last);
    if (gate case final gate?) await gate.future;
    return answer;
  }
}

StartedTask _answer(String state, {String? waitsOn}) =>
    StartedTask(offer: 'k', key: 'k', state: state, waitsOn: waitsOn);

const _typed = (words: 'w', agent: null, agentWords: '', model: '');

void main() {
  late _Source source;
  late MachinePlans plans;
  late ProjectBoard board;
  late FakeMachineStarts window;

  setUp(() async {
    source = _Source();
    window = FakeMachineStarts();
    final client = MockPlanningClient.of(source);
    plans = MachinePlans(client, agents: FakeAgents(), starts: (_, _) => window);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await source.end();
    });
    await pumpEventQueue();
    board = plans.boards.following!;
    board.runs.assistant.take(
      _answer(StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.vaultLocked),
      window: window,
      typed: _typed,
    );
    source.last = _answer(StartedTaskState.starting);
  });

  // Harm: the planner started the assistant long ago, and the board still says that it waits.
  test('a change of the board\'s work asks the planner again', () async {
    expect(board.runs.assistant.state, AssistantStartState.waiting);
    source.push(board.project, {...source.board(board.project), 'revision': 'r-next'});
    await pumpEventQueue();
    expect(board.runs.assistant.state, AssistantStartState.starting);
  });

  // Harm: what was read for one project or one start is shown for another.
  test('a read that comes after the board moved on changes nothing', () async {
    final start = board.runs.assistant;
    source.gate = Completer<void>();
    final reads = source.reads;
    source.push(board.project, {...source.board(board.project), 'revision': 'r-next'});
    await pumpEventQueue();
    expect(source.reads, reads + 1);
    source.last = null;
    await board.changeProject(source, 'other', bound: () => board.runs.planner = source);
    source.gate!.complete();
    await pumpEventQueue();
    expect(start.state, AssistantStartState.waiting);
    expect(board.runs.assistant.state, AssistantStartState.none, reason: 'the other project has its own');
  });

  // Harm: the key was certified before the start was shown, and the start is seen nowhere until Porelo lists it.
  test('a start whose key was certified before it is shown is under way', () async {
    const waits = StartedTask(
      offer: 'n',
      key: 'n',
      state: StartedTaskState.waiting,
      waitsOn: StartedTaskWaitsOn.noCertifiedKey,
    );
    board.runs.assistant.certified('n');
    board.runs.assistant.take(waits, window: window, typed: _typed);
    expect(board.runs.assistant.state, AssistantStartState.starting);
  });

  // Harm: another window began a newer assistant, and this board says for good that the one before is starting.
  test('a start the planner tells nothing more of gives way to the newest one', () async {
    source.last = StartedTask(offer: 'n', key: 'n', state: StartedTaskState.starting);
    source.push(board.project, {...source.board(board.project), 'revision': 'r-next'});
    await pumpEventQueue();
    expect([board.runs.assistant.key, board.runs.assistant.state], ['n', AssistantStartState.starting]);
  });

  // Harm: a start begun on the project the person left stands on the one they see.
  test('a start of a board that moved on is not shown', () async {
    final begun = board.runs.assistant;
    source.asked = Completer<void>();
    final asked = board.runs.beginAssistant(_typed);
    expect([begun.state, begun.step], [AssistantStartState.starting, 'Checking whether it can start']);
    source.last = null;
    await board.changeProject(source, 'other', bound: () => board.runs.planner = source);
    source.asked!.complete();
    await asked;
    expect(board.runs.assistant.state, AssistantStartState.none);
    expect(begun.state, AssistantStartState.none, reason: 'nor does it start for ever on the project left');
  });

  // Harm: the connection breaks while Porelo looks at the start, and neither the start nor its refusal is ever seen.
  test('a start asked for stays through a new connection to its machine', () async {
    for (final fails in [false, true]) {
      board.runs.assistant.forget();
      source.asked = Completer<void>();
      final asked = board.runs.beginAssistant(_typed);
      final start = board.runs.assistant;
      board.runs.planner = _Source();
      expect(board.runs.assistant, same(start));
      fails ? source.asked!.completeError(StateError('gone')) : source.asked!.complete();
      await asked;
      expect(start.state, fails ? AssistantStartState.failed : isNot(AssistantStartState.none));
      board.runs.planner = source;
    }
  });

  // Harm: a second start is asked for beside the first, is never sent, and its line stands for good.
  test('a start that was not asked for leaves no line', () async {
    board.runs.assistantPending = true;
    await board.runs.beginAssistant(_typed);
    expect(board.runs.assistant.state, AssistantStartState.none);
  });

  // Harm: the window certifies the key and the board says nothing of it, or offers to certify it a second time.
  test('a start whose key is being certified is shown, and a refused key leaves nothing of it', () async {
    for (final refused in [false, true]) {
      source.needsKey = true;
      board.runs.assistant.forget();
      final certified = Completer<void>();
      final asked = board.runs.beginAssistant(_typed, press: (_, _, _, _) => certified.future);
      await pumpEventQueue();
      final start = board.runs.assistant;
      expect([start.state, start.step], [AssistantStartState.starting, 'Certifying its key']);
      expect(start.remedy, isNull);
      refused ? certified.completeError(StateError('refused')) : certified.complete();
      await asked;
      expect(start.state, refused ? AssistantStartState.none : AssistantStartState.starting);
      expect(board.actionProblem, refused ? isNotNull : isNull);
    }
  });

  // Harm: after a new connection Certify again says that the board moved on, and the key is never made.
  test('a key needed later is certified over the connection the board has then', () async {
    final asked = <PlannerSource>[];
    source.needsSignIn = true;
    board.runs.assistant.forget();
    await board.runs.beginAssistant(_typed, press: (source, _, _, _) async => asked.add(source));
    final start = board.runs.assistant;
    final anew = _Source();
    board.runs.planner = anew;
    start.hear(
      StartedTask(
        offer: start.key!,
        key: start.key!,
        state: StartedTaskState.waiting,
        waitsOn: StartedTaskWaitsOn.noCertifiedKey,
      ),
    );
    await start.remedy!.run();
    expect(asked, [same(anew)]);
    expect(start.state, AssistantStartState.starting);
  });

  // Harm: a window opened later drops the line without a word once the start needs a key it cannot certify.
  test('a start of another window that needs a key is said', () async {
    source.last = _answer(StartedTaskState.waiting, waitsOn: StartedTaskWaitsOn.noCertifiedKey);
    source.push(board.project, {...source.board(board.project), 'revision': 'r-key'});
    await pumpEventQueue();
    expect(board.runs.assistant.state, AssistantStartState.none, reason: 'another one may begin');
    expect(board.actionProblem, contains('cannot certify the key it needs'));
  });

  // Harm: a connection made anew takes the line away, or one to another machine keeps it.
  test('a start stays through a new connection to its machine, and goes with another machine', () async {
    final start = board.runs.assistant;
    board.runs.planner = _Source();
    expect(board.runs.assistant, same(start));
    window = FakeMachineStarts();
    board.runs.planner = _Source();
    expect(board.runs.assistant.state, AssistantStartState.none);
  });
}

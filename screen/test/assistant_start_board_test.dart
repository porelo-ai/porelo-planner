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

  @override
  Future<AssistantStarted> startAssistant(
    String project,
    String words, {
    String? agent,
    String? model,
    String? requestKey,
  }) async {
    await asked?.future;
    return super.startAssistant(project, words, agent: agent, model: model, requestKey: requestKey);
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
    expect([begun.state, begun.step], [AssistantStartState.starting, 'Waiting for Porelo']);
    source.last = null;
    await board.changeProject(source, 'other', bound: () => board.runs.planner = source);
    source.asked!.complete();
    await asked;
    expect(board.runs.assistant.state, AssistantStartState.none);
    expect(begun.state, AssistantStartState.none, reason: 'nor does it start for ever on the project left');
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

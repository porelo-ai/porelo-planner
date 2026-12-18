import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/block/block_place.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/fake_planning.dart';
import 'support/story_work_support.dart';

/// The title the second machine reports for the story both machines plan.
const _elsewhereTitle = 'Story supplied by another machine';

/// A machine's planner whose streams of the board are written down, opened and let go, in one order kept by the test.
class _Machine extends MockPlanningSource {
  _Machine(super.label, this.order, {String? title}) {
    final board = mockPlanningBoard();
    if (title != null) {
      for (final story in (board['stories'] as List).cast<Map<String, dynamic>>()) {
        if (story['id'] == 'ST291') story['title'] = title;
      }
    }
    boards['demo'] = board;
  }

  final List<String> order;
  StreamController<BoardSnapshot>? _open;

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    order.add('open $label');
    final inner = super.watchStories(project);
    StreamSubscription<BoardSnapshot>? subscription;
    late final StreamController<BoardSnapshot> outer;
    outer = StreamController<BoardSnapshot>(
      onListen: () => subscription = inner.listen(outer.add, onError: outer.addError, onDone: outer.close),
      onCancel: () {
        order.add('let go of $label');
        return subscription?.cancel();
      },
    );
    _open = outer;
    return outer.stream;
  }

  /// Fails the stream open now, as a planner that stops answering does.
  void failWatch() => _open?.addError(const PlanningRefusal('Unreachable', {}, 'the planner stopped answering'));
}

Future<void> _turns(WidgetTester tester) async {
  await tester.runAsync(() => Future<void>.delayed(Duration.zero));
  await settle(tester);
}

void main() {
  // Harm: the machine chosen in Start work is never read, since only the board shown is followed, so its own story
  // and proposal never show and the start stays on the machine shown before; or its entry is not named by its machine
  // alone, so the window's choice of it by that name misses.
  testWidgets('choosing another machine in Start work follows its board and reads its own story', (tester) async {
    tester.view
      ..physicalSize = const Size(1280, 900)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final order = <String>[];
    final local = _Machine('local', order);
    final elsewhere = _Machine('elsewhere', order, title: _elsewhereTitle);
    final client = FakePlanningClient([provider('local', local), provider('elsewhere', elsewhere)]);
    final plans = MachinePlans(client);
    await _turns(tester);
    expect(order, ['open local'], reason: 'only the board shown is followed');

    final shown = plans.boards.selected!;
    final work = planningStoryWork(
      shown,
      shown.stories.firstWhere((story) => story.id == 'ST291'),
      'In analysis',
      machines: plans.boards.machinesOf(shown),
    );
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: StoryWorkWizard(work))));
    await _turns(tester);
    await tester.tap(find.byKey(const Key('story-work-machine')));
    await settle(tester);
    // Chosen by the machine's name alone, as the window chooses it.
    await tester.tap(find.text('elsewhere').last);
    await _turns(tester);
    await _turns(tester);

    expect(order, [
      'open local',
      'let go of local',
      'open elsewhere',
    ], reason: 'the chosen machine\'s stream opens and the one shown before is let go');
    expect(
      plans.boards.sourceOf(plans.boards.selected!),
      'elsewhere',
      reason: 'the chosen machine\'s board is the one followed',
    );
    expect(work.board, same(plans.boards.selected), reason: 'the start stands on the chosen machine\'s board');
    expect(work.story.title, _elsewhereTitle, reason: 'the story is the chosen machine\'s own');
    expect(
      elsewhere.work.calls.where((call) => call.$1 == 'ProposeStoryWork'),
      isNotEmpty,
      reason: 'the chosen machine was asked for its own proposal',
    );

    await tester.pumpWidget(const SizedBox.shrink());
    work.dispose();
    plans.dispose();
    client.dispose();
    await tester.runAsync(() async {
      await local.end();
      await elsewhere.end();
    });
  });

  // Harm: when the stream of the machine shown fails, no other machine of the project is read any more, so the board
  // stays dead although another machine plans the project; or the detail open loses its own machine's story.
  test('a failed stream falls back to another machine of the project, and the detail keeps its own board', () async {
    final order = <String>[];
    final local = _Machine('local', order);
    final elsewhere = _Machine('elsewhere', order, title: _elsewhereTitle);
    final client = FakePlanningClient([provider('local', local), provider('elsewhere', elsewhere)]);
    final plans = MachinePlans(client);
    addTearDown(() async {
      plans.dispose();
      client.dispose();
      await local.end();
      await elsewhere.end();
    });
    await pumpEventQueue();
    // A story opened from the board names its machine, as the window's place does.
    plans.boards.select('demo', source: 'local');
    await pumpEventQueue();
    final detail = plans.boards.at('local', 'demo')!;
    expect(order, ['open local']);
    expect(detail.live, isTrue);

    local.failWatch();
    await pumpEventQueue();

    expect(order, [
      'open local',
      'let go of local',
      'open elsewhere',
    ], reason: 'the other machine\'s stream opens once the shown one failed');
    expect(
      plans.boards.sourceOf(plans.boards.selected!),
      'elsewhere',
      reason: 'the board falls back to the other machine',
    );
    expect(plans.boards.selected!.live, isTrue);
    expect(
      plans.boards.selected!.stories.firstWhere((story) => story.id == 'ST291').title,
      _elsewhereTitle,
      reason: 'the board shows the other machine\'s story',
    );
    expect(
      detail.stories.firstWhere((story) => story.id == 'ST291').title,
      isNot(_elsewhereTitle),
      reason: 'the detail keeps the story of its own machine',
    );
  });

  // Harm: going back from the detail to the board, whose place still names the machine whose stream failed, follows
  // that machine again, so the board shows its stale story in place of the machine that took over.
  testWidgets('the board\'s place naming the failed machine keeps the machine that took over', (tester) async {
    final order = <String>[];
    final host = FakeBlockHost()..limitsAsked = Future.value();
    addTearDown(host.dispose);
    host.machines.value = [_blockMachine('laptop', here: true), _blockMachine('elsewhere')];
    final laptop = _Machine('laptop', order);
    final elsewhere = _Machine('elsewhere', order, title: _elsewhereTitle);
    // As the window wires them: one provider per machine, named as the machine, the current one preferred.
    final client = MockPlanningClient(
      () => [
        for (final machine in host.machines.value)
          PlanningProvider(
            name: machine.name,
            connected: true,
            projects: const ['demo'],
            tracker: machine.name == 'laptop' ? laptop : elsewhere,
            planner: machine.name == 'laptop' ? laptop : elsewhere,
          ),
      ],
      changes: host.machines,
      currentProvider: () => 'laptop',
    );
    final block = PlanningBlock(host, client: client);
    addTearDown(block.dispose);
    addTearDown(
      () => tester.runAsync(() async {
        await laptop.end();
        await elsewhere.end();
      }),
    );
    const frame = BlockPageFrame(note: SizedBox(), help: SizedBox());
    Future<void> show(PlanningPlace at) async {
      final place = BlockPlace(machine: 'laptop', place: planningPlaceWritten(at));
      host.go(place);
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: block.page(place, frame))));
      await _turns(tester);
      await _turns(tester);
    }

    await show(const BoardPlace(project: 'demo', source: 'laptop', story: 'ST291'));
    expect(block.boards.sourceOf(block.boards.selected!), 'laptop');

    laptop.failWatch();
    await _turns(tester);
    expect(block.boards.sourceOf(block.boards.selected!), 'elsewhere', reason: 'the other machine took over');

    // The breadcrumb's board place keeps the machine the story was opened from.
    await show(const BoardPlace(project: 'demo', source: 'laptop'));

    expect(block.boards.sourceOf(block.boards.selected!), 'elsewhere', reason: 'the machine that took over stays');
    expect(
      block.boards.selected!.stories.firstWhere((story) => story.id == 'ST291').title,
      _elsewhereTitle,
      reason: 'the board shows the story of the machine that took over',
    );
  });
}

BlockMachine _blockMachine(String id, {bool here = false}) => BlockMachine(
  id: id,
  name: id,
  kind: here ? 'local' : 'host',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
  projects: const [BlockProject('demo')],
);

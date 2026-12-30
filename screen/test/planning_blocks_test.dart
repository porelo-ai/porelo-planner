import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/porelo_planning.dart';
import 'package:porelo_planning/src/board/board_models.dart';
import 'package:porelo_planning/src/board/board_work.dart';
import 'package:porelo_planning/src/board/planning_board.dart';

import 'support/planned_window.dart';

/// Counts how often the planner's board is followed.
class _Counted extends MockPlanningSource {
  int followed = 0;

  @override
  Stream<BoardSnapshot> watchStories(String project) {
    followed++;
    return super.watchStories(project);
  }
}

final _assistant = find.byKey(const Key('planning-start-assistant'));

const _frame = BlockPageFrame(note: SizedBox(), help: SizedBox());

Widget _page(Block block, BlockPlace place) => MaterialApp(
  home: Scaffold(
    body: KeyedSubtree(key: ValueKey(block.id), child: block.page(place, _frame)),
  ),
);

void main() {
  late Map<String, FakeBlockHost> hosts;
  late _Counted source;

  FakeBlockHost hostOf(String id) =>
      hosts.putIfAbsent(id, () => FakeBlockHost()..machines.value = [machineOf('laptop')]);

  setUp(() {
    hosts = {};
    source = _Counted();
  });

  Future<void> end(WidgetTester tester, Iterable<Block> blocks) async {
    await tester.pumpWidget(const SizedBox());
    for (final block in blocks) {
      block.dispose();
    }
    await tester.pump(const Duration(seconds: 1));
  }

  testWidgets('the two blocks stand directly under the machine, the board first', (tester) async {
    final blocks = planningBlocks(hostOf, client: MockPlanningClient.of(source));
    await tester.pump(const Duration(seconds: 1));

    expect([for (final block in blocks) (block.id, block.name)], [('board', 'Board'), ('plans', 'Plans')]);
    for (final block in blocks) {
      final rows = block.entries(hostOf(block.id).machines.value.first.id).value;
      expect(rows.where((row) => row.parent == null).map((row) => (row.id, row.label)), [(block.id, block.name)]);
    }
    await end(tester, blocks);
  });

  // Harm: a window started on a kept place shows no row as selected, or another project than the place names.
  for (final id in ['board', 'plans']) {
    testWidgets('a place of no machine the $id block holds as it is made takes this computer', (tester) async {
      final kept = id == 'board'
          ? const BoardPlace(project: 'demo').written
          : const PlansPlace(project: 'demo').written;
      hostOf(id).go(BlockPlace(place: kept));
      final blocks = planningBlocks(hostOf, client: MockPlanningClient.of(source));
      final machine = hostOf(id).machines.value.first.id;
      expect(hostOf(id).place, BlockPlace(machine: machine, place: kept));
      await end(tester, blocks);
    });
  }

  // Harm: the planner is asked twice for every board and its events are followed twice.
  testWidgets('both blocks read a project once and follow one stream, also after a refresh', (tester) async {
    final blocks = planningBlocks(hostOf, client: MockPlanningClient.of(source));
    await tester.pumpWidget(_page(blocks.first, BlockPlace(place: const BoardPlace().written)));
    await tester.pump(const Duration(seconds: 1));
    expect(_assistant, findsOneWidget, reason: 'the plans fill the places of the board');
    await tester.pumpWidget(_page(blocks.last, BlockPlace(place: const PlansPlace().written)));
    await tester.pump(const Duration(seconds: 1));
    expect(source.followed, 1, reason: 'one stream for both');

    for (final block in blocks) {
      await block.refresh();
    }
    await tester.pump(const Duration(seconds: 1));
    expect(source.followed, lessThanOrEqualTo(2), reason: 'a refresh of both opens the stream at most once anew');
    await end(tester, blocks);
  });

  // Harm: the board alone asks a planner for runs nobody shows, or cannot be drawn without them.
  testWidgets('the board alone shows its stories, follows no run and offers no start', (tester) async {
    final block = BoardBlock(hostOf('board'), client: MockPlanningClient.of(source));
    await tester.pumpWidget(_page(block, BlockPlace(place: const BoardPlace().written)));
    await tester.pump(const Duration(seconds: 1));

    expect(tester.takeException(), isNull);
    expect(source.followed, 1);
    expect(block.core.here.boards.sources.single.work, isA<NoBoardWork>(), reason: 'nothing works its stories');
    expect(_assistant, findsNothing);
    expect(block.core.here.boards.sources.single.stories, isNotEmpty, reason: 'the board is read');
    await end(tester, [block]);
  });

  testWidgets('the plans alone list the plans and speak for the planner themselves', (tester) async {
    final block = PlansBlock(hostOf('plans'), client: MockPlanningClient.of(source));
    await tester.pumpWidget(_page(block, BlockPlace(place: const PlansPlace().written)));
    await tester.pump(const Duration(seconds: 1));

    expect(tester.takeException(), isNull);
    expect(block.core.here.boards.sources.single.work, isNot(isA<NoBoardWork>()), reason: 'the runs are followed');
    expect((await block.level(BlockLogLevel.info)).whyNot, isNotNull, reason: 'it asks the planner itself');
    await end(tester, [block]);
  });

  // Harm: the first block let go takes the connection of the other with it.
  for (final first in ['board', 'plans']) {
    testWidgets('the $first block let go first leaves the other working', (tester) async {
      final blocks = planningBlocks(hostOf, client: MockPlanningClient.of(source));
      final gone = blocks.singleWhere((block) => block.id == first);
      final left = blocks.singleWhere((block) => block.id != first);
      await tester.pump(const Duration(seconds: 1));
      gone.dispose();

      final place = left.id == 'board' ? const BoardPlace().written : const PlansPlace().written;
      await tester.pumpWidget(_page(left, BlockPlace(place: place)));
      await tester.pump(const Duration(seconds: 1));
      expect(tester.takeException(), isNull);
      expect(left.entries(hostOf(left.id).machines.value.first.id).value.first.id, left.id, reason: 'its row stands');
      if (left is BoardBlock) {
        expect(left.core.here.boards.sources.single.live, isTrue, reason: 'its board is still followed');
        expect(_assistant, findsNothing, reason: 'nothing of a run stands on it any more');
      }
      await end(tester, [left]);
    });
  }

  // Harm: the level is told to the planner twice, or the plans refuse it although the board took it.
  testWidgets('with both blocks the board alone answers for the log level', (tester) async {
    final blocks = planningBlocks(hostOf, client: MockPlanningClient.of(source));
    expect((await blocks.first.level(BlockLogLevel.info)).whyNot, isNotNull, reason: 'the stand-in takes none');
    expect((await blocks.last.level(BlockLogLevel.info)).whyNot, isNull, reason: 'the plans leave it to the board');
    await end(tester, blocks);
  });

  test('a place reads back from its own text', () {
    const board = BoardPlace(project: 'demo', source: 'here', story: 'ST1', issue: 'AB1');
    const plans = PlansPlace(project: 'demo', plan: 'p1', view: PlansView.plan);
    expect(BoardPlace.of(board.written), board);
    expect(PlansPlace.of(plans.written), plans);
    expect(BoardPlace.of(null), const BoardPlace());
    expect(PlansPlace.of(''), const PlansPlace());
  });
}

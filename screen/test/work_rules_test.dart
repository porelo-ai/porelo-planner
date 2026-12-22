import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show WorkRules;
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/http_planner.dart';
import 'support/whole_work.dart';

void main() {
  const route = 'GET /projects/demo/work/rules';

  int reads(HttpPlanner planner) => planner.targets.where((target) => target == route).length;

  /// A watch of the demo project's board, as a board shown holds one.
  void watched(HttpPlanner planner, TrackerSource tracker) {
    final watching = tracker.watchStories('demo').listen((_) {});
    addTearDown(watching.cancel);
  }

  // Harm: work is started by rules the project has changed since, or the rules are read again on every move.
  test('the work rules are read with the first work and again only when their digest is another', () async {
    final (planner, source) = await startedSources(backoff: const Duration(milliseconds: 1));
    final streams = HttpStreams(planner, first: false);
    final rules = source.planner.watchRules('demo')..addListener(() {});
    watched(planner, source.tracker);
    String? order() => rules.value?.rules?.rules.single.order;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    expect((reads(planner), rules.value), (0, null), reason: 'nothing is known before the board');

    streams.opened.last.add(wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [])));
    streams.opened.last.add(workEvent('r1', rules: 'one'));
    await untilHolds(() => order() == 'Build it.', 'the rules of the first work');

    planner.routes[route] = () =>
        HttpReply(200, workRulesAnswer(order: 'Build again.', faults: ['stories/work.yml: Reading: no such role']));
    final workflow = workflowAnswer('r2');
    streams.opened.last
      ..add(
        changeEvent(1, 'r1', 'r2', {
          'storyOrder': ['ST1'],
        }),
      )
      ..add(workEvent('r2', frame: 1))
      ..add(changeEvent(2, 'r2', 'r2', {'states': workflow['states'], 'phases': workflow['phases']}))
      ..add(workEvent('r2', rules: 'two', frame: 2));
    await untilHolds(() => order() == 'Build again.', 'the rules after an edit of the files');
    expect(reads(planner), 2, reason: 'neither a move nor a told workflow reads the rules');
    expect(rules.value!.rules!.faults, ['stories/work.yml: Reading: no such role']);

    await streams.end();
    await untilHolds(() => streams.opened.length == 2, 'the stream opened again');
    streams.opened.last
      ..add(wholeEvent(boardDocument('r3', [storyAnswer('ST1', 'Backlog')], [])))
      ..add(workEvent('r3', rules: 'two'));
    final work = source.planner.watchWork('demo');
    await untilHolds(() => work.value?.revision == 'r3', 'the work after the reconnect');
    expect(reads(planner), 2, reason: 'the same rules are not read again');

    planner.routes[route] = () => HttpReply(200, workRulesAnswer(order: 'Build once more.'));
    streams.opened.last.add(workEvent('r3', rules: 'three', frame: 1));
    await untilHolds(() => order() == 'Build once more.', 'the rules edited alone');
    expect(reads(planner), 3, reason: 'one read for each digest');
  });

  // Harm: a start is offered by rules the planner could not answer, or never again after it can.
  for (final (what, refused, why) in <(String, HttpReply Function(), String)>[
    (
      'are refused',
      () => HttpReply.problem('StoreUnreachable', {}, 'The repository cannot be reached.', 504),
      'The repository cannot be reached.',
    ),
    ('come in another form', () => HttpReply(200, {'rules': 'none', 'faults': <String>[]}), 'cannot be read at rules'),
  ]) {
    test('work rules that $what are not known until a later read answers them', () async {
      final (planner, source) = await startedSources(backoff: const Duration(milliseconds: 5));
      final streams = HttpStreams(planner, first: false);
      final board = ProjectBoard(source.tracker, 'demo')..runs.planner = source.planner;
      addTearDown(board.dispose);
      expect(board.runs.rules, isNull);
      await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
      streams.opened.last
        ..add(wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [])))
        ..add(workEvent('r1', rules: 'one'));
      await untilHolds(() => board.runs.rules != null, 'the rules');

      var answers = false;
      planner.routes[route] = () => answers ? HttpReply(200, workRulesAnswer()) : refused();
      // Rules the planner cannot read have no digest, in a whole frame.
      streams.opened.last.add(workEvent('r1'));
      await untilHolds(() => board.runs.rules == null, 'the rules no longer known');
      expect(board.runs.problems.values.single, contains(why), reason: 'the person reads why');
      final before = reads(planner);
      await untilHolds(() => reads(planner) > before, 'the read made again');
      expect(board.snapshot!.revision, 'r1', reason: 'the board stands');
      expect(board.runs.startUnavailable(board.stories.single), 'the work rules are not known yet');

      answers = true;
      await untilHolds(() => board.runs.rules != null, 'the rules');
      expect(board.runs.problems, isEmpty);
      expect(board.runs.rules!.of('Building')!.done, 'Finished');
      expect(streams.opened, hasLength(1), reason: 'the board\'s stream goes on');
    });
  }

  // Harm: rules read again that say the same redraw the board and end a dialog the person has open.
  test('rules read again with the same words tell nobody, and other words do', () async {
    var state = 'Building';
    final watch = RulesWatch(
      () async => WorkRules.fromJson({
        'rules': [
          wholeWorkRule({'state': state, 'done': 'Review'}),
        ],
        'faults': <String>[],
      }),
      backoff: const Duration(milliseconds: 1),
      backoffMost: const Duration(milliseconds: 1),
    );
    addTearDown(watch.dispose);
    var told = 0;
    watch.addListener(() => told++);
    await watch.read();
    await watch.read();
    expect(told, 1, reason: 'the second read answered equal rules');
    state = 'Reading';
    await watch.read();
    expect(told, 2, reason: 'another rule is told');
  });

  // Harm: a board the window closed has the planner asked for its rules for ever, or one opened later never asks.
  test('a failed read is made again only while somebody listens, and at once for the next who does', () async {
    var asked = 0;
    final watch = RulesWatch(
      () async {
        asked++;
        throw const PlanningRefusal('PlannerUnreachable', {}, 'gone');
      },
      backoff: const Duration(milliseconds: 1),
      backoffMost: const Duration(milliseconds: 1),
    );
    addTearDown(watch.end);
    await watch.read();
    await Future<void>.delayed(const Duration(milliseconds: 50));
    expect(asked, 1, reason: 'nobody listens');

    void heard() {}
    watch.addListener(heard);
    await untilHolds(() => asked >= 3, 'the read made again');

    watch.end();
    final ended = asked;
    await Future<void>.delayed(const Duration(milliseconds: 50));
    expect(asked, ended, reason: 'a connection closed asks no more');
  });
}

import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show IssueReply, PlanCandidate, PlanCandidates;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board/planning_board.dart';
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/plan_pick.dart';
import 'package:porelo_planning/src/plans/plan_pick_model.dart';
import 'package:porelo_planning/src/plans/plan_pick_words.dart';
import 'package:porelo_planning/src/shared/client.dart';

import 'support/story_work_support.dart';

/// A planner whose answers a test holds back, sends in its own order or replaces by a refusal.
class _Planner extends MockPlanningSource {
  /// While set, each read of the candidates waits here for its turn, with its text.
  List<(String?, Completer<void>)>? waiting;

  /// Refuses the reads of the candidates with this text.
  final Map<String?, PlanningRefusal> refused = {};

  /// While set, each read of an issue waits here for its turn, with its id.
  List<(String, Completer<void>)>? issuesWaiting;

  @override
  Future<PlanCandidates> readPlanCandidates(String project, {String? text}) async {
    final answer = await super.readPlanCandidates(project, text: text);
    if (waiting case final list?) {
      final turn = Completer<void>();
      list.add((text, turn));
      await turn.future;
    }
    if (refused[text] case final refusal?) throw refusal;
    return answer;
  }

  @override
  Future<IssueReply> getIssue(String project, String issue) async {
    if (issuesWaiting case final list?) {
      final turn = Completer<void>();
      list.add((issue, turn));
      await turn.future;
    }
    return super.getIssue(project, issue);
  }
}

Map<String, dynamic> _issue(
  String id, {
  String state = 'Backlog',
  String? size = 'S',
  List<String> blockedBy = const [],
  String? parent,
  String text = '',
}) => {
  'id': id,
  'repository': id.startsWith('W') ? 'window' : 'planner',
  'title': 'Issue $id',
  'state': state,
  'size': ?size,
  'priority': 'Medium',
  'blockedBy': blockedBy,
  'parent': ?parent,
  'link': 'https://example.org/$id',
  'text': text,
};

/// A board at [revision] with the story ST1 holding [first], ST2 holding [second] and the issues [loose] of no story.
Map<String, dynamic> _boardOf(
  List<Map<String, dynamic>> first, {
  List<Map<String, dynamic>> second = const [],
  List<Map<String, dynamic>> loose = const [],
  String revision = 'r1',
}) => {
  ...mockPlanningBoard(),
  'revision': revision,
  'rules': <Object>[],
  'repositoryWarnings': <Object>[],
  'stories': [
    {'id': 'ST1', 'title': 'The first story', 'state': 'Backlog', 'issues': first},
    {'id': 'ST2', 'title': 'The second story', 'state': 'Backlog', 'issues': second},
  ],
  'issues': loose,
};

/// Lets every answer that is due arrive.
Future<void> _due() => Future<void>.delayed(const Duration(milliseconds: 5));

/// The picker's state over a board of [source], once the planner has judged it unless [source] holds its answers.
Future<(ProjectBoard, PlanPick)> _pick(_Planner source, {Set<String> held = const {}}) async {
  final board = ProjectBoard(source, 'demo');
  await _due();
  final pick = PlanPick(board: board, source: source, held: () => held);
  await _due();
  addTearDown(() async {
    pick.dispose();
    board.dispose();
    await source.end();
  });
  return (board, pick);
}

List<String> _picks(PlanPick pick) => [
  for (final each in pick.picks) [?each.story, each.issue].join(':'),
];

List<String> _listed(PlanPick pick) => [
  for (final story in pick.stories)
    for (final issue in story.issues) issue.id,
];

Map<String, PlanCandidate> _judged(Map<String, (bool, List<(String, String?)>)> candidates) => {
  for (final MapEntry(key: id, value: (ready, reasons)) in candidates.entries)
    id: PlanCandidate.fromJson({
      'issue': id,
      'built': false,
      'ready': ready,
      'reasons': [
        for (final (kind, names) in reasons) {'kind': kind, 'names': ?names},
      ],
    }),
};

void main() {
  // Harm: an issue that no draft can release is picked, since its state alone says Backlog, and the release of the
  // draft is refused; or the person cannot learn why.
  test('an issue the planner refuses is not listed first, cannot be picked and says why', () async {
    final source = _Planner()
      ..boards['demo'] = _boardOf([_issue('A1'), _issue('A2'), _issue('A3', size: null)])
      ..plans['demo'] = {
        'id': 'round',
        'state': 'RUNNING',
        'placements': [
          {'group': 'ST1:A2'},
        ],
      };
    final (_, pick) = await _pick(source);
    expect(_listed(pick), ['A1']);
    pick.view = PlanPickView.everything;
    expect(_listed(pick), ['A1', 'A2', 'A3']);
    pick
      ..toggle('A2')
      ..take('A3');
    expect(pick.picked, 0);
    pick.toggleStory(pick.stories.first);
    expect(_picks(pick), ['ST1:A1'], reason: 'the story takes its ready issue alone');
    expect(pick.say('A2').words, contains('the plan round holds it'));
    expect(pick.say('A3').words, contains('no estimate'));
  });

  // Harm: a story's checkbox picks issues the search or a filter hides, which the person never sees join the plan.
  test('a story picks only its ready issues that are shown', () async {
    final source = _Planner()..boards['demo'] = _boardOf([_issue('A1'), _issue('W1'), _issue('W2', state: 'New')]);
    final (_, pick) = await _pick(source);
    pick.repository = 'window';
    pick.view = PlanPickView.everything;
    pick.toggleStory(pick.stories.first);
    expect(_picks(pick), ['ST1:W1']);
  });

  // Harm: an issue of no story reaches the draft under a story, or an issue two stories list reaches it twice, which
  // the planner refuses, so it can never join a draft.
  test('the picked issues go to a draft in the board\'s order, each once with its first story or none', () async {
    final source = _Planner()
      ..boards['demo'] = _boardOf([_issue('A1'), _issue('A2')], second: [_issue('A1')], loose: [_issue('N1')]);
    final (_, pick) = await _pick(source);
    for (final id in ['N1', 'A2', 'A1']) {
      pick.toggle(id);
    }
    expect(_picks(pick), ['ST1:A1', 'ST1:A2', 'N1']);
    expect((pick.picked, pick.pickedStories, pick.count(PlanPickView.ready)), (3, 1, 3));
  });

  // Harm: a sub-issue deep below a story's issue is sent with that story, which the planner refuses as not in it, so the
  // draft cannot be released.
  test('a sub-issue goes with its story only directly below an issue the story names', () async {
    final source = _Planner()
      ..boards['demo'] = _boardOf([_issue('A1'), _issue('A1.1', parent: 'A1'), _issue('A1.1.1', parent: 'A1.1')]);
    final (_, pick) = await _pick(source);
    pick.toggleStory(pick.stories.single);
    expect(_picks(pick), ['ST1:A1', 'ST1:A1.1', 'A1.1.1']);
  });

  // Harm: an answer to words typed before lists issues that do not hold the words in the field.
  test('a search finds a word of an issue\'s text, and a late answer to other words changes nothing', () async {
    final source = _Planner()..boards['demo'] = _boardOf([_issue('A1', text: 'a rare lantern'), _issue('A2')]);
    final (_, pick) = await _pick(source);
    pick.search(' lantern ');
    await _due();
    expect(source.candidateReads.last, 'lantern', reason: 'asked without the blanks around it');
    expect(_listed(pick), ['A1'], reason: 'found by its text alone');
    final waiting = source.waiting = [];
    pick.search('A2');
    await _due();
    pick.search('A1');
    waiting.single.$2.complete();
    await _due();
    expect(_listed(pick), ['A1'], reason: 'the answer to A2 is dropped');
    expect(waiting.last.$1, 'A1', reason: 'the words in the field are asked next');
    pick.search('');
    waiting.last.$2.complete();
    await _due();
    expect(_listed(pick), ['A1', 'A2'], reason: 'an empty field lists every one, whatever is answered late');
    expect(source.candidateReads, isNot(contains('')), reason: 'no empty text is sent, which the planner refuses');
  });

  // Harm: a refused search takes away what is picked, or the judgment an issue is picked by.
  test('a refused search says so and leaves the first read standing', () async {
    final source = _Planner()..boards['demo'] = _boardOf([_issue('A1'), _issue('A2')]);
    source.refused['A1'] = const PlanningRefusal('InvalidInput', {}, 'The words are too many.');
    final (_, pick) = await _pick(source);
    pick
      ..toggle('A2')
      ..search('A1');
    await _due();
    expect(pick.searchProblem, contains('The words are too many.'));
    expect(_listed(pick), ['A1', 'A2']);
    expect(_picks(pick), ['ST1:A2']);
  });

  // Harm: issues are picked that nothing judged, or judged on a board that is gone.
  test('nothing can be picked while the planner has not judged, or refuses to judge, the board shown', () async {
    final source = _Planner()..boards['demo'] = _boardOf([_issue('A1'), _issue('A2')]);
    final waiting = source.waiting = [];
    final (_, pick) = await _pick(source);
    pick.toggle('A1');
    expect(pick.picked, 0, reason: 'no answer yet');
    waiting.removeAt(0).$2.complete();
    await _due();
    pick.toggle('A1');
    expect(_picks(pick), ['ST1:A1']);
    source.push('demo', _boardOf([_issue('A1'), _issue('A2')], revision: 'r2'));
    await _due();
    pick.toggle('A2');
    expect(pick.isPicked('A2'), isFalse, reason: 'the board shown is not judged yet');
    expect(pick.say('A2').fine, isFalse, reason: 'nothing is called ready that cannot be picked');
    expect(_picks(pick), isEmpty, reason: 'nor is what was picked before');
    source.refused[null] = const PlanningRefusal('BoardLoading', {}, 'The board is being read.');
    waiting.removeAt(0).$2.complete();
    await _due();
    expect(pick.problem, contains('The board is being read.'));
    pick.toggle('A2');
    expect(pick.isPicked('A2'), isFalse);
  });

  // Harm: an issue picked while it could be planned joins the draft after another plan took it, unseen by the person.
  test('what was picked and can no longer be planned is no longer picked, and is named', () async {
    final source = _Planner()..boards['demo'] = _boardOf([_issue('A1'), _issue('A2')]);
    final (_, pick) = await _pick(source);
    pick
      ..toggle('A1')
      ..toggle('A2');
    source.push('demo', _boardOf([_issue('A1', state: 'Rejected'), _issue('A2')], revision: 'r2'));
    await _due();
    expect(_picks(pick), ['ST1:A2']);
    expect(pick.picked, 1, reason: 'the count beside Add says what Add gives');
    expect(pick.dropped, contains('A1'));
    pick.toggle('A2');
    expect(pick.dropped, isNull, reason: 'said until the person picks again');
  });

  // Harm: the person reads another issue's What must be true under the issue chosen, and picks by it.
  test('a late answer of an issue no longer selected is dropped', () async {
    final source = _Planner()..boards['demo'] = _boardOf([_issue('A1'), _issue('A2')]);
    final (_, pick) = await _pick(source);
    final waiting = source.issuesWaiting = [];
    pick
      ..select('A1')
      ..select('A2');
    await _due();
    waiting.singleWhere((each) => each.$1 == 'A2').$2.complete();
    await _due();
    waiting.singleWhere((each) => each.$1 == 'A1').$2.complete();
    await _due();
    expect(pick.detail?.id, 'A2');
  });

  // Harm: the draft is refused for a blocker the picker never named, or a blocker is offered that cannot be planned.
  test('two blockers are both named, and only the one that can be planned is offered', () async {
    final source = _Planner()
      ..boards['demo'] = _boardOf([
        _issue('A1', blockedBy: ['A2', 'A3', 'A4']),
        _issue('A2'),
        _issue('A3', size: null),
        _issue('A4', state: 'Review'),
      ]);
    final (_, pick) = await _pick(source);
    final say = pick.say('A1');
    expect(say.words, contains('it waits for A3, which has no estimate'));
    expect(say.words, contains('It also waits for A2, which is not picked'));
    expect(say.words, isNot(contains('A4')), reason: 'one in Review holds nothing');
    expect(say.take, ['A2']);
    pick.toggle('A1');
    expect(pick.picked, 0, reason: 'a blocker that cannot be planned keeps it out');
    pick.take('A2');
    expect(pick.say('A1').take, isEmpty);
  });

  // Harm: the person is told to pick a blocker that is in the plan already, which the planner refuses as named twice.
  test('a blocker picked, in the draft or part of an issue that is, is not named', () async {
    final source = _Planner()
      ..boards['demo'] = _boardOf([
        _issue('A1', blockedBy: ['A2', 'A3', 'P1.1']),
        _issue('A2'),
        _issue('A3'),
        _issue('P1'),
        _issue('P1.1', parent: 'P1'),
      ]);
    final (_, pick) = await _pick(source, held: {'A3'});
    expect(pick.say('A1').take, ['A2', 'P1.1']);
    pick
      ..take('A2')
      ..take('P1');
    expect(pick.say('A1').fine, isTrue);
    expect(pick.say('A1').take, isEmpty);
  });

  // Harm: the picker calls an issue ready although the draft will wait for a part of another issue, or calls it out of
  // reach although picking that issue settles the wait.
  test('a blocker that is part of an issue which can be planned is named, and that issue is offered', () async {
    final source = _Planner()
      ..boards['demo'] = _boardOf([
        _issue('A1', blockedBy: ['P1.1']),
        _issue('A2', blockedBy: ['A3']),
        _issue('A3', size: null, blockedBy: ['P1.1']),
        _issue('P1'),
        _issue('P1.1', size: null, parent: 'P1'),
      ]);
    final (_, pick) = await _pick(source);
    expect(pick.say('A1').fine, isFalse);
    expect(pick.say('A1').words, 'Ready, but it waits for P1.1, a part of P1, which is not picked.');
    expect(pick.say('A1').take, ['P1']);
    expect(pick.say('A2').words, 'Cannot be planned: it waits for A3, which has no estimate.');
    pick.take('P1');
    expect(pick.say('A1').fine, isTrue);
  });

  // Harm: the button says it adds an issue the plan holds by now, and adds nothing.
  test('what another window added to the plan meanwhile is not counted among the picked', () async {
    final source = _Planner()..boards['demo'] = _boardOf([_issue('A1'), _issue('A2')]);
    final held = <String>{};
    final (_, pick) = await _pick(source, held: held);
    pick
      ..toggle('A1')
      ..toggle('A2');
    held.add('A1');
    expect((pick.picked, pick.mayAdd), (1, true));
    expect(_picks(pick), ['ST1:A2']);
    held.add('A2');
    expect((pick.picked, pick.pickedStories, pick.mayAdd), (0, 0, false));
  });

  // Harm: the window hangs on blockers that wait on each other, or names a wait without what stands behind it.
  test('blockers are followed to what stands against them, and a circle ends', () {
    bool settled(String _) => false;
    String? whole(String _) => null;
    const outside = 'DEPENDENCY_OUTSIDE';
    final chain = _judged({
      'A': (false, [(outside, 'B')]),
      'B': (false, [(outside, 'A'), (outside, 'C')]),
      'C': (false, [('NO_ESTIMATE', null)]),
    });
    expect(
      planPickSay('A', chain, settled, parentOf: whole).words,
      'Cannot be planned: it waits for B, which waits for C, which has no estimate.',
    );
    final circle = _judged({
      'A': (false, [(outside, 'B')]),
      'B': (false, [(outside, 'A')]),
    });
    expect(planPickSay('A', circle, settled, parentOf: whole).take, isEmpty);
    final together = _judged({
      'A': (true, [(outside, 'B')]),
      'B': (true, [(outside, 'A')]),
    });
    expect(planPickSay('A', together, settled, parentOf: whole).take, ['B']);
  });

  group('the picker', () {
    /// Opens the picker over [source]'s board in a window [width] wide; answers the links it opened.
    Future<List<Uri>> open(WidgetTester tester, _Planner source, {double width = 1280, double text = 1}) async {
      tester.view
        ..physicalSize = Size(width, 860)
        ..devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final board = ProjectBoard(source, 'demo');
      addTearDown(() async {
        board.dispose();
        await tester.runAsync(source.end);
      });
      final links = <Uri>[];
      await tester.pumpWidget(
        MaterialApp(
          builder: (context, child) => MediaQuery(
            data: MediaQuery.of(context).copyWith(textScaler: TextScaler.linear(text)),
            child: child!,
          ),
          home: Builder(
            builder: (context) => TextButton(
              onPressed: () => unawaited(
                planPick(
                  context,
                  board: board,
                  source: source,
                  held: () => const {},
                  openLink: (link) async => links.add(link),
                ),
              ),
              child: const Text('open'),
            ),
          ),
        ),
      );
      await tester.runAsync(_due);
      await tester.tap(find.text('open'));
      await settle(tester);
      await tester.runAsync(_due);
      await settle(tester);
      return links;
    }

    Future<void> tap(WidgetTester tester, String key) async {
      await tester.ensureVisible(find.byKey(Key(key)));
      await tester.pump();
      await tester.tap(find.byKey(Key(key)));
      await settle(tester);
    }

    // Harm: in a narrow window the details take the list's place for good, or what was picked is lost with it.
    testWidgets('an issue\'s details open and close in a narrow window with nothing picked lost', (tester) async {
      final source = _Planner()..boards['demo'] = _boardOf([_issue('A1'), _issue('A2')]);
      await open(tester, source, width: 480);
      await tap(tester, 'plan-pick-open ST1');
      await tap(tester, 'plan-pick-issue A1');
      await tap(tester, 'plan-pick-show A2');
      expect(find.byKey(const Key('plan-pick-details')), findsOneWidget);
      expect(find.byKey(const Key('plan-pick-issue A1')), findsNothing, reason: 'the details stand in its place');
      await tap(tester, 'plan-pick-back');
      expect(find.byKey(const Key('plan-pick-details')), findsNothing);
      expect(tester.widget<Checkbox>(find.byKey(const Key('plan-pick-issue A1'))).value, isTrue);
      expect(find.text('Add 1 issue'), findsOneWidget);
      expect(tester.takeException(), isNull);
    });

    // Harm: a person who needs large text cannot reach the list or the button that adds what is picked.
    testWidgets('the picker keeps its list and its buttons in reach at twice the text size', (tester) async {
      for (final width in [480.0, 1280.0]) {
        final source = _Planner()..boards['demo'] = _boardOf([_issue('A1'), _issue('A2')]);
        await open(tester, source, width: width, text: 2);
        expect(tester.takeException(), isNull, reason: '$width wide');
        await tap(tester, 'plan-pick-open ST1');
        await tap(tester, 'plan-pick-issue A1');
        await tap(tester, 'plan-pick-add');
        expect(find.byKey(const Key('plan-pick')), findsNothing, reason: 'added at $width wide');
      }
    });

    // Harm: reading an issue in the browser closes the picker and loses what was picked.
    testWidgets('opening the whole issue leaves the picker open with what was picked', (tester) async {
      final source = _Planner()..boards['demo'] = _boardOf([_issue('A1'), _issue('A2')]);
      final links = await open(tester, source);
      await tap(tester, 'plan-pick-open ST1');
      await tap(tester, 'plan-pick-issue A1');
      await tap(tester, 'plan-pick-show A2');
      await tester.runAsync(_due);
      await settle(tester);
      await tap(tester, 'plan-pick-whole');
      expect(links, [Uri.parse('https://example.org/A2')]);
      expect(find.text('Add 1 issue'), findsOneWidget);
    });

    // Harm: the person doubts what Add will do, as the foot counts stories that are none.
    testWidgets('the foot counts only the stories the picked issues have', (tester) async {
      final source = _Planner()..boards['demo'] = _boardOf([_issue('A1')], loose: [_issue('N1')]);
      await open(tester, source);
      String foot() => tester.widget<Text>(find.byKey(const Key('plan-pick-count'))).data!;
      await tap(tester, 'plan-pick-story no story');
      expect(foot(), '1 issue picked');
      await tap(tester, 'plan-pick-story ST1');
      expect(foot(), '2 issues of 1 story picked');
    });

    // Harm: a pasted text longer than the planner takes is refused, or cut inside a character, which no request holds.
    testWidgets('a pasted text is cut to what the planner takes, never inside a character', (tester) async {
      final source = _Planner()..boards['demo'] = _boardOf([_issue('A1')]);
      await open(tester, source);
      await tester.enterText(find.byKey(const Key('plan-pick-search')), '${'a' * 999}\u{1F600}b');
      await tester.runAsync(_due);
      await settle(tester);
      expect(source.candidateReads.last, 'a' * 999);
    });
  });
}

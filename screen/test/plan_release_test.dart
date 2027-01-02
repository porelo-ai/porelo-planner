import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDraft;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/plans/ui/plan_release_dialog.dart';

import 'support/whole_answers.dart';

final _end = DateTime(2026, 12, 21, 18);

PlanRelease _release({
  List<String> repositories = const ['porelo', 'porelo-planner'],
  bool whole = false,
  int tasks = 12,
}) => PlanRelease(
  work: storyWorkWords('CCNG 7'),
  repositories: repositories,
  wholeProject: whole,
  tasks: tasks,
  until: _end,
);

void main() {
  _unbrokenNames();
  _repositoriesChecked();
  // Harm: the person reads one number of tasks and the window signs another.
  group('the number proposed', () {
    test('is 12 for two first tasks with one issue each and two rounds', () {
      final proposal = ReleaseProposal.of(first: 2, held: 0, rounds: [2, 2]);
      expect(proposal.tasks, 12, reason: '2 + 2 × (1 + 2 × 2)');
      expect(proposal.words, 'Proposed: 2 first tasks + 10 for readings and rework');
    });

    test('is 42 for seven', () {
      expect(ReleaseProposal.of(first: 7, held: 0, rounds: List.filled(7, 2)).tasks, 42);
    });

    test('is 18 for two first tasks and one issue held back, whose first task is in the number too', () {
      final proposal = ReleaseProposal.of(first: 2, held: 1, rounds: [2, 2, 2]);
      expect(proposal.tasks, 18);
      expect(proposal.words, 'Proposed: 2 first tasks + 1 held back + 15 for readings and rework');
    });

    // Harm: the plan is released with too few tasks, so its assistant never starts and nobody says why.
    test('counts the deputy and the assistant, and names the one that is there', () {
      String words(int deputy, int assistant) =>
          ReleaseProposal(first: 8, held: 0, readings: 40, deputy: deputy, assistant: assistant).words;
      expect(const ReleaseProposal(first: 8, held: 0, readings: 40, deputy: 2, assistant: 1).tasks, 51);
      expect(words(2, 1), 'Proposed: 8 first tasks + 40 for readings and rework + 3 for the deputy and the assistant');
      expect(words(2, 0), endsWith(' + 2 for the deputy'));
      expect(words(0, 1), endsWith(' + 1 for the assistant'));
      expect(words(0, 0), endsWith(' for readings and rework'));
    });

    test('never names more than one release may hold', () {
      expect(ReleaseProposal.of(first: 400, held: 0, rounds: List.filled(400, 10)).tasks, releaseTasksMost);
    });

    // Harm: the parts add up to more than the number in the field, and the person cannot tell which one holds.
    test('says that it is cut where its parts add up to more', () {
      final proposal = ReleaseProposal.of(first: 400, held: 0, rounds: List.filled(400, 2));
      expect(proposal.tasks, 1000);
      expect(proposal.words, 'Proposed: 400 first tasks + 2000 for readings and rework, cut to 1000');
      expect(
        ReleaseProposal.of(first: 995, held: 0, rounds: [2]).words,
        isNot(contains('cut')),
        reason: 'exactly 1000',
      );
    });
  });

  group('the number typed', () {
    test('is a whole number from 1 to 1000', () {
      expect(releaseTasksFrom('1'), 1);
      expect(releaseTasksFrom('1000'), 1000);
      expect(releaseTasksFrom('0'), isNull, reason: 'a release of no task');
      expect(releaseTasksFrom('1001'), isNull, reason: 'more than Porelo holds for one request');
      expect(releaseTasksFrom('2.5'), isNull);
    });
  });

  group('the sentence', () {
    test('names the work, the number, the end and the repositories', () {
      expect(
        _release().sentence(),
        'Work on story “CCNG 7” may start at most 12 tasks until 2026-12-21 18:00, in porelo and porelo-planner.',
      );
    });

    test('says one task, more tasks, and three repositories with commas', () {
      expect(_release(tasks: 1, repositories: ['a']).sentence(), contains('at most 1 task until'));
      expect(_release(tasks: 3).sentence(more: true), contains('at most 3 more tasks until'));
      expect(_release(repositories: ['c', 'a', 'b']).sentence(), endsWith(', in a, b and c.'));
    });

    test('ends with the whole project in the words of the command line', () {
      expect(
        _release(repositories: ['porelo'], whole: true).sentence(),
        endsWith(', in porelo, and may read the whole project.'),
      );
    });

    test('gives more than five repositories as a number, with every name below it', () {
      final seven = ['porelo', 'porelo-adapters', 'porelo-frontend', 'porelo-host', 'porelo-mcp', 'porelo-pi', 'x'];
      expect(_release(repositories: seven).sentence(), endsWith(', in 7 repositories:'));
      expect(
        _release(repositories: seven, whole: true).sentence(),
        endsWith(', in 7 repositories, and may read the whole project:'),
      );
      expect(_release(repositories: seven).namesBelow, seven, reason: 'all seven named below');
      expect(_release().namesBelow, isEmpty, reason: 'two stand in the sentence');
    });

    test('names one issue alone by its id and title', () {
      expect(issueWorkWords('#12', 'Fix the button'), 'issue #12 “Fix the button”');
    });
  });

  group('the words for the work', () {
    test('lose the characters the window refuses, once, before the sentence and the signed words are made', () {
      expect(storyWorkWords('A\u00adB\u200dC\u{e0041}D\u202eE'), 'story “ABCDE”');
    });

    test('lose a lone surrogate, a private-use and an unassigned character, which the window refuses too', () {
      // Harm: the window refuses a release whose words carry any of Cs, Co or Cn, so a title with one could never
      // be released at all.
      expect(
        storyWorkWords('A${String.fromCharCode(0xd800)}B\ue000C\u{f0000}D\u0378E'),
        'story “ABCDE”',
        reason: 'Cs, Co and Cn are refused by the window and so are taken out of the title',
      );
    });

    test('count code points, so a longer title is refused before anything is signed', () {
      final long = PlanRelease(work: 'x' * 301, repositories: ['a'], wholeProject: false, tasks: 1, until: _end);
      expect(long.workProblem, isNotNull);
      final emoji = PlanRelease(work: '😀' * 300, repositories: ['a'], wholeProject: false, tasks: 1, until: _end);
      expect(emoji.workProblem, isNull, reason: 'an emoji counts once');
    });
  });

  test('hands the window the repositories sorted by character code, each once', () {
    final block = _release(repositories: ['porelo-planner', 'porelo', 'porelo']).toBlock('planner/r1');
    expect(block.repositories, ['porelo', 'porelo-planner']);
    expect((block.purpose, block.tasks, block.until, block.work), ('planner/r1', 12, _end, 'story “CCNG 7”'));
  });
}

// Harm: a repository's or an issue's name breaks at its hyphen, and the person reads two names where there is one.
void _unbrokenNames() {
  testWidgets('the release box draws names that never break at their hyphen, while the window gets them as they are', (
    tester,
  ) async {
    final release = PlanRelease(
      work: issueWorkWords('porelo-planner#12', 'Fix the button'),
      repositories: const ['porelo-frontend', 'porelo-host', 'porelo-omp', 'porelo-pi', 'porelo-planner', 'porelo'],
      wholeProject: false,
      tasks: 3,
      until: _end,
    );
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: ReleaseBox(release))));
    final drawn = tester
        .widget<RichText>(
          find.descendant(of: find.byKey(const Key('release-sentence')), matching: find.byType(RichText)),
        )
        .text
        .toPlainText();
    expect(drawn, contains('issue porelo\u2011planner#12'));
    expect(drawn, isNot(contains('porelo-')), reason: 'no name the line may break inside');
    final names = tester.widget<Text>(find.byKey(const Key('release-names'))).data!;
    expect(names, contains('porelo\u2011frontend'));
    expect(names, isNot(contains('-')));
    final signed = release.toBlock('planner/p1');
    expect(signed.repositories, contains('porelo-frontend'), reason: 'the signed values keep the plain hyphen');
    expect(signed.work, 'issue porelo-planner#12 “Fix the button”');
  });
}

/// The window refuses a release by its repositories; the dialog says why before the press, as it does for the end.
void _repositoriesChecked() {
  group('the repositories of a release', () {
    // Harm: the person presses Release and the window refuses it with words the dialog never said.
    test('names at least one, or the whole project', () {
      expect(
        _release(repositories: const []).repositoriesProblem('planner/p1'),
        'A release names at least one repository, or the whole project.',
      );
      expect(_release(repositories: const [], whole: true).repositoriesProblem('planner/p1'), isNull);
    });

    test('are each named as the window takes them', () {
      for (final name in ['Porelo', 'porelo..planner', '-porelo', 'a' * 64]) {
        expect(
          _release(repositories: [name]).repositoriesProblem('planner/p1'),
          'A repository of a release is named by 1 to 63 of a-z, 0-9, dashes and single dots.',
          reason: name,
        );
      }
      expect(_release(repositories: const ['porelo', 'porelo-planner', 'a.b--c']).repositoriesProblem('p'), isNull);
    });

    test('fit into the value the window signs in one go', () {
      final many = [for (var each = 0; each < 120; each++) 'porelo-repository-$each'];
      expect(
        _release(repositories: many).repositoriesProblem('planner/p1'),
        'This release is too large to be signed in one go. Release less of it at once.',
      );
      expect(_release(repositories: many.take(10).toList()).repositoriesProblem('planner/p1'), isNull);
    });

    // Harm: a draft whose repositories the planner cannot tell is released as one that reaches none.
    testWidgets('of a draft the planner cannot tell are said, and nothing is released', (tester) async {
      final draft = PlanDraft.fromJson(
        wholePlanDraft({
          'id': 'p1',
          'revision': 2,
          'issues': <Object>[],
          'checks': <Object>[],
          'modes': <Object>[],
          'plan': {
            'id': 'p1',
            'state': 'DRAFT',
            'revision': 2,
            'stories': <Object>[],
            'placements': <Object>[],
            'bounds': {'end': '2099-01-01T18:00:00Z', 'tokens': 600000000},
          },
          'release': {
            'firstTasks': 1,
            'heldBack': 0,
            'laterTasks': 5,
            'deputyStarts': 0,
            'assistantStarts': 0,
            'byPerson': <Object>[],
          },
        }),
      );
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: PlanReleaseDialog(keys: null, project: 'demo', draft: draft),
          ),
        ),
      );
      await tester.pump();
      expect(find.text(planRepositoriesUnknown), findsOneWidget);
      expect(tester.widget<FilledButton>(find.byKey(const Key('plan-release-sure'))).onPressed, isNull);
    });
  });
}

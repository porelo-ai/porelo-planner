import 'dart:async';
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/planning_fake.dart' show MockPlanningSource;
import 'package:porelo_planning/src/planning.dart';
import 'package:porelo_planning/src/block/kept_starts.dart';
import 'package:porelo_planning/src/block/task_starts.dart';

import 'support/planned_orders.dart';
import 'support/planned_window.dart';

void main() {
  group('the window starts a planned task', () {
    late PlannedWindow machine;
    late KeptStarts settings;

    setUp(() {
      machine = PlannedWindow();
      addTearDown(machine.dispose);
      settings = KeptStarts(machine.store);
    });

    PlannedTaskStarts starts() => PlannedTaskStarts(window: machine, kept: settings, providerOf: (_) => 'p');

    // Harm: a task starts with arguments the planner did not order, or the screen keeps names Start did not give.
    test('Start gets the order as given, and the task and container Porelo answered come back', () async {
      final order = (await plannedOrders()).first;
      final hook = starts();

      final started = await hook(MockPlanningSource('planner'), 'demo', 'ST291', order);

      expect(machine.asked.single, {
        'project': 'demo',
        'repository': order.repository,
        'agent': order.agent,
        'model': order.model,
        'mode': order.mode,
        'prompt': order.prompt,
        'rights': order.rights,
        'projectServices': order.projectServices,
        'screenGiven': true,
      });
      expect(order.rights, isNotEmpty, reason: 'the order of a building role names its rights');
      expect(started.container, 'porelo-demo-${order.repository}');
      expect(started.task, order.repository, reason: 'the name the machine lists for that container');
      expect(hook.startedOn('demo', started.container)?.name, 'laptop');
    });

    // Harm: a planned stage starts writable with a gate, without the issues as the planner holds them, or without the
    // result file it is to hand back; or its result file is not kept, so its result never reaches the planner.
    test('a stage starts read only with its result file and given issues, and keeps its result file', () async {
      final order = PlanningTaskOrder.from(
        workOrder(stageRole, {
          'offer': '00000000-0000-4000-8000-0000000005a1',
          'repository': 'porelo',
          'issues': ['PI68'],
          'agent': 'claude',
          'model': 'opus',
          'mode': 'AGENT',
          'prompt': 'Analyse PI68 and write analysis.json.',
          'result': 'analysis.json',
          'given': [
            {'name': 'PI68.md', 'text': '# PI68\n'},
          ],
        }),
      );

      final started = await starts()(MockPlanningSource('planner'), 'demo', 'ST366', order);

      expect(machine.asked.single, {
        'project': 'demo',
        'repository': 'porelo',
        'agent': 'claude',
        'model': 'opus',
        'mode': 'AGENT',
        'prompt': 'Analyse PI68 and write analysis.json.',
        'result': 'analysis.json',
        'readOnly': true,
        'given': {'PI68.md': '# PI68\n'},
        'rights': ['report'],
        'projectServices': true,
        'screenGiven': true,
      });
      expect(settings.plannedOffer('laptop', started.container)!.result, 'analysis.json');
    });

    // Harm: a task of a project kept in a tracker starts without knowing which issues and phase it works on.
    test('a task that owns two tracker issues starts with both as ISSUE and the phase its order names', () async {
      final order = PlanningTaskOrder.from(
        workOrder(authorRole, {
          'offer': '00000000-0000-4000-8000-0000000006a1',
          'repository': 'porelo-frontend',
          'issues': ['porelo-frontend#617', 'porelo-frontend#618'],
          'agent': 'claude',
          'model': 'opus',
          'mode': 'AGENT',
          'prompt': 'Build porelo-frontend#617 and #618.',
          'parameters': {
            'ISSUE': ['porelo-ai/porelo-frontend#617', 'porelo-ai/porelo-frontend#618'],
            'PHASE': ['Implementing'],
          },
        }),
      );

      await starts()(MockPlanningSource('planner'), 'demo', 'porelo-project#370', order);

      expect(machine.asked.single['parameters'], {
        'ISSUE': ['porelo-ai/porelo-frontend#617', 'porelo-ai/porelo-frontend#618'],
        'PHASE': ['Implementing'],
      }, reason: 'both issues and the phase reach Start as the planner ordered them');
    });

    // Harm: Start is told the screen does not give the files, so the person's task starts without them.
    test('a task is handed the screening switch as the planner ordered it, true', () async {
      final order = (await plannedOrders()).first;

      await starts()(MockPlanningSource('planner'), 'demo', 'ST291', order);

      expect(machine.started.single.$2.screenGiven, isTrue, reason: 'the planner sets it true on every order');
    });

    // Harm: a task reading another task's work starts at another place than the planner read, or holding the right
    // to push or the project's services.
    test('a run starts with the rights and the place its order names, as the planner read them', () async {
      final order = PlanningTaskOrder.from(
        workOrder(reviewerRole, {
          'offer': '00000000-0000-4000-8000-0000000006a2',
          'repository': 'porelo',
          'issues': ['porelo#617'],
          'agent': 'claude',
          'model': 'opus',
          'mode': 'AGENT',
          'prompt': 'Review the push of porelo#617.',
          'place': {
            'gatePush': {'name': 'porelo-617', 'repository': 'porelo'},
          },
        }),
      );

      await starts()(MockPlanningSource('planner'), 'demo', 'ST617', order);

      expect(machine.asked.single['rights'], ['reply', 'openThreads']);
      expect(machine.asked.single['projectServices'], isFalse);
      expect(machine.asked.single.containsKey('readOnly'), isFalse, reason: 'no kind of workspace it did not name');
      expect(machine.asked.single['task'], 'porelo-reviewer', reason: 'never the name of the push it reviews');
      expect(machine.asked.single['place'], {
        'gatePush': {'name': 'porelo-617', 'repository': 'porelo'},
      });
    });

    // Harm: a start with Porelo's default set, own work with the right to push, where a narrower one was ordered.
    test('an order without rights starts nothing, and one naming none reaches Start as an empty list', () async {
      final watcher = plannedRole('watcher', 'REPORTS_FINDINGS', 'none', const [], projectServices: false);
      final members = <String, dynamic>{
        'offer': '00000000-0000-4000-8000-0000000006b1',
        'repository': 'porelo',
        'issues': ['porelo#617'],
        'agent': 'claude',
        'model': 'opus',
        'mode': 'UNATTENDED',
        'prompt': 'Watch porelo#617.',
      };
      expect(
        () => PlanningTaskOrder.from(workOrder(watcher, members)..remove('rights')),
        throwsFormatException,
        reason: 'the planning screen takes no order that leaves its rights to a default',
      );

      await starts()(
        MockPlanningSource('planner'),
        'demo',
        'ST617',
        PlanningTaskOrder.from(workOrder(watcher, members)),
      );

      expect(machine.asked.single.containsKey('rights'), isTrue);
      expect(machine.asked.single['rights'], isEmpty);
      expect(machine.asked.single['noGate'], isTrue);
      expect(machine.asked.single['projectServices'], isFalse);
    });

    // Harm: a role a project names in its own words is dropped, or decides something by how its name reads.
    test("a project's own role is started with its parts, and kept by its name and how it ends", () async {
      final tester = plannedRole('READER tester (2nd)', 'REPORTS_FINDINGS', 'foreign', [
        'openThreads',
        'report',
      ], projectServices: false);
      final order = PlanningTaskOrder.from(
        workOrder(tester, {
          'offer': '00000000-0000-4000-8000-0000000006b2',
          'repository': 'porelo',
          'issues': ['porelo#617'],
          'agent': 'claude',
          'model': 'opus',
          'mode': 'UNATTENDED',
          'prompt': 'Test the push of porelo#617.',
          'place': {
            'gatePush': {'name': 'porelo-617'},
          },
        }),
      );

      final started = await starts()(MockPlanningSource('planner'), 'demo', 'ST617', order);

      expect(machine.asked.single['rights'], ['openThreads', 'report']);
      final kept = settings.plannedOffer('laptop', started.container)!;
      expect((kept.role, kept.endKind), ('READER tester (2nd)', 'REPORTS_FINDINGS'));
      expect(kept.stage, 'Reading', reason: 'from how it ends, not from a word in its name');
    });

    // Harm: a role's name turns the text around it in an operation's title and in the window's log; or a task
    // reading another task's work is asked of Start as the repository's own task, and takes that task up.
    test('no order reaches a start with a turning role name, or at another task\'s work without a name of its own', () {
      final members = <String, dynamic>{
        'offer': '00000000-0000-4000-8000-0000000006b4',
        'repository': 'porelo',
        'issues': ['porelo#617'],
        'agent': 'claude',
        'model': 'opus',
        'mode': 'UNATTENDED',
        'prompt': 'Read the push of porelo#617.',
        'place': {
          'gatePush': {'name': 'porelo-617'},
        },
      };
      final turned = plannedRole('re${String.fromCharCode(0x202e)}viewer', 'GIVES_POINTS', 'foreign', [
        'reply',
      ], projectServices: false);
      // The planning screen reads every order before the window's start sees it, and the window relies on it.
      expect(() => PlanningTaskOrder.from(workOrder(turned, members)), throwsFormatException);
      expect(() => PlanningTaskOrder.from(workOrder(reviewerRole, members)..remove('ownTask')), throwsFormatException);
      expect(PlanningTaskOrder.from(workOrder(reviewerRole, members)).ownTask, isTrue);
    });

    // Harm: the person is told a discussion changes and pushes nothing, and one that may push is started under
    // those words.
    test(
      'a discussion ordered with the right to push, or not over every repository, is refused before any form',
      () async {
        // Not over every repository, or with no workspace, a discussion's order is refused by the planning screen.
        for (final members in <Map<String, dynamic>>[
          {'allRepositories': null},
          {'noGate': true},
        ]) {
          expect(
            () => PlanningTaskOrder.from(
              discussionOrderOf({
                'offer': '00000000-0000-4000-8000-0000000006b3',
                'issues': <String>[],
                'agent': 'codex',
                'model': 'mock-model',
                'mode': 'AGENT',
                'prompt': 'Discuss this idea.',
                ...members,
              })..removeWhere((_, value) => value == null),
            ),
            throwsFormatException,
            reason: '$members',
          );
        }
        // One with the right to push it takes, since a discussion has no role to hold its rights to.
        for (final members in <Map<String, dynamic>>[
          {
            'rights': ['push'],
          },
        ]) {
          final order = PlanningTaskOrder.from(
            discussionOrderOf({
              'offer': '00000000-0000-4000-8000-0000000006b3',
              'issues': <String>[],
              'agent': 'codex',
              'model': 'mock-model',
              'mode': 'AGENT',
              'prompt': 'Discuss this idea.',
              ...members,
            })..removeWhere((_, value) => value == null),
          );
          var asked = false;
          final hook = starts()
            ..chooseDiscussion = (_, _, _) async {
              asked = true;
              return null;
            };

          await expectLater(
            hook(MockPlanningSource('planner'), 'demo', '', order),
            throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'UnknownOrder')),
          );
          expect(asked, isFalse, reason: 'the form never opens');
          expect(machine.started, isEmpty);
        }
      },
    );

    // Harm: a reviewer takes up a stopped reviewer of an earlier round, with its older head and points, or one of another
    // project's name is counted as held; or a reviewer with no free name starts anyway.
    test('a reviewer starts under the first reviewer name no task of its project holds, stopped or not', () async {
      PlanningTaskOrder reviewer(String offer) => PlanningTaskOrder.from(
        workOrder(reviewerRole, {
          'offer': offer,
          'repository': 'porelo',
          'issues': ['porelo#617'],
          'agent': 'claude',
          'model': 'opus',
          'mode': 'AGENT',
          'prompt': 'Review the push of porelo#617.',
          'place': {
            'gatePush': {'name': 'porelo-617', 'repository': 'porelo'},
          },
        }),
      );
      machine
        ..list({'name': 'porelo-demo-porelo-reviewer', 'task': 'porelo-reviewer', 'project': 'demo'})
        ..list({'name': 'porelo-other-porelo-reviewer-2', 'task': 'porelo-reviewer-2', 'project': 'other'});

      await starts()(MockPlanningSource('planner'), 'demo', 'ST617', reviewer('00000000-0000-4000-8000-0000000006b1'));
      expect(machine.asked.last['task'], 'porelo-reviewer-2');

      for (var n = 3; n <= 9; n++) {
        machine.list({'name': 'porelo-demo-porelo-reviewer-$n', 'task': 'porelo-reviewer-$n', 'project': 'demo'});
      }
      final full = reviewer('00000000-0000-4000-8000-0000000006b2');
      await expectLater(
        starts()(MockPlanningSource('planner'), 'demo', 'ST617', full),
        throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'NoReviewerName')),
      );
      expect(machine.started, hasLength(1));
      expect(settings.planningOfferHanded(full.offer!), isFalse, reason: 'refused before its offer was handed');
    });

    // Harm: an issue's build its blocker held back lands on the repository's running author task, or takes up a stopped
    // task of an earlier build; or one with no free name starts anyway.
    test('a freed author build starts under the first name of its own no task of its project holds', () async {
      PlanningTaskOrder freed(String offer) => PlanningTaskOrder.from(
        workOrder(builderRole, {
          'offer': offer,
          'repository': 'porelo',
          'issues': ['porelo#618'],
          'agent': 'claude',
          'model': 'opus',
          'mode': 'UNATTENDED',
          'prompt': 'Build porelo#618.',
          // As the planner marks the building work of an issue its run's start held back.
          'ownTask': true,
        }),
      );
      machine
        ..list({'name': 'porelo-demo-porelo', 'task': 'porelo', 'project': 'demo', 'running': true})
        ..list({'name': 'porelo-demo-porelo-2', 'task': 'porelo-2', 'project': 'demo'});

      await starts()(MockPlanningSource('planner'), 'demo', 'ST618', freed('00000000-0000-4000-8000-0000000006d1'));
      expect(machine.asked.last['task'], 'porelo-3', reason: 'never the running author, never a stopped build');
      expect(machine.asked.last['rights'], ['push', 'reply'], reason: 'a name of its own changes no right');

      for (var n = 4; n <= 9; n++) {
        machine.list({'name': 'porelo-demo-porelo-$n', 'task': 'porelo-$n', 'project': 'demo'});
      }
      // An author sent back is no held-back build: it runs the task its order names again, here one that was
      // itself started under a name of its own, which the window could not tell from its place.
      await starts()(
        MockPlanningSource('planner'),
        'demo',
        'ST618',
        PlanningTaskOrder.from(
          workOrder(builderRole, {
            'offer': '00000000-0000-4000-8000-0000000006d3',
            'repository': 'porelo',
            'issues': ['porelo#618'],
            'agent': 'claude',
            'model': 'opus',
            'mode': 'UNATTENDED',
            'prompt': 'Rework porelo#618.',
            'place': {'ownPullRequest': true},
            'task': 'porelo-3',
          }),
        ),
      );
      expect(
        machine.asked.last['task'],
        'porelo-3',
        reason: 'an author sent back runs the task its order names, never a new name and never the repository\'s',
      );
      machine.started.removeLast();

      final full = freed('00000000-0000-4000-8000-0000000006d2');
      await expectLater(
        starts()(MockPlanningSource('planner'), 'demo', 'ST618', full),
        throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'NoTaskName')),
      );
      expect(machine.started, hasLength(1));
      expect(settings.planningOfferHanded(full.offer!), isFalse, reason: 'refused before its offer was handed');
    });

    // Harm: a name Porelo refuses is handed to Start, the offer spent on it; or a machine whose tasks cannot be read
    // starts a reviewer under a name it may already hold.
    test(
      'a reviewer with no name Porelo takes, or on a machine not read, is refused before its offer is handed',
      () async {
        PlanningTaskOrder reviewer(String offer, String repository) => PlanningTaskOrder.from(
          workOrder(reviewerRole, {
            'offer': offer,
            'repository': repository,
            'issues': ['porelo#617'],
            'agent': 'claude',
            'model': 'opus',
            'mode': 'AGENT',
            'prompt': 'Review.',
          }),
        );
        // porelo-demo_<repository>-reviewer fits in 64 characters with this repository, its -2 to -9 do not.
        final long = 'r' * 43;
        machine.list({'name': 'porelo-demo_$long-reviewer', 'task': '$long-reviewer', 'project': 'demo'});
        final odd = reviewer('00000000-0000-4000-8000-0000000006c1', long);
        await expectLater(
          starts()(MockPlanningSource('planner'), 'demo', 'ST617', odd),
          throwsA(
            isA<PlanningRefusal>()
                .having((refusal) => refusal.name, 'name', 'NoReviewerName')
                .having(planningFailureWords, 'words', contains('too long')),
          ),
        );
        machine.tasksFault = Exception('the tunnel closed');
        final unread = reviewer('00000000-0000-4000-8000-0000000006c2', 'porelo');
        await expectLater(
          starts()(MockPlanningSource('planner'), 'demo', 'ST617', unread),
          throwsA(isA<PlanningRefusal>()),
        );

        expect(machine.started, isEmpty);
        expect([odd, unread].where((each) => settings.planningOfferHanded(each.offer!)), isEmpty);
      },
    );

    // Harm: two reviewers started at once read the same tasks and the second takes up the first's task.
    test('two reviewers of one repository started at once get two names', () async {
      PlanningTaskOrder reviewer(String offer) => PlanningTaskOrder.from(
        workOrder(reviewerRole, {
          'offer': offer,
          'repository': 'porelo',
          'issues': ['porelo#617'],
          'agent': 'claude',
          'model': 'opus',
          'mode': 'AGENT',
          'prompt': 'Review.',
        }),
      );
      final held = Completer<void>();
      machine.holdStart = held;
      final window = starts();
      final first = window(
        MockPlanningSource('planner'),
        'demo',
        'ST617',
        reviewer('00000000-0000-4000-8000-0000000006d1'),
      );
      final second = window(
        MockPlanningSource('planner'),
        'demo',
        'ST618',
        reviewer('00000000-0000-4000-8000-0000000006d2'),
      );
      await pumpEventQueue();
      held.complete();
      await Future.wait([first, second]);

      expect(machine.asked.map((each) => each['task']), unorderedEquals(['porelo-reviewer', 'porelo-reviewer-2']));
    });

    // Harm: the offer of a started task is lost, so its end cannot be reported against it.
    test('an order\'s offer is kept beside the machine and the container it started in', () async {
      final order = (await plannedOrders()).first;

      final started = await starts()(MockPlanningSource('planner'), 'demo', 'ST291', order);

      expect(machine.asked.single, isNot(contains('task')), reason: 'an author takes the repository\'s name');
      expect(order.offer, isNotNull);
      final again = KeptStarts(machine.store);
      expect(again.planningOffer('laptop', started.container), order.offer);
    });

    // Harm: a named refusal of the machine reaches the screen as a crash or a generic failure.
    test('a named refusal of the machine is a planning refusal with its name and words', () async {
      final order = (await plannedOrders()).first;
      machine.refusal = refusalOf(
        'VaultLocked',
        parameters: const {'detail': 'The vault is locked.'},
        words: 'The vault is locked.',
      );

      await expectLater(
        starts()(MockPlanningSource('planner'), 'demo', 'ST291', order),
        throwsA(
          isA<PlanningRefusal>()
              .having((refusal) => refusal.name, 'name', 'VaultLocked')
              .having(planningFailureWords, 'words', contains('The vault is locked.')),
        ),
      );
    });

    // Harm: a planner's order runs twice, as two agents on the same work.
    test('an offer handed to Start before is refused, and nothing is started again', () async {
      final order = (await plannedOrders()).first;
      final source = MockPlanningSource('planner');
      await starts()(source, 'demo', 'ST291', order);

      await expectLater(starts()(source, 'demo', 'ST291', order), throwsA(isA<PlanningRefusal>()));
      expect(machine.started, hasLength(1));
    });

    // Harm: a discussion starts with an agent the person never chose, or as an ordinary task that may push.
    test('a discussion asks the person for agent and model and starts over every repository, read only', () async {
      final order = discussionOrder();
      final hook = starts();
      final asked = <(BlockMachine, String, PlanningTaskOrder)>[];
      hook.chooseDiscussion = (machine, project, task) async {
        asked.add((machine, project, task));
        return (agent: 'pi', model: 'z-ai/glm-5.3-flash');
      };

      final started = await hook(MockPlanningSource('planner'), 'demo', '', order);

      expect((asked.single.$1.name, asked.single.$2, asked.single.$3), ('laptop', 'demo', order));
      expect(machine.asked.single, isNot(contains('repository')), reason: 'no repository is started on its own');
      expect(machine.asked.single, isNot(contains('parameters')), reason: 'a discussion works no issue');
      expect(machine.started.single.$2.screenGiven, isTrue, reason: 'handed as the planner ordered it');
      final asking = machine.started.single.$2;
      expect(
        (asking.project, asking.agent, asking.model, asking.mode, asking.prompt, asking.callerKey),
        ('demo', 'pi', 'z-ai/glm-5.3-flash', 'AGENT', order.prompt, order.offer),
      );
      expect((asking.parts['allRepositories'], asking.parts['readOnly']), (true, true));
      expect(machine.openedTerminals.single.$1.name, 'porelo-demo-discussion', reason: 'shown, so the person leads it');
      expect(started.container, 'porelo-demo-discussion');
      expect(started.task, 'discussion');
      expect(hook.startedOn('demo', started.container)?.name, 'laptop');
    });

    // Harm: a discussion the person turned away starts all the same, or uses up its offer.
    test('a discussion the person turns away starts nothing and keeps its offer unhanded', () async {
      final order = discussionOrder();
      final hook = starts()..chooseDiscussion = (machine, project, task) async => null;

      await expectLater(
        hook(MockPlanningSource('planner'), 'demo', '', order),
        throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'NotStarted')),
      );
      expect(machine.started, isEmpty);
      expect(settings.planningOfferHanded(order.offer!), isFalse);
    });

    // Harm: a discussion's offer is started twice, as two agents in the same talk.
    test('a discussion\'s offer is handed once, and a second start of it is refused', () async {
      final order = discussionOrder();
      final hook = starts()..chooseDiscussion = (machine, project, task) async => (agent: 'pi', model: 'm');
      await hook(MockPlanningSource('planner'), 'demo', '', order);

      await expectLater(hook(MockPlanningSource('planner'), 'demo', '', order), throwsA(isA<PlanningRefusal>()));
      expect(machine.started, hasLength(1));
    });

    // Harm: a machine that cannot read every repository fails as a crash, not in its own words.
    test('a machine that cannot start a discussion is a planning refusal in its words', () async {
      machine.refusal = refusalOf(
        'NoRepositoryReadable',
        parameters: const {'detail': 'No repository of demo can be read here.'},
        words: 'No repository of demo can be read here.',
      );
      final hook = starts()..chooseDiscussion = (machine, project, task) async => (agent: 'pi', model: 'm');

      await expectLater(
        hook(MockPlanningSource('planner'), 'demo', '', discussionOrder()),
        throwsA(
          isA<PlanningRefusal>()
              .having((refusal) => refusal.name, 'name', 'NoRepositoryReadable')
              .having(planningFailureWords, 'words', contains('No repository of demo can be read here.')),
        ),
      );
    });

    // Harm: the person chooses an agent and a model for a discussion the machine cannot start, and the offer is used up.
    test(
      'a machine that cannot start a discussion is refused before the person is asked, its offer unhanded',
      () async {
        machine.noDiscussion = 'It needs a newer Porelo.';
        final order = discussionOrder();
        var asked = false;
        final hook = starts()
          ..chooseDiscussion = (machine, project, task) async {
            asked = true;
            return (agent: 'pi', model: 'm');
          };

        await expectLater(
          hook(MockPlanningSource('planner'), 'demo', '', order),
          throwsA(
            isA<PlanningRefusal>()
                .having((refusal) => refusal.name, 'name', 'NoDiscussion')
                .having(planningFailureWords, 'words', contains('It needs a newer Porelo.')),
          ),
        );
        expect(asked, isFalse);
        expect(machine.started, isEmpty);
        expect(settings.planningOfferHanded(order.offer!), isFalse);
      },
    );

    // Harm: the end of a discussion is reported to a story it does not belong to.
    test('a discussion is kept as no story\'s task', () async {
      final order = discussionOrder();
      final hook = starts()..chooseDiscussion = (machine, project, task) async => (agent: 'pi', model: 'm');

      final started = await hook(MockPlanningSource('planner'), 'demo', '', order);

      expect(settings.planningOffer('laptop', started.container), isNull);
    });

    // Harm: the window has no note of a task it started, so after its end the task is never reported, or is started twice.
    test('a store that does not keep the offer starts nothing, and the offer may be handed again', () async {
      final order = (await plannedOrders()).first;
      final store = _Failing();
      final failing = KeptStarts(store);
      final hook = PlannedTaskStarts(window: machine, kept: failing, providerOf: (_) => 'p');

      await expectLater(hook(MockPlanningSource('planner'), 'demo', 'ST291', order), throwsA(isA<BlockRefusal>()));
      expect(machine.started, isEmpty);

      store.fails = false;
      await hook(MockPlanningSource('planner'), 'demo', 'ST291', order);
      expect(machine.started, hasLength(1));
    });

    // Harm: a path in a result's name reads a file outside the task's hand-back, and a role's control or direction
    // characters turn the words shown around them; kept, they come back at each start of the window.
    test('a path as a result and a role that turns the text are never kept nor read from disk', () async {
      Future<void> keep(KeptStarts kept, {String? result, String? role}) => kept.rememberPlanningOffer(
        machine: 'laptop',
        container: 'porelo-demo',
        offer: 'o-1',
        provider: 'p',
        project: 'demo',
        story: 'ST1',
        task: 't',
        result: result,
        role: role,
      );
      for (final name in ['../secret', '/etc/passwd', '.hidden', 'a/b', r'a\b', 'a\nb', '']) {
        await expectLater(keep(KeptStarts(FakeBlockStore()), result: name), throwsArgumentError, reason: name);
      }
      for (final role in ['Re\u202eader', 'Rea\u0007der', 'Rea\nder', 'Rea\u2066der']) {
        final kept = KeptStarts(FakeBlockStore());
        await keep(kept, role: role);
        expect(kept.plannedOffer('laptop', 'porelo-demo')!.role, isNull);
      }

      final store = FakeBlockStore();
      await keep(KeptStarts(store), result: 'analysis.json', role: 'Reader');
      final good = store.values[KeptStarts.key]!;
      for (final (kept, read) in [('analysis.json', r'../analysis.json'), ('Reader', r'Rea\u202eder')]) {
        store.values[KeptStarts.key] = good.replaceAll('"$kept"', '"$read"');
        final offer = KeptStarts(store).plannedOffer('laptop', 'porelo-demo')!;
        expect((offer.offer, kept == 'Reader' ? offer.role : offer.result), ('o-1', null));
        expect(kept == 'Reader' ? offer.result : offer.role, kept == 'Reader' ? 'analysis.json' : 'Reader');
      }
    });

    // Harm: one entry the window cannot read loses the tasks beside it, whose ends are then never reported.
    test('an entry that cannot be read is skipped, and an older one beside it is kept as it is', () async {
      final store = FakeBlockStore();
      store.values[KeptStarts.key] = jsonEncode({
        'planningOffers': [
          'no entry',
          {'machine': 'laptop', 'container': 7, 'offer': 'o-0'},
          {'machine': 'laptop', 'container': 'porelo-old', 'offer': 'o-1'},
          {
            'machine': 'laptop',
            'container': 'porelo-ill',
            'offer': 'o-2',
            'provider': 'p',
            'project': 'demo',
            'story': 'ST1',
            'task': 't',
            'role': 5,
            'endKind': 'no kind',
            'issues': ['PI1', 3],
          },
          {
            'machine': 'laptop',
            'container': 'porelo-new',
            'offer': 'o-3',
            'provider': 'p',
            'project': 'demo',
            'story': 'ST1',
            'task': 't',
            'role': 'Reader',
            'issues': ['PI1'],
          },
        ],
        'planningStartsPending': ['no entry'],
      });
      final kept = KeptStarts(store);
      expect(kept.plannedOffers.map((each) => each.offer), ['o-1', 'o-2', 'o-3']);
      final [old, ill, good] = kept.plannedOffers.toList();
      expect((old.role, old.issues.length, old.endKind), (null, 0, null));
      expect((ill.role, ill.issues.length, ill.endKind, ill.story), (null, 0, null, 'ST1'));
      expect((good.role, good.issues.single), ('Reader', 'PI1'));
    });

    // Harm: a planned task starts on a machine the person is not at, or on one that does not carry its project.
    test('the current machine that carries the project comes first, and the current one stands in where none does', () {
      BlockMachine carrier(String id, {bool current = false, bool watched = true, String project = 'demo'}) =>
          BlockMachine(
            id: id,
            name: id,
            kind: 'vm',
            isThisComputer: false,
            current: current,
            watched: watched,
            reached: true,
            reach: '',
            projects: [BlockProject(project)],
          );
      final hook = starts();
      machine.machines.value = [carrier('a'), carrier('b', current: true)];
      expect(hook.machineFor('demo')?.id, 'b');
      machine.machines.value = [carrier('a'), carrier('b', current: true, watched: false)];
      expect(hook.machineFor('demo')?.id, 'a');
      machine.machines.value = [carrier('a'), carrier('b', current: true, project: 'other')];
      expect(hook.machineFor('demo')?.id, 'a');
      machine.machines.value = [carrier('a', project: 'other'), carrier('b', current: true, project: 'other')];
      expect(hook.machineFor('demo')?.id, 'b');
    });

    // Harm: an offer whose keeping failed is on disk as handed by the next one's write, and after a restart its task
    // is never started.
    test('an offer that was not kept is not kept by the write after it', () async {
      final store = _Held();
      final kept = KeptStarts(store);
      final (first, second) = (kept.handPlanningOffer('offer-a'), kept.handPlanningOffer('offer-b'));
      unawaited(first.then((_) {}, onError: (Object _) {}));
      store.answer(Exception('the disk is full'));
      await expectLater(first, throwsException);
      store.answer(null);
      await second;

      final again = KeptStarts(store);
      expect(again.planningOfferHanded('offer-a'), isFalse);
      expect(again.planningOfferHanded('offer-b'), isTrue);
    });

    // Harm: the window ends between two writes of a refusal, and the planner never learns that its task was refused.
    test('a refusal is kept in the write that lets its pending start go', () async {
      final order = (await plannedOrders()).first;
      final store = _Writes();
      final hook = PlannedTaskStarts(window: machine, kept: KeptStarts(store), providerOf: (_) => 'p');
      machine.throwNext = refusalOf('NoLogin');

      await expectLater(hook(MockPlanningSource('planner'), 'demo', 'ST291', order), throwsA(isA<PlanningRefusal>()));

      for (final text in store.written.skip(1)) {
        final kept = jsonDecode(text) as Map<String, dynamic>;
        expect([...?kept['planningStartsPending'] as List?, ...?kept['planningStartsRefused'] as List?], hasLength(1));
      }
      expect(KeptStarts(store).refusedStarts.single.offer, order.offer);
    });

    // Harm: a start is asked before its offer is on disk, and a window ending between loses its task.
    test('the offer is on disk before Start is asked', () async {
      final order = (await plannedOrders()).first;
      String? onDisk;
      final ask = machine.starting!;
      machine.starting = (on, asked, onEvent) {
        onDisk = machine.store.values[KeptStarts.key];
        return ask(on, asked, onEvent);
      };

      await starts()(MockPlanningSource('planner'), 'demo', 'ST291', order);

      final kept = jsonDecode(onDisk!) as Map<String, dynamic>;
      expect(kept['planningOffersHanded'], [order.offer]);
      expect((kept['planningStartsPending'] as List).single, containsPair('offer', order.offer));
    });

    // Harm: kept starts that cannot be read are written over, and an offer handed before is started a second time.
    test('kept starts that cannot be read start nothing and are left as they are', () async {
      machine.store.values[KeptStarts.key] = 'no json';
      final told = <String>[];
      final unread = KeptStarts(machine.store, onProblem: told.add);
      final hook = PlannedTaskStarts(window: machine, kept: unread, providerOf: (_) => 'p');

      await expectLater(
        hook(MockPlanningSource('planner'), 'demo', 'ST291', (await plannedOrders()).first),
        throwsA(isA<BlockRefusal>()),
      );
      expect(machine.started, isEmpty);
      expect(told, hasLength(1));
      expect(machine.store.values[KeptStarts.key], 'no json');
    });

    // Harm: a task the window did not ask for is followed, reported and stopped as the planner's own.
    test('a start answered with a task elsewhere is not followed', () async {
      for (final task in const [
        BlockTask(machine: '/run/builder.sock', project: 'demo', name: 'porelo-demo-porelo'),
        BlockTask(machine: PlannedWindow.laptop, project: 'other', name: 'porelo-other-porelo'),
      ]) {
        settings = KeptStarts(machine.store..values.clear());
        machine.starting = (_, _, _) async => BlockStarted(
          task,
          row: BlockTaskRow(task: task, name: 'porelo', running: true),
        );
        await expectLater(
          starts()(MockPlanningSource('planner'), 'demo', 'ST291', (await plannedOrders()).first),
          throwsA(isA<PlanningRefusal>()),
        );
        expect(settings.plannedOffers, isEmpty);
      }
    });

    // Harm: a start whose answer was lost is let go, so a task that stands is never reported, or is started again.
    test('a start the window did not hear the answer of stays pending', () async {
      final order = (await plannedOrders()).first;
      machine.throwNext = Exception('the tunnel closed');
      final hook = starts();

      await expectLater(hook(MockPlanningSource('planner'), 'demo', 'ST291', order), throwsA(isA<PlanningRefusal>()));
      expect(settings.pendingStarts.single.offer, order.offer);
      expect(hook.unanswered(order.offer!), isTrue);
    });

    // Harm: a task starts on a machine that does not carry its project.
    test('no machine, or none that carries a discussion\'s project once the person chose, starts nothing', () async {
      machine.machines.value = const [];
      await expectLater(
        starts()(MockPlanningSource('planner'), 'demo', 'ST291', (await plannedOrders()).first),
        throwsA(isA<PlanningRefusal>()),
      );
      machine.machines.value = [machineOf('laptop')];
      final hook = starts()
        ..chooseDiscussion = (_, _, _) async {
          machine.machines.value = [machineOf('laptop', projects: const []), machineOf('builder', current: false)];
          return (agent: 'pi', model: 'm');
        };
      final order = discussionOrder();
      await expectLater(
        hook(MockPlanningSource('planner'), 'demo', '', order),
        throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'NoMachine')),
      );
      expect(machine.started, isEmpty);
      expect(settings.planningOfferHanded(order.offer!), isFalse);
    });

    // Harm: the board says Needs you offers a sign-in that it does not offer, and the person looks for it in vain.
    test('a start refused for a sign-in says Needs you offers it only where the window answered so', () async {
      machine.refusal = refusalOf('SignInNeeded', parameters: const {'agent': 'claude', 'label': 'Claude Code'});
      for (final offered in [false, true]) {
        machine.signInOffered = offered;
        settings = KeptStarts(machine.store..values.clear());
        try {
          await starts()(MockPlanningSource('planner'), 'demo', 'ST291', (await plannedOrders()).first);
          fail('Start was not refused');
        } on PlanningRefusal catch (refusal) {
          expect(planningFailureWords(refusal).contains('Needs you offers its sign-in'), offered);
        }
      }
      expect(machine.signIns.toSet(), {(PlannedWindow.laptop, 'claude', 'Claude Code')});
    });
  });
}

class _Failing implements BlockStore {
  bool fails = true;
  final _values = <String, String>{};

  @override
  String? read(String key) => _values[key];

  @override
  Future<void> write(String key, String? value) async {
    if (fails) throw const BlockRefusal('NotWritten', 'The settings could not be written.');
    _values[key] = value!;
  }
}

/// A store whose writes each wait for a test's answer.
class _Held implements BlockStore {
  String? value;
  final _waiting = <(String?, Completer<void>)>[];
  final _early = <Object?>[];

  @override
  String? read(String key) => value;

  @override
  Future<void> write(String key, String? text) {
    final done = Completer<void>();
    _waiting.add((text, done));
    _next();
    return done.future;
  }

  /// Answers the oldest write, with [error] where it fails.
  void answer(Object? error) {
    _early.add(error);
    _next();
  }

  void _next() {
    while (_waiting.isNotEmpty && _early.isNotEmpty) {
      final (text, done) = _waiting.removeAt(0);
      switch (_early.removeAt(0)) {
        case null:
          value = text;
          done.complete();
        case final Object error:
          done.completeError(error);
      }
    }
  }
}

/// A store that keeps every text written.
class _Writes implements BlockStore {
  final written = <String>[];

  @override
  String? read(String key) => written.lastOrNull;

  @override
  Future<void> write(String key, String? text) async => written.add(text!);
}

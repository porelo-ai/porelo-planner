import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_planning/src/block/local_planner.dart';
import 'package:porelo_planning/src/block/machine_planner.dart';
import 'package:porelo_planning/src/block/planner_service.dart';
import 'package:porelo_planning/src/block/planner_service_page.dart';

import 'support/fake_planning.dart';
import 'support/own_planner.dart';

BlockMachine _machine(String id, String name, {bool here = false}) => BlockMachine(
  id: id,
  name: name,
  kind: here ? 'local' : 'host',
  isThisComputer: here,
  current: here,
  watched: true,
  reached: true,
  reach: '',
);

void main() {
  late FakeBlockHost host;
  late OwnPlanner planner;
  late PlannerPlace laptop;
  final made = <LocalPlanner>[];

  setUp(() async {
    // The widget binding answers every HTTP request 400; the planner of this test is real.
    HttpOverrides.global = null;
    host = FakeBlockHost()
      ..limitsAsked = Future.value()
      // A window that offers terminals opens them; what it was asked is in terminalsOn.
      ..opening = ((machine) async {});
    host.machines.value = [_machine('a-id', 'Laptop', here: true), _machine('b-id', 'Build box')];
    planner = await OwnPlanner.start(
      (method, path, _) => (
        HttpStatus.ok,
        jsonEncode(
          path.endsWith('/workflow')
              ? {
                  'revision': 'r1',
                  'states': <Object>[],
                  'phases': <Object>[],
                  'faults': <String>[],
                  'reasons': false,
                  'confirmedAt': null,
                  'tracker': {'kind': 'adapter', 'adapter': 'github', 'displayName': 'GitHub'},
                }
              : {'revision': 'r1', 'stories': <Object>[]},
        ),
      ),
    );
    laptop = PlannerPlace()..serve(planner);
  });

  tearDown(() async {
    for (final each in made) {
      each.dispose();
    }
    made.clear();
    await planner.server.close(force: true);
    host.dispose();
  });

  LocalPlanner of(String? machine) {
    final each = plannerOfMachine(host, machine: machine);
    made.add(each);
    return each;
  }

  // Harm: the planner of machine B answers for machine A, or a refusal of B's connect is said of A.
  test('a call and a refusal for one machine never reach the other\'s planner', () async {
    final connected = <String>[];
    host.connecting = (machine, service) async {
      connected.add(machine);
      if (machine == 'b-id') {
        throw const BlockConnectRefused(BlockConnectFailure.refused, 'refused', 'The build box says no.');
      }
      return laptop.connect();
    };
    host.runningOn = (machine, argv) async => const BlockRun(1, '', 'no');
    final a = of(null);
    final b = of('b-id');

    await a.reach();
    await b.reach();
    await a.providers.single.tracker.planningWorkflow('demo');

    expect(connected, ['a-id', 'b-id'], reason: 'each planner connects to its own machine, once');
    expect(a.notReached, isNull, reason: 'the refusal of the build box is not said of the laptop');
    expect(b.notReached, contains('Build box'));
    expect(
      b.notReachedDetails,
      allOf(contains('Build box'), contains('The build box says no.'), isNot(contains('Laptop'))),
    );
    expect(b.providers, isEmpty, reason: 'nothing of the laptop\'s board is shown for the build box');
    expect(planner.calls.map((call) => call.$2), contains('/projects/demo/workflow'), reason: 'the call reached A');
  });

  // Harm: a command for machine B runs on this computer or on machine A, as one for the whole window would.
  test('the service commands and the terminal of one machine run on that machine alone', () async {
    final runs = <String>[];
    host.runningOn = (machine, argv) async {
      runs.add('$machine ${argv.join(' ')}');
      if (argv.first == 'systemctl') return const BlockRun(0, 'LoadState=not-found\nActiveState=inactive\n', '');
      if (argv.first == 'cat') return const BlockRun(0, 'ID=fedora\n', '');
      return const BlockRun(1, '', 'no');
    };
    host.connecting = (machine, service) async =>
        throw const BlockConnectRefused(BlockConnectFailure.absent, 'absent', 'none');
    final b = of('b-id');

    await b.reach();

    expect(runs, isNotEmpty);
    expect(runs.where((each) => !each.startsWith('b-id ')), isEmpty, reason: 'every command ran on machine B');
    expect(b.installLine, 'sudo dnf install porelo-planner', reason: 'the distribution of machine B, read there');
  });

  testWidgets('the install terminal of a machine opens on that machine alone', (tester) async {
    final service = _Service();
    addTearDown(service.dispose);
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlannerServicePage(
            service: service,
            host: host,
            machine: () => 'b-id',
            title: 'Planning',
            frame: const BlockPageFrame(note: SizedBox(), help: SizedBox()),
            screen: () => const SizedBox(),
          ),
        ),
      ),
    );

    await tester.tap(find.byKey(const Key('planning-install-planner')));
    await tester.pump();

    expect(host.terminalsOn.map((each) => each.$1), ['b-id'], reason: 'machine B\'s terminal, never machine A\'s');
  });

  // Harm: a machine the window no longer lists is asked for its planner every few seconds for ever, or by another
  // machine's name.
  test('a machine that leaves the window\'s list is said and asked for no more', () async {
    host.connecting = (machine, service) => laptop.connect();
    host.runningOn = (machine, argv) async => const BlockRun(1, '', 'no');
    final a = of(null);
    await a.reach();
    expect(a.notReached, isNull);

    host.machines.value = [_machine('b-id', 'Build box')];
    laptop.drop();
    for (var wait = 0; wait < 200 && a.notReached == null; wait++) {
      await Future<void>.delayed(const Duration(milliseconds: 25));
    }
    final connects = laptop.connects;
    await Future<void>.delayed(const Duration(milliseconds: 500));

    expect(a.notReached, contains('no machine'), reason: 'the machine is gone from the window');
    expect(laptop.connects, connects, reason: 'it is asked for no more');
  });
}

/// A planner whose service is not installed on a distribution the package is built for.
class _Service extends FakePlanningClient implements OffersThePlannerService {
  _Service() : super([]);

  @override
  PlannerServiceState get serviceState => const PlannerServiceMissing();

  @override
  String? get notReached => 'not installed';

  @override
  String? get notReachedDetails => null;

  @override
  String? get installLine => 'sudo apt install porelo-planner';

  @override
  ({String running, String installed})? get restartOffered => null;

  @override
  bool get restartUnchanged => false;

  @override
  bool get serviceBusy => false;

  @override
  Future<String?> startService() async => null;

  @override
  Future<String?> restartService() async => null;

  @override
  Future<void> reach() async {}
}

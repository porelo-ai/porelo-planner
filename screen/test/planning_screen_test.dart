import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanningStartTask, StartedTask;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/block.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/fake_planning.dart';

class _Host extends ChangeNotifier implements PlanningHost {
  PlanningPlace _place = const BoardPlace();
  final List<PlanningPlace> history = [];

  @override
  PlanningPlace get place => _place;

  @override
  void go(PlanningPlace place) {
    history.add(place);
    _place = place;
    notifyListeners();
  }

  @override
  Future<void> openLink(Uri address) async {}

  @override
  void openNeedsYou() {}
}

class _Tasks implements PlanningTaskChanges {
  @override
  String? unavailable(ProjectBoard board, String task) => 'not known here';

  @override
  void open(ProjectBoard board, String task) {}

  @override
  void follow(
    ProjectBoard board,
    PlannerSource source,
    String project,
    PlanningStartTask order,
    StartedTask start, {
    String? Function()? recorded,
    bool Function()? stopped,
  }) {}
}

class _Agents implements PlanningAgents {
  @override
  Future<BlockAgents> on(PlannerSource source) async => const BlockAgents([BlockAgent('agent', choice: Text('agent'))]);
}

void main() {
  // Harm: opening a story bypasses the window's history, so Back and the leave question miss it.
  testWidgets('opening a story asks the window to go there, on the provider that supplied it', (tester) async {
    tester.view
      ..physicalSize = const Size(1280, 800)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final plans = MachinePlans(FakePlanningClient([provider('local', FakePlanningSource(smallBoard()))]));
    addTearDown(plans.dispose);
    final host = _Host();
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: PlanningScreen(plans: plans, host: host, press: null, taskChanges: _Tasks(), agents: _Agents()),
        ),
      ),
    );
    await tester.pump();
    expect(find.text('First story'), findsOneWidget);

    await tester.tap(find.byKey(const Key('planning-story S2')));
    await tester.pump();

    expect(host.history, [const BoardPlace(project: 'demo', source: 'local', story: 'S2')]);
  });
}

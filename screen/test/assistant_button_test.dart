import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning/src/board/ui/board_places.dart';
import 'package:porelo_planning/src/board/ui/board_toolbar.dart';
import 'package:porelo_planning/src/shared/ui/agent_figure.dart';
import 'package:porelo_planning/src/shared/ui/style.dart';

Future<void> _show(WidgetTester tester, {StartLook? look, String? unavailable}) => tester.pumpWidget(
  MaterialApp(
    home: Scaffold(
      body: AssistantButton(
        assistant: BoardAssistant(
          id: 'start',
          label: 'Start assistant',
          run: () {},
          look: look,
          unavailable: unavailable,
        ),
      ),
    ),
  ),
);

void main() {
  // Harm: the assistant looks another way in each state, so the person does not find it, or a screen reader meets a
  // button without a name.
  testWidgets('the assistant has one figure in every state, and its button keeps its name', (tester) async {
    final semantics = tester.ensureSemantics();
    for (final look in [null, ...StartLook.values]) {
      await _show(tester, look: look);
      final figure = tester.widget<AgentFigure>(find.byType(AgentFigure));
      expect((figure.size, figure.disabled), (30, false), reason: '$look');
      expect(
        find.semantics.byPredicate((node) => '${node.label} ${node.tooltip}'.contains('Start assistant')),
        findsOne,
        reason: '$look',
      );
    }
    semantics.dispose();
  });

  // Harm: the button looks ready to press while nothing would happen.
  testWidgets('a button that takes no press shows its figure disabled', (tester) async {
    await _show(tester, unavailable: 'The planner is not there.');
    expect(tester.widget<AgentFigure>(find.byType(AgentFigure)).disabled, isTrue);
  });
}

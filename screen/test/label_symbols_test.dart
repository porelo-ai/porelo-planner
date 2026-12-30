import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_planning/src/board/ui/label_symbols.dart';

/// The labels the planner sets with their colors, read from the server's own list.
Map<String, Color> _planners() {
  final list = File('../planner/store/api/src/main/java/org/fuin/porelo/planner/store/TopicLabels.java')
      .readAsStringSync();
  final platform = RegExp(r'PLATFORM = "([0-9a-f]{6})"').firstMatch(list)![1]!;
  return {
    for (final row in RegExp(r'new Label\(\s*"([^"]+)",\s*(?:"([0-9a-f]{6})"|PLATFORM)').allMatches(list))
      row[1]!: Color(0xff000000 | int.parse(row[2] ?? platform, radix: 16)),
  };
}

Future<void> _pump(WidgetTester tester, List<String> labels, double room) => tester.pumpWidget(
  MaterialApp(
    home: Scaffold(
      body: Center(child: Builder(builder: (context) => LabelSymbols(context, 'ST1', labels).within(room))),
    ),
  ),
);

void main() {
  // Harm: a label the planner sets shows as the gray tag of a person's own, or in a color it does not have.
  test('every label the planner sets has a symbol of its own in the label\'s color', () {
    final planners = _planners();
    expect(planners, hasLength(greaterThan(5)), reason: 'the server\'s list was read');
    expect(planningLabelSymbols.keys, unorderedEquals(planners.keys), reason: 'a row for each label, and no other');
    expect(
      {for (final symbol in planningLabelSymbols.values) symbol.icon},
      hasLength(planners.length),
      reason: 'no two labels share a symbol',
    );
    for (final MapEntry(key: name, value: color) in planners.entries) {
      expect(planningLabelSymbols[name]!.hue, closeTo(HSLColor.fromColor(color).hue, 1), reason: name);
    }
  });

  // Harm: a person with a screen reader never learns of the labels behind the count.
  testWidgets('a screen reader hears every label once, those behind the count too', (tester) async {
    final semantics = tester.ensureSemantics();
    await _pump(tester, ['needs-design', 'tests', 'security', 'macos'], 50);
    expect(find.byKey(const Key('planning-symbols-more ST1')), findsOneWidget, reason: 'some are behind the count');
    expect(find.bySemanticsLabel('Labels: macos, security, tests, needs-design'), findsOneWidget);
    expect(find.bySemanticsLabel('macos'), findsNothing, reason: 'no symbol is read a second time');
    semantics.dispose();
  });

  // Harm: the names open only for a pointer, or each symbol is a stop of its own on every card.
  testWidgets('the keyboard reaches the symbols in one stop and opens every name', (tester) async {
    for (final key in [LogicalKeyboardKey.enter, LogicalKeyboardKey.space]) {
      await tester.pumpWidget(const SizedBox.shrink());
      await _pump(tester, ['tests', 'security', 'macos'], 50);
      await tester.sendKeyEvent(LogicalKeyboardKey.tab);
      await tester.pump();
      await tester.sendKeyEvent(key);
      await tester.pump(const Duration(seconds: 1));
      expect(find.text('macos\nsecurity\ntests'), findsOneWidget, reason: key.debugName);
      final stop = FocusManager.instance.primaryFocus;
      await tester.sendKeyEvent(LogicalKeyboardKey.tab);
      await tester.pump();
      expect(FocusManager.instance.primaryFocus, same(stop), reason: 'nothing else to reach');
      await tester.pumpAndSettle(const Duration(seconds: 2));
    }
  });
}

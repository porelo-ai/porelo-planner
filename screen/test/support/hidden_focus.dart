import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

/// Whether the focus is on an element of a page that is kept mounted and not shown.
bool focusHidden() {
  final context = FocusManager.instance.primaryFocus?.context;
  return context != null &&
      find
          .ancestor(
            of: find.byElementPredicate((element) => element == context, skipOffstage: false),
            matching: find.byWidgetPredicate((widget) => widget is Offstage && widget.offstage, skipOffstage: false),
          )
          .evaluate()
          .isNotEmpty;
}

/// Presses Tab [times] times, backwards with [back], and answers the elements reached that nobody sees.
Future<int> hiddenByTab(WidgetTester tester, {int times = 60, bool back = false}) async {
  var hidden = 0;
  if (back) await tester.sendKeyDownEvent(LogicalKeyboardKey.shiftLeft);
  for (var press = 0; press < times; press++) {
    await tester.sendKeyEvent(LogicalKeyboardKey.tab);
    await tester.pump();
    if (focusHidden()) hidden++;
  }
  if (back) await tester.sendKeyUpEvent(LogicalKeyboardKey.shiftLeft);
  return hidden;
}

import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

void main() {
  // Harm: a window builds on a part the planner changes without a word, and stops building at its next pin.
  test('the package gives the window PlanningBlock alone', () {
    final exports = File('lib/porelo_planning.dart').readAsLinesSync().where((line) => line.startsWith('export'));
    expect(exports, ["export 'src/block/planning_block.dart' show PlanningBlock;"]);
  });
}

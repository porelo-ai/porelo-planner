import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/fake/planning_data.dart';

void main() {
  // Harm: the stand-in's board drifts from the JSON the planner's own test serves its mock board against, so the
  // window's tests assert a board the planner never serves.
  test('the stand-in board is the wire JSON the planner compares its mock board with', () {
    final json = jsonDecode(File('test/served/mock_board.json').readAsStringSync());

    expect(mockPlanningBoard(), json);
  });
}

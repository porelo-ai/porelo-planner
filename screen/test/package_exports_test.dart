import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

void main() {
  // Harm: a window builds on a part the planner changes without a word, and stops building at its next pin.
  test('the package gives the window the two blocks, their places and their views alone', () {
    final text = File('lib/porelo_planning.dart').readAsStringSync();
    expect(
      RegExp(
        r'^export [^;]*show ([^;]*);',
        multiLine: true,
      ).allMatches(text).expand((match) => match[1]!.split(RegExp(r'\s*,\s*'))).toSet(),
      {'BoardBlock', 'BoardPlace', 'PlanningFilter', 'PlansBlock', 'PlansPlace', 'PlansView', 'planningBlocks'},
    );
    expect(RegExp(r'^export (?![^;]*show )', multiLine: true).hasMatch(text), isFalse, reason: 'nothing unnamed');
  });
}

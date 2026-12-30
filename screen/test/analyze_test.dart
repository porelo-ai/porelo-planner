import 'package:flutter_test/flutter_test.dart';

import '../tool/analyze.dart';

void main() {
  const material =
      "INFO|HINT|DEPRECATED_MEMBER_USE|/w/lib/a.dart|1|1|39|'package:flutter/material.dart' is deprecated and "
      "shouldn't be used. Use package:material_ui/material_ui.dart instead.";
  const another =
      "INFO|HINT|DEPRECATED_MEMBER_USE|/w/lib/a.dart|9|3|8|'textScaleFactor' is deprecated and shouldn't be used.";

  // Harm: another deprecation passes unseen behind the one let pass, or a failed analysis reads as green.
  test('lets the deprecated material library pass alone', () {
    expect(judged('$material\n$material\n', exitCode: 1).code, 0);
  });

  test('stays red for another deprecation beside it, and says that one', () {
    final verdict = judged('$material\n$another\n', exitCode: 1);
    expect(verdict.code, 1);
    expect(verdict.said, contains(another));
    expect(verdict.said, isNot(contains(material)));
  });

  test('stays red where the analyzer failed, whatever it could still say', () {
    expect(judged('$material\n', exitCode: 3).code, 1);
    expect(judged('', exitCode: 1).code, 1);
    expect(judged('$material\nException: the server went away\n', exitCode: 1).code, 1);
  });
}

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/block/kept_starts.dart';

PlannedOffer _offer({
  String? result,
  String? endKind,
  List<String> issues = const ['porelo#1'],
  String? story = 'ST1',
}) => PlannedOffer(
  machine: 'laptop',
  container: 'porelo-demo',
  offer: 'o-1',
  story: story,
  result: result,
  endKind: endKind,
  issues: issues,
);

void main() {
  // Harm: a task's tile names the wrong stage, or none, because the stage is read from a word of the role's name.
  test('the stage comes from the result a task hands back, else from how its role ends', () {
    final analysis = _offer(result: 'analysis.json', endKind: 'HANDS_BACK_RESULT').stage;
    final estimate = _offer(result: 'estimate.json', endKind: 'HANDS_BACK_RESULT').stage;
    final reading = _offer(endKind: 'REPORTS_FINDINGS').stage;
    expect([analysis, estimate, reading], everyElement(isNotNull));
    expect({analysis, estimate, reading}, hasLength(3), reason: 'each of the three stages is its own');
    expect(_offer(endKind: 'GIVES_POINTS').stage, reading, reason: 'giving points is reading too');
    expect(_offer(endKind: 'PUSHES_WORK').stage, isNull);
    expect(_offer(result: 'other.json', endKind: 'HANDS_BACK_RESULT').stage, isNull);
    expect(_offer().stage, isNull, reason: 'where no role was kept, no stage is named');
  });

  // Harm: a task that only reads is allowed to push, or one that writes code is not, by the rights the window shows.
  test('only a task whose role pushes work, or is not known, writes code', () {
    expect(_offer(endKind: 'PUSHES_WORK').writesCode, isTrue);
    expect(_offer(endKind: 'REPORTS_FINDINGS').writesCode, isFalse);
    expect(_offer(endKind: 'GIVES_POINTS').writesCode, isFalse);
    expect(_offer(endKind: 'HANDS_BACK_RESULT').writesCode, isFalse);
    expect(_offer().writesCode, isTrue, reason: 'an end kind not kept leaves the machine\'s rights to decide');
    expect(_offer(endKind: 'A_LATER_KIND').writesCode, isTrue, reason: 'a word this build does not know is taken to');
  });

  // Harm: a tile says what a task works on in a stage it is not at, or says something where nothing is known.
  test('what a task works on names its issues and story, and its stage where its order names one', () {
    final plain = _offer(endKind: 'PUSHES_WORK', issues: ['a#1', 'a#2']).worksOn!;
    expect(plain, allOf(contains('a#1'), contains('a#2'), contains('ST1')));
    final analysis = _offer(result: 'analysis.json').worksOn!;
    expect(analysis, allOf(contains('porelo#1'), contains('ST1')));
    expect(analysis.length, greaterThan(_offer(endKind: 'PUSHES_WORK').worksOn!.length), reason: 'the stage is added');
    expect(analysis.toLowerCase(), contains(_offer(result: 'analysis.json').stage!.toLowerCase()));
    expect(
      _offer(endKind: 'GIVES_POINTS').worksOn!.toLowerCase(),
      contains(_offer(endKind: 'GIVES_POINTS').stage!.toLowerCase()),
    );
    expect(_offer(issues: const []).worksOn, isNull, reason: 'an earlier build kept no issues');
    expect(_offer(story: null).worksOn, isNull, reason: 'nor a story');
  });
}

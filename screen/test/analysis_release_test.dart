import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show AnalysisRelease, ReleaseRepository;
import 'package:porelo_planning/src/plans/analysis_release.dart';

AnalysisRelease _release(List<String> repositories, {bool wholeProject = false}) => AnalysisRelease(
  stock: 'planner/analysis/7f3a',
  tasksWanted: 3,
  releaseRepositories: [for (final name in repositories) ReleaseRepository(repository: name, wanted: 1)],
  wholeProject: wholeProject,
  until: '2026-12-21T23:00:00Z',
);

void main() {
  test('the release names the repositories sorted by character code, each once, as the window takes them', () {
    final until = DateTime.utc(2026, 12, 21, 22);
    final release = analysisRelease(
      _release(['porelo-planner', 'Porelo-zz', 'porelo-mcp', 'porelo-planner', 'porelo-agy']),
      work: 'analysis of 2 stories',
      until: until,
    ).toBlock('planner/analysis/7f3a');

    expect(release.repositories, ['Porelo-zz', 'porelo-agy', 'porelo-mcp', 'porelo-planner']);
    expect(release.purpose, 'planner/analysis/7f3a');
    expect(release.tasks, 3);
    expect(release.until, until);
  });

  test("the work words name one story's title as the window takes it, several stories by their number", () {
    expect(
      analysisWorkWords([('o/p#545', 'Attach\u0007ments\u200b for\u2028 issues')]),
      'analysis of story “Attachments for issues”',
    );
    expect(analysisWorkWords([('o/p#545', 'One'), ('o/p#606', 'Two')]), 'analysis of 2 stories');
  });

  test("words past 300 code points are refused, as a plan's are, and never cut", () {
    final until = DateTime.utc(2026, 12, 21, 22);
    final long = analysisWorkWords([('o/p#545', '\u{1F4CE}' * 281)]);
    expect(long.runes.length, 301);
    expect(analysisRelease(_release(['repo']), work: long, until: until).workProblem, isNotNull);
    final fits = analysisWorkWords([('o/p#545', '\u{1F4CE}' * 280)]);
    expect(fits.runes.length, 300);
    expect(analysisRelease(_release(['repo']), work: fits, until: until).workProblem, isNull);
  });
}

part of 'analysis_view.dart';

String _many(int count, String one) => '$count $one${count == 1 ? '' : 's'}';

/// What holds the acceptance of [read], in the design's words; empty exactly where the planner names nothing.
///
/// Each line of the planner's stands for one thing of the analysis. Where the things it tells do not add up to those
/// lines, the planner's own lines are shown, so the page never says less or other than what the planner holds it by;
/// [issues] are those of its stories.
List<String> analysisWaits(Analysis read, List<String> issues) {
  final lines = read.waiting;
  if (lines.isEmpty) return const [];
  final refused = [
    for (final agent in read.agents)
      if (agent.refused.isNotEmpty) agent.name,
  ];
  final open = {
    for (final question in read.questions)
      if (question.open) question.agent,
  };
  final asking = {for (final question in read.between) question.from};
  final console = <String>[];
  final working = <String>[];
  for (final agent in read.agents) {
    if (agent.refused.isNotEmpty) continue;
    if (agent.resultRevision != read.revision) {
      working.add(agent.name);
    } else if (agent.live != AnalysisAgentLive.resultGiven &&
        !open.contains(agent.name) &&
        !asking.contains(agent.name)) {
      (_waitsInConsole(read, agent) ? console : working).add(agent.name);
    }
  }
  final covered = {for (final point in read.points) ?point.issue};
  final uncovered = {...issues}
      .where((issue) => !covered.contains(issue) && lines.any((line) => line.split(' ').contains(issue)))
      .length;
  final blocking = read.points.where((point) => _blocks(read, point)).length;
  final between = read.between.length;
  final questions = read.questionsOpen;
  final told = working.length + refused.length + console.length + uncovered + blocking + between + questions;
  if (told != lines.length) return [for (final line in lines) planningShown(line, multiline: false)];
  return [
    if (working.isNotEmpty) 'the finished result of ${working.join(', ')} to revision ${read.revision}',
    if (refused.isNotEmpty) 'a corrected result of ${refused.join(', ')}, whose newest one was refused',
    for (final agent in console) '$agent, which waits in its console',
    if (uncovered > 0) 'the analysis of ${_many(uncovered, 'issue')}',
    if (blocking > 0) _many(blocking, 'blocking finding'),
    if (between == 1) 'one open question between agents',
    if (between > 1) '$between open questions between agents',
    if (questions > 0) '${_many(questions, 'question')} for you',
  ];
}

/// Whether [agent] says that it waits for the person and has asked nothing.
bool _waitsInConsole(Analysis read, AnalysisAgent agent) =>
    agent.live == AnalysisAgentLive.asking &&
    !read.questions.any((question) => question.open && question.agent == agent.name) &&
    !read.between.any((question) => question.from == agent.name);

/// Whether the finding [point] holds the acceptance: it blocks, is not rejected, and no question that carries it was
/// answered.
bool _blocks(Analysis read, AnalysisPoint point) =>
    point.kind == AnalysisPointKind.finding &&
    (point.blocks ?? false) &&
    point.standing != AnalysisPointStanding.rejected &&
    !read.questions.any((question) => question.agent == point.agent && question.finding == point.id && !question.open);

/// Asks whether the analysis [read] is accepted together with [undecided], its points not decided yet, and answers
/// true for yes; nothing is asked where there are none.
Future<bool> _acceptAsked(BuildContext context, Analysis read, List<AnalysisPoint> undecided) async {
  if (undecided.isEmpty) return true;
  int of(String kind) => undecided.where((point) => point.kind == kind).length;
  final known = [
    (of(AnalysisPointKind.issue), 'issue plan'),
    (of(AnalysisPointKind.proposal), 'proposal'),
    (of(AnalysisPointKind.finding), 'finding'),
  ];
  final others = undecided.length - known.fold<int>(0, (sum, each) => sum + each.$1);
  final kinds = [
    for (final (count, name) in [...known, (others, 'other point')])
      if (count > 0) _many(count, name),
  ].join(', ');
  final rejected = read.points.where((point) => point.standing == AnalysisPointStanding.rejected).length;
  final one = undecided.length == 1;
  final yes = await showDialog<bool>(
    context: context,
    builder: (context) => AlertDialog(
      key: const Key('analysis-accept-asked'),
      title: const Text('Accept the analysis?'),
      content: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 440),
        child: Text(
          '${_many(undecided.length, 'point')} ${one ? 'is' : 'are'} not decided yet: $kinds. '
          'Yes accepts ${one ? 'it' : 'them all'} together with the analysis.'
          '${rejected == 0 ? '' : '\n\n${_many(rejected, 'rejected point')} ${rejected == 1 ? 'stays' : 'stay'} rejected.'}',
        ),
      ),
      actions: [
        TextButton(
          key: const Key('analysis-accept-no'),
          onPressed: () => Navigator.pop(context, false),
          child: const Text('No'),
        ),
        FilledButton(
          key: const Key('analysis-accept-yes'),
          onPressed: () => Navigator.pop(context, true),
          child: Text('Yes, accept ${_many(undecided.length, 'point')}'),
        ),
      ],
    ),
  );
  return yes ?? false;
}

part of 'analysis_view.dart';

String _many(int count, String one) => '$count $one${count == 1 ? '' : 's'}';

/// The planner's lines on what holds an acceptance, each one thing of the analysis.
final _refusedResult = RegExp(r'^The newest result of (.+) was refused\.$');
final _endedTask = RegExp(r'^The task of (.+) ended without a finished result\.$');
final _noResult = RegExp(r'^(.+) has no (?:finished )?result (?:to revision \d+|since your answer)\.$');
final _inConsole = RegExp(r'^(.+) asks without a question; it waits in its console\.$');
final _noAnalysis = RegExp(r'^The issue \S+ has no analysis\.$');
final _blockingFinding = RegExp(r'^The finding .+ blocks\.$');
final _openQuestion = RegExp(r'^The question .+ to you is open\.$');
final _openBetween = RegExp(r'^.+ asks .+ \(.+\)\.$');

/// What holds the acceptance of [read], in the design's words: the planner's lines in `waiting` alone, those of one
/// kind together, and a line of a kind this screen does not know as the planner words it.
List<String> analysisWaits(Analysis read) {
  final left = [...read.waiting];
  List<String> take(RegExp kind) {
    final taken = [
      for (final line in left)
        if (kind.firstMatch(line) case final match?) match.groupCount == 0 ? line : match[1]!,
    ];
    left.removeWhere(kind.hasMatch);
    return taken;
  }

  final ended = take(_endedTask);
  final refused = take(_refusedResult);
  final working = take(_noResult);
  final console = take(_inConsole);
  final uncovered = take(_noAnalysis).length;
  final blocking = take(_blockingFinding).length;
  final questions = take(_openQuestion).length;
  final between = take(_openBetween).length;
  return [
    for (final words in [
      for (final agent in ended) '$agent, whose task ended without a finished result',
      if (working.isNotEmpty) 'the finished result of ${working.join(', ')} to revision ${read.revision}',
      if (refused.isNotEmpty) 'a corrected result of ${refused.join(', ')}, whose newest one was refused',
      for (final agent in console) '$agent, which waits in its console',
      if (uncovered > 0) 'the analysis of ${_many(uncovered, 'issue')}',
      if (blocking > 0) _many(blocking, 'blocking finding'),
      if (between == 1) 'one open question between agents',
      if (between > 1) '$between open questions between agents',
      if (questions > 0) '${_many(questions, 'question')} for you',
      for (final line in left) line.endsWith('.') ? line.substring(0, line.length - 1) : line,
    ])
      planningShown(words, multiline: false),
  ];
}

/// Whether [agent] says that it waits for the person and has asked nothing.
bool _waitsInConsole(Analysis read, AnalysisAgent agent) =>
    agent.live == AnalysisAgentLive.asking &&
    !read.questions.any((question) => question.open && question.agent == agent.name) &&
    !read.between.any((question) => question.from == agent.name);

/// What of an issue was changed, and for a size and an estimate what the analysis writes over it.
String _changeWords(AnalysisOverwrite change) {
  final now = change.now;
  return switch (change.part) {
    AnalysisOverwritePart.estimate =>
      '${now == null ? 'no estimate' : 'estimate $now min'}, the analysis writes ${change.writes} min',
    AnalysisOverwritePart.size => '${now == null ? 'no size' : 'size $now'}, the analysis writes ${change.writes}',
    AnalysisOverwritePart.plan => 'its plan',
    AnalysisOverwritePart.acceptance => 'its acceptance',
    AnalysisOverwritePart.toBeChecked => 'its points to be checked',
    _ => 'another part of it',
  };
}

/// The paragraphs that name the issues [changed] since the analysis began.
List<InlineSpan> _changedIssues(List<AnalysisOverwrite> changed) {
  final issues = <String, List<String>>{};
  for (final change in changed) {
    (issues[change.issue] ??= []).add(_changeWords(change));
  }
  final one = issues.length == 1;
  return [
    TextSpan(
      text:
          '${_many(issues.length, 'issue')} ${one ? 'was' : 'were'} changed since the analysis began. '
          "Yes writes the analysis's values over ${one ? 'it' : 'them'}:\n",
      style: const TextStyle(fontWeight: FontWeight.bold),
    ),
    for (final MapEntry(key: issue, value: parts) in issues.entries)
      TextSpan(text: '${planningShown('$issue: ${parts.join(' · ')}', multiline: false)}\n'),
    const TextSpan(text: '\nTo keep an issue as it is, choose No and reject its analysis.'),
  ];
}

/// Asks whether the analysis [read] is accepted together with [undecided], its points not decided yet, and written over
/// what was changed in its issues since it began, and answers true for yes; nothing is asked where there is neither.
Future<bool> _acceptAsked(BuildContext context, Analysis read, List<AnalysisPoint> undecided) async {
  if (undecided.isEmpty && read.changed.isEmpty) return true;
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
        child: SingleChildScrollView(
          child: Text.rich(
            TextSpan(
              children: [
                if (undecided.isNotEmpty)
                  TextSpan(
                    text:
                        '${_many(undecided.length, 'point')} ${one ? 'is' : 'are'} not decided yet: $kinds. '
                        'Yes accepts ${one ? 'it' : 'them all'} together with the analysis.'
                        '${rejected == 0 ? '' : '\n\n${_many(rejected, 'rejected point')} ${rejected == 1 ? 'stays' : 'stay'} rejected.'}'
                        '${read.changed.isEmpty ? '' : '\n\n'}',
                  ),
                if (read.changed.isNotEmpty) ..._changedIssues(read.changed),
              ],
            ),
          ),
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
          child: Text(
            undecided.isEmpty ? 'Yes, accept the analysis' : 'Yes, accept ${_many(undecided.length, 'point')}',
          ),
        ),
      ],
    ),
  );
  return yes ?? false;
}

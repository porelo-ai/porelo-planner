part of 'analysis_view.dart';

/// How far the acceptance of an analysis is, each step with its mark; [accepting] is null from the press until the
/// planner tells its steps.
class _Accepting extends StatelessWidget {
  const _Accepting(this.accepting);

  final AnalysisAccepting? accepting;

  static String _words(AnalysisAcceptStep step) {
    switch (step.step) {
      case AnalysisAcceptStepName.check:
        return 'Check that every point can be taken over';
      case AnalysisAcceptStepName.save:
        final parts = [
          if ((step.issues ?? 0) > 0) _many(step.issues!, 'issue'),
          if ((step.newIssues ?? 0) > 0) _many(step.newIssues!, 'new issue'),
        ];
        final points = step.points == null ? 'the points' : _many(step.points!, 'point');
        return 'Save $points on the board${parts.isEmpty ? '' : ': ${parts.join(' and ')}'}';
      case AnalysisAcceptStepName.move:
        final to = step.to == null ? '' : ' to ${planningShown(step.to!, multiline: false)}';
        return 'Move ${step.issues == null ? 'the issues' : _many(step.issues!, 'issue')}$to';
      case AnalysisAcceptStepName.stop:
        return 'Stop the agents';
      default:
        return planningUnknownWord(step.step);
    }
  }

  @override
  Widget build(BuildContext context) {
    final steps = accepting?.steps ?? const <AnalysisAcceptStep>[];
    final at = steps.indexWhere((step) => step.step == accepting?.at);
    final head = 'Accepting the analysis${at < 0 ? '' : ' · step ${at + 1} of ${steps.length}'}';
    return Container(
      key: const Key('analysis-accepting'),
      decoration: BoxDecoration(color: AnalysisColors.tealSoft, borderRadius: BorderRadius.circular(8)),
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Semantics(
            container: true,
            liveRegion: true,
            child: Text(
              head,
              semanticsLabel: at < 0 ? null : '$head: ${_words(steps[at])}',
              style: const TextStyle(fontWeight: FontWeight.w600, color: AnalysisColors.tealDeep),
            ),
          ),
          for (final (index, step) in steps.indexed)
            Padding(
              padding: const EdgeInsets.only(top: 6),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  _mark(done: index < at, now: index == at),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      _words(step),
                      style: TextStyle(
                        color: index > at ? AnalysisColors.muted : AnalysisColors.text,
                        fontWeight: index == at ? FontWeight.w600 : null,
                      ),
                    ),
                  ),
                ],
              ),
            ),
        ],
      ),
    );
  }

  static Widget _mark({required bool done, required bool now}) => Icon(
    done
        ? Icons.check
        : now
        ? Icons.hourglass_empty
        : Icons.circle_outlined,
    size: 18,
    color: done || now ? AnalysisColors.tealDeep : AnalysisColors.muted,
    semanticLabel: done
        ? 'done'
        : now
        ? 'at work'
        : 'to come',
  );
}

/// What an accepted analysis did not take over, each point with why, or that every point was; [headOf] words a point.
class _NotTakenOver extends StatelessWidget {
  const _NotTakenOver(this.read, {required this.headOf});

  final Analysis read;
  final String Function(AnalysisPoint point) headOf;

  String _line(AnalysisPoint point) {
    final what = switch (point.kind) {
      AnalysisPointKind.issue => ['its plan', headOf(point)].where((part) => part.isNotEmpty).join(', '),
      AnalysisPointKind.finding => planningShown(point.text ?? '', multiline: false),
      // A new issue has no number yet, so its title names it.
      _ => [
        headOf(point),
        if (point.proposalKind == AnalysisPointProposalKind.newIssue && point.title != null)
          planningShown(point.title!, multiline: false),
      ].join(' · '),
    };
    final issues = point.named.join(', ');
    final why = point.standing == AnalysisPointStanding.rejected
        ? 'rejected: ${planningShown(point.reason ?? '', multiline: false)}'
        : 'not decided';
    return '${issues.isEmpty ? '' : '$issues: '}$what · $why';
  }

  @override
  Widget build(BuildContext context) {
    final left = [
      for (final point in read.points)
        // A blocking finding whose questions were all answered is settled by the answers.
        if (point.standing == AnalysisPointStanding.rejected || read.undecided.contains(point)) point,
    ];
    return Column(
      key: const Key('analysis-not-taken-over'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          left.isEmpty ? 'Every point was taken over.' : 'Not taken over: ${_many(left.length, 'point')}',
          style: const TextStyle(fontWeight: FontWeight.w600),
        ),
        for (final point in left) Padding(padding: const EdgeInsets.only(left: 16, top: 4), child: Text(_line(point))),
      ],
    );
  }
}

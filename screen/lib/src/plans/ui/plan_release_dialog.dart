import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDraft;

import '../../shared/reading.dart';
import '../../shared/ui/style.dart';
import '../plan_deputy.dart';
import '../plan_draft.dart';
import '../plan_read.dart';
import '../plan_keys.dart';
import '../plan_release.dart';
import 'end_field.dart';
import 'release_box.dart';

/// Asks the person to release [draft] by one sentence: until when its plan may start tasks, how many at most and how
/// many tokens at most, each proposed from the draft as the planner read it, and whether with its deputy, where the
/// project has one. [keys] holds the end to the window's
/// latest end; null where the window signs nothing, where the end must only lie ahead. [title] names the draft as the
/// page asked from does, which tells it apart from another; its own name where none is given. Answers what the person
/// released, or null where they cancel.
Future<({PlanRelease release, bool deputy})?> askPlanRelease(
  BuildContext context, {
  required PlanKeys? keys,
  required String project,
  required PlanDraft draft,
  String? title,
}) => showDialog<({PlanRelease release, bool deputy})>(
  context: context,
  builder: (_) => PlanReleaseDialog(keys: keys, project: project, draft: draft, title: title),
);

/// The words under the box `You release` for the draft's issues a person works, as drawn, or null where there is
/// none.
String? planByPersonWords(PlanDraft draft) {
  final issues = draft.release.byPerson;
  if (issues.isEmpty) return null;
  String named(String issue) {
    final title = draft.picture.placements
        .where((each) => each.issueGroup == issue || each.issueGroup.endsWith(':$issue'))
        .firstOrNull
        ?.answer
        .title;
    final id = releaseUnbroken(releaseClean(issue));
    return title == null ? id : '$id “${releaseClean(title)}”';
  }

  return 'Not started, as a person works ${issues.length == 1 ? 'it' : 'them'}: ${issues.map(named).join(', ')}.';
}

/// The release of a plan's draft: its limits, asked as the step Limits of Start work asks them, and below them the
/// sentence of what is released, redrawn with each key typed.
class PlanReleaseDialog extends StatefulWidget {
  /// Asks for [draft] of [project], checked by [keys] where the window signs.
  const PlanReleaseDialog({required this.keys, required this.project, required this.draft, this.title, super.key});

  /// Where the end is checked against the window's latest end; null where the window signs nothing.
  final PlanKeys? keys;

  /// The project the draft belongs to.
  final String project;

  /// The draft as the planner read it before the dialog opened.
  final PlanDraft draft;

  /// The draft's name as the page asked from shows it; its own where null.
  final String? title;

  @override
  State<PlanReleaseDialog> createState() => _PlanReleaseDialogState();
}

class _PlanReleaseDialogState extends State<PlanReleaseDialog> {
  /// The end as typed or chosen.
  late String _until = planEndWords(_endProposed.toLocal());
  late final _tasks = TextEditingController(text: '${_proposal.tasks}');
  late final _tokens = TextEditingController(text: releaseGrouped(widget.draft.plan.bounds.tokens));

  /// Whether the plan starts with its deputy; off each time the dialog opens.
  bool _deputy = false;

  String get _title => widget.title ?? widget.draft.title;

  /// The draft's end, or the latest one a release may have where the draft's is later.
  DateTime get _endProposed {
    final (end, latest) = (widget.draft.plan.endsAt, widget.keys?.latestEnd());
    return latest != null && latest.isBefore(end) ? latest : end;
  }

  ReleaseProposal get _proposal => ReleaseProposal(
    first: widget.draft.release.firstTasks,
    held: widget.draft.release.heldBack,
    readings: widget.draft.release.laterTasks,
    deputy: widget.draft.release.deputyStarts,
    assistant: widget.draft.release.assistantStarts,
  );

  @override
  void dispose() {
    _tasks.dispose();
    _tokens.dispose();
    super.dispose();
  }

  DateTime? get _end => planEndFrom(_until);

  /// Why the end typed cannot be released, or null when it can.
  String? get _endProblem {
    final end = _end;
    if (_until.trim().isNotEmpty && end == null) return 'Write the end as year-month-day hour:minute.';
    if (widget.keys case final keys?) return keys.releaseEndProblem(end);
    if (end == null) return 'Set the end of the plan.';
    return end.isAfter(DateTime.now()) ? null : 'The end must be later than now.';
  }

  String? get _tasksProblem => releaseTasksFrom(_tasks.text) == null
      ? 'A whole number from 1 to $releaseTasksMost; one release names no more.'
      : null;

  String? get _tokensProblem => releaseTokensFrom(_tokens.text) == null
      ? 'A whole number from ${releaseGrouped(releaseTokensLeast)} to ${releaseGrouped(releaseTokensMost)}.'
      : null;

  /// The release as typed, or null while a value is not taken.
  PlanRelease? get _release {
    final (end, tasks, tokens) = (_end, releaseTasksFrom(_tasks.text), releaseTokensFrom(_tokens.text));
    if (end == null || tasks == null || tokens == null) return null;
    return PlanRelease(
      work: planWorkWords(_title),
      repositories: widget.draft.release.repositories ?? const [],
      wholeProject: widget.draft.release.wholeProject ?? false,
      tasks: tasks,
      until: end,
      tokens: tokens,
    );
  }

  @override
  Widget build(BuildContext context) {
    final release = _release;
    final repositories = widget.draft.release.repositories == null
        ? planRepositoriesUnknown
        : release?.repositoriesProblem(PlanKeys.planPurpose(widget.draft.id));
    final problems = [?_endProblem, ?_tasksProblem, ?_tokensProblem, ?release?.workProblem, ?repositories];
    final byPerson = planByPersonWords(widget.draft);
    final limits = ReleaseLimits(
      until: EndField(
        name: 'plan-release-until',
        text: _until,
        error: _endProblem,
        onChanged: (value) => setState(() => _until = value),
      ),
      tasks: TextField(
        key: const Key('plan-release-tasks'),
        controller: _tasks,
        keyboardType: TextInputType.number,
        decoration: InputDecoration(
          border: const OutlineInputBorder(),
          helperText: _proposal.words,
          helperMaxLines: 6,
          errorText: _tasksProblem,
          errorMaxLines: 3,
        ),
        onChanged: (_) => setState(() {}),
      ),
      tokens: TextField(
        key: const Key('plan-release-tokens'),
        controller: _tokens,
        keyboardType: TextInputType.number,
        decoration: InputDecoration(border: const OutlineInputBorder(), errorText: _tokensProblem, errorMaxLines: 3),
        onChanged: (_) => setState(() {}),
      ),
    );
    return AlertDialog(
      key: const Key('plan-release-dialog'),
      scrollable: true,
      // Held to the dialog's width, which a long name would otherwise widen.
      title: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: PlanningStyle.dialog),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text('Release “${planningShown(_title, multiline: false)}”'),
            // Under the title as the head line of Start work stands under its own.
            Text(
              '${planningShown(widget.project, multiline: false)} · Draft to Running',
              key: const Key('plan-release-head'),
              style: Theme.of(context).textTheme.bodyMedium
                  ?.copyWith(color: Theme.of(context).colorScheme.onSurfaceVariant),
            ),
          ],
        ),
      ),
      content: SizedBox(
        width: PlanningStyle.dialog,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          spacing: Space.normal,
          children: [
            limits,
            if (widget.draft.plan.deputy != null)
              DecoratedBox(
                decoration: BoxDecoration(
                  color: Theme.of(context).colorScheme.surfaceContainerLow,
                  borderRadius: BorderRadius.circular(Space.normal),
                ),
                child: Padding(
                  padding: const EdgeInsets.all(Space.normal),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    spacing: Space.small,
                    children: [
                      PlanDeputySwitch(
                        standing: _deputy ? PlanDeputyStanding.running : PlanDeputyStanding.off,
                        words: _deputy ? 'on' : 'off',
                        onSwitch: (on) => setState(() => _deputy = on),
                      ),
                      Text(
                        'It answers some of what the plan asks you, such as a refused start, a failed task or blocking '
                        'findings, and leaves the rest to you.',
                        style: Theme.of(context).textTheme.bodySmall
                            ?.copyWith(color: Theme.of(context).colorScheme.onSurfaceVariant),
                      ),
                    ],
                  ),
                ),
              ),
            ?(release == null ? null : ReleaseBox(release)),
            ?(byPerson == null ? null : Text(byPerson, key: const Key('plan-release-by-person'))),
            ?(release?.workProblem == null ? null : Text(release!.workProblem!)),
            ?(repositories == null ? null : Text(repositories, key: const Key('plan-release-repositories-problem'))),
          ],
        ),
      ),
      actions: [
        TextButton(
          key: const Key('plan-release-cancel'),
          onPressed: () => Navigator.pop(context),
          child: const Text('Cancel'),
        ),
        FilledButton(
          key: const Key('plan-release-sure'),
          onPressed: problems.isEmpty && release != null
              ? () => Navigator.pop(context, (release: release, deputy: _deputy))
              : null,
          child: const Text('Release'),
        ),
      ],
    );
  }
}

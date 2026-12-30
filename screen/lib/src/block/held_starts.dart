import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show HeldGroup, PlanningStartTask, ProjectWorkReply, StoryWork, TaskRefusal;

import '../board/planning_board.dart';
import '../plans/machine_plans.dart';
import '../plans/planning_client.dart';
import '../plans/project_work.dart';
import 'local_planner.dart' show PlanningReach;

/// The starts of [project] its planner holds back or had refused, as its [work] was read last; [issueNamed] names an
/// issue for the person by its id.
List<BlockHeldStart> heldStartsOf(
  String project,
  ProjectWorkReply work, {
  required String Function(String issue) issueNamed,
}) => [
  // The planner tells whose sign-in is missing, not each start that waits for it.
  for (final agent in {for (final reason in work.heldReasons) ?reason.agent})
    BlockHeldStart(
      project: project,
      title: 'Starts of this agent',
      agent: agent,
      waitsFor: 'waits for the sign-in',
      signInNeeded: true,
    ),
  for (final run in work.runs)
    for (final group in run.held ?? const <HeldGroup>[])
      BlockHeldStart(
        project: project,
        title: group.task.issues.isEmpty ? group.task.repository ?? '' : group.task.issues.map(issueNamed).join(', '),
        agent: group.task.agent,
        callerKey: group.task.offer,
        waitsFor: _waitsFor(group.reasonText ?? work.heldReasons.map((reason) => reason.text).join(' ')),
      ),
  for (final story in work.stories ?? const <StoryWork>[])
    for (final issue in story.work.issues)
      if (issue.startRefusal case final refusal? when issue.reason == 'START_REFUSED')
        _refused(
          project,
          issueNamed(issue.issue),
          refusal,
          story.work.starts.where((task) => task.issues.contains(issue.issue)).firstOrNull,
        ),
];

BlockHeldStart _refused(String project, String title, TaskRefusal refusal, PlanningStartTask? task) => BlockHeldStart(
  project: project,
  title: title,
  agent: task?.agent ?? '',
  callerKey: task?.offer ?? '',
  refusal: refusal.name,
  parameters: refusal.parameters,
  detail: refusal.detail.isEmpty ? null : refusal.detail,
);

/// [issue] as [board] shows it, its repository and its short name; its whole id where the board holds it not.
String _onBoard(ProjectBoard board, String issue) {
  final issues = [for (final story in board.stories) ...story.issues, ...board.noStory];
  final held = issues.where((each) => each.id == issue).firstOrNull;
  return held == null ? issue : '${held.repository} ${held.shortName}';
}

/// The planner's sentence [reason] as words that follow an agent's name.
String _waitsFor(String reason) {
  final words = reason.trim();
  if (words.isEmpty) return 'waits';
  return words.startsWith('Waits ') ? 'w${words.substring(1)}' : 'waits: $words';
}

/// Hands the window every start one machine's planner holds back, in all its projects, as the work of each was read
/// anyway: nothing is read for it.
class HeldStarts {
  /// Follows [plans] of [client] and tells [window] of the machine [machine] names, null while it is not listed.
  HeldStarts(this.window, this.client, this.plans, {required this.machine}) {
    plans.addListener(_tell);
    client.addListener(_tell);
    _tell();
  }

  /// The window.
  final BlockHost window;

  /// The machine's planner.
  final PlanningClient client;

  /// The machine's boards with the work of each project.
  final MachinePlans plans;

  /// The machine's id in the window.
  final String? Function() machine;

  /// What the window was handed last and for which machine, in one comparable list.
  (String, List<Object?>)? _told;

  void _tell() {
    final machine = this.machine();
    if (machine == null) return;
    final gone = switch (client) {
      PlanningReach(notReached: _?) => true,
      _ => false,
    };
    _hand(machine, [
      if (!gone)
        for (final board in plans.boards.sources)
          if (plans.workOf(board)?.value case ProjectWorkKnown(:final read))
            ...heldStartsOf(board.project, read, issueNamed: (issue) => _onBoard(board, issue)),
    ]);
  }

  void _hand(String machine, List<BlockHeldStart> starts) {
    final now = [for (final start in starts) ..._parts(start)];
    final before = _told;
    // The window knows of none until it is told of one.
    if (before == null ? starts.isEmpty : before.$1 == machine && listEquals(before.$2, now)) return;
    if (before != null && before.$1 != machine) window.holdStarts(before.$1, const []);
    _told = (machine, now);
    window.holdStarts(machine, starts);
  }

  static List<Object?> _parts(BlockHeldStart start) => [
    start.project,
    start.title,
    start.agent,
    start.callerKey,
    start.waitsFor,
    start.signInNeeded,
    start.refusal,
    start.detail,
    start.parameters.length,
    for (final MapEntry(:key, :value) in start.parameters.entries) ...[key, value],
  ];

  /// Takes back what the window was told, since nobody follows it any more.
  void dispose() {
    plans.removeListener(_tell);
    client.removeListener(_tell);
    if (_told case (final machine, _)) _hand(machine, const []);
  }
}

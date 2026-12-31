import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue, Story;

import '../../shared/hooks.dart';
import '../board_models.dart';
import '../../shared/reading.dart';
import '../planning_board.dart';
import '../../shared/ui/planning_menu.dart';
import '../../shared/ui/style.dart';

/// One planning action: what it is called, what it does, and why it cannot run now.
///
/// The window lists them in its own command menu and palette; the screen runs them from its own buttons.
class BoardAction {
  /// Takes everything a menu, a palette and a button need.
  const BoardAction({
    required this.id,
    required this.label,
    required this.run,
    this.unavailable,
    this.danger = false,
    this.wayOn,
    this.group,
  });

  /// Stable identifier.
  final String id;

  /// What it is called, in the words a person would search for.
  final String label;

  /// What it does.
  final VoidCallback run;

  /// Why it cannot be run now, or null when it can; an unavailable action is still listed.
  final String? unavailable;

  /// Whether it takes something away.
  final bool danger;

  /// Where the person goes to settle what holds it, offered only while it cannot run; never runs the action.
  final BoardWayOn? wayOn;

  /// The group a menu lists it in, as one entry that opens the group's actions beside it; null for an entry of its own.
  final String? group;

  /// Whether it can be run now.
  bool get available => unavailable == null;
}

/// A step that leads to what holds an unavailable action, such as the run that needs attention.
class BoardWayOn {
  /// Takes what it is called and what it does.
  const BoardWayOn({required this.label, required this.run});

  /// What it is called.
  final String label;

  /// What it does.
  final VoidCallback run;
}

/// Opens a planning destination on the provider that supplied it, keeping the page the screen shows.
BoardAction openPlanningAction(
  MachineBoards boards,
  PlanningHost host,
  ProjectBoard board,
  String story, {
  String? issue,
}) => BoardAction(
  id: 'planning.open/${boards.sourceOf(board)}/${board.project}/$story${issue == null ? '' : '/$issue'}',
  label: issue == null ? 'Open story $story' : 'Open issue $issue',
  unavailable: board.disposed ? 'The planning source is no longer watched.' : null,
  // What the page it was opened from keeps of its own stays with it, so the way back returns to them.
  run: () => host.go(host.place.to(project: board.project, source: boards.sourceOf(board), story: story, issue: issue)),
);

/// Moves an issue at once: previewed, then saved, or asked about first when the preview warns; against the board's
/// revision when the action was offered.
BoardAction movePlanningIssueAction(ProjectBoard board, String issue, String state, String to) =>
    _movePlanningIssueAction(board, issue, state, to, board.snapshot?.revision);

BoardAction _movePlanningIssueAction(
  ProjectBoard board,
  String issue,
  String shown,
  String to,
  String? revision, {
  String? source,
}) => BoardAction(
  id: 'planning.moveIssue/${source == null ? '' : '$source/'}${board.project}/$issue/$to',
  label: '$issue to $to',
  unavailable: board.disposed || !board.live
      ? 'The planning board is not live.'
      : board.waitsOnItsSave('issue $issue')
      ? 'Saving…'
      : null,
  // The state shown is the one the list was built with, so a move after a task moved the issue is refused.
  run: () => unawaited(board.moveIssue(issue, to, shown: shown, revision: revision)),
);

/// Sets a story's priority at once, saved as a move is; the story's current priority, and one below its open issues,
/// is listed but cannot be chosen.
BoardAction setPriorityAction(ProjectBoard board, Story story, String priority) => BoardAction(
  id: 'planning-priority ${story.id} $priority',
  label: 'Priority $priority',
  group: 'Priority',
  unavailable:
      board.priorityChoiceUnavailable(story.id, priority) ??
      ((board.pendingPriorities[story.id] ?? story.priority) == priority ? 'it is the story\'s priority' : null),
  run: () => unawaited(board.setPriority(story.id, priority)),
);

/// Has the planner read a story with its issues, or one issue, anew from the tracker, so a change made there by hand
/// shows without a read of the whole project.
BoardAction readAnewAction(ProjectBoard board, String id) => BoardAction(
  id: 'planning-read-anew $id',
  label: 'Read anew',
  unavailable: board.readAnewUnavailable(id),
  run: () => unawaited(board.readAnew(id)),
);

/// Sets an issue's priority at once; a priority above its story's raises the story, as the planner answers. The
/// issue's current priority is listed but cannot be chosen.
BoardAction setIssuePriorityAction(ProjectBoard board, Issue issue, String priority) => BoardAction(
  id: 'planning-issue-priority ${issue.id} $priority',
  label: 'Priority $priority',
  group: 'Priority',
  unavailable: board.issuePriorityUnavailable(issue, priority),
  run: () => unawaited(board.setIssuePriority(issue, priority)),
);

/// What an issue's row offers: Read anew, and its priority.
List<BoardAction> issueRowActions(ProjectBoard board, Issue issue) => [
  readAnewAction(board, issue.id),
  for (final priority in board.priorities) setIssuePriorityAction(board, issue, priority),
];

/// The menu of an issue's row, the same wherever the issue is listed: what [issueRowActions] offers of [board], read
/// when the menu opens and again when an entry is chosen.
Widget planningIssueMenu(ProjectBoard board, Issue issue) => BoardActionMenu(
  key: Key('planning-issue-menu ${issue.id}'),
  dense: true,
  tooltip: 'Change ${planningShown(issue.id, multiline: false)}',
  actions: issueRowActions(board, issue),
  current: () => issueRowActions(board, issue),
);

/// Every story, issue and move, so each is reachable without a pointer gesture.
List<BoardAction> planningActions(MachineBoards boards, PlanningHost host) => [
  for (final board in boards.sources) ...[
    for (final story in board.stories) ...[
      openPlanningAction(boards, host, board, story.id),
      planningWebAction(
        'Open story ${story.id} in browser',
        story.address,
        host.openLink,
        onError: board.reportActionProblem,
      ),
      for (final issue in story.issues) ...[
        openPlanningAction(boards, host, board, story.id, issue: issue.id),
        planningWebAction(
          'Open issue ${issue.id} in browser',
          issue.address,
          host.openLink,
          onError: board.reportActionProblem,
        ),
        for (final state in board.states.where((state) => board.issueMayEnter(issue, state)))
          _movePlanningIssueAction(
            board,
            issue.id,
            issue.state,
            state.name,
            board.snapshot?.revision,
            source: boards.sourceOf(board),
          ),
      ],
    ],
    // A wait outside the board, once however many issues wait on it.
    for (final wait in {
      for (final story in board.stories)
        for (final issue in story.issues)
          for (final wait in issue.waitsHolding) ?wait.referenceNamed: wait.link ?? '',
    }.entries)
      planningWebAction('Open ${wait.key} in browser', wait.value, host.openLink, onError: board.reportActionProblem),
    for (final issue in board.unlisted.take(planningUnlistedActions))
      planningWebAction(
        'Open ${issue.story ? 'story' : 'issue'} ${issue.id} in browser',
        issue.link,
        host.openLink,
        onError: board.reportActionProblem,
      ),
  ],
];

/// The most issues outside the project the actions name, one each: the tracker may hold thousands.
const planningUnlistedActions = 200;

/// A reported HTTPS address is the sole web destination offered for an item.
BoardAction planningWebAction(
  String label,
  String link,
  Future<void> Function(Uri) openLink, {
  void Function(Object)? onError,
}) {
  final address = Uri.tryParse(link);
  return BoardAction(
    id: 'planning.web/$link',
    label: label,
    unavailable: address == null || address.scheme != 'https' || address.host.isEmpty
        ? 'No HTTPS link was reported.'
        : null,
    run: () async {
      try {
        if (address != null) await openLink(address);
      } catch (error) {
        onError?.call(error);
      }
    },
  );
}

/// The actions one story offers, as one menu; what cannot run stays in it, grayed, with its reason. Actions of one
/// group are one entry, where the group's first action stands, that opens them beside it.
class BoardActionMenu extends StatelessWidget {
  /// Takes what to offer and what to say it is for.
  const BoardActionMenu({required this.actions, required this.tooltip, this.dense = false, this.current, super.key});

  /// What this story can do, runnable or not.
  final List<BoardAction> actions;

  /// The actions as they stand now, read when the menu opens and again when an entry is chosen.
  final List<BoardAction> Function()? current;

  static const _wayOn = ' way-on';

  /// The widest an entry's text stands; a longer one breaks into lines.
  static const _entryMost = 320.0;

  /// Whether the button takes only its icon's room, as in a folded column.
  final bool dense;

  /// What the button says it is for.
  final String tooltip;

  @override
  Widget build(BuildContext context) {
    if (actions.isEmpty) return const SizedBox.shrink();
    return PlanningMenu(
      // Each entry runs the action this menu holds when it is chosen, not the one it held when it opened.
      live: true,
      entries: _entries,
      builder: (_, toggle) => IconButton(
        tooltip: tooltip,
        icon: const Icon(Icons.more_vert, size: PlanningStyle.rowIcon),
        padding: dense ? EdgeInsets.zero : const EdgeInsets.all(8),
        style: dense
            ? IconButton.styleFrom(
                minimumSize: const Size.square(PlanningStyle.denseButton),
                fixedSize: const Size.square(PlanningStyle.denseButton),
                tapTargetSize: MaterialTapTargetSize.shrinkWrap,
              )
            : null,
        onPressed: toggle,
      ),
    );
  }

  /// Runs the entry [id] names as the actions stand when it is chosen.
  void _choose(String id) {
    for (final action in current?.call() ?? actions) {
      if (action.id == id && action.available) action.run();
      if ('${action.id}$_wayOn' == id && !action.available) action.wayOn?.run();
    }
  }

  List<Widget> _entries(BuildContext context) {
    final shown = current?.call() ?? actions;
    final grouped = <String, List<Widget>>{};
    for (final action in shown) {
      if (action.group case final group?) (grouped[group] ??= []).addAll(_items(context, action));
    }
    final entries = <Widget>[];
    for (final action in shown) {
      final group = action.group;
      if (group == null) {
        entries.addAll(_items(context, action));
      } else if (grouped.remove(group) case final members?) {
        // Taken out at the group's first action, so the group is listed once, where that action stands.
        entries.add(SubmenuButton(menuChildren: members, child: Text(group)));
      }
    }
    return entries;
  }

  static Widget _bounded(Widget entry) => ConstrainedBox(
    constraints: const BoxConstraints(maxWidth: _entryMost),
    child: entry,
  );

  List<Widget> _items(BuildContext context, BoardAction action) => [
    MenuItemButton(
      key: ValueKey<String>(action.id),
      onPressed: action.available ? () => _choose(action.id) : null,
      child: _bounded(
        Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              action.label,
              style: action.danger && action.available ? TextStyle(color: Theme.of(context).colorScheme.error) : null,
            ),
            if (!action.available)
              Text(
                'Unavailable: ${action.unavailable}',
                style: Theme.of(context).textTheme.bodySmall?.copyWith(color: Theme.of(context).disabledColor),
              ),
          ],
        ),
      ),
    ),
    if (action.wayOn case final wayOn? when !action.available)
      MenuItemButton(
        key: ValueKey<String>('${action.id}$_wayOn'),
        leadingIcon: const Icon(Icons.arrow_forward, size: PlanningStyle.rowIcon),
        onPressed: () => _choose('${action.id}$_wayOn'),
        child: _bounded(Text(wayOn.label)),
      ),
  ];
}

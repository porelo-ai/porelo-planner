/// A task's role as the work rules define it, with the words the screen says it in; an issue's sub-agents and a run's
/// tasks both name one.
library;

import 'dart:convert';

import 'package:porelo_contracts_planner/planner.dart' show TaskEndKind, TaskRole, TaskWorkspace;

import 'reading.dart';

Never _invalid(String reason) => throw FormatException(reason);

/// What a role's name holds none of: a control or separator character, and below a format character, which turns the
/// text's direction around it, joins, hides or marks it, such as U+202E, U+200B, U+2066 or U+FEFF.
final _unsound = RegExp(r'[\u0000-\u001F\u007F-\u009F\u2028\u2029]');

final _format = RegExp(r'\p{Cf}', unicode: true);

final _taskLabel = RegExp(r'^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$');

/// Runtime task and container labels are safe to pass to the window's task operations.
bool validTaskLabel(String value) => _taskLabel.hasMatch(value);

/// Porelo's fixed words for what a task may do: the actions at its place, the rights of its own endpoint and the one
/// judgment, `reject`.
const planningRights = ['push', 'reply', 'openThreads', 'resolveThreads', 'start', 'stop', 'done', 'report', 'reject'];

/// The one right that is a judgment of the work rather than an act.
const planningJudgment = 'reject';

const _endKinds = {
  TaskEndKind.pushesWork,
  TaskEndKind.reportsFindings,
  TaskEndKind.givesPoints,
  TaskEndKind.handsBackResult,
};

const _workspaces = {
  TaskWorkspace.own,
  TaskWorkspace.foreign,
  TaskWorkspace.readOnly,
  TaskWorkspace.allRepositories,
  TaskWorkspace.none,
};

/// What the screen asks of a role of the project's tasks. The screen knows no role by its name; what it decides, it
/// decides by the end kind and the rights.
extension TaskRoleView on TaskRole {
  /// Whether its task pushes work, as a building task does.
  bool get pushesWork => endKind == TaskEndKind.pushesWork;

  /// Whether its task hands back a result file instead of pushing.
  bool get handsBackResult => endKind == TaskEndKind.handsBackResult;

  /// Whether its task reads work and ends by what it found or the points it gave, delivering only its answer.
  bool get readsWork => endKind == TaskEndKind.reportsFindings || endKind == TaskEndKind.givesPoints;

  /// Whether [other] is this role in every member.
  bool same(TaskRole? other) => other != null && jsonEncode(other) == jsonEncode(this);

  /// Refuses a role the screen cannot say or whose parts contradict each other.
  void check() {
    // Shown as given, so one line of at most 64 code points that reorders nothing around it.
    if (name.isEmpty || name.runes.length > 64 || _unsound.hasMatch(name) || _format.hasMatch(name)) {
      _invalid('The task role has an invalid name.');
    }
    if (!_endKinds.contains(endKind)) _invalid('The task role has an invalid end kind.');
    if (!_workspaces.contains(workspace)) _invalid('The task role has an invalid workspace.');
    // A task at another task's work reads it with that task's checkout and never runs the project's services there.
    if (workspace == TaskWorkspace.foreign && projectServices) {
      _invalid("A role at another task's work has no project services.");
    }
    checkRights(rights);
  }

  /// Whether the screen can say the role, as [check] reads it.
  bool get readable {
    try {
      check();
      return true;
    } on FormatException {
      return false;
    }
  }
}

/// Refuses [rights] that name one twice or one Porelo does not know.
void checkRights(List<String> rights) {
  if (rights.toSet().length != rights.length) _invalid('The work answer repeats a name.');
  if (!rights.every(planningRights.contains)) _invalid('The work answer names a right Porelo does not know.');
}

/// A role by its name, with how its task ends, its workspace, its rights apart from the judgment, what it reads
/// besides and whether it has the project's services. [readLanded] names the tasks whose work a started task reads
/// besides; null for an offer, which says only whether its role reads any.
String planningRoleText(TaskRole? role, {List<String>? readLanded}) {
  if (role == null || !role.readable) return 'role not reported';
  final rights = [
    for (final right in role.rights)
      if (right != planningJudgment) right,
  ];
  // A task is named only by a label Porelo gives; any other text served as one is not shown.
  final reads = readLanded
      ?.map((task) => validTaskLabel(task) ? task : 'a task the screen cannot name')
      .toSet()
      .join(', ');
  return [
    'role ${planningShown(role.name, multiline: false)}',
    switch (role.endKind) {
      TaskEndKind.pushesWork => 'pushes work',
      TaskEndKind.reportsFindings => 'reports findings',
      TaskEndKind.givesPoints => 'gives points',
      _ => 'hands back a result',
    },
    switch (role.workspace) {
      TaskWorkspace.own => 'in its own work',
      TaskWorkspace.foreign => "in another task's work",
      TaskWorkspace.readOnly => 'reads one repository',
      TaskWorkspace.allRepositories => 'reads every repository',
      _ => 'no workspace',
    },
    rights.isEmpty ? 'holds no right' : 'rights: ${rights.join(', ')}',
    if (role.rights.contains(planningJudgment)) 'judgment: $planningJudgment',
    if (reads == null && role.readLanded)
      'also reads the work of the tasks whose build it reads'
    else if (reads != null && reads.isNotEmpty)
      'also reads the work of $reads',
    role.projectServices ? "with the project's services" : "without the project's services",
  ].join(' · ');
}

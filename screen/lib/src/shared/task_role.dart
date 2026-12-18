/// A task's role as the work rules define it, with the words the screen says it in; an issue's sub-agents and a run's
/// tasks both name one.
library;

import 'package:flutter/foundation.dart' show immutable, listEquals;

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

/// How a task of a role ends, from the planner's fixed list.
enum PlanningEndKind {
  /// It pushes work.
  pushesWork('PUSHES_WORK'),

  /// It reports findings.
  reportsFindings('REPORTS_FINDINGS'),

  /// It gives points at a place.
  givesPoints('GIVES_POINTS'),

  /// It hands back a result.
  handsBackResult('HANDS_BACK_RESULT');

  const PlanningEndKind(this.wire);

  /// The planner's word for it.
  final String wire;
}

const _workspaces = {'own', 'foreign', 'readOnly', 'allRepositories', 'none'};

/// A role of the project's tasks, as its work rules define it: its name, how its task ends and the parts of a start.
/// The screen knows no role by its name; what it decides, it decides by the end kind and the rights.
@immutable
class PlanningTaskRole {
  /// A role named [name].
  const PlanningTaskRole({
    required this.name,
    required this.endKind,
    required this.workspace,
    required this.readLanded,
    required this.projectServices,
    required this.rights,
  });

  /// Reads the planner's role, refusing anything but its exact shape.
  factory PlanningTaskRole.fromJson(Object? value) {
    const keys = {'name', 'endKind', 'workspace', 'readLanded', 'projectServices', 'rights'};
    if (value is! Map<String, dynamic> || value.length != keys.length || !value.keys.every(keys.contains)) {
      _invalid('The task role is not a role.');
    }
    final name = value['name'];
    // Shown as given, so one line of at most 64 code points that reorders nothing around it.
    if (name is! String ||
        name.isEmpty ||
        name.runes.length > 64 ||
        _unsound.hasMatch(name) ||
        _format.hasMatch(name)) {
      _invalid('The task role has an invalid name.');
    }
    final endKind = PlanningEndKind.values.where((kind) => kind.wire == value['endKind']).firstOrNull;
    if (endKind == null) _invalid('The task role has an invalid end kind.');
    final workspace = value['workspace'];
    if (workspace is! String || !_workspaces.contains(workspace)) _invalid('The task role has an invalid workspace.');
    if (value['readLanded'] is! bool || value['projectServices'] is! bool) _invalid('The task role is not a role.');
    // A task at another task's work reads it with that task's checkout and never runs the project's services there.
    if (workspace == 'foreign' && value['projectServices'] == true) {
      _invalid("A role at another task's work has no project services.");
    }
    return PlanningTaskRole(
      name: name,
      endKind: endKind,
      workspace: workspace,
      readLanded: value['readLanded'] as bool,
      projectServices: value['projectServices'] as bool,
      rights: readRights(value['rights']),
    );
  }

  /// Reads a role where one that cannot be read is shown as not reported; null then.
  static PlanningTaskRole? read(Object? value) {
    try {
      return PlanningTaskRole.fromJson(value);
    } on FormatException {
      return null;
    }
  }

  /// The role's name in the project's work rules.
  final String name;

  /// How a task of the role ends.
  final PlanningEndKind endKind;

  /// The kind of its workspace in Porelo's words: `own`, `foreign`, `readOnly`, `allRepositories` or `none`.
  final String workspace;

  /// Whether a task of the role also reads the forwarded work of the tasks whose build it reads.
  final bool readLanded;

  /// Whether a task of the role has the project's services.
  final bool projectServices;

  /// Its actions and judgments, in Porelo's words.
  final List<String> rights;

  /// Whether its task pushes work, as a building task does.
  bool get pushesWork => endKind == PlanningEndKind.pushesWork;

  /// Whether its task hands back a result file instead of pushing.
  bool get handsBackResult => endKind == PlanningEndKind.handsBackResult;

  /// Whether its task reads work and ends by what it found or the points it gave, delivering only its answer.
  bool get readsWork => endKind == PlanningEndKind.reportsFindings || endKind == PlanningEndKind.givesPoints;

  /// The planner's role object.
  Map<String, dynamic> toJson() => {
    'name': name,
    'endKind': endKind.wire,
    'workspace': workspace,
    'readLanded': readLanded,
    'projectServices': projectServices,
    'rights': rights,
  };

  @override
  bool operator ==(Object other) =>
      other is PlanningTaskRole &&
      other.name == name &&
      other.endKind == endKind &&
      other.workspace == workspace &&
      other.readLanded == readLanded &&
      other.projectServices == projectServices &&
      listEquals(other.rights, rights);

  @override
  int get hashCode => Object.hash(name, endKind, workspace, readLanded, projectServices, Object.hashAll(rights));
}

/// The rights [value] names, refused when it names an unknown one or one twice.
List<String> readRights(Object? value) {
  if (value is! List || value.any((right) => right is! String)) {
    _invalid('The work answer has an invalid list of names.');
  }
  final rights = List<String>.unmodifiable(value);
  if (rights.toSet().length != rights.length) _invalid('The work answer repeats a name.');
  if (!rights.every(planningRights.contains)) _invalid('The work answer names a right Porelo does not know.');
  return rights;
}

/// A role by its name, with how its task ends, its workspace, its rights apart from the judgment, what it reads
/// besides and whether it has the project's services. [readLanded] names the tasks whose work a started task reads
/// besides; null for an offer, which says only whether its role reads any.
String planningRoleText(PlanningTaskRole? role, {List<String>? readLanded}) {
  if (role == null) return 'role not reported';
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
      PlanningEndKind.pushesWork => 'pushes work',
      PlanningEndKind.reportsFindings => 'reports findings',
      PlanningEndKind.givesPoints => 'gives points',
      PlanningEndKind.handsBackResult => 'hands back a result',
    },
    switch (role.workspace) {
      'own' => 'in its own work',
      'foreign' => "in another task's work",
      'readOnly' => 'reads one repository',
      'allRepositories' => 'reads every repository',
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

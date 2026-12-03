/// Porelo's rule for a task name, for the names the block chooses itself; Start stays the authority.
library;

/// The longest a task's container name may be, prefix included.
const longestContainerName = 64;

final _taskName = RegExp(r'^[a-z0-9]([a-z0-9-]*[a-z0-9])?$');

/// The names Porelo keeps for itself.
const reservedTaskNames = {'people', 'person', 'review'};

/// Why [name] cannot be a task's in [project], or null when it can.
String? taskNameProblem(String name, {required String project}) {
  if (!_taskName.hasMatch(name)) {
    return 'A name holds only lowercase letters, digits and "-", and starts and ends with a letter or a digit.';
  }
  if (RegExp(r'^[0-9]+$').hasMatch(name)) return 'A name cannot be only digits.';
  if (reservedTaskNames.contains(name)) return 'Porelo keeps the name "$name" for itself.';
  final container = project == 'porelo' ? 'porelo_$name' : 'porelo-${project}_$name';
  if (container.length > longestContainerName) {
    return 'That name is too long for this project: "$container" is ${container.length} characters, and at most '
        '$longestContainerName fit.';
  }
  return null;
}

/// Takes one event of a project's stream, whose [origin] is the one connection it came on; false when it does not
/// follow what came before on that connection, so the stream is opened again.
typedef PlannerEvent = bool Function(Object origin, String project, String data);

/// The planner's one stream of a project's events, shared: who reads it passes on the events that are not its own.
class PlannerEvents {
  final _takers = <String, PlannerEvent>{};
  final _filesHeard = <void Function(String project)>[];

  /// Calls [hear] whenever a project's workflow was told: with each whole board, and with a change that names it
  /// again, as the planner sends one when the project's files changed. What is read of these files beside the stream
  /// may be other now.
  void whenFilesTold(void Function(String project) hear) => _filesHeard.add(hear);

  /// Says that [project]'s workflow was told.
  void filesTold(String project) {
    for (final hear in _filesHeard) {
      hear(project);
    }
  }

  /// Gives every event named [name] to [take].
  void take(String name, PlannerEvent take) => _takers[name] = take;

  /// Passes on the event [name], which came on [origin]; true where nobody takes it.
  bool tell(Object origin, String project, String name, String data) =>
      _takers[name]?.call(origin, project, data) ?? true;
}

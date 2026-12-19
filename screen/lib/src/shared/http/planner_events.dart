/// Takes one event of a project's stream, whose [origin] is the one connection it came on; false when it does not
/// follow what came before on that connection, so the stream is opened again.
typedef PlannerEvent = bool Function(Object origin, String project, String data);

/// The planner's one stream of a project's events, shared: who reads it passes on the events that are not its own.
class PlannerEvents {
  final _takers = <String, PlannerEvent>{};

  /// Gives every event named [name] to [take].
  void take(String name, PlannerEvent take) => _takers[name] = take;

  /// Passes on the event [name], which came on [origin]; true where nobody takes it.
  bool tell(Object origin, String project, String name, String data) =>
      _takers[name]?.call(origin, project, data) ?? true;
}

/// The planning service refused a call, with its own name for the refusal and what it sent with it.
///
/// A refusal is an answer, not a fault: `ItemChanged`, `NotYetBuilt` or a refused move each reach the screen
/// with their name intact, so the screen can say what the service said.
class PlanningRefusal implements Exception {
  /// Takes the refusal's short name, such as `ItemChanged`, and its parameters as sent.
  const PlanningRefusal(this.name, [this.parameters = const {}, this.description = '', this.notOffered = false]);

  /// The name of a key's refusal that stays the same however often the key is asked for.
  static const neverCertified = 'NeverCertified';

  /// The refusal's short name, such as `ItemChanged` or `NotYetBuilt`.
  final String name;

  /// Whatever the service sent with it.
  final Map<String, dynamic> parameters;

  /// The service's own full wording of the refusal, empty when it gave none.
  final String description;

  /// Whether the service says it has no such call at all, the signal to leave that one feature out.
  final bool notOffered;

  /// Whether the planner refused a plan because this computer lacks the Matrix homeserver.
  bool get plansNeedHomeserver => name == 'PlansNeedHomeserver';

  @override
  String toString() => description.isNotEmpty
      ? description
      : parameters.isEmpty
      ? name
      : '$name $parameters';
}

/// The planning service does not offer what was asked: an older service, or one without planning.
class PlanningUnsupported implements Exception {
  /// Takes the service's words for what it lacks.
  const PlanningUnsupported(this.words);

  /// What the service lacks, in words.
  final String words;

  @override
  String toString() => words;
}

/// Whether [error] says the provider does not offer the call at all.
bool planningUnsupported(Object error) => error is PlanningUnsupported || error is PlanningRefusal && error.notOffered;

/// Whether [error] is the provider's refusal named [name].
bool planningRefused(Object error, String name) => error is PlanningRefusal && error.name == name;

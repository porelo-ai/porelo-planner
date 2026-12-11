/// The minutes finished issues of each size took, as the planner's view `durations` answers them, for the plan's
/// marks on running issues that passed their size's 80th percentile.
library;

/// The question the planner's model answers the durations by: each row's repository (null for the project's own
/// row), its size and its 80th percentile in minutes, only rows with figures.
const planDurationsQuery = "SELECT repository, size, p80 FROM durations WHERE source <> 'none'";

/// The 80th percentiles by repository and size, and the project's own by size.
class PlanDurations {
  /// Reads the rows of [planDurationsQuery]; a row of another shape refuses them all with a [FormatException].
  PlanDurations.fromRows(List<List<Object?>> rows) {
    for (final row in rows) {
      if (row.length != 3) throw FormatException('a durations row has ${row.length} cells, not 3');
      final [repository, size, minutes] = row;
      if (repository is! String? || size is! String || minutes is! num) {
        throw const FormatException('a durations row is not repository, size and minutes');
      }
      _p80[(repository, size)] = Duration(minutes: minutes.round());
    }
  }

  final Map<(String?, String), Duration> _p80 = {};

  /// The 80th percentile of [size] in [repository], else the project's; null where the planner measured none.
  Duration? p80(String repository, String size) => _p80[(repository, size)] ?? _p80[(null, size)];
}

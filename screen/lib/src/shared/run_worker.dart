import 'package:porelo_contracts_planner/planner.dart' show PlanOffer, PlanWorker;

/// What the screen asks of the worker a rule offers.
extension PlanWorkerView on PlanWorker {
  /// Every agent the rule offers with its model, in the rule's order, the proposed first; empty where it names none.
  List<PlanOffer> get offers => [
    for (final offer in offered ?? const <PlanOffer>[])
      if (offer.agent.isNotEmpty && offer.model.isNotEmpty) offer,
  ];
}

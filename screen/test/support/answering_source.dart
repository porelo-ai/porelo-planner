import 'package:porelo_contracts_planner/planner.dart' show StoryWorkOrder, StoryWorkRequest;
import 'package:porelo_planning/planning_fake.dart';

import 'read_work.dart';

/// What the planner answers of a start that waits for the person's key.
Map<String, dynamic> waitsForKey(String offer, int index) => {'state': 'waiting', 'waitsOn': 'noCertifiedKey'};

/// A mock planner that answers the start of each offer of an order as [answer] says, with no task started.
class AnsweringSource extends MockPlanningSource {
  /// Answers every start as waiting for the person's key, unless [answer] is given.
  AnsweringSource({Map<String, dynamic> Function(String offer, int index)? answer}) : answer = answer ?? waitsForKey;

  /// The members of one start's answer besides its offer and key, by the offer and its place in the order.
  final Map<String, dynamic> Function(String offer, int index) answer;

  @override
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request) async {
    final proposal = await proposeStoryWork(request.project, request.story, request.to, issues: request.issues);
    final order = work.call('StartStoryWork', request.toJson());
    final offers = [for (final task in (order['tasks'] as List).cast<Map<String, dynamic>>()) task['offer'] as String];
    return readOrder(
      {
        ...order,
        'starts': [
          for (final (index, offer) in offers.indexed) {'offer': offer, 'key': offer, ...answer(offer, index)},
        ],
      },
      request: request,
      proposal: proposal,
    );
  }
}

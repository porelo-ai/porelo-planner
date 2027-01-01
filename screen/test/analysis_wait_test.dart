import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_planning/src/plans/analysis_source.dart';
import 'package:porelo_planning/src/shared/client.dart';

import 'support/http_planner.dart';

/// The planner's own answer for an analysis of one agent.
final _analysis = jsonDecode(File('test/served/analysis/running.json').readAsStringSync()) as Map<String, dynamic>;

void main() {
  setUp(() => HttpOverrides.global = null);

  final calls = <String, Future<void> Function(AnalysisSource source, String id)>{
    'start': (source, id) => source.startAnalysis('demo', id),
    'again': (source, id) => source.analyzeAgain('demo', id),
    'extend': (source, id) => source.extendAnalysis('demo', id, hours: 1, tokensPerIssue: 1000000),
  };
  for (final MapEntry(key: verb, value: call) in calls.entries) {
    group('the call $verb, answered after any other write is given up,', () {
      late HttpPlanner planner;
      late AnalysisSource source;
      final id = _analysis['analysis'] as String;

      setUp(() async {
        final (started, sources) = await startedSources(
          timeout: const Duration(seconds: 20),
          writeTimeout: const Duration(milliseconds: 300),
        );
        planner = started;
        source = sources.planner.analyses;
        planner.routes['GET /projects/demo/analyses/$id'] = () => HttpReply(200, jsonEncode(_analysis));
      });

      void answers(HttpReply reply) =>
          planner.routes['POST /projects/demo/analyses/$id/$verb'] = () =>
              Future.delayed(const Duration(milliseconds: 900), () => reply);

      // Harm: the person is told that a start failed whose agents go on and use tokens.
      test('is no error', () async {
        answers(HttpReply(200, jsonEncode({'analysis': id, 'agents': _analysis['agents']})));

        await call(source, id);
      });

      // Harm: an agent cannot be started, and the person never learns why.
      test('still tells why an agent could not be started', () async {
        answers(HttpReply.problem('AnalysisRefused', {'code': 'STARTED'}, 'The image is missing.', 409));

        await expectLater(
          call(source, id),
          throwsA(isA<PlanningRefusal>().having((error) => error.description, 'the reason', 'The image is missing.')),
        );
      });
    });
  }
}

import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Analysis, AnalysisState, TaskRefusal;
import 'package:porelo_planning/src/fake/key_certifier.dart';
import 'package:porelo_planning/src/plans/analysis_source.dart';
import 'package:porelo_planning/src/plans/analysis_view.dart';
import 'package:porelo_planning/src/shared/hooks.dart';

import 'support/analysis_support.dart';
import 'support/http_planner.dart';

/// The planner's own answers for one analysis: while it ran, and once a change of its draft's stories ended it.
String _served(String name) => File('test/served/analysis/$name.json').readAsStringSync().trim();

/// One event `analysis` as the planner sends it.
List<int> _event(String name) => utf8.encode('event:analysis\ndata:${_served(name)}\n\n');

class _Board implements AnalysisBoard {
  @override
  String? storyTitle(String story) => 'Story $story';

  @override
  List<String> issuesOf(String story) => const ['AA1', 'AA2'];

  @override
  String storyName(String story) => story;

  @override
  String? issueTitle(String issue) => 'Issue $issue';

  @override
  bool inAnalysis(String issue) => false;

  @override
  String refusedStartWords(TaskRefusal refusal) => 'The words of ${refusal.name}.';
}

/// A window that offers consoles and chats, so each button they carry can stand.
class _Window extends Fake implements PlanningConsole, PlanningConversation {
  @override
  bool get canShowConsole => true;

  @override
  void closeConsole({required String provider, required String project, required String task}) {}
}

void main() {
  // Harm: the page of an analysis a change of its draft's stories ended goes on showing it as running, so the person
  // answers, releases keys for and waits on agents that are gone.
  testWidgets('an analysis the planner ends is shown as Ended with nothing left to press on it', (tester) async {
    tester.view.physicalSize = const Size(1280, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    HttpOverrides.global = null;
    final (planner, sources) = (await tester.runAsync(startedSources))!;
    final events = StreamController<List<int>>();
    planner.routes['GET /projects/demo/events'] = () => HttpReply.raw(
      200,
      [...boardEvent('r1'), ..._event('running')],
      headers: {'content-type': 'text/event-stream'},
      more: events.stream,
    );
    var now = 'running';
    final id = (jsonDecode(_served(now)) as Map<String, dynamic>)['analysis'] as String;
    planner.routes['GET /projects/demo/analyses/$id'] = () => HttpReply(200, _served(now));
    final source = sources.planner.analyses;
    // Followed outside the test's own clock, as the planner's answers come.
    final following = (await tester.runAsync(() async => sources.tracker.watchStories('demo').listen((_) {})))!;
    addTearDown(
      () => tester.runAsync(() async {
        await following.cancel();
        sources.close();
        await planner.stop();
      }),
    );

    Future<void> until(bool Function() done, String what) async {
      for (var wait = 0; wait < 100 && !done(); wait++) {
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 10)));
        await tester.pump();
      }
      expect(done(), isTrue, reason: what);
    }

    Future<void> press(String key) async {
      await tester.ensureVisible(find.byKey(Key(key)));
      await tester.tap(find.byKey(Key(key)));
      await tester.pump();
    }

    List<String> buttons() => [
      for (final each in tester.widgetList<ButtonStyleButton>(find.bySubtype<ButtonStyleButton>()))
        tester.widget<Text>(find.descendant(of: find.byWidget(each), matching: find.byType(Text)).first).data!,
    ];

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: AnalysisView(
              source: source,
              project: 'demo',
              analysis: id,
              board: _Board(),
              machine: 'here',
              provider: 'planner',
              window: _Window(),
              certifier: FakeKeyCertifier(),
            ),
          ),
        ),
      ),
    );
    await until(() => find.text('Analysis running').evaluate().isNotEmpty, 'the running analysis is shown');
    await press('analysis-group AA1');
    await press('analysis-point-reject alpha/i1');
    expect(
      buttons(),
      containsAll(['Analyze again', 'Open chat', 'Accept analysis', 'Accept all', 'Accept', 'Discuss in console']),
      reason: 'offered while it runs',
    );

    // The stream has told the analysis as running, so what comes next on it is the end alone.
    await until(() => source.open.of('demo').isNotEmpty, 'the stream tells the running analysis');

    // The planner's end: its event and, from then on, its read.
    now = 'ended';
    events.add(_event('ended'));
    final state = find.descendant(of: find.byKey(const Key('analysis-state')), matching: find.text('Ended'));
    await until(() => state.evaluate().isNotEmpty, 'the page says it ended');

    expect(buttons(), ['Collapse all'], reason: 'the points: only the fold');
    expect(find.byType(TextField), findsNothing, reason: 'the reason begun is gone');
    await press('analysis-tab-questions');
    expect(buttons(), ['Back'], reason: 'the question: only the way through its block');
    expect(tester.widget<TextField>(find.byType(TextField)).enabled, isFalse);
    expect(
      tester.widget<InkWell>(find.byKey(const Key('analysis-question-choice alpha/q1 yes'))).onTap,
      isNull,
      reason: 'no choice is taken',
    );
    expect(find.byKey(const Key('analysis-question-bullet submit')), findsNothing);
    await press('analysis-tab-agents');
    await press('analysis-agent alpha');
    expect(buttons(), isEmpty, reason: 'the agents');

    // A page opened after the end reads it.
    final read = await tester.runAsync(() => source.readAnalysis('demo', id));
    expect(read!.stories, ['ST1']);
  });

  // Harm: an end the planner refuses since the analysis moved on leaves the page offering the same press again.
  testWidgets('an end the planner refuses is said and the analysis is read anew', (tester) async {
    tester.view.physicalSize = const Size(1280, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    HttpOverrides.global = null;
    final (planner, sources) = (await tester.runAsync(startedSources))!;
    final running = {...jsonDecode(_served('running')) as Map<String, dynamic>, 'endable': true};
    final id = running['analysis'] as String;
    var now = jsonEncode(running);
    planner.routes['GET /projects/demo/analyses/$id'] = () => HttpReply(200, now);
    planner.routes['POST /projects/demo/analyses/$id/end'] = () {
      now = _served('ended');
      return HttpReply.problem('AnalysisRefused', {'code': 'NOT_ENDABLE'}, 'It cannot be ended now.', 409);
    };
    addTearDown(
      () => tester.runAsync(() async {
        sources.close();
        await planner.stop();
      }),
    );
    Future<void> until(Finder shown) async {
      for (var wait = 0; wait < 100 && shown.evaluate().isEmpty; wait++) {
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 10)));
        await tester.pump();
      }
      expect(shown, findsOneWidget);
    }

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: AnalysisView(
              source: sources.planner.analyses,
              project: 'demo',
              analysis: id,
              board: _Board(),
              machine: 'here',
              provider: 'planner',
              window: _Window(),
              certifier: FakeKeyCertifier(),
            ),
          ),
        ),
      ),
    );
    await until(find.byKey(const Key('analysis-end')));
    await tester.tap(find.byKey(const Key('analysis-end')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('analysis-end-confirm')));
    await tester.pump();

    await until(find.text('It cannot be ended now.'));
    await until(find.descendant(of: find.byKey(const Key('analysis-state')), matching: find.text('Ended')));
    expect(find.byKey(const Key('analysis-end')), findsNothing);
  });

  // Harm: the page's own read, asked while the analysis ran and answered after its end was told, puts it back to
  // running; nothing tells an ended analysis again, so the page would keep it so.
  testWidgets('a read answered after the end was told leaves the analysis ended', (tester) async {
    HttpOverrides.global = null;
    await tester.runAsync(() async {
      final (planner, sources) = await startedSources();
      final events = StreamController<List<int>>();
      planner.routes['GET /projects/demo/events'] = () => HttpReply.raw(
        200,
        [...boardEvent('r1'), ..._event('running')],
        headers: {'content-type': 'text/event-stream'},
        more: events.stream,
      );
      final id = (jsonDecode(_served('running')) as Map<String, dynamic>)['analysis'] as String;
      final asked = Completer<void>();
      final answer = Completer<HttpReply>();
      planner.routes['GET /projects/demo/analyses/$id'] = () {
        asked.complete();
        return answer.future;
      };
      final source = sources.planner.analyses;
      final live = source.watchAnalysis('demo', id);
      Future<void> told(String state) {
        final done = Completer<void>();
        void look() {
          if (live.value?.state == state && !done.isCompleted) done.complete();
        }

        live.addListener(look);
        look();
        return done.future.timeout(const Duration(seconds: 20));
      }

      final following = sources.tracker.watchStories('demo').listen((_) {});
      await told(AnalysisState.running);

      final read = source.readAnalysis('demo', id);
      await asked.future;
      events.add(_event('ended'));
      await told(AnalysisState.ended);
      answer.complete(HttpReply(200, _served('running')));
      await read;

      expect(live.value!.state, AnalysisState.ended);
      expect(source.open.of('demo'), isEmpty);
      await following.cancel();
      sources.close();
      await planner.stop();
    });
  });

  // Harm: the end of an analysis another window accepted while the stream was lost is never told, so its page goes on
  // showing it as running.
  test('an analysis the list of projects names no longer is read once more, so its page says how it ended', () async {
    HttpOverrides.global = null;
    final (planner, sources) = await startedSources();
    addTearDown(() async {
      sources.close();
      await planner.stop();
    });
    var now = 'running';
    final id = (jsonDecode(_served(now)) as Map<String, dynamic>)['analysis'] as String;
    planner.routes['GET /projects/demo/analyses/$id'] = () => HttpReply(200, _served(now));
    final source = sources.planner.analyses;
    await source.readAnalysis('demo', id);
    final live = source.watchAnalysis('demo', id);
    expect(source.open.of('demo').single.analysis, id);

    now = 'ended';
    final ended = Completer<void>();
    live.addListener(ended.complete);
    await source.listing(() async => rowsWith('demo', const []));

    expect(source.open.of('demo'), isEmpty);
    await ended.future.timeout(const Duration(seconds: 20));
    expect(live.value!.state, AnalysisState.ended);
  });

  group('of two answers the later one stands:', () {
    late AnalysisSource source;
    late ValueListenable<Analysis?> live;
    late String id;
    late List<Completer<HttpReply>> answers;

    setUp(() async {
      HttpOverrides.global = null;
      final (planner, sources) = await startedSources();
      addTearDown(() async {
        sources.close();
        await planner.stop();
      });
      id = (jsonDecode(_served('running')) as Map<String, dynamic>)['analysis'] as String;
      answers = [];
      planner.routes['GET /projects/demo/analyses/$id'] = () => (answers..add(Completer())).last.future;
      source = sources.planner.analyses;
      live = source.watchAnalysis('demo', id);
    });

    Future<void> asked(int count) async {
      for (var wait = 0; answers.length < count; wait++) {
        if (wait == 400) fail('read ${answers.length} times, not $count times, within 10 s');
        await Future<void>.delayed(const Duration(milliseconds: 25));
      }
    }

    void answer(int at, String state) => answers[at].complete(HttpReply(200, _served(state)));

    Future<void> list() => (source as HttpAnalysisSource).listing(() async => rowsWith('demo', const []));

    Future<void> running() async {
      final read = source.readAnalysis('demo', id);
      await asked(1);
      answer(0, 'running');
      await read;
      expect(source.open.of('demo'), hasLength(1));
    }

    // Harm: an ended analysis comes back to the menu, and the person opens one that is over.
    test('a read asked for before the list that names it no longer', () async {
      await running();
      final old = source.readAnalysis('demo', id);
      await asked(2);
      await list();
      await asked(3);
      answer(1, 'running');
      await old;
      expect(source.open.of('demo'), isEmpty);
    });

    // Harm: the same.
    test('a read asked for before another one', () async {
      await running();
      final old = source.readAnalysis('demo', id);
      await asked(2);
      final later = source.readAnalysis('demo', id);
      await asked(3);
      answer(2, 'ended');
      await later;
      answer(1, 'running');
      await old;
      expect(live.value!.state, AnalysisState.ended);
      expect(source.open.of('demo'), isEmpty);
    });

    // Harm: the page shows an ended analysis as running until it is opened anew.
    test('the end of one the list names no longer is read again where that read failed', () async {
      await running();
      await list();
      await asked(2);
      answers[1].complete(HttpReply(500, '{}'));
      // The failure reaches the source some turns later; each list asks again until a read succeeds.
      for (var wait = 0; answers.length < 3 && wait < 200; wait++) {
        await Future<void>.delayed(const Duration(milliseconds: 25));
        await list();
      }
      expect(answers, hasLength(3));
      answer(2, 'ended');
      for (var wait = 0; live.value!.state != AnalysisState.ended && wait < 200; wait++) {
        await Future<void>.delayed(const Duration(milliseconds: 25));
      }
      expect(live.value!.state, AnalysisState.ended);
    });
  });
}

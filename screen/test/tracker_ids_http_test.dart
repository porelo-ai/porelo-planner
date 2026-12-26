import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

import 'support/http_planner.dart';
import 'support/served_story_work.dart';
import 'support/whole_answers.dart';

/// The sort key a tracker with keys gives: its number filled up.
Map<String, dynamic> _named(String id, [String? shortName]) => {
  'id': id,
  'sortKey': 'NOMBA-${id.split('-').last.padLeft(10, '0')}',
  'shortName': shortName ?? id,
};

Map<String, dynamic> _issue(String id) => {
  ..._named(id),
  'repository': 'alpha',
  'title': 'Issue $id',
  'state': 'Backlog',
};

void main() {
  // Harm: a board of a tracker with keys is refused as unreadable, so the person sees nothing of their project.
  test('a board, a story and an issue with ids of a tracker with keys are read from the planner', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    planner.routes['GET /projects/demo/stories/NOMBA-123456'] = () => HttpReply(200, {
      'revision': 'r1',
      'story': wholeStoryDetail({..._named('NOMBA-123456'), 'title': 'A story', 'state': 'Backlog'}),
    });
    planner.routes['GET /projects/demo/issues/NOMBA-98'] = () => HttpReply(200, {
      'revision': 'r1',
      'issue': wholeIssueDetail({..._issue('NOMBA-98'), 'version': servedVersion}),
    });
    expect((await source.tracker.getStory('demo', 'NOMBA-123456')).story.id, 'NOMBA-123456');
    expect((await source.tracker.getIssue('demo', 'NOMBA-98')).issue.repository, 'alpha');

    final read = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(
      boardEvent(
        'r1',
        more: {
          'unlisted': [
            {
              'version': servedVersion,
              'id': 'NOMBA-5',
              'repository': 'porelo-project',
              'title': 'Made by hand',
              'kind': 'issue',
              'link': 'https://example.org/browse/NOMBA-5',
            },
          ],
        },
      ),
    );
    expect((await read).unlisted.single.id, 'NOMBA-5', reason: 'an id that names no repository');
  });

  // Harm: an analysis of a project of a tracker with keys is refused as unreadable, so its points are never answered.
  test('an analysis with ids of a tracker with keys is read from the planner', () async {
    final (planner, source) = await startedSources();
    final text = File('test/served/analysis/running.json')
        .readAsStringSync()
        .replaceAll('ST1', 'NOMBA-502')
        .replaceAll('AA1', 'NOMBA-99')
        .replaceAll('AA2', 'NOMBA-98');
    final served = jsonDecode(text) as Map<String, dynamic>;
    planner.routes['GET /projects/demo/analyses/${served['analysis']}'] = () => HttpReply(200, served);
    final read = await source.planner.analyses.readAnalysis('demo', served['analysis'] as String);
    expect(read.stories, ['NOMBA-502']);
  });
}

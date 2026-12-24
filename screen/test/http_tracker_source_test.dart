import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_contracts_planner/planner.dart' show CorrectionRequest, IssueWorker, Move, Tracker, TrackerKind;
import 'package:porelo_planning/src/plans.dart';
import 'package:porelo_planning/src/board.dart';

import 'support/http_sources.dart';

import 'support/served_story_work.dart';
import 'support/http_planner.dart';
import 'support/whole_answers.dart';

void main() {
  // Harm: the screen gives the planner a project it already lists, so a project the planner does not list is created.
  test('a read and a write go straight to the project with no PUT before them', () async {
    final (planner, source) = await startedSources();
    planner.routes['PUT /projects/demo/stories/ST1/priority'] = () =>
        HttpReply(200, {'revision': 'r2', 'versions': <String, String>{}});
    await source.tracker.planningWorkflow('demo');
    await source.tracker.setPriority('demo', 'ST1', 'High', sentSeen);
    expect(planner.targets, [
      'GET /projects/demo/workflow',
      'PUT /projects/demo/stories/ST1/priority',
    ], reason: 'the first call of the project is its own, nothing gives the project first');
  });

  test('a project the planner does not list is its refusal, passed on once without a retry', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/workflow'] = () =>
        HttpReply.problem('NoSuchProject', {'project': 'demo'}, 'The planner does not list project demo', 404);
    final refusal = await refusalOf(source.tracker.planningWorkflow('demo'));
    expect(refusal.name, 'NoSuchProject', reason: 'the planner\'s answer reaches the screen as it is');
    expect(planner.targets, ['GET /projects/demo/workflow'], reason: 'nothing tells the planner the project');
  });

  // Harm: a held save that no path can name is listed, and each resend or drop of it fails.
  test('a held save answered without an id is left out of the list', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/saves'] = () => HttpReply(200, {
      'saves': [
        for (final id in ['', '11111111-1111-4111-8111-111111111111']) wholeHeldSave({'id': id}),
      ],
    });

    final held = await source.tracker.listHeldSaves('demo');

    expect([for (final save in held) save.id], ['11111111-1111-4111-8111-111111111111']);
  });

  // Harm: a refresh that the planner never got, or refused, is taken for a fetch, and an old board for the current one.
  test('a refresh posts to the project and answers only a reported revision', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/refresh'] = () => HttpReply(200, {'revision': 'r2'});
    expect(await source.tracker.refreshProject('demo'), 'r2', reason: 'the revision after the fetch');
    expect(planner.targets.last, 'POST /projects/demo/refresh', reason: 'the contract names this call');
    planner.routes['POST /projects/demo/refresh'] = () => HttpReply(200, <String, dynamic>{'revision': null});
    expect(
      await source.tracker.refreshProject('demo'),
      isNull,
      reason: 'a read begun before the first board, answered at once',
    );
    planner.routes['POST /projects/demo/refresh'] = () => HttpReply(200, <String, dynamic>{});
    expect((await refusalOf(source.tracker.refreshProject('demo'))).name, 'BadAnswer', reason: 'no revision, no fetch');
    planner.routes['POST /projects/demo/refresh'] = () =>
        HttpReply.problem('Unreachable', {}, 'The remote cannot be reached.', 504);
    expect(
      (await refusalOf(source.tracker.refreshProject('demo'))).name,
      'Unreachable',
      reason: 'a refusal keeps its name',
    );
    expect(
      (await refusalOf(source.tracker.refreshProject('../demo'))).name,
      'InvalidName',
      reason: 'checked before it is sent',
    );
  });

  // Harm: a Read anew the planner never got is taken as read, or one sent to another path reads nothing anew.
  test('a read anew posts to the item and answers the revision after it', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/items/ST1/refresh'] = () => HttpReply(200, {'revision': 'r2'});
    expect(await source.tracker.refreshItem('demo', 'ST1'), 'r2', reason: 'the revision after the read');
    expect(planner.targets.last, 'POST /projects/demo/items/ST1/refresh', reason: 'the contract names this call');
    planner.routes['POST /projects/demo/items/I1/refresh'] = () =>
        HttpReply.problem('NotOffered', {}, 'This store is read whole.', 501);
    expect(
      (await refusalOf(source.tracker.refreshItem('demo', 'I1'))).name,
      'NotOffered',
      reason: 'a refusal keeps its name',
    );
    final calls = planner.calls.length;
    expect(
      (await refusalOf(source.tracker.refreshItem('demo', '../I1'))).name,
      'InvalidName',
      reason: 'checked before sent',
    );
    expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
  });

  // Harm: losing a write's answer sends the same move to the store twice.
  test('a lost connection after a move save never replays the write', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/moves'] = () =>
        HttpReply.raw(200, [123], headers: {'content-type': 'application/json', 'content-length': 100});
    expect(
      (await refusalOf(source.tracker.saveMoves('demo', const [], sentSeen, digest: sentDigest))).name,
      'PlannerUnreachable',
    );
    expect(planner.targets, ['POST /projects/demo/moves']);
  });

  // Harm: a reviewed mixed batch is saved with different destinations or a different revision.
  test('a move save sends the exact ordered batch and reads the queued answer', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/moves'] = () => HttpReply(202, {
      'save': sentSave,
      'items': [
        {'id': 'ST1', 'state': 'QUEUED'},
        {'id': 'PR1', 'state': 'QUEUED'},
        {'id': 'PR2', 'state': 'QUEUED'},
      ],
    });
    final saved = await source.tracker.saveMoves(
      'demo',
      const [Move(story: 'ST1', to: 'Finished'), Move(issue: 'PR2', to: 'Backlog')],
      sentSeen,
      digest: sentDigest,
      confirm: true,
    );
    expect(planner.targets, ['POST /projects/demo/moves']);
    expect(jsonDecode(planner.calls.last.body), {
      'seen': sentSeen,
      'moves': [
        {'story': 'ST1', 'to': 'Finished'},
        {'issue': 'PR2', 'to': 'Backlog'},
      ],
      'digest': sentDigest,
      'confirm': true,
    });
    expect(planner.calls.last.host, 'localhost');
    expect(saved.save, sentSave);
    expect([for (final item in saved.items) item.id], ['ST1', 'PR1', 'PR2']);
  });

  // Harm: a move confirmed over warnings other than those the planner previewed, or saved under another digest.
  test('a preview posts the batch and reads its digest, issues and warnings as the planner answers them', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/moves/preview'] = () => HttpReply(200, {
      'revision': 'r1',
      'digest': sentDigest,
      'targets': [
        {'id': 'ST1', 'version': servedVersion},
      ],
      'issues': [
        {'id': 'F1', 'repository': 'porelo-frontend', 'from': 'Implementing', 'to': 'Review'},
      ],
      'stories': [
        {'id': 'ST1', 'from': 'Implementing', 'to': 'Review'},
      ],
      'warnings': [
        {
          'kind': 'ISSUES_ALONG',
          'item': 'ST1',
          'from': 'Implementing',
          'to': 'Review',
          'issues': [
            {'id': 'F1', 'repository': 'porelo-frontend', 'from': 'Implementing', 'to': 'Review'},
          ],
          'skipped': <String>[],
        },
      ],
    });

    final preview = await source.tracker.previewMoves('demo', const [Move(story: 'ST1', to: 'Review')]);

    expect(planner.targets, ['POST /projects/demo/moves/preview']);
    expect(jsonDecode(planner.calls.last.body), {
      'moves': [
        {'story': 'ST1', 'to': 'Review'},
      ],
    });
    expect(preview.digest, sentDigest);
    expect(
      [for (final issue in preview.issues) '${issue.id} ${issue.repository} ${issue.from} ${issue.to}'],
      ['F1 porelo-frontend Implementing Review'],
    );
    expect(
      [
        for (final warning in preview.warnings)
          '${warning.kind} ${warning.item} ${warning.issues.map((issue) => issue.id).toList()}',
      ],
      ['ISSUES_ALONG ST1 [F1]'],
    );
  });

  // Harm: a preview the window cannot read lets a move go out unasked, or saves under something that is no digest.
  test('a preview without a digest, its targets with their versions or its lists is refused as a bad answer', () async {
    final (planner, source) = await startedSources();
    final good = {
      'revision': 'r1',
      'digest': sentDigest,
      'targets': [
        {'id': 'ST1', 'version': servedVersion},
      ],
      'issues': <Object>[],
      'stories': <Object>[],
      'warnings': <Object>[],
    };
    for (final answer in [
      {...good, 'digest': 'abc'},
      {...good, 'digest': sentDigest.toUpperCase()},
      {...good}..remove('targets'),
      {
        ...good,
        'targets': [
          {'id': 'ST1', 'version': 'r1'},
        ],
      },
      {
        ...good,
        'targets': [
          {'id': 'ST1', 'version': servedVersion},
          {'id': 'ST1', 'version': servedVersion},
        ],
      },
      {...good}..remove('issues'),
      {...good}..remove('warnings'),
      {
        ...good,
        'warnings': ['ISSUES_ALONG'],
      },
    ]) {
      planner.routes['POST /projects/demo/moves/preview'] = () => HttpReply(200, answer);
      expect(
        (await refusalOf(source.tracker.previewMoves('demo', const [Move(story: 'ST1', to: 'Review')]))).name,
        'BadAnswer',
        reason: '$answer',
      );
    }
    expect(planner.targets.where((target) => target == 'POST /projects/demo/moves'), isEmpty);
  });

  // Harm: an item the planner no longer knows is moved anyway, or the refusal is lost and the move shown as made.
  test('a preview answered 404 is a named refusal and sends no save', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/moves/preview'] = () =>
        HttpReply.problem('NoSuchItem', {'item': 'ST9'}, 'No story ST9.', 404);

    final refusal = await refusalOf(source.tracker.previewMoves('demo', const [Move(story: 'ST9', to: 'Review')]));

    expect(refusal.name, 'NoSuchItem');
    expect(planner.targets, ['POST /projects/demo/moves/preview']);
  });

  // Harm: a new issue sent with another body than the planner reads, or a confirmation without an id, is taken as
  // written.
  test('a new issue posts exactly its members and refuses an answer without its id', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/issues'] = () =>
        HttpReply(201, {'id': 'PR3', 'revision': 'r2', 'versions': <String, String>{}});
    final added = await source.tracker.createIssue('demo', 'porelo-other', 'An idea', 'It holds.', null, sentSeen);
    expect(planner.targets, ['POST /projects/demo/issues']);
    expect(jsonDecode(planner.calls.last.body), {
      'repository': 'porelo-other',
      'title': 'An idea',
      'mustBeTrue': 'It holds.',
      'worker': 'AGENT',
      'seen': sentSeen,
    }, reason: 'no size member when none is known, and an agent works it unless a person was chosen');
    expect((added.id, added.revision), ('PR3', 'r2'));
    await source.tracker.createIssue(
      'demo',
      'porelo-other',
      'An idea',
      'It holds.',
      'S',
      sentSeen,
      worker: IssueWorker.manual,
    );
    expect(jsonDecode(planner.calls.last.body)['size'], 'S', reason: 'a known size is sent');
    expect(jsonDecode(planner.calls.last.body)['worker'], 'MANUAL', reason: 'a person chosen is sent');
    // Harm: the proposing caller's name lost on the way, or an empty member the planner refuses.
    await source.tracker.createIssue(
      'demo',
      'porelo-other',
      'An idea',
      'It holds.',
      null,
      sentSeen,
      proposedBy: 't-7.2',
    );
    expect(jsonDecode(planner.calls.last.body)['proposedBy'], 't-7.2', reason: 'the caller that proposed it is named');
    // Harm: a warned line written unconfirmed, or a confirmation sent the person never gave.
    expect(jsonDecode(planner.calls.last.body), isNot(contains('confirm')), reason: 'unconfirmed sends no confirm');
    await source.tracker.createIssue('demo', 'porelo-other', 'An idea', 'It holds.', null, sentSeen, confirm: true);
    expect(jsonDecode(planner.calls.last.body)['confirm'], isTrue, reason: 'a confirmed issue says so');
    for (final answer in [
      {'revision': 'r2'},
      {'id': 'wrong', 'revision': 'r2'},
      {'id': 'PR3', 'revision': ''},
    ]) {
      planner.routes['POST /projects/demo/issues'] = () => HttpReply(201, answer);
      expect(
        (await refusalOf(source.tracker.createIssue('demo', 'porelo-other', 'T', 'W', null, sentSeen))).name,
        'BadAnswer',
      );
    }
  });

  // Harm: a correction sent with another path or body than the planner reads is never saved, one saved without the
  // versions and the digest its preview showed writes over what the person did not see, and a preview the window
  // cannot read lets a correction go out unasked.
  test('a correction posts exactly its members, its save the versions and digest of its preview', () async {
    final (planner, source) = await startedSources();
    const correction = CorrectionRequest(story: 'ST1', warning: 'NoPriority', choice: 'High');
    final preview = {
      'revision': 'r1',
      'digest': sentDigest,
      'targets': [
        {'id': 'ST1', 'version': servedVersion},
      ],
      'story': 'ST1',
      'issue': null,
      'repository': null,
      'warning': 'NoPriority',
      'from': '',
      'to': 'High',
      'calls': <Object>[],
    };
    planner.routes['POST /projects/demo/corrections/preview'] = () => HttpReply(200, preview);
    final previewed = await source.tracker.previewCorrection('demo', correction);
    expect(planner.targets, ['POST /projects/demo/corrections/preview']);
    expect(jsonDecode(planner.calls.last.body), {'story': 'ST1', 'warning': 'NoPriority', 'choice': 'High'});
    expect(previewed.targets.versions, sentSeen, reason: 'the targets the save sends back');
    expect(previewed.to, 'High');

    planner.routes['POST /projects/demo/corrections'] = () =>
        HttpReply(200, {'revision': 'r2', 'versions': <String, String>{}});
    final saved = await source.tracker.saveCorrection(
      'demo',
      correction,
      previewed.targets.versions,
      digest: previewed.digest,
    );
    expect(planner.targets.last, 'POST /projects/demo/corrections');
    expect(jsonDecode(planner.calls.last.body), {
      'story': 'ST1',
      'warning': 'NoPriority',
      'choice': 'High',
      'seen': sentSeen,
      'digest': sentDigest,
    });
    expect(saved.revision, 'r2');

    planner.routes['POST /projects/demo/corrections/preview'] = () => HttpReply(200, {...preview, 'digest': 'short'});
    expect(
      (await refusalOf(source.tracker.previewCorrection('demo', correction))).name,
      'BadAnswer',
      reason: 'a preview without a readable digest',
    );
    for (final (other, what) in [
      ({...preview, 'to': 'Low'}, 'another choice'),
      ({...preview, 'story': 'ST2'}, 'another story'),
      ({...preview, 'story': null, 'issue': 'ST1'}, 'an issue for a story'),
      ({...preview, 'warning': 'UnknownPriority'}, 'another warning'),
    ]) {
      planner.routes['POST /projects/demo/corrections/preview'] = () => HttpReply(200, other);
      expect(
        (await refusalOf(source.tracker.previewCorrection('demo', correction))).name,
        'BadAnswer',
        reason: 'a preview of $what than asked',
      );
    }
    final calls = planner.calls.length;
    expect(
      (await refusalOf(
        source.tracker.previewCorrection(
          'demo',
          const CorrectionRequest(story: 'ST1', warning: 'NoPriority', choice: 'Hi\n'),
        ),
      )).name,
      'InvalidName',
      reason: 'a choice that is no name is never sent',
    );
    expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
  });

  // Harm: a repository's labels written on its forge by calls the person was not shown, a repository correction
  // sent with a body the planner reads as another, or one bound to versions a repository does not have.
  test(
    'a repository correction posts no choice, saves with no versions and is previewed only with its calls',
    () async {
      final (planner, source) = await startedSources();
      const correction = CorrectionRequest(repository: 'porelo-host', warning: 'TopicLabels');
      final preview = {
        'revision': 'r1',
        'digest': sentDigest,
        'targets': <Object>[],
        'story': null,
        'issue': null,
        'repository': 'porelo-host',
        'warning': 'TopicLabels',
        'from': '',
        'to': '',
        'calls': [
          {'action': 'Delete', 'label': 'bug', 'color': null, 'description': null},
          {'action': 'Create', 'label': 'documentation', 'color': '0075ca', 'description': 'Guides'},
          {'action': 'Update', 'label': 'tests', 'color': 'fbca04', 'description': 'Tests'},
        ],
      };
      planner.routes['POST /projects/demo/corrections/preview'] = () => HttpReply(200, preview);
      final previewed = await source.tracker.previewCorrection('demo', correction);
      expect(jsonDecode(planner.calls.last.body), {'repository': 'porelo-host', 'warning': 'TopicLabels'});
      expect(
        [for (final call in previewed.calls) '${call.action} ${call.label} ${call.color}'],
        ['Delete bug null', 'Create documentation 0075ca', 'Update tests fbca04'],
        reason: 'every call it would make, in its order',
      );
      expect(previewed.targets, isEmpty);

      planner.routes['POST /projects/demo/corrections'] = () =>
          HttpReply(200, {'revision': 'r2', 'versions': <String, String>{}});
      await source.tracker.saveCorrection('demo', correction, previewed.targets.versions, digest: previewed.digest);
      expect(jsonDecode(planner.calls.last.body), {
        'repository': 'porelo-host',
        'warning': 'TopicLabels',
        'seen': <String, Object>{},
        'digest': sentDigest,
      }, reason: 'a repository has no item version, so it sends none');

      for (final (unreadable, why) in [
        ({...preview, 'calls': null}, 'no calls'),
        (
          {
            ...preview,
            'calls': [
              {'action': 'Rename', 'label': 'bug', 'color': null, 'description': null},
            ],
          },
          'a call of an unknown action',
        ),
        (
          {
            ...preview,
            'calls': [
              {'action': 'Create', 'label': 'docs\u202e', 'color': '0075ca', 'description': 'Guides'},
            ],
          },
          'a label that is no name',
        ),
        (
          {
            ...preview,
            'calls': [
              {'action': 'Delete', 'label': 'bug', 'color': '0075ca', 'description': null},
            ],
          },
          'a delete that writes a color',
        ),
        (
          {
            ...preview,
            'calls': [
              for (var at = 0; at <= LabelCallView.mostCalls; at++)
                {'action': 'Delete', 'label': 'l$at', 'color': null, 'description': null},
            ],
          },
          'more calls than any correction makes',
        ),
        ({...preview, 'repository': 'porelo-other'}, 'a preview of another repository'),
      ]) {
        planner.routes['POST /projects/demo/corrections/preview'] = () => HttpReply(200, unreadable);
        expect((await refusalOf(source.tracker.previewCorrection('demo', correction))).name, 'BadAnswer', reason: why);
      }

      final calls = planner.calls.length;
      expect(
        (await refusalOf(
          source.tracker.previewCorrection(
            'demo',
            const CorrectionRequest(repository: '/home/x:pw', warning: 'TopicLabels'),
          ),
        )).name,
        'InvalidName',
        reason: 'a repository that is no name is never sent',
      );
      expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
    },
  );

  // Harm: an issue's priority sent with another method, path or body than the planner reads is never saved.
  test('an issue priority puts exactly its members on the issue\'s fields and reads the revision', () async {
    final (planner, source) = await startedSources();
    planner.routes['PUT /projects/demo/issues/I1/fields'] = () =>
        HttpReply(200, {'revision': 'r2', 'versions': <String, String>{}});
    expect(
      await source.tracker.setIssuePriority('demo', 'I1', 'Highest', sentSeen),
      'r2',
      reason: 'the revision after the save',
    );
    expect(planner.targets.last, 'PUT /projects/demo/issues/I1/fields');
    expect(jsonDecode(planner.calls.last.body), {'priority': 'Highest', 'seen': sentSeen}, reason: 'only its members');
    final calls = planner.calls.length;
    expect(
      (await refusalOf(source.tracker.setIssuePriority('demo', 'I1', 'Urgent', sentSeen))).name,
      'PriorityNotAllowed',
      reason: 'a sixth priority is never sent',
    );
    expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
  });

  // Harm: a priority sent with another method, path or body than the planner reads is never saved, and one answered
  // without a revision is taken as saved.
  test('a priority puts exactly its members on the story and reads the revision it answers', () async {
    final (planner, source) = await startedSources();
    planner.routes['PUT /projects/demo/stories/ST1/priority'] = () =>
        HttpReply(200, {'revision': 'r2', 'versions': <String, String>{}});
    expect(
      await source.tracker.setPriority('demo', 'ST1', 'Lowest', sentSeen),
      'r2',
      reason: 'the revision after the save',
    );
    expect(planner.targets, ['PUT /projects/demo/stories/ST1/priority']);
    expect(jsonDecode(planner.calls.last.body), {'priority': 'Lowest', 'seen': sentSeen}, reason: 'only its members');
    planner.routes['PUT /projects/demo/stories/ST1/priority'] = () => HttpReply(200, {'revision': ''});
    expect(
      (await refusalOf(source.tracker.setPriority('demo', 'ST1', 'Lowest', sentSeen))).name,
      'BadAnswer',
      reason: 'an answer without a revision is no save',
    );
    final calls = planner.calls.length;
    expect(
      (await refusalOf(source.tracker.setPriority('demo', 'ST1', 'Urgent', sentSeen))).name,
      'PriorityNotAllowed',
      reason: 'a sixth priority is never sent',
    );
    expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
  });

  // Harm: labels written to another item than the one chosen, a story's to an issue of the same reference, or a label
  // the planner sets for no one sent at all.
  test('labels put exactly their members on the item\'s text edit, a story\'s on the story\'s', () async {
    final (planner, source) = await startedSources();
    planner.routes['PUT /projects/demo/issues/repo%237/text'] = () =>
        HttpReply(200, {'revision': 'r2', 'versions': <String, String>{}});
    planner.routes['PUT /projects/demo/stories/repo%237/text'] = () =>
        HttpReply(200, {'revision': 'r3', 'versions': <String, String>{}});
    expect(
      await source.tracker.setLabels('demo', 'repo#7', ['tests'], sentSeen, story: false),
      'r2',
      reason: 'its revision',
    );
    expect(planner.targets.last, 'PUT /projects/demo/issues/repo%237/text', reason: 'the issue\'s text edit');
    expect(jsonDecode(planner.calls.last.body), {
      'labels': ['tests'],
      'seen': sentSeen,
    }, reason: 'only its members');
    expect(
      await source.tracker.setLabels('demo', 'repo#7', const [], sentSeen, story: true),
      'r3',
      reason: 'its revision',
    );
    expect(planner.targets.last, 'PUT /projects/demo/stories/repo%237/text', reason: 'the story\'s text edit');
    expect(jsonDecode(planner.calls.last.body), {'labels': <String>[], 'seen': sentSeen}, reason: 'none takes all off');
    final calls = planner.calls.length;
    final refused = await refusalOf(
      source.tracker.setLabels('demo', 'repo#7', ['tests', 'bug'], sentSeen, story: false),
    );
    expect((refused.name, refused.parameters['label']), ('LabelNotAllowed', 'bug'), reason: 'refused by name');
    expect(
      (await refusalOf(source.tracker.setLabels('demo', 'repo#7', ['tests', 'tests'], sentSeen, story: false))).name,
      'LabelNotAllowed',
      reason: 'a label twice is refused too',
    );
    expect(
      (await refusalOf(source.tracker.setLabels('demo', '../x', ['tests'], sentSeen, story: false))).name,
      'InvalidName',
      reason: 'checked before it is sent',
    );
    expect(planner.calls, hasLength(calls), reason: 'nothing reached the planner');
  });

  // Harm: a worker sent elsewhere than the planner reads it, or a refusal taken as saved, leaves an issue to the wrong
  // worker while the person believes otherwise.
  test('a worker change puts exactly its members on the issue and keeps a refusal\'s words', () async {
    final (planner, source) = await startedSources();
    planner.routes['PUT /projects/demo/issues/PR1/worker'] = () =>
        HttpReply(200, {'revision': 'r2', 'versions': <String, String>{}});
    final saved = await source.tracker.setWorker('demo', 'PR1', IssueWorker.manual, sentSeen);
    expect(planner.targets, ['PUT /projects/demo/issues/PR1/worker']);
    expect(jsonDecode(planner.calls.last.body), {'worker': 'MANUAL', 'seen': sentSeen}, reason: 'only its members');
    expect(saved.revision, 'r2', reason: 'the revision after the save is read');
    planner.routes['PUT /projects/demo/issues/PR1/worker'] = () => HttpReply(200, {'revision': ''});
    expect(
      (await refusalOf(source.tracker.setWorker('demo', 'PR1', IssueWorker.agent, sentSeen))).name,
      'BadAnswer',
      reason: 'an answer without a revision is no save',
    );
    planner.routes['PUT /projects/demo/issues/PR1/worker'] = () => HttpReply.problem(
      'MoveNotAllowed',
      {'item': 'PR1'},
      'PR1 stands in Building, which only its work enters.',
      422,
    );
    final refused = await refusalOf(source.tracker.setWorker('demo', 'PR1', IssueWorker.agent, sentSeen));
    expect(
      (refused.name, refused.description),
      ('MoveNotAllowed', 'PR1 stands in Building, which only its work enters.'),
      reason: 'the refusal keeps its name and words',
    );
    expect(
      (await refusalOf(source.tracker.setWorker('demo', '../PR1', IssueWorker.agent, sentSeen))).name,
      'InvalidName',
      reason: 'checked before it is sent',
    );
  });

  // Harm: an uncertain or refused write is replayed and saves the same move twice.
  test('a move save is never replayed after a timeout or a refusal', () async {
    final (planner, source) = await startedSources(timeout: const Duration(milliseconds: 300));
    final held = Completer<HttpReply>();
    addTearDown(() => held.complete(HttpReply(204)));
    for (final name in ['Busy', 'PartlySaved', 'TimedOut']) {
      planner.routes['POST /projects/demo/moves'] = () => name == 'TimedOut'
          ? held.future
          : HttpReply.problem(name, {'pushed': 'repo', 'failed': 'other'}, 'Save refused.', 409);
      final before = planner.calls.where((call) => call.method == 'POST').length;
      expect(
        (await refusalOf(
          source.tracker.saveMoves(
            'demo',
            const [Move(story: 'ST1', to: 'Finished')],
            sentSeen,
            digest: sentDigest,
          ),
        )).name,
        name,
      );
      expect(planner.calls.where((call) => call.method == 'POST'), hasLength(before + 1));
    }
  });

  // Harm: a save that takes the planner longer than a read may is given up on, so the planner's own answer, a partly
  // saved move among them, never reaches the card, which then waits on the board for a save that will not show.
  test('a save is waited for past the wait of a read, and the planner\'s refusal reaches the screen', () async {
    final (planner, source) = await startedSources(
      timeout: const Duration(milliseconds: 200),
      writeTimeout: const Duration(seconds: 5),
    );
    planner.routes['POST /projects/demo/moves'] = () async {
      await Future<void>.delayed(const Duration(milliseconds: 600));
      return HttpReply.problem(
        'PartlySaved',
        {'pushed': 'repo', 'failed': 'other'},
        'Part of the save was written.',
        502,
      );
    };

    final refusal = await refusalOf(
      source.tracker.saveMoves(
        'demo',
        const [Move(story: 'ST1', to: 'Finished')],
        sentSeen,
        digest: sentDigest,
      ),
    );

    expect(refusal.name, 'PartlySaved', reason: 'the planner\'s answer, not a wait that ran out');
  });

  // Harm: a large project's first read is shown as "the planner sent no board" while it is still being read.
  test('a first read that keeps telling is waited for past the time a board is waited for', () async {
    final (planner, source) = await startedSources(timeout: const Duration(milliseconds: 300));
    final streams = HttpStreams(planner, first: false);
    final watch = source.tracker.watchStories('demo') as PlanningWatch;
    final revisions = <String>[];
    Object? failed;
    final watching = watch.listen((reply) => revisions.add(reply.revision), onError: (Object e) => failed = e);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream opened');

    for (var told = 0; told < 6; told++) {
      streams.opened.last.add(
        loadEvent({'state': 'reading', 'since': '2026-11-21T15:00:00Z', 'read': told, 'total': 6}),
      );
      await Future<void>.delayed(const Duration(milliseconds: 150));
    }
    streams.send(planner.storiesRevision);

    await untilHolds(() => revisions.isNotEmpty, 'the first board after a read longer than the wait');
    expect(failed, isNull, reason: 'no failure while the read kept telling');
  });

  // Harm: a planner whose read stopped telling but keeps its line open holds the screen waiting for a board forever.
  test('before its first board a planner that told a read and then only keeps the line open is timed out', () async {
    final (planner, source) = await startedSources(timeout: const Duration(milliseconds: 300));
    final streams = HttpStreams(planner, first: false);
    final watch = source.tracker.watchStories('demo') as PlanningWatch;
    Object? failed;
    final watching = watch.listen((_) {}, onError: (Object e) => failed = e);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream opened');
    streams.opened.last.add(loadEvent({'state': 'reading', 'since': '2026-11-21T15:00:00Z', 'read': 1, 'total': 6}));

    for (var beat = 0; beat < 8 && failed == null; beat++) {
      streams.opened.last.add(utf8.encode(': keep-alive\n\n'));
      await Future<void>.delayed(const Duration(milliseconds: 100));
    }

    await untilHolds(() => failed != null, 'the watch timed out');
    expect((failed! as PlanningRefusal).name, 'TimedOut', reason: 'a keep-alive is no board and no read');
  });

  // Harm: a read that ended without a word holds its bar, and Reload planning stays off until the window restarts.
  test('a read the planner tells no more ends after a while', () async {
    final (planner, source) = await startedSources(
      backoff: Duration.zero,
      loadStale: const Duration(milliseconds: 300),
    );
    final streams = HttpStreams(planner);
    final watch = source.tracker.watchStories('demo') as PlanningWatch;
    final revisions = <String>[];
    final watching = watch.listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);
    await untilHolds(() => revisions.isNotEmpty, 'the first board');

    streams.opened.last.add(
      loadEvent({'state': 'reading', 'since': '2026-11-21T15:00:00Z', 'read': 100, 'total': 1384}),
    );
    await untilHolds(() => watch.loading.value != null, 'the read told');
    await untilHolds(() => watch.loading.value == null, 'the untold read ended');
  });

  // Harm: an incomplete or disguised refusal is accepted as a successful save.
  test('a move save that changes nothing, or only part, is read as the planner answers it', () async {
    // Harm: a batch the planner answers with no save, every item unchanged, or a save beside unchanged items, shows
    // as not moved, though the planner took it.
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/moves'] = () => HttpReply(202, {
      'items': [
        {'id': 'PR1', 'state': 'UNCHANGED'},
      ],
    });
    final unchanged = await source.tracker.saveMoves(
      'demo',
      const [Move(issue: 'PR1', to: 'Backlog')],
      sentSeen,
      digest: sentDigest,
    );
    expect(unchanged.save, isNull);
    expect(unchanged.items.single.state, 'UNCHANGED');
    planner.routes['POST /projects/demo/moves'] = () => HttpReply(202, {
      'save': sentSave,
      'items': [
        {'id': 'PR1', 'state': 'UNCHANGED'},
        {'id': 'PR2', 'state': 'QUEUED'},
      ],
    });
    final mixed = await source.tracker.saveMoves(
      'demo',
      const [Move(issue: 'PR1', to: 'Backlog'), Move(issue: 'PR2', to: 'Backlog')],
      sentSeen,
      digest: sentDigest,
    );
    expect(mixed.save, sentSave);
    expect(mixed.items.map((item) => item.state), ['UNCHANGED', 'QUEUED']);
  });

  test('a move save refuses every malformed queued answer', () async {
    final (planner, source) = await startedSources();
    for (final answer in [
      {'save': sentSave},
      {'save': 'not-a-save', 'items': <Object>[]},
      {
        'save': sentSave,
        'items': [
          {'id': 'PR1', 'state': 'QUEUED'},
          3,
        ],
      },
      {
        'save': sentSave,
        'items': [
          {'id': 'wrong', 'state': 'QUEUED'},
        ],
      },
      {
        'save': sentSave,
        'items': [
          {'id': 'PR1', 'state': 'SAVED'},
        ],
      },
      // An item queued must name its save; one with no save is an answer the queue never gives.
      {
        'items': [
          {'id': 'PR1', 'state': 'QUEUED'},
        ],
      },
    ]) {
      planner.routes['POST /projects/demo/moves'] = () => HttpReply(200, answer);
      expect(
        (await refusalOf(source.tracker.saveMoves('demo', const [], sentSeen, digest: sentDigest))).name,
        'BadAnswer',
      );
    }
  });

  // Harm: a refusal loses the task identities or counts needed to explain why work was refused.
  test('a refusal retains bounded typed parameters and recognizes only bounded names', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/moves'] = () => HttpReply.problem(
      'PartlySaved',
      {
        'tasks': ['one', 'two'],
        'round': 0,
        'rounds': 2147483647,
        'negative': -1,
        'large': 2147483648,
        'fraction': 1.5,
        'nested': {'x': 'y'},
        'pushed': 'repo',
        'failed': 'other',
        'longList': List.filled(500, 'task'),
      },
      'Some saves failed.',
      502,
    );
    final refusal = await refusalOf(source.tracker.saveMoves('demo', const [], sentSeen, digest: sentDigest));
    expect(refusal.parameters['tasks'], ['one', 'two']);
    expect(refusal.parameters['round'], 0);
    expect(refusal.parameters['rounds'], 2147483647);
    expect(
      refusal.parameters.keys,
      isNot(anyOf(contains('negative'), contains('large'), contains('fraction'), contains('nested'))),
    );
    expect((refusal.parameters['longList'] as List).length, lessThanOrEqualTo(200));
    expect(refusal.description, 'Some saves failed.');
    for (final name in ['A', 'A' * 65, 'Bad9']) {
      planner.routes['POST /projects/demo/moves'] = () => HttpReply.problem(name, {}, 'No.', 409);
      expect(
        (await refusalOf(source.tracker.saveMoves('demo', const [], sentSeen, digest: sentDigest))).name,
        'Http409',
      );
    }
  });

  // Harm: an unavailable move action disables planning reads or unrelated story work.
  test('a served NotOffered answer remains a named action refusal', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/moves'] = () =>
        HttpReply.problem('NotOffered', {}, 'Moves are unavailable.', 400);
    final refusal = await refusalOf(source.tracker.saveMoves('demo', const [], sentSeen, digest: sentDigest));
    expect(refusal.name, 'NotOffered');
    expect(refusal.notOffered, isTrue);
    expect((await source.tracker.planningWorkflow('demo')).revision, 'r1');
  });

  // Harm: the screen shows a board whose workflow is not the planner's, with states or kinds lost on the way,
  // or reads the stories beside the stream.
  test('the workflow read carries the planner\'s states and columns and reads no stories', () async {
    final (planner, source) = await startedSources();

    final workflow = await source.tracker.planningWorkflow('demo');

    for (final snapshot in [workflow]) {
      expect(snapshot.revision, 'r1');
      expect(
        [for (final state in snapshot.states) '${state.name}:${state.kind}'],
        ['Backlog:WAITING', 'Building:WORKING', 'Finished:CLOSED'],
        reason: 'the states and their kinds in workflow order',
      );
      expect([for (final phase in snapshot.phases) phase.name], ['Plan', 'Build']);
      expect(snapshot.faults, ['a fault'], reason: 'the workflow faults arrive');
    }
    expect(planner.targets, ['GET /projects/demo/workflow'], reason: 'no stories are paged beside the stream');
  });

  // Harm: the window's count of items that ask the person stands while the planner's stream brings new boards.
  test('the stream tells each new board, so the list of projects is read again', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner);
    var moved = 0;
    source.tracker.boardsMoved.addListener(() => moved++);
    final revisions = <String>[];
    final watching = source.tracker.watchStories('demo').listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);
    await untilHolds(() => revisions.isNotEmpty, 'the first board');
    final first = moved;

    streams.send('r2');
    await untilHolds(() => revisions.length == 2, 'the second board');

    expect(first, 1, reason: 'the first board moved it');
    expect(moved, 2, reason: 'the next board moved it again');
  });

  // Harm: a push made elsewhere never reaches the window's board, or one board is drawn twice.
  test('the watch answers the board at once and each new revision once', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner);
    final revisions = <String>[];
    final watching = source.tracker.watchStories('demo').listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);

    await untilHolds(() => revisions.isNotEmpty, 'the first board');
    streams
      ..send('r2')
      ..send('r2')
      ..send('r3');
    await untilHolds(() => revisions.length >= 3, 'the later boards');
    await Future<void>.delayed(const Duration(milliseconds: 100));

    expect(revisions, ['r1', 'r2', 'r3'], reason: 'the first board, then each new revision once');
  });

  // Harm: a board told locked after the vault opened, or told open while it is still locked.
  test('a change sets the vault locked or open, and one without the key keeps it', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the connection');

    streams.opened.last
      ..add(
        wholeEvent({
          ...boardDocument('r1', [storyAnswer('ST1', 'Backlog')], []),
          'vaultLocked': true,
        }),
      )
      ..add(
        changeEvent(1, 'r1', 'r2', {
          'stories': [
            {...storyAnswer('ST1', 'Backlog'), 'title': 'Kept'},
          ],
        }),
      )
      ..add(changeEvent(2, 'r2', 'r3', {'vaultLocked': false}));
    await untilHolds(() => snapshots.length >= 3, 'the three boards');

    expect(snapshots.map((each) => each.vaultLocked), [true, true, false]);
  });

  // Harm: the tracker's options change while the window runs, and the menus go on offering a priority it no longer has.
  test('a change of the priorities replaces them, one that leaves none too, and one without them keeps them', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the connection');

    streams.opened.last
      ..add(
        wholeEvent({
          ...boardDocument('r1', [storyAnswer('ST1', 'Backlog')], []),
          'priorities': ['High', 'Low'],
        }),
      )
      ..add(changeEvent(1, 'r1', 'r2', {'faults': <String>[]}))
      ..add(
        changeEvent(2, 'r2', 'r3', {
          'priorities': ['High'],
        }),
      )
      ..add(changeEvent(3, 'r3', 'r4', {'priorities': <String>[]}));
    await untilHolds(() => snapshots.length >= 4, 'the board and its three changes');

    expect(snapshots.map((each) => each.priorities), [
      ['High', 'Low'],
      ['High', 'Low'],
      ['High'],
      <String>[],
    ]);
  });

  // Harm: the board stays at its first state while the planner sends only the changes, or merges them wrongly.
  test('changes merged into the board give the board a whole event at the final state gives', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the connection');

    final moved = {...storyAnswer('ST1', 'Building'), 'title': 'Moved'};
    final added = storyAnswer('ST3', 'Backlog');
    final renamed = [
      ...workflowAnswer('r7')['states'] as List,
      {'name': 'Dropped', 'kind': 'CLOSED', 'measured': false},
    ];
    streams.opened.last
      ..add(wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog'), storyAnswer('ST2', 'Building')], [])))
      ..add(
        changeEvent(1, 'r1', 'r2', {
          'stories': [added],
          'storyOrder': ['ST1', 'ST2', 'ST3'],
        }),
      )
      ..add(
        changeEvent(2, 'r2', 'r3', {
          'stories': [moved],
        }),
      )
      ..add(
        changeEvent(3, 'r3', 'r4', {
          'removedStories': ['ST2'],
          'storyOrder': ['ST1', 'ST3'],
        }),
      )
      ..add(
        changeEvent(4, 'r4', 'r5', {
          'noStory': [issueAnswer('N1', 'Backlog')],
          'noStoryOrder': ['N1'],
        }),
      )
      ..add(
        changeEvent(5, 'r5', 'r6', {
          'removedIssues': ['N1'],
          'noStoryOrder': <String>[],
        }),
      )
      ..add(
        changeEvent(6, 'r6', 'r7', {
          'storyOrder': ['ST3', 'ST1'],
        }),
      )
      ..add(changeEvent(7, 'r7', 'r7', {'states': renamed}))
      ..add(changeEvent(8, 'r7', 'r8', {'faults': <String>[]}));
    await untilHolds(() => snapshots.length == 9, 'the board and its eight changes');
    expect(planner.calls.where((call) => call.target == '/projects/demo/events'), hasLength(1));

    // The same final board as one whole event, on a connection of its own.
    final (whole, wholeSource) = await startedSources();
    final wholeStreams = HttpStreams(whole, first: false);
    final wholeSnapshots = <BoardSnapshot>[];
    final wholeWatching = wholeSource.tracker.watchStories('demo').listen(wholeSnapshots.add);
    addTearDown(wholeWatching.cancel);
    await untilHolds(() => wholeStreams.opened.isNotEmpty, 'the second connection');
    final finalBoard = boardDocument('r8', [storyAnswer('ST3', 'Backlog'), moved], [])
      ..['states'] = renamed
      ..['faults'] = <String>[];
    wholeStreams.opened.last.add(wholeEvent(finalBoard));
    await untilHolds(() => wholeSnapshots.isNotEmpty, 'the whole board');

    expect(shownOf(snapshots.last), shownOf(wholeSnapshots.single));
    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r2', 'r3', 'r4', 'r5', 'r6', 'r7', 'r7', 'r8']);
    expect(
      snapshots[7].states.last.name,
      'Dropped',
      reason: 'a change of the workflow alone at one revision is handed on',
    );
    expect(snapshots.last.faults, isEmpty);
  });

  // Harm: a change that skipped a frame is applied to a board it was not taken against, and the board is wrong.
  test('a change that skips a frame is dropped and the stream reads a whole board again', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.length == 1, 'the connection');
    streams.opened.last
      ..add(wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [])))
      ..add(
        changeEvent(3, 'r1', 'r2', {
          'stories': [storyAnswer('ST9', 'Backlog')],
        }),
      );
    await untilHolds(() => streams.opened.length == 2, 'the connection read again');
    streams.opened.last.add(wholeEvent(boardDocument('r2', [storyAnswer('ST1', 'Building')], [])));
    await untilHolds(() => snapshots.length == 2, 'the whole board');

    expect(snapshots.first.stories.map((story) => story.id), ['ST1']);
    expect(snapshots.last.stories.map((story) => story.id), ['ST1']);
    expect(snapshots.last.stories.single.state, 'Building');
    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r2'], reason: 'the skipping change was never shown');
  });

  // Harm: rows of one id are merged into one, kept stale or left behind, so the board shows what the planner does not.
  test('changes to an id held twice replace both rows in occurrence order and then remove both', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the connection');
    Map<String, dynamic> twin(String title, String state) => {...storyAnswer('ST2', state), 'title': title};
    streams.opened.last
      ..add(
        wholeEvent(
          boardDocument('r1', [storyAnswer('ST1', 'Backlog'), twin('First', 'Backlog'), twin('Second', 'Backlog')], []),
        ),
      )
      ..add(
        changeEvent(1, 'r1', 'r2', {
          'stories': [twin('Newer first', 'Building'), twin('Newer second', 'Building')],
          'storyOrder': ['ST2', 'ST1', 'ST2'],
        }),
      )
      ..add(
        changeEvent(2, 'r2', 'r3', {
          'removedStories': ['ST2'],
          'storyOrder': ['ST1'],
        }),
      );
    await untilHolds(() => snapshots.length == 3, 'the board and its two changes');

    expect(snapshots[1].stories.map((story) => '${story.id}:${story.title}'), [
      'ST2:Newer first',
      'ST1:Story ST1',
      'ST2:Newer second',
    ]);
    expect(snapshots[2].stories.map((story) => story.id), ['ST1']);
  });

  // Harm: a change taken against another revision than the one held is applied because its frame fits.
  test('a change whose before is not the held revision is dropped and the stream reads a whole board again', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.length == 1, 'the connection');
    streams.opened.last
      ..add(wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [])))
      ..add(
        changeEvent(1, 'r9', 'r2', {
          'stories': [storyAnswer('ST9', 'Backlog')],
        }),
      );
    await untilHolds(() => streams.opened.length == 2, 'the connection read again');
    streams.opened.last.add(wholeEvent(boardDocument('r3', [storyAnswer('ST1', 'Building')], [])));
    await untilHolds(() => snapshots.length == 2, 'the whole board');

    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r3'], reason: 'the change was never shown');
    expect(snapshots.last.stories.map((story) => story.id), ['ST1']);
  });

  // Harm: a change that comes before any board is merged into nothing, or shown as a board.
  test('a change before any board on a connection is dropped and the stream reads a whole board again', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.length == 1, 'the connection');
    streams.opened.last.add(wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [])));
    await untilHolds(() => snapshots.length == 1, 'the first board');
    await streams.end();
    await untilHolds(() => streams.opened.length == 2, 'the second connection');
    streams.opened.last.add(
      changeEvent(1, 'r1', 'r2', {
        'stories': [storyAnswer('ST9', 'Backlog')],
      }),
    );
    await untilHolds(() => streams.opened.length == 3, 'the connection read again');
    streams.opened.last.add(wholeEvent(boardDocument('r3', [storyAnswer('ST1', 'Building')], [])));
    await untilHolds(() => snapshots.length == 2, 'the whole board');

    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r3']);
    expect(snapshots.last.stories.map((story) => story.id), ['ST1']);
  });

  // Harm: a list the planner emptied, or reasons it stopped keeping, stays on the board as it was before the change.
  test('a change that empties the states, phases and repositories and ends the reasons replaces each', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the connection');

    streams.opened.last
      ..add(
        wholeEvent({
          ...boardDocument('r1', [storyAnswer('ST1', 'Backlog')], []),
          'reasons': true,
        }),
      )
      ..add(
        changeEvent(1, 'r1', 'r2', {
          'states': <Object?>[],
          'phases': <Object?>[],
          'repositories': <String>[],
          'reasons': false,
        }),
      );
    await untilHolds(() => snapshots.length == 2, 'the board and its change');

    expect(snapshots.first.states, isNotEmpty, reason: 'the board held states before the change');
    expect(snapshots.first.phases, isNotEmpty, reason: 'the board held phases before the change');
    expect(snapshots.first.repositories, isNotEmpty, reason: 'the board held repositories before the change');
    expect(snapshots.first.reasons, isTrue, reason: 'the board kept reasons before the change');
    expect(snapshots.last.revision, 'r2');
    expect(snapshots.last.states, isEmpty);
    expect(snapshots.last.phases, isEmpty);
    expect(snapshots.last.repositories, isEmpty);
    expect(snapshots.last.reasons, isFalse);
    expect(planner.calls.where((call) => call.target == '/projects/demo/events'), hasLength(1));
  });

  // Harm: a merged board that keeps the change's own frame members never equals the planner's whole board, so every
  // whole board at the same revision is handed on as another board and the screen builds it again.
  test('a merged board holds no member of the change, so the same whole board is not handed on again', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the connection');

    final moved = {...storyAnswer('ST1', 'Building'), 'title': 'Moved'};
    streams.opened.last
      ..add(wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [])))
      ..add(
        changeEvent(1, 'r1', 'r2', {
          'stories': [moved],
          'storyOrder': ['ST1'],
        }),
      )
      // The board the change left, as the planner sends it whole: its frames count from this board again.
      ..add(wholeEvent(boardDocument('r2', [moved], [])))
      ..add(
        changeEvent(1, 'r2', 'r3', {
          'stories': [storyAnswer('ST1', 'Finished')],
        }),
      );
    await untilHolds(() => snapshots.any((snapshot) => snapshot.revision == 'r3'), 'the last change');

    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r2', 'r3'], reason: 'the whole board came once');
  });

  // Harm: a change the source cannot read is skipped or half applied, and the board shown is not the planner's.
  for (final (what, change) in [
    ('is not JSON', utf8.encode('event:change\nid:r2\ndata:{"frame": 1, "after": 0,\n\n')),
    ('gives stories that are no list', changeEvent(1, 'r1', 'r2', {'stories': 'ST9'})),
    (
      'gives a row without an id',
      changeEvent(1, 'r1', 'r2', {
        'stories': [
          {'title': 'No id', 'state': 'Backlog'},
        ],
      }),
    ),
    (
      'orders an id that has no row',
      changeEvent(1, 'r1', 'r2', {
        'storyOrder': ['ST1', 'ST9'],
      }),
    ),
  ]) {
    test('a change that $what is dropped and the stream reads a whole board again', () async {
      final (planner, source) = await startedSources(backoff: Duration.zero);
      final streams = HttpStreams(planner, first: false);
      final snapshots = <BoardSnapshot>[];
      final errors = <Object>[];
      final watching = source.tracker.watchStories('demo').listen(snapshots.add, onError: errors.add);
      addTearDown(watching.cancel);
      await untilHolds(() => streams.opened.length == 1, 'the connection');
      streams.opened.last
        ..add(wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [])))
        ..add(change);
      await untilHolds(() => streams.opened.length == 2, 'the connection read again');
      streams.opened.last.add(wholeEvent(boardDocument('r3', [storyAnswer('ST1', 'Building')], [])));
      await untilHolds(() => snapshots.length == 2, 'the whole board');

      expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r3'], reason: 'the change was never shown');
      expect(errors, isEmpty, reason: 'the watch goes on');
    });
  }

  // Harm: a planner that answers every connection with a board and a change that does not follow it holds a board
  // that looks live for ever, each connection counted as a restored one.
  test('a stream that only brings changes that do not follow ends the watch within the silence bound', () async {
    final (planner, source) = await startedSources(
      silence: const Duration(milliseconds: 300),
      backoff: const Duration(milliseconds: 20),
      backoffMost: const Duration(milliseconds: 20),
    );
    final held = <StreamController<List<int>>>[];
    addTearDown(() {
      for (final stream in held) {
        unawaited(stream.close());
      }
    });
    planner.routes['GET /projects/demo/events'] = () {
      // Each connection brings a whole board and then a change that skips a frame, and stays open.
      final stream = StreamController<List<int>>();
      held.add(stream);
      return HttpReply.raw(
        200,
        [
          ...wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [])),
          ...changeEvent(3, 'r1', 'r2'),
        ],
        headers: {'content-type': 'text/event-stream'},
        more: stream.stream,
      );
    };
    final errors = <Object>[];
    final ended = Completer<void>();
    final started = DateTime.now();
    source.tracker.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);

    await untilHolds(() => ended.isCompleted, 'the end of the watch');

    expect(held.length, greaterThan(1), reason: 'the stream was opened again while the silence ran');
    expect((errors.single as PlanningRefusal).name, 'PlannerUnreachable');
    expect(
      DateTime.now().difference(started),
      greaterThanOrEqualTo(const Duration(milliseconds: 300)),
      reason: 'the watch lasts the silence bound before it ends',
    );
  });

  // Harm: a change that leaves a board no whole board may be ends the watch for good, or is shown as it is.
  test('a change whose merged board fails a board check is dropped and the stream reads a whole board again', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final errors = <Object>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add, onError: errors.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.length == 1, 'the connection');
    streams.opened.last
      ..add(wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [])))
      ..add(
        changeEvent(1, 'r1', 'r2', {
          'repositories': ['Not A Repository'],
        }),
      );
    await untilHolds(() => streams.opened.length == 2, 'the connection read again');
    streams.opened.last.add(wholeEvent(boardDocument('r3', [storyAnswer('ST1', 'Building')], [])));
    await untilHolds(() => snapshots.length == 2, 'the whole board');

    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r3'], reason: 'the change was never shown');
    expect(snapshots.last.repositories, ['porelo-project', 'porelo-other']);
    expect(errors, isEmpty, reason: 'the watch goes on');
  });

  // Harm: the issues in no story are merged by another rule than the stories, so a replaced or removed one stays on
  // the held board and a later change is judged against rows the planner no longer has.
  test('the issues in no story are replaced, removed and ordered by a change as the stories are', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner, first: false);
    final snapshots = <BoardSnapshot>[];
    final watching = source.tracker.watchStories('demo').listen(snapshots.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.length == 1, 'the connection');

    final stories = [storyAnswer('ST1', 'Backlog')];
    streams.opened.last
      ..add(wholeEvent(boardDocument('r1', stories, [issueAnswer('N1', 'Backlog'), issueAnswer('N2', 'Backlog')])))
      ..add(
        changeEvent(1, 'r1', 'r2', {
          'noStory': [issueAnswer('N1', 'Building')],
          'removedIssues': ['N2'],
        }),
      )
      // The board the change left, whole: handed on again only when the merged rows differ from it.
      ..add(wholeEvent(boardDocument('r2', stories, [issueAnswer('N1', 'Building')])))
      ..add(
        changeEvent(1, 'r2', 'r3', {
          'noStoryOrder': ['N1'],
        }),
      )
      // The removed issue has no row any more, so an order naming it does not follow.
      ..add(
        changeEvent(2, 'r3', 'r4', {
          'noStoryOrder': ['N1', 'N2'],
        }),
      );
    await untilHolds(() => streams.opened.length == 2, 'the connection read again');

    expect(snapshots.map((snapshot) => snapshot.revision), ['r1', 'r2', 'r3'], reason: 'no board came twice');
  });

  // Harm: an internally reconnecting stream leaves the board authorizing work on stale planning.
  test('reconnect notifications last until a board arrives even at the same revision', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner);
    final states = <bool>[];
    void changed() => states.add(source.tracker.isReconnecting('demo'));
    source.tracker.addListener(changed);
    addTearDown(() => source.tracker.removeListener(changed));
    final revisions = <String>[];
    final watch = source.tracker.watchStories('demo');
    expect(watch, isA<PlanningWatch>(), reason: 'the watch tells its own reconnect');
    final own = (watch as PlanningWatch).reconnecting;
    final ownStates = <bool>[];
    own.addListener(() => ownStates.add(own.value));
    final watching = watch.listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);
    await untilHolds(() => revisions.isNotEmpty, 'the first board');
    expect(source.tracker.isReconnecting('demo'), isFalse);

    // Hold the replacement connection open without a board, including a heartbeat.
    planner.routes['GET /projects/demo/events'] = () {
      final stream = StreamController<List<int>>();
      streams.opened.add(stream);
      return HttpReply.raw(
        200,
        utf8.encode(': keep-alive\n\n'),
        headers: {'content-type': 'text/event-stream'},
        more: stream.stream,
      );
    };
    await streams.end();
    await untilHolds(() => streams.opened.length == 2, 'the replacement connection');
    expect(states, [true]);
    expect(source.tracker.isReconnecting('demo'), isTrue);
    expect(source.tracker.isReconnecting('other'), isFalse);
    streams.send('r1');
    await untilHolds(() => revisions.length == 2, 'the restored board at the same revision');
    expect(states, [true, false]);
    expect(source.tracker.isReconnecting('demo'), isFalse);
    expect(revisions, ['r1', 'r1']);

    await streams.end();
    await untilHolds(() => source.tracker.isReconnecting('demo'), 'a second reconnect');
    await watching.cancel();
    expect(source.tracker.isReconnecting('demo'), isFalse);
    expect(states, [true, false, true, false]);
    expect(ownStates, [true, false, true, false], reason: 'the watch tells each of its own reconnects');
  });

  // Harm: a connection that died without a word leaves the board frozen while it looks live.
  test('a stream that falls silent is opened again with the last revision', () async {
    final (planner, source) = await startedSources(silence: const Duration(milliseconds: 300), backoff: Duration.zero);
    final streams = HttpStreams(planner);
    final revisions = <String>[];
    final watching = source.tracker.watchStories('demo').listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);

    await untilHolds(() => revisions.isNotEmpty, 'the first board');
    streams.send('r2');
    await untilHolds(() => revisions.length == 3, 'the board restoring the second connection');
    streams.send('r3');
    await untilHolds(() => revisions.length == 4, 'the board after the reconnect');

    expect(streams.lastEventIds, [null, 'r2'], reason: 'the reconnect names the last revision it saw');
    expect(revisions, ['r1', 'r2', 'r2', 'r3']);
  });

  // Harm: a planner that restarts or fails for a while is called in a tight loop, or the window waits for minutes.
  test(
    'a lost stream is opened again after a wait that doubles up to its bound and starts over after a board',
    () async {
      final (planner, source) = await startedSources(
        backoff: const Duration(milliseconds: 100),
        backoffMost: const Duration(milliseconds: 200),
      );
      final streams = HttpStreams(planner);
      var failures = 4;
      final events = planner.routes['GET /projects/demo/events']!;
      planner.routes['GET /projects/demo/events'] = () {
        if (streams.opened.isNotEmpty && failures > 0) {
          failures--;
          streams.at.add(DateTime.now());
          return HttpReply(503, 'restarting', 'text/plain');
        }
        return events();
      };
      final revisions = <String>[];
      final watching = source.tracker.watchStories('demo').listen((reply) => revisions.add(reply.revision));
      addTearDown(watching.cancel);

      await untilHolds(() => revisions.isNotEmpty, 'the first board');
      planner.storiesRevision = 'r2';
      await streams.end();
      await untilHolds(() => streams.opened.length == 2, 'the stream after four failures');
      await streams.end();
      await untilHolds(() => streams.opened.length == 3, 'the stream after the next loss');

      final gaps = [
        for (var i = 1; i < streams.at.length; i++) streams.at[i].difference(streams.at[i - 1]).inMilliseconds,
      ];
      expect(gaps, hasLength(6));
      expect(gaps[0], greaterThanOrEqualTo(90), reason: 'the first wait');
      expect(gaps[1], greaterThanOrEqualTo(190), reason: 'twice as long');
      expect(gaps.sublist(2, 5).every((gap) => gap >= 190), isTrue, reason: 'the bound holds the later waits: $gaps');
      expect(
        gaps.sublist(0, 5).fold<int>(0, (all, gap) => all + gap),
        lessThan(1500),
        reason: 'never past the bound: $gaps',
      );
      expect(gaps[5], inInclusiveRange(90, 189), reason: 'a board starts the waits over at the first wait: $gaps');
    },
  );

  // Harm: a refusal the window must show is retried for ever behind a board that looks live.
  test('a refusal or a planner gone before the first board ends the watch with its words', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.tracker.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/events'] = () =>
        HttpReply.problem('CredentialRefused', {'repository': 'porelo-store'}, 'refused', 403);

    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect((errors.single as PlanningRefusal).name, 'CredentialRefused');

    await planner.stop();
    final refusal = await refusalOf(source.tracker.watchStories('demo').first);
    expect(refusal.name, 'PlannerUnreachable', reason: 'a planner gone before any board is said at once');
  });

  // Harm: a planner gone for good leaves a board that looks live and current for ever.
  test('a lost stream not restored within the silence bound ends the watch', () async {
    final (planner, source) = await startedSources(
      silence: const Duration(milliseconds: 300),
      backoff: const Duration(milliseconds: 50),
      backoffMost: const Duration(milliseconds: 100),
    );
    final streams = HttpStreams(planner);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.tracker.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/events'] = () => HttpReply(503, 'stopping', 'text/plain');

    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect((errors.single as PlanningRefusal).name, 'Http503', reason: 'the last failure, for the board to show');
  });

  // Harm: a redirect takes the call to a planner other than the one the window connected to.
  test('a stream answered with a redirect is not followed', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/events'] = () =>
        HttpReply.raw(302, const [], headers: {'location': 'http://192.0.2.1/projects/demo/events'});

    final refusal = await refusalOf(source.tracker.watchStories('demo').first);

    expect(refusal.name, 'Http302');
    expect(planner.targets.where((target) => target.contains('events')), hasLength(1));
  });

  // Harm: a window that ran for a while loses its live board on the first short drop.
  test('a connection lost long after the last loss is opened again', () async {
    final (planner, source) = await startedSources(silence: const Duration(milliseconds: 300), backoff: Duration.zero);
    final streams = HttpStreams(planner);
    final errors = <Object>[];
    source.tracker.watchStories('demo').listen((_) {}, onError: errors.add);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    await streams.end();
    await untilHolds(() => streams.opened.length == 2, 'the second connection');
    for (var beat = 0; beat < 5; beat++) {
      await Future<void>.delayed(const Duration(milliseconds: 100));
      streams.opened.last.add(utf8.encode(': keep-alive\n\n'));
    }
    await streams.end();

    await untilHolds(() => streams.opened.length == 3, 'a third connection');
    expect(errors, isEmpty, reason: 'the watch goes on');
  });

  // Harm: a connection that trickles bytes without ever ending a line holds a board that looks live.
  test('a stream that sends no whole line within the silence bound is opened again', () async {
    final (planner, source) = await startedSources(silence: const Duration(milliseconds: 300), backoff: Duration.zero);
    final streams = HttpStreams(planner);
    final watching = source.tracker.watchStories('demo').listen((_) {});
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    final trickle = Timer.periodic(const Duration(milliseconds: 50), (_) {
      if (streams.opened.length == 1) streams.opened.first.add(utf8.encode('x'));
    });
    addTearDown(trickle.cancel);

    await untilHolds(() => streams.opened.length == 2, 'a second connection');
  });

  // Harm: a first read of a large board takes longer than a call may, and the window says the planner did not answer
  // while it reads, with nothing to tell how far it is.
  test('a planner that tells its read is waited for past the wait for a first board, and says how far it is', () async {
    final (planner, source) = await startedSources(
      timeout: const Duration(milliseconds: 200),
      silence: const Duration(seconds: 2),
      backoff: Duration.zero,
    );
    final streams = HttpStreams(planner, first: false);
    final watch = source.tracker.watchStories('demo') as PlanningWatch;
    final revisions = <String>[];
    final errors = <Object>[];
    final watching = watch.listen((reply) => revisions.add(reply.revision), onError: errors.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');

    for (var page = 1; page <= 6; page++) {
      streams.opened.last.add(
        loadEvent({
          'state': 'reading',
          'since': '2026-11-21T15:00:00Z',
          'read': page * 100,
          'total': 1384,
          'from': 'GitHub',
          'lastRead': 'porelo-project#200',
        }),
      );
      await Future<void>.delayed(const Duration(milliseconds: 100));
    }
    final told = watch.loading.value;
    streams.send('r1');
    await untilHolds(() => revisions.isNotEmpty, 'the board after the read');

    expect(errors, isEmpty, reason: 'a planner telling its read is not one that did not answer');
    expect(told?.read, 600);
    expect(told?.total, 1384);
    expect(told?.words, 'Loading the planning from GitHub: 600 of 1,384 entries');
    expect(told?.done, closeTo(600 / 1384, 1e-9));
    expect(watch.loading.value, isNull, reason: 'the board ends the read');
  });

  // Harm: a board read while the planner reads the board whole shows "the planner could not read the board" though
  // the read goes on and its board comes.
  test('a board read answered BoardLoading shows the read going on and answers the board once it is read', () async {
    final (planner, source) = await startedSources(timeout: const Duration(seconds: 5));
    final streams = HttpStreams(planner, first: false);
    final watch = source.tracker.watchStories('demo') as PlanningWatch;
    final errors = <Object>[];
    final watching = watch.listen((_) {}, onError: errors.add);
    addTearDown(watching.cancel);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    var loading = true;
    planner.routes['GET /projects/demo/workflow'] = () => loading
        ? HttpReply.raw(
            503,
            utf8.encode(
              jsonEncode(
                problemAnswer(
                  'BoardLoading',
                  {'project': 'demo', 'read': 400, 'total': 2322, 'since': '2026-11-30T08:54:00Z', 'from': 'GitHub'},
                  'Loading the planning from GitHub: 400 of 2,322 entries',
                  503,
                ),
              ),
            ),
            headers: {'content-type': 'application/problem+json', 'retry-after': '1'},
          )
        : HttpReply(200, workflowAnswer(planner.workflowRevision));

    final read = source.tracker.planningWorkflow('demo');
    await untilHolds(() => watch.loading.value != null, 'the read told from the answer');
    final told = watch.loading.value;
    loading = false;
    final board = await read;

    expect(told?.words, 'Loading the planning from GitHub: 400 of 2,322 entries');
    expect(told?.since, DateTime.utc(2026, 11, 30, 8, 54));
    expect(board.revision, 'r1', reason: 'the board once the planner holds it');
    expect(errors, isEmpty, reason: 'a board that loads is no failure');
    expect(
      planner.targets.where((target) => target == 'GET /projects/demo/workflow'),
      hasLength(greaterThan(1)),
      reason: 'asked again after the planner\'s wait',
    );
  });

  // Harm: a board read whose board was closed keeps asking the planner every second for as long as it reads.
  test('a board read answered BoardLoading stops asking once no watch of the project is open', () async {
    final (planner, source) = await startedSources(
      timeout: const Duration(seconds: 5),
      loadStale: const Duration(minutes: 1),
    );
    final streams = HttpStreams(planner, first: false);
    final watching = source.tracker.watchStories('demo').listen((_) {}, onError: (_) {});
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/workflow'] = () => HttpReply.raw(
      503,
      utf8.encode(
        jsonEncode(
          problemAnswer(
            'BoardLoading',
            {'project': 'demo', 'read': 400, 'total': 2322, 'since': '2026-11-30T08:54:00Z', 'from': 'GitHub'},
            'Loading the planning from GitHub: 400 of 2,322 entries',
            503,
          ),
        ),
      ),
      headers: {'content-type': 'application/problem+json', 'retry-after': '1'},
    );
    Object? failed;
    final read = source.tracker
        .planningWorkflow('demo')
        .then<Object?>((_) => null, onError: (Object error) => failed = error);
    await untilHolds(() => planner.targets.contains('GET /projects/demo/workflow'), 'the first ask');

    await watching.cancel();
    await read.timeout(const Duration(seconds: 3), onTimeout: () => fail('the read still asks'));
    final asks = planner.targets.where((target) => target == 'GET /projects/demo/workflow').length;
    await Future<void>.delayed(const Duration(milliseconds: 1500));

    expect(failed, isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'BoardLoading'));
    expect(
      planner.targets.where((target) => target == 'GET /projects/demo/workflow'),
      hasLength(asks),
      reason: 'no ask after the read ended',
    );
  });

  // Harm: a background read that changed nothing leaves its bar running, since no board ends it.
  test('a read the planner says is done ends its progress without a board', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner);
    final watch = source.tracker.watchStories('demo') as PlanningWatch;
    final revisions = <String>[];
    final watching = watch.listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);
    await untilHolds(() => revisions.isNotEmpty, 'the first board');

    streams.opened.last.add(
      loadEvent({'state': 'reading', 'since': '2026-11-21T15:00:00Z', 'read': 100, 'total': 1384}),
    );
    await untilHolds(() => watch.loading.value != null, 'the read told');
    streams.opened.last.add(loadEvent({'state': 'done'}));
    await untilHolds(() => watch.loading.value == null, 'the read ended');

    expect(revisions, hasLength(1), reason: 'no board came with it');
  });

  // Harm: a background read that failed drops the live board and ends the watch, or is not said at all.
  test('a read that failed after the first board is said, and the watch and its board stay', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner);
    final watch = source.tracker.watchStories('demo') as PlanningWatch;
    final revisions = <String>[];
    final errors = <Object>[];
    var done = false;
    final watching = watch.listen(
      (reply) => revisions.add(reply.revision),
      onError: errors.add,
      onDone: () => done = true,
    );
    addTearDown(watching.cancel);
    await untilHolds(() => revisions.isNotEmpty, 'the first board');

    streams.opened.last.add(
      loadEvent({
        'state': 'failed',
        'problem': 'Unreachable',
        'failure': 'Repository porelo-frontend could not be reached: GitHub answered 502.',
        'parameters': {'repository': 'porelo-frontend'},
      }),
    );
    await untilHolds(() => watch.readFailed.value != null, 'the failed read told');

    expect(watch.readFailed.value!.name, 'Unreachable');
    expect(watch.readFailed.value!.parameters['repository'], 'porelo-frontend');
    expect(errors, isEmpty, reason: 'the watch is not ended');
    expect(done, isFalse);
    streams.send('r2');
    await untilHolds(() => revisions.length == 2, 'the next board');
    expect(watch.readFailed.value, isNull, reason: 'the next board ends it');
  });

  // Harm: a read that failed at the forge leaves the window waiting, or says only that the planner did not answer.
  test('a read the planner says failed ends the watch with its words', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner, first: false);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.tracker.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');

    streams.opened.last.add(loadEvent({'state': 'failed', 'failure': 'GitHub refused the token'}));
    await ended.future.timeout(const Duration(seconds: 5));

    final refusal = errors.single as PlanningRefusal;
    expect(refusal.name, 'LoadFailed');
    expect(refusal.description, contains('GitHub refused the token'));
  });

  // Harm: a missing token found during a long first read is said only in words, and the board offers no token.
  test('a failed read the planner names is the refusal of that name, with its parameters', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner, first: false);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.tracker.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');

    streams.opened.last.add(
      loadEvent({
        'state': 'failed',
        'problem': 'NoForgeAccess',
        'parameters': {'address': 'https://github.com', 'right': 'read', 'nested': <String, Object>{}},
        'failure': 'no token for github.com',
      }),
    );
    await ended.future.timeout(const Duration(seconds: 5));

    final refusal = errors.single as PlanningRefusal;
    expect(refusal.name, 'NoForgeAccess');
    expect(refusal.parameters, {
      'address': 'https://github.com',
      'right': 'read',
      'failure': 'no token for github.com',
    });
    expect(ForgeAccessOffer.addressOf(refusal), 'https://github.com', reason: 'the board offers the token as before');
  });

  // Harm: a planner that answers the stream and ends it at once is called again for ever, the board looking live.
  test('a stream that ends before its board ends the watch, after the first board too', () async {
    final (planner, source) = await startedSources(backoff: Duration.zero);
    final streams = HttpStreams(planner);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.tracker.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/events'] = () =>
        HttpReply.raw(200, utf8.encode(': keep-alive\n\n'), headers: {'content-type': 'text/event-stream'});

    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect((errors.single as PlanningRefusal).name, 'BadAnswer');
  });

  // Harm: a board without the project's repositories would offer a new issue only where an issue already stands.
  test('a streamed board without its repositories, or with one that is no name, ends the watch', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final watched = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(boardEvent('r1', repositories: null));
    expect((await refusalOf(watched)).name, 'BadAnswer', reason: 'no repositories');

    final named = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.length > 1, 'the second stream');
    streams.opened.last.add(boardEvent('r1', repositories: ['../x']));
    expect((await refusalOf(named)).name, 'BadAnswer', reason: 'a repository that is no name');

    final read = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.length > 2, 'the third stream');
    streams.opened.last.add(boardEvent('r1'));
    expect((await read).repositories, ['porelo-project', 'porelo-other'], reason: 'read in the planner\'s order');
  });

  // Harm: a board that names no issues in no story is shown as one that has none, so they vanish from the screen; one
  // naming such an issue's worker unreadably has a run take or leave it wrongly.
  test('a streamed board without its issues in no story, or with an unreadable one, ends the watch', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final watched = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [])..remove('noStory')));
    expect((await refusalOf(watched)).name, 'BadAnswer', reason: 'no issues in no story');

    final worked = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.length > 1, 'the second stream');
    streams.opened.last.add(
      wholeEvent(
        boardDocument(
          'r1',
          [storyAnswer('ST1', 'Backlog')],
          [
            {...issueAnswer('PR9', 'Backlog'), 'worker': 'ROBOT'},
          ],
        ),
      ),
    );
    expect((await refusalOf(worked)).name, 'BadAnswer', reason: 'a worker the description does not name');

    final read = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.length > 2, 'the third stream');
    streams.opened.last.add(
      wholeEvent(boardDocument('r1', [storyAnswer('ST1', 'Backlog')], [issueAnswer('PR9', 'Backlog')])),
    );
    expect((await read).noStory.map((issue) => issue.id), ['PR9'], reason: 'read with the board');
  });

  // Harm: an issue in a state outside the workflow is dropped from its story, or read in a state it does not hold.
  test('a streamed board\'s issue in a state outside the workflow is read under its story in that state', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final read = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(
      boardEvent(
        'r1',
        more: {
          'stories': [
            {
              ...storyAnswer('porelo-project#1', 'Backlog'),
              'issues': [issueAnswer('porelo-project#7', 'Accepted')],
            },
          ],
        },
      ),
    );
    final issue = (await read).stories.single.issues.single;
    expect(issue.id, 'porelo-project#7');
    expect(issue.state, 'Accepted');
  });

  // Harm: a board from a planner that sends no list of the issues outside the project is not read, a story made by
  // hand is shown as an issue, or one named into another repository is shown by that name.
  test('a streamed board\'s issues outside the project are read by kind, a board without them reads none, and one '
      'named into another repository ends the watch', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    Map<String, Object?> unlisted(String id, String kind) => {
      'unlisted': [
        {
          'version': servedVersion,
          'id': id,
          'repository': 'porelo-project',
          'title': 'Made by hand',
          'kind': kind,
          'link': 'https://github.com/porelo-ai/porelo-project/issues/9',
        },
      ],
    };
    final without = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(boardEvent('r1'));
    expect((await without).unlisted, isEmpty, reason: 'a board without the list reads none');

    final story = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.length > 1, 'the second stream');
    streams.opened.last.add(boardEvent('r1', more: unlisted('porelo-project#9', 'story')));
    final read = (await story).unlisted.single;
    expect(read.id, 'porelo-project#9');
    expect(read.repository, 'porelo-project');
    expect(read.title, 'Made by hand');
    expect(read.story, isTrue, reason: 'its kind is story');
    expect(read.link, 'https://github.com/porelo-ai/porelo-project/issues/9');

    final unknown = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.length > 2, 'the third stream');
    streams.opened.last.add(boardEvent('r1', more: unlisted('porelo-project#9', 'epic')));
    expect((await unknown).unlisted.single.story, isFalse, reason: 'a kind it does not know reads as an issue');

    final bad = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.length > 3, 'the fourth stream');
    streams.opened.last.add(boardEvent('r1', more: unlisted('porelo-other#9', 'issue')));
    expect((await refusalOf(bad)).name, 'BadAnswer');
  });

  // Harm: an issue outside the project shown twice, or shown beside the story, issue or issue outside the workflow
  // the board already holds by its id, so the person cannot tell which one they act on.
  test('a streamed board\'s issue outside the project named twice or already on the board ends the watch', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    Map<String, Object?> unlisted(String id) => {
      'version': servedVersion,
      'id': id,
      'repository': 'porelo-project',
      'title': 'Made by hand',
      'kind': 'issue',
      'link': 'https://github.com/porelo-ai/porelo-project/issues/9',
    };
    final stories = [
      {
        ...storyAnswer('porelo-project#1', 'Backlog'),
        'issues': [issueAnswer('porelo-project#2', 'Backlog')],
      },
    ];
    final boards = <String, Map<String, Object?>>{
      'named twice': {
        'unlisted': [unlisted('porelo-project#9'), unlisted('porelo-project#9')],
      },
      'a story': {
        'stories': stories,
        'unlisted': [unlisted('porelo-project#1')],
      },
      'an issue of a story': {
        'stories': stories,
        'unlisted': [unlisted('porelo-project#2')],
      },
    };
    final read = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(
      boardEvent(
        'r1',
        more: {
          'stories': stories,
          'unlisted': [unlisted('porelo-project#9')],
        },
      ),
    );
    expect((await read).unlisted.single.id, 'porelo-project#9', reason: 'an issue the board holds nowhere else');
    for (final MapEntry(key: name, value: more) in boards.entries) {
      final opened = streams.opened.length;
      final bad = source.tracker.watchStories('demo').first;
      await untilHolds(() => streams.opened.length > opened, 'the stream for $name');
      streams.opened.last.add(boardEvent('r1', more: more));
      expect((await refusalOf(bad)).name, 'BadAnswer', reason: name);
    }
  });

  // Harm: who opened an issue offered to add never reaches the screen, or a text that is no login is shown as one.
  test('an offered issue\'s author and association are read, and one of no login\'s form ends the watch', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    Map<String, Object?> authored(String login, String association) => {
      'unlisted': [
        {
          'version': servedVersion,
          'id': 'porelo-project#9',
          'repository': 'porelo-project',
          'title': 'Made by hand',
          'kind': 'issue',
          'link': 'https://github.com/porelo-ai/porelo-project/issues/9',
          'author': login,
          'authorAssociation': association,
        },
      ],
    };
    final read = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    streams.opened.last.add(boardEvent('r1', more: authored('a-person', 'contributor')));
    final issue = (await read).unlisted.single;
    expect(issue.author, 'a-person');
    expect(issue.authorAssociation, 'contributor');

    final bad = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.length > 1, 'the second stream');
    streams.opened.last.add(boardEvent('r1', more: authored('a person\nowner', 'none')));
    expect((await refusalOf(bad)).name, 'BadAnswer');

    final forged = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.length > 2, 'the third stream');
    streams.opened.last.add(boardEvent('r1', more: authored('a-person', 'none\nowner')));
    expect((await refusalOf(forged)).name, 'BadAnswer', reason: 'a standing is one word');

    // Harm: the person has no board at all, for one word a later planner knows and this screen does not.
    final later = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.length > 3, 'the fourth stream');
    streams.opened.last.add(boardEvent('r1', more: authored('a-person', 'guest')));
    expect((await later).unlisted.single.authorAssociation, 'guest');
  });

  // Harm: an id past its bound would go back to the planner as an endless header.
  test('an event id longer than 200 characters ends the watch', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final watched = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');

    streams.opened.last.add(utf8.encode('id:${'r' * 201}\n'));

    expect((await refusalOf(watched)).name, 'BadAnswer');
  });

  // Harm: a revision at the bound the description allows would end the live board.
  test('a revision of exactly 200 characters is followed as the board\'s id', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final watched = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');

    streams.send('f' * 200);

    expect((await watched).revision, 'f' * 200, reason: 'the bound is 200 characters, inclusive');
  });

  // Harm: a refusal too large to read is retried for ever instead of being said.
  test('a 503 answer past the bound ends the watch', () async {
    final (planner, source) = await startedSources(maxBody: 4096, backoff: Duration.zero);
    final streams = HttpStreams(planner);
    final errors = <Object>[];
    final ended = Completer<void>();
    source.tracker.watchStories('demo').listen((_) {}, onError: errors.add, onDone: ended.complete);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/events'] = () => HttpReply(503, 'x' * 5000, 'text/plain');

    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect((errors.single as PlanningRefusal).name, 'AnswerTooLarge');
  });

  // Harm: the window learns its planner is gone long after the bound it was promised.
  test('the wait before the last attempt never runs past the silence bound', () async {
    final (planner, source) = await startedSources(
      silence: const Duration(milliseconds: 300),
      backoff: const Duration(milliseconds: 250),
      backoffMost: const Duration(seconds: 2),
    );
    final streams = HttpStreams(planner);
    final ended = Completer<void>();
    source.tracker.watchStories('demo').listen((_) {}, onError: (_) {}, onDone: ended.complete);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    planner.routes['GET /projects/demo/events'] = () => HttpReply(503, 'stopping', 'text/plain');

    final lost = DateTime.now();
    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect(DateTime.now().difference(lost).inMilliseconds, lessThan(600), reason: 'the 300 ms bound and one attempt');
  });

  // Harm: a large retries factor stretching the reconnect wait past the silence it waits within, so a stream lost for
  // a moment is never opened again before the board is told as gone.
  test('a stream lost under a large retries factor is opened again within the silence', () async {
    final planner = HttpPlanner();
    await planner.start();
    addTearDown(planner.stop);
    final source = HttpSources(
      planner.open,
      silence: const Duration(milliseconds: 600),
      limits: PlanningLimits(retries: 100),
    );
    addTearDown(source.close);
    final streams = HttpStreams(planner);
    final ended = Completer<void>();
    source.tracker.watchStories('demo').listen((_) {}, onError: (_) {}, onDone: ended.complete);
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
    final again = <DateTime>[];
    planner.routes['GET /projects/demo/events'] = () {
      again.add(DateTime.now());
      return HttpReply(503, 'stopping', 'text/plain');
    };

    final lost = DateTime.now();
    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5));

    expect(source.connection.backoff, const Duration(seconds: 100), reason: 'the first wait times the retries factor');
    expect(again, isNotEmpty, reason: 'the stream opened again');
    expect(
      again.first.difference(lost).inMilliseconds,
      lessThan(500),
      reason: 'the first try again well within the 600 ms silence',
    );
  });

  // Harm: one endless event fills the window's memory.
  test('an event past the bound ends the watch', () async {
    final (planner, source) = await startedSources(maxBody: 4096);
    final streams = HttpStreams(planner, first: false);
    final watched = source.tracker.watchStories('demo').first;
    await untilHolds(() => streams.opened.isNotEmpty, 'the stream');

    streams.opened.last.add(utf8.encode('event:board\ndata:'));
    for (var chunk = 0; chunk < 8; chunk++) {
      streams.opened.last.add(List.filled(1024, 120));
    }

    expect((await refusalOf(watched)).name, 'AnswerTooLarge');
  });

  // Harm: a board the window closed keeps a connection and calls the planner for ever.
  test('a watch cancelled closes its connection and calls no more', () async {
    // A short silence bound, so a watch left running would open the stream again within the wait below.
    final (planner, source) = await startedSources(silence: const Duration(milliseconds: 100), backoff: Duration.zero);
    final streams = HttpStreams(planner);
    final revisions = <String>[];
    final watching = source.tracker.watchStories('demo').listen((reply) => revisions.add(reply.revision));
    await untilHolds(() => revisions.isNotEmpty, 'the first board');

    await watching.cancel();
    // The server notices a closed connection when it writes, as the planner's keep-alive does.
    streams.opened.last.add(utf8.encode(': keep-alive\n\n'));
    await untilHolds(() => planner.connections == 0, 'the connection closed');
    final calls = planner.calls.length;
    await Future<void>.delayed(const Duration(milliseconds: 300));

    expect(planner.calls.length, calls, reason: 'no reconnect after the cancel');
    expect(streams.opened, hasLength(1));
  });

  // Harm: a write the caller was told was not sent is sent after all, once the socket the window was slow to open
  // arrives, and that socket stays open for good.
  test('a socket that opens after its call timed out gets nothing written and is destroyed', () async {
    final server = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(server.close);
    final received = <int>[];
    final ended = Completer<void>();
    server.listen((socket) {
      socket.listen(received.addAll, onDone: ended.complete, onError: (Object _) {});
    });
    final opening = Completer<Socket>();
    final source = HttpSources(() => opening.future, timeout: const Duration(milliseconds: 300));
    addTearDown(source.close);

    final refusal = await refusalOf(
      source.tracker.saveMoves(
        'demo',
        const [Move(story: 'ST1', to: 'Finished')],
        sentSeen,
        digest: sentDigest,
      ),
    );
    opening.complete(await Socket.connect(server.address, server.port));
    await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the late socket stayed open'));

    expect(refusal.name, 'PlannerUnreachable', reason: 'nothing was sent as far as the caller was told');
    expect(received, isEmpty, reason: 'the late socket carried no request');
  });

  // Harm: a watch that timed out opening its stream opens it anyway later, and holds an unread stream for good.
  test('a watch whose socket opens late after its timeout gets nothing written and the socket is destroyed', () async {
    final server = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(server.close);
    final received = <int>[];
    final ended = Completer<void>();
    server.listen((socket) {
      socket.listen(received.addAll, onDone: ended.complete, onError: (Object _) {});
    });
    final opening = Completer<Socket>();
    final source = HttpSources(() => opening.future, timeout: const Duration(milliseconds: 300));
    addTearDown(source.close);

    final refusal = await refusalOf(source.tracker.watchStories('demo').first);
    opening.complete(await Socket.connect(server.address, server.port));
    await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the late socket stayed open'));

    expect(refusal.name, anyOf('PlannerUnreachable', 'TimedOut'));
    expect(received, isEmpty, reason: 'the late socket carried no request');
  });

  // Harm: a window that cannot connect at all leaves the board looking live for the whole silence bound.
  test('a watch whose stream the window cannot open at all ends at once, after a board too', () async {
    final (planner, _) = await startedSources();
    final streams = HttpStreams(planner);
    var offered = true;
    final refusing = HttpSources(() async {
      if (offered) return planner.open();
      throw const BlockRefusal('NotOffered', 'this window cannot connect', notOffered: true);
    }, backoff: Duration.zero);
    addTearDown(refusing.close);
    final revisions = <String>[];
    final errors = <Object>[];
    final ended = Completer<void>();
    refusing.tracker
        .watchStories('demo')
        .listen((reply) => revisions.add(reply.revision), onError: errors.add, onDone: ended.complete);
    await untilHolds(() => revisions.isNotEmpty, 'the first board');
    offered = false;

    await streams.end();
    await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the watch kept retrying'));

    expect((errors.single as PlanningRefusal).notOffered, isTrue, reason: 'the refusal that ended it is the window\'s');
  });

  // Harm: a source whose connection the window let go keeps its watches retrying on a closed client for the whole
  // silence bound.
  test('closing the source ends its open watches at once with the planner unreachable', () async {
    final (planner, source) = await startedSources();
    HttpStreams(planner);
    final revisions = <String>[];
    final errors = <Object>[];
    final ended = Completer<void>();
    source.tracker
        .watchStories('demo')
        .listen((reply) => revisions.add(reply.revision), onError: errors.add, onDone: ended.complete);
    await untilHolds(() => revisions.isNotEmpty, 'the first board');

    source.close();
    await ended.future.timeout(const Duration(seconds: 5), onTimeout: () => fail('the watch kept retrying'));

    expect((errors.single as PlanningRefusal).name, 'PlannerUnreachable');
  });

  // Harm: the one path from the screen to the planner, a Unix socket the window opens, is never driven as it is, so a
  // difference to loopback TCP breaks the person's board unseen.
  test('a board, a save and a change stream run over a real Unix socket through a connection of the window', () async {
    final folder = await Directory.systemTemp.createTemp('planner-socket-');
    addTearDown(() => folder.delete(recursive: true));
    final planner = HttpPlanner();
    await planner.start(at: InternetAddress('${folder.path}/planner.sock', type: InternetAddressType.unix));
    addTearDown(planner.stop);
    final way = UnixWay(planner);
    final source = HttpSources(way.open);
    addTearDown(source.close);
    final streams = HttpStreams(planner);
    planner.routes['POST /projects/demo/moves'] = () => HttpReply(202, {
      'save': sentSave,
      'items': [
        {'id': 'PR1', 'state': 'QUEUED'},
      ],
    });
    final revisions = <String>[];
    final watching = source.tracker.watchStories('demo').listen((reply) => revisions.add(reply.revision));
    addTearDown(watching.cancel);

    await untilHolds(() => revisions.isNotEmpty, 'the board');
    final saved = await source.tracker.saveMoves(
      'demo',
      const [Move(story: 'ST1', to: 'Finished')],
      sentSeen,
      digest: sentDigest,
    );
    streams.send('r3');
    await untilHolds(() => revisions.length >= 2, 'the change');

    expect(revisions, ['r1', 'r3'], reason: 'the board, then the change over the stream');
    expect(saved.save, sentSave, reason: 'the save was answered over the socket');
    expect(planner.calls.map((call) => call.host), everyElement('localhost'));
    expect(planner.opened, greaterThanOrEqualTo(2), reason: 'each call on a socket of its own');
  });

  // Harm: an item a tracker keeps cannot be opened, or its '#' cuts the path into a fragment the planner never sees.
  test('a story and an issue named by a tracker reference are asked by their encoded path', () async {
    final (planner, source) = await startedSources();
    final carried = issueAnswer('repo#8', 'Backlog');
    planner.routes['GET /projects/demo/stories/repo%237'] = () => HttpReply(200, {
      'revision': 'r1',
      'story': wholeStoryDetail({
        ...storyAnswer('repo#7', 'Backlog'),
        'issues': [carried],
        'description': '',
      }),
    });
    planner.routes['GET /projects/demo/issues/repo%238'] = () => HttpReply(200, {
      'revision': 'r1',
      'issue': wholeIssueDetail({...carried, 'text': '', 'subIssues': <String>[]}),
    });

    final story = await source.tracker.getStory('demo', 'repo#7');
    final issue = await source.tracker.getIssue('demo', 'repo#8');

    expect(planner.targets, containsAll(['GET /projects/demo/stories/repo%237', 'GET /projects/demo/issues/repo%238']));
    expect(story.story.issues.single.id, 'repo#8', reason: 'the story\'s issue under its reference');
    expect(issue.issue.id, 'repo#8', reason: 'the issue under its reference');
    expect(
      () => source.tracker.getIssue('demo', 'repo#08'),
      throwsA(isA<PlanningRefusal>().having((refusal) => refusal.name, 'name', 'InvalidName')),
      reason: 'a reference with a leading zero is no id and is never sent',
    );
  });

  // Harm: an append writes a different story or drops the revision that protects its other issues.
  test('setting a story issue list sends the whole list and board revision to the encoded story path', () async {
    final (planner, source) = await startedSources();
    planner.routes['PUT /projects/demo/stories/repo%237/issues'] = () =>
        HttpReply(200, {'revision': 'r2', 'versions': <String, String>{}});
    expect(await source.tracker.setStoryIssues('demo', 'repo#7', ['PR1', 'B900'], sentSeen), 'r2');
    final call = planner.calls.last;
    expect(call.method, 'PUT');
    expect(call.target, '/projects/demo/stories/repo%237/issues');
    expect(jsonDecode(call.body), {
      'seen': sentSeen,
      'issues': ['PR1', 'B900'],
    });
  });

  // Harm: an add writes another issue, drops the revision that keeps a person's change since, or sends a fixed alias
  // the planner cannot add.
  test('an add of an issue made outside the project sends its reference and the revision, and no alias', () async {
    final (planner, source) = await startedSources();
    planner.routes['POST /projects/demo/items'] = () =>
        HttpReply(200, {'revision': 'r2', 'versions': <String, String>{}});
    expect(await source.tracker.addUnlistedIssue('demo', 'porelo-lib#7', sentSeen), 'r2');
    final call = planner.calls.last;
    expect(call.method, 'POST');
    expect(call.target, '/projects/demo/items');
    expect(jsonDecode(call.body), {'issue': 'porelo-lib#7', 'seen': sentSeen});

    final calls = planner.calls.length;
    await expectLater(source.tracker.addUnlistedIssue('demo', 'PL4', sentSeen), throwsA(isA<PlanningRefusal>()));
    expect(planner.calls, hasLength(calls), reason: 'an alias is refused before it is sent');
  });

  // Harm: a story, its issues or an issue reach the screen without their text, state or criteria.
  test('a story, its issues and an issue arrive as the screen\'s records', () async {
    final (_, source) = await startedSources();

    final story = await source.tracker.getStory('demo', 'ST1');
    final issues = await source.tracker.listStoryIssues('demo', 'ST1');
    final issue = await source.tracker.getIssue('demo', 'PR1');

    expect(story.story.description, 'The story text.');
    expect(story.revision, 'r1');
    expect([for (final each in issues.issues) '${each.id}:${each.state}'], ['PR1:Backlog', 'PR2:Finished']);
    expect(issue.issue.size, 'S');
    expect(issue.issue.whatMustBeTrue, 'It works.', reason: 'the criteria reach the issue view');
  });

  // Harm: an answer the contract does not allow is shown as if sound.
  test('an issue answered without a worker or with one the description does not name is refused', () async {
    final (planner, source) = await startedSources();
    final streams = HttpStreams(planner, first: false);
    final changes = <String, void Function(Map<String, dynamic>)>{
      'no worker': (issue) => issue.remove('worker'),
      'a null worker': (issue) => issue['worker'] = null,
      'a worker in lower case': (issue) => issue['worker'] = 'agent',
      'an unknown worker': (issue) => issue['worker'] = 'NOBODY',
      'a worker that is no text': (issue) => issue['worker'] = 1,
    };
    for (final MapEntry(key: what, value: change) in changes.entries) {
      Map<String, dynamic> changed(Map<String, dynamic> issue) {
        change(issue);
        return issue;
      }

      Map<String, dynamic> issue(String id, String state) => changed(issueAnswer(id, state));
      final story = {
        ...storyAnswer('ST1', 'Backlog'),
        'issues': [issue('PR1', 'Backlog')],
      };
      planner.routes['GET /projects/demo/stories'] = () => HttpReply(200, {
        'revision': 'r1',
        'stories': [story],
      });
      planner.routes['GET /projects/demo/stories/ST1'] = () => HttpReply(200, {
        'revision': 'r1',
        'story': {...story, 'description': 'The story text.', 'descriptionFormat': ''},
      });
      planner.routes['GET /projects/demo/stories/ST1/issues'] = () => HttpReply(200, {
        'revision': 'r1',
        'issues': [issueAnswer('PR2', 'Finished'), issue('PR1', 'Backlog')],
        'next': null,
      });
      planner.routes['GET /projects/demo/issues/PR1'] = () => HttpReply(200, {
        'revision': 'r1',
        'issue': {'textFormat': '', ...issue('PR1', 'Backlog'), 'text': 'The issue text.', 'subIssues': <String>[]},
      });
      planner.routes['POST /projects/demo/issues/PR1/reading'] = () => HttpReply(200, {
        'revision': 'r2',
        'issue': changed(servedReadingIssue(stopped: false)),
        'work': servedContinuationWork(),
        'tasks': <Map<String, dynamic>>[],
      });
      final absent = what == 'no worker';
      final calls = <String, Future<Object?> Function()>{
        'a story': () async => (await source.tracker.getStory('demo', 'ST1')).story.issues.single.worker,
        'a story\'s issues': () async => (await source.tracker.listStoryIssues('demo', 'ST1')).issues.last.worker,
        'an issue': () async => (await source.tracker.getIssue('demo', 'PR1')).issue.worker,
        // The contract names the worker of an issue answered with a decision, so one without any is refused.
        if (!absent)
          'a reading choice': () async => (await source.planner.resolveIssueReading(
            'demo',
            'ST1',
            'PR1',
            2,
            'REVIEW_ANYWAY',
            sentSeen,
          )).issue.worker,
      };
      for (final MapEntry(key: call, value: answer) in calls.entries) {
        expect((await refusalOf(answer())).name, 'BadAnswer', reason: '$call answered with $what is refused');
      }
      final watched = source.tracker.watchStories('demo').first;
      await untilHolds(() => streams.opened.length == changes.keys.toList().indexOf(what) + 1, 'the stream');
      streams.opened.last.add(
        utf8.encode(
          'event:board\nid:r1\ndata:${jsonEncode({
            ...workflowAnswer('r1'),
            'stories': [story],
            'noStory': <Object?>[],
            'attachments': null,
            'repositories': ['porelo-project'],
            'repositoryWarnings': <Object?>[],
            'pendingSaves': <Object?>[],
          })}\n\n',
        ),
      );
      expect((await refusalOf(watched)).name, 'BadAnswer', reason: 'a streamed board with $what ends the watch');
    }
  });

  // Harm: a refusal reaches the screen without its name, so the screen cannot say what the planner said.
  test('a problem answer arrives as a refusal with its name, parameters and detail', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/stories/ST9'] = () =>
        HttpReply.problem('NoSuchStory', {'story': 'ST9'}, 'The project has no such story.', 404);

    final refusal = await refusalOf(source.tracker.getStory('demo', 'ST9'));

    expect(refusal.name, 'NoSuchStory');
    expect(refusal.parameters, {'story': 'ST9'});
    expect(refusal.description, 'The project has no such story.');
  });

  // Harm: an answer that is no refusal of the planner's, such as a proxy's page, is shown in full or taken as one.
  test('another failed answer is refused by its status, with a bounded excerpt of its body', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/stories/ST1'] = () => HttpReply(502, 'x' * 100000, 'text/html');

    final refusal = await refusalOf(source.tracker.getStory('demo', 'ST1'));

    expect(refusal.name, 'Http502');
    expect(refusal.description.length, lessThan(300), reason: 'the body is not echoed beyond a bound');
  });

  // Harm: a planner that is gone leaves the screen waiting, or fails with an error the screen cannot name.
  test('a planner that does not run is refused as unreachable', () async {
    final (planner, source) = await startedSources();
    await planner.stop();

    final refusal = await refusalOf(source.tracker.getStory('demo', 'ST1'));

    expect(refusal.name, 'PlannerUnreachable', reason: 'apart from the planner\'s own Unreachable for a Git remote');
  });

  // Harm: a planner that never answers hangs the screen.
  test('a planner that does not answer in time is refused', () async {
    final (planner, source) = await startedSources(timeout: const Duration(milliseconds: 300));
    final held = Completer<HttpReply>();
    addTearDown(() => held.complete(HttpReply(204)));
    planner.routes['GET /projects/demo/stories/ST1'] = () => held.future;

    final refusal = await refusalOf(source.tracker.getStory('demo', 'ST1'));

    expect(refusal.name, 'TimedOut');
  });

  // Harm: a save that never left the window is told as still saving, and the person leaves a lost change behind.
  test('a planner whose socket does not open in time is refused as unreachable, not as unanswered', () async {
    final source = HttpSources(() => Completer<Socket>().future, timeout: const Duration(milliseconds: 300));
    addTearDown(source.close);

    final refusal = await refusalOf(
      source.tracker.saveMoves(
        'demo',
        const [Move(story: 'ST1', to: 'Finished')],
        sentSeen,
        digest: sentDigest,
      ),
    );

    expect(refusal.name, 'PlannerUnreachable', reason: 'nothing was sent, so nothing can still be saving');
  });

  // Harm: a planner the window cannot connect to is shown as a fault of the board, or without the window's words.
  test('a connect the window refuses is refused in the planner\'s names with the window\'s words', () async {
    for (final (failure, name) in const [
      (BlockConnectFailure.unreachable, 'PlannerUnreachable'),
      (BlockConnectFailure.absent, 'NoPlanner'),
      (BlockConnectFailure.refused, 'PlannerRefused'),
      (BlockConnectFailure.notProven, 'PlannerNotProven'),
    ]) {
      final source = HttpSources(
        () async => throw BlockConnectRefused(failure, failure.name, 'the window\'s own words'),
        machine: 'Build box',
      );
      addTearDown(source.close);

      final refusal = await refusalOf(source.tracker.getStory('demo', 'ST1'));

      expect(refusal.name, name, reason: '$failure');
      expect(refusal.description, contains('Build box'), reason: 'the machine it was asked of');
      expect(refusal.description, contains('the window\'s own words'));
    }
    final notOffered = await refusalOf(
      callPlanner('GET', const [
        'health',
      ], open: () async => throw const BlockRefusal('NotOffered', 'this window cannot connect', notOffered: true)),
    );
    expect(notOffered.name, 'PlannerUnreachable');
    expect(notOffered.notOffered, isTrue, reason: 'a window without connect, said as such');
  });

  // Harm: an endless answer fills the window's memory.
  test('an answer larger than the bound is refused', () async {
    final (_, source) = await startedSources(maxBody: 64);

    final refusal = await refusalOf(source.tracker.planningWorkflow('demo'));

    expect(refusal.name, 'AnswerTooLarge');
  });

  // Harm: a call reaches the planner on a shared connection, through a proxy or under another host than the one the
  // planner takes, so it is refused or answered by whatever listens there.
  test('every call goes on a socket of its own from the window, to the host localhost and its path alone', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/stories/ST9'] = () =>
        HttpReply.problem('NoSuchStory', {'story': 'ST9'}, 'The project has no such story.', 404);

    await source.tracker.planningWorkflow('demo');
    await refusalOf(source.tracker.getStory('demo', 'ST9'));

    expect(planner.calls, isNotEmpty);
    for (final call in planner.calls) {
      expect(call.host, 'localhost', reason: 'the planner takes the host localhost alone');
      expect(call.target, startsWith('/projects/'), reason: 'a path, never an absolute address');
    }
    expect(planner.opened, planner.calls.length, reason: 'each call on a socket the window opened for it');
  });

  // Harm: a compressed answer is inflated in memory far past the bound on what is received.
  test('a compressed answer is not inflated', () async {
    final (planner, source) = await startedSources(maxBody: 64 * 1024);
    final inflated = utf8.encode(jsonEncode({...storiesAnswer('r1'), 'padding': ' ' * (1024 * 1024)}));
    planner.routes['GET /projects/demo/stories/ST1'] = () => HttpReply.raw(
      200,
      gzip.encode(inflated),
      headers: {'content-type': 'application/json', 'content-encoding': 'gzip'},
    );

    final refusal = await refusalOf(source.tracker.getStory('demo', 'ST1'));

    expect(refusal.name, 'BadAnswer', reason: 'the compressed bytes are read as they are, never inflated');
  });

  // Harm: an answer refused for its size keeps its connection open, and enough of them exhaust the window's sockets.
  test('an answer refused for its announced size closes its connection', () async {
    final (planner, source) = await startedSources(maxBody: 64);
    planner.routes['GET /projects/demo/stories/ST1'] = () => HttpReply.raw(
      200,
      const [32],
      headers: {'content-type': 'application/json', 'content-length': 1 << 26},
      more: Stream.periodic(const Duration(milliseconds: 10), (_) => List.filled(4096, 32)).take(3000),
    );

    final refusal = await refusalOf(source.tracker.getStory('demo', 'ST1'));
    for (var wait = 0; wait < 40 && planner.connections > 0; wait++) {
      await Future<void>.delayed(const Duration(milliseconds: 50));
    }

    expect(refusal.name, 'AnswerTooLarge');
    expect(planner.connections, 0, reason: 'the client closed the connection of the unread answer');
  });

  // Harm: a refusal with endless parameters fills the screen and the window's memory.
  test('a refusal keeps at most 16 parameters with short names', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/stories/ST1'] = () => HttpReply.problem(
      'NoSuchStory',
      {'k' * 65: 'long name', for (var each = 0; each < 40; each++) 'p$each': 'v$each'},
      'No such story.',
      404,
    );

    final refusal = await refusalOf(source.tracker.getStory('demo', 'ST1'));

    expect(refusal.parameters.length, 16, reason: 'at most 16 parameters are kept');
    expect(refusal.parameters.keys.where((key) => key.length > 64), isEmpty, reason: 'no long parameter name is kept');
  });

  // Harm: an answer that is not the planner's board, or an empty one, is shown as an empty board.
  test('a read answered without a JSON object and its revision is a bad answer', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/stories/ST1'] = () => HttpReply(200, {'story': storyAnswer('ST1', 'Backlog')});
    planner.routes['GET /projects/demo/stories/ST1/issues'] = () => HttpReply(204);
    planner.routes['GET /projects/demo/issues/PR1'] = () => HttpReply(200, '[]');

    for (final read in [
      () => source.tracker.getStory('demo', 'ST1'),
      () => source.tracker.listStoryIssues('demo', 'ST1'),
      () => source.tracker.getIssue('demo', 'PR1'),
    ]) {
      expect((await refusalOf(read())).name, 'BadAnswer');
    }
  });

  // Harm: a damaged answer is reported as an unreachable planner, and the person looks for the fault in the wrong place.
  test('an answer with a malformed content type is a bad answer', () async {
    final (planner, source) = await startedSources();
    planner.routes['GET /projects/demo/stories/ST1'] = () => HttpReply.raw(
      200,
      utf8.encode('{"revision": "r1"}'),
      headers: {'content-type': 'application/json; charset="x'},
    );

    final refusal = await refusalOf(source.tracker.getStory('demo', 'ST1'));

    expect(refusal.name, 'BadAnswer');
  });

  // Harm: a name such as `..` becomes a path segment and reaches another resource of the planner.
  test('a project, story or issue name outside the description\'s patterns is refused before any call', () async {
    final (planner, source) = await startedSources();

    final refusals = [
      await refusalOf(source.tracker.planningWorkflow('..')),
      await refusalOf(source.tracker.getStory('demo', '..')),
      await refusalOf(source.tracker.listStoryIssues('demo', '.')),
      await refusalOf(source.tracker.getIssue('demo', '../x')),
      await refusalOf(source.tracker.getStory('Demo', 'ST1')),
    ];

    expect([for (final refusal in refusals) refusal.name], everyElement('InvalidName'));
    expect(refusals[1].parameters, {'story': '..'}, reason: 'the refusal names what it refused');
    expect(planner.calls, isEmpty, reason: 'nothing reaches the planner');
  });

  group('a local project\'s directory', () {
    const chosen = '/home/person/planning';
    const standard = '/home/person/.local/share/porelo-planner/items/demo';

    // Harm: the person's choice of directory not kept, or kept for a write the planner checks against items seen.
    test('a directory chosen is sent with an empty seen, and the default as null, the tracker read back', () async {
      final (planner, source) = await startedSources();
      planner.routes['PUT /projects/demo/tracker/items'] = () =>
          HttpReply(200, {'kind': 'local', 'items': chosen, 'default': standard});

      final kept = await source.tracker.setItemsDirectory('demo', chosen, const {});
      await source.tracker.setItemsDirectory('demo', null, const {});

      expect(
        kept.toJson(),
        const Tracker(kind: TrackerKind.local, items: chosen, default_: standard).toJson(),
        reason: 'the tracker the planner answered',
      );
      final sent = [
        for (final call in planner.calls)
          if (call.target == '/projects/demo/tracker/items') '${call.method} ${call.body}',
      ];
      expect(sent, [
        'PUT ${jsonEncode({'directory': chosen, 'seen': <String, String>{}})}',
        'PUT ${jsonEncode({'directory': null, 'seen': <String, String>{}})}',
      ]);
    });

    // Harm: a path outside the planner's rule reaches it, is taken in another form, or hides what it names.
    test(
      'a directory outside the planner\'s rule is refused before anything is sent, in the planner\'s words',
      () async {
        final (planner, source) = await startedSources();
        final refusals = <String, String>{
          '/${'d' * 4095}': planningDirectoryTooLong,
          '/${'ä' * 2048}': planningDirectoryTooLong,
          for (final directory in [
            '',
            'planning',
            '/home/person\nplanning',
            '/a/../b',
            '/a/./b',
            '/a//b',
            '//a',
            '/a/',
            ' /a',
            '/a ',
            '/a\u00a0',
            '/a\u0085b',
            '/a\u009bb',
            '/a\u2028b',
            '/a\u202eb',
            '/a\u2067b',
            'C:/a',
            'C:\\',
            'C:\\Users\\person',
            'C:\\a\\',
            'C:\\a/b',
            '\\\\server\\share',
            '\\\\.\\pipe',
            '\\\\?\\C:\\a',
          ])
            directory: planningDirectoryNotNormal,
        };
        for (final MapEntry(key: directory, value: words) in refusals.entries) {
          final refusal = await refusalOf(source.tracker.setItemsDirectory('demo', directory, const {}));
          expect(refusal.name, 'ItemsDirectoryRefused', reason: 'refused: $directory');
          expect(refusal.description, words, reason: 'the planner\'s words for $directory');
          expect(refusal.parameters, isNot(contains('directory')), reason: 'a path it cannot take is not named');
        }
        for (final directory in ['/', '/${'d' * 4094}', '/home/person/Planung ä']) {
          expect(planningDirectoryFault(directory), isNull, reason: 'taken: $directory');
        }
        expect(planner.targets.where((target) => target.contains('tracker')), isEmpty);
      },
    );

    // Harm: a long refused directory named shortened, so the person and the folder dialog are sent to another one.
    test('a refused directory is named whole, however long, and one that is no path is not named', () async {
      final (planner, source) = await startedSources();
      final long = '/home/person/${'d' * 2000}';
      var named = long;
      planner.routes['PUT /projects/demo/tracker/items'] = () => HttpReply.problem(
        'ItemsDirectoryRefused',
        {'project': 'demo', 'directory': named},
        'The directory does not exist.',
        400,
      );

      final whole = await refusalOf(source.tracker.setItemsDirectory('demo', long, const {}));
      named = 'elsewhere';
      final other = await refusalOf(source.tracker.setItemsDirectory('demo', long, const {}));

      expect(whole.name, 'ItemsDirectoryRefused');
      expect(whole.parameters['directory'], long, reason: 'kept whole');
      expect(whole.description, 'The directory does not exist.', reason: 'the planner\'s words');
      expect(other.parameters, isNot(contains('directory')), reason: 'a parameter that is no path is dropped');
    });

    // Harm: a board read without knowing where it is kept, so a local project's directory cannot be shown or chosen.
    test('a workflow or a streamed board without a tracker it can name is refused as no answer', () async {
      final (planner, source) = await startedSources();
      for (final tracker in <Object?>[
        null,
        {'kind': 'local'},
        {'kind': 'local', 'items': 'planning', 'default': standard},
        {'kind': 'local', 'items': chosen},
        {'kind': 'local', 'items': chosen, 'default': '$standard/'},
        {'kind': 'forge'},
        {'kind': 'git'},
      ]) {
        planner.routes['GET /projects/demo/workflow'] = () =>
            HttpReply(200, {...workflowAnswer(planner.workflowRevision), 'tracker': tracker});
        expect(
          (await refusalOf(source.tracker.planningWorkflow('demo'))).name,
          'BadAnswer',
          reason: 'workflow with $tracker',
        );
      }
      planner.routes['GET /projects/demo/workflow'] = () => HttpReply(200, {
        ...workflowAnswer(planner.workflowRevision),
        'tracker': {'kind': 'local', 'items': chosen, 'default': standard},
      });
      expect(
        (await source.tracker.planningWorkflow('demo')).tracker?.toJson(),
        const Tracker(kind: TrackerKind.local, items: chosen, default_: standard).toJson(),
      );
      planner.routes['GET /projects/demo/workflow'] = () => HttpReply(200, {
        ...workflowAnswer(planner.workflowRevision),
        'tracker': {'kind': 'adapter', 'adapter': 'github', 'displayName': 'GitHub'},
      });
      expect(
        (await source.tracker.planningWorkflow('demo')).tracker?.toJson(),
        const Tracker(kind: TrackerKind.adapter, adapter: 'github', displayName: 'GitHub').toJson(),
      );

      final streams = HttpStreams(planner, first: false);
      final watched = source.tracker.watchStories('demo').first;
      await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
      streams.opened.last.add(boardEvent('r1', more: {'tracker': null}));
      expect((await refusalOf(watched)).name, 'BadAnswer', reason: 'a streamed board without a tracker');
    });

    // Harm: a kept directory gone, told as a failed read the person cannot answer, or answered from the default.
    test('a stream whose read refuses the kept directory ends the watch with the refusal naming it', () async {
      final (planner, source) = await startedSources();
      final streams = HttpStreams(planner, first: false);
      final watched = source.tracker.watchStories('demo').first;
      await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
      streams.opened.last.add(
        loadEvent({
          'state': 'failed',
          'problem': 'ItemsDirectoryRefused',
          'failure': 'The directory does not exist.',
          'parameters': {'project': 'demo', 'directory': chosen},
        }),
      );
      final refusal = await refusalOf(watched);
      expect(refusal.name, 'ItemsDirectoryRefused');
      expect(ItemsDirectoryHeader.refusedOf(refusal), (
        directory: chosen,
        words: 'The directory does not exist.',
      ), reason: 'the planner\'s phrase, not the description built around it');
    });

    // Harm: a kept directory moved away after the first board is not told with its directory, or a parameter the
    // planner streamed outside the rule or past its bound reaches the screen.
    test('a read refused after the first board is told with its directory in the rule and bounded words', () async {
      final (planner, source) = await startedSources(backoff: Duration.zero);
      final streams = HttpStreams(planner);
      final watch = source.tracker.watchStories('demo') as PlanningWatch;
      final revisions = <String>[];
      final watching = watch.listen((reply) => revisions.add(reply.revision));
      addTearDown(watching.cancel);
      await untilHolds(() => revisions.isNotEmpty, 'the first board');

      streams.opened.last.add(
        loadEvent({
          'state': 'failed',
          'problem': 'ItemsDirectoryRefused',
          'failure': 'The directory does not exist.',
          'parameters': {'directory': chosen, 'note': 'x' * 5000},
        }),
      );
      await untilHolds(() => watch.readFailed.value != null, 'the failed read told');
      final told = watch.readFailed.value!;
      expect(ItemsDirectoryHeader.refusedOf(told), (directory: chosen, words: 'The directory does not exist.'));
      expect((told.parameters['note'] as String).length, lessThanOrEqualTo(1003), reason: 'bounded');

      streams.send('r2');
      await untilHolds(() => revisions.length == 2, 'the next board');
      streams.opened.last.add(
        loadEvent({
          'state': 'failed',
          'problem': 'ItemsDirectoryRefused',
          'failure': 'x' * 5000,
          'parameters': {'directory': '/a/\u202e/b'},
        }),
      );
      await untilHolds(() => watch.readFailed.value != null, 'the second failed read told');
      expect(watch.readFailed.value!.parameters, isNot(contains('directory')), reason: 'outside the rule');
      expect((watch.readFailed.value!.parameters['failure'] as String).length, lessThanOrEqualTo(1003));
    });
  });

  group('a board over the planner\'s stream', () {
    Map<String, dynamic> issue(String id, String state) => {...issueAnswer(id, state), 'version': servedVersion};
    // The story follows its first issue, as the planner derives a story's state; the screen cannot.
    Map<String, Object?> boardAt(String revision, {String first = 'Backlog', bool hung = false}) => boardDocument(
      revision,
      [
        {
          ...storyAnswer('ST1', first),
          'version': servedVersion,
          'issues': [issue('PR1', first), if (hung) issue('PR9', 'Backlog')],
        },
      ],
      [if (!hung) issue('PR9', 'Backlog')],
    );
    late Map<String, Object?> held;
    // Whether the planner shows a save on its stream, as it does.
    late bool shows;
    late HttpStreams streams;

    /// A board on a planner that holds one story and one issue in no story, answers every read from what it holds and
    /// takes a move of PR1 into Finished and a hang of PR9 into ST1.
    Future<(HttpPlanner, ProjectBoard)> opened(Duration readWait) async {
      final (planner, source) = await startedSources();
      streams = HttpStreams(planner, first: false);
      held = boardAt('r1');
      shows = true;
      HttpReply saved(Map<String, Object?> next, Map<String, Object?> answer, {int status = 200}) {
        held = next;
        if (shows) streams.opened.last.add(wholeEvent(held));
        return HttpReply(status, {if (status == 200) 'revision': held['revision'], ...answer});
      }

      planner.routes['GET /projects/demo/workflow'] = () => HttpReply(200, workflowAnswer(held['revision'] as String));
      planner.routes['GET /projects/demo/stories'] = () =>
          HttpReply(200, {'revision': held['revision'], 'stories': held['stories'], 'next': null});
      planner.routes['GET /projects/demo/issues'] = () =>
          HttpReply(200, {'revision': held['revision'], 'issues': held['noStory'], 'next': null});
      planner.routes['POST /projects/demo/work/moves'] = () => HttpReply(200, {'runs': <Object>[]});
      planner.routes['POST /projects/demo/moves/preview'] = () => HttpReply(200, {
        'revision': held['revision'],
        'digest': sentDigest,
        'targets': [
          {'id': 'PR1', 'version': servedVersion},
        ],
        'issues': <Object?>[],
        'stories': <Object?>[],
        'warnings': <Object?>[],
      });
      planner.routes['POST /projects/demo/moves'] = () => saved(boardAt('r2', first: 'Finished'), {
        'save': sentSave,
        'items': [
          {'id': 'PR1', 'state': 'QUEUED'},
        ],
      }, status: 202);
      planner.routes['PUT /projects/demo/stories/ST1/issues'] = () =>
          saved(boardAt('r3', first: 'Finished', hung: true), const {'versions': <String, String>{}});
      final board = ProjectBoard(source.tracker, 'demo', readWait: readWait)..runs.planner = source.planner;
      addTearDown(board.dispose);
      await untilHolds(() => streams.opened.isNotEmpty, 'the stream');
      streams.opened.last.add(wholeEvent(held));
      await untilHolds(() => board.live && board.snapshot != null, 'the first board');
      return (planner, board);
    }

    // The work rules are no part of the board: the runs' source reads them beside it once a connection.
    Iterable<String> reads(HttpPlanner planner) =>
        planner.targets.where((target) => target.startsWith('GET ') && target != 'GET /projects/demo/work/rules');

    // Harm: every save costs a read of the whole story list and of the issues in no story beside the stream that
    // brings both, which on a large board holds the planner and the person's next move for seconds.
    test('a move and a hang are shown from the stream, with no read beside it', () async {
      // A deadline long past any socket's scheduling, so no read beside the stream starts while the test runs; that the
      // end of a wait cancels its deadline is shown under fake time.
      final (planner, board) = await opened(const Duration(seconds: 5));
      expect(board.noStory.map((issue) => issue.id), ['PR9'], reason: 'named by the board itself');

      await board.moveIssue('PR1', 'Finished');
      await untilHolds(() => board.stories.single.state == 'Finished', 'the moved board');
      await board.hangIssue('PR9', 'ST1');
      await untilHolds(() => board.snapshot?.revision == 'r3', 'the board with the issue hung in');

      expect(board.moveProblem, isNull);
      expect(board.noStory, isEmpty);
      expect(board.stories.single.issues.map((issue) => '${issue.id}:${issue.state}'), [
        'PR1:Finished',
        'PR9:Backlog',
      ], reason: 'the board the planner holds');
      expect(reads(planner), ['GET /projects/demo/events'], reason: 'the stream alone');
    });

    // Harm: a save whose board the stream never brings shows as saving for good, or the window pages the board beside
    // its stream for it.
    test('a save whose board does not come opens the stream anew once after the deadline, and pages nothing', () async {
      final (planner, board) = await opened(const Duration(seconds: 1));
      shows = false;

      await board.moveIssue('PR1', 'Finished');
      expect(board.moveProblem, isNull);
      expect(board.pending.keys, ['issue PR1'], reason: 'its save is out until a board shows it written');
      expect(board.stories.single.state, 'Backlog', reason: 'the story\'s state comes only with the planner\'s board');
      expect(reads(planner), ['GET /projects/demo/events'], reason: 'nothing is read before the deadline');

      await untilHolds(() => streams.opened.length == 2, 'the stream opened anew after the deadline');
      // The new stream's first board is whole, as the planner sends it.
      streams.opened.last.add(wholeEvent(held));
      await untilHolds(() => board.stories.single.state == 'Finished', 'the board of the stream opened anew');
      await untilHolds(() => board.pending.isEmpty, 'the save shown written');
      // A second deadline's time: the stream is opened once more only, and no board is read beside it.
      await Future<void>.delayed(const Duration(milliseconds: 1500));
      expect(board.noStory.map((issue) => issue.id), ['PR9'], reason: 'the whole board names them too');
      expect(board.moveProblem, isNull);
      expect(reads(planner).where((target) => target.contains('/events')), hasLength(2));
      expect(reads(planner).where((target) => target.contains('/stories')), isEmpty);
      expect(reads(planner).where((target) => target.contains('/issues')), isEmpty);
    });
  });
}

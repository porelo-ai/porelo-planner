import 'dart:async';

import '../board_models.dart';
import '../../shared/reading.dart';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../planning_board.dart';
import '../planning_detail.dart';
import 'board_places.dart';
import 'planning_detail_widgets.dart';
import 'planning_text.dart';
import '../../shared/ui/style.dart';
import '../../shared/task_role.dart';

/// The issue as one page: a header of who and where, its text on the left, a panel of what it links to on the right.
class BoardIssueView extends StatelessWidget {
  /// Keeps navigation on the issue's original provider.
  const BoardIssueView({
    required this.detail,
    required this.onStory,
    required this.onIssue,
    required this.openLink,
    this.onIssueOf,
    this.places = const NoPlaces(),
    super.key,
  });

  /// The retained reads.
  final ItemDetail detail;

  /// Returns to the owning story.
  final ValueChanged<String> onStory;

  /// Opens a sub-issue on this issue's original provider and project.
  final ValueChanged<String> onIssue;

  /// Opens another story's issue, such as one this issue waits on; without it, such an issue is named, not linked.
  final void Function(String story, String issue)? onIssueOf;

  /// What fills the places of the page; each is empty without it.
  final BoardPlaces places;

  /// Opens a web address in the person's browser.
  final Future<void> Function(Uri) openLink;

  /// The width from which the details panel stands beside the text rather than below it.
  static const double twoColumns = 840;

  /// The details panel's width beside the text.
  static const double panel = 340;

  @override
  Widget build(BuildContext context) {
    final reply = detail.issue;
    final issue = reply?.issue;
    if (reply == null || issue == null) {
      return detail.loading || detail.issueProblem != null
          ? const SizedBox.shrink()
          : const Text('Issue not reported.');
    }
    // A closed issue whose file is gone is answered from its index row alone.
    final settled = reply.textReported && reply.text.isEmpty && detail.board.state(issue.state)?.kind == 'CLOSED';
    final text = _header(context, reply, issue, settled);
    final details = _details(context, reply, issue);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: Space.wide,
      children: [
        _top(context, reply, issue),
        LayoutBuilder(
          builder: (context, constraints) => constraints.maxWidth >= twoColumns
              ? Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  spacing: Space.wide,
                  children: [
                    Expanded(child: text),
                    SizedBox(width: panel, child: details),
                  ],
                )
              : Column(crossAxisAlignment: CrossAxisAlignment.stretch, spacing: Space.wide, children: [text, details]),
        ),
      ],
    );
  }

  /// The id, repository, project and title; the state, size, priority and worker as chips; the revision to copy.
  Widget _top(BuildContext context, IssueDetail reply, BoardIssue issue) {
    final theme = Theme.of(context);
    final muted = theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final board = detail.board;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: Space.small,
      children: [
        Wrap(
          spacing: Space.small,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            Text(
              planningShown(issue.id, multiline: false),
              style: theme.textTheme.labelLarge?.copyWith(fontFamily: 'monospace'),
            ),
            Text(planningValue(issue.repository), style: muted),
            Text('·', style: muted),
            Text('Project ${board.project}', style: muted),
            Text('·', style: muted),
            Text('From ${board.tracker.label}', style: muted),
          ],
        ),
        Text(planningValue(issue.title), style: theme.textTheme.headlineSmall),
        Wrap(
          spacing: Space.small,
          runSpacing: Space.small,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            Chip(key: const Key('planning-issue-state'), label: Text(planningValue(issue.state))),
            ?planningWarningMark(issue.warnings, key: const Key('planning-issue-warned')),
            Chip(label: Text('Size ${planningValue(issue.size)}')),
            Chip(
              key: const Key('planning-issue-priority'),
              label: Text('Priority ${planningShown(issue.priority ?? '—', multiline: false)}'),
            ),
            Chip(
              key: const Key('planning-issue-worker'),
              label: Wrap(
                spacing: Space.small,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  Text('Worker: ${planningWorker(issue.worker)}'),
                  if (issue.parent == null && issue.worker != null) _workerSwitch(issue),
                ],
              ),
            ),
            ?planningLabels(issue.id, issue.labels),
            BoardLabelsEdit(
              item: issue.id,
              labels: issue.labels,
              unavailable: detail.labelsSaving ? board.waitingWords : board.labelsUnavailable(issue.id, story: false),
              onSave: (labels) => unawaited(detail.setLabels(issue.id, labels, story: false)),
            ),
            BoardWebLink(link: issue.link, label: 'Open issue', openLink: openLink),
            if (planningShown(reply.revision, multiline: false).trim() case final revision when revision.isNotEmpty)
              _revision(context, revision),
          ],
        ),
        if (detail.workerProblem case final problem?)
          Text(
            problem,
            key: const Key('planning-worker-problem'),
            style: problem == detail.board.saveUntold ? null : TextStyle(color: theme.colorScheme.error),
          ),
        if (detail.labelsProblem case final problem?)
          Text(
            problem,
            key: const Key('planning-labels-problem'),
            style: problem == detail.board.saveUntold ? null : TextStyle(color: theme.colorScheme.error),
          ),
        const Divider(),
      ],
    );
  }

  /// The cleaned revision in seven characters, the whole of it in its tooltip and on the clipboard.
  Widget _revision(BuildContext context, String revision) {
    final shown = revision;
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        Text('Revision ', style: Theme.of(context).textTheme.bodySmall),
        Tooltip(
          message: shown,
          child: Text(
            shown.length > planningRevisionShown ? shown.substring(0, planningRevisionShown) : shown,
            key: const Key('planning-revision'),
            style: const TextStyle(fontFamily: 'monospace'),
          ),
        ),
        IconButton(
          key: const Key('planning-revision-copy'),
          tooltip: 'Copy revision',
          iconSize: PlanningStyle.rowIcon,
          icon: const Icon(Icons.copy),
          // The whole revision, never the shortened one, which may name another commit; cleaned, since a pasted
          // line break or direction character would act where it is pasted.
          onPressed: () => unawaited(Clipboard.setData(ClipboardData(text: revision))),
        ),
      ],
    );
  }

  /// What must be true as flowing text and the issue's own text as its format, then its last reading and sub-agents.
  Widget _header(BuildContext context, IssueDetail reply, BoardIssue issue, bool settled) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    spacing: Space.wide,
    children: [
      _part(context, 'What must be true', [
        if (settled)
          const Text('Settled; its text was removed when it was finished.')
        else if (!reply.criteriaReported)
          Text(
            reply.criteriaSupplied ? 'Acceptance criteria not reported completely' : 'Acceptance criteria not reported',
          )
        else if (reply.whatMustBeTrue.every((text) => text.trim().isEmpty))
          const Text('No acceptance criteria.')
        else
          for (final text in reply.whatMustBeTrue.where((text) => text.trim().isNotEmpty))
            BoardText(text: text, format: reply.textFormat, openLink: openLink),
      ]),
      // A settled issue's file is gone and an unreported text is said nowhere, so neither leaves an empty box.
      if (!settled &&
          reply.textReported &&
          planningWithoutHeading(
            reply.text,
            issue.id,
            reply.textFormat,
            whatMustBeTrueShown: _whatMustBeTrueShown(reply),
          ).trim().isNotEmpty)
        _part(context, 'Description', [
          Card(
            margin: EdgeInsets.zero,
            child: Padding(
              padding: const EdgeInsets.all(Space.wide),
              child: BoardText(
                key: const Key('planning-issue-text'),
                text: planningWithoutHeading(
                  reply.text,
                  issue.id,
                  reply.textFormat,
                  whatMustBeTrueShown: _whatMustBeTrueShown(reply),
                ),
                format: reply.textFormat,
                openLink: openLink,
              ),
            ),
          ),
        ]),
      ...places.issueSections(context, detail, issue),
      planningSection(context, 'Sub-agents', [
        if (!reply.subAgentsReported)
          Text(reply.subAgentsSupplied ? 'Sub-agents not reported completely' : 'Sub-agents not reported')
        else if (reply.subAgents.isEmpty)
          const Text('No sub-agents.'),
        for (final agent in reply.subAgents) ...[
          Text('${planningValue(agent.name)} · ${planningRoleText(agent.role)}'),
          Text('Agent: ${planningValue(agent.agent)} · Model: ${planningValue(agent.model)}'),
          SelectableText(planningValue(agent.brief)),
        ],
      ]),
    ],
  );

  Widget _part(BuildContext context, String title, List<Widget> children) {
    final theme = Theme.of(context);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: Space.small,
      children: [
        Text(
          title.toUpperCase(),
          style: theme.textTheme.labelMedium?.copyWith(color: theme.colorScheme.onSurfaceVariant, letterSpacing: 0.8),
        ),
        ...children,
      ],
    );
  }

  /// One panel of what the issue links to: its story, its waits, its sub-issues, its repository and its work.
  Widget _details(BuildContext context, IssueDetail reply, BoardIssue issue) {
    final theme = Theme.of(context);
    final owner = _ownerOf(issue.id);
    Widget link(String id, VoidCallback? open, {Key? key}) => open == null
        ? Text(planningShown(id, multiline: false))
        : InkWell(
            key: key,
            onTap: open,
            child: Text(planningShown(id, multiline: false), style: TextStyle(color: theme.colorScheme.primary)),
          );
    // An issue opens under the story the board holds it in; without a way to name that story, only under this page's.
    VoidCallback? openIssue(String id) {
      final story = _ownerOf(id);
      if (story == null) return null;
      final opener = onIssueOf;
      if (opener != null) return () => opener(story, id);
      return story == detail.storyId ? () => onIssue(id) : null;
    }

    final rows = <(String, List<Widget>)>[
      (
        'Story',
        [
          if (owner == null)
            const Text('Not reported')
          else
            link(owner, () => onStory(owner), key: const Key('planning-owner-story')),
        ],
      ),
      (
        'Blocked by',
        [
          if (!issue.blockedByReported)
            const Text('Not reported')
          else if (issue.blockedBy.isEmpty)
            const Text('None')
          else
            for (final id in issue.blockedBy)
              Wrap(
                spacing: Space.small,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  link(id, openIssue(id), key: Key('planning-blocked-by $id')),
                  if (_issue(id) case final waited?)
                    Text(planningValue(waited.state), style: theme.textTheme.bodySmall),
                ],
              ),
        ],
      ),
      (
        'Waits on',
        [
          if (!issue.waitsOnReported)
            const Text('Not reported')
          else if (issue.waitsOn.isEmpty)
            const Text('None')
          else
            for (final wait in issue.waitsOn)
              Wrap(
                spacing: Space.small,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  Text(planningShown(wait.spoken, multiline: false), key: Key('planning-waits-on ${wait.spoken}')),
                  Text(wait.stateSpoken, style: theme.textTheme.bodySmall),
                  if (wait.link case final link?) BoardWebLink(link: link, label: 'Open', openLink: openLink),
                ],
              ),
        ],
      ),
      // An id has one dot at most, so a sub-issue has no sub-issues of its own; its parent stands in their place.
      if (issue.parent case final parent?)
        ('Parent', [link(parent, openIssue(parent), key: Key('planning-parent $parent'))])
      else
        (
          'Sub-issues',
          [
            if (!reply.subIssuesReported)
              const Text('Not reported completely')
            else if (reply.subIssues.isEmpty)
              const Text('None'),
            for (final id in reply.subIssues) link(id, () => onIssue(id), key: Key('planning-sub-issue $id')),
          ],
        ),
      ('Repository', [Text(planningValue(issue.repository))]),
      if (places.issueWork(context, detail, issue, story: owner) case final work?) ('Work', work),
    ];
    return Card(
      key: const Key('planning-issue-details'),
      margin: EdgeInsets.zero,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: Space.wide, vertical: Space.small),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            for (final (index, (label, values)) in rows.indexed) ...[
              if (index > 0) const Divider(height: 1),
              Padding(
                padding: const EdgeInsets.symmetric(vertical: Space.normal),
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    SizedBox(
                      width: 104,
                      child: Text(label, style: TextStyle(color: theme.colorScheme.onSurfaceVariant)),
                    ),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        spacing: Space.tight,
                        children: values,
                      ),
                    ),
                  ],
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }

  /// The issue as the board holds it under one of its stories, if any.
  BoardIssue? _issue(String id) =>
      detail.board.stories.expand((story) => story.issues).where((item) => item.id == id).firstOrNull;

  /// The story on the board that holds the issue, if any.
  String? _ownerOf(String id) => detail.board.stories
      .where((story) => story.id.isNotEmpty && story.issues.any((item) => item.id == id))
      .firstOrNull
      ?.id;

  Widget _workerSwitch(BoardIssue issue) {
    final unavailable = detail.workerSaving ? detail.board.waitingWords : detail.board.workerUnavailable(issue);
    final next = issue.byHand ? IssueWorker.agent : IssueWorker.manual;
    return Tooltip(
      message: planningShown(
        unavailable ?? 'Let ${next == IssueWorker.manual ? 'a person' : 'an agent'} work ${issue.id}',
        multiline: false,
      ),
      child: TextButton(
        key: const Key('planning-worker-switch'),
        onPressed: unavailable == null ? () => unawaited(detail.setWorker(next)) : null,
        child: Text(
          detail.board.looksUpSave('setWorker') ? 'Looking up the save…' : 'Switch to ${planningWorker(next)}',
        ),
      ),
    );
  }
}

/// How many characters of a revision the issue page shows; the tooltip and the copy carry the whole.
const planningRevisionShown = 7;

/// A Markdown [text] without what the page already shows: a first heading that opens with the issue's [id], the fenced
/// JSON head right below it, and, when [whatMustBeTrueShown], the paragraph opening with `**What must be true.**`; any
/// other text, heading or format stays whole.
String planningWithoutHeading(String text, String id, String format, {bool whatMustBeTrueShown = false}) {
  if (format != 'MARKDOWN') return text;
  var rest = _withoutHeadingAndHead(text.replaceAll('\r\n', '\n'), id);
  if (whatMustBeTrueShown) rest = rest.replaceFirst(_whatMustBeTrueParagraph, '');
  return rest;
}

final _jsonHead = RegExp(r'^(?:[ \t]*\n)*(`{3,})json[ \t]*\n(?:[\s\S]*?\n)?\1(?:\n|$)');
// The paragraph ends at a blank line or at a line opening a heading, a list item or a fence.
final _whatMustBeTrueParagraph = RegExp(
  r'(?:^|(?<=\n))\*\*What must be true\.\*\*.*'
  r'(?:\n(?![ \t]*(?:\n|$))(?![ \t]{0,3}(?:#{1,6}(?:[ \t]|$)|[-*+][ \t]|\d+[.)][ \t]|`{3,}|~{3,})).*)*'
  r'(?:\n[ \t]*(?=\n))*\n?',
);

String _withoutHeadingAndHead(String text, String id) {
  if (id.isEmpty) return text;
  final match = RegExp(r'^\s*#[ \t]+([^\n]*)\n?').firstMatch(text);
  if (match == null || !RegExp('^${RegExp.escape(id)}(?![A-Za-z0-9._-])').hasMatch(match.group(1)!)) return text;
  final rest = text.substring(match.end);
  return rest.replaceFirst(_jsonHead, '');
}

/// Whether the page shows What must be true from [reply] above the Description.
bool _whatMustBeTrueShown(IssueDetail reply) =>
    reply.criteriaReported && reply.whatMustBeTrue.any((text) => text.trim().isNotEmpty);

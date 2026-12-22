/// The stories and issues of the board that can join a plan, and the picker that chooses them: a word search over
/// the stories, each with its issues, and a group `No story` with the issues of no story.
library;

import 'package:flutter/material.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue, PlanDraftIssue, Story;

import '../board/board_models.dart';

/// An issue of the board that can join a plan.
class PlanCandidateIssue {
  const PlanCandidateIssue({
    required this.id,
    required this.title,
    required this.repository,
    this.size,
    this.priority,
    this.link,
  });

  final String id;
  final String title;
  final String repository;
  final String? size;
  final String? priority;
  final Uri? link;
}

/// A story of the board with the issues of it that can join a plan, or the group of the issues of no story.
class PlanCandidateStory {
  const PlanCandidateStory({required this.id, required this.title, required this.issues, this.link});

  /// The group of the issues of no story, as the board shows them apart from its stories.
  const PlanCandidateStory.noStory(this.issues) : id = '', title = 'No story', link = null;

  /// The story's id; empty for the group of the issues of no story.
  final String id;
  final String title;
  final List<PlanCandidateIssue> issues;
  final Uri? link;

  /// Whether it is the group of the issues of no story.
  bool get noStory => id.isEmpty;

  /// What its line says: the story's id and title, or `No story`.
  String get words => noStory ? title : '$id  $title';

  /// Its key's name in the picker.
  String get keyName => noStory ? 'no story' : id;

  /// Whether every word of [search] stands in its id, its title or one of its issues' ids or titles.
  bool matches(String search) {
    final words = search.toLowerCase().split(RegExp(r'\s+')).where((word) => word.isNotEmpty);
    final text = [
      id,
      title,
      for (final issue in issues) ...[issue.id, issue.title],
    ].join(' ').toLowerCase();
    return words.every(text.contains);
  }
}

/// The stories of [board] with their issues and the issues of no story, each issue the plan [held] does not hold yet;
/// a story or the group without such an issue is left out, the group `No story` last.
List<PlanCandidateStory> planCandidates(BoardSnapshot? board, Set<String> held) {
  PlanCandidateIssue candidate(Issue issue) => PlanCandidateIssue(
    id: issue.id,
    title: issue.title,
    repository: issue.repository,
    size: issue.sizeName.isEmpty ? null : issue.sizeName,
    priority: issue.priority,
    link: Uri.tryParse(issue.address),
  );
  final noStory = [
    for (final issue in board?.noStory ?? const <Issue>[])
      if (!held.contains(issue.id)) candidate(issue),
  ];
  return [
    for (final story in board?.stories ?? const <Story>[])
      if ([
            for (final issue in story.issues)
              if (!held.contains(issue.id)) candidate(issue),
          ]
          case final issues when issues.isNotEmpty)
        PlanCandidateStory(id: story.id, title: story.title, issues: issues, link: Uri.tryParse(story.address)),
    if (noStory.isNotEmpty) PlanCandidateStory.noStory(noStory),
  ];
}

/// The issues [picked] as a draft takes them, in the order [candidates] shows them, each with the story it stands
/// under or none for an issue of no story; an issue under two stories is taken once, with the first, and an issue
/// [candidates] does not show is passed over.
List<PlanDraftIssue> planPicked(List<PlanCandidateStory> candidates, Set<String> picked) {
  final taken = <String>{};
  return [
    for (final story in candidates)
      for (final issue in story.issues)
        if (picked.contains(issue.id) && taken.add(issue.id))
          PlanDraftIssue(issue: issue.id, story: story.noStory ? null : story.id),
  ];
}

/// Lets the person choose stories and issues by words; what is picked stays picked while the words change, until
/// the person clears it. Answers the picked issues' ids, or null when the person cancels.
Future<Set<String>?> planPick(BuildContext context, List<PlanCandidateStory> candidates, Set<String> picked) =>
    showDialog<Set<String>>(
      context: context,
      builder: (context) => _PlanPicker(candidates: candidates, picked: picked),
    );

class _PlanPicker extends StatefulWidget {
  const _PlanPicker({required this.candidates, required this.picked});

  final List<PlanCandidateStory> candidates;
  final Set<String> picked;

  @override
  State<_PlanPicker> createState() => _PlanPickerState();
}

class _PlanPickerState extends State<_PlanPicker> {
  late final Set<String> _picked = {...widget.picked};
  final Set<String> _open = {};
  String _search = '';

  bool? _storyPicked(PlanCandidateStory story) {
    final count = story.issues.where((issue) => _picked.contains(issue.id)).length;
    return count == 0 ? false : (count == story.issues.length ? true : null);
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final muted = theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final shown = widget.candidates.where((story) => story.matches(_search)).toList();
    final stories = widget.candidates.where((story) => !story.noStory && _storyPicked(story) != false).length;
    return AlertDialog(
      key: const Key('plan-pick'),
      title: const Text('Add stories and issues to the plan'),
      content: SizedBox(
        width: 760,
        height: 520,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            TextField(
              key: const Key('plan-pick-search'),
              autofocus: true,
              decoration: const InputDecoration(
                prefixIcon: Icon(Icons.search),
                hintText: 'Words in a story or an issue',
                isDense: true,
              ),
              onChanged: (words) => setState(() => _search = words),
            ),
            const SizedBox(height: 8),
            // A Wrap, so in a narrow window Clear all moves under the count instead of cutting it.
            Wrap(
              alignment: WrapAlignment.spaceBetween,
              crossAxisAlignment: WrapCrossAlignment.center,
              spacing: 8,
              children: [
                Text(
                  '${_count(_picked.length, 'issue')} of ${_count(stories, 'story', 'stories')} picked · '
                  '${shown.length} of ${_count(widget.candidates.length, 'story', 'stories')} shown',
                  key: const Key('plan-pick-count'),
                  style: muted,
                ),
                TextButton(
                  key: const Key('plan-pick-clear'),
                  onPressed: _picked.isEmpty ? null : () => setState(_picked.clear),
                  child: const Text('Clear all'),
                ),
              ],
            ),
            const Divider(height: 1),
            Expanded(
              child: ListView(
                children: [
                  for (final story in shown) ...[
                    Row(
                      children: [
                        Checkbox(
                          key: Key('plan-pick-story ${story.keyName}'),
                          tristate: true,
                          value: _storyPicked(story),
                          onChanged: (_) => setState(() {
                            if (_storyPicked(story) == true) {
                              _picked.removeAll(story.issues.map((issue) => issue.id));
                            } else {
                              _picked.addAll(story.issues.map((issue) => issue.id));
                            }
                          }),
                        ),
                        IconButton(
                          key: Key('plan-pick-open ${story.keyName}'),
                          visualDensity: VisualDensity.compact,
                          iconSize: 18,
                          onPressed: () =>
                              setState(() => _open.contains(story.id) ? _open.remove(story.id) : _open.add(story.id)),
                          icon: Icon(_open.contains(story.id) ? Icons.expand_more : Icons.chevron_right),
                        ),
                        Expanded(
                          child: Text(
                            story.words,
                            style: story.noStory ? const TextStyle(fontStyle: FontStyle.italic) : null,
                          ),
                        ),
                        const SizedBox(width: 8),
                        Text(_count(story.issues.length, 'issue'), style: muted),
                      ],
                    ),
                    if (_open.contains(story.id))
                      for (final issue in story.issues)
                        Padding(
                          padding: const EdgeInsets.only(left: 40),
                          child: Row(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Checkbox(
                                key: Key('plan-pick-issue ${issue.id}'),
                                value: _picked.contains(issue.id),
                                onChanged: (on) =>
                                    setState(() => on == true ? _picked.add(issue.id) : _picked.remove(issue.id)),
                              ),
                              // The issue's words wrap under its id; its size and priority stand on a line below.
                              Expanded(
                                child: Padding(
                                  padding: const EdgeInsets.symmetric(vertical: 4),
                                  child: Column(
                                    crossAxisAlignment: CrossAxisAlignment.start,
                                    children: [
                                      Text('${issue.id}  ${issue.title}'),
                                      Text('${issue.size ?? '–'} · ${issue.priority ?? '–'}', style: muted),
                                    ],
                                  ),
                                ),
                              ),
                            ],
                          ),
                        ),
                  ],
                ],
              ),
            ),
          ],
        ),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('Cancel')),
        FilledButton(
          key: const Key('plan-pick-add'),
          onPressed: _picked.isEmpty ? null : () => Navigator.of(context).pop(_picked),
          child: Text('Add ${_count(_picked.length, 'issue')}'),
        ),
      ],
    );
  }
}

/// [count] of [one], in [many] or `<one>s` where it is not 1.
String _count(int count, String one, [String? many]) => count == 1 ? '1 $one' : '$count ${many ?? '${one}s'}';

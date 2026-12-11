/// The stories and issues of the board that can join a plan, and the picker that chooses them.
library;

import 'package:flutter/material.dart';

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

/// A story of the board with the issues of it that can join a plan.
class PlanCandidateStory {
  const PlanCandidateStory({required this.id, required this.title, required this.issues, this.link});

  final String id;
  final String title;
  final List<PlanCandidateIssue> issues;
  final Uri? link;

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
    final stories = widget.candidates.where((story) => _storyPicked(story) != false).length;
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
            Row(
              children: [
                Text(
                  '${_picked.length} issues of $stories stories picked · ${shown.length} of '
                  '${widget.candidates.length} stories shown',
                  key: const Key('plan-pick-count'),
                  style: muted,
                ),
                const Spacer(),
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
                          key: Key('plan-pick-story ${story.id}'),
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
                          visualDensity: VisualDensity.compact,
                          iconSize: 18,
                          onPressed: () =>
                              setState(() => _open.contains(story.id) ? _open.remove(story.id) : _open.add(story.id)),
                          icon: Icon(_open.contains(story.id) ? Icons.expand_more : Icons.chevron_right),
                        ),
                        Expanded(child: Text('${story.id}  ${story.title}', overflow: TextOverflow.ellipsis)),
                        Text('${story.issues.length} issues', style: muted),
                      ],
                    ),
                    if (_open.contains(story.id))
                      for (final issue in story.issues)
                        Padding(
                          padding: const EdgeInsets.only(left: 56),
                          child: Row(
                            children: [
                              Checkbox(
                                key: Key('plan-pick-issue ${issue.id}'),
                                value: _picked.contains(issue.id),
                                onChanged: (on) =>
                                    setState(() => on == true ? _picked.add(issue.id) : _picked.remove(issue.id)),
                              ),
                              SizedBox(width: 160, child: Text(issue.id, overflow: TextOverflow.ellipsis)),
                              Expanded(child: Text(issue.title, overflow: TextOverflow.ellipsis)),
                              SizedBox(width: 40, child: Text(issue.size ?? '–', style: muted)),
                              SizedBox(width: 70, child: Text(issue.priority ?? '–', style: muted)),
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
          child: Text('Add ${_picked.length} issues'),
        ),
      ],
    );
  }
}

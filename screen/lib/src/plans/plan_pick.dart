/// The picker that chooses the stories and issues of a plan: the board's stories with their issues and states, those a
/// draft can release first, narrowed by words, repository and priority, with the details of one issue beside them. The
/// planner alone says what can be planned and why not; [PlanPick] holds what is shown.
library;

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanDraftIssue;

import '../board/planning_board.dart';
import 'plan_pick_details.dart';
import 'plan_pick_model.dart';
import 'planner_source.dart';

/// Lets the person choose issues of [board] for a plan; those [held] answers are in the plan already and are not
/// offered. Answers the issues picked, each with the story the picker showed it under, in the board's order, or null
/// when the person cancels. [openLink] opens an issue's page in the browser; without it no way there is offered.
Future<List<PlanDraftIssue>?> planPick(
  BuildContext context, {
  required ProjectBoard board,
  required PlannerSource source,
  required Set<String> Function() held,
  Future<void> Function(Uri link)? openLink,
}) => showDialog<List<PlanDraftIssue>>(
  context: context,
  builder: (context) => _PlanPicker(board: board, source: source, held: held, openLink: openLink),
);

/// The picker's sizes, as its design draws them.
abstract final class _Size {
  /// From this width of its content on, the details stand beside the list; below it, in the list's place.
  static const double beside = 860;

  /// The least height its parts need; in a lower window the whole picker scrolls.
  static const double least = 560;

  /// The list's height, and the details' in its place, where the whole picker scrolls.
  static const double list = 260;

  static const double details = 400;
  static const double control = 44;
  static const double repository = 220;
  static const double priority = 150;
  static const double state = 104;
  static const double radius = 10;
}

class _PlanPicker extends StatefulWidget {
  const _PlanPicker({required this.board, required this.source, required this.held, required this.openLink});

  final ProjectBoard board;
  final PlannerSource source;
  final Set<String> Function() held;
  final Future<void> Function(Uri link)? openLink;

  @override
  State<_PlanPicker> createState() => _PlanPickerState();
}

class _PlanPickerState extends State<_PlanPicker> {
  late final PlanPick _pick = PlanPick(board: widget.board, source: widget.source, held: widget.held);

  @override
  void dispose() {
    _pick.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final narrow = MediaQuery.sizeOf(context).width < _Size.beside + 2 * (32 + 24);
    final padding = narrow ? 16.0 : 24.0;
    // The parts grow with the person's text, and so does the height they need.
    final grown = MediaQuery.textScalerOf(context).scale(15) / 15;
    return Dialog(
      key: const Key('plan-pick'),
      insetPadding: EdgeInsets.all(narrow ? 12 : 32),
      child: Padding(
        padding: EdgeInsets.all(padding),
        child: DefaultTextStyle.merge(
          style: planPickText,
          child: ListenableBuilder(
            listenable: _pick,
            builder: (context, _) => LayoutBuilder(
              builder: (context, box) => box.maxHeight >= _Size.least * grown
                  ? SizedBox.expand(child: _content(Theme.of(context), narrow))
                  : SingleChildScrollView(child: _content(Theme.of(context), narrow, list: _Size.list * grown)),
            ),
          ),
        ),
      ),
    );
  }

  /// The picker's parts; the list takes the height the others leave, or [list] where they all scroll.
  Widget _content(ThemeData theme, bool narrow, {double? list}) {
    final stories = _pick.stories;
    final issues = _pick.count(_pick.view);
    final groups = stories.where((story) => story.story != null).length;
    final search = Semantics(label: 'Search', child: _search(theme));
    final repository = _choice(
      theme,
      const Key('plan-pick-repository'),
      'Repository',
      'Every repository',
      _pick.repository,
      _pick.repositories,
      (chosen) => _pick.repository = chosen,
    );
    final priority = _choice(
      theme,
      const Key('plan-pick-priority'),
      'Priority',
      'Any priority',
      _pick.priority,
      _pick.priorities,
      (chosen) => _pick.priority = chosen,
    );
    final details = _pick.selected == null && narrow
        ? null
        : PlanPickDetails(pick: _pick, openLink: widget.openLink, onBack: narrow ? () => _pick.select(null) : null);
    final listed = Row(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: 16,
      children: [
        if (!narrow || details == null) Expanded(child: _list(theme, stories)),
        if (details != null)
          if (narrow) Expanded(child: details) else SizedBox(width: _Size.details, child: details),
      ],
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: 14,
      children: [
        Text('Add stories and issues to the plan', style: theme.textTheme.headlineSmall),
        if (!_pick.planField)
          _notice(
            theme,
            const Key('plan-pick-no-field'),
            'No draft of this project can be released: its board has no text field Plan, which a released plan marks '
            'its issues in.',
          ),
        if (_pick.problem case final problem?)
          _notice(theme, const Key('plan-pick-problem'), 'Nothing can be picked now: $problem'),
        if (_pick.searchProblem case final problem?)
          _notice(theme, const Key('plan-pick-search-problem'), 'The search was not made: $problem'),
        if (narrow) ...[
          search,
          Row(
            spacing: 12,
            children: [
              Expanded(flex: 3, child: repository),
              Expanded(flex: 2, child: priority),
            ],
          ),
        ] else
          Row(
            spacing: 12,
            children: [
              Expanded(child: search),
              SizedBox(width: _Size.repository, child: repository),
              SizedBox(width: _Size.priority, child: priority),
            ],
          ),
        Wrap(
          alignment: WrapAlignment.spaceBetween,
          crossAxisAlignment: WrapCrossAlignment.center,
          spacing: 8,
          runSpacing: 8,
          children: [
            Wrap(spacing: 8, runSpacing: 8, children: [for (final view in PlanPickView.values) _view(view)]),
            _said(
              Text(
                '${planPickCount(issues, 'issue')} in ${planPickCount(groups, 'story', 'stories')}',
                key: const Key('plan-pick-shown'),
                style: TextStyle(color: theme.colorScheme.onSurfaceVariant),
              ),
            ),
          ],
        ),
        if (list == null) Expanded(child: listed) else SizedBox(height: list, child: listed),
        _foot(theme, narrow),
      ],
    );
  }

  /// [words] that a screen reader says when they change.
  Widget _said(Text words) => Semantics(liveRegion: true, child: words);

  Widget _notice(ThemeData theme, Key key, String words) => Container(
    key: key,
    padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
    decoration: BoxDecoration(color: planPickWaits(theme.colorScheme), borderRadius: BorderRadius.circular(8)),
    child: Text(words),
  );

  InputDecoration _field(ThemeData theme) => InputDecoration(
    filled: true,
    fillColor: theme.colorScheme.surface,
    isDense: true,
    constraints: const BoxConstraints.tightFor(height: _Size.control),
    contentPadding: const EdgeInsets.symmetric(horizontal: 12),
  );

  Widget _search(ThemeData theme) => TextField(
    key: const Key('plan-pick-search'),
    autofocus: true,
    style: planPickText,
    textAlignVertical: TextAlignVertical.center,
    decoration: _field(theme)
        .copyWith(prefixIcon: const Icon(Icons.search, size: 20), hintText: 'Number, title or words from the text'),
    inputFormatters: [TextInputFormatter.withFunction((_, typed) => _bounded(typed))],
    onChanged: _pick.search,
  );

  /// [typed] cut to what the planner takes of a search, never inside a character.
  static TextEditingValue _bounded(TextEditingValue typed) {
    if (typed.text.length <= PlanPick.mostText) return typed;
    var end = PlanPick.mostText;
    if (typed.text.codeUnitAt(end - 1) & 0xFC00 == 0xD800) end--;
    return TextEditingValue(
      text: typed.text.substring(0, end),
      selection: TextSelection.collapsed(offset: end),
    );
  }

  Widget _choice(
    ThemeData theme,
    Key key,
    String label,
    String every,
    String? chosen,
    List<String> values,
    ValueChanged<String?> onChosen,
  ) => Container(
    height: _Size.control,
    padding: const EdgeInsets.symmetric(horizontal: 12),
    decoration: BoxDecoration(
      color: theme.colorScheme.surface,
      border: Border.all(color: theme.colorScheme.outline),
      borderRadius: BorderRadius.circular(4),
    ),
    child: Semantics(
      label: label,
      child: DropdownButtonHideUnderline(
        child: DropdownButton<String?>(
          key: key,
          value: chosen,
          isExpanded: true,
          style: theme.textTheme.bodyMedium?.merge(planPickText),
          items: [
            for (final value in [null, ...values])
              DropdownMenuItem(
                value: value,
                child: Text(value ?? every, overflow: TextOverflow.ellipsis),
              ),
          ],
          onChanged: onChosen,
        ),
      ),
    ),
  );

  Widget _view(PlanPickView view) {
    final chosen = _pick.view == view;
    final key = Key('plan-pick-view ${view.name}');
    void choose() => _pick.view = view;
    final style = ButtonStyle(
      minimumSize: const WidgetStatePropertyAll(Size(0, _Size.control)),
      padding: const WidgetStatePropertyAll(EdgeInsets.symmetric(horizontal: 16)),
      side: WidgetStatePropertyAll(BorderSide(color: Theme.of(context).colorScheme.primary)),
    );
    final label = Text.rich(
      TextSpan(
        text: '${view.label} ',
        children: [
          TextSpan(
            text: '${_pick.count(view)}',
            style: const TextStyle(fontWeight: FontWeight.w700),
          ),
        ],
      ),
      style: planPickText.copyWith(fontWeight: FontWeight.w400),
    );
    return Semantics(
      selected: chosen,
      child: chosen
          ? FilledButton(key: key, style: style, onPressed: choose, child: label)
          : OutlinedButton(key: key, style: style, onPressed: choose, child: label),
    );
  }

  Widget _list(ThemeData theme, List<PlanPickStory> stories) {
    final rows = [
      for (final story in stories) ...[
        (story, null, !_pick.isOpen(story)),
        if (_pick.isOpen(story))
          for (final (index, issue) in story.issues.indexed) (story, issue, index == story.issues.length - 1),
      ],
    ];
    return Material(
      color: theme.colorScheme.surface,
      borderRadius: BorderRadius.circular(_Size.radius),
      clipBehavior: Clip.antiAlias,
      textStyle: theme.textTheme.bodyMedium?.merge(planPickText),
      child: rows.isNotEmpty
          ? ListView.builder(
              // Kept by its page, so the list stands where it was once the details in its place are closed.
              key: const PageStorageKey('plan-pick-list'),
              itemCount: rows.length,
              itemBuilder: (context, index) {
                final (story, issue, last) = rows[index];
                return DecoratedBox(
                  position: DecorationPosition.foreground,
                  decoration: BoxDecoration(
                    border: last ? Border(bottom: BorderSide(color: theme.colorScheme.outlineVariant)) : null,
                  ),
                  child: issue == null ? _storyRow(theme, story) : _issueRow(theme, issue),
                );
              },
            )
          : _pick.problem != null
          // The refusal above says why nothing is listed.
          ? const SizedBox.shrink()
          : _pick.judged
          ? Padding(
              padding: const EdgeInsets.all(32),
              child: Text(
                'Nothing here matches. Try fewer words or choose Everything.',
                key: const Key('plan-pick-nothing'),
                style: TextStyle(color: theme.colorScheme.onSurfaceVariant),
              ),
            )
          : const Center(child: CircularProgressIndicator()),
    );
  }

  Widget _box(Key key, String label, bool picked, VoidCallback? onPressed) => SizedBox(
    width: 34,
    height: _Size.control,
    child: Checkbox(
      key: key,
      semanticLabel: label,
      value: picked,
      onChanged: onPressed == null ? null : (_) => onPressed(),
    ),
  );

  Widget _storyRow(ThemeData theme, PlanPickStory story) {
    final open = _pick.isOpen(story);
    final name = story.story == null ? 'no story' : story.id;
    final ready = story.ready.length;
    final picked = story.issues.where((issue) => _pick.isPicked(issue.id)).length;
    final note = [
      if (story.story != null) story.id,
      ready == 0 ? 'none ready for a plan' : '$ready of ${planPickCount(story.of, 'issue')} ready',
      if (picked > 0) '$picked picked',
    ].join(' · ');
    return Padding(
      padding: const EdgeInsets.fromLTRB(6, 4, 14, 4),
      child: Row(
        children: [
          _box(
            Key('plan-pick-story $name'),
            'Pick the ready issues of $name',
            _pick.isStoryPicked(story),
            ready == 0 || !_pick.current ? null : () => _pick.toggleStory(story),
          ),
          Expanded(
            child: Semantics(
              button: true,
              expanded: open,
              child: InkWell(
                key: Key('plan-pick-open $name'),
                onTap: () => _pick.fold(story),
                child: Row(
                  children: [
                    Icon(open ? Icons.expand_more : Icons.chevron_right, size: 24),
                    const SizedBox(width: 10),
                    Expanded(child: _lines(theme, Text(story.story?.title ?? 'No story', style: _medium), note)),
                  ],
                ),
              ),
            ),
          ),
          const SizedBox(width: 8),
          if (story.story case final shown?) _state(theme, shown.state),
        ],
      ),
    );
  }

  static const _medium = TextStyle(fontWeight: FontWeight.w500);

  Widget _issueRow(ThemeData theme, PlanPickIssue shown) {
    final issue = shown.issue;
    final note = [
      issue.id,
      if (issue.size case final size? when size.isNotEmpty) size,
      ?issue.priority,
      if (shown.minutes case final minutes?) '$minutes min' else if (shown.candidate != null) 'no estimate',
      if (shown.waits.isNotEmpty) 'waits for ${shown.waits.join(', ')}',
    ].join(' · ');
    return Material(
      color: _pick.selected?.$1.id == issue.id ? theme.colorScheme.secondaryContainer : Colors.transparent,
      textStyle: theme.textTheme.bodyMedium?.merge(planPickText),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(40, 6, 14, 6),
        child: Row(
          children: [
            _box(
              Key('plan-pick-issue ${issue.id}'),
              'Pick ${issue.id}',
              _pick.isPicked(issue.id),
              _pick.mayPick(issue.id) ? () => _pick.toggle(issue.id) : null,
            ),
            const SizedBox(width: 4),
            Expanded(
              child: Semantics(
                button: true,
                child: InkWell(
                  key: Key('plan-pick-show ${issue.id}'),
                  onTap: () => _pick.select(issue.id),
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: _Size.control),
                    child: _lines(theme, Text.rich(_marked(theme, issue.title)), note),
                  ),
                ),
              ),
            ),
            const SizedBox(width: 12),
            _state(theme, issue.state),
          ],
        ),
      ),
    );
  }

  Widget _lines(ThemeData theme, Widget title, String note) => Column(
    mainAxisSize: MainAxisSize.min,
    mainAxisAlignment: MainAxisAlignment.center,
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      title,
      Text(note, style: TextStyle(fontSize: 13, color: theme.colorScheme.onSurfaceVariant)),
    ],
  );

  /// [title] with each hit of the search's words marked.
  TextSpan _marked(ThemeData theme, String title) {
    final words = _pick.marked;
    if (words.isEmpty) return TextSpan(text: title);
    // The longest first, so a word that begins another does not cut its mark short.
    final hits = RegExp(
      ([...words]..sort((a, b) => b.length.compareTo(a.length))).map(RegExp.escape).join('|'),
      caseSensitive: false,
    );
    final spans = <TextSpan>[];
    title.splitMapJoin(
      hits,
      onMatch: (hit) {
        spans.add(
          TextSpan(
            text: hit[0],
            style: TextStyle(backgroundColor: planPickHit(theme.colorScheme)),
          ),
        );
        return '';
      },
      onNonMatch: (text) {
        spans.add(TextSpan(text: text));
        return '';
      },
    );
    return TextSpan(children: spans);
  }

  Widget _state(ThemeData theme, String name) => SizedBox(
    width: _Size.state,
    child: PlanPickState(board: widget.board, name: name, size: 16, gap: 5, style: const TextStyle(fontSize: 13)),
  );

  Widget _foot(ThemeData theme, bool narrow) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      if (_pick.dropped case final words?)
        Padding(
          padding: const EdgeInsets.only(bottom: 4),
          child: _said(Text(words, key: const Key('plan-pick-dropped'))),
        ),
      Wrap(
        alignment: WrapAlignment.spaceBetween,
        crossAxisAlignment: WrapCrossAlignment.center,
        spacing: 12,
        children: [
          Wrap(
            crossAxisAlignment: WrapCrossAlignment.center,
            spacing: 12,
            children: [
              _said(
                Text(switch ((_pick.picked, _pick.pickedStories)) {
                  (0, _) => 'Nothing picked yet',
                  (final issues, 0) => '${planPickCount(issues, 'issue')} picked',
                  (final issues, final stories) =>
                    '${planPickCount(issues, 'issue')} of ${planPickCount(stories, 'story', 'stories')} picked',
                }, key: const Key('plan-pick-count')),
              ),
              TextButton(
                key: const Key('plan-pick-clear'),
                onPressed: _pick.picked == 0 ? null : _pick.clear,
                child: const Text('Clear all'),
              ),
            ],
          ),
          // On a line of its own in a narrow window, at its end.
          SizedBox(
            width: narrow ? double.infinity : null,
            child: Wrap(
              alignment: WrapAlignment.end,
              spacing: 12,
              children: [
                TextButton(style: _tall(16), onPressed: () => Navigator.of(context).pop(), child: const Text('Cancel')),
                FilledButton(
                  key: const Key('plan-pick-add'),
                  style: _tall(24),
                  onPressed: _pick.mayAdd ? () => Navigator.of(context).pop(_pick.picks) : null,
                  child: Text('Add ${planPickCount(_pick.picked, 'issue')}'),
                ),
              ],
            ),
          ),
        ],
      ),
    ],
  );

  static ButtonStyle _tall(double padding) => ButtonStyle(
    minimumSize: const WidgetStatePropertyAll(Size(0, _Size.control)),
    padding: WidgetStatePropertyAll(EdgeInsets.symmetric(horizontal: padding)),
  );
}

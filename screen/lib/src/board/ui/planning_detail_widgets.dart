import 'dart:math' as math;

import '../../shared/client.dart' show planningPlatformLabels, planningTopicLabelOf, planningTopicLabels;
import '../../shared/models.dart';
import '../../plans/story_work_order.dart' show PlanningEndKind, PlanningRunPlace, PlanningTaskRole, planningJudgment;
import '../../plans/work_reply.dart' show validTaskLabel;

import 'package:flutter/material.dart';

import '../planning_board.dart';
import 'actions.dart';
import '../../shared/ui/style.dart';

/// An absent value is not an empty successful report.
String planningValue(String value) => value.isEmpty ? 'Not reported' : planningShown(value);

/// The common section surface used by planning details; [heading] stands in the title's row after it.
Widget planningSection(BuildContext context, String title, List<Widget> children, {List<Widget> heading = const []}) =>
    Card(
      child: Padding(
        padding: const EdgeInsets.all(Space.normal),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            if (heading.isEmpty)
              Text(title, style: Theme.of(context).textTheme.titleMedium)
            else
              Row(
                spacing: Space.small,
                children: [
                  Text(title, style: Theme.of(context).textTheme.titleMedium),
                  ...heading,
                ],
              ),
            const SizedBox(height: Space.small),
            ...children,
          ],
        ),
      ),
    );

/// Offers only a web address actually supplied by the machine.
class PlanningWebLink extends StatefulWidget {
  /// Takes the machine's link unchanged.
  const PlanningWebLink({required this.link, required this.label, required this.openLink, super.key});

  /// The reported link.
  final String link;

  /// Open story or Open issue.
  final String label;

  /// Opens the address in the person's browser.
  final Future<void> Function(Uri) openLink;

  @override
  State<PlanningWebLink> createState() => _PlanningWebLinkState();
}

class _PlanningWebLinkState extends State<PlanningWebLink> {
  String? _problem;

  @override
  void didUpdateWidget(PlanningWebLink oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.link != widget.link) _problem = null;
  }

  @override
  Widget build(BuildContext context) {
    final address = Uri.tryParse(widget.link);
    if (address == null || !address.isScheme('https') || address.host.isEmpty) return const SizedBox.shrink();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        OutlinedButton.icon(
          onPressed: planningWebAction(
            widget.label,
            widget.link,
            widget.openLink,
            onError: (error) {
              if (mounted) setState(() => _problem = planningFailureWords(error));
            },
          ).run,
          icon: const Icon(Icons.open_in_new),
          label: Text(widget.label),
        ),
        if (_problem case final problem?) Text(problem, style: TextStyle(color: Theme.of(context).colorScheme.error)),
      ],
    );
  }
}

/// A task named by this story, with the machine it runs on as reported and when it ended; one at work opens in the
/// window, with a visible explanation when the window cannot open it, and any other is named alone.
class PlanningTaskLink extends StatelessWidget {
  /// Takes availability from the task's own machine.
  const PlanningTaskLink({
    required this.name,
    required this.onOpen,
    required this.unavailable,
    this.machine,
    this.endedAt,
    this.opens = true,
    this.run,
    super.key,
  });

  /// The task as the planner served it, whose role, place and held items are shown under its name.
  final PlanWorkTask? run;

  /// The task's full name.
  final String name;

  /// Opens the task only when it is known on this machine.
  final VoidCallback onOpen;

  /// Why the machine or task is unavailable, if so.
  final String? unavailable;

  /// The machine the task runs or ran on, as the planner reports it, if reported.
  final String? machine;

  /// When the task ended, as the planner reports it, if it ended.
  final String? endedAt;

  /// Whether the window is asked to open the task, which only a task at work can be.
  final bool opens;

  @override
  Widget build(BuildContext context) {
    final where = [
      if (machine case final machine? when machine.trim().isNotEmpty) 'on ${planningShown(machine, multiline: false)}',
      if (endedAt case final at?) 'ended ${planningLocalTime(at)}',
    ].join(' · ');
    final facts = run == null ? null : Text(planningRunFacts(run!), key: Key('planning-task-run $name'));
    if (!opens) {
      final line = Text(
        [planningShown(name, multiline: false), if (where.isNotEmpty) where].join(' · '),
        key: Key('planning-task $name'),
      );
      return facts == null ? line : Column(crossAxisAlignment: CrossAxisAlignment.start, children: [line, facts]);
    }
    final open = Wrap(
      spacing: Space.small,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        Tooltip(
          message: planningShown(unavailable ?? 'Open $name', multiline: false),
          child: TextButton(
            key: Key('planning-task $name'),
            onPressed: unavailable == null ? onOpen : null,
            child: Text(planningShown(name, multiline: false)),
          ),
        ),
        if (where.isNotEmpty) Text(where),
        if (unavailable case final reason?) Text(planningShown(reason, multiline: false)),
      ],
    );
    return facts == null ? open : Column(crossAxisAlignment: CrossAxisAlignment.start, children: [open, facts]);
  }
}

/// The most characters of a place from outside the screen shows.
const planningMostPlaceText = 120;

/// [text] from outside the screen on one line, cleaned of what reorders or hides it and cut to [most] code points.
String _cut(String text, {int most = planningMostPlaceText, bool multiline = false}) {
  final shown = planningShown(text, multiline: multiline);
  final runes = shown.runes.toList();
  return runes.length <= most ? shown : '${String.fromCharCodes(runes.take(most))}…';
}

/// The most characters of a helper's kind the screen shows.
const planningMostKindText = 64;

/// A helper's kind as served, on one line, cleaned of what reorders or hides it and cut to the code points a kind
/// may have, since the planner may name any word; empty, it is not reported.
String planningKindText(String kind) {
  final shown = _cut(kind, most: planningMostKindText);
  return shown.trim().isEmpty ? 'not reported' : shown;
}

/// What a served place says, as plain text: a pull request's address is cut to a bounded length and never a link.
String planningPlaceText(PlanningRunPlace? place) {
  String cut(String text) => _cut(text);

  if (place == null) return "the task's own gate push";
  if (place.pullRequest case final address?) return 'pull request ${cut(address)}';
  if (place.ownPullRequest) return "the task's own pull request";
  final repository = place.gateRepository;
  return 'gate push of task ${cut(place.gatePush ?? '')}${repository == null ? '' : ' in ${cut(repository)}'}';
}

/// A run's role with what it may do, its place and its held items, as served.
String planningRunFacts(PlanWorkTask task) =>
    '${planningRoleText(task.role, readLanded: task.readLanded)}'
    ' · at ${task.placeUnreadable ? 'a place the screen cannot read' : planningPlaceText(task.place)}'
    ' · held ${task.held ?? 'unknown'}';

/// A role by its name, with how its task ends, its workspace, its rights apart from the judgment, what it reads
/// besides and whether it has the project's services. [readLanded] names the tasks whose work a started task reads
/// besides; null for an offer, which says only whether its role reads any.
String planningRoleText(PlanningTaskRole? role, {List<String>? readLanded}) {
  if (role == null) return 'role not reported';
  final rights = [
    for (final right in role.rights)
      if (right != planningJudgment) right,
  ];
  // A task is named only by a label Porelo gives; any other text served as one is not shown.
  final reads = readLanded
      ?.map((task) => validTaskLabel(task) ? task : 'a task the screen cannot name')
      .toSet()
      .join(', ');
  return [
    'role ${planningShown(role.name, multiline: false)}',
    switch (role.endKind) {
      PlanningEndKind.pushesWork => 'pushes work',
      PlanningEndKind.reportsFindings => 'reports findings',
      PlanningEndKind.givesPoints => 'gives points',
      PlanningEndKind.handsBackResult => 'hands back a result',
    },
    switch (role.workspace) {
      'own' => 'in its own work',
      'foreign' => "in another task's work",
      'readOnly' => 'reads one repository',
      'allRepositories' => 'reads every repository',
      _ => 'no workspace',
    },
    rights.isEmpty ? 'holds no right' : 'rights: ${rights.join(', ')}',
    if (role.rights.contains(planningJudgment)) 'judgment: $planningJudgment',
    if (reads == null && role.readLanded)
      'also reads the work of the tasks whose build it reads'
    else if (reads != null && reads.isNotEmpty)
      'also reads the work of $reads',
    role.projectServices ? "with the project's services" : "without the project's services",
  ].join(' · ');
}

/// What Porelo refused a start with, in words: the rule and the detail a broken start rule names, and any other refusal
/// by its name, each with Porelo's own words after it.
String planningStartRefusalWords(PlanningStartRefusal refusal) {
  // Each part within the planner's own bounds, cleaned and cut as a place is; a value empty once cleaned is unnamed.
  String said(String key) {
    final value = _cut(refusal.parameters[key] ?? '');
    return value.trim().isEmpty ? 'not named' : value;
  }

  final name = RegExp(r'^[A-Za-z0-9]{1,64}$').hasMatch(refusal.name)
      ? refusal.name
      : 'a refusal the screen cannot name';
  final words = switch (name) {
    'StartRuleBroken' => 'Porelo refused the start: it breaks the rule ${said('rule')}: ${said('detail')}',
    'RightsChanged' => 'Porelo refused the start: the rights differ from those the task started with',
    _ => 'Porelo refused the start: $name',
  };
  final detail = _cut(refusal.detail, most: 1000, multiline: true);
  return detail.trim().isEmpty ? words : '$words. $detail';
}

/// What the screen says of an issue a person works by hand, the planner's reason MANUAL, which no task works and no
/// role is bound to.
const planningByHandWords = "Worked by hand: a person's, with no role";

/// A reported time in the person's own zone to the minute, with its date only when it is not today, or the reported
/// text when it is no time.
String planningLocalTime(String reported, {DateTime? now}) {
  final at = DateTime.tryParse(reported)?.toLocal();
  if (at == null) return planningShown(reported, multiline: false);
  final today = (now ?? DateTime.now()).toLocal();
  String two(int value) => value.toString().padLeft(2, '0');
  final time = '${two(at.hour)}:${two(at.minute)}';
  return at.year == today.year && at.month == today.month && at.day == today.day
      ? time
      : '${at.year}-${two(at.month)}-${two(at.day)} $time';
}

/// Human-readable names for known work modes; later daemon values remain as reported.
String planningWorkMode(String mode) => switch (mode) {
  'UNATTENDED' => 'unattended',
  'AGENT' => 'shell with you',
  _ => planningValue(mode),
};

/// Who works an issue, in a word.
String planningWorker(IssueWorker? worker) => switch (worker) {
  IssueWorker.agent => 'Agent',
  IssueWorker.manual => 'Manual',
  null => 'Not reported',
};

/// The mark of an item the store could not fully read, each warning's sentence a line of its tooltip; null when it
/// has none.
Widget? planningWarningMark(List<PlanWarning> warnings, {Key? key}) => warnings.isEmpty
    ? null
    : Tooltip(
        message: planningShown(
          warnings.map((warning) => warning.text.isEmpty ? warning.kind : warning.text).join('\n'),
        ),
        child: Icon(Icons.report_problem_outlined, key: key, size: PlanningStyle.rowIcon),
      );

/// The mark of an item breaking the stories' rules, its words in the tooltip; null when it breaks none.
Widget? planningRuleMark(List<String> words, {Key? key}) => words.isEmpty
    ? null
    : Tooltip(
        message: planningShown(words.join('\n')),
        child: Icon(Icons.rule, key: key, size: PlanningStyle.rowIcon),
      );

/// An item's labels as small chips, in the planner's order, each once; null when it carries none.
Widget? planningLabels(String item, List<String> labels) => labels.isEmpty
    ? null
    : Wrap(
        key: Key('planning-labels $item'),
        spacing: Space.tight,
        runSpacing: Space.tight,
        children: [
          for (final label in labels.toSet())
            Chip(
              key: Key('planning-label $item $label'),
              label: Text(planningShown(label, multiline: false)),
              visualDensity: VisualDensity.compact,
              materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
            ),
        ],
      );

/// An item's labels on one line of small chips, in the planner's order, each once; null when it carries none. The
/// chips that do not fit give way to a `+n` chip counting them, a label wider than the line is cut, and the line's
/// tooltip names every label, one per line. Each chip's width is measured before layout, so none is drawn cut in half;
/// a line without room for a whole `+n` chip shows no chip.
///
/// A screen reader hears the line as one node naming every label. The `+n` chip takes the keyboard's focus and, when
/// pressed, opens the tooltip.
Widget? planningLabelsLine(String item, List<String> labels) {
  final unique = labels.toSet().toList();
  if (unique.isEmpty) return null;
  final names = [for (final label in unique) planningShown(label, multiline: false)];
  return Tooltip(
    key: Key('planning-labels-line $item'),
    message: names.join('\n'),
    excludeFromSemantics: true,
    child: Semantics(container: true, label: 'Labels: ${names.join(', ')}', child: _labelsLine(item, unique, names)),
  );
}

/// The chips of a labels line: [unique] by key, [names] as shown.
Widget _labelsLine(String item, List<String> unique, List<String> names) => LayoutBuilder(
  builder: (context, constraints) {
    final style = Theme.of(context).textTheme.labelLarge;
    final painter = TextPainter(
      textDirection: Directionality.of(context),
      textScaler: MediaQuery.textScalerOf(context),
      maxLines: 1,
    );
    double measure(String text) {
      painter
        ..text = TextSpan(text: text, style: style)
        ..layout();
      return painter.width + _labelChrome;
    }

    final room = constraints.maxWidth;
    final widths = [for (final name in names) measure(name)];
    final mores = [for (var left = 0; left <= names.length; left++) measure('+$left')];
    final least = measure('${names.first.characters.take(1)}\u2026');
    painter.dispose();
    double more(int left) => mores[left];
    // The width of the first [count] chips and, for the rest, a `+n` chip.
    double lineWidth(int count) {
      final chips = widths.take(count).fold<double>(0, (sum, width) => sum + width);
      final rest = names.length - count;
      return chips + (rest == 0 ? (count - 1) * Space.tight : count * Space.tight + more(rest));
    }

    var count = names.length;
    if (room.isFinite) {
      while (count > 0 && lineWidth(count) > room) {
        count--;
      }
    }
    final cut = <int, double>{};
    if (room.isFinite && count == 0) {
      // Not even the first label fits whole: it is cut to the room the `+n` chip leaves, if a letter fits there.
      final left = names.length == 1 ? room : room - Space.tight - more(names.length - 1);
      if (left >= least) {
        count = 1;
        cut[0] = left;
      }
    }
    final rest = names.length - count;
    // Without room for a whole `+n` chip the line shows none, rather than one squeezed to nothing.
    if (rest > 0 && more(rest) > room) return SizedBox(width: room);
    return SizedBox(
      width: room.isFinite ? room : null,
      child: Row(
        mainAxisSize: MainAxisSize.min,
        spacing: Space.tight,
        children: [
          for (var index = 0; index < count; index++)
            ExcludeSemantics(
              child: _labelChip(
                Key('planning-label $item ${unique[index]}'),
                names[index],
                cut[index] ?? (room.isFinite ? math.min(widths[index], room) : widths[index]),
                style,
              ),
            ),
          if (rest > 0) _moreLabels(context, Key('planning-labels-more $item'), rest, more(rest), style),
        ],
      ),
    );
  },
);

/// The `+n` chip of a labels line, [width] wide, counting the [rest] labels left out. It takes the keyboard's focus,
/// and pressing it opens the tooltip of the line [context] stands in, which names every label.
Widget _moreLabels(BuildContext context, Key key, int rest, double width, TextStyle? style) {
  void show() => context.findAncestorStateOfType<TooltipState>()?.ensureTooltipVisible();
  return SizedBox(
    key: key,
    width: width,
    child: Semantics(
      container: true,
      button: true,
      label: rest == 1 ? '1 more label' : '$rest more labels',
      onTap: show,
      child: ExcludeSemantics(
        child: ActionChip(
          onPressed: show,
          label: Text('+$rest', maxLines: 1, softWrap: false, overflow: TextOverflow.ellipsis),
          labelStyle: style,
          padding: const EdgeInsets.all(Space.tight),
          labelPadding: EdgeInsets.zero,
          visualDensity: VisualDensity.compact,
          materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
        ),
      ),
    ),
  );
}

/// The room a label chip takes beside its text: its padding at both sides, and a pixel of slack for its outline at
/// each.
const double _labelChrome = 2 * Space.tight + 2;

/// One small chip of a labels line, [width] wide, its [text] cut short with an ellipsis when it does not fit.
Widget _labelChip(Key key, String text, double width, TextStyle? style) => SizedBox(
  key: key,
  width: width,
  child: Chip(
    label: Text(text, maxLines: 1, softWrap: false, overflow: TextOverflow.ellipsis),
    labelStyle: style,
    padding: const EdgeInsets.all(Space.tight),
    labelPadding: EdgeInsets.zero,
    visualDensity: VisualDensity.compact,
    materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
  ),
);

/// The button that chooses the topic labels an item carries, in a dialog showing what the save leaves on it; a label
/// of the person's own stays and is shown as kept.
class PlanningLabelsEdit extends StatelessWidget {
  /// Takes the item, its labels, why it cannot be changed now and what saves the choice.
  const PlanningLabelsEdit({
    required this.item,
    required this.labels,
    required this.unavailable,
    required this.onSave,
    super.key,
  });

  /// The item's id.
  final String item;

  /// The labels it carries as shown.
  final List<String> labels;

  /// Why its labels cannot be changed now, or null when they can.
  final String? unavailable;

  /// Saves the topic labels chosen, in the order of [planningTopicLabels].
  final ValueChanged<List<String>> onSave;

  @override
  Widget build(BuildContext context) => Wrap(
    spacing: Space.small,
    crossAxisAlignment: WrapCrossAlignment.center,
    children: [
      TextButton.icon(
        key: Key('planning-labels-edit $item'),
        onPressed: unavailable == null
            ? () async {
                final chosen = await showDialog<List<String>>(
                  context: context,
                  builder: (_) => _LabelsDialog(item: item, labels: labels),
                );
                if (chosen != null) onSave(chosen);
              }
            : null,
        icon: const Icon(Icons.label_outline, size: PlanningStyle.rowIcon),
        label: Tooltip(
          message: unavailable ?? 'Choose the topic labels of ${planningShown(item, multiline: false)}',
          child: const Text('Labels'),
        ),
      ),
      // A greyed button says why in text, never on hover alone.
      if (unavailable case final reason?) Text(planningShown(reason, multiline: false)),
    ],
  );
}

class _LabelsDialog extends StatefulWidget {
  const _LabelsDialog({required this.item, required this.labels});

  final String item;

  final List<String> labels;

  @override
  State<_LabelsDialog> createState() => _LabelsDialogState();
}

class _LabelsDialogState extends State<_LabelsDialog> {
  // A label carried in another case is the topic label, so it is chosen and taken off as one.
  late final Set<String> _before = {for (final label in widget.labels) ?planningTopicLabelOf(label)};

  late final Set<String> _chosen = {..._before};

  late final List<String> _kept = [
    for (final label in widget.labels.toSet())
      if (planningTopicLabelOf(label) == null) label,
  ];

  List<String> get _ordered => [
    for (final label in planningTopicLabels)
      if (_chosen.contains(label)) label,
  ];

  bool get _changed => _chosen.length != _before.length || !_chosen.containsAll(_before);

  Widget _chips(List<String> labels) => Wrap(
    spacing: Space.small,
    runSpacing: Space.small,
    children: [
      for (final label in labels)
        FilterChip(
          key: Key('planning-label-choice $label'),
          label: Text(label),
          selected: _chosen.contains(label),
          onSelected: (selected) => setState(() => selected ? _chosen.add(label) : _chosen.remove(label)),
        ),
    ],
  );

  @override
  Widget build(BuildContext context) {
    final after = [..._kept, ..._ordered];
    return AlertDialog(
      title: Text('Labels of ${planningShown(widget.item, multiline: false)}'),
      content: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: PlanningStyle.dialog),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          spacing: Space.normal,
          children: [
            // The platforms are a group of their own under the topics, since an item is about one topic and may
            // concern a platform beside it.
            _chips([
              for (final label in planningTopicLabels)
                if (!planningPlatformLabels.contains(label)) label,
            ]),
            Text(
              'Platforms',
              key: const Key('planning-labels-platforms'),
              style: Theme.of(context).textTheme.labelLarge,
            ),
            _chips(planningPlatformLabels),
            if (_kept.isNotEmpty)
              Text(
                planningShown('Kept as they are: ${_kept.join(', ')}', multiline: false),
                key: const Key('planning-labels-kept'),
              ),
            Text(
              planningShown('After saving: ${after.isEmpty ? 'no labels' : after.join(', ')}', multiline: false),
              key: const Key('planning-labels-preview'),
            ),
          ],
        ),
      ),
      actions: [
        TextButton(
          key: const Key('planning-labels-cancel'),
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('Cancel'),
        ),
        FilledButton(
          key: const Key('planning-labels-save'),
          onPressed: _changed ? () => Navigator.of(context).pop(_ordered) : null,
          child: const Text('Save'),
        ),
      ],
    );
  }
}

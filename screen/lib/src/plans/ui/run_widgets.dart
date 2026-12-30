/// What the pages say of a run's tasks: its link, its role and place, and why a start was refused.
library;

import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show PlanWorkTask, RunPlace, TaskRefusal;

import '../../board/ui/planning_detail_widgets.dart';
import '../../shared/reading.dart';
import '../../shared/task_role.dart';
import '../../shared/ui/style.dart';
import '../run_models.dart';

/// A task named by this story, with the machine it runs on as reported and when it ended; one at work opens in the
/// window, with a visible explanation when the window cannot open it, and any other is named alone.
class BoardTaskLink extends StatelessWidget {
  /// Takes availability from the task's own machine.
  const BoardTaskLink({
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

/// A state, kind or standing the planner names and this screen does not know, shown as named but on one line, cleaned
/// of what reorders or hides it and cut as a helper's kind is.
String planningUnknownWord(String word) => _cut(word, most: planningMostKindText);

/// A helper's kind as served, on one line, cleaned of what reorders or hides it and cut to the code points a kind
/// may have, since the planner may name any word; empty, it is not reported.
String planningKindText(String kind) {
  final shown = _cut(kind, most: planningMostKindText);
  return shown.trim().isEmpty ? 'not reported' : shown;
}

/// What a served place says, as plain text: a pull request's address is cut to a bounded length and never a link.
String planningPlaceText(RunPlace? place) {
  String cut(String text) => _cut(text);

  if (place == null) return "the task's own gate push";
  if (place.pullRequest case final address?) return 'pull request ${cut(address)}';
  if (place.ownPullRequest == true) return "the task's own pull request";
  final repository = place.gatePush?.repository;
  return 'gate push of task ${cut(place.gatePush?.name ?? '')}${repository == null ? '' : ' in ${cut(repository)}'}';
}

/// A run's role with what it may do, its place and its held items, as served.
String planningRunFacts(PlanWorkTask task) =>
    '${planningRoleText(task.role, readLanded: task.readLanded)}'
    ' · at ${task.placeUnreadable ? 'a place the screen cannot read' : planningPlaceText(task.placeShown)}'
    ' · held ${task.heldCount ?? 'unknown'}';

/// What Porelo refused a start with, in words: the rule and the detail a broken start rule names, and any other refusal
/// by its name, each with Porelo's own words after it; a start the planner itself did not make is said as the planner's.
String planningStartRefusalWords(TaskRefusal refusal) {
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
    'NotStartedByPlanner' => 'The planner did not make the start',
    _ => 'Porelo refused the start: $name',
  };
  final detail = _cut(refusal.detail, most: 1000, multiline: true);
  return detail.trim().isEmpty ? words : '$words. $detail';
}

/// What the screen says of an issue a person works by hand, the planner's reason MANUAL, which no task works and no
/// role is bound to.
const planningByHandWords = "Worked by hand: a person's, with no role";

/// Human-readable names for known work modes; later daemon values remain as reported.
String planningWorkMode(String mode) => switch (mode) {
  'UNATTENDED' => 'unattended',
  'AGENT' => 'shell with you',
  _ => planningValue(mode),
};

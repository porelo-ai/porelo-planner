import 'package:flutter/material.dart';

import 'package:porelo_block/porelo_block.dart';

import '../hooks.dart';
import '../planning_machines.dart';
import 'style.dart';

/// Whether [host] gives a machine view whose header the screen shows; where not, the toolbar keeps the project choice.
bool plannerHeaderShown(PlanningHost host) {
  if (host is! PlanningMachineProjects) return false;
  final view = host as PlanningMachineProjects;
  return view.machine != null && view.listsProjects;
}

/// The machine the screen shows, its planner's state and the switch between the projects of that planner alone; it
/// stands over every page of the screen, a board or none.
///
/// A project another host plans is listed with that host and leads to its machine where the window knows one by that
/// host's name; a planner that does not answer is said to be unknown, never to plan nothing.
class PlannerHeader extends StatelessWidget {
  /// Takes the machine view, the project shown and what choosing a project does.
  const PlannerHeader({
    required this.view,
    required this.machine,
    required this.project,
    required this.choose,
    required this.leave,
    required this.showable,
    this.shownCount,
    super.key,
  });

  /// The machine and its planner's projects.
  final PlanningMachineProjects view;

  /// The machine shown.
  final BlockMachine machine;

  /// The project whose board is shown, or null where no board is.
  final String? project;

  /// Shows [name]'s board of this planner, after the caller asked whether to leave this one.
  final ValueChanged<String> choose;

  /// Asks whether to leave this machine's boards, before a project of another machine is opened.
  final Future<bool> Function() leave;

  /// Whether a board of [name] can be shown here, so that only a choice that changes something is offered.
  final bool Function(String name) showable;

  /// The shown board's Needs-you count; other projects retain the counts in the planner's list.
  final int? Function()? shownCount;

  /// The machine of the window that is the host [entry] names, or null where none is; never this computer itself,
  /// and a machine that is reached before one that is not.
  BlockMachine? machineOf(PlanningProjectEntry entry) {
    final named = view.machines
        .where((machine) => !machine.isThisComputer && machine.host != null && machine.host == entry.host)
        .toList();
    return named.where((machine) => machine.reached).firstOrNull ?? named.firstOrNull;
  }

  /// How the count is said where it is known, and where it is not.
  static String _count(PlanningProjectEntry entry) => entry.needsYou?.toString() ?? 'not known yet';

  /// The words of a project's state, for the menu.
  static String words(PlanningProjectEntry entry) => switch (entry.state) {
    PlanningProjectState.open => 'Needs you: ${_count(entry)}',
    PlanningProjectState.opening => 'Opening, needs you: ${_count(entry)}',
    PlanningProjectState.unreadable => 'Cannot be read, needs you: ${_count(entry)}',
    PlanningProjectState.vaultLocked => 'Porelo-Vault locked, needs you: ${_count(entry)}',
    PlanningProjectState.elsewhere => 'Planned on ${entry.host}',
    PlanningProjectState.unknown => 'Host not known yet',
    PlanningProjectState.noRepository => 'Needs a repository',
  };

  /// What a screen reader says of a count: one needs the person, several need.
  static String counted(int count) => count == 1 ? '1 needs you' : '$count need you';

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final text = Theme.of(context).textTheme;
    final projects = view.projects?.map((entry) {
      if (entry.name != project || shownCount == null || entry.state != PlanningProjectState.open) return entry;
      return PlanningProjectEntry(
        name: entry.name,
        state: entry.state,
        needsYou: shownCount!(),
        atWork: entry.atWork,
        host: entry.host,
      );
    }).toList();
    final entry = projects?.where((each) => each.name == project).firstOrNull;
    final gap = view.gap;
    return Row(
      key: const Key('planning-header'),
      spacing: Space.small,
      children: [
        Icon(
          projects == null && gap == PlanningProjectsGap.noAnswer ? Icons.help_outline : Icons.computer,
          size: PlanningStyle.rowIcon + 2,
        ),
        // A long machine name gives way before a long project name, never the other way round.
        Flexible(
          child: Text(
            machine.name,
            key: const Key('planning-machine'),
            style: text.titleSmall,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
          ),
        ),
        if (projects == null)
          Expanded(
            child: switch (gap) {
              PlanningProjectsGap.notRead => Text(
                'Waiting for Porelo to list the planner’s projects…',
                key: const Key('planning-projects-reading'),
                style: text.bodySmall,
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),
              PlanningProjectsGap.unreadable => Text(
                'The planner’s list of projects cannot be read',
                key: const Key('planning-projects-unreadable'),
                style: text.bodySmall?.copyWith(color: scheme.error),
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),
              PlanningProjectsGap.noAnswer => Text(
                'Planner unknown, it does not answer',
                key: const Key('planning-planner-unknown'),
                style: text.bodySmall?.copyWith(color: scheme.error),
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),
            },
          )
        else
          Flexible(
            flex: 2,
            child: PopupMenuButton<PlanningProjectEntry>(
              key: const Key('planning-project'),
              tooltip: 'Projects of ${machine.name}',
              onSelected: (picked) async {
                if (picked.state == PlanningProjectState.elsewhere) {
                  final machine = machineOf(picked);
                  if (machine != null && await leave()) view.goTo(machine, picked.name);
                } else if (picked.name != project) {
                  choose(picked.name);
                }
              },
              itemBuilder: (context) => [
                if (projects.isEmpty)
                  const PopupMenuItem(
                    key: Key('planning-no-projects'),
                    enabled: false,
                    child: Text('Its planner lists no project'),
                  ),
                for (final each in projects)
                  PopupMenuItem(
                    key: Key('planning-project-item ${each.name}'),
                    value: each,
                    // A row is as tall as its words, so rows of two and of three lines are spaced alike.
                    height: 0,
                    padding: const EdgeInsets.symmetric(horizontal: Space.wide, vertical: Space.normal),
                    enabled: switch (each.state) {
                      PlanningProjectState.unknown || PlanningProjectState.noRepository => false,
                      PlanningProjectState.elsewhere => machineOf(each) != null,
                      _ => showable(each.name),
                    },
                    child: _Row(
                      entry: each,
                      leads: each.state == PlanningProjectState.elsewhere ? machineOf(each)?.name : null,
                      shown: !each.state.plannedHere || showable(each.name),
                    ),
                  ),
              ],
              child: Padding(
                padding: const EdgeInsets.symmetric(vertical: Space.small),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  spacing: Space.tight,
                  children: [
                    Flexible(
                      child: Text(
                        project ?? 'Projects',
                        style: text.titleSmall,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                    if (entry != null && entry.needsYou != null)
                      Text(
                        '${entry.needsYou}',
                        key: const Key('planning-project-count'),
                        semanticsLabel: PlannerHeader.counted(entry.needsYou!),
                        style: text.labelMedium?.copyWith(color: scheme.primary),
                      ),
                    const Icon(Icons.arrow_drop_down),
                  ],
                ),
              ),
            ),
          ),
      ],
    );
  }
}

class _Row extends StatelessWidget {
  const _Row({required this.entry, required this.leads, required this.shown});

  final PlanningProjectEntry entry;

  /// Whether a board of the project can be shown here.
  final bool shown;

  /// The name of the machine an elsewhere project leads to, or null where the window knows none.
  final String? leads;

  @override
  Widget build(BuildContext context) {
    final text = Theme.of(context).textTheme;
    final elsewhere = entry.state == PlanningProjectState.elsewhere;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Row(
          mainAxisSize: MainAxisSize.min,
          spacing: Space.tight,
          children: [
            Flexible(child: Text(entry.name, maxLines: 1, overflow: TextOverflow.ellipsis)),
            if (entry.needsYou != null)
              Text(
                '${entry.needsYou}',
                key: Key('planning-project-item-count ${entry.name}'),
                semanticsLabel: PlannerHeader.counted(entry.needsYou!),
                style: text.labelMedium?.copyWith(color: Theme.of(context).colorScheme.primary),
              ),
          ],
        ),
        Text(
          !shown
              ? 'No board of it is shown in this window'
              : elsewhere && leads == null
              ? '${PlannerHeader.words(entry)}, a machine this window does not know'
              : PlannerHeader.words(entry),
          style: text.bodySmall,
          maxLines: 2,
          overflow: TextOverflow.ellipsis,
        ),
        if (elsewhere && leads != null)
          Text('Open on $leads', style: text.bodySmall, maxLines: 1, overflow: TextOverflow.ellipsis),
      ],
    );
  }
}

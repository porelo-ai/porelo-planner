import 'package:flutter/material.dart';

import 'package:porelo_block/porelo_block.dart';

import '../planning_machines.dart';
import 'style.dart';

/// The machine the screen shows, its planner's state and the switch between the projects of that planner alone.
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
    super.key,
  });

  /// The machine and its planner's projects.
  final PlanningMachineProjects view;

  /// The machine shown.
  final BlockMachine machine;

  /// The project whose board is shown.
  final String project;

  /// Shows [name]'s board of this planner, after the caller asked whether to leave this one.
  final ValueChanged<String> choose;

  /// The machine of the window that is the host [entry] names, or null where none is.
  BlockMachine? machineOf(PlanningProjectEntry entry) =>
      view.machines.where((machine) => machine.host != null && machine.host == entry.host).firstOrNull;

  /// The words of a project's state, for the menu and the header.
  static String words(PlanningProjectEntry entry) => switch (entry.state) {
    PlanningProjectState.open => 'Needs you: ${entry.needsYou}',
    PlanningProjectState.opening => 'Opening, needs you: ${entry.needsYou}',
    PlanningProjectState.unreadable => 'Cannot be read, needs you: ${entry.needsYou}',
    PlanningProjectState.vaultLocked => 'Porelo-Vault locked, needs you: ${entry.needsYou}',
    PlanningProjectState.elsewhere => 'Planned on ${entry.host}',
    PlanningProjectState.unknown => 'Host not known yet',
  };

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final text = Theme.of(context).textTheme;
    final projects = view.projects;
    final entry = projects?.where((each) => each.name == project).firstOrNull;
    return Row(
      key: const Key('planning-header'),
      spacing: Space.small,
      children: [
        Icon(projects == null ? Icons.help_outline : Icons.computer, size: PlanningStyle.rowIcon + 2),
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
            child: Text(
              'Planner unknown, it does not answer',
              key: const Key('planning-planner-unknown'),
              style: text.bodySmall?.copyWith(color: scheme.error),
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
          )
        else
          Flexible(
            child: PopupMenuButton<PlanningProjectEntry>(
              key: const Key('planning-project'),
              tooltip: 'Projects of ${machine.name}',
              onSelected: (picked) {
                if (picked.state == PlanningProjectState.elsewhere) {
                  final machine = machineOf(picked);
                  if (machine != null) view.goTo(machine, picked.name);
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
                      PlanningProjectState.unknown => false,
                      PlanningProjectState.elsewhere => machineOf(each) != null,
                      _ => true,
                    },
                    child: _Row(
                      entry: each,
                      leads: each.state == PlanningProjectState.elsewhere ? machineOf(each)?.name : null,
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
                      child: Text(project, style: text.titleSmall, maxLines: 1, overflow: TextOverflow.ellipsis),
                    ),
                    if (entry != null && entry.needsYou != null)
                      Text(
                        '${entry.needsYou}',
                        key: const Key('planning-project-count'),
                        semanticsLabel: '${entry.needsYou} need you',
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
  const _Row({required this.entry, required this.leads});

  final PlanningProjectEntry entry;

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
        Text(entry.name, maxLines: 1, overflow: TextOverflow.ellipsis),
        Text(
          elsewhere && leads == null
              ? '${PlannerHeader.words(entry)}, a machine this window does not know'
              : PlannerHeader.words(entry),
          style: text.bodySmall,
          maxLines: 2,
          overflow: TextOverflow.ellipsis,
        ),
        if (elsewhere && leads != null) Text('Open on $leads', style: text.bodySmall),
      ],
    );
  }
}

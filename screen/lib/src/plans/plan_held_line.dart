import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show StartsHold;

import '../shared/hooks.dart';
import '../board/planning_board.dart';
import '../shared/planning_machines.dart';
import 'project_work.dart';
import '../shared/ui/style.dart';
import '../shared/reading.dart';

/// The board's held line: each reason why the project's plan starts nothing now, as the planner's running work names
/// it, with the way to the machine's page of the window, where the person lifts a hold of the account's starts. A hold
/// of kind host is said to be the host's and offers no way there, since only the host lifts it. Porelo's restart hold
/// is said with the way to lift it, as nobody set it.
class PlanHeldLine extends StatefulWidget {
  /// Shows the held plan of [board]'s project, opening the page of [provider], the machine supplying the board, through
  /// [host]; [work] is the project's running work as the boards read it, or null where none is read, which shows
  /// nothing. The line reads nothing itself.
  const PlanHeldLine({
    required this.board,
    required this.host,
    required this.provider,
    required this.work,
    this.signIn,
    super.key,
  });

  /// The board whose plan is shown.
  final ProjectBoard board;

  /// The window; it offers the machine's page only when it is a [PlanningMachinePage].
  final PlanningHost host;

  /// The provider supplying the board, as the window's page is asked for it; named to the person only by a host that
  /// knows no machine of its own.
  final String provider;

  /// The running work shown; null where none is read.
  final ValueListenable<ProjectWorkState>? work;

  /// Opens the window's sign-in of an agent some starts wait for; null where the window has none.
  final void Function(String agent)? signIn;

  @override
  State<PlanHeldLine> createState() => _PlanHeldLineState();
}

class _PlanHeldLineState extends State<PlanHeldLine> {
  static final _unread = ValueNotifier<ProjectWorkState>(const ProjectWorkUnknown('The running work is not read.'));
  static const _keepsSome = {'CONVERSATION_UNREACHABLE', 'FUNCTION_NOT_OFFERED', 'MEMORY_SHORT', 'SIGN_IN_NEEDED'};
  bool _notOpened = false;

  void _open(PlanningMachinePage page) {
    final opened = page.openMachinePage(provider: widget.provider);
    setState(() => _notOpened = !opened);
  }

  static String _hold(StartsHold hold) {
    if (hold.kind == 'restart') {
      final since = hold.sinceTime;
      return 'restart${since == null ? '' : ' since ${planEndWords(since.toLocal())}'}'
          ' - lift it with Go on in Porelo (porelo lift restart)';
    }
    final parts = [
      hold.kind,
      if (hold.sinceTime case final since?) 'since ${planEndWords(since.toLocal())}',
      if (hold.by case final by?) 'by $by',
      if (hold.reasons case final reasons? when reasons.isNotEmpty) '(${reasons.join(', ')})',
      if (!hold.liftable) '- only the host lifts it',
    ];
    return parts.join(' ');
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: Listenable.merge([widget.board, ?widget.work]),
    builder: (context, _) => ValueListenableBuilder<ProjectWorkState>(
      valueListenable: widget.work ?? _unread,
      builder: (context, state, _) {
        final read = switch (state) {
          ProjectWorkKnown(:final read) => read,
          _ => null,
        };
        if (read == null || read.heldReasons.isEmpty) return const SizedBox.shrink();
        final host = widget.host;
        final liftable = read.heldReasons.expand((reason) => reason.holds).any((hold) => hold.liftable);
        final locked = read.heldReasons.any((reason) => reason.code == 'VAULT_LOCKED');
        // A planner the window reaches is named by its service, never by its machine, so a host that knows the machine
        // of its board names that one.
        final machine = switch (host) {
          PlanningMachineProjects(:final machine) => machine?.name,
          _ => widget.provider,
        };
        return Padding(
          key: const Key('plan-held-line'),
          padding: const EdgeInsets.symmetric(vertical: Space.small),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            spacing: Space.small,
            children: [
              // A plan's chat out of reach, a function not offered, short memory or an agent not signed in may keep only
              // some tasks, as its own words say.
              if (read.heldReasons.any((reason) => !_keepsSome.contains(reason.code)))
                const Text('The plan starts nothing now:'),
              for (final reason in read.heldReasons) ...[
                Text(reason.text, key: Key('plan-held-${[reason.code, ?reason.agent].join('-')}')),
                if ((widget.signIn, reason.agent) case (final signIn?, final agent?))
                  FilledButton.tonal(
                    key: Key('plan-held-sign-in-$agent'),
                    onPressed: () => signIn(agent),
                    child: Text('Sign in to ${planningShown(agent, multiline: false)}'),
                  ),
                for (final hold in reason.holds)
                  Padding(
                    padding: const EdgeInsetsDirectional.only(start: Space.normal),
                    child: Text(_hold(hold), key: Key('plan-held-hold-${hold.id}')),
                  ),
              ],
              if (locked && read.placedTime != null)
                Text(
                  'The plan rests on the placements read at ${planEndWords(read.placedTime!.toLocal())}.',
                  key: const Key('plan-held-placed-at'),
                ),
              if (liftable && (host is! PlanningMachinePage || widget.provider.isEmpty))
                const Text('Lift the hold on this machine\'s page in the window.', key: Key('plan-held-lift-where')),
              if (liftable && host is PlanningMachinePage && widget.provider.isNotEmpty)
                Wrap(
                  spacing: Space.normal,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    FilledButton.tonal(
                      key: const Key('plan-held-open-machine'),
                      onPressed: () => _open(host as PlanningMachinePage),
                      child: Text(machine == null ? 'Lift on the machine\'s page' : 'Lift on $machine\'s page'),
                    ),
                    if (_notOpened)
                      const Text(
                        'The window no longer lists this board\'s machine, so its page was not opened.',
                        key: Key('plan-held-not-opened'),
                      ),
                  ],
                ),
            ],
          ),
        );
      },
    ),
  );
}

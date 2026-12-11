import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

import 'hooks.dart';
import 'plan_keys.dart' show planEndWords;
import 'planning_board.dart';
import 'planning_machines.dart';
import 'project_work.dart';
import 'ui/style.dart';

/// The board's held line: each reason why the project's plan starts nothing now, as the planner's running work names
/// it, with the way to the machine's page of the window, where the person lifts a hold of the account's starts. A hold
/// of kind host is said to be the host's and offers no way there, since only the host lifts it. Porelo's restart hold
/// is no reason of the plan, so the planner never names it and the line never shows it.
class PlanHeldLine extends StatefulWidget {
  /// Shows the held plan of [board]'s project, opening the page of [provider], the machine supplying the board, through
  /// [host]; [work] is the running work to show, or null to follow the board's project itself.
  const PlanHeldLine({required this.board, required this.host, required this.provider, this.work, super.key});

  /// The board whose plan is shown.
  final PlanningBoard board;

  /// The window; it offers the machine's page only when it is a [PlanningMachinePage].
  final PlanningHost host;

  /// The provider supplying the board, as the window's page is asked for it; named to the person only by a host that
  /// knows no machine of its own.
  final String provider;

  /// The running work shown; null to follow the board's project.
  final ValueListenable<ProjectWorkState>? work;

  @override
  State<PlanHeldLine> createState() => _PlanHeldLineState();
}

class _PlanHeldLineState extends State<PlanHeldLine> {
  final _read = ValueNotifier<ProjectWorkState>(const ProjectWorkUnknown('The running work was not read yet.'));
  Object? _seen;
  int _reads = 0;
  bool _notOpened = false;

  ValueListenable<ProjectWorkState> get _work => widget.work ?? _read;

  @override
  void initState() {
    super.initState();
    widget.board.addListener(_boardChanged);
    _boardChanged();
  }

  @override
  void didUpdateWidget(PlanHeldLine old) {
    super.didUpdateWidget(old);
    if (!identical(old.board, widget.board)) {
      old.board.removeListener(_boardChanged);
      widget.board.addListener(_boardChanged);
      _seen = null;
      _boardChanged();
    }
  }

  /// Reads the running work once for each board the planner answers, over the board's own stream: the line opens no
  /// stream of its own.
  void _boardChanged() {
    if (widget.work != null) return;
    final board = widget.board;
    final source = board.backend;
    final snapshot = board.snapshot;
    if (source is! PlanningProjectWork || snapshot == null || identical(snapshot, _seen)) return;
    _seen = snapshot;
    final read = ++_reads;
    final project = board.project;
    (source as PlanningProjectWork)
        .readProjectWork(project)
        .then<ProjectWorkState>(ProjectWorkKnown.new)
        .catchError(
          // A read that fails shows no line; the next board reads again.
          (Object error) => ProjectWorkUnknown('$error') as ProjectWorkState,
        )
        .then((state) {
          if (mounted && read == _reads) _read.value = state;
        });
  }

  @override
  void dispose() {
    widget.board.removeListener(_boardChanged);
    _read.dispose();
    super.dispose();
  }

  void _open(PlanningMachinePage page) {
    final opened = page.openMachinePage(provider: widget.provider);
    setState(() => _notOpened = !opened);
  }

  static String _hold(PlanStartsHold hold) {
    final parts = [
      hold.kind,
      if (hold.since case final since?) 'since ${planEndWords(since.toLocal())}',
      if (hold.by case final by?) 'by $by',
      if (hold.reasons.isNotEmpty) '(${hold.reasons.join(', ')})',
      if (!hold.liftable) '- only the host lifts it',
    ];
    return parts.join(' ');
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: Listenable.merge([widget.board, ?widget.work]),
    builder: (context, _) => ValueListenableBuilder<ProjectWorkState>(
      valueListenable: _work,
      builder: (context, state, _) {
        final read = switch (state) {
          ProjectWorkKnown(:final read) => read,
          _ => null,
        };
        if (read == null || read.planHeld.isEmpty) return const SizedBox.shrink();
        final host = widget.host;
        final liftable = read.planHeld.expand((reason) => reason.holds).any((hold) => hold.liftable);
        final locked = read.planHeld.any((reason) => reason.code == 'VAULT_LOCKED');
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
              const Text('The plan starts nothing now:'),
              for (final reason in read.planHeld) ...[
                Text(reason.text, key: Key('plan-held-${reason.code}')),
                for (final hold in reason.holds)
                  Padding(
                    padding: const EdgeInsetsDirectional.only(start: Space.normal),
                    child: Text(_hold(hold), key: Key('plan-held-hold-${hold.id}')),
                  ),
              ],
              if (locked && read.placedAt != null)
                Text(
                  'The plan rests on the placements read at ${planEndWords(read.placedAt!.toLocal())}.',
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

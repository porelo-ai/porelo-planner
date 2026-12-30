import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';

import '../shared/ui/style.dart';
import 'local_planner.dart';
import 'planner_service.dart';

/// The planning place over a machine's planner: the screen once it is reached, with the offer to restart an older
/// one above it; until then where its service stands, with the service's own commands.
class PlannerServicePage extends StatelessWidget {
  /// Shows where [service] stands, its commands asked of it and of [host] for [machine], or [screen] once it is reached.
  const PlannerServicePage({
    super.key,
    required this.service,
    required this.host,
    required this.machine,
    required this.title,
    required this.frame,
    required this.screen,
    this.offers = true,
  });

  /// The planner.
  final OffersThePlannerService service;

  /// The window.
  final BlockHost host;

  /// The id of the machine the service is of, null where the window lists none.
  final String? Function() machine;

  /// The head of the page where no screen draws one.
  final String title;

  /// The window's note and info.
  final BlockPageFrame frame;

  /// Whether the page offers to restart an older planner above its screen; one page of the window does.
  final bool offers;

  /// The planning screen.
  final Widget Function() screen;

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: service,
    builder: (context, _) => switch (service.notReached) {
      final words? => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: const EdgeInsets.all(Space.normal),
            child: Row(
              children: [
                Flexible(child: Text(title, style: Theme.of(context).textTheme.titleLarge)),
                frame.help,
              ],
            ),
          ),
          frame.note,
          Expanded(child: _reason(context, words)),
        ],
      ),
      null => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (service.restartOffered case final offered? when offers) _restartOffer(context, offered),
          Expanded(child: screen()),
        ],
      ),
    },
  );

  /// The offer to restart the planner's service, where the planner that answers is an older build than the package
  /// installed, as after an upgrade.
  /// Where a restart from the window left the same build answering, the banner says so in place of offering the same
  /// restart again.
  Widget _restartOffer(BuildContext context, ({String running, String installed}) offered) => MaterialBanner(
    key: const Key('planning-restart-offer'),
    content: Text(
      service.restartUnchanged
          ? 'The planner service was restarted, but porelo-planner ${offered.running} still answers, not the '
                'package installed, ${offered.installed}: the restart did not change the running version. '
                '`journalctl --user -u porelo-planner` says which program the service ran.'
          : 'The planner that answers is porelo-planner ${offered.running}; the package installed is '
                '${offered.installed}. Restart the planner service to run the installed one.',
    ),
    actions: [
      if (service.restartUnchanged)
        const SizedBox.shrink()
      else
        FilledButton(
          key: const Key('planning-restart-service'),
          onPressed: service.serviceBusy ? null : () => unawaited(_restart(context)),
          child: const Text('Restart the planner'),
        ),
    ],
  );

  /// Asks the person before the planner's service is restarted, which cuts off the board for a moment and fails a save
  /// under way, shown as not moved with the planner unreachable as its reason, while the board read again says what
  /// was kept; restarts it on their yes; a refusal is said in the window's status line.
  Future<void> _restart(BuildContext context) async {
    final yes = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        key: const Key('planning-restart-confirm'),
        title: const Text('Restart the planner?'),
        content: const SizedBox(
          width: PlanningStyle.dialog,
          child: SingleChildScrollView(
            child: Text(
              'The planner service stops and starts again, so the installed build runs. The board is unavailable for '
              'a moment. A change being saved at that moment is shown as not moved, with the planner unreachable as '
              'the reason; once the planner answers again, the board shows what was kept.',
              key: Key('planning-restart-words'),
            ),
          ),
        ),
        actions: [
          TextButton(
            key: const Key('planning-restart-no'),
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('Not now'),
          ),
          FilledButton(
            key: const Key('planning-restart-yes'),
            onPressed: () => Navigator.of(context).pop(true),
            child: const Text('Restart it'),
          ),
        ],
      ),
    );
    // A restart under way, or an offer that went away meanwhile, is not asked of the service once more.
    if (yes != true || !context.mounted || service.serviceBusy || service.restartOffered == null) return;
    final refused = await service.restartService();
    if (refused != null) host.say(refused);
  }

  /// Asks the person before the planner's service is started for good, saying what then stays running and open, and
  /// starts it on their yes; a refusal stays said in the planning place.
  Future<void> _start(BuildContext context) async {
    final yes = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        key: const Key('planning-service-confirm'),
        title: const Text('Start the planner service?'),
        content: const SizedBox(
          width: PlanningStyle.dialog,
          child: SingleChildScrollView(child: Text(plannerServiceStartWords, key: Key('planning-service-words'))),
        ),
        actions: [
          TextButton(
            key: const Key('planning-service-no'),
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('Not now'),
          ),
          FilledButton(
            key: const Key('planning-service-yes'),
            onPressed: () => Navigator.of(context).pop(true),
            child: const Text('Start it and let the account linger'),
          ),
        ],
      ),
    );
    // A start under way, or one made meanwhile from outside the window, is not asked of systemctl once more.
    if (yes != true || !context.mounted) return;
    if (service.notReached == null || service.serviceBusy || service.serviceState is! PlannerServiceStopped) return;
    await service.startService();
  }

  /// Opens the window's terminal on the machine with [line] typed in and not run; once it ended, the planner is
  /// looked for again, which the install may have brought.
  Future<void> _openInstallTerminal(BuildContext context, String line) async {
    final id = machine();
    if (id == null) {
      host.say('The window lists no machine to open a terminal on.');
      return;
    }
    try {
      await host.terminal(
        id,
        typedLine: line,
        title: 'Install porelo-planner',
        explanation:
            'The install command is typed in below and not run. Read it, then press Enter to run it; sudo asks for '
            'your password in the terminal, never here.',
      );
    } on BlockRefusal catch (refused) {
      host.say(refused.words);
      return;
    } on Object catch (error) {
      host.say('The window could not open a terminal: $error');
      return;
    }
    if (context.mounted) await service.reach();
  }

  Widget _reason(BuildContext context, String words) => Center(
    child: SingleChildScrollView(
      padding: const EdgeInsets.all(Space.wide),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: PlanningStyle.dialog),
            child: Text(
              words,
              key: const Key('planning-not-reached'),
              textAlign: TextAlign.center,
              style: Theme.of(context).textTheme.bodyMedium,
            ),
          ),
          const SizedBox(height: Space.wide),
          if (service.serviceBusy)
            const CircularProgressIndicator(key: Key('planning-service-busy'))
          else
            Wrap(
              alignment: WrapAlignment.center,
              spacing: Space.normal,
              runSpacing: Space.normal,
              children: [
                if (service.serviceState is PlannerServiceStopped)
                  FilledButton(
                    key: const Key('planning-start-service'),
                    onPressed: () => unawaited(_start(context)),
                    child: const Text('Start the planner service'),
                  ),
                if ((service.serviceState, service.installLine) case (PlannerServiceMissing(), final line?))
                  FilledButton(
                    key: const Key('planning-install-planner'),
                    onPressed: () => unawaited(_openInstallTerminal(context, line)),
                    child: const Text('Open a terminal with the install command'),
                  ),
                // Beside every offer: the service may have been started, or the package installed, outside the
                // window.
                TextButton(
                  key: const Key('planning-look-again'),
                  onPressed: () => unawaited(service.reach()),
                  child: const Text('Look again'),
                ),
              ],
            ),
          if (service.notReachedDetails case final details?)
            ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: PlanningStyle.dialog),
              child: ExpansionTile(
                key: const Key('planning-not-reached-details'),
                title: const Text('Technical details'),
                shape: const Border(),
                childrenPadding: const EdgeInsets.all(Space.normal),
                children: [SelectableText(details, style: Theme.of(context).textTheme.bodySmall)],
              ),
            ),
        ],
      ),
    ),
  );
}

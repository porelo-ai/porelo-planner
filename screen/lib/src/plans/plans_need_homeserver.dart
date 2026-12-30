/// What the Plan view and the Plans page show in place of plans on a machine without the Matrix homeserver: that plans
/// need it, and the way to the machine's Installation entry, where the person installs it.
library;

import 'package:material_ui/material_ui.dart';

import '../shared/hooks.dart';

/// Says that plans need the Matrix homeserver of the machine [provider] names, and opens its Installation entry.
class PlansNeedHomeserver extends StatefulWidget {
  const PlansNeedHomeserver({super.key, this.host, this.provider = '', this.readAgain});

  /// The window; the button stands only where it opens machine pages.
  final PlanningHost? host;

  /// The machine whose plans are shown, as the window's connection names it; empty where none is known.
  final String provider;

  /// Reads the plans again, as after the homeserver was installed; null leaves the button out.
  final VoidCallback? readAgain;

  /// The sentence that says why no plan is shown.
  static const sentence = 'Plans need the Matrix homeserver on this machine.';

  @override
  State<PlansNeedHomeserver> createState() => _PlansNeedHomeserverState();
}

class _PlansNeedHomeserverState extends State<PlansNeedHomeserver> {
  /// Whether the window answered the last press that it does not list the machine.
  bool _notOpened = false;

  @override
  void didUpdateWidget(PlansNeedHomeserver old) {
    super.didUpdateWidget(old);
    if (old.provider != widget.provider || old.host != widget.host) _notOpened = false;
  }

  @override
  Widget build(BuildContext context) {
    final page = switch (widget.host) {
      final PlanningMachinePage page when widget.provider.isNotEmpty => page,
      _ => null,
    };
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(16),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 560),
          child: Column(
            key: const Key('plans-need-homeserver'),
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            spacing: 12,
            children: [
              Text(PlansNeedHomeserver.sentence, style: Theme.of(context).textTheme.titleMedium),
              Wrap(
                spacing: 16,
                runSpacing: 8,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  if (page != null)
                    FilledButton.tonal(
                      key: const Key('plans-need-homeserver open'),
                      onPressed: () {
                        final opened = page.openMachinePage(
                          provider: widget.provider,
                          section: PlanningMachinePage.installation,
                        );
                        setState(() => _notOpened = !opened);
                      },
                      child: const Text('Open the installation'),
                    ),
                  if (widget.readAgain case final again?)
                    TextButton.icon(
                      key: const Key('plan-read-again'),
                      onPressed: again,
                      icon: const Icon(Icons.refresh, size: 18),
                      label: const Text('Read again'),
                    ),
                ],
              ),
              if (_notOpened)
                const Text(
                  'The window no longer lists this machine, so its installation was not opened.',
                  key: Key('plans-need-homeserver not-opened'),
                ),
            ],
          ),
        ),
      ),
    );
  }
}

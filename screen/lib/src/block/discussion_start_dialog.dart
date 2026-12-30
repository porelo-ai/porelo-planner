import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';

import '../shared/ui/style.dart';
import '../plans/start_hooks.dart';

/// The form for a discussion of an idea, before the planner is asked for it: the project fixed, every repository of it
/// read only, the agent and the model the person's to choose; a model left empty is the planner's work rule's.
///
/// Closes with the choice, or with null where the person turns it away.
class DiscussionStartDialog extends StatefulWidget {
  /// Asks [agents] for what [machine] can start, for a discussion in [project].
  const DiscussionStartDialog({
    required this.machine,
    required this.project,
    required this.agents,
    required this.whyNot,
    super.key,
  });

  /// The name of the machine the discussion runs on.
  final String machine;

  /// The project whose repositories the agent reads.
  final String project;

  /// The agents the machine can start.
  final Future<BlockAgents> Function() agents;

  /// Why the machine cannot start a discussion, in words, or null where it can.
  final Future<String?> Function() whyNot;

  @override
  State<DiscussionStartDialog> createState() => _DiscussionStartDialogState();
}

class _DiscussionStartDialogState extends State<DiscussionStartDialog> {
  late final _model = TextEditingController()..addListener(() => setState(() {}));
  BlockAgents? _listed;
  Object? _problem;

  /// Why the machine cannot start it, once it said; null while it has not, or where it can.
  String? _notOffered;

  /// Whether the machine has said if it can start a discussion: until it has, Start waits.
  var _asked = false;
  String? _agent;

  @override
  void initState() {
    super.initState();
    Future.sync(widget.whyNot).then(
      (why) {
        if (mounted) {
          setState(() {
            _asked = true;
            _notOffered = why;
          });
        }
      },
      onError: (Object error) {
        if (!mounted) return;
        setState(() {
          _asked = true;
          _notOffered = 'Whether ${widget.machine} can start a discussion could not be read: $error';
        });
      },
    );
    Future.sync(widget.agents).then(
      (listed) {
        if (!mounted) return;
        final names = listed.agents.map((agent) => agent.name);
        setState(() {
          _listed = listed;
          _agent = names.firstOrNull;
        });
      },
      onError: (Object error) {
        if (mounted) setState(() => _problem = error);
      },
    );
  }

  @override
  void dispose() {
    _model.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
    title: Text('Discuss an idea in ${widget.project}'),
    content: SizedBox(
      width: PlanningStyle.dialog,
      child: SingleChildScrollView(
        padding: const EdgeInsets.only(top: Space.small),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: <Widget>[
            Text(
              'On ${widget.machine}, every repository of the project, read only: the agent changes nothing and pushes '
              'nothing. You lead the talk; once you agree, it reports the idea back to the planner.',
            ),
            if (_notOffered case final why?) ...[
              const SizedBox(height: Space.normal),
              Text(
                why,
                key: const Key('discussion-not-offered'),
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              ),
            ],
            const SizedBox(height: Space.normal),
            ...switch ((_problem, _listed)) {
              (final problem?, _) => [Text('The agents of ${widget.machine} could not be read: $problem')],
              (_, final listed?) => _choices(context, listed),
              _ => const [LinearProgressIndicator()],
            },
            const SizedBox(height: Space.normal),
            TextField(
              key: const Key('discussion-model'),
              controller: _model,
              decoration: const InputDecoration(
                labelText: 'Model',
                helperText: "Empty: the model the project's work rules name",
                border: OutlineInputBorder(),
              ),
            ),
          ],
        ),
      ),
    ),
    actions: <Widget>[
      TextButton(onPressed: () => Navigator.pop(context), child: const Text('Cancel')),
      FilledButton(
        key: const Key('discussion-start'),
        onPressed: switch (_asked && _notOffered == null ? _agent : null) {
          // Read as pressed, so the last letter typed is never lost.
          final agent? => () => Navigator.pop<PlanningDiscussionChoice>(context, (
            agent: agent,
            model: _model.text.trim().isEmpty ? null : _model.text.trim(),
          )),
          null => null,
        },
        child: const Text('Start'),
      ),
    ],
  );

  List<Widget> _choices(BuildContext context, BlockAgents listed) => [
    if (listed.agents.isEmpty)
      const Text('No agent is installed on this machine; nothing can be started until one is.')
    else
      DropdownButtonFormField<String>(
        key: const Key('discussion-agent'),
        initialValue: _agent,
        isExpanded: true,
        itemHeight: null,
        decoration: const InputDecoration(labelText: 'Agent', border: OutlineInputBorder()),
        items: <DropdownMenuItem<String>>[
          for (final agent in listed.agents) DropdownMenuItem<String>(value: agent.name, child: agent.choice),
        ],
        onChanged: (agent) => setState(() => _agent = agent),
      ),
    // Shown, never dropped: an agent missing from a list looks exactly like one that was never installed.
    for (final failure in listed.failures.entries)
      Padding(
        padding: const EdgeInsets.only(top: Space.tight),
        child: Text('${failure.key} could not be read: ${failure.value}', style: Theme.of(context).textTheme.bodySmall),
      ),
  ];
}

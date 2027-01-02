/// The way from a plan to its chat, in the person's own client.
library;

import 'package:material_ui/material_ui.dart';

import '../shared/client.dart';
import '../shared/hooks.dart';
import '../shared/ui/agent_figure.dart';

/// A link that has [window] open the plan's chat. The window itself says why a chat does not open, so nothing is said
/// here after it ended; a refusal of the call is shown beside the link.
class PlanChatLink extends StatefulWidget {
  /// A link to [conversation], the chat of a plan of [project] on [provider].
  const PlanChatLink({
    required this.window,
    required this.provider,
    required this.project,
    required this.conversation,
    super.key,
  });

  /// The window that opens the chat.
  final PlanningConversation window;

  /// The machine whose planner holds the plan.
  final String provider;

  /// The plan's project.
  final String project;

  /// The chat's name within the project.
  final String conversation;

  @override
  State<PlanChatLink> createState() => _PlanChatLinkState();
}

class _PlanChatLinkState extends State<PlanChatLink> {
  bool _opening = false;

  /// Why the window refused the last press.
  String? _refused;

  Future<void> _open() async {
    if (_opening) return;
    setState(() {
      _opening = true;
      _refused = null;
    });
    String? refused;
    try {
      await widget.window.openConversation(
        provider: widget.provider,
        project: widget.project,
        conversation: widget.conversation,
      );
    } on Object catch (refusal) {
      refused = switch (refusal) {
        PlanningRefusal(:final description) when description.isNotEmpty => description,
        PlanningRefusal(:final name) => 'The chat was not opened: $name',
        PlanningUnsupported(:final words) => words,
        _ => 'The chat was not opened: $refusal',
      };
    }
    if (!mounted) return;
    setState(() {
      _opening = false;
      _refused = refused;
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Wrap(
      spacing: 8,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        Tooltip(
          message: 'Open the plan\'s chat',
          child: TextButton.icon(
            key: const Key('plan-chat'),
            onPressed: _opening ? null : _open,
            icon: AgentFigure.assistant(size: 23, disabled: _opening),
            label: const Text('Open chat'),
          ),
        ),
        if (_refused case final words?)
          Text(
            words,
            key: const Key('plan-chat-refused'),
            style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.error),
          ),
      ],
    );
  }
}

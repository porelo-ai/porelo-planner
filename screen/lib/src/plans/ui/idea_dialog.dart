import 'package:material_ui/material_ui.dart';

import '../../shared/ui/style.dart';

/// Asks for the first words of an idea, as many as the planner takes.
class IdeaDialog extends StatefulWidget {
  const IdeaDialog({super.key});

  @override
  State<IdeaDialog> createState() => _IdeaDialogState();
}

class _IdeaDialogState extends State<IdeaDialog> {
  static const _most = 4000;
  final _words = TextEditingController();

  // The planner counts characters, not what the field shows as one.
  bool get _sendable => _words.text.trim().isNotEmpty && _words.text.runes.length <= _most;

  @override
  void dispose() {
    _words.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
    title: const Text('Discuss an idea'),
    content: SizedBox(
      width: PlanningStyle.column * 2,
      child: TextField(
        key: const Key('planning-idea-words'),
        controller: _words,
        autofocus: true,
        minLines: 4,
        maxLines: 12,
        maxLength: _most,
        onChanged: (_) => setState(() {}),
        decoration: const InputDecoration(labelText: 'Your idea', hintText: 'What you have in mind, in your own words'),
      ),
    ),
    actions: [
      TextButton(onPressed: () => Navigator.pop(context), child: const Text('Cancel')),
      FilledButton(
        key: const Key('planning-idea-discuss'),
        onPressed: _sendable ? () => Navigator.pop(context, _words.text) : null,
        child: const Text('Discuss'),
      ),
    ],
  );
}

import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_block/porelo_block.dart';

import '../../shared/reading.dart';
import '../../shared/ui/style.dart';
import '../assistant_form.dart';
import '../start_hooks.dart';

/// Shows Start assistant for [form] through the window's [wizards], and answers whether the board asks for it;
/// [failure] is why the start before it failed, shown under the title.
Future<bool> showAssistant(
  BuildContext context,
  AssistantForm form, {
  required PlanningWizards wizards,
  String? failure,
}) => wizards.show(
  context,
  title: 'Start assistant in ${form.project}',
  // The window numbers every step it is handed, so the project's file is one only where it lacks something.
  steps: [if (form.projectFileLines.isNotEmpty) _projectFile(form), _whatToDo(form), _who(form)],
  changes: form,
  startLabel: () => 'Start it',
  start: form.start,
  canCancel: () => true,
  head: failure == null ? null : () => failure,
  lead: (_) => _Lead(form),
);

BlockWizardStep _projectFile(AssistantForm form) => BlockWizardStep(
  title: 'Project file',
  words:
      'The project does not let an assistant write to its board yet. These lines must stand like this in its '
      'project.yml, and the file must be signed:',
  check: () => 'Add the lines, have the file signed, then open this again.',
  summary: () => const [],
  panel: (_) => _FileLines(form.projectFileLines),
);

BlockWizardStep _whatToDo(AssistantForm form) => BlockWizardStep(
  title: 'What to do',
  words: 'What you want done, or an idea to talk over. The assistant reads the board and answers in the terminal.',
  check: () => form.wordsProblem,
  summary: () => [planningShown(form.words.trim())],
  panel: (_) => _Asked(
    'What to do',
    TextFormField(
      key: const Key('assistant-words'),
      initialValue: form.words,
      onChanged: form.typeWords,
      autofocus: true,
      minLines: 4,
      maxLines: 12,
      maxLength: AssistantForm.mostWords,
    ),
  ),
);

BlockWizardStep _who(AssistantForm form) => BlockWizardStep(
  title: 'Who',
  words: 'The agent and the model that work with you.',
  check: () => form.whoProblem,
  summary: () => ['${planningShown(form.agentWords)} · ${planningShown(form.modelWords)}'],
  panel: (_) => _WhoPanel(form),
);

/// The agent and its model, side by side or one below the other.
class _WhoPanel extends StatelessWidget {
  const _WhoPanel(this.form);

  final AssistantForm form;

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: form,
    builder: (context, _) => Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        LayoutBuilder(
          builder: (context, room) => room.maxWidth < PlanningStyle.fieldsBeside
              ? Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  spacing: Space.normal,
                  children: [_agent(), _model()],
                )
              : Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  spacing: Space.normal,
                  children: [
                    Expanded(child: _agent()),
                    Expanded(child: _model()),
                  ],
                ),
        ),
        ?form.signIn?.panel(),
        // Shown, never dropped: an agent missing from a list looks exactly like one that was never installed.
        for (final failure in (form.listed?.failures ?? const <String, String>{}).entries)
          Padding(
            padding: const EdgeInsets.only(top: Space.tight),
            child: Text(
              '${planningShown(failure.key)} could not be read: ${planningShown(failure.value)}',
              style: Theme.of(context).textTheme.bodySmall,
            ),
          ),
      ],
    ),
  );

  Widget _agent() => _Asked(
    'Which agent',
    KeyedSubtree(
      key: const Key('assistant-agent'),
      child: DropdownButtonFormField<String>(
        // Drawn anew once the agents are listed, since a field keeps the value it was first drawn with.
        key: ValueKey(form.listed == null),
        initialValue: form.agent,
        isExpanded: true,
        itemHeight: null,
        items: [
          for (final agent in form.listed?.agents ?? const <BlockAgent>[])
            DropdownMenuItem(value: agent.name, child: agent.choice),
        ],
        onChanged: (name) {
          if (name != null) form.chooseAgent(name);
        },
      ),
    ),
  );

  Widget _model() => _Asked(
    'Model',
    TextFormField(
      key: const Key('assistant-model'),
      initialValue: form.model,
      onChanged: form.typeModel,
      decoration: const InputDecoration(
        helperText: "Left empty, the model the project's work rules name.",
        helperMaxLines: 3,
      ),
    ),
  );
}

/// What stands above the answers on the last page: what the assistant does and why nothing was asked of the planner.
class _Lead extends StatelessWidget {
  const _Lead(this.form);

  final AssistantForm form;

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: form,
    builder: (context, _) => Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: Space.normal,
      children: [
        Text(
          'The assistant starts in the background on ${planningShown(form.machine.name)}. The board shows how far it is, '
          'and you open its terminal from there once it is ready. It writes to the board at once, and asks you in the '
          'talk before it closes, moves or comments on an issue.',
        ),
        if (form.refused case final refused?)
          Text(
            planningShown(refused),
            key: const Key('assistant-refused'),
            style: TextStyle(color: Theme.of(context).colorScheme.error),
          ),
      ],
    ),
  );
}

/// The lines the project's file lacks, to read and to copy. A line longer than the box goes on below, never cut.
class _FileLines extends StatelessWidget {
  const _FileLines(this.lines);

  final List<String> lines;

  @override
  Widget build(BuildContext context) {
    final text = lines.join('\n');
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      spacing: Space.small,
      children: [
        Container(
          width: double.infinity,
          padding: const EdgeInsets.all(Space.normal),
          color: Theme.of(context).colorScheme.surfaceContainerHighest,
          child: SelectableText(planningShown(text), style: const TextStyle(fontFamily: 'monospace')),
        ),
        OutlinedButton.icon(
          key: const Key('assistant-copy-lines'),
          onPressed: () => unawaited(Clipboard.setData(ClipboardData(text: text))),
          icon: const Icon(Icons.copy, size: PlanningStyle.rowIcon),
          label: const Text('Copy the lines'),
        ),
      ],
    );
  }
}

/// A field with what it asks above it, as the window's own start has them.
class _Asked extends StatelessWidget {
  const _Asked(this.asked, this.field);

  final String asked;
  final Widget field;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    spacing: Space.tight,
    children: [
      Text(asked, style: Theme.of(context).textTheme.labelLarge),
      field,
    ],
  );
}

import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../shared/reading.dart';
import '../../shared/ui/starting_mark.dart';
import '../../shared/ui/style.dart';
import '../assistant_start.dart';

/// The line above the board that says where the person's assistant is between its start and its terminal, with the one
/// button that goes on from there.
class AssistantStartLine extends StatelessWidget {
  /// Shows [start], which is somewhere; the board draws the line anew on each change.
  const AssistantStartLine(this.start, {super.key});

  /// The start shown.
  final AssistantStart start;

  StartLook get _look => switch (start.state) {
    AssistantStartState.ready => StartLook.ready,
    AssistantStartState.failed => StartLook.failed,
    _ => StartLook.starting,
  };

  @override
  Widget build(BuildContext context) {
    final colors = PlanningStyle.start(_look, Theme.of(context).colorScheme);
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: Space.normal),
      child: Semantics(
        key: const Key('assistant-start-line'),
        container: true,
        liveRegion: true,
        child: DecoratedBox(
          decoration: BoxDecoration(
            color: colors.line,
            border: Border.all(color: colors.border),
            borderRadius: BorderRadius.circular(PlanningStyle.radiusMedium),
          ),
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: Space.wide, vertical: Space.normal),
            child: LayoutBuilder(
              builder: (context, room) => _content(
                context,
                colors.mark,
                // Larger text needs the lower button in a wider line too.
                narrow: room.maxWidth < MediaQuery.textScalerOf(context).scale(PlanningStyle.compactWidth),
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _content(BuildContext context, Color mark, {required bool narrow}) {
    final action = _action();
    final said = Row(
      crossAxisAlignment: narrow ? CrossAxisAlignment.start : CrossAxisAlignment.center,
      spacing: Space.wide,
      children: [
        switch (_look) {
          StartLook.starting => StartingMark(size: PlanningStyle.lineMark, color: mark),
          StartLook.ready => Icon(Icons.check, size: PlanningStyle.lineMark, color: mark),
          StartLook.failed => Icon(Icons.close, size: PlanningStyle.lineMark, color: mark),
        },
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            spacing: Space.small,
            children: [
              _words(context, narrow: narrow),
              if (start.progress case final share?) _bar(context, share),
              if (start.problem case final problem?)
                Text(
                  planningShown(problem, multiline: false),
                  key: const Key('assistant-start-problem'),
                  style: TextStyle(color: Theme.of(context).colorScheme.error),
                ),
            ],
          ),
        ),
        if (!narrow) ?action,
      ],
    );
    if (!narrow || action == null) return said;
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, spacing: Space.normal, children: [said, action]);
  }

  Widget _words(BuildContext context, {required bool narrow}) {
    if (start.state == AssistantStartState.waiting) {
      return Text(start.waitWords!, key: const Key('planning-assistant-waits'), style: const TextStyle(fontSize: 14));
    }
    final (title, detail) = switch (start.state) {
      AssistantStartState.ready => ('The assistant is ready', 'It has your first words and waits in its terminal.'),
      AssistantStartState.failed => ('The assistant did not start', start.failure),
      _ => (start.stopping ? 'Assistant is stopping' : 'Assistant is starting', start.step),
    };
    final head = Text(title, style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w600));
    final more = detail == null
        ? null
        : Text(detail, style: TextStyle(fontSize: 14, color: Theme.of(context).colorScheme.onSurfaceVariant));
    final left = start.timeLeft == null
        ? null
        : Text(start.timeLeft!, style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600));
    if (narrow) {
      return Column(crossAxisAlignment: CrossAxisAlignment.start, spacing: Space.tight, children: [head, ?more, ?left]);
    }
    return Row(
      crossAxisAlignment: CrossAxisAlignment.baseline,
      textBaseline: TextBaseline.alphabetic,
      spacing: Space.wide,
      children: [
        head,
        Expanded(child: more ?? const SizedBox.shrink()),
        ?left,
      ],
    );
  }

  Widget _bar(BuildContext context, double share) {
    final scheme = Theme.of(context).colorScheme;
    return LinearProgressIndicator(
      key: const Key('assistant-start-bar'),
      value: share,
      minHeight: PlanningStyle.startBar,
      borderRadius: BorderRadius.circular(PlanningStyle.startBar / 2),
      color: scheme.primary,
      backgroundColor: PlanningStyle.startLeft(scheme),
      semanticsLabel: 'Start of the assistant',
    );
  }

  Widget? _action() {
    const room = EdgeInsets.symmetric(horizontal: 24);
    const least = Size(0, PlanningStyle.lineButton);
    Widget filled(String key, String label, VoidCallback run) => FilledButton(
      key: Key(key),
      style: FilledButton.styleFrom(padding: room, minimumSize: least),
      onPressed: start.busy ? null : run,
      child: Text(label),
    );
    if (start.canStop || start.stopping) {
      return OutlinedButton(
        key: const Key('assistant-start-stop'),
        style: OutlinedButton.styleFrom(padding: room, minimumSize: least),
        onPressed: start.canStop ? () => unawaited(start.stop()) : null,
        child: const Text('Stop', style: TextStyle(fontWeight: FontWeight.w600)),
      );
    }
    if (start.state == AssistantStartState.ready) {
      return filled('assistant-start-open', 'Open the terminal', start.openTerminal);
    }
    return switch (start.remedy) {
      final remedy? => filled('assistant-start-remedy', remedy.label, () => unawaited(remedy.run())),
      null => null,
    };
  }
}

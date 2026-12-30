import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart'
    show HeldAnswer, HeldChange, HeldCommand, HeldCreate, HeldSave, HeldStanding, HeldTry;

import '../board_models.dart';
import '../held_models.dart';
import '../../shared/reading.dart';
import '../planning_board.dart';
import 'planning_detail_widgets.dart' show planningLocalTime;
import '../../shared/ui/style.dart';

/// The most tries the planner sends for one line: a line tried more often names no exact count.
const _mostTries = 1000;

/// How many of a line's newest tries its details show before Show all.
const _firstTries = 20;

/// The width a selectable line keeps beside its text for the caret, so that a try's line wraps as it is shown.
const _caretRoom = 3.0;

/// The width below which the section's Resend all and Drop all go under its title.
const _narrow = 600.0;

/// [tracker] at the start of a sentence: a product's name as it is, the words for one without a name with a capital.
String _first(String tracker) => tracker == planningUnnamedTracker ? 'The tracker' : tracker;

/// What the section says of itself, under its title, for saves to [tracker].
String planningHeldSavesExplanation(String tracker) =>
    'Saves made on the board that $tracker did not accept. Nothing is lost: each waits here until you resend or drop '
    'it.';

/// What the section says of itself while one of its saves may be written already on [tracker].
String planningHeldSavesOpenExplanation(String tracker) =>
    'Saves that need your decision, and saves the planner is still looking up on $tracker. Nothing is lost: each waits '
    'here until it is saved, or until you resend or drop it.';

/// Why the held saves could not be read, in at most three lines, until a read succeeds.
class _HeldReadProblem extends StatelessWidget {
  const _HeldReadProblem({required this.project, required this.words});

  final String project;
  final String words;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(top: Space.small),
    child: Text(
      planningShown('The held saves could not be read: $words', multiline: false),
      key: Key('held-saves-read-problem $project'),
      // Wrapped as a note is, so a narrow window keeps the planner's words.
      maxLines: 3,
      overflow: TextOverflow.ellipsis,
    ),
  );
}

/// The notes the planner gave on held saves it settled or resent on its own, each in at most three lines with a Close.
class _HeldNotes extends StatelessWidget {
  const _HeldNotes({required this.board});

  final ProjectBoard board;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      for (final note in board.heldNotes)
        Padding(
          padding: const EdgeInsets.only(top: Space.small),
          child: Row(
            children: [
              Expanded(
                child: Text(
                  note.words,
                  key: Key('held-save-note ${note.id}'),
                  // Wrapped, so a narrow window keeps the words; a note is bounded, so three lines hold most of it.
                  maxLines: 3,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              IconButton(
                key: Key('held-save-note-close ${note.id}'),
                tooltip: 'Close',
                icon: const Icon(Icons.close, size: 18),
                onPressed: () => board.closeHeldNote(note.id),
              ),
            ],
          ),
        ),
    ],
  );
}

/// The saves the planner keeps for the person on one board, as the "Held saves" section of Needs you: its title and
/// what it is, Resend all and Drop all at its top right, and one card per held save, titled by its change, with its
/// issue as a link, its Held, reason and tries, Details in place, Resend where the planner resends it, and Drop. It
/// shows nothing while the board holds none.
class BoardHeldSavesView extends StatelessWidget {
  /// Shows the held saves of [board], held by the planner on [machine] when one is named.
  const BoardHeldSavesView({required this.board, this.machine, this.openLink, super.key});

  /// The board whose held saves are shown and resent or dropped.
  final ProjectBoard board;

  /// The machine whose planner holds the saves, or null when the window shows only its own.
  final String? machine;

  /// Opens an issue's page; null names the issue without a link.
  final Future<void> Function(Uri)? openLink;

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: board,
    builder: (context, _) {
      final saves = board.heldSaves;
      final project = board.project;
      final readProblem = board.heldSavesReadProblem;
      if (saves.isEmpty) {
        if (board.heldNotes.isEmpty && readProblem == null) return const SizedBox.shrink();
        // Saves the planner settled or resent on its own left the list: their notes stand where the list stood, and a
        // list that could not be read says so there, though it names no save.
        return Card(
          key: Key('held-save-notes $project'),
          child: Padding(
            padding: const EdgeInsets.all(Space.normal),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                // Whose saves the notes speak of, as the area says while saves are held.
                _HeldSavesHead(
                  project: project,
                  machine: machine,
                  saves: null,
                  tracker: board.trackerName,
                  actions: const [],
                ),
                if (readProblem != null) _HeldReadProblem(project: project, words: readProblem),
                if (board.heldNotes.isNotEmpty) _HeldNotes(board: board),
              ],
            ),
          ),
        );
      }
      // A save the planner says would set an issue back is resent only one by one, by its own Resend anyway.
      // A new item the tracker may already hold is resent only one by one, after its own question, and a save being
      // looked up is sent by the planner itself where it is missing.
      final resendable = [
        for (final save in saves)
          if (save.mayResend &&
              !save.savesUnreadable &&
              !save.setsBack &&
              !save.mayStand &&
              !save.lookedUp &&
              save.matchesNamed.isEmpty)
            save.id,
      ];
      final droppable = [
        for (final save in saves)
          if (!save.savesUnreadable) save,
      ];
      final idle = board.live && !board.actionBusy && !board.saving;
      return Card(
        key: Key('held-saves $project'),
        child: Padding(
          padding: const EdgeInsets.all(Space.normal),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              // Two machines may hold the same project; Resend and Drop act on this machine's planner only.
              _HeldSavesHead(
                project: project,
                machine: machine,
                saves: saves,
                tracker: board.trackerName,
                actions: [
                  if (resendable.isNotEmpty)
                    OutlinedButton(
                      key: Key('held-saves-resend-all $project'),
                      onPressed: idle ? () => unawaited(_resendAll(resendable)) : null,
                      child: Text('Resend all (${resendable.length})'),
                    ),
                  if (droppable.isNotEmpty)
                    TextButton(
                      key: Key('held-saves-drop-all $project'),
                      onPressed: idle ? () => unawaited(_dropAll(context, droppable)) : null,
                      child: const Text('Drop all'),
                    ),
                ],
              ),
              BoardHeldSaveLines(
                saves: saves,
                project: project,
                tracker: board.trackerName,
                machine: machine,
                actions: (save) => _actions(context, save),
                resaved: (save) => board.work.storyResaving(save.id) != null,
                linkOf: _linkOf,
                openLink: openLink,
              ),
              if (board.heldNotes.isNotEmpty) _HeldNotes(board: board),
              if (readProblem != null && readProblem != board.actionProblem)
                _HeldReadProblem(project: project, words: readProblem),
              if (board.heldSavesProblem case final problem? when problem == board.actionProblem)
                Padding(
                  padding: const EdgeInsets.only(top: Space.small),
                  child: Text(problem, key: Key('held-saves-problem $project')),
                ),
            ],
          ),
        ),
      );
    },
  );

  /// The page of the story or issue [target] names, as the board holds it; null when it holds none.
  Uri? _linkOf(String target) {
    for (final story in board.stories) {
      if (story.id == target) return Uri.tryParse(story.address);
      for (final issue in story.issues) {
        if (issue.id == target) return Uri.tryParse(issue.address);
      }
    }
    return null;
  }

  /// Resends [saves] one after the other, stopping at the first the planner does not write: its words stand in the
  /// board's problem, and the saves after it stay held as they are.
  Future<void> _resendAll(List<String> saves) async {
    for (final save in saves) {
      if (!await board.resendSave(save)) return;
    }
  }

  /// Drops [saves] once the person agrees, one after the other, stopping at the first the planner does not drop.
  Future<void> _dropAll(BuildContext context, List<HeldSave> lines) async {
    final project = board.project;
    final tracker = board.trackerName;
    // A folded line drops every save it folds, so the person is told the saves, not the lines.
    final count = lines.fold(0, (sum, line) => sum + line.folded.length);
    final agreed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(count == 1 ? 'Drop the held save?' : 'Drop all $count held saves?'),
        content: Text(
          lines.any((line) => line.endingKnown == 'UNKNOWN' || line.endingKnown == 'HELD')
              ? 'Nothing more of them is written to $tracker; what stands there already stays.'
              : 'Nothing of them is written to $tracker; the board then shows $tracker\'s values again.',
        ),
        actions: [
          TextButton(
            key: Key('held-saves-drop-all-cancel $project'),
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            key: Key('held-saves-drop-all-confirm $project'),
            onPressed: () => Navigator.of(context).pop(true),
            child: Text(count == 1 ? 'Drop' : 'Drop all $count'),
          ),
        ],
      ),
    );
    if (agreed != true) return;
    for (final line in lines) {
      if (!await board.dropSave(line.id)) return;
    }
  }

  /// Resends [save] once the person agrees, when the tracker may already hold it; at once otherwise.
  Future<void> _resend(BuildContext context, HeldSave save) async {
    if (save.mayStand || save.lookedUp) {
      final id = save.id;
      final standing = [for (final command in save.commands) ?command.creates?.standing];
      final agreed = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: Text(save.mayStand ? planningHeldResendQuestion : planningHeldResendLookedUpQuestion),
          content: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  save.mayStand ? planningHeldResendWarning : planningHeldResendLookedUpWarning,
                  key: const Key('held-save-resend-warning'),
                ),
                for (final item in standing)
                  Padding(
                    padding: const EdgeInsets.only(top: Space.small),
                    child: Text(planningHeldStanding(item), key: Key('held-save-resend-standing ${item.id}')),
                  ),
              ],
            ),
          ),
          actions: [
            TextButton(
              key: Key('held-save-resend-cancel $id'),
              onPressed: () => Navigator.of(context).pop(false),
              child: const Text('Cancel'),
            ),
            FilledButton(
              key: Key('held-save-resend-confirm $id'),
              onPressed: () => Navigator.of(context).pop(true),
              child: const Text('Send again'),
            ),
          ],
        ),
      );
      if (agreed != true) return;
    }
    await board.resendSave(save.id);
  }

  Widget? _actions(BuildContext context, HeldSave save) {
    // A line whose folded saves are not known is neither resent nor dropped: either could leave saves held unseen.
    if (save.savesUnreadable) return null;
    final unavailable = board.heldSaveUnavailable(save.id);
    final drop = unavailable == null ? () => unawaited(board.dropSave(save.id)) : null;
    // A save that would set an issue back has Drop as its step; Resend stays, quiet, for the person who wants it back.
    final back = save.setsBack;
    return Wrap(
      spacing: Space.small,
      children: [
        // The planner judges whether a save can be sent again; a run's halted save or one from elsewhere cannot. A
        // folded line is sent once, its newest save, and the planner drops the others once it is written.
        if (save.mayResend)
          TextButton(
            key: Key('held-save-resend ${save.id}'),
            onPressed: unavailable == null ? () => unawaited(_resend(context, save)) : null,
            child: Text(back ? 'Resend anyway' : 'Resend'),
          ),
        // A run's save is sent by its run alone, which saves the task's end it stands for anew.
        if (board.work.storyResaving(save.id) != null)
          TextButton(
            key: Key('held-save-resave ${save.id}'),
            onPressed: unavailable == null ? () => unawaited(board.resaveSave(save.id)) : null,
            child: const Text('Save again'),
          ),
        if (back)
          FilledButton.tonal(key: Key('held-save-drop ${save.id}'), onPressed: drop, child: const Text('Drop'))
        else
          TextButton(key: Key('held-save-drop ${save.id}'), onPressed: drop, child: const Text('Drop')),
      ],
    );
  }
}

/// A project's held saves as the window keeps them while no board of it is live: the same section, cards, details and
/// Copy as [BoardHeldSavesView], from [saves] alone, with no Resend or Drop, since no planner is reached to act on
/// them. It shows nothing while [saves] is empty.
class BoardKeptHeldSavesView extends StatelessWidget {
  /// Shows [saves] of [project], held by the planner on [machine] when one is named.
  const BoardKeptHeldSavesView({
    required this.saves,
    required this.project,
    required this.tracker,
    this.machine,
    super.key,
  });

  /// The held saves the window kept.
  final List<HeldSave> saves;

  /// The project whose saves they are.
  final String project;

  /// The name to show of the tracker the saves go to.
  final String tracker;

  /// The machine whose planner holds them, or null when the window shows only its own.
  final String? machine;

  @override
  Widget build(BuildContext context) {
    if (saves.isEmpty) return const SizedBox.shrink();
    return Card(
      key: Key('held-saves-kept $project'),
      child: Padding(
        padding: const EdgeInsets.all(Space.normal),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            _HeldSavesHead(project: project, machine: machine, saves: saves, tracker: tracker, actions: const []),
            BoardHeldSaveLines(saves: saves, project: project, tracker: tracker, machine: machine),
          ],
        ),
      ),
    );
  }
}

/// The section's head: its title and what it is, with [actions] at its top right, or under it when narrow.
class _HeldSavesHead extends StatelessWidget {
  const _HeldSavesHead({
    required this.project,
    required this.machine,
    required this.saves,
    required this.tracker,
    required this.actions,
  });

  final String project;
  final String? machine;

  /// The held saves the section shows, counted in its title, since the window counts the section as one row; null
  /// where none is left and only notes or a failed read stand, which the title then counts not and explains not.
  final List<HeldSave>? saves;

  /// The name to show of the tracker the saves go to.
  final String tracker;
  final List<Widget> actions;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final words = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          planningHeldSavesTitle(project, machine, count: saves?.length),
          key: Key('held-saves-title $project'),
          style: theme.textTheme.titleMedium,
        ),
        if (saves case final shown?) ...[
          const SizedBox(height: Space.tight),
          Text(
            shown.any((save) => save.endingKnown == 'UNKNOWN' || save.endingKnown == 'HELD')
                ? planningHeldSavesOpenExplanation(tracker)
                : planningHeldSavesExplanation(tracker),
            key: Key('held-saves-explanation $project'),
            style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant),
          ),
        ],
      ],
    );
    if (actions.isEmpty) return words;
    final buttons = Wrap(spacing: Space.small, runSpacing: Space.tight, children: actions);
    return LayoutBuilder(
      builder: (context, constraints) => constraints.maxWidth < _narrow
          ? Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                words,
                const SizedBox(height: Space.small),
                buttons,
              ],
            )
          : Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(child: words),
                const SizedBox(width: Space.normal),
                buttons,
              ],
            ),
    );
  }
}

/// The title of a project's held saves, naming the machine whose planner holds them when one is named, and how many
/// there are when [count] is given.
String planningHeldSavesTitle(String project, String? machine, {int? count}) =>
    'Held saves${count == null ? '' : ' ($count)'} · ${planningShown(project, multiline: false)}'
    '${machine == null ? '' : ' on ${planningShown(machine, multiline: false)}'}';

/// Held saves, one card each, every card opened in place for its details and closed again. A card stays open while a
/// newer save folds into it, since it is known by the oldest save it folds. [actions] gives a card's Resend and Drop,
/// shown on the card whether it is open or not; without it the cards are only read.
class BoardHeldSaveLines extends StatefulWidget {
  /// Shows [saves] of [project], held by the planner on [machine] when one is named.
  const BoardHeldSaveLines({
    required this.saves,
    required this.project,
    required this.tracker,
    this.machine,
    this.actions,
    this.resaved,
    this.linkOf,
    this.openLink,
    super.key,
  });

  /// The lines to show.
  final List<HeldSave> saves;

  /// The project whose saves they are, named in the details copied.
  final String project;

  /// The name to show of the tracker the saves go to.
  final String tracker;

  /// The machine whose planner holds them, named in the details copied; null when the window shows only its own.
  final String? machine;

  /// A line's Resend and Drop, or null for a line that offers none; null for lines that are only read.
  final Widget? Function(HeldSave save)? actions;

  /// Whether the run that made a line's save saves it again when the person asks; null where that is not known.
  final bool Function(HeldSave save)? resaved;

  /// The page of a story or issue by its id, or null where none is known.
  final Uri? Function(String target)? linkOf;

  /// Opens a page; null names each issue without a link.
  final Future<void> Function(Uri)? openLink;

  @override
  State<BoardHeldSaveLines> createState() => _BoardHeldSaveLinesState();
}

class _BoardHeldSaveLinesState extends State<BoardHeldSaveLines> {
  /// The open lines, by the oldest save each folds.
  final _open = <String>{};

  /// The lines whose every try shows, by the oldest save each folds.
  final _allTries = <String>{};

  /// What a line is known by: the oldest save it folds, which a newer save folding in leaves as it is.
  static String _line(HeldSave save) => save.folded.isEmpty ? save.id : save.folded.first;

  @override
  void didUpdateWidget(BoardHeldSaveLines old) {
    super.didUpdateWidget(old);
    // A line no longer shown is forgotten, so one resent or dropped and held again later opens closed.
    final lines = widget.saves.map(_line).toSet();
    _open.retainAll(lines);
    _allTries.retainAll(lines);
  }

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      for (final save in widget.saves)
        BoardHeldSaveLine(
          save: save,
          project: widget.project,
          tracker: widget.tracker,
          machine: widget.machine,
          open: _open.contains(_line(save)),
          onToggle: () => setState(() {
            final line = _line(save);
            if (!_open.remove(line)) _open.add(line);
          }),
          allTries: _allTries.contains(_line(save)),
          onShowAllTries: () => setState(() => _allTries.add(_line(save))),
          actions: widget.actions?.call(save),
          readOnly: widget.actions == null,
          resaved: widget.resaved?.call(save) ?? false,
          link: _issueLink(save),
          openLink: widget.openLink,
        ),
    ],
  );

  Uri? _issueLink(HeldSave save) {
    final target = planningHeldSaveIssue(save);
    if (target == null) return null;
    final link = widget.linkOf?.call(target);
    return link != null && (link.scheme == 'https' || link.scheme == 'http') ? link : null;
  }
}

/// One held save's card: its change as the title, its issue as a link, the chips Held, the short reason and the
/// tries, with Details and its [actions]; opened, four blocks: what it changes, why it is held with the forge's answer
/// word for word and its request id with Copy, its tries, and what the person can do, with Copy all details.
class BoardHeldSaveLine extends StatelessWidget {
  /// Shows [save] of [project], open or closed.
  const BoardHeldSaveLine({
    required this.save,
    required this.project,
    required this.tracker,
    required this.open,
    required this.onToggle,
    this.allTries = false,
    required this.onShowAllTries,
    this.machine,
    this.actions,
    this.readOnly = false,
    this.resaved = false,
    this.link,
    this.openLink,
    super.key,
  });

  /// The line.
  final HeldSave save;

  /// The project whose save it is.
  final String project;

  /// The name to show of the tracker the save goes to.
  final String tracker;

  /// The machine whose planner holds it, or null.
  final String? machine;

  /// Whether its details show.
  final bool open;

  /// Opens or closes it.
  final VoidCallback onToggle;

  /// Whether every try shows, not only the newest few.
  final bool allTries;

  /// Shows every try.
  final VoidCallback onShowAllTries;

  /// Its Resend and Drop, or null when it offers none.
  final Widget? actions;

  /// Whether it is only read, so that no Resend or Drop is ever offered for it.
  final bool readOnly;

  /// Whether the run that made it saves it again when the person asks.
  final bool resaved;

  /// The page of its issue, or null where none is known.
  final Uri? link;

  /// Opens [link]; null names the issue without a link.
  final Future<void> Function(Uri)? openLink;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final id = save.id;
    final issue = planningHeldSaveIssue(save);
    return Container(
      key: Key('held-save $id'),
      margin: const EdgeInsets.only(top: Space.normal),
      padding: const EdgeInsets.all(Space.normal),
      decoration: BoxDecoration(
        border: Border.all(color: theme.colorScheme.outlineVariant),
        borderRadius: BorderRadius.circular(8),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          LayoutBuilder(
            builder: (context, constraints) {
              final words = Wrap(
                spacing: Space.small,
                runSpacing: Space.tight,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  Text(
                    planningHeldSaveTitle(save),
                    key: Key('held-save-title $id'),
                    style: theme.textTheme.titleSmall?.copyWith(fontWeight: FontWeight.w600),
                  ),
                  if (issue != null) _issue(theme, issue),
                  _chip(theme, 'held', planningHeldSaveEnding(save), strong: !save.lookedUp),
                  _chip(theme, 'reason', planningHeldSaveReasonShort(save, tracker)),
                  _chip(theme, 'tries', planningHeldSaveTries(save)),
                ],
              );
              final buttons = Wrap(
                spacing: Space.small,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  Semantics(
                    label: 'Details of ${_targets()}',
                    expanded: open,
                    child: TextButton.icon(
                      key: Key('held-save-open $id'),
                      onPressed: onToggle,
                      icon: Icon(open ? Icons.expand_less : Icons.expand_more, size: 18),
                      label: Text(open ? 'Hide details' : 'Details'),
                    ),
                  ),
                  ?actions,
                ],
              );
              // On a phone the buttons go under the title and chips, so the title keeps the card's width.
              return constraints.maxWidth < _narrow
                  ? Column(crossAxisAlignment: CrossAxisAlignment.start, children: [words, buttons])
                  : Row(
                      children: [
                        Expanded(child: words),
                        const SizedBox(width: Space.small),
                        buttons,
                      ],
                    );
            },
          ),
          for (final change in save.changes)
            if (change.setsBack)
              Text(
                planningHeldSaveMovesBack(change),
                key: Key('held-save-moves-back $id ${change.target}'),
                style: theme.textTheme.bodyMedium?.copyWith(color: theme.colorScheme.error),
              ),
          if (save.earlier || save.settledByMaker || save.correctsLabels)
            Text(
              planningHeldSaveSource(save),
              key: Key('held-save-source $id'),
              style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant),
            ),
          if (planningHeldSaveLastTried(save) case final tried?)
            Text(
              tried,
              key: Key('held-save-last-tried $id'),
              style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant),
            ),
          if (save.savesUnreadable)
            Text(
              readOnly
                  ? 'The planner\'s list of the saves in this line cannot be read.'
                  : 'The planner\'s list of the saves in this line cannot be read; Resend and Drop are not offered.',
              key: Key('held-save-unreadable $id'),
            ),
          if (open) _details(theme),
        ],
      ),
    );
  }

  Widget _issue(ThemeData theme, String issue) {
    final shown = planningShown(issue, multiline: false);
    final page = link;
    final open = openLink;
    if (page == null || open == null) {
      return Text(shown, key: Key('held-save-issue ${save.id}'), style: theme.textTheme.bodyMedium);
    }
    void tap() => unawaited(open(page));
    return Semantics(
      link: true,
      label: 'Open $shown on $tracker',
      onTap: tap,
      excludeSemantics: true,
      child: InkWell(
        onTap: tap,
        child: Text(
          shown,
          key: Key('held-save-issue ${save.id}'),
          style: theme.textTheme.bodyMedium?.copyWith(
            color: theme.colorScheme.primary,
            decoration: TextDecoration.underline,
            decorationColor: theme.colorScheme.primary,
          ),
        ),
      ),
    );
  }

  Widget _chip(ThemeData theme, String kind, String label, {bool strong = false}) => Container(
    key: Key('held-save-chip-box ${save.id} $kind'),
    padding: const EdgeInsets.symmetric(horizontal: Space.small, vertical: 2),
    decoration: BoxDecoration(
      color: strong ? theme.colorScheme.errorContainer : theme.colorScheme.surfaceContainerHighest,
      borderRadius: BorderRadius.circular(12),
    ),
    child: Text(
      label,
      key: Key('held-save-chip ${save.id} $kind'),
      style: theme.textTheme.labelSmall?.copyWith(
        color: strong ? theme.colorScheme.onErrorContainer : theme.colorScheme.onSurfaceVariant,
      ),
    ),
  );

  /// The items the line would change, for the Details control's label.
  String _targets() {
    final open = save.open.isEmpty ? save.commands : save.open;
    final targets = {for (final command in open) command.target};
    return targets.isEmpty ? 'a held save' : planningShown(targets.join(', '), multiline: false);
  }

  Widget _block(ThemeData theme, String kind, String heading, List<Widget> children) => Padding(
    padding: const EdgeInsets.only(top: Space.normal),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          heading,
          key: Key('held-save-block ${save.id} $kind'),
          style: theme.textTheme.labelLarge?.copyWith(fontWeight: FontWeight.w600),
        ),
        const SizedBox(height: Space.tight),
        ...children,
      ],
    ),
  );

  Widget _details(ThemeData theme) {
    final id = save.id;
    final quiet = theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final head = theme.textTheme.labelSmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final several = {for (final change in save.changes) change.target}.length > 1;
    final answer = save.answerTold;
    final folded = save.folded.length;
    Widget cell(Widget child) => Padding(
      padding: const EdgeInsets.symmetric(vertical: Space.tight, horizontal: Space.tight),
      child: child,
    );
    return Column(
      key: Key('held-save-details $id'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _block(theme, 'change', 'What this save changes', [
          for (final command in save.commands)
            if (command.creates case final creates? when command.open) ...[
              Text(planningHeldCreates(command, creates), key: Key('held-save-creates ${command.id}')),
              if (creates.issueTitles.isNotEmpty)
                Text(
                  planningShown('With the issues: ${creates.issueTitles.join('; ')}.', multiline: false),
                  key: Key('held-save-creates-issues ${command.id}'),
                  style: quiet,
                ),
              if (!creates.outcomeKnown)
                Text(planningHeldOutcomeUnknown, key: Key('held-save-creates-unknown ${command.id}'), style: quiet),
              if (creates.standing case final item?)
                Text(planningHeldStanding(item), key: Key('held-save-creates-standing ${command.id}'), style: quiet),
            ],
          for (final command in save.commands)
            if (command.kind == 'CORRECT_LABELS' && command.open)
              Text(planningHeldLabels(command), key: Key('held-save-labels ${command.id}')),
          if (save.changes.isEmpty && !save.creates && !save.correctsLabels)
            Text('It changes no field the board names.', style: quiet),
          if (save.changes.isNotEmpty)
            Table(
              defaultColumnWidth: const IntrinsicColumnWidth(),
              defaultVerticalAlignment: TableCellVerticalAlignment.middle,
              children: [
                TableRow(
                  children: [
                    cell(Text('Field', style: head)),
                    cell(Text('On $tracker now', style: head)),
                    cell(Text('Your save', style: head)),
                  ],
                ),
                for (final (at, change) in save.changes.indexed)
                  TableRow(
                    children: [
                      cell(
                        Text(
                          planningShown(
                            several
                                ? '${change.target} ${planningHeldField(change.field)}'
                                : planningHeldField(change.field),
                            multiline: false,
                          ),
                          key: Key('held-save-field $id $at'),
                        ),
                      ),
                      cell(
                        Text(
                          planningShown(_read(change), multiline: false),
                          key: Key('held-save-before $id $at'),
                          style: change.read == HeldValueRead.never
                              ? quiet?.copyWith(fontStyle: FontStyle.italic)
                              : TextStyle(
                                  decoration: TextDecoration.lineThrough,
                                  color: theme.colorScheme.onSurfaceVariant,
                                ),
                        ),
                      ),
                      cell(
                        Text(
                          planningShown(change.saved ?? 'removed', multiline: false),
                          key: Key('held-save-after $id $at'),
                          style: const TextStyle(fontWeight: FontWeight.w600),
                        ),
                      ),
                    ],
                  ),
              ],
            ),
          for (final (at, change) in save.changes.indexed)
            if (change.readAt case final read?)
              Text(
                planningShown(
                  '${planningHeldField(change.field)} of ${change.target} last read on $tracker '
                  '${planningLocalTime(read.toIso8601String())}.',
                  multiline: false,
                ),
                key: Key('held-save-read $id $at'),
                style: quiet,
              ),
          if (save.changes.isNotEmpty)
            Text(planningHeldSaveWhere(save, project), key: Key('held-save-where $id'), style: quiet),
          if (save.commands.length > 1) ...[
            const SizedBox(height: Space.tight),
            Text('Still to be saved', style: head),
            for (final command in save.open)
              Text(planningHeldCommand(command), key: Key('held-save-command ${command.id}'), style: quiet),
            if (save.commands.length - save.open.length case final written when written > 0)
              Text(
                '$written of its ${save.commands.length} parts ${written == 1 ? 'is' : 'are'} saved already.',
                key: Key('held-save-written $id'),
                style: quiet,
              ),
          ],
        ]),
        _block(theme, 'why', save.lookedUp ? 'How it stands' : 'Why it is held', [
          Text(
            save.reason.isEmpty ? 'The planner names no reason.' : planningShown(save.reason, multiline: false),
            key: Key('held-save-why $id'),
          ),
          // The reason may name them itself; nothing is said twice.
          if (save.matchesNamed.any((match) => !save.reason.contains(match)))
            Text(planningHeldMatches(save, tracker), key: Key('held-save-matches $id')),
          if (answer != null) ...[
            const SizedBox(height: Space.tight),
            Container(
              padding: const EdgeInsets.all(Space.small),
              decoration: BoxDecoration(
                color: theme.colorScheme.surfaceContainerHighest,
                borderRadius: BorderRadius.circular(4),
              ),
              child: SelectableText(
                planningHeldAnswer(answer),
                key: Key('held-save-answer $id'),
                style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
              ),
            ),
            if (answer.requestNamed case final request?)
              Wrap(
                crossAxisAlignment: WrapCrossAlignment.center,
                spacing: Space.small,
                children: [
                  Text('${_first(tracker)} request id', style: head),
                  SelectableText(
                    _oneLine(request),
                    key: Key('held-save-request $id'),
                    style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
                  ),
                  TextButton(
                    key: Key('held-save-copy-request $id'),
                    // What is copied is what is shown, never a control or direction character the screen leaves out.
                    onPressed: () => unawaited(Clipboard.setData(ClipboardData(text: _oneLine(request)))),
                    child: const Text('Copy'),
                  ),
                ],
              ),
          ],
        ]),
        _block(theme, 'tries', 'Tries', [
          ..._tries(),
          if (folded > 1)
            Padding(
              padding: const EdgeInsets.only(top: Space.tight),
              child: Text(planningHeldFoldNote(folded), key: Key('held-save-fold $id'), style: quiet),
            ),
        ]),
        _block(theme, 'do', 'What you can do', [
          Text(_help(), key: Key('held-save-help $id')),
          TextButton(
            key: Key('held-save-copy $id'),
            onPressed: () => unawaited(
              Clipboard.setData(
                ClipboardData(
                  text: planningHeldSaveDetails(save, project: project, tracker: tracker, machine: machine),
                ),
              ),
            ),
            child: const Text('Copy all details'),
          ),
        ]),
      ],
    );
  }

  /// The tries, newest first: the newest few, with a Show all, then every one in a bounded list that builds only the
  /// tries in view.
  List<Widget> _tries() {
    final count = save.tries.length;
    String line(int newest) {
      final at = count - 1 - newest;
      return planningHeldTryLine(save, at, save.tries[at]);
    }

    Widget tried(int newest, [FocusNode? focusNode]) {
      final at = count - 1 - newest;
      return SelectableText(line(newest), key: Key('held-save-try ${save.id} $at'), focusNode: focusNode);
    }

    if (count <= _firstTries) return [for (var newest = 0; newest < count; newest++) tried(newest)];
    if (allTries) {
      return [_AllTries(key: Key('held-save-tries ${save.id}'), count: count, line: line, item: tried)];
    }
    return [
      for (var newest = 0; newest < _firstTries; newest++) tried(newest),
      Align(
        alignment: Alignment.centerLeft,
        child: TextButton(
          key: Key('held-save-tries-all ${save.id}'),
          onPressed: onShowAllTries,
          child: Text('Show all ${planningHeldSaveTriesCount(save)}'),
        ),
      ),
    ];
  }

  String _help() {
    if (readOnly) {
      return 'The planner that holds this save is not reached now; Resend and Drop show here once it is.';
    }
    if (save.savesUnreadable) {
      return 'The planner\'s list of the saves in this line cannot be read, so it is neither resent nor dropped here.';
    }
    if (save.lookedUp) {
      return 'Nothing for now. The planner reads the board again to tell whether the save is written, and sends by '
          'itself what is missing. It asks you only if it cannot tell.';
    }
    if (!save.mayResend && _notAllowed.contains(_heldReason(save))) {
      return 'The planner refused this save for what it would write, so sending it again cannot pass. Drop it: the '
          'board then shows $tracker\'s value again, and the change can be made anew.';
    }
    if (resaved) {
      return 'A run made this save, and nothing of it was written. Save again has the run save it once more, checked '
          'against the board as it stands now. Drop it to leave the board as it is.';
    }
    if (save.settledByMaker) {
      return 'A run made this save and settles it: stop the work of its story or start it again. Drop it only once you '
          'have checked the issue on $tracker: the board then shows $tracker\'s value again.';
    }
    if (!save.mayResend) {
      return 'The planner does not send this save again. Drop it once you have checked the issue on $tracker: the '
          'board then shows $tracker\'s value again.';
    }
    if (save.endingKnown == 'REFUSED' && _changedOnTracker.contains(_heldReason(save))) {
      return 'The item was changed on $tracker after you made this save. A resend is still checked against the item as '
          'you saw it then, so it is refused again while that change stands. Drop the save and make the change anew on '
          'the item as it stands now.';
    }
    if (save.setsBack) {
      return 'The issue stands past this save, so sending it again would move the issue back. Drop it: the board '
          'then shows $tracker\'s value again. Resend anyway only if you want the issue back there.';
    }
    if (save.matchesNamed.isNotEmpty) {
      return 'Look on $tracker at the items named above. If one of them is this save\'s, drop the save; if none is, '
          'resend it.';
    }
    if (save.mayStand) {
      return 'Look on $tracker first whether the new item stands. If it does, drop the save; if it does not, resend '
          'it.';
    }
    if (save.endingKnown == 'HELD') {
      return 'Look on $tracker whether what is shown above stands already. If it does, drop the save; if it does not, '
          'resend it.';
    }
    return 'Resend once $tracker answers again; the save is sent as it is shown above. Drop it if the change is no '
        'longer wanted: the board then shows $tracker\'s value again.';
  }
}

/// The list of every try of a line, newest first: as high as the newest tries shown before Show all, or half the
/// window where that is lower, scrolling on its own with its scrollbar always shown, built lazily, with the keyboard
/// focus on its first try so that a person who pressed Show all lands in it.
class _AllTries extends StatefulWidget {
  const _AllTries({required this.count, required this.line, required this.item, super.key});

  /// How many tries the list holds.
  final int count;

  /// The text of the try [newest] places from the newest.
  final String Function(int newest) line;

  /// The try [newest] places from the newest; the first is given [focusNode] to take the keyboard focus.
  final Widget Function(int newest, FocusNode? focusNode) item;

  @override
  State<_AllTries> createState() => _AllTriesState();
}

class _AllTriesState extends State<_AllTries> {
  final _first = FocusNode(debugLabel: 'newest try');
  final _scroll = ScrollController();

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) _first.requestFocus();
    });
  }

  @override
  void dispose() {
    _first.dispose();
    _scroll.dispose();
    super.dispose();
  }

  /// The height the newest tries shown before Show all take at [width], each laid out as its selectable line is.
  double _firstTriesHeight(BuildContext context, double width) {
    final style = DefaultTextStyle.of(context).style;
    var height = 0.0;
    for (var newest = 0; newest < math.min(_firstTries, widget.count); newest++) {
      final painter = TextPainter(
        text: TextSpan(text: widget.line(newest), style: style),
        textDirection: Directionality.of(context),
        textScaler: MediaQuery.textScalerOf(context),
        strutStyle: StrutStyle.fromTextStyle(style),
      )..layout(maxWidth: math.max(0, width - _caretRoom));
      height += painter.height;
      painter.dispose();
    }
    return height;
  }

  @override
  Widget build(BuildContext context) => Semantics(
    label: 'All ${widget.count} tries',
    container: true,
    child: LayoutBuilder(
      builder: (context, constraints) => SizedBox(
        height: math.min(_firstTriesHeight(context, constraints.maxWidth), MediaQuery.sizeOf(context).height / 2),
        child: Scrollbar(
          controller: _scroll,
          thumbVisibility: true,
          // The list's one scrollbar is this one, not a second one the desktop's scroll behavior would add.
          child: ScrollConfiguration(
            behavior: ScrollConfiguration.of(context).copyWith(scrollbars: false),
            child: ListView.builder(
              controller: _scroll,
              physics: const ClampingScrollPhysics(),
              itemCount: widget.count,
              itemBuilder: (context, newest) => widget.item(newest, newest == 0 ? _first : null),
            ),
          ),
        ),
      ),
    ),
  );
}

/// A field of an item as the person knows it: an issue's state is its Status on the board.
String planningHeldField(String field) {
  if (field == 'state') return 'Status';
  if (field.isEmpty) return 'Field';
  return field[0].toUpperCase() + field.substring(1);
}

/// What a held save changes, as its card's title: its first change, and how many more it makes; where it changes no
/// field the board names, where it comes from.
String planningHeldSaveTitle(HeldSave save) {
  if (save.changes.isEmpty) {
    for (final command in save.commands) {
      if (command.creates case final creates? when command.open) {
        return planningShown('New ${command.makesStory ? 'story' : 'issue'}: ${creates.title}', multiline: false);
      }
    }
    for (final command in save.commands) {
      if (command.kind == 'CORRECT_LABELS' && command.open) {
        return planningShown('Labels of ${command.target}', multiline: false);
      }
    }
    return planningHeldSaveSource(save);
  }
  final first = save.changes.first;
  final more = save.changes.length - 1;
  final field = planningHeldField(first.field);
  // A saved text's line breaks become one space each run, so its paragraphs do not run into each other.
  final saved = first.saved?.replaceAll(RegExp(r'[\r\n\u2028\u2029]+'), ' ');
  return planningShown(
    '${first.field == 'attachment' && saved == null ? [field, ?first.now, 'removed'].join(' ') : '$field to ${saved ?? 'removed'}'}'
    '${more == 0 ? '' : ' and $more more'}',
    multiline: false,
  );
}

/// What sending a held state change again would do to an issue the work has carried on, in one sentence.
String planningHeldSaveMovesBack(HeldChange change) => planningShown(
  'Resending would move ${change.target} back from ${change.valueRead ?? 'its state now'} to ${change.saved ?? 'no state'}.',
  multiline: false,
);

/// The story or issue a held save is about: its first change's, else its first command's; null where it names none.
String? planningHeldSaveIssue(HeldSave save) {
  if (save.changes.isNotEmpty) return save.changes.first.target;
  if (save.open.isNotEmpty) return save.open.first.target;
  if (save.commands.isNotEmpty) return save.commands.first.target;
  return null;
}

/// Where a held save applies, in one sentence per item it changes.
String planningHeldSaveWhere(HeldSave save, String project) {
  final fields = <String, List<String>>{};
  for (final change in save.changes) {
    (fields[change.target] ??= []).add(change.field);
  }
  final shown = planningShown(project, multiline: false);
  return planningShown(
    [for (final MapEntry(key: target, value: names) in fields.entries) _where(target, names, shown)].join(' '),
    multiline: false,
  );
}

String _where(String target, List<String> names, String project) {
  final others = [
    for (final name in names)
      if (name != 'state') planningHeldField(name).toLowerCase(),
  ].join(', ');
  if (!names.contains('state')) return 'Sets the $others of $target in project $project.';
  return others.isEmpty
      ? 'Moves $target on the board of project $project.'
      : 'Moves $target on the board of project $project and sets its $others.';
}

/// How a held save stands, in a word or three for its chip.
String planningHeldSaveEnding(HeldSave save) => switch (save.endingKnown) {
  'UNKNOWN' => 'Being looked up',
  'REFUSED' => 'Refused',
  _ => 'Held',
};

/// The items on [tracker] that read like what a held save makes, in one sentence.
String planningHeldMatches(HeldSave save, String tracker) =>
    planningShown('These read like it on $tracker: ${save.matchesNamed.join(', ')}', multiline: false);

/// The reasons of a save refused because its item was changed on the tracker after it was made.
const _changedOnTracker = {'Changed', 'StaleRevision'};

/// The reasons of a save the planner refused for what it would write.
const _notAllowed = {'NotSavable', 'NotOffered'};

/// The first command of [save] refused or held, whose reason is the save's; null where none is.
HeldCommand? _holding(HeldSave save) =>
    save.commands.where((each) => each.state == 'REFUSED' || each.state == 'HELD').firstOrNull;

/// The planner's own word for why [save] is held, which advice is chosen by; empty where a failure nobody foresaw, a
/// write not yet known or items that read like it say more than that word.
String _heldReason(HeldSave save) {
  final command = _holding(save);
  if (command == null || command.failureKind.isNotEmpty || save.lookedUp || save.matchesNamed.isNotEmpty) return '';
  return command.reason;
}

/// Why a save to [tracker] is held, in a few words for its chip: by the kind of a failure nobody foresaw, else that it may
/// be written, else by the reason of its first command refused or held.
String planningHeldSaveReasonShort(HeldSave save, String tracker) {
  final command = _holding(save);
  if (command != null && command.failureKind.isNotEmpty) {
    return planningShown('Failed: ${command.failureKind}', multiline: false);
  }
  if (save.lookedUp) return 'May be written';
  if (save.matchesNamed.isNotEmpty) return 'Similar items found';
  return switch (_heldReason(save)) {
    'Unreachable' => '${_first(tracker)} unreachable',
    final reason when _changedOnTracker.contains(reason) => 'Changed on $tracker',
    'CredentialRefused' => 'Login refused',
    'NoForgeAccess' => 'No access',
    final reason when _notAllowed.contains(reason) => 'Not allowed',
    'PartlySaved' => 'Partly saved',
    'NoSuchStory' || 'NoSuchIssue' => 'Not found',
    'WorkflowMissing' => 'No workflow',
    'Unreadable' => 'Not readable',
    'ItemsDirectoryRefused' => 'Directory refused',
    'BasisIncomplete' => 'Board incomplete',
    'InStory' => 'In a story',
    'Busy' => 'Planner busy',
    'LabelsNotKept' => 'Labels not kept',
    _ => 'Not saved',
  };
}

/// One try, as the Tries block shows it: when it ended, how it was made and how it ended. The first saves of a line
/// are its saves, the first of them on the board or by a run; a try past them is a resend.
String planningHeldTryLine(HeldSave save, int at, HeldTry tried, {DateTime? now}) {
  final time = tried.endedAt == null ? 'time not known' : planningLocalTime(tried.endedAt!.toIso8601String(), now: now);
  final saves = save.folded.length;
  // Without the line's saves, or with its older tries cut, the place of a try says nothing of how it was made.
  final how = save.folded.isEmpty || save.tries.length >= _mostTries
      ? 'tried'
      : at == 0
      ? (save.earlier
            ? 'saved elsewhere'
            : save.settledByMaker
            ? 'saved by a run'
            : 'saved on the board')
      : at < saves
      ? 'saved again'
      : 'resent';
  final result = switch (tried.result) {
    'REFUSED' => 'refused',
    'HELD' => 'held',
    _ => 'not known',
  };
  return planningShown('$time · $how · $result${_outcomes(tried)}', multiline: false);
}

/// How each command of a try over several ended, the items that ended alike together; empty for a try of one.
String _outcomes(HeldTry tried) {
  final by = <String, List<String>>{};
  for (final outcome in tried.outcomesTold) {
    (by[_endingWords(outcome.endingKnown)] ??= []).add(outcome.target);
  }
  return [for (final MapEntry(:key, :value) in by.entries) ' · $key: ${value.join(', ')}'].join();
}

String _endingWords(String ending) => switch (ending) {
  'SAVED' => 'saved',
  'REFUSED' => 'refused',
  'NOT_SENT' => 'not sent',
  'UNKNOWN' => 'may be written',
  'NEEDLESS' => 'not needed',
  'HELD' => 'held',
  _ => 'not known',
};

const _counted = ['', 'one', 'two', 'three', 'four', 'five', 'six', 'seven', 'eight', 'nine', 'ten'];

/// What a line folding [saves] saves of one change means for Resend and Drop.
String planningHeldFoldNote(int saves) {
  final word = saves < _counted.length ? _counted[saves] : '$saves';
  final head = word[0].toUpperCase() + word.substring(1);
  return '$head saves of the same change are folded into this line. Resend sends it once; Drop drops all $word.';
}

/// Where a held save comes from, in one sentence.
String planningHeldSaveSource(HeldSave save) {
  if (save.earlier) {
    final where = save.repositoryNamed.isEmpty ? 'another repository' : save.repositoryNamed;
    return planningShown(
      'Kept from $where${save.branchNamed.isEmpty ? '' : ' on ${save.branchNamed}'}; it is never written here.',
      multiline: false,
    );
  }
  if (save.settledByMaker) return 'A save of a run.';
  for (final command in save.commands) {
    if (command.kind == 'CORRECT_LABELS' && command.open) {
      return planningShown(
        'A correction of the labels of ${command.target}, asked from its warning on the board.',
        multiline: false,
      );
    }
  }
  return 'A save made on the board.';
}

/// What a held labels correction changes, in one sentence.
String planningHeldLabels(HeldCommand command) =>
    planningShown('Corrects the labels of ${command.target} to the planner\'s labels.', multiline: false);

/// When a held save was last tried, in one sentence in local time; null for a save with no try kept.
String? planningHeldSaveLastTried(HeldSave save, {DateTime? now}) {
  DateTime? last;
  for (final tried in save.tries) {
    final at = tried.endedAt;
    if (at != null && (last == null || at.isAfter(last))) last = at;
  }
  if (last == null) return save.tries.isEmpty ? null : 'When it was last tried is not known.';
  return planningShown('Last tried ${planningLocalTime(last.toIso8601String(), now: now)}.', multiline: false);
}

/// How often a line was tried, and whether it folds several saves of one change; a line tried as often as the
/// planner sends tries for names no exact count, since older ones are left out.
String planningHeldSaveTries(HeldSave save) {
  final tries = planningHeldSaveTriesCount(save);
  return save.folded.length > 1 ? '$tries, same change' : tries;
}

/// How many tries a line has in words; a line tried [_mostTries] times or more names no exact count.
String planningHeldSaveTriesCount(HeldSave save) {
  final count = save.tries.length;
  return count >= _mostTries
      ? '$_mostTries or more tries'
      : count == 1
      ? '1 try'
      : '$count tries';
}

/// What a held command makes and where, in one sentence.
String planningHeldCreates(HeldCommand command, HeldCreate creates) => planningShown(
  'Creates the ${command.makesStory ? 'story' : 'issue'} "${creates.title}" in ${command.target}.',
  multiline: false,
);

/// That the tracker did not say whether a held create's last try made its item.
const planningHeldOutcomeUnknown = 'Whether the last try created it is not known.';

/// The question before a held create the tracker may already hold is sent again.
const planningHeldResendQuestion = 'Send the new item again?';

/// Why the question is asked.
const planningHeldResendWarning =
    'The tracker did not say whether the last try made it, so it may already stand; sending it again may make a '
    'second one.';

/// The question before a save the planner is looking up is sent again.
const planningHeldResendLookedUpQuestion = 'Send the save again?';

/// Why the question is asked.
const planningHeldResendLookedUpWarning =
    'It may already be written. The planner is reading the board again to tell, and sends what is missing by itself.';

/// The item that already stands under a held create's title.
String planningHeldStanding(HeldStanding item) =>
    planningShown('Already standing under this title: ${item.id} ${item.title}', multiline: false);

/// One command: its target, where it stands and why.
String planningHeldCommand(HeldCommand command) {
  final state = command.endingKnown.isNotEmpty
      ? _endingWords(command.endingKnown)
      : switch (command.state) {
          'QUEUED' => 'waiting',
          'DONE' => 'saved',
          'REFUSED' => 'refused',
          'HELD' => 'held',
          _ => 'not known',
        };
  final reason = command.reason.isEmpty || command.reason == 'NONE'
      ? ''
      : ' · ${command.failureKind.isEmpty ? command.reason : 'failed: ${command.failureKind}'}${command.subject.isEmpty ? '' : ': ${command.subject}'}';
  return planningShown('${command.target} · $state$reason', multiline: false);
}

String _read(HeldChange change) => switch (change.read) {
  HeldValueRead.never => 'not read',
  HeldValueRead.empty => 'empty',
  HeldValueRead.value => change.valueRead!,
};

/// The forge's answer word for word, after its status.
String planningHeldAnswer(HeldAnswer answer) =>
    '${answer.statusShown == 0 ? 'No status' : 'HTTP ${answer.statusShown}'}${answer.text.isEmpty ? '' : ' · ${_oneLine(answer.text)}'}';

/// [text] on one line: each line break or tab a space, so the forge's words stay apart, then without the control and
/// direction characters the screen never shows.
String _oneLine(String text) =>
    planningShown(text.replaceAll(RegExp(r'\r\n|[\r\n\t\u2028\u2029\x0b\x0c\x85]'), ' '), multiline: false);

/// The whole record of a held save as text, for the person to copy: its project and machine, where it comes from, why
/// it is held, the saves it folds, what it would change, the forge's answer with its request id, every try and every
/// command; Copy all details lists every try, oldest first. Times are in UTC, so a copy reads alike wherever it is pasted.
String planningHeldSaveDetails(HeldSave save, {required String project, required String tracker, String? machine}) {
  String utc(DateTime? at) => at == null ? 'time not known' : at.toUtc().toIso8601String();
  final answer = save.answerTold;
  final lines = [
    planningHeldSavesTitle(project, machine),
    planningHeldSaveSource(save),
    if (save.endingKnown.isNotEmpty) 'Ending: ${planningHeldSaveEnding(save)}',
    if (save.reason.isNotEmpty) 'Why: ${save.reason}',
    if (save.matchesNamed.isNotEmpty) planningHeldMatches(save, tracker),
    'Saves: ${save.savesUnreadable ? 'the list cannot be read' : save.folded.join(', ')}',
    for (final change in save.changes)
      'Change: ${change.target} ${change.field}: ${_read(change)} to ${change.saved ?? 'removed'}'
          '${change.readAt == null ? '' : ' (last read on $tracker ${utc(change.readAt)})'}'
          '${change.setsBack ? ' - resending would move it back' : ''}',
    if (answer != null) 'Answer: ${planningHeldAnswer(answer)}',
    if (answer?.requestNamed case final id?) 'Request id: ${_oneLine(id)}',
    for (final tried in save.tries)
      'Try: ${utc(tried.endedAt)} · ${tried.result} · ${tried.reason}${_outcomes(tried)}'
          '${tried.answerTold == null ? '' : ' · ${planningHeldAnswer(tried.answerTold!)}'}',
    for (final command in save.commands) 'Command: ${planningHeldCommand(command)}',
    for (final command in save.commands)
      if (command.kind == 'CORRECT_LABELS' && command.open) 'Labels: ${planningHeldLabels(command)}',
    for (final command in save.commands)
      if (command.creates case final creates? when command.open) ...[
        'Creates: ${planningHeldCreates(command, creates)}',
        if (creates.issueTitles.isNotEmpty) 'With the issues: ${creates.issueTitles.join('; ')}',
        if (!creates.outcomeKnown) planningHeldOutcomeUnknown,
        if (creates.standing case final item?) planningHeldStanding(item),
      ],
  ];
  return lines.map((line) => planningShown(line, multiline: false)).join('\n');
}

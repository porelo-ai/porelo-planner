import '../plans/board_runs.dart';

import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:porelo_block/porelo_block.dart';

import '../board/held_models.dart';
import '../plans/machine_plans.dart';
import '../plans/run_models.dart';
import '../board/board_place.dart';
import '../shared/reading.dart';
import '../board/planning_board.dart';
import '../plans/project_work.dart';
import '../plans/story_work.dart';
import '../board/ui/held_saves.dart';
import '../plans/ui/story_work_attention.dart';
import '../shared/ui/style.dart';
import 'block_window.dart';
import 'seen_marks.dart';
import 'block_place.dart';

/// One row of Needs you, from a machine's planning of one project.
sealed class NeedsYouPanel implements BlockPanel {
  NeedsYouPanel({required this.id, required this.machine, required this.provider, required this.since});

  @override
  final String id;

  @override
  final String machine;

  /// The provider's name, which the row is shown and marked by.
  final String provider;

  @override
  final DateTime since;

  /// The project whose planning says it.
  @override
  String get project;

  /// What of the row is drawn: two of one are the same row, unchanged.
  Object get shown;

  /// The words the person's search looks in.
  String get words;

  @override
  bool matches(String query) => words.toLowerCase().contains(query.trim().toLowerCase());
}

/// A story's ended work, or an issue that waits for the person.
class NeedsYouWork extends NeedsYouPanel {
  /// Shows [row]; [onSeen] marks it seen.
  NeedsYouWork({
    required super.id,
    required super.machine,
    required super.provider,
    required super.since,
    required this.row,
    required this.onSeen,
  });

  /// What the board said.
  final PlanningAttention row;

  /// Marks it seen.
  final VoidCallback onSeen;

  @override
  String get project => row.project;

  @override
  String get words =>
      '${row.story.id} ${row.story.title} ${row.issue?.id ?? ''} ${row.ended?.reason ?? ''} ${row.project} $provider';

  @override
  BlockUrgency get urgency => switch ((row.issue, row.ended)) {
    (null, final ended?) when ended.finished == true && !ended.declaredStop => BlockUrgency.finishedWell,
    (null, _?) => BlockUrgency.finishedBadly,
    _ => BlockUrgency.waiting,
  };

  @override
  String get title => planningShown(
    '${row.issue?.id ?? row.story.id} — ${row.issue?.title ?? row.story.title}'
    '${row.issue == null ? ': its work ended' : ' needs you'}',
    multiline: false,
  );

  @override
  Object get shown => (
    id,
    machine,
    since,
    title,
    urgency,
    identityHashCode(row.board),
    row.board.isDisposed,
    !row.board.isDisposed && row.board.live,
    row.revision,
    row.reason,
    row.ended?.at,
    row.ended?.outcome,
    row.ended?.reason,
    row.issue?.state,
    row.issue?.attention,
    row.issue?.readingStopped,
    row.issue?.rounds,
  );

  @override
  Widget build(BuildContext context) => SingleChildScrollView(
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        StoryWorkAttentionView(row: row, machine: provider, resolved: false),
        Align(
          alignment: Alignment.centerLeft,
          child: TextButton(key: ValueKey('story-seen $id'), onPressed: onSeen, child: const Text('Seen')),
        ),
      ],
    ),
  );

  @override
  Widget? resolved(BuildContext context) => SingleChildScrollView(
    child: StoryWorkAttentionView(row: row, machine: provider, resolved: true),
  );
}

/// An item read from a hidden project's work; opening it selects its project before reading the story.
class NeedsYouProjectItem extends NeedsYouPanel {
  /// Shows the planner's item and opens its story through the window.
  NeedsYouProjectItem({
    required super.id,
    required super.machine,
    required super.provider,
    required super.since,
    required this.project,
    required this.item,
    required this.open,
  });

  @override
  final String project;

  /// The item the project's work names.
  final ProjectWorkNeed item;

  /// Opens the item's story on its own board.
  final VoidCallback open;

  @override
  String get title => planningShown('${item.issue} needs you', multiline: false);

  @override
  String get words => '${item.issue} ${item.story} ${item.reason} $project $provider';

  @override
  BlockUrgency get urgency => BlockUrgency.waiting;

  @override
  Object get shown => (id, machine, since, title, item.story, item.reason);

  @override
  Widget build(BuildContext context) => SingleChildScrollView(
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(planningShown('${item.issue} · ${item.story} · $project on $provider')),
        Text(planningShown(item.reason)),
        TextButton(onPressed: open, child: const Text('Open story')),
      ],
    ),
  );

  @override
  Widget? resolved(BuildContext context) => Text(planningShown('${item.issue} no longer needs you.'));
}

/// The saves one project's planner holds for the person.
class NeedsYouHeldSaves extends NeedsYouPanel {
  /// Shows [saves], held when the row was last read, through the board [live] names while it is read whole.
  NeedsYouHeldSaves({
    required super.id,
    required super.machine,
    required super.provider,
    required super.since,
    required this.project,
    required this.saves,
    this.notes = const [],
    required this.boards,
    required this.openLink,
  });

  @override
  final String project;

  /// The saves held when the row was read.
  final List<HeldSave> saves;

  /// The notes on held saves the planner settled or resent on its own, not closed yet when the row was read.
  final List<HeldNote> notes;

  /// The boards, whose current one resends and drops them.
  final MachineBoards boards;

  /// Opens an issue's page.
  final Future<void> Function(Uri) openLink;

  /// The board the saves can be resent and dropped through now: live, read whole and holding saves; null while there is
  /// none, so nothing acts on a board that may be disposed.
  ProjectBoard? get live => boards.sources
      .where(
        (board) =>
            board.project == project &&
            boards.machineOf(board) == provider &&
            !board.isDisposed &&
            board.live &&
            board.snapshot?.complete == true &&
            (board.heldSavesReported || board.heldSavesReadProblem != null) &&
            (board.heldSaves.isNotEmpty || board.heldNotes.isNotEmpty || board.heldSavesReadProblem != null),
      )
      .firstOrNull;

  @override
  String get words => 'held saves $project $provider';

  @override
  BlockUrgency get urgency => BlockUrgency.waiting;

  @override
  String get title => planningShown(
    saves.isEmpty ? 'Held saves · $project on $provider' : 'Held saves (${saves.length}) · $project on $provider',
    multiline: false,
  );

  @override
  Object get shown => (
    id,
    machine,
    since,
    title,
    Object.hashAll(saves.map(identityHashCode)),
    Object.hashAll(notes.map(identityHashCode)),
  );

  @override
  Widget build(BuildContext context) => SingleChildScrollView(
    child: ListenableBuilder(
      listenable: boards,
      builder: (context, _) {
        if (live case final board?) return BoardHeldSavesView(board: board, machine: provider, openLink: openLink);
        // The screen's own read-only form, so a kept row says what the live one says, without Resend and Drop.
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          mainAxisSize: MainAxisSize.min,
          children: [
            BoardKeptHeldSavesView(saves: saves, project: project, machine: provider),
            Padding(
              padding: const EdgeInsets.all(Space.normal),
              child: Text(
                planningShown(
                  'The planning board of $project on $provider is not read; Resend and Drop return when it is.',
                  multiline: false,
                ),
                key: ValueKey('held-saves-kept-why $project'),
              ),
            ),
          ],
        );
      },
    ),
  );

  @override
  Widget? resolved(BuildContext context) => SingleChildScrollView(
    child: Padding(
      padding: const EdgeInsets.all(Space.normal),
      child: Text(
        planningShown(
          'Held saves · $project on $provider: none held any more '
          '(${saves.length} ${saves.length == 1 ? 'was' : 'were'} held)',
          multiline: false,
        ),
        key: ValueKey('held-saves-resolved $project'),
      ),
    ),
  );
}

/// The block's rows in Needs you, from the boards: a row stays as it was last read while its board is gone, not live or
/// not read whole, and ends only on a whole board that no longer says it.
class NeedsYou extends ValueNotifier<List<BlockPanel>> {
  /// Follows [plans], [marks] and the machines of [host].
  NeedsYou(this.host, this.plans, this.marks, {DateTime Function()? clock})
    : _clock = clock ?? DateTime.now,
      super(const []) {
    plans.addListener(_changed);
    marks.addListener(_changed);
    host.machines.addListener(_changed);
    _changed();
  }

  /// The window.
  final BlockHost host;

  /// The boards with their runs and plans.
  final MachinePlans plans;

  /// The boards.
  MachineBoards get boards => plans.boards;

  /// What the person marked seen.
  final SeenMarks marks;

  final DateTime Function() _clock;
  var _rows = <String, NeedsYouPanel>{};
  bool _forgetting = false;
  bool _disposed = false;

  void _changed() {
    if (_disposed) return;
    final rows = <String, NeedsYouPanel>{};
    for (final entry in plans.needsYou) {
      final board = entry.attention.board;
      rows[entry.id] = NeedsYouWork(
        id: entry.id,
        machine: _machineOf(entry.id, board),
        provider: entry.machine,
        since: _sinceOf(entry.id, entry.attention.ended),
        row: entry.attention,
        onSeen: () => _seen(entry.id, entry.machine, entry.attention),
      );
    }
    // A project not shown has the items its work read names, while its listed count says any.
    for (final board in boards.sources) {
      if (board.live || boards.entryOf(board)?.needsYou == 0) continue;
      final work = plans.workOf(board)?.value;
      if (work is! ProjectWorkKnown) continue;
      final provider = boards.machineOf(board);
      for (final item in work.read.needsYou) {
        final id = 'reading $provider/${board.project}/${item.issue}';
        rows[id] = NeedsYouProjectItem(
          id: id,
          machine: _machineOf(id, board),
          provider: provider,
          since: _sinceOf(id, null),
          project: board.project,
          item: item,
          open: () => host.go(
            BlockPlace(
              machine: _machineOf(id, board),
              place: planningPlaceWritten(
                BoardPlace(
                  project: board.project,
                  source: boards.sourceOf(board),
                  story: item.story,
                  issue: item.issue,
                ),
              ),
            ),
          ),
        );
      }
    }
    for (final board in boards.sources) {
      if (board.heldSaves.isEmpty && board.heldNotes.isEmpty && board.heldSavesReadProblem == null) continue;
      final provider = boards.machineOf(board);
      final id = 'held saves $provider/${board.project}';
      rows[id] = NeedsYouHeldSaves(
        id: id,
        machine: _machineOf(id, board),
        provider: provider,
        since: _sinceOf(id, null),
        project: board.project,
        saves: List.unmodifiable(board.heldSaves),
        notes: board.heldNotes,
        boards: boards,
        openLink: host.openLink,
      );
    }
    for (final old in _rows.values) {
      if (rows.containsKey(old.id)) continue;
      if (_stays(old)) {
        rows[old.id] = old;
      } else if (old case NeedsYouWork(row: PlanningAttention(:final reason))) {
        // The window's own line names the row's title alone; the planner's code says why it stood.
        host.log(BlockLogLevel.info, planningShown('Needs you: resolved ${old.id}: $reason', multiline: false));
      }
    }
    _rows = rows;
    final now = rows.values.toList();
    if (!listEquals(
      [for (final each in value.cast<NeedsYouPanel>()) each.shown],
      [for (final each in now) each.shown],
    )) {
      value = now;
    }
    _forget();
  }

  /// Whether [old], which no board says now, is only unread: its board is gone, not live or not read whole, or its
  /// story's work cannot be read.
  bool _stays(NeedsYouPanel old) {
    if (!_known(old)) return false;
    if (old is NeedsYouWork && _marked(old.provider, old.row)) return false;
    final board = boards.sources
        .where((each) => boards.machineOf(each) == old.provider && each.project == old.project)
        .firstOrNull;
    // A project not shown answers for its items by its listed count and its work read, not by a board it no longer reads.
    if (board != null && !board.live) {
      if (old is NeedsYouProjectItem || old is NeedsYouWork && old.row.issue != null) {
        if (boards.entryOf(board)?.needsYou == 0) return false;
        if (plans.workOf(board)?.value is ProjectWorkKnown) return false;
      }
    }
    if (board == null || !board.live || board.snapshot?.complete != true) return true;
    if (old is NeedsYouHeldSaves && !board.heldSavesReported) return true;
    if (old is! NeedsYouWork) return false;
    final story = board.stories.where((each) => each.id == old.row.story.id).firstOrNull;
    return story != null && !board.runs.endedCurrent(story);
  }

  bool _known(NeedsYouPanel old) =>
      host.machines.value.any((each) => each.name == old.provider || each.id == old.machine) ||
      plans.client.providers.any((each) => each.name == old.provider);

  bool _marked(String provider, PlanningAttention row) => switch ((row.endOn(provider), row.putAwayOn(provider))) {
    (final end?, _) => marks.endSeen(end),
    (_, final reading?) => marks.putAwaySeen(reading),
    _ => false,
  };

  /// The machine [board]'s planning stands for; the one its row named before while none is known, else this computer.
  String _machineOf(String id, ProjectBoard board) =>
      planningMachineOf(host.machines.value, plans.client, board.runs.planner, project: board.project)?.id ??
      _rows[id]?.machine ??
      host.machines.value.where((each) => each.isThisComputer).firstOrNull?.id ??
      '';

  DateTime _sinceOf(String id, WorkEnded? ended) =>
      (ended == null ? null : DateTime.tryParse(ended.at)) ?? _rows[id]?.since ?? _clock();

  void _seen(String id, String provider, PlanningAttention row) {
    // What a person put away may be looked for later; never a text a task or a person wrote.
    host.log(BlockLogLevel.info, planningShown('Needs you: put away $id', multiline: false));
    if (row.endOn(provider) case final end?) {
      marks.markEnd(end);
    } else if (row.putAwayOn(provider) case final reading?) {
      marks.markReading(reading);
    }
  }

  /// Drops each mark that no longer hides anything, after this round of changes, since dropping one tells the boards.
  void _forget() {
    if (_forgetting || marks.ends.isEmpty && marks.readings.isEmpty) return;
    _forgetting = true;
    scheduleMicrotask(() {
      _forgetting = false;
      if (_disposed) return;
      marks.forget(end: _endGone(), reading: _readingGone());
    });
  }

  /// Every row the boards say, those marked seen too: what a mark is judged gone against.
  Iterable<(String, PlanningAttention)> get _said sync* {
    for (final board in boards.sources) {
      for (final story in board.stories) {
        for (final row in board.runs.storyAttention(story)) {
          yield (boards.machineOf(board), row);
        }
      }
    }
  }

  /// The provider and project of each board read whole: live, complete, and every story's work read.
  Set<(String, String)> get _readWhole => {
    for (final board in boards.sources)
      if (board.live && board.snapshot?.complete == true && board.stories.every(board.runs.endedCurrent))
        (boards.machineOf(board), board.project),
  };

  bool Function(PlanningStoryEnd) _endGone() {
    final said = {for (final (provider, row) in _said) ?row.endOn(provider)};
    final whole = _readWhole;
    final gone = _placeGone();
    return (mark) =>
        gone(mark.machine, mark.project) || !said.contains(mark) && whole.contains((mark.machine, mark.project));
  }

  /// Whether a row put away hides nothing any more: its board, read whole, says it no longer or otherwise; no machine
  /// lists its project, each having answered with its whole list; or its provider is neither a machine nor a provider
  /// any more. What cannot be read now keeps it.
  bool Function(PlanningPutAway) _readingGone() {
    final said = {for (final (provider, row) in _said) ?row.putAwayOn(provider)};
    final whole = _readWhole;
    final gone = _placeGone();
    return (mark) =>
        gone(mark.machine, mark.project) || whole.contains((mark.machine, mark.project)) && !said.contains(mark);
  }

  /// Whether a mark's provider or its project is gone, once the machines, or their lists, are read.
  bool Function(String provider, String project) _placeGone() {
    final machines = host.machines.value;
    final listed = machines.isNotEmpty && machines.every((each) => each.reached && each.projects != null)
        ? {
            for (final machine in machines)
              for (final project in machine.projects!) project.name,
          }
        : null;
    final providers = plans.client.providers;
    final known = providers.isEmpty || machines.isEmpty
        ? null
        : {
            for (final machine in machines) machine.name,
            for (final provider in providers) provider.name,
            for (final board in boards.sources) boards.machineOf(board),
          };
    return (provider, project) =>
        known != null && !known.contains(provider) || listed != null && !listed.contains(project);
  }

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    plans.removeListener(_changed);
    marks.removeListener(_changed);
    host.machines.removeListener(_changed);
    super.dispose();
  }
}

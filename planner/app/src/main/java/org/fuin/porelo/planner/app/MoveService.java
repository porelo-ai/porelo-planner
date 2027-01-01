package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.planner.BatchSaved;
import org.fuin.porelo.contracts.planner.ItemResult;
import org.fuin.porelo.contracts.planner.MoveWarning;
import org.fuin.porelo.contracts.planner.MovedIssue;
import org.fuin.porelo.contracts.planner.MovedStory;
import org.fuin.porelo.contracts.planner.QueuedItem;
import org.fuin.porelo.contracts.planner.SaveQueued;
import org.fuin.porelo.contracts.planner.TrackerProblem;
import org.fuin.porelo.planner.app.BoardService.SavedMoves;
import org.fuin.porelo.planner.core.MoveIssues;
import org.fuin.porelo.planner.core.MovePreview;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.Rules;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Rebasing;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The moves of issues and stories: their preview, their save as a batch and through stages, and
 * what a move answers, with the windows told of it.
 */
@Service
public class MoveService {

    private static final Logger LOG = LoggerFactory.getLogger(MoveService.class);

    /** A preview's digest as the planner answers it. */
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    private final BoardProjects projects;

    private final ChangesRegistry changes;

    private final CommandQueues queues;

    private final BoardService.ItemProblems items;

    private final CallBudget budget;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's edits the queue that writes their commands
     * @param items answers a refused item of a batch as the call alone would
     * @param budget the time a batch of moves may spend before it starts no further move
     */
    public MoveService(
            final BoardProjects projects,
            final ChangesRegistry changes,
            final CommandQueues queues,
            final BoardService.ItemProblems items,
            final CallBudget budget) {
        this.projects = projects;
        this.changes = changes;
        this.queues = queues;
        this.items = items;
        this.budget = budget;
    }

    /**
     * Answers what a batch of moves would do and what it can do harm by, writing nothing.
     *
     * @param name the project's checked name
     * @param moves the checked moves, in order
     * @return the preview with its digest
     */
    public org.fuin.porelo.contracts.planner.MovePreview previewMoves(
            final String name, final List<Moves.Move> moves) {
        final BoardProjects.Given given = projects.given(name);
        refuseReasons(given.store(), moves);
        final MovePreview preview;
        // On the board the person sees: the window's saves still to be written laid on it.
        final org.fuin.porelo.planner.core.LaidBoard laid =
                PendingBoard.of(projects.held(name), WINDOW);
        try {
            preview = given.saves().batches().preview(moves, laid);
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        }
        return new org.fuin.porelo.contracts.planner.MovePreview(
                preview.revision(),
                preview.digest(given.repository(), given.branch(), laid),
                BoardSaves.targets(preview.targets()),
                preview.issues().stream().map(MoveService::movedIssue).toList(),
                preview.stories().stream()
                        .map(story -> new MovedStory(story.id(), story.from(), story.to()))
                        .toList(),
                preview.warnings().stream().map(MoveService::warning).toList());
    }

    /**
     * The window's id a person's save is queued under: one planner serves one person, so every
     * window of it is the person's, and a later save of the person is judged behind an earlier one.
     */
    static final String WINDOW = "person";

    /**
     * Takes a batch of moves into the project's queue, and only the batch whose preview the person
     * saw: the names, the preview's digest and the versions seen are judged against the board as it
     * stands, and the batch is queued as one group, which the project's worker writes later. A task
     * at work on an item neither refuses it nor is stopped by it. The project's windows are told of
     * it.
     *
     * @param name the project's checked name
     * @param moves the checked moves, in order
     * @param basis the versions the person saw
     * @param digest the digest of the batch's preview, or null for a batch that confirms every
     *     warning, which the planner's own preview then stands for
     * @param confirm whether the person confirmed the preview's warnings
     * @return the save queued and the issues it moves
     */
    public SaveQueued saveMoves(
            final String name,
            final List<Moves.Move> moves,
            final Basis basis,
            final @Nullable String digest,
            final boolean confirm) {
        final BoardProjects.Given given = projects.given(name);
        final CommandQueue queue = queues.queue(name, given.store());
        // Before anything is judged: a later save of one of the issues waits behind this one.
        try (CommandQueue.Placed _ =
                queue.arrives(
                        SaveNames.moves(
                                given.store().board(),
                                moves.stream().map(Moves.Move::id).toList()))) {
            final Confirmed batch = confirmed(name, given, moves, basis, digest, confirm);
            final Queued queued =
                    given.saves()
                            .batches()
                            .moves(
                                    moves,
                                    batch.seen(),
                                    batch.digest(),
                                    given.repository(),
                                    given.branch(),
                                    batch.laid(),
                                    board -> {
                                        final List<String> stand =
                                                Moves.check(board, moves).moved();
                                        given.store().force(stand);
                                        return new Queued(null, stand);
                                    },
                                    () ->
                                            queued(
                                                    name,
                                                    given.store(),
                                                    batch.laid().apply(given.store().board()),
                                                    queue,
                                                    batch.seen(),
                                                    moves));
            // A batch that changes nothing queues no save: its items stand unchanged.
            final String state =
                    queued.save() == null
                            ? QueuedItem.StateWords.UNCHANGED
                            : QueuedItem.StateWords.QUEUED;
            return new SaveQueued(
                    queued.save(),
                    queued.moved().stream()
                            .distinct()
                            .map(id -> new QueuedItem(id, state))
                            .toList());
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        } finally {
            changes.saved(name);
        }
    }

    /**
     * A batch as the person confirmed it.
     *
     * @param laid lays the window's saves still to be written on a board: the one the person sees
     * @param seen the versions the person saw, their own saves written since lifted
     * @param digest the digest of the preview confirmed
     */
    private record Confirmed(
            org.fuin.porelo.planner.core.LaidBoard laid, Basis seen, String digest) {}

    private Confirmed confirmed(
            final String name,
            final BoardProjects.Given given,
            final List<Moves.Move> moves,
            final Basis basis,
            final @Nullable String digest,
            final boolean confirm) {
        refuseReasons(given.store(), moves);
        if (digest == null && !confirm || digest != null && !DIGEST.matcher(digest).matches()) {
            throw WorkRefusal.moveNotAllowed("", "", "", "The body names no preview's digest.");
        }
        final org.fuin.porelo.planner.core.LaidBoard laid =
                PendingBoard.of(projects.held(name), WINDOW);
        final String judged;
        try {
            // A caller that confirms every warning needs no preview of its own; the planner's
            // preview of the same moves stands for it.
            judged =
                    digest != null
                            ? digest
                            : given.saves()
                                    .batches()
                                    .preview(moves, laid)
                                    .digest(given.repository(), given.branch(), laid);
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        }
        // The person's own save written since the window saw an item is no change to refuse for.
        final Basis seen =
                queues.queue(name, given.store())
                        .seenBy(WINDOW, given.store().followed(basis), given.store().board());
        return new Confirmed(laid, seen, judged);
    }

    /**
     * Judges a batch as {@link #saveMoves} judges it, writing nothing, for a run stopped for it.
     *
     * @param name the project's checked name
     * @param given the project's entry
     * @param batch the checked batch
     * @return the issues it moves
     */
    Set<String> judged(final String name, final BoardProjects.Given given, final Batch batch) {
        final Confirmed confirmed =
                confirmed(
                        name, given, batch.moves(), batch.seen(), batch.digest(), batch.confirm());
        try {
            return given.saves()
                    .batches()
                    .judged(
                            batch.moves(),
                            confirmed.seen(),
                            confirmed.digest(),
                            given.repository(),
                            given.branch(),
                            confirmed.laid());
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        }
    }

    /**
     * A checked batch of moves as the window sends it to save.
     *
     * @param moves the moves, in order
     * @param seen the versions the person saw
     * @param digest the preview's digest, or null
     * @param confirm whether the person confirmed the preview's warnings
     */
    record Batch(List<Moves.Move> moves, Basis seen, @Nullable String digest, boolean confirm) {

        /** Copies the moves. */
        Batch {
            moves = List.copyOf(moves);
        }
    }

    /**
     * A batch of moves taken into the queue.
     *
     * @param save the group's id, or null for a batch that changes nothing and queues no save
     * @param moved the issues it moves
     */
    record Queued(@Nullable String save, List<String> moved) {}

    /**
     * Judges a batch on the board the store holds with the window's pending saves laid on it, and
     * queues it as one group of the person's window: the store checks each command's target again
     * when the worker writes it, and the moves' rules on the parents and stories' issues it reads
     * then.
     */
    private Queued queued(
            final String name,
            final PlanningStore store,
            final Board board,
            final CommandQueue queue,
            final Basis basis,
            final List<Moves.Move> moves) {
        final Moves.Planned planned = Moves.check(board, moves);
        if (planned.none()) {
            // Nothing changes, so nothing is queued.
            store.force(planned.moved());
            return new Queued(null, planned.moved());
        }
        final Set<String> from = new java.util.TreeSet<>(Moves.touched(board, moves));
        from.addAll(Moves.stories(board, moves));
        final CommandGroup group =
                CommandGroups.of(
                                planned.writes().landed(board),
                                basis,
                                new Recheck(
                                        Set.of(Recheck.Need.STORY_ISSUES, Recheck.Need.PARENT),
                                        from,
                                        dependencies -> Rules.moves(dependencies, moves)),
                                board)
                        .from(WINDOW);
        final @Nullable CommandOutcome outcome = queue.queue(group);
        if (outcome instanceof CommandOutcome.Refused refused
                && refused.cause() instanceof StoreException.NotSavable e) {
            // Written on the call and refused before anything was written: answered at once.
            final String item = e.subject();
            throw unsavable(
                    board,
                    e,
                    moves.stream()
                            .filter(move -> move.id().equals(item))
                            .map(Moves.Move::to)
                            .findFirst()
                            .orElse(""));
        }
        LOG.info(
                "Queued {} moves of project {} as save {}",
                moves.size(),
                LogText.of(name),
                LogText.of(group.id()));
        return new Queued(group.id(), planned.moved());
    }

    /**
     * Takes many issues' moves into the project's queue in one call: each move is judged by the
     * rules at once, those the rules refuse are answered with their refusal, and the rest are
     * queued as one save, which the project's worker writes later; nothing waits for the tracker. A
     * task's move that names a state only the person sets is refused as PersonOnly before it is
     * judged, and the batch's other moves go on. A batch that passes an issue through states on its
     * way is written step by step on the call, as each step is judged on the board the steps before
     * it leave, and its moves that stand are answered queued with the save that getSave reads,
     * written or stopped, when anything of it was written.
     *
     * @param name the project's checked name
     * @param asks the moves
     * @param caller who asks: a task, or the window
     * @return the save queued, if any, and what became of each move, in the order sent
     */
    public org.fuin.porelo.contracts.planner.MovesQueued moveIssues(
            final String name, final List<MoveIssues.Ask> asks, final Caller caller) {
        try {
            final BoardProjects.Given given = projects.given(name);
            final Map<Integer, Refusal> personOnly = new LinkedHashMap<>();
            final List<MoveIssues.Ask> allowed = new ArrayList<>();
            if (caller.principal() == null) {
                allowed.addAll(asks);
            } else {
                final Board read = given.store().board();
                final java.util.@Nullable Set<String> readings = projects.readingStates(name);
                for (int at = 0; at < asks.size(); at++) {
                    final MoveIssues.Ask ask = asks.get(at);
                    final Refusal refused =
                            PersonOnly.of(
                                    caller, read, readings, ask.issue(), ask.to(), ask.through());
                    if (refused == null) {
                        allowed.add(ask);
                    } else {
                        personOnly.put(at, refused);
                    }
                }
            }
            final org.fuin.porelo.contracts.planner.MovesQueued went =
                    allowed.isEmpty()
                            ? new org.fuin.porelo.contracts.planner.MovesQueued(null, List.of())
                            : allowed.stream().allMatch(ask -> ask.through().isEmpty())
                                    ? queuedIssues(name, given, allowed, caller)
                                    : stagedNow(name, given, allowed);
            final List<org.fuin.porelo.contracts.planner.MoveQueued> items = new ArrayList<>();
            final java.util.Iterator<org.fuin.porelo.contracts.planner.MoveQueued> rest =
                    went.items().iterator();
            for (int at = 0; at < asks.size(); at++) {
                final Refusal refused = personOnly.get(at);
                if (refused != null) {
                    items.add(
                            new org.fuin.porelo.contracts.planner.MoveQueued(
                                    asks.get(at).issue(),
                                    org.fuin.porelo.contracts.planner.MoveQueued.StateWords.REFUSED,
                                    Problems.answer(refused)));
                } else if (rest.hasNext()) {
                    items.add(rest.next());
                }
            }
            rest.forEachRemaining(items::add);
            return new org.fuin.porelo.contracts.planner.MovesQueued(went.save(), items);
        } finally {
            changes.saved(name);
        }
    }

    /**
     * Judges a batch of plain moves on the board the store holds and queues what the rules allow as
     * one group; a move the store cannot write is answered refused and the rest judged again
     * without it. The window's group is queued as the person's window's, so a later save of the
     * person is judged behind it and its moves are the person's.
     */
    private org.fuin.porelo.contracts.planner.MovesQueued queuedIssues(
            final String name,
            final BoardProjects.Given given,
            final List<MoveIssues.Ask> asks,
            final Caller caller) {
        final PlanningStore store = given.store();
        final CommandQueue queue = queues.queue(name, store);
        // Before anything is judged: a later save of one of the issues waits behind this one.
        try (CommandQueue.Placed _ =
                queue.arrives(
                        SaveNames.moves(
                                store.board(),
                                asks.stream().map(MoveIssues.Ask::issue).toList()))) {
            return given.saves()
                    .free(
                            () -> {
                                final Map<Integer, ItemResult> unsaved = new java.util.HashMap<>();
                                final List<Integer> left = new ArrayList<>();
                                for (int at = 0; at < asks.size(); at++) {
                                    left.add(at);
                                }
                                boolean again = true;
                                while (true) {
                                    // The person's moves are judged on what the window's saves
                                    // still to be written leave, as a save of the window is.
                                    final Board board =
                                            caller.task()
                                                    ? store.board()
                                                    : PendingBoard.of(projects.held(name), WINDOW)
                                                            .apply(store.board());
                                    final List<MoveIssues.Ask> now =
                                            left.stream().map(asks::get).toList();
                                    final MoveIssues.Judged judged =
                                            MoveIssues.judge(board, now, store.keepsReasons());
                                    final MovePreview preview = judged.preview();
                                    store.force(unchanged(judged));
                                    @Nullable String save = null;
                                    CommandOutcome.@Nullable Refused stopped = null;
                                    if (preview != null) {
                                        final List<Moves.Move> moves = judged.moves();
                                        final Set<String> from =
                                                new java.util.TreeSet<>(
                                                        Moves.touched(board, moves));
                                        from.addAll(Moves.stories(board, moves));
                                        final CommandGroup made =
                                                CommandGroups.of(
                                                        judged.planned().writes().landed(board),
                                                        preview.basis(),
                                                        new Recheck(
                                                                Set.of(
                                                                        Recheck.Need.STORY_ISSUES,
                                                                        Recheck.Need.PARENT),
                                                                from,
                                                                dependencies ->
                                                                        Rules.moves(
                                                                                dependencies,
                                                                                moves)),
                                                        board);
                                        final CommandGroup group =
                                                caller.task() ? made : made.from(WINDOW);
                                        final @Nullable CommandOutcome outcome = queue.queue(group);
                                        if (outcome instanceof CommandOutcome.Refused refused
                                                && refused.cause()
                                                        instanceof StoreException.NotSavable e) {
                                            // Written on the call and refused before writing: the
                                            // move is answered alone and the rest judged again.
                                            final int at = askOf(asks, left, e.subject());
                                            if (at < 0) {
                                                throw e;
                                            }
                                            unsaved.put(
                                                    at,
                                                    refused(
                                                            asks.get(at).issue(),
                                                            items.refused(
                                                                    unsavable(
                                                                            board,
                                                                            e,
                                                                            asks.get(at).to()))));
                                            left.remove(Integer.valueOf(at));
                                            if (refused.done().isEmpty()) {
                                                BoardSaves.judgesAgain(group.id());
                                            }
                                            continue;
                                        }
                                        if (outcome instanceof CommandOutcome.Refused refused) {
                                            if (again
                                                    && (refused.cause()
                                                                    instanceof
                                                                    StoreException.Changed
                                                            || refused.cause()
                                                                    instanceof Moves.Refused)) {
                                                // Written on the call and found changed: judged
                                                // again once, on the board as it stands now.
                                                again = false;
                                                if (!refused.mayHaveWritten()
                                                        && refused.done().isEmpty()) {
                                                    BoardSaves.judgesAgain(group.id());
                                                }
                                                continue;
                                            }
                                            stopped = refused;
                                        }
                                        save = group.id();
                                        LOG.info(
                                                "Queued {} moves of project {} as save {}",
                                                moves.size(),
                                                LogText.of(name),
                                                LogText.of(save));
                                    }
                                    final List<org.fuin.porelo.contracts.planner.MoveQueued>
                                            answered = new ArrayList<>();
                                    for (int at = 0; at < asks.size(); at++) {
                                        final @Nullable ItemResult refused = unsaved.get(at);
                                        final org.fuin.porelo.contracts.planner.MoveQueued item =
                                                refused != null
                                                        ? queued(refused)
                                                        : queued(
                                                                store,
                                                                judged.items()
                                                                        .get(left.indexOf(at)));
                                        answered.add(
                                                stopped == null
                                                        ? item
                                                        : stoppedAt(store, item, stopped));
                                    }
                                    return new org.fuin.porelo.contracts.planner.MovesQueued(
                                            save, answered);
                                }
                            });
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        }
    }

    /**
     * A move of a group written on the call that the store stopped: refused with the store's reason
     * unless its command stands written.
     */
    private org.fuin.porelo.contracts.planner.MoveQueued stoppedAt(
            final PlanningStore store,
            final org.fuin.porelo.contracts.planner.MoveQueued item,
            final CommandOutcome.Refused refused) {
        if (!org.fuin.porelo.contracts.planner.MoveQueued.StateWords.QUEUED.equals(item.state())
                || refused.done().stream()
                        .anyMatch(command -> Rebasing.target(command).equals(item.id()))) {
            return item;
        }
        final Throwable told = CommandGroups.told(refused, store);
        final RuntimeException why =
                told instanceof RuntimeException cause ? cause : new IllegalStateException(told);
        return new org.fuin.porelo.contracts.planner.MoveQueued(
                item.id(),
                org.fuin.porelo.contracts.planner.MoveQueued.StateWords.REFUSED,
                refusal(store, why));
    }

    /**
     * An item's refusal as the call alone would answer it: the store's in its words, a changed item
     * shown as the board holds it now.
     */
    private TrackerProblem refusal(final PlanningStore store, final RuntimeException why) {
        return why instanceof StoreException failure
                ? items.failed(failure, changed -> BoardViews.changed(store.board(), changed.ids()))
                : items.refused(why);
    }

    /** A move judged at queue time: queued when it stands in the save, else as judged. */
    private org.fuin.porelo.contracts.planner.MoveQueued queued(
            final PlanningStore store, final MoveIssues.Item item) {
        final @Nullable RuntimeException refusal = item.refusal();
        return new org.fuin.porelo.contracts.planner.MoveQueued(
                item.issue(),
                switch (item.outcome()) {
                    case SAVED -> org.fuin.porelo.contracts.planner.MoveQueued.StateWords.QUEUED;
                    case UNCHANGED ->
                            org.fuin.porelo.contracts.planner.MoveQueued.StateWords.UNCHANGED;
                    case REFUSED -> org.fuin.porelo.contracts.planner.MoveQueued.StateWords.REFUSED;
                },
                refusal == null ? null : refusal(store, refusal));
    }

    /** A move answered as a batch answers it, a written one as queued. */
    private static org.fuin.porelo.contracts.planner.MoveQueued queued(final ItemResult result) {
        return new org.fuin.porelo.contracts.planner.MoveQueued(
                java.util.Objects.requireNonNullElse(result.item(), ""),
                switch (result.outcome()) {
                    case ItemResult.OutcomeWords.SAVED ->
                            org.fuin.porelo.contracts.planner.MoveQueued.StateWords.QUEUED;
                    case ItemResult.OutcomeWords.UNCHANGED ->
                            org.fuin.porelo.contracts.planner.MoveQueued.StateWords.UNCHANGED;
                    case ItemResult.OutcomeWords.REFUSED ->
                            org.fuin.porelo.contracts.planner.MoveQueued.StateWords.REFUSED;
                    default ->
                            throw new IllegalStateException(
                                    "A batch answers no " + result.outcome());
                },
                result.refusal());
    }

    /**
     * Writes a batch that passes issues through states on the call, each stage a save of its own,
     * and answers it in the queued answer's words. A batch of which anything was written is kept as
     * one save of the project's held saves, written whole with the revision it left or stopped with
     * the store's reason, so getSave reads how it ended as it reads a queued save's end; one that
     * wrote nothing names no save.
     */
    private org.fuin.porelo.contracts.planner.MovesQueued stagedNow(
            final String name, final BoardProjects.Given given, final List<MoveIssues.Ask> asks) {
        final SavedMoves saved = moveMany(name, given, asks, Map.of());
        final List<org.fuin.porelo.contracts.planner.MoveQueued> answered =
                saved.answer().results().stream().map(MoveService::queued).toList();
        if (saved.written().isEmpty()) {
            return new org.fuin.porelo.contracts.planner.MovesQueued(null, answered);
        }
        final String save = java.util.UUID.randomUUID().toString();
        final boolean kept =
                projects.held(name)
                        .wroteOnCall(
                                save, saved.answer().revision(), saved.written(), saved.stopped());
        if (kept) {
            final KeptKeys.@Nullable Call call = KeyedSaves.current();
            if (call != null) {
                call.wroteAs(save);
            }
            LOG.info(
                    "Moved {} issues of project {} through stages as save {}",
                    saved.written().size(),
                    LogText.of(name),
                    LogText.of(save));
        }
        return new org.fuin.porelo.contracts.planner.MovesQueued(kept ? save : null, answered);
    }

    private static MovedIssue movedIssue(final MovePreview.MovedIssue issue) {
        return new MovedIssue(issue.id(), issue.repository(), issue.from(), issue.to());
    }

    private static MoveWarning warning(final MovePreview.Warning warning) {
        return new MoveWarning(
                warning.kind(),
                warning.item(),
                warning.from(),
                warning.to(),
                warning.issues().stream().map(MoveService::movedIssue).toList(),
                warning.skipped());
    }

    /**
     * Refuses a batch carrying a reason on a store that keeps none, in its preview and before its
     * save's digest, so a window that offered one anyway learns it before anything is asked.
     */
    static void refuseReasons(final PlanningStore store, final List<Moves.Move> moves) {
        if (store.keepsReasons()) {
            return;
        }
        for (final Moves.Move move : moves) {
            if (move.reason() != null) {
                throw new StoreException.NotSavable(move.id(), "this store keeps no reason");
            }
        }
    }

    static WorkRefusal movesNotOffered(final String name) {
        return WorkRefusal.notOffered(name, "This planner does not save moves.");
    }

    /**
     * Moves many issues on the entry of the project the caller took once, for a caller that wrote
     * other parts of an issue's change before its move: a PartlySaved refusal of a move through
     * stages names those parts before the stages that stood.
     *
     * @param name the project's checked name
     * @param given the project's entry
     * @param asks the moves
     * @param written what of each issue's change stands already, by the issue's id, in order
     * @return the revision after the call and what became of each move
     */
    SavedMoves moveMany(
            final String name,
            final BoardProjects.Given given,
            final List<MoveIssues.Ask> asks,
            final Map<String, List<String>> written) {
        return moveMany(name, given, asks, written, CallBudget.Started.NEVER);
    }

    /**
     * Moves many issues as {@link #moveMany(String, BoardProjects.Given, List, Map)} does within
     * the call's time: the batch is judged as one, so the time is checked once, in the save's turn
     * and before the first save; spent, nothing is written and every move is answered
     * CallTimeSpent, otherwise the whole batch is saved as judged.
     *
     * @param name the project's checked name
     * @param given the project's entry
     * @param asks the moves
     * @param written what of each issue's change stands already, by the issue's id, in order
     * @param started the call's time, taken when the call began
     * @return the revision after the call and what became of each move
     */
    private SavedMoves moveMany(
            final String name,
            final BoardProjects.Given given,
            final List<MoveIssues.Ask> asks,
            final Map<String, List<String>> written,
            final CallBudget.Started started) {
        try {
            return given.saves()
                    .inTurn(
                            board ->
                                    SaveNames.moves(
                                            board,
                                            asks.stream()
                                                    .map(MoveIssues.Ask::issue)
                                                    .collect(java.util.stream.Collectors.toSet())),
                            turn ->
                                    turn.free(
                                            () -> {
                                                if (started.spent()) {
                                                    // The time went before the save's turn came:
                                                    // nothing is written.
                                                    return notStarted(given.store().board(), asks);
                                                }
                                                return asks.stream()
                                                                .allMatch(
                                                                        ask ->
                                                                                ask.through()
                                                                                        .isEmpty())
                                                        ? movedIssues(name, given.store(), asks)
                                                        : staged(
                                                                name, given.store(), asks, written);
                                            }));
        } catch (final UnsupportedOperationException e) {
            throw movesNotOffered(name);
        }
    }

    /** Answers every move as not started, the call's time being spent, writing nothing. */
    private SavedMoves notStarted(final Board board, final List<MoveIssues.Ask> asks) {
        return new SavedMoves(
                board,
                new BatchSaved(
                        board.revision().value(),
                        asks.stream().map(ask -> timeSpent(ask.issue())).toList(),
                        Map.of()));
    }

    /** The answer of a move not started because the call's time was spent. */
    private ItemResult timeSpent(final String issue) {
        return refused(issue, items.refused(CallBudget.spent(issue)));
    }

    /**
     * Moves issues through their stages: the whole batch is judged first, every step of each move
     * on the board the steps before it leave, so a step the rules refuse saves nothing of its
     * issue; then the stages are saved step by step, each issue's in its own order, every issue
     * that takes the same step into the same state in one batch, so each issue's stage still stands
     * as a move of its own in the store's history while a step costs one save, not one per issue;
     * the targets last in one batch. Each step is written against the board the batch was judged
     * on, its own items as the steps before left them, so a change of another item between the
     * steps refuses none. An issue whose earlier step stood and that someone else changed since is
     * refused alone, never judged again over that change; any other item a step writes that changed
     * is judged again, once, on the board as it stands. A step the store fails after an earlier one
     * of the issue stood answers the issue as PartlySaved, and nothing more is tried against that
     * store.
     */
    private SavedMoves staged(
            final String name,
            final PlanningStore store,
            final List<MoveIssues.Ask> asks,
            final Map<String, List<String>> written) {
        // Kept before the first stage, so a stop between two never tells the first as the whole.
        BoardSaves.answerTells();
        final Board board = store.board();
        final MoveIssues.Judged judged = MoveIssues.judge(board, asks, store.keepsReasons());
        final Map<Integer, ItemResult> answered = new java.util.HashMap<>();
        final Map<Integer, List<String>> stood = new java.util.HashMap<>();
        final Map<String, String> versions = new java.util.TreeMap<>();
        final List<MoveIssues.Ask> targets = new ArrayList<>();
        final List<Integer> targetAt = new ArrayList<>();
        // The items a save of this call stood for, and the issues whose move stopped part way.
        final Set<String> moved = new java.util.HashSet<>();
        final Set<String> failed = new LinkedHashSet<>();
        // The stories a stage raised with its issue, by the issue's place.
        final Map<Integer, List<String>> raised = new java.util.HashMap<>();
        Board held = board;
        @Nullable TrackerProblem stopped = null;
        // The store's refusal that stopped the batch part way, kept for the save's state.
        @Nullable StoreException halted = null;
        // The same when it stopped at a write that stands but may not last.
        StoreException.@Nullable PartlySaved unforced = null;
        // The asks still to be saved, in their order; one refused or failed leaves it.
        final Set<Integer> live = new LinkedHashSet<>();
        int most = 0;
        for (int at = 0; at < asks.size(); at++) {
            final MoveIssues.Item item = judged.items().get(at);
            if (item.refusal() != null) {
                answered.put(at, itemResult(store, item, Map.of()));
                continue;
            }
            stood.put(at, new ArrayList<>());
            live.add(at);
            most = Math.max(most, asks.get(at).through().size());
        }
        for (int step = 0; step < most && stopped == null; step++) {
            // The asks that take this step, by the state it moves them into, in the order named.
            final Map<String, List<Integer>> into = new LinkedHashMap<>();
            for (final int at : live) {
                final List<String> through = asks.get(at).through();
                if (step < through.size()) {
                    into.computeIfAbsent(through.get(step), state -> new ArrayList<>()).add(at);
                }
            }
            for (final Map.Entry<String, List<Integer>> each : into.entrySet()) {
                final String state = each.getKey();
                final List<Integer> at = each.getValue();
                try {
                    final SavedMoves saved =
                            movedIssues(
                                    name,
                                    store,
                                    at.stream()
                                            .map(
                                                    one ->
                                                            new MoveIssues.Ask(
                                                                    asks.get(one).issue(),
                                                                    state,
                                                                    null,
                                                                    List.of(),
                                                                    seen(
                                                                            asks.get(one),
                                                                            stood.get(one))))
                                            .toList(),
                                    held,
                                    moved);
                    versions.putAll(saved.answer().versions());
                    final Map<String, Issue> stepped = new LinkedHashMap<>();
                    for (int i = 0; i < at.size(); i++) {
                        final ItemResult result = saved.answer().results().get(i);
                        final String issue = asks.get(at.get(i)).issue();
                        // Found in the stage without a write of this call, someone else put it
                        // there since the caller saw it.
                        final @Nullable TrackerProblem refusal =
                                ItemResult.OutcomeWords.UNCHANGED.equals(result.outcome())
                                                && seen(asks.get(at.get(i)), stood.get(at.get(i)))
                                                        != null
                                        ? refusal(store, new StoreException.Changed(List.of(issue)))
                                        : result.refusal();
                        if (refusal == null) {
                            java.util.Objects.requireNonNull(stood.get(at.get(i))).add(state);
                            moved.add(issue);
                            final @Nullable List<String> with =
                                    saved.answer().results().get(i).raised();
                            if (with != null) {
                                raised.computeIfAbsent(at.get(i), none -> new ArrayList<>())
                                        .addAll(with);
                            }
                            try {
                                final Issue left = leftBy(store, saved, issue, state);
                                stepped.put(issue, left);
                                versions.put(issue, left.version().value());
                            } catch (final StoreException unknown) {
                                failedStep(
                                        board,
                                        asks,
                                        at.get(i),
                                        stood,
                                        refusal(store, unknown),
                                        answered,
                                        written);
                                live.remove(at.get(i));
                                failed.add(issue);
                            }
                        } else {
                            failedStep(board, asks, at.get(i), stood, refusal, answered, written);
                            live.remove(at.get(i));
                            failed.add(issue);
                        }
                    }
                    held = advanced(held, saved, stepped);
                } catch (final StoreException failure) {
                    stopped = refusal(store, failure);
                    halted = failure;
                    unforced = notLasting(failure);
                    for (final int one : at) {
                        if (unforced != null) {
                            answered.put(
                                    one,
                                    stoppedAtStage(
                                            store,
                                            board,
                                            asks.get(one),
                                            state,
                                            done(
                                                    written,
                                                    asks.get(one).issue(),
                                                    stood.getOrDefault(one, List.of())),
                                            unforced));
                        }
                        if (stands(failure, asks.get(one).issue())) {
                            java.util.Objects.requireNonNull(stood.get(one)).add(state);
                        }
                        if (unforced == null) {
                            failedStep(board, asks, one, stood, stopped, answered, written);
                        }
                        live.remove(one);
                        failed.add(asks.get(one).issue());
                    }
                    break;
                }
            }
        }
        for (final int at : live) {
            final MoveIssues.Ask ask = asks.get(at);
            targets.add(
                    new MoveIssues.Ask(
                            ask.issue(),
                            ask.to(),
                            ask.reason(),
                            List.of(),
                            seen(ask, stood.get(at))));
            targetAt.add(at);
        }
        SavedMoves last = null;
        if (!targets.isEmpty() && stopped == null) {
            try {
                last = movedIssues(name, store, targets, held, moved);
                versions.putAll(last.answer().versions());
            } catch (final StoreException failure) {
                stopped = refusal(store, failure);
                halted = failure;
                unforced = notLasting(failure);
                for (final int at : targetAt) {
                    if (stands(failure, asks.get(at).issue())) {
                        stood.computeIfAbsent(at, none -> new ArrayList<>()).add(asks.get(at).to());
                    }
                }
            }
        }
        final List<ItemResult> results = new ArrayList<>();
        // The issues of which a write stands: a stage, or the target.
        final List<String> wrote = new ArrayList<>();
        for (int at = 0; at < asks.size(); at++) {
            final MoveIssues.Ask ask = asks.get(at);
            final List<String> steps = stood.getOrDefault(at, List.of());
            final @Nullable ItemResult result =
                    last == null || !targetAt.contains(at)
                            ? null
                            : last.answer().results().get(targetAt.indexOf(at));
            if (!steps.isEmpty()
                    || result != null
                            && result.refusal() == null
                            && ItemResult.OutcomeWords.SAVED.equals(result.outcome())) {
                wrote.add(ask.issue());
            }
            wrote.addAll(raised.getOrDefault(at, List.of()));
            final @Nullable List<String> withTarget = result == null ? null : result.raised();
            if (withTarget != null) {
                wrote.addAll(withTarget);
            }
            final @Nullable ItemResult early = answered.get(at);
            final String repository = board.issue(ask.issue()).map(Issue::repository).orElse("");
            if (halted == null
                    && !steps.isEmpty()
                    && (early != null || result != null && result.refusal() != null)) {
                // Refused alone after a stage of it was written: the batch is not saved whole.
                halted =
                        new StoreException.PartlySaved(
                                repository,
                                List.of(repository),
                                List.of(ask.issue()),
                                "A later stage was refused.");
            }
            if (early != null) {
                results.add(early);
                continue;
            }
            if (result == null && unforced != null && stands(unforced, ask.issue())) {
                // Its last state stands, so nothing of it was refused.
                results.add(refused(ask.issue(), java.util.Objects.requireNonNull(stopped)));
                failed.add(ask.issue());
                continue;
            }
            final @Nullable TrackerProblem refusal =
                    result != null
                            ? result.refusal()
                            : unforced == null
                                    ? stopped
                                    : refusal(store, untried(repository, ask.issue(), unforced));
            if (refusal == null && result != null) {
                results.add(result);
                moved.add(ask.issue());
            } else {
                results.add(
                        refused(
                                ask.issue(),
                                partly(
                                        ask.issue(),
                                        repository,
                                        done(written, ask.issue(), steps),
                                        java.util.Objects.requireNonNull(refusal))));
                failed.add(ask.issue());
            }
        }
        final Board after = last == null ? store.board() : last.board();
        // An issue whose move failed vouches for nothing: a story is answered only when a save
        // that completed for one of its other issues answered it.
        moved.removeAll(failed);
        // Each board's index is built once for the whole loop, not once per failed issue.
        final List<BoardIndex> boards = List.of(BoardIndex.of(board), BoardIndex.of(after));
        for (final String issue : failed) {
            unknown(versions, boards, issue, moved);
        }
        return new SavedMoves(
                after,
                new BatchSaved(after.revision().value(), results, Map.copyOf(versions)),
                wrote,
                halted == null ? null : SaveFailure.of(halted));
    }

    /** The failure of a save that stopped at a write that stands but may not last, or null. */
    private static StoreException.@Nullable PartlySaved notLasting(final StoreException failure) {
        return failure instanceof StoreException.PartlySaved partly && partly.mayNotLast()
                ? partly
                : null;
    }

    /** The failure of an issue no write was tried for, since the save stopped before it. */
    private static StoreException untried(
            final String repository, final String issue, final StoreException.PartlySaved stopped) {
        final StoreException.Unreachable why =
                new StoreException.Unreachable(
                        repository,
                        issue
                                + " was not saved, since the disk did not confirm an earlier"
                                + " write.");
        why.initCause(stopped);
        return why;
    }

    /** Answers an issue whose stage stands but may not last, or was not written at all. */
    private ItemResult stoppedAtStage(
            final PlanningStore store,
            final Board board,
            final MoveIssues.Ask ask,
            final String state,
            final List<String> before,
            final StoreException.PartlySaved stopped) {
        final String issue = ask.issue();
        final String repository = board.issue(issue).map(Issue::repository).orElse("");
        if (!stands(stopped, issue)) {
            return refused(
                    issue,
                    partly(
                            issue,
                            repository,
                            before,
                            refusal(store, untried(repository, issue, stopped))));
        }
        final List<String> left = new ArrayList<>(List.of("the state " + ask.to()));
        left.addAll(stopped.left());
        return refused(
                issue,
                refusal(
                        store,
                        StoreException.PartlySaved.stopped(
                                repository,
                                List.of(repository),
                                List.of(issue),
                                issue
                                        + ": "
                                        + (before.isEmpty()
                                                ? ""
                                                : String.join(", ", before) + " saved; ")
                                        + StoreException.PartlySaved.mayBeLost(
                                                List.of("the state " + state)),
                                left,
                                stopped)));
    }

    /** The state the caller saw an issue in, or null once a stage of this call moved it on. */
    private static @Nullable String seen(
            final MoveIssues.Ask ask, final @Nullable List<String> stood) {
        return stood == null || stood.isEmpty() ? ask.from() : null;
    }

    /** Whether a save that failed part way names the issue among those whose write stands. */
    private static boolean stands(final StoreException failure, final String issue) {
        return failure instanceof StoreException.PartlySaved partly
                && partly.issues().stream()
                        .anyMatch(one -> one.equals(issue) || one.startsWith(issue + "="));
    }

    /** What of an issue's change stands: the parts its caller wrote, then the stages that stood. */
    private static List<String> done(
            final Map<String, List<String>> written, final String issue, final List<String> steps) {
        final List<String> done = new ArrayList<>(written.getOrDefault(issue, List.of()));
        done.addAll(steps);
        return done;
    }

    /**
     * An issue as a step of this call left it. A look that ended during the step may have kept its
     * answer off the board: the issue is then read by name, once, and taken only when it stands in
     * the step's state, since anything else may be another writer's change the next step would
     * write over.
     *
     * @throws StoreException.Changed when the issue does not stand as the step left it
     */
    private static Issue leftBy(
            final PlanningStore store,
            final SavedMoves saved,
            final String issue,
            final String state) {
        final @Nullable Issue answered = saved.board().issue(issue).orElse(null);
        if (answered != null
                && saved.answer().versions().containsKey(issue)
                && answered.state().equals(state)) {
            return answered;
        }
        Board read;
        try {
            read = store.refreshItem(issue);
        } catch (final UnsupportedOperationException e) {
            // A store that reads no single item holds no board older than its own writes.
            read = store.board();
        }
        return read.issue(issue)
                .filter(now -> now.state().equals(state))
                .orElseThrow(() -> new StoreException.Changed(List.of(issue)));
    }

    /**
     * The board a move through stages is written against after a step: the board it was judged on,
     * with each issue the step moved, and each other item the step's save answered a version of, as
     * that save left it, so the next step's versions seen are those the store holds after this
     * call's own writes, and no other item is read again.
     */
    private static Board advanced(
            final Board held, final SavedMoves saved, final Map<String, Issue> stepped) {
        final Set<String> answered = saved.answer().versions().keySet();
        final Board after = saved.board();
        return new Board(
                held.revision(),
                held.workflow(),
                held.stories().stream()
                        .map(
                                story ->
                                        answered.contains(story.id())
                                                ? after.story(story.id()).orElse(story)
                                                : story)
                        .toList(),
                held.issues().stream()
                        .map(
                                issue -> {
                                    final @Nullable Issue left = stepped.get(issue.id());
                                    if (left != null) {
                                        return left;
                                    }
                                    return answered.contains(issue.id())
                                            ? after.issue(issue.id()).orElse(issue)
                                            : issue;
                                })
                        .toList(),
                held.repositories(),
                held.faults(),
                held.tracked(),
                held.unlisted(),
                held.repositoryWarnings(),
                held.takes());
    }

    /** Answers an ask whose step was refused or failed, naming the steps of it that stood. */
    private void failedStep(
            final Board board,
            final List<MoveIssues.Ask> asks,
            final int at,
            final Map<Integer, List<String>> stood,
            final TrackerProblem failed,
            final Map<Integer, ItemResult> answered,
            final Map<String, List<String>> written) {
        final String issue = asks.get(at).issue();
        final String repository = board.issue(issue).map(Issue::repository).orElse("");
        answered.put(
                at,
                refused(
                        issue,
                        partly(
                                issue,
                                repository,
                                done(written, issue, stood.getOrDefault(at, List.of())),
                                failed)));
    }

    /**
     * A refusal of an issue some steps of which stood is PartlySaved, naming those steps and what
     * of the issue's change its caller wrote before them.
     */
    private TrackerProblem partly(
            final String issue,
            final String repository,
            final List<String> steps,
            final TrackerProblem failure) {
        return steps.isEmpty() ? failure : items.partlySaved(issue, repository, steps, failure);
    }

    private static ItemResult refused(final String issue, final TrackerProblem refusal) {
        return new ItemResult(
                issue, null, ItemResult.OutcomeWords.REFUSED, null, null, null, refusal);
    }

    /**
     * Leaves an issue whose move stopped part way out of the versions answered, since what stands
     * of it is not known from a completed save, with every story that holds it and no other issue
     * or the story itself that a save of this call stood for; a story's version answered with such
     * a save was read after it and stands.
     */
    private static void unknown(
            final Map<String, String> versions,
            final List<BoardIndex> boards,
            final String issue,
            final Set<String> moved) {
        versions.remove(issue);
        for (final BoardIndex board : boards) {
            for (final Story story : board.stories(issue)) {
                if (!moved.contains(story.id())
                        && story.issues().stream()
                                .noneMatch(
                                        other -> !other.equals(issue) && moved.contains(other))) {
                    versions.remove(story.id());
                }
            }
        }
    }

    /** Judges and saves a batch, judging it again once on the board a change left. */
    private SavedMoves movedIssues(
            final String name, final PlanningStore store, final List<MoveIssues.Ask> asks) {
        return movedIssues(name, store, asks, null, Set.of());
    }

    /**
     * Has the board show an issue in the state a write of this call left it in: one a late look
     * shows as before is read by name, once. One that cannot be read stays as the board shows it.
     */
    private static void shownAt(final PlanningStore store, final String issue, final String state) {
        if (store.board().issue(issue).filter(one -> one.state().equals(state)).isPresent()) {
            return;
        }
        try {
            store.refreshItem(issue);
        } catch (final UnsupportedOperationException e) {
            // A store that reads no single item holds no board older than its own writes.
        } catch (final StoreException unread) {
            LOG.info(
                    "Issue {} could not be read after its move: {}",
                    LogText.of(issue),
                    unread.getClass().getSimpleName());
        }
    }

    /** Refuses the move of the item the store cannot write, naming it as it stands. */
    static WorkRefusal unsavable(
            final Board board, final StoreException.NotSavable e, final String to) {
        final String item = e.subject();
        return WorkRefusal.moveNotAllowed(
                item,
                board.issue(item)
                        .map(Issue::state)
                        .or(() -> board.story(item).map(Story::state))
                        .orElse(""),
                to,
                String.valueOf(e.getMessage()));
    }

    /**
     * Judges and saves a batch as {@link #judgedAndSaved} does, refusing alone a move the store
     * cannot write: the item it names is answered MoveNotAllowed and the rest are judged again and
     * saved without it. A store that names no move of the batch fails the whole call.
     *
     * <p>A batch of staged moves written against the board given goes on past an item changed since
     * as well: one an earlier step of this call moved is refused alone, as its change is someone
     * else's; any other is judged again, once, on the board as it stands. What the refused try
     * itself wrote is answered saved and never sent again, whatever the board shows of it: a late
     * look may show it as before, and an issue that stands at its target without that write was
     * moved there by someone else.
     *
     * @param held the board the steps before left, or null to judge on the board as it stands
     * @param moved the issues an earlier step of this call moved
     */
    private SavedMoves movedIssues(
            final String name,
            final PlanningStore store,
            final List<MoveIssues.Ask> asks,
            final @Nullable Board held,
            final Set<String> moved) {
        @Nullable Board against = held;
        boolean recheck = false;
        final Set<String> again = new java.util.HashSet<>();
        // The versions of what a try refused as changed wrote, whose answer names none.
        final Map<String, String> stood = new java.util.TreeMap<>();
        // The issues those tries wrote, with a version known or without one.
        final Set<String> saves = new java.util.TreeSet<>();
        final Map<Integer, ItemResult> unsaved = new java.util.HashMap<>();
        final List<Integer> left = new ArrayList<>();
        final Set<String> written = new LinkedHashSet<>();
        for (int at = 0; at < asks.size(); at++) {
            left.add(at);
        }
        while (true) {
            final Set<String> wrote = new java.util.HashSet<>();
            final SavedMoves saved;
            try {
                saved =
                        left.isEmpty()
                                ? nothingLeft(store.board())
                                : judgedAndSaved(
                                        name,
                                        store,
                                        left.stream().map(asks::get).toList(),
                                        against,
                                        recheck,
                                        wrote);
            } catch (final StoreException.Changed changed) {
                if (against == null) {
                    throw changed;
                }
                for (final int at : left) {
                    final MoveIssues.Ask ask = asks.get(at);
                    if (wrote.contains(ask.issue())) {
                        shownAt(store, ask.issue(), ask.to());
                    }
                }
                final Board now = store.board();
                final Map<String, Issue> settled = new LinkedHashMap<>();
                boolean refusedOne = false;
                boolean judgedAgain = false;
                for (final int at : List.copyOf(left)) {
                    final String issue = asks.get(at).issue();
                    if (changed.ids().contains(issue)) {
                        if (moved.contains(issue) || !again.add(issue)) {
                            unsaved.put(
                                    at,
                                    refused(
                                            issue,
                                            refusal(
                                                    store,
                                                    new StoreException.Changed(List.of(issue)))));
                            left.remove(Integer.valueOf(at));
                            refusedOne = true;
                        } else {
                            judgedAgain = true;
                        }
                    } else if (wrote.contains(issue)) {
                        final String to = asks.get(at).to();
                        // Moved on by someone else since, it stands without a version to name.
                        final @Nullable Issue stands =
                                now.issue(issue).filter(one -> one.state().equals(to)).orElse(null);
                        final @Nullable String version =
                                stands == null ? null : stands.version().value();
                        unsaved.put(
                                at,
                                new ItemResult(
                                        issue,
                                        null,
                                        ItemResult.OutcomeWords.SAVED,
                                        to,
                                        version,
                                        null,
                                        null));
                        saves.add(issue);
                        if (stands != null && version != null) {
                            settled.put(issue, stands);
                            stood.put(issue, version);
                        }
                        left.remove(Integer.valueOf(at));
                    }
                }
                if (!refusedOne && !judgedAgain) {
                    // It names no move of the batch, such as a story raised with one.
                    if (!again.addAll(changed.ids())) {
                        throw besides(saves, changed);
                    }
                    judgedAgain = true;
                }
                if (judgedAgain) {
                    // What an earlier step moved stays as that step left it: the board may show
                    // an older or a newer form, which is not what its next step is judged on.
                    final Map<String, Issue> kept = new LinkedHashMap<>();
                    for (final int at : left) {
                        final String issue = asks.get(at).issue();
                        if (moved.contains(issue)) {
                            against.issue(issue).ifPresent(one -> kept.put(issue, one));
                        }
                    }
                    against = with(now, kept);
                    recheck = true;
                } else {
                    against = with(against, settled);
                }
                continue;
            } catch (final StoreException.NotSavable e) {
                final int at = askOf(asks, left, e.subject());
                if (at < 0) {
                    throw besides(saves, e);
                }
                final MoveIssues.Ask ask = asks.get(at);
                // The store refused before writing, so the board it was judged on still holds.
                final Board board = against == null ? store.board() : against;
                unsaved.put(at, refused(ask.issue(), items.refused(unsavable(board, e, ask.to()))));
                left.remove(Integer.valueOf(at));
                continue;
            } catch (final StoreException.PartlySaved e) {
                // One save writes the moves apart: the one the tracker refused is answered alone,
                // and the others, written already, are judged again at their target.
                if (!(e.getCause() instanceof StoreException.NotSavable refusedOne)) {
                    throw besides(saves, e);
                }
                final int at = askOf(asks, left, refusedOne.subject());
                if (at < 0) {
                    throw besides(saves, e);
                }
                final MoveIssues.Ask ask = asks.get(at);
                e.issues().forEach(stands -> written.add(stands.split("=", 2)[0]));
                unsaved.put(
                        at,
                        refused(
                                ask.issue(),
                                items.refused(unsavable(store.board(), refusedOne, ask.to()))));
                left.remove(Integer.valueOf(at));
                continue;
            } catch (final StoreException failure) {
                throw besides(saves, failure);
            }
            final SavedMoves answered = written.isEmpty() ? saved : writtenSaved(saved, written);
            return unsaved.isEmpty()
                    ? answered
                    : merged(answered, asks.size(), left, unsaved, stood);
        }
    }

    /**
     * A failure that also names the issues an earlier try of the same batch wrote, so none of them
     * is answered as though nothing of it stood; the failure itself when there are none.
     */
    private static StoreException besides(final Set<String> stood, final StoreException failure) {
        if (stood.isEmpty()) {
            return failure;
        }
        final List<String> all = new ArrayList<>(stood);
        final StoreException.@Nullable PartlySaved unforced = notLasting(failure);
        if (unforced != null) {
            all.addAll(unforced.issues());
            return StoreException.PartlySaved.stopped(
                    unforced.subject(),
                    unforced.pushed(),
                    all,
                    String.join(", ", stood) + " saved; " + unforced.saved(),
                    unforced.left(),
                    unforced);
        }
        if (failure instanceof StoreException.PartlySaved partly) {
            all.addAll(partly.issues());
        }
        final StoreException.PartlySaved named =
                new StoreException.PartlySaved(
                        "",
                        List.of(),
                        all,
                        String.join(", ", stood)
                                + " saved; the rest not saved: "
                                + failure.getMessage());
        named.initCause(failure);
        return named;
    }

    /** The moves an earlier try of this call wrote, answered saved though found at their target. */
    private static SavedMoves writtenSaved(final SavedMoves saved, final Set<String> written) {
        final List<ItemResult> results =
                saved.answer().results().stream()
                        .map(
                                result ->
                                        ItemResult.OutcomeWords.UNCHANGED.equals(result.outcome())
                                                        && written.contains(result.item())
                                                ? new ItemResult(
                                                        result.item(),
                                                        result.key(),
                                                        ItemResult.OutcomeWords.SAVED,
                                                        result.state(),
                                                        result.version(),
                                                        result.raised(),
                                                        result.refusal())
                                                : result)
                        .toList();
        return new SavedMoves(
                saved.board(),
                new BatchSaved(saved.answer().revision(), results, saved.answer().versions()));
    }

    /** The position of the ask that moves the item, among those still left, or -1 for none. */
    private static int askOf(
            final List<MoveIssues.Ask> asks, final List<Integer> left, final String item) {
        return left.stream().filter(at -> asks.get(at).issue().equals(item)).findFirst().orElse(-1);
    }

    /** A board with issues in another form; none leaves it as it is. */
    private static Board with(final Board board, final Map<String, Issue> issues) {
        if (issues.isEmpty()) {
            return board;
        }
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(issue -> issues.getOrDefault(issue.id(), issue))
                        .toList(),
                board.repositories(),
                board.faults(),
                board.tracked(),
                board.unlisted(),
                board.repositoryWarnings(),
                board.takes());
    }

    /** The answer of a batch every move of which is answered alone already. */
    private static SavedMoves nothingLeft(final Board board) {
        return new SavedMoves(board, new BatchSaved(board.revision().value(), List.of(), Map.of()));
    }

    /** The answer of the moves left, with each move the store refused alone at its place. */
    private static SavedMoves merged(
            final SavedMoves saved,
            final int size,
            final List<Integer> left,
            final Map<Integer, ItemResult> unsaved,
            final Map<String, String> stood) {
        final List<ItemResult> results = new ArrayList<>();
        for (int at = 0; at < size; at++) {
            final @Nullable ItemResult refused = unsaved.get(at);
            results.add(refused != null ? refused : saved.answer().results().get(left.indexOf(at)));
        }
        final Map<String, String> versions = new java.util.TreeMap<>(stood);
        versions.putAll(saved.answer().versions());
        return new SavedMoves(
                saved.board(), new BatchSaved(saved.board().revision().value(), results, versions));
    }

    /**
     * Judges and saves a batch as {@link #movedIssues(String, PlanningStore, List)} does, or a step
     * of staged moves: that is written against the board it is given, the one its batch was judged
     * on, with the versions seen of its own items, and no rule of the batch is checked again in the
     * store, since the batch's judgment holds, unless it is judged again after a change. A step is
     * tried once, and one refused for an item changed since leaves its caller to say which of its
     * items go on.
     *
     * @param held the board the step is written against, or null to judge on the board as it stands
     * @param recheck whether the store checks the rules of a step again
     * @param wrote takes the items a step refused as changed wrote
     */
    private SavedMoves judgedAndSaved(
            final String name,
            final PlanningStore store,
            final List<MoveIssues.Ask> asks,
            final @Nullable Board held,
            final boolean recheck,
            final Set<String> wrote) {
        Board board = held == null ? store.board() : held;
        for (int attempt = 0; ; attempt++) {
            final MoveIssues.Judged judged = MoveIssues.judge(board, asks, store.keepsReasons());
            final MovePreview preview = judged.preview();
            store.force(unchanged(judged));
            if (preview == null) {
                // Nothing changes, so no repository is asked.
                return new SavedMoves(board, batch(store, board, board, judged));
            }
            final List<Moves.Move> moves = judged.moves();
            final Set<String> from = new java.util.TreeSet<>(Moves.touched(board, moves));
            from.addAll(Moves.stories(board, moves));
            try {
                final BoardService.Saved saved =
                        BoardSaves.submitted(
                                queues,
                                name,
                                store,
                                judged.planned().writes().landed(board),
                                preview.basis(),
                                held != null && !recheck
                                        ? Recheck.none()
                                        : new Recheck(
                                                Set.of(
                                                        Recheck.Need.STORY_ISSUES,
                                                        Recheck.Need.PARENT),
                                                from,
                                                dependencies -> Rules.moves(dependencies, moves)),
                                board,
                                moveTargets(judged),
                                Basis.none(),
                                // A try judged again when refused as changed gives its group up
                                // rather than leave it held beside the next.
                                held != null
                                        ? BoardSaves.Again.WHAT_DOES_NOT_STAND
                                        : attempt == 0
                                                ? BoardSaves.Again.WHOLE
                                                : BoardSaves.Again.NOT,
                                wrote::addAll);
                LOG.info(
                        "Moved {} issues of project {} as revision {}",
                        moves.size(),
                        LogText.of(name),
                        LogText.of(saved.revision()));
                return new SavedMoves(
                        saved.board(), batch(store, saved.board(), judged, saved.versions()));
            } catch (final StoreException.Changed changed) {
                if (held != null || attempt > 0) {
                    throw changed;
                }
            } catch (final Moves.Refused changed) {
                // The store's own check of the rules, on the board it holds now, found what the
                // judging did not: the board changed since it was read.
                if (held != null || attempt > 0) {
                    throw new StoreException.Changed(List.copyOf(from));
                }
            }
            board = store.board();
        }
    }

    /** The issues a batch leaves as they stand. */
    private static List<String> unchanged(final MoveIssues.Judged judged) {
        return judged.items().stream()
                .filter(item -> item.outcome() == MoveIssues.Outcome.UNCHANGED)
                .map(MoveIssues.Item::issue)
                .toList();
    }

    /** Every moved target and each accepted no-op that needs a version for its next write. */
    private static Set<String> moveTargets(final MoveIssues.Judged judged) {
        final Set<String> targets =
                new java.util.LinkedHashSet<>(judged.planned().writes().targets());
        judged.items().stream()
                .filter(item -> item.refusal() == null)
                .forEach(item -> targets.add(item.issue()));
        return targets;
    }

    /** Answers a batch that changed nothing from the board it was judged on. */
    private BatchSaved batch(
            final PlanningStore store,
            final Board before,
            final Board after,
            final MoveIssues.Judged judged) {
        return batch(
                store,
                after,
                judged,
                WrittenVersions.of(before, after, moveTargets(judged), Basis.none()));
    }

    /** Answers only the versions known from the completed save. */
    private BatchSaved batch(
            final PlanningStore store,
            final Board after,
            final MoveIssues.Judged judged,
            final Map<String, String> versions) {
        return new BatchSaved(
                after.revision().value(),
                judged.items().stream()
                        .map(item -> itemResult(store, after, judged, item, versions))
                        .toList(),
                versions);
    }

    /** An item judged but not saved, so no story was raised with it. */
    private ItemResult itemResult(
            final PlanningStore store,
            final MoveIssues.Item item,
            final Map<String, String> versions) {
        final @Nullable RuntimeException refusal = item.refusal();
        return new ItemResult(
                item.issue(),
                null,
                item.outcome().name(),
                item.state(),
                refusal == null ? versions.get(item.issue()) : null,
                null,
                refusal == null ? null : refusal(store, refusal));
    }

    private ItemResult itemResult(
            final PlanningStore store,
            final Board after,
            final MoveIssues.Judged judged,
            final MoveIssues.Item item,
            final Map<String, String> versions) {
        final @Nullable RuntimeException refusal = item.refusal();
        final List<String> raised =
                refusal != null || !judged.planned().issues().containsKey(item.issue())
                        ? List.of()
                        : judged.planned().priorities().keySet().stream()
                                .filter(
                                        story ->
                                                StoryRules.openIssues(after, story)
                                                        .contains(item.issue()))
                                .toList();
        return new ItemResult(
                item.issue(),
                null,
                item.outcome().name(),
                item.state(),
                refusal == null ? versions.get(item.issue()) : null,
                raised.isEmpty() ? null : raised,
                refusal == null ? null : refusal(store, refusal));
    }
}

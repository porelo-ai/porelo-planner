package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.WorkRun.Session;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.FailedStart;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * The moves a story's analysis makes on the board: its issues go to the working state with the
 * Start, and back to where each came from once the analysis ended without an acceptance. The run
 * keeps them as a {@link Claim}, written before the first move and judged as an offer's take is, so
 * an issue somebody moved since is theirs, and what a stop or an unknown outcome left open is
 * settled by a later pass.
 */
final class AnalysisMoves {

    private final RunParts parts;
    private final PlanningStore store;
    private final Record record;
    private final Consumer<String> told;
    private final Supplier<StoryAnalyses> analyses;

    /** The analyses whose Start is under way: that Start alone settles their moves. */
    private final Set<String> starting = ConcurrentHashMap.newKeySet();

    /** Held while the moves of an ended or accepted analysis are judged and written. */
    private final ReentrantLock moving = new ReentrantLock();

    AnalysisMoves(
            final RunParts parts,
            final PlanningStore store,
            final Record record,
            final Consumer<String> told,
            final Supplier<StoryAnalyses> analyses) {
        this.parts = parts;
        this.store = store;
        this.record = record;
        this.told = told;
        this.analyses = analyses;
    }

    /**
     * A Start whose run was just written, its issues to be moved and its analysis to be made.
     *
     * @param run the run as written
     * @param old the run it replaced, or null for none
     * @param judged the board the Start was judged on
     * @param issues the issues of its order
     * @param choices the person's choices for the analysis, or null for the proposal
     * @param sized whether its agents give each issue's size and estimate, as an estimation's do
     */
    record Begun(
            Run run,
            @Nullable Run old,
            Board judged,
            List<String> issues,
            @Nullable AnalysisChoices choices,
            boolean sized) {}

    /** The take a Start writes into its run before it moves anything. */
    static Claim before(final Board board, final List<String> issues) {
        final Map<String, String> from = new LinkedHashMap<>();
        issues.forEach(id -> from.put(id, board.issue(id).orElseThrow().state()));
        return Claim.taken(from);
    }

    /** A take without the issues given, or null when none of it is left. */
    static @Nullable Claim without(final Claim taken, final Set<String> issues) {
        final Map<String, String> left = new LinkedHashMap<>(taken.from());
        left.keySet().removeAll(issues);
        final Map<String, String> marks = new LinkedHashMap<>(taken.marks());
        marks.keySet().removeAll(issues);
        return left.isEmpty() ? null : new Claim(left, taken.startSent(), taken.owedBack(), marks);
    }

    /** Has every pass leave the analysis's moves to its Start, from before its run is written. */
    void starts(final String analysis) {
        starting.add(analysis);
    }

    /** Ends what {@link #starts} began. */
    void started(final String analysis) {
        starting.remove(analysis);
    }

    /** Whether the analysis's Start is under way. */
    boolean starting(final Run run) {
        return starting.contains(String.valueOf(run.analysis()));
    }

    /**
     * Moves the issues of a run just written, then makes its analysis. Whatever fails undoes the
     * Start: the analysis is ended, what was moved goes back and the run goes, or stays stopped
     * until all of it is back.
     *
     * @throws RuntimeException what the store or the analysis module refused
     */
    void begin(final Begun begun) {
        final Run run = begun.run();
        final String analysis = String.valueOf(run.analysis());
        try {
            try {
                take(begun);
                unchanged(begun);
                analyses.get()
                        .make(
                                analysis,
                                run.story(),
                                begun.issues(),
                                begun.choices(),
                                run.comment(),
                                begun.sized());
                final Run now = standing(run);
                if (now == null || now.stopped()) {
                    throw WorkRefusal.runChanged(
                            run.story(), "The run was stopped while its analysis was made.");
                }
            } finally {
                started(analysis);
            }
        } catch (final RuntimeException | Error failed) {
            try {
                undo(begun);
            } catch (final RuntimeException left) {
                // The run stands as it was written; the next pass goes on.
                failed.addSuppressed(left);
            }
            throw failed;
        }
    }

    /** Refuses a Start whose issues read otherwise now than on the board it was judged on. */
    private void unchanged(final Begun begun) {
        final Board now = store.board();
        final List<String> changed =
                begun.issues().stream()
                        .filter(
                                id -> {
                                    final Issue was = begun.judged().issue(id).orElseThrow();
                                    return now.issue(id)
                                            .filter(
                                                    is ->
                                                            !is.title().equals(was.title())
                                                                    || !is.text()
                                                                            .equals(was.text()))
                                            .isPresent();
                                })
                        .toList();
        if (!changed.isEmpty()) {
            throw new StoreException.Changed(changed);
        }
    }

    /** Moves the issues of the order to the working state and marks each move on the run. */
    private void take(final Begun begun) {
        final Run run = begun.run();
        final Claim taken = java.util.Objects.requireNonNull(run.taken());
        final Map<String, String> moves = new LinkedHashMap<>();
        taken.from()
                .forEach(
                        (id, from) -> {
                            if (!from.equals(run.to())) {
                                moves.put(id, run.to());
                            }
                        });
        if (moves.isEmpty()) {
            marked(run, taken.from().keySet(), store.board());
            return;
        }
        final CommandOutcome outcome =
                parts.saves.queue().submit(group(startGroup(run), moves, begun.judged()));
        switch (outcome) {
            case CommandOutcome.Done done ->
                    marked(
                            run,
                            taken.from().keySet(),
                            done.board() != null ? done.board() : store.board());
            case CommandOutcome.Refused refused -> {
                left(run, refused.done(), refused.mayHaveWritten());
                throw SaveOutcomes.passedOn(refused.cause());
            }
            case CommandOutcome.Held held -> {
                left(run, held.done(), held.mayHaveWritten());
                throw held.mayHaveWritten()
                        ? SaveOutcomes.heldInPart(held)
                        : new StoreException.Busy("");
            }
        }
    }

    /** Keeps what a refused group of moves wrote, or may have; nothing it surely did not. */
    private void left(final Run run, final List<Command> done, final boolean mayHaveWritten) {
        final Set<String> written = new HashSet<>();
        for (final Command command : done) {
            if (command instanceof Command.Write write) {
                written.add(write.target());
            }
        }
        if (!mayHaveWritten && parts.saves.queue().ends(startGroup(run))) {
            changed(
                    run,
                    draft -> {
                        final @Nullable Claim taken = draft.taken;
                        if (taken != null) {
                            final Set<String> unmoved = new HashSet<>(taken.from().keySet());
                            unmoved.removeAll(written);
                            draft.taken = without(taken, unmoved);
                        }
                    });
        }
        if (written.isEmpty()) {
            return;
        }
        final Board board = store.board();
        // One the board does not show there yet stays unmarked, so it still counts as moved.
        written.removeIf(
                id -> board.issue(id).filter(now -> now.state().equals(run.to())).isEmpty());
        marked(run, written, board);
    }

    /** Keeps the mark of each issue's move given, as the board shows it. */
    private void marked(final Run run, final Set<String> moved, final Board board) {
        final Map<String, String> marks = new LinkedHashMap<>();
        for (final String id : moved) {
            board.issue(id).map(Takes::mark).ifPresent(mark -> marks.put(id, mark));
        }
        changed(
                run,
                draft -> {
                    final @Nullable Claim taken = draft.taken;
                    if (taken != null) {
                        marks.keySet().retainAll(taken.from().keySet());
                        draft.taken = taken.marked(marks);
                    }
                });
    }

    /**
     * Ends a Start that failed: its run stopped, its moves settled, and the run gone after them.
     * The run keeps what it replaced, so a later pass ends what the store does not take now.
     */
    private void undo(final Begun begun) {
        final Run run = begun.run();
        final @Nullable Run old = begun.old();
        // A failed run gives its place back to the one before it, so that one is kept.
        final @Nullable FailedStart before = old == null ? null : old.failed();
        changed(
                run,
                draft -> {
                    draft.stopped = true;
                    draft.failed = before == null ? new FailedStart(old) : before;
                });
        settle(run);
        gone(run);
    }

    /** Gives the place of a run whose Start failed back, once nothing it moved is open. */
    private void gone(final Run run) {
        record.locked(
                session -> {
                    final Snapshot snapshot = parts.saves.read(session);
                    final @Nullable Run now = same(snapshot, run);
                    final @Nullable FailedStart failed = now == null ? null : now.failed();
                    if (now == null
                            || failed == null
                            || now.taken() != null
                            || now.pending() != null) {
                        return false;
                    }
                    final @Nullable Run replaced = failed.replaced();
                    final Snapshot next;
                    if (replaced != null) {
                        next = RunSaves.replace(snapshot, now, replaced);
                    } else {
                        final Map<String, Run> runs = new LinkedHashMap<>(snapshot.runs());
                        runs.remove(RunKeys.of(now));
                        next = snapshot.withRuns(snapshot.generation() + 1, runs);
                    }
                    session.preflight(next);
                    session.write(next);
                    return true;
                });
    }

    /**
     * Settles the analysis of each run given: a stopped run's analysis is ended, and the issues of
     * one that ended without an acceptance, or was never made, go back. A run whose Start is under
     * way is left to it. One that fails is told and tried again by the next pass.
     *
     * @param of the runs
     */
    void settle(final java.util.function.Predicate<Run> of) {
        final List<Run> open =
                record.locked(
                        session ->
                                parts.saves.read(session).runs().values().stream()
                                        .filter(of)
                                        .filter(run -> run.analysis() != null)
                                        .filter(run -> run.taken() != null || run.stopped())
                                        .toList());
        for (final Run run : open) {
            try {
                settle(run);
                if (run.failed() != null && !starting(run)) {
                    gone(run);
                }
            } catch (final RuntimeException failed) {
                told.accept(
                        "The end of story "
                                + run.story()
                                + "'s analysis was not settled: "
                                + failed);
            }
        }
    }

    /** Ends each open analysis made for a run that no run names any more. */
    void endLeft() {
        // Asked before the record is read: a run is written before its analysis is made.
        final Set<String> left = new HashSet<>(analyses.get().ofRuns());
        left.removeAll(starting);
        if (left.isEmpty()) {
            return;
        }
        record.locked(
                session -> {
                    parts.saves
                            .read(session)
                            .runs()
                            .values()
                            .forEach(run -> left.remove(String.valueOf(run.analysis())));
                    return true;
                });
        for (final String analysis : left) {
            try {
                analyses.get().end(analysis);
            } catch (final RuntimeException failed) {
                told.accept(
                        "The analysis "
                                + analysis
                                + " of a run that is gone was not ended: "
                                + failed.getMessage());
            }
        }
    }

    private void settle(final Run seen) {
        moving.lock();
        try {
            Run run = standing(seen);
            if (run == null || run.pending() != null || starting(run)) {
                return;
            }
            @Nullable Claim taken = run.taken();
            if (taken == null || !taken.owedBack()) {
                final String analysis = String.valueOf(run.analysis());
                StoryAnalyses.State state = analyses.get().state(analysis);
                if (state == StoryAnalyses.State.OPEN && run.stopped()) {
                    // An acceptance that has begun wins: the analysis is open until it is over.
                    analyses.get().end(analysis);
                    state = analyses.get().state(analysis);
                }
                if (taken == null
                        || state != StoryAnalyses.State.ENDED
                                && state != StoryAnalyses.State.NONE) {
                    return;
                }
                run =
                        changed(
                                run,
                                draft -> {
                                    draft.stopped = true;
                                    draft.taken = draft.taken == null ? null : draft.taken.owed();
                                });
                taken = run == null ? null : run.taken();
            }
            if (run != null && taken != null) {
                back(run);
            }
        } finally {
            moving.unlock();
        }
    }

    /**
     * Gives back what the run's analysis moved: each issue still where the planner's own move put
     * it goes to the state it came from, any other stays. What the store did not take stays owed.
     */
    private void back(final Run seen) {
        for (int attempt = 1; attempt <= GiveBacks.ATTEMPTS; attempt++) {
            final @Nullable Run run = standing(seen);
            final @Nullable Claim taken = run == null ? null : run.taken();
            if (run == null || taken == null || run.pending() != null) {
                return;
            }
            // Asked before the board is read, which then shows whatever landed until now.
            final boolean over = parts.saves.queue().ends(startGroup(run));
            final Board board = store.board();
            if (unread(taken, board)) {
                return;
            }
            if (!over) {
                // An issue that looks unmoved may be moved yet by what is still sent.
                if (!taken.from().keySet().stream().allMatch(id -> stands(run, taken, board, id))) {
                    return;
                }
                parts.saves.queue().forget(startGroup(run));
            }
            final Map<String, String> back = new LinkedHashMap<>();
            final Snapshot snapshot = record.latest();
            taken.from()
                    .forEach(
                            (id, from) -> {
                                if (!from.equals(run.to())
                                        && stands(run, taken, board, id)
                                        && !GiveBacks.heldElsewhere(snapshot, board, "", id)) {
                                    back.put(id, from);
                                }
                            });
            if (back.isEmpty()) {
                changed(run, draft -> draft.taken = null);
                return;
            }
            final String id = "analysis-" + run.analysis() + "-back-" + UUID.randomUUID();
            final CommandOutcome outcome = parts.saves.queue().submit(group(id, back, board));
            if (outcome instanceof CommandOutcome.Done) {
                changed(run, draft -> draft.taken = null);
                return;
            }
            // Judged anew by the next try, so nothing of it that is surely unwritten is kept.
            parts.saves.queue().ends(id);
            final boolean moved =
                    outcome instanceof CommandOutcome.Refused refused
                            && (refused.cause() instanceof StoreException.Changed
                                    || refused.cause() instanceof StoreException.StaleRevision);
            if (!moved) {
                told.accept(
                        "The moves back of story "
                                + run.story()
                                + "'s ended analysis were not written: "
                                + SaveOutcomes.why(outcome));
                return;
            }
        }
    }

    /**
     * Writes something of an accepted analysis's run under the lock its moves back are written
     * under, on the run as it stands; nothing for one that changed or whose Start is under way.
     */
    void onAccepted(final Run seen, final Consumer<Run> moves) {
        moving.lock();
        try {
            final @Nullable Run run = standing(seen);
            if (run != null && run.pending() == null && run.taken() != null && !starting(run)) {
                moves.accept(run);
            }
        } finally {
            moving.unlock();
        }
    }

    /**
     * The issues the run's analysis moved that still stand where the planner's own move put them.
     */
    static List<String> stood(final Run run, final Board board) {
        final @Nullable Claim taken = run.taken();
        if (taken == null) {
            return List.of();
        }
        final List<String> stood = new ArrayList<>();
        for (final String id : taken.from().keySet()) {
            if (stands(run, taken, board, id)) {
                stood.add(id);
            }
        }
        return stood;
    }

    private static boolean stands(
            final Run run, final Claim taken, final Board board, final String issue) {
        return board.issue(issue).filter(now -> now.state().equals(run.to())).isPresent()
                && Takes.stands(taken, board, issue);
    }

    /** Whether the board, read in part, does not show every issue of a take. */
    static boolean unread(final Claim taken, final Board board) {
        return !board.faults().isEmpty()
                && taken.from().keySet().stream().anyMatch(id -> board.issue(id).isEmpty());
    }

    /** Records that nothing of the run's moves is open any more. */
    void over(final Run run) {
        changed(run, draft -> draft.taken = null);
    }

    /** The group of a run's moves with its Start, named so that it is found after a restart. */
    private static String startGroup(final Run run) {
        return "analysis-" + run.analysis() + "-start";
    }

    private static CommandGroup group(
            final String id, final Map<String, String> moves, final Board board) {
        return RunCommands.group(
                id,
                true,
                new Writes(moves, Map.of(), Map.of(), Map.of(), Map.of(), Map.of()).landed(board),
                Basis.of(board),
                Recheck.none(),
                board);
    }

    private @Nullable Run standing(final Run run) {
        return record.locked(
                        session ->
                                java.util.Optional.ofNullable(same(parts.saves.read(session), run)))
                .orElse(null);
    }

    private static @Nullable Run same(final Snapshot snapshot, final Run run) {
        final @Nullable Run now = snapshot.runs().get(RunKeys.of(run));
        return now != null && now.id().equals(run.id()) ? now : null;
    }

    /** Changes the run as it stands now; null where another stands in its place. */
    private @Nullable Run changed(final Run run, final Consumer<Draft> change) {
        return record.locked(
                        (final Session session) -> {
                            final Snapshot snapshot = parts.saves.read(session);
                            final @Nullable Run now = same(snapshot, run);
                            if (now == null) {
                                return java.util.Optional.<Run>empty();
                            }
                            final Draft draft = new Draft(now);
                            change.accept(draft);
                            final Run next = draft.freeze();
                            if (!next.equals(now)) {
                                final Snapshot changed = RunSaves.replace(snapshot, next);
                                session.preflight(changed);
                                session.write(changed);
                            }
                            return java.util.Optional.of(next);
                        })
                .orElse(null);
    }
}

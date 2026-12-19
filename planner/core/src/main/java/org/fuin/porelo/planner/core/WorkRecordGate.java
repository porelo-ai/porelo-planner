package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.SaveTurns;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;

/**
 * The ways a board write of a person or an agent is made beside the runs: most need only their turn
 * among the saves and read the runs as the record was last written; a move, a correction and a save
 * sent again are serialized with the runs' saves under the work record's lock.
 */
public final class WorkRecordGate {

    private final RunSaves run;
    private final MoveSaves moves;
    private final PlanningStore store;
    private final Locks record;
    private final SaveTurns turns;

    /**
     * Supplies the run whose record is locked, the store and the record.
     *
     * @param run the run
     * @param moves the run's saves of moved issues
     * @param store the planning store
     * @param record the lock of the durable work record
     * @param turns the places of the saves written on the call
     */
    WorkRecordGate(
            final RunSaves run,
            final MoveSaves moves,
            final PlanningStore store,
            final Locks record,
            final SaveTurns turns) {
        this.run = run;
        this.moves = moves;
        this.store = store;
        this.record = record;
        this.turns = turns;
    }

    /** The work record's lock as a save takes it. */
    interface Locks {

        /** Runs the action under the lock. */
        <T extends @Nullable Object> T locked(WorkRun.Action<T> action);

        /** Runs a save that needs its turn among the saves and not the lock. */
        <T extends @Nullable Object> T free(Supplier<T> save);

        /** Waits, at most the record's own bound, until the save in flight of that id ended. */
        boolean awaitEnded(String id);
    }

    /** The lock alone. */
    record Plain(WorkRun.Record record) implements Locks {

        @Override
        public <T extends @Nullable Object> T locked(final WorkRun.Action<T> action) {
            return record.locked(action);
        }

        @Override
        public <T extends @Nullable Object> T free(final Supplier<T> save) {
            return save.get();
        }

        @Override
        public boolean awaitEnded(final String id) {
            return record.awaitEnded(id);
        }
    }

    /**
     * The lock of a save that has its place among the project's saves: it is had only together with
     * the save's turn. Where the turn is not the save's once the lock is had, the lock is given
     * back, so whoever holds the save back can end.
     */
    private record InTurn(Locks record, SaveTurns.Turn turn, Supplier<SaveOrder.Names> names)
            implements Locks {

        @Override
        public <T extends @Nullable Object> T locked(final WorkRun.Action<T> action) {
            while (true) {
                turn.await();
                final List<Answer<T>> answered =
                        record.locked(
                                session -> {
                                    if (!turn.start(names.get())) {
                                        return List.of();
                                    }
                                    try {
                                        return List.of(new Answer<>(action.apply(session)));
                                    } finally {
                                        turn.pause();
                                    }
                                });
                if (!answered.isEmpty()) {
                    return answered.getFirst().value();
                }
            }
        }

        @Override
        public <T extends @Nullable Object> T free(final Supplier<T> save) {
            do {
                turn.await();
            } while (!turn.start(names.get()));
            try {
                return save.get();
            } finally {
                turn.pause();
            }
        }

        @Override
        public boolean awaitEnded(final String id) {
            return record.awaitEnded(id);
        }

        private record Answer<T extends @Nullable Object>(T value) {}
    }

    /**
     * Makes a save that is written while its caller waits: it takes its place behind every save
     * that came before, waits there without the record's lock while one of those touches what it
     * touches, and is then judged and written under the lock as the gate handed to it does. All
     * that the call writes through that gate is one save in the order, such as a move through
     * stages.
     *
     * @param names what the request touches, told from the board as it stands, and told anew once
     *     the lock is had
     * @param save the save, made through the gate it is given
     * @param <T> what the save answers
     * @return what the save answered
     * @throws StoreException.Busy when the save waited as long as a caller may; nothing is written
     */
    public <T> T inTurn(
            final Function<Board, SaveOrder.Names> names, final Function<WorkRecordGate, T> save) {
        if (turns == SaveTurns.NONE) {
            return save.apply(this);
        }
        final Supplier<SaveOrder.Names> now = () -> names.apply(store.board());
        try (SaveTurns.Turn turn = turns.admit(now.get())) {
            return save.apply(
                    new WorkRecordGate(
                            run, moves, store, new InTurn(record, turn, now), SaveTurns.NONE));
        }
    }

    /**
     * Where the building of an issue ends under the project's work rules as they stand now, for a
     * save beside the runs that moves issues.
     *
     * @param board the board the save is judged on
     * @return by each building state, the states a move to which frees what the issue blocks
     */
    public Map<String, Set<String>> buildingEnds(final Board board) {
        return run.buildingEnds(board);
    }

    /**
     * Makes a save that needs no look at the runs, such as an edit of an issue: it has its turn
     * among the saves and is checked against the versions its caller saw, and never takes the work
     * record's lock. An edit of an issue a run works on is written, and the run finds the item
     * changed by its version.
     *
     * <p>The save must not ask for the record's lock: whoever holds that lock may wait for a save
     * of the same items to end.
     *
     * @param save the write
     * @param <T> what the write answers
     * @return what the write answered
     */
    public <T> T free(final Supplier<T> save) {
        return record.free(save);
    }

    /**
     * Serializes a store write of the items named, such as a resent held save, with the runs'
     * saves, and runs it once no save in flight writes or owns one of them, a stage result's among
     * them: while one does it waits for that save to end, at most the record's own bound.
     *
     * <p>The items are named from the board read under the lock, anew after each wait, so a list
     * that takes in an issue waits for the saves of the story that holds it by then.
     *
     * @param items the issues and stories the write touches, named from the board under the lock
     * @param save the write
     * @param <T> what the write answers
     * @return what the write answered
     * @throws StoreException.Busy when a save of the items still flies after the wait
     * @throws WorkRefusal {@code WorkRunning} for a save in flight that names no id to wait on
     */
    public <T> T aloneAfter(final Function<Board, Set<String>> items, final Supplier<T> save) {
        return aloneAfter(items, Set.of(), save);
    }

    /**
     * As {@link #aloneAfter(Function, Supplier)}, waiting for none of the saves named: those left
     * by a stop, which the queue sends one after another and whose runs and results are settled
     * only once they ended, so one of them would wait for itself or for one behind it.
     *
     * @param items the issues and stories the write touches, named from the board under the lock
     * @param left the ids of the saves left by a stop and not settled yet
     * @param save the write
     * @param <T> what the write answers
     * @return what the write answered
     * @throws StoreException.Busy when another save of the items still flies after the wait
     * @throws WorkRefusal {@code WorkRunning} for a save in flight that names no id to wait on
     */
    public <T> T aloneAfter(
            final Function<Board, Set<String>> items,
            final Set<String> left,
            final Supplier<T> save) {
        return afterFlight(() -> items.apply(store.board()), left, session -> save.get());
    }

    /**
     * Runs a write under the record's lock once no save in flight writes or owns one of the items,
     * a stage result's among them; while one does it waits for that save to end, at most the
     * record's own bound. The items are named anew under the lock on each try.
     */
    private <T> T afterFlight(
            final Supplier<Set<String>> named,
            final Set<String> left,
            final Function<WorkRun.Session, T> save) {
        @Nullable String waited = null;
        while (true) {
            final List<T> done = new ArrayList<>(1);
            final List<String> flying =
                    record.locked(
                            session -> {
                                final Set<String> items = named.get();
                                final Snapshot snapshot = run.read(session);
                                final RunGuards.InFlight inFlight =
                                        RunGuards.inFlight(snapshot, items, items, left);
                                if (inFlight == null) {
                                    done.add(save.apply(session));
                                    return List.of();
                                }
                                if (inFlight.save().isEmpty()) {
                                    RunGuards.refuseInFlight(snapshot, items, items, null);
                                }
                                return List.of(inFlight.save());
                            });
            if (flying.isEmpty()) {
                return done.getFirst();
            }
            final String id = flying.getFirst();
            if (id.equals(waited) || !record.awaitEnded(id)) {
                throw new StoreException.Busy("");
            }
            waited = id;
        }
    }

    /**
     * Makes a save that must not stand beside a run, such as a new issue placed in a working state,
     * as {@link #free} makes one.
     *
     * @param save the write, given the runs as the record was last written
     * @param <T> what the write answers
     * @return what the write answered
     */
    public <T> T withRuns(final Function<Moves.Runs, T> save) {
        return record.free(() -> save.apply(RunGuards.held(run.snapshot())));
    }

    /**
     * Saves a new story as {@link #free} makes a save: checks it against the board in its turn
     * first, and writes it only once no run of a story that is gone is left, so a story saved under
     * a gone story's id never takes its run over, also when the planner stops right after the save.
     * The record is locked for dropping such a run alone, never while the store writes, and not at
     * all when there is none; a story the check refuses drops nothing. While a save of such a run
     * is in flight the run cannot be dropped, so the new story waits for that save to end, at most
     * the record's own bound.
     *
     * @param check checks the story against the board and answers what the save takes; asked again
     *     when a run was dropped
     * @param save the write, given the board and what the check answered
     * @param <C> what the check answers
     * @param <T> what the write answers
     * @return what the write answered
     * @throws StoreException.Busy when a save of a gone story's run still flies after the wait
     * @throws WorkRefusal {@code WorkRunning} while a task of a gone story's run still works
     */
    public <C, T> T newStory(final Function<Board, C> check, final BiFunction<Board, C, T> save) {
        return newStory(List.of(), check, save);
    }

    /**
     * Saves a new story over issues that stand on the board, as {@link #newStory(Function,
     * BiFunction)} saves one, and refuses it while a started task works one of those issues or a
     * sub-issue of one: the task's results would land in a story it was not started for.
     *
     * @param issues the issues the new story takes
     * @param check checks the story against the board and answers what the save takes; asked again
     *     when a run was dropped
     * @param save the write, given the board and what the check answered
     * @param <C> what the check answers
     * @param <T> what the write answers
     * @return what the write answered
     * @throws StoreException.Busy when a save of a gone story's run still flies after the wait
     * @throws WorkRefusal {@code WorkRunning} while a started task works an issue taken, naming the
     *     issue, or a task of a gone story's run still works
     */
    public <C, T> T newStory(
            final List<String> issues,
            final Function<Board, C> check,
            final BiFunction<Board, C, T> save) {
        issues.forEach(Ids::issue);
        @Nullable String waited = null;
        while (true) {
            final List<String> flying = new ArrayList<>(1);
            final List<T> saved =
                    record.free(
                            () -> {
                                final Board board = store.board();
                                final C checked = check.apply(board);
                                final Snapshot snapshot = run.snapshot();
                                for (final String issue : issues) {
                                    RunGuards.refuseOwned(
                                            snapshot,
                                            RunGuards.withSubIssues(board, issue),
                                            Set.of(),
                                            issue);
                                }
                                // A run's own save hides its mark from the snapshot above, and
                                // such a run cannot be dropped before that save ended.
                                final Snapshot standing = run.standing();
                                if (withoutGone(standing, board) != standing) {
                                    return List.of();
                                }
                                final String flies = RunSaves.goneInFlight(standing, board);
                                if (flies != null) {
                                    flying.add(flies);
                                    return List.of();
                                }
                                return List.of(save.apply(board, checked));
                            });
            if (!saved.isEmpty()) {
                return saved.getFirst();
            }
            if (!flying.isEmpty()) {
                final String id = flying.getFirst();
                if (id.isEmpty() || id.equals(waited) || !record.awaitEnded(id)) {
                    throw new StoreException.Busy("");
                }
                waited = id;
                continue;
            }
            // The save's turn is given back first: whoever holds the record may wait for a save.
            dropGone();
        }
    }

    /** Drops the runs of the stories that are gone from the board. */
    private void dropGone() {
        record.locked(
                session -> {
                    final Snapshot snapshot = run.read(session);
                    final Snapshot kept = withoutGone(snapshot, store.board());
                    if (kept != snapshot) {
                        session.preflight(kept);
                        session.write(kept);
                    }
                    return Boolean.TRUE;
                });
    }

    /** The record without the runs of gone stories; the one given when there is none. */
    private static Snapshot withoutGone(final Snapshot snapshot, final Board board) {
        final Snapshot kept = RunSaves.withoutGoneRuns(snapshot, board);
        return kept.runs().equals(snapshot.runs()) ? snapshot : kept;
    }

    /**
     * Saves a story's new issue list as {@link #free} makes a save, refusing it while a started
     * task works an issue it takes out or takes from another story, or one of its sub-issues: the
     * task's results would no longer belong to the story it works for. The board is read, checked
     * and compared with the list in the save's turn, and the runs read after it, so an issue hung
     * in and started while the save waited is never taken out unseen, and a stale or wrong list is
     * refused as such before any run is asked.
     *
     * @param story the story's id
     * @param issues the story's new issue list
     * @param check checks the list against the board as it stands in the save's turn
     * @param save the write, given that board
     * @param <T> what the write answers
     * @return what the write answered
     * @throws WorkRefusal {@code WorkRunning} while a started task owns an issue taken out
     */
    public <T> T storyIssues(
            final String story,
            final List<String> issues,
            final Consumer<Board> check,
            final Function<Board, T> save) {
        Ids.story(story);
        issues.forEach(Ids::issue);
        return record.free(
                () -> {
                    final Board board = store.board();
                    check.accept(board);
                    final Set<String> owned = new HashSet<>();
                    final List<String> before =
                            board.story(story).map(Story::issues).orElse(List.of());
                    before.stream()
                            .filter(issue -> !issues.contains(issue))
                            .forEach(issue -> owned.addAll(RunGuards.withSubIssues(board, issue)));
                    // One hung in from another story leaves that story's run as one taken out. An
                    // issue of no story hung in leaves no story: its run stays a run of no story,
                    // read under the story of its one issue, and the board shows the issue in the
                    // story it was hung into.
                    board.stories().stream()
                            .filter(other -> !other.id().equals(story))
                            .flatMap(other -> other.issues().stream())
                            .filter(issue -> issues.contains(issue) && !before.contains(issue))
                            .forEach(issue -> owned.addAll(RunGuards.withSubIssues(board, issue)));
                    RunGuards.refuseOwned(run.snapshot(), owned, Set.of());
                    return save.apply(board);
                });
    }

    /**
     * Serializes a batch of issue moves that no person confirms with the runs' saves, once no save
     * in flight writes or owns one of the items named, a stage result's among them: while one does
     * it waits for that save to end, at most the record's own bound, so a move through stages never
     * has a run's save land between its stages. The save is given the running work and the runs the
     * record holds under the lock, so a move over running work can be refused as the save judges
     * it, and the attention of each issue moved is cleared as a hand move clears it.
     *
     * <p>The items are named from the board read under the lock, so an issue that joined a story
     * before the lock has that story's saves waited for too.
     *
     * @param items the issues the moves name and the stories that hold them, named from the board
     *     under the lock
     * @param save the judging and the save, given the running work and the runs under the lock
     * @param <T> what the save answers
     * @return what the save answered
     * @throws StoreException.Busy when a save of the items still flies after the wait
     * @throws WorkRefusal {@code WorkRunning} for a save in flight that names no id to wait on
     */
    public <T> T movingIssues(
            final Function<Board, Set<String>> items,
            final BiFunction<MovePreview.Running, Moves.Runs, T> save) {
        return afterFlight(
                () -> items.apply(store.board()), Set.of(), session -> moves.moved(session, save));
    }

    /**
     * Makes a batch of issue writes that puts issues into stories as {@link #free} makes a save. A
     * save of a run that is written meanwhile does not refuse it: that run finds the story changed
     * by its version. The runs it is given tell whether one works an issue that would leave its
     * story, with a started task or by a save in flight.
     *
     * @param save the judging and the save, given the running work as the record stands
     * @param <T> what the save answers
     * @return what the save answered
     */
    public <T> T joining(final Function<MovePreview.Running, T> save) {
        return record.free(() -> save.apply(RunGuards.atWork(run.standing())));
    }

    /**
     * Makes a change of who works an issue as {@link #free} makes a save, refused while a run with
     * a started task owns the issue, as the record was last written.
     *
     * @param issue the issue's id
     * @param save the save
     * @param <T> what the save answers
     * @return what the save answered
     * @throws WorkRefusal {@code WorkRunning} while a running work owns the issue or one of its
     *     sub-issues, which take its worker
     */
    public <T> T worker(final String issue, final Supplier<T> save) {
        Ids.issue(issue);
        return record.free(
                () -> {
                    final Set<String> owned = RunGuards.withSubIssues(store.board(), issue);
                    RunGuards.refuseOwned(run.snapshot(), owned, Set.of());
                    return save.get();
                });
    }

    /**
     * Answers what the correction of one warning would write, read under the writer lock, writing
     * nothing.
     *
     * @param asked the correction
     * @return the preview, its targets with the versions the board holds
     * @throws Moves.Refused when the correction is refused, as {@link Corrections} checks it
     * @throws UnsupportedOperationException when the store offers no correction of the warning
     */
    public Corrections.Preview correctionPreview(final Corrections.Asked asked) {
        return record.locked(session -> Corrections.check(store.board(), asked));
    }

    /**
     * Saves a correction whose preview the person confirmed: checked again on the board as it
     * stands, before anything is written, its digest must be the one sent, so a stale, changed or
     * repeated confirm writes nothing. A correction never writes a state, so it neither waits on
     * nor stops a run at work. It holds the record's lock while the store writes, unlike a run's
     * save: its check that no save in flight holds a target stands only while no run save can mark
     * one, and a mark of its own would be a new kind of entry in the record.
     *
     * @param asked the correction
     * @param basis the versions the person saw, its preview's targets among them
     * @param digest the preview's digest the window sends back
     * @param repository the project's own repository, which the digest covers
     * @param branch its branch, or null
     * @return the board after the save
     * @throws StoreException.BasisIncomplete for a target the basis names no version for
     * @throws StoreException.Changed for a target changed since the person saw it
     * @throws WorkRefusal {@code PreviewChanged} when the preview answers another digest now
     * @throws Moves.Refused as {@link #correctionPreview} refuses it
     * @throws UnsupportedOperationException when the store offers no correction of the warning
     */
    public Board correction(
            final Corrections.Asked asked,
            final Basis basis,
            final String digest,
            final String repository,
            final @Nullable String branch) {
        return correction(
                asked,
                basis,
                digest,
                repository,
                branch,
                (before, after) -> after == null ? store.board() : after);
    }

    /**
     * Saves a confirmed correction and answers with the judged board and its nullable read-back. A
     * missing read-back stays unknown so an answer never publishes the held board's older versions.
     *
     * @param asked the correction
     * @param basis the versions seen
     * @param digest the confirmed preview's digest
     * @param repository the project's own repository
     * @param branch its branch, or null
     * @param answer maps the judged board and the saved board, null when read-back failed
     * @param <T> the answer type
     * @return the mapped answer after the correction stands
     */
    public <T> T correction(
            final Corrections.Asked asked,
            final Basis basis,
            final String digest,
            final String repository,
            final @Nullable String branch,
            final BiFunction<Board, @Nullable Board, T> answer) {
        return record.locked(
                session -> {
                    final Board board = store.board();
                    // The item corrected is the target, so one changed since it was seen is
                    // refused as changed before its warning is judged on what it stands at now.
                    Edits.unchanged(board, basis, Set.of(asked.id()));
                    final Corrections.Preview preview = Corrections.check(board, asked);
                    Edits.unchanged(board, basis, preview.targets().keySet());
                    if (!MessageDigest.isEqual(
                            preview.digest(repository, branch).getBytes(StandardCharsets.UTF_8),
                            digest.getBytes(StandardCharsets.UTF_8))) {
                        throw WorkRefusal.correctionChanged();
                    }
                    final Set<String> targets = preview.targets().keySet();
                    RunGuards.refuseInFlight(run.read(session), targets, targets, null);
                    return answer.apply(
                            board,
                            run.writtenBoard(
                                    RunCommands.group(
                                            UUID.randomUUID().toString(),
                                            // A correction is the owner account's, no run's.
                                            "",
                                            preview.writes(),
                                            basis,
                                            Recheck.none(),
                                            board,
                                            run.buildingEnds(board))));
                });
    }

    /**
     * Answers the calls a repository's correction would make, read under the writer lock, writing
     * nothing: the repository's labels are read anew from its forge first, so no call is shown for
     * a label someone else deleted or created since they were last read.
     *
     * @param asked the correction
     * @return the calls with the revision they were read at
     * @throws Moves.Refused when the correction is refused, as {@link Corrections} checks it
     * @throws UnsupportedOperationException when the store keeps no repository's labels or offers
     *     no correction of the warning
     */
    public Corrections.Labels labelsPreview(final Corrections.Repository asked) {
        if (!store.keepsRepositoryLabels()) {
            throw new UnsupportedOperationException(PlanningStore.NOT_OFFERED);
        }
        return record.locked(
                session ->
                        Corrections.checkRepository(store.rereadLabels(asked.repository()), asked));
    }

    /**
     * Makes the calls of a repository's correction whose preview the person confirmed: checked
     * again under the writer lock on the repository's labels read anew from its forge, its digest
     * must be the one sent, so a stale or repeated confirm, once the warning is gone or the labels
     * changed since the preview, makes no call. It touches no item, so no run waits on it or is
     * stopped. It holds the record's lock while the calls are made, unlike a run's save, so a
     * second confirm reads the labels only after the first one's calls and is refused, not made
     * twice.
     *
     * @param asked the correction
     * @param digest the preview's digest the window sends back
     * @param repository the project's own repository, which the digest covers
     * @param branch its branch, or null
     * @return the board after the calls
     * @throws WorkRefusal {@code PreviewChanged} when the preview answers another digest now
     * @throws Moves.Refused as {@link #labelsPreview} refuses it
     * @throws UnsupportedOperationException when the store keeps no repository's labels or offers
     *     no correction of the warning
     */
    public Board labels(
            final Corrections.Repository asked,
            final String digest,
            final String repository,
            final @Nullable String branch) {
        if (!store.keepsRepositoryLabels()) {
            throw new UnsupportedOperationException(PlanningStore.NOT_OFFERED);
        }
        return record.locked(
                session -> {
                    final Corrections.Labels preview =
                            Corrections.checkRepository(
                                    store.rereadLabels(asked.repository()), asked);
                    if (!MessageDigest.isEqual(
                            preview.digest(repository, branch).getBytes(StandardCharsets.UTF_8),
                            digest.getBytes(StandardCharsets.UTF_8))) {
                        throw WorkRefusal.correctionChanged();
                    }
                    // Labels are no item of a story, so no save in flight holds them. The
                    // command's id is the group's own, as an earlier one held stays in the outbox.
                    final String group = UUID.randomUUID().toString();
                    return run.written(
                            new CommandGroup(
                                    group,
                                    List.of(
                                            new Command.CorrectLabels(
                                                    group + "/0",
                                                    asked.repository(),
                                                    preview.calls()))));
                });
    }
}

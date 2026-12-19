package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.SaveTurns;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.jspecify.annotations.Nullable;

/**
 * The ways a board write of a person or an agent is made beside the runs. Each waits for its turn
 * among the saves alone, reads the runs as the record was last written, and never takes the work
 * record's lock.
 */
public final class ItemSaves {

    private final RunsBeside runs;
    private final PlanningStore store;
    private final CommandQueue queue;
    private final Way way;

    /**
     * Supplies the runs, the store and the project's queue.
     *
     * @param runs what the runs tell a save beside them
     * @param store the planning store
     * @param queue the project's queue, which has the places of the saves written on the call
     */
    public ItemSaves(final RunsBeside runs, final PlanningStore store, final CommandQueue queue) {
        this(runs, store, queue, new AtOnce());
    }

    private ItemSaves(
            final RunsBeside runs,
            final PlanningStore store,
            final CommandQueue queue,
            final Way way) {
        this.runs = runs;
        this.store = store;
        this.queue = queue;
        this.way = way;
    }

    /** How a save comes to be written. */
    private interface Way {

        <T extends @Nullable Object> T save(Supplier<T> save);
    }

    /** Writes at once. */
    private record AtOnce() implements Way {

        @Override
        public <T extends @Nullable Object> T save(final Supplier<T> save) {
            return save.get();
        }
    }

    /** Writes once it is the save's turn, and lets others go between two writes of one save. */
    private record InTurn(SaveTurns.Turn turn, Supplier<SaveOrder.Names> names) implements Way {

        @Override
        public <T extends @Nullable Object> T save(final Supplier<T> save) {
            do {
                turn.await();
            } while (!turn.start(names.get()));
            try {
                return save.get();
            } finally {
                turn.pause();
            }
        }
    }

    /**
     * The person's batches of moves, previewed and judged beside the runs.
     *
     * @return the moves
     */
    public MoveSaves batches() {
        return new MoveSaves(store, runs::holding);
    }

    /**
     * Makes a save that is written while its caller waits: it takes its place behind every save
     * that came before, waits there while one of those touches what it touches, and is then judged
     * and written. All that the call writes through what is handed to it is one save in the order,
     * such as a new story and its priority.
     *
     * @param names what the request touches, told from the board as it stands, and told anew once
     *     it is the save's turn
     * @param save the save, made through what it is given
     * @param <T> what the save answers
     * @return what the save answered
     * @throws StoreException.Busy when the save waited as long as a caller may; nothing is written
     */
    public <T> T inTurn(
            final Function<Board, SaveOrder.Names> names, final Function<ItemSaves, T> save) {
        final SaveTurns turns = queue.turns();
        if (way instanceof InTurn || turns == SaveTurns.NONE) {
            return save.apply(this);
        }
        final Supplier<SaveOrder.Names> now = () -> names.apply(store.board());
        try (SaveTurns.Turn turn = turns.admit(now.get())) {
            return save.apply(new ItemSaves(runs, store, queue, new InTurn(turn, now)));
        }
    }

    /**
     * The board a story is read on, which carries the story a run of an issue of no story is worked
     * under when the id names such a run.
     *
     * @param story the story, or the issue of no story a run is keyed by
     * @return the board
     */
    public Board boardOf(final String story) {
        return runs.boardOf(story);
    }

    /**
     * Where the building of an issue ends under the project's work rules as they stand now, for a
     * save beside the runs that moves issues.
     *
     * @param board the board the save is judged on
     * @return by each building state, the states a move to which frees what the issue blocks
     */
    public Map<String, Set<String>> buildingEnds(final Board board) {
        return runs.buildingEnds(board);
    }

    /**
     * Makes a save that needs no look at the runs, such as an edit of an issue: it has its turn
     * among the saves and is checked against the versions its caller saw. An edit of an issue a run
     * works on is written, and the run finds the item changed by its version.
     *
     * @param save the write
     * @param <T> what the write answers
     * @return what the write answered
     */
    public <T> T free(final Supplier<T> save) {
        return way.save(save);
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
        return way.save(() -> save.apply(runs.holding()));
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
        while (true) {
            final List<T> saved =
                    way.save(
                            () -> {
                                final Board board = store.board();
                                final C checked = check.apply(board);
                                for (final String issue : issues) {
                                    runs.refuseWorked(withSubIssues(board, issue), issue);
                                }
                                if (runs.keepsGone(board)) {
                                    return List.of();
                                }
                                return List.of(save.apply(board, checked));
                            });
            if (!saved.isEmpty()) {
                return saved.getFirst();
            }
            // The save's turn is given back first: a save of such a run may wait for it.
            runs.dropGone(store::board);
        }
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
        return way.save(
                () -> {
                    final Board board = store.board();
                    check.accept(board);
                    final Set<String> owned = new HashSet<>();
                    final List<String> before =
                            board.story(story).map(Story::issues).orElse(List.of());
                    before.stream()
                            .filter(issue -> !issues.contains(issue))
                            .forEach(issue -> owned.addAll(withSubIssues(board, issue)));
                    // One hung in from another story leaves that story's run as one taken out. An
                    // issue of no story hung in leaves no story: its run stays a run of no story,
                    // read under the story of its one issue, and the board shows the issue in the
                    // story it was hung into.
                    board.stories().stream()
                            .filter(other -> !other.id().equals(story))
                            .flatMap(other -> other.issues().stream())
                            .filter(issue -> issues.contains(issue) && !before.contains(issue))
                            .forEach(issue -> owned.addAll(withSubIssues(board, issue)));
                    runs.refuseWorked(owned, null);
                    return save.apply(board);
                });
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
        return way.save(() -> save.apply(runs.atWork()));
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
        return way.save(
                () -> {
                    final Set<String> owned = withSubIssues(store.board(), issue);
                    runs.refuseWorked(owned, null);
                    return save.get();
                });
    }

    /**
     * Answers what the correction of one warning would write, writing nothing and waiting for no
     * save.
     *
     * @param asked the correction
     * @return the preview, its targets with the versions the board holds
     * @throws Moves.Refused when the correction is refused, as {@link Corrections} checks it
     * @throws UnsupportedOperationException when the store offers no correction of the warning
     */
    public Corrections.Preview correctionPreview(final Corrections.Asked asked) {
        return Corrections.check(store.board(), asked);
    }

    /**
     * Saves a correction whose preview the person confirmed, as {@link #free} makes a save: worked
     * out anew in its turn on the board as it stands, its digest must be the one sent, so a stale,
     * changed or repeated confirm writes nothing. The store checks it once more on the story and
     * its issues read right before the write, so a change of another writer refuses it too. A
     * correction never writes a state, so it neither waits on nor stops a run at work; a run whose
     * story it changes finds that by the story's version.
     *
     * @param asked the correction
     * @param basis the versions the person saw, its preview's targets among them
     * @param digest the preview's digest the window sends back
     * @param repository the project's own repository, which the digest covers
     * @param branch its branch, or null
     * @return the board after the save
     * @throws StoreException.BasisIncomplete for a target the basis names no version for
     * @throws StoreException.Changed for a target changed since the person saw it, or one whose
     *     correction no longer fits its issues as they stand at the write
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
        return way.save(
                () -> {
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
                    final Recheck recheck = Corrections.recheck(board, asked);
                    Basis judged = basis;
                    for (final String read : recheck.from()) {
                        // Kept with a save that waits, whose rule a restart has only versions for.
                        final @Nullable Version version = Basis.of(board).of(read);
                        if (version != null && judged.of(read) == null) {
                            judged = judged.with(read, version);
                        }
                    }
                    return answer.apply(
                            board,
                            writtenBoard(
                                    RunCommands.group(
                                            UUID.randomUUID().toString(),
                                            // A correction is the owner account's, no run's.
                                            false,
                                            preview.writes(),
                                            judged,
                                            recheck,
                                            board,
                                            runs.buildingEnds(board))));
                });
    }

    /**
     * Answers the calls a repository's correction would make, writing nothing and waiting for no
     * save: the repository's labels are read anew from its forge first, so no call is shown for a
     * label someone else deleted or created since they were last read.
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
        return Corrections.checkRepository(store.rereadLabels(asked.repository()), asked);
    }

    /**
     * Makes the calls of a repository's correction whose preview the person confirmed, as {@link
     * #free} makes a save: worked out anew in its turn, its digest must be the one sent, and the
     * labels are read from the forge right before the calls, so a stale or repeated confirm, once
     * the warning is gone or the labels changed since the preview, makes no call. A second confirm
     * has its turn after the first one's calls and is refused, not made twice. It touches no item,
     * so no run waits on it or is stopped.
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
        return way.save(
                () -> {
                    Corrections.Labels preview;
                    try {
                        preview = confirmed(store.board(), asked, digest, repository, branch);
                    } catch (final Moves.Refused | WorkRefusal stale) {
                        // The labels held may be older than the preview: judged as they stand now.
                        preview =
                                confirmed(
                                        store.rereadLabels(asked.repository()),
                                        asked,
                                        digest,
                                        repository,
                                        branch);
                    }
                    // The command's id is the group's own, as an earlier one held stays in the
                    // outbox.
                    final String group = UUID.randomUUID().toString();
                    try {
                        return written(
                                new CommandGroup(
                                        group,
                                        List.of(
                                                new Command.CorrectLabels(
                                                        group + "/0",
                                                        asked.repository(),
                                                        preview.calls(),
                                                        Corrections.recheck(preview)))));
                    } catch (final StoreException.Changed changed) {
                        // The store read the labels anew and wrote nothing: told as the preview
                        // would tell it now.
                        Corrections.checkRepository(store.board(), asked);
                        throw WorkRefusal.correctionChanged();
                    }
                });
    }

    /** The correction worked out on a board, refused when it is not the one confirmed. */
    private static Corrections.Labels confirmed(
            final Board board,
            final Corrections.Repository asked,
            final String digest,
            final String repository,
            final @Nullable String branch) {
        final Corrections.Labels preview = Corrections.checkRepository(board, asked);
        if (!MessageDigest.isEqual(
                preview.digest(repository, branch).getBytes(StandardCharsets.UTF_8),
                digest.getBytes(StandardCharsets.UTF_8))) {
            throw WorkRefusal.correctionChanged();
        }
        return preview;
    }

    /** Writes a group through the queue and answers the board after it. */
    private Board written(final CommandGroup group) {
        final @Nullable Board board = writtenBoard(group);
        return board == null ? store.board() : board;
    }

    /** A completed write whose failed read-back stays unknown to callers that publish versions. */
    private @Nullable Board writtenBoard(final CommandGroup group) {
        return switch (queue.submit(group)) {
            case CommandOutcome.Done done -> done.board();
            case CommandOutcome.Refused refused -> throw SaveOutcomes.passedOn(refused.cause());
            // Held with a part written, the group stands in part for the owner account; held with
            // nothing written, it is refused before writing.
            case CommandOutcome.Held held ->
                    throw held.mayHaveWritten()
                            ? SaveOutcomes.heldInPart(held)
                            : new StoreException.Busy("");
        };
    }

    private static Set<String> withSubIssues(final Board board, final String issue) {
        return BoardIndex.of(board).withSubIssues(issue);
    }
}

package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * The window's moves of stories and issues: previewed, judged against what the person saw, and
 * saved as any other save is. It only reads the runs, as they were last written, for the rules that
 * name them, and takes no lock of the work record; what a run does about a move is the run's, once
 * the save ended.
 */
public final class MoveSaves {

    private final PlanningStore store;
    private final Supplier<Moves.Runs> runs;

    /**
     * Supplies the store and the runs.
     *
     * @param store the planning store
     * @param runs reads the runs that hold an issue, from the record as it was last written
     */
    MoveSaves(final PlanningStore store, final Supplier<Moves.Runs> runs) {
        this.store = store;
        this.runs = runs;
    }

    /**
     * Answers what a batch of moves would do, writing nothing.
     *
     * @param moves the moves, in the order sent
     * @param laid lays the saves still to be written on the board
     * @return the preview, its targets with the versions the board holds
     * @throws Moves.Refused when the save would refuse the batch itself
     */
    public MovePreview preview(final List<Moves.Move> moves, final LaidBoard laid) {
        return Moves.preview(laid.apply(store.board()), moves, runs.get());
    }

    /**
     * A batch found to be the one the person confirmed.
     *
     * @param board the board it was judged on
     * @param runs the runs it was judged beside
     * @param preview its preview as it stands now
     * @param none whether it changes nothing
     */
    record Judged(Board board, Moves.Runs runs, MovePreview preview, boolean none) {}

    /**
     * Judges a batch whose preview the person confirmed: computed again, its digest must be the one
     * sent, and before that the targets it finds now must stand at the versions the person saw.
     *
     * @param moves the moves, in the order sent
     * @param basis the versions the person saw, the preview's targets among them
     * @param digest the preview's digest the window sends back
     * @param repository the project's own repository, which the digest covers
     * @param branch its branch, or null
     * @param laid lays the saves still to be written on the board
     * @return the batch as judged
     * @throws Moves.Refused when the rules refuse the batch
     * @throws StoreException.BasisIncomplete for a target the basis names no version for
     * @throws StoreException.Changed for a target changed since the person saw it
     * @throws WorkRefusal {@code PreviewChanged} when the preview answers another digest now
     */
    Judged judge(
            final List<Moves.Move> moves,
            final Basis basis,
            final String digest,
            final String repository,
            final @Nullable String branch,
            final LaidBoard laid) {
        final Board board = laid.apply(store.board());
        final Moves.Runs held = runs.get();
        final MovePreview preview = Moves.preview(board, moves, held);
        Edits.unchanged(board, basis, preview.targets().keySet());
        if (!MessageDigest.isEqual(
                preview.digest(repository, branch, laid).getBytes(StandardCharsets.UTF_8),
                digest.getBytes(StandardCharsets.UTF_8))) {
            throw WorkRefusal.previewChanged();
        }
        return new Judged(board, held, preview, Moves.check(board, moves, held).none());
    }

    /**
     * Saves only the batch whose preview the person confirmed, judged as {@link #judge} does. A
     * task at work on an item neither refuses it nor is stopped by it.
     *
     * @param moves the moves, in the order sent
     * @param basis the versions the person saw, the preview's targets among them
     * @param digest the preview's digest the window sends back
     * @param repository the project's own repository, which the digest covers
     * @param branch its branch, or null
     * @param laid lays the saves still to be written on the board
     * @param unchanged the answer to a batch that changes nothing, given the board and the runs it
     *     was judged on; it never reaches the store
     * @param save the save, given the runs the batch was judged beside
     * @param <T> what the save answers
     * @return what the save answered
     */
    public <T> T moves(
            final List<Moves.Move> moves,
            final Basis basis,
            final String digest,
            final String repository,
            final @Nullable String branch,
            final LaidBoard laid,
            final BiFunction<Board, Moves.Runs, T> unchanged,
            final Function<Moves.Runs, T> save) {
        final Judged judged = judge(moves, basis, digest, repository, branch, laid);
        return judged.none()
                ? unchanged.apply(judged.board(), judged.runs())
                : save.apply(judged.runs());
    }

    /**
     * Judges a confirmed batch of moves as {@link #moves} does before its save, writing nothing,
     * for a stop made for it.
     *
     * @param moves the moves, in the order sent
     * @param basis the versions the person saw
     * @param digest the preview's digest
     * @param repository the project's own repository
     * @param branch its branch, or null
     * @param laid lays the saves still to be written on a board the store holds
     * @return the issues the batch moves
     */
    public Set<String> judged(
            final List<Moves.Move> moves,
            final Basis basis,
            final String digest,
            final String repository,
            final @Nullable String branch,
            final LaidBoard laid) {
        return judge(moves, basis, digest, repository, branch, laid).preview().issues().stream()
                .map(MovePreview.MovedIssue::id)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
}

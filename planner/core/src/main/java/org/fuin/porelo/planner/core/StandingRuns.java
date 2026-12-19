package org.fuin.porelo.planner.core;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/** Tells a board write beside the runs what the project's work record holds of them. */
final class StandingRuns implements RunsBeside {

    private final RunSaves saves;
    private final WorkRun.Record record;

    /**
     * Supplies the runs' saves and the record.
     *
     * @param saves the runs' saves
     * @param record the durable work record
     */
    StandingRuns(final RunSaves saves, final WorkRun.Record record) {
        this.saves = saves;
        this.record = record;
    }

    @Override
    public Moves.Runs holding() {
        return RunGuards.held(saves.snapshot());
    }

    @Override
    public MovePreview.Running atWork() {
        return RunGuards.atWork(saves.standing());
    }

    @Override
    public void refuseWorked(final Set<String> issues, final @Nullable String named) {
        RunGuards.refuseOwned(saves.snapshot(), issues, Set.of(), named);
    }

    @Override
    public Board boardOf(final String story) {
        return saves.view(story, (board, snapshot) -> board);
    }

    @Override
    public Map<String, Set<String>> buildingEnds(final Board board) {
        return saves.buildingEnds(board);
    }

    @Override
    public boolean keepsGone(final Board board) {
        // A run's own save hides its mark from the last settled record, and such a run cannot be
        // dropped before that save ended.
        final Snapshot standing = saves.standing();
        return RunSaves.withoutGoneRuns(standing, board) != standing
                || RunSaves.goneInFlight(standing, board) != null;
    }

    @Override
    public void dropGone(final Supplier<Board> board) {
        @Nullable String waited = null;
        while (true) {
            // The board is read before the lock is asked for, since a store may read it from its
            // tracker, and after the record: a story made and started meanwhile has no run here.
            final Snapshot standing = saves.standing();
            final Board now = board.get();
            if (RunSaves.withoutGoneRuns(standing, now) != standing) {
                drop(RunSaves.goneRuns(standing, now));
                return;
            }
            final String flies = RunSaves.goneInFlight(standing, now);
            if (flies == null) {
                return;
            }
            if (flies.isEmpty() || flies.equals(waited) || !record.awaitEnded(flies)) {
                throw new StoreException.Busy("");
            }
            waited = flies;
        }
    }

    /** Drops the runs told gone that the record still holds as the same runs. */
    private void drop(final Map<String, String> gone) {
        record.locked(
                session -> {
                    final Snapshot snapshot = saves.read(session);
                    final Snapshot kept =
                            RunSaves.without(
                                    snapshot, run -> run.id().equals(gone.get(run.story())));
                    if (kept != snapshot) {
                        session.preflight(kept);
                        session.write(kept);
                    }
                    return Boolean.TRUE;
                });
    }
}

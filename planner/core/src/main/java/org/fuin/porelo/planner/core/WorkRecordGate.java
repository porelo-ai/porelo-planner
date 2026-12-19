package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.SaveTurns;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * The way a move of issues is serialized with the runs' saves, under the work record's lock, in its
 * turn among the saves.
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
}

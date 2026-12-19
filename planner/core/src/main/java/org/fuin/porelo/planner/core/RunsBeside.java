package org.fuin.porelo.planner.core;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/**
 * What a board write of a person or an agent asks of the runs it is made beside. Every answer is
 * read from the work record as it was last written, with no wait but {@link #dropGone}'s.
 */
public interface RunsBeside {

    /**
     * The runs that hold an issue now, with a task offered or at work.
     *
     * @return the runs, for the judgment of a move
     */
    Moves.Runs holding();

    /**
     * The runs whose started tasks, or whose saves in flight, own what a batch touches.
     *
     * @return the runs at work
     */
    MovePreview.Running atWork();

    /**
     * Refuses a write of issues one of which a started task or a save in flight works.
     *
     * @param issues the issues
     * @param named the issue the refusal names, or null for none
     * @throws WorkRefusal {@code WorkRunning} naming the story and its tasks
     */
    void refuseWorked(Set<String> issues, @Nullable String named);

    /**
     * The board a story is read on: when the id names a run of an issue of no story, with the story
     * of that one issue the run is worked under; else the store's own.
     *
     * @param story the story, or the issue of no story a run is keyed by
     * @return the board
     */
    Board boardOf(String story);

    /**
     * Where the building of an issue ends under the project's work rules as they stand now.
     *
     * @param board the board the save is judged on
     * @return by each building state, the states a move to which frees what the issue blocks
     */
    Map<String, Set<String>> buildingEnds(Board board);

    /**
     * Whether a run is kept whose story the board no longer has.
     *
     * @param board the board as it stands
     * @return true when {@link #dropGone} has something to drop
     * @throws WorkRefusal {@code WorkRunning} while a task of such a run still works
     */
    boolean keepsGone(Board board);

    /**
     * Drops the runs whose stories the board no longer has, waiting for a save of one in flight to
     * end, at most the record's own bound.
     *
     * @param board reads the board as it stands
     * @throws org.fuin.porelo.planner.store.StoreException.Busy when such a save still flies then
     * @throws WorkRefusal {@code WorkRunning} while a task of such a run still works
     */
    void dropGone(Supplier<Board> board);
}

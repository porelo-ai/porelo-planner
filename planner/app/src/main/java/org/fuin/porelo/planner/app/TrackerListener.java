package org.fuin.porelo.planner.app;

import org.fuin.porelo.planner.store.Board;

/**
 * Told by the tracker what happened in it. Nothing is asked: what a listener throws is logged, and
 * no save, read or close waits for it.
 */
interface TrackerListener {

    /**
     * A project was opened, opened anew or is no longer given; which of them is read from the
     * registry.
     *
     * @param project the project's name
     */
    void openedOrLeft(String project);

    /**
     * Saves of a project ended or stopped: written, refused, held, dropped or put off alike. Which
     * ones is read from the project's queue.
     *
     * @param project the project's name
     */
    void savesEnded(String project);

    /**
     * A project's board was read from its tracker.
     *
     * @param project the project's name
     * @param board the board read
     */
    void boardRead(String project, Board board);

    /**
     * A window began to follow a project no window followed, or the last one left it.
     *
     * @param project the project's name
     * @param by whether a window follows it now
     */
    void followed(String project, boolean by);
}

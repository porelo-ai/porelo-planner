package org.fuin.porelo.planner.core;

/**
 * The work a board is told with: what the windows are shown of it beside the board, which the board
 * itself knows nothing of but whether it changed.
 */
public interface WorkBeside {

    /** One state of the work, opaque but for its number. */
    interface State {

        /**
         * Its number, another one for each state written.
         *
         * @return the number
         */
        long generation();
    }

    /**
     * Reads the work as it was last written, without waiting for a save.
     *
     * @return the state
     * @throws WorkRefusal {@code WorkRecordUnavailable} when it cannot be read
     */
    State snapshot();

    /**
     * What was read of the project's files for the work, compared by equality alone.
     *
     * @return what was read
     */
    Object filesRead();
}

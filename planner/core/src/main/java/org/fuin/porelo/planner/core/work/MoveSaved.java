package org.fuin.porelo.planner.core.work;

import java.util.List;

/**
 * What a confirmed save of moves answers: what the store save answered, and every run it stopped
 * with the tasks at work the window must end.
 *
 * @param saved what the store save answered
 * @param stopped each run the save stopped, with its tasks at work
 * @param <T> what the store save answers
 */
public record MoveSaved<T>(T saved, List<StoppedRun> stopped) {

    /** Copies the list. */
    public MoveSaved {
        stopped = List.copyOf(stopped);
    }
}

package org.fuin.porelo.planner.core;

import java.util.List;

/**
 * A run with tasks at work over what a batch of moves touches, as the person is shown it before the
 * moves: its stop ends the tasks and withdraws the offers.
 *
 * @param story the run's story
 * @param from the story's state now
 * @param to the state the batch moves the story to, or empty when it moves only issues of it
 * @param run the run's id
 * @param tasks each task at work
 * @param offers each offer not yet started
 */
public record RunOverMoves(
        String story, String from, String to, String run, List<String> tasks, List<String> offers) {

    /** Copies the lists. */
    public RunOverMoves {
        tasks = List.copyOf(tasks);
        offers = List.copyOf(offers);
    }
}

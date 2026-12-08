package org.fuin.porelo.planner.core;

import java.util.Objects;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.porelo.TaskStops;
import org.jspecify.annotations.Nullable;

/**
 * Stops the one task a run started, found by the key its start was given. A task counts as stopped
 * only when Porelo says so or its record then shows an end; anything unread or refused leaves the
 * task and its lane as they are, and a key that names no task never stops a task by a guess.
 */
public final class RunStops {

    private final TaskLookup lookup;

    private final TaskStops stops;

    /**
     * Stops through Porelo.
     *
     * @param lookup finds a task by its key
     * @param stops stops a container
     */
    public RunStops(final TaskLookup lookup, final TaskStops stops) {
        this.lookup = Objects.requireNonNull(lookup, "lookup");
        this.stops = Objects.requireNonNull(stops, "stops");
    }

    /**
     * A stop with no Porelo to ask: nothing is stopped and no task is taken for gone, so each key
     * answers {@link Kind#UNREAD}.
     *
     * @return the stop
     */
    public static RunStops unavailable() {
        return new RunStops(
                (project, key) -> new TaskLookup.Found.NotReadable(),
                (project, container) -> new TaskStops.Outcome.NoAnswer());
    }

    /** What became of one task. */
    public enum Kind {
        /** The task is stopped. */
        STOPPED,
        /** No task of that key exists, so nothing is left to stop. */
        NO_TASK,
        /** The task holds work, so it stays and its lane with it. */
        HOLDS_WORK,
        /** Porelo's answer could not be read, so nothing is known and the task stays. */
        UNREAD,
        /** Porelo says nothing is there to stop, yet no end is recorded: ask again. */
        LOOK_AGAIN,
        /** The key names another task than the offer's own, so nothing was stopped. */
        OTHER_TASK;

        /**
         * Whether the task is gone for the run's purposes.
         *
         * @return true when it is stopped or never existed
         */
        public boolean gone() {
            return this == STOPPED || this == NO_TASK;
        }
    }

    /**
     * One task's outcome.
     *
     * @param key the key the task was started with
     * @param kind what became of it
     * @param detail Porelo's words for a task that holds work, empty otherwise
     */
    public record Outcome(String key, Kind kind, String detail) {}

    /**
     * Stops the task a key names.
     *
     * @param project the project's name
     * @param key the key the task was started with, one of the planner's own offers
     * @param own the container the offer's task was bound to, or null while none is known; a task
     *     of another container that carries the key is never stopped
     * @return what became of it
     */
    public Outcome stop(final String project, final String key, final @Nullable String own) {
        return switch (lookup.byCallerKey(project, key)) {
            case TaskLookup.Found.NotFound none -> new Outcome(key, Kind.NO_TASK, "");
            case TaskLookup.Found.NotReadable unread -> new Outcome(key, Kind.UNREAD, "");
            case TaskLookup.Found.Task task ->
                    own != null && !own.equals(task.container())
                            ? new Outcome(key, Kind.OTHER_TASK, "")
                            : stopped(project, key, task.container());
        };
    }

    private Outcome stopped(final String project, final String key, final String container) {
        return switch (stops.stop(project, container)) {
            case TaskStops.Outcome.Stopped done -> new Outcome(key, Kind.STOPPED, "");
            case TaskStops.Outcome.HoldsWork held ->
                    new Outcome(key, Kind.HOLDS_WORK, held.detail());
            case TaskStops.Outcome.NoAnswer unknown -> new Outcome(key, Kind.UNREAD, "");
            case TaskStops.Outcome.NotATask gone -> ended(project, key);
            case TaskStops.Outcome.NothingToStop gone -> ended(project, key);
        };
    }

    /** Nothing to stop counts as a stop only when the record then shows the end. */
    private Outcome ended(final String project, final String key) {
        return switch (lookup.byCallerKey(project, key)) {
            case TaskLookup.Found.Task task when task.state() == TaskLookup.State.ENDED ->
                    new Outcome(key, Kind.STOPPED, "");
            case TaskLookup.Found.NotReadable unread -> new Outcome(key, Kind.UNREAD, "");
            default -> new Outcome(key, Kind.LOOK_AGAIN, "");
        };
    }
}

package org.fuin.porelo.planner.core;

import java.time.Instant;
import java.util.List;
import java.util.Map;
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
        /** The task had ended by itself before the stop, so nothing was stopped. */
        HAD_ENDED,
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
         * @return true when it is stopped, had ended or never existed
         */
        public boolean gone() {
            return this == STOPPED || this == HAD_ENDED || this == NO_TASK;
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
     * One task to stop.
     *
     * @param key the key the task was started with
     * @param own the container the offer's task was bound to, or null while none is known
     */
    public record Target(String key, @Nullable String own) {}

    /**
     * Stops the tasks of several keys from one lookup of them all.
     *
     * @param project the project's name
     * @param targets the tasks to stop, one of the planner's own offers each
     * @param since how far back the records are read, the earliest start of any of them
     * @return what became of each, in the order given
     */
    public List<Outcome> stopAll(
            final String project, final List<Target> targets, final Instant since) {
        final Map<String, TaskLookup.Found> found =
                lookup.byCallerKeys(
                        project, targets.stream().map(Target::key).distinct().toList(), since);
        return targets.stream()
                .map(
                        target ->
                                decided(
                                        project,
                                        target.key(),
                                        target.own(),
                                        found.getOrDefault(
                                                target.key(), new TaskLookup.Found.NotReadable())))
                .toList();
    }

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
        return decided(project, key, own, lookup.byCallerKey(project, key));
    }

    private Outcome decided(
            final String project,
            final String key,
            final @Nullable String own,
            final TaskLookup.Found found) {
        return switch (found) {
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

    /** Nothing to stop counts as gone only when the record then shows the end. */
    private Outcome ended(final String project, final String key) {
        return switch (lookup.byCallerKey(project, key)) {
            case TaskLookup.Found.Task task when task.state() == TaskLookup.State.ENDED ->
                    new Outcome(key, Kind.HAD_ENDED, "");
            case TaskLookup.Found.NotReadable unread -> new Outcome(key, Kind.UNREAD, "");
            default -> new Outcome(key, Kind.LOOK_AGAIN, "");
        };
    }
}

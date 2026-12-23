package org.fuin.porelo.planner.core;

/**
 * What the work rules say of the watch of a plan's tasks.
 *
 * @param factor how many times its issues' estimate a task may show no sign of work before it
 *     counts as stalled; 1 to {@link #MOST_FACTOR}
 */
public record WatchRules(int factor) {

    /** The greatest factor the work rules may give. */
    public static final int MOST_FACTOR = 10;

    /** What holds where the work rules say nothing of the watch. */
    public static final WatchRules BUILT_IN = new WatchRules(3);

    /** Refuses a factor out of range. */
    public WatchRules {
        if (factor < 1 || factor > MOST_FACTOR) {
            throw new IllegalArgumentException("watch: factor is 1 to " + MOST_FACTOR);
        }
    }
}

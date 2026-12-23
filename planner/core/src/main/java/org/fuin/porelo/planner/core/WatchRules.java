package org.fuin.porelo.planner.core;

/**
 * What the work rules say of the watch of a plan's tasks.
 *
 * @param factor how many times its issues' estimate a task may show no sign of work before it
 *     counts as stalled; 1 to {@link #MOST_FACTOR}
 * @param stopsPerHour how many tasks of one plan its deputy's reports may stop in an hour, before a
 *     report asks the person instead; 1 to {@link #MOST_STOPS}
 */
public record WatchRules(int factor, int stopsPerHour) {

    /** The greatest factor the work rules may give. */
    public static final int MOST_FACTOR = 10;

    /** The most stops an hour the work rules may give. */
    public static final int MOST_STOPS = 20;

    /** What holds where the work rules say nothing of the watch. */
    public static final WatchRules BUILT_IN = new WatchRules(3, 3);

    /** Refuses a factor or a number of stops out of range. */
    public WatchRules {
        if (factor < 1 || factor > MOST_FACTOR) {
            throw new IllegalArgumentException("watch: factor is 1 to " + MOST_FACTOR);
        }
        if (stopsPerHour < 1 || stopsPerHour > MOST_STOPS) {
            throw new IllegalArgumentException("watch: stopsPerHour is 1 to " + MOST_STOPS);
        }
    }
}

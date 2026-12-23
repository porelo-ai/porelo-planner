package org.fuin.porelo.planner.core;

/**
 * What the work rules say of a plan's deputy.
 *
 * @param retries how often the deputy may have an issue of its plan started again, and as often
 *     offered for rework, before the issue is the person's; 0 to {@link #MOST_RETRIES}
 */
public record DeputyRules(int retries) {

    /** The most retries the work rules may give. */
    public static final int MOST_RETRIES = 3;

    /** What holds where the work rules say nothing of a deputy. */
    public static final DeputyRules BUILT_IN = new DeputyRules(1);

    /** Refuses retries out of range. */
    public DeputyRules {
        if (retries < 0 || retries > MOST_RETRIES) {
            throw new IllegalArgumentException("deputy: retries is 0 to " + MOST_RETRIES);
        }
    }
}

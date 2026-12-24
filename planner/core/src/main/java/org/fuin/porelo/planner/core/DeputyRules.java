package org.fuin.porelo.planner.core;

import java.time.Duration;

/**
 * What the work rules say of a plan's deputy.
 *
 * @param retries how often the deputy may have an issue of its plan started again, and as often
 *     offered for rework, before the issue is the person's; 0 to {@link #MOST_RETRIES}
 * @param interval how often the deputy reads its plan's watch: it counts as silent after two of
 *     them without a call, and is started at most once in one; whole minutes, 1 to {@link
 *     #MOST_MINUTES}
 * @param agent the agent program a deputy's start names, or empty for none: Porelo then picks the
 *     one signed in, and refuses the start where several are
 * @param model the model its start names, or empty for none; named with the agent alone
 */
public record DeputyRules(int retries, Duration interval, String agent, String model) {

    /** The most retries the work rules may give. */
    public static final int MOST_RETRIES = 3;

    /** The longest interval the work rules may give, in minutes. */
    public static final int MOST_MINUTES = 60;

    /** What holds where the work rules say nothing of a deputy. */
    public static final DeputyRules BUILT_IN = new DeputyRules(1, Duration.ofMinutes(10));

    /** Refuses retries and an interval out of range. */
    public DeputyRules {
        if (retries < 0 || retries > MOST_RETRIES) {
            throw new IllegalArgumentException("deputy: retries is 0 to " + MOST_RETRIES);
        }
        if (interval.compareTo(Duration.ofMinutes(1)) < 0
                || interval.compareTo(Duration.ofMinutes(MOST_MINUTES)) > 0) {
            throw new IllegalArgumentException(
                    "deputy: interval is 1 to " + MOST_MINUTES + " minutes");
        }
        if (agent.isBlank() != model.isBlank()) {
            throw new IllegalArgumentException("deputy: agent and model are named together");
        }
    }

    /**
     * Rules that name no agent and no model.
     *
     * @param retries the retries
     * @param interval the interval
     */
    public DeputyRules(final int retries, final Duration interval) {
        this(retries, interval, "", "");
    }

    /**
     * Rules with the built-in interval.
     *
     * @param retries the retries
     */
    public DeputyRules(final int retries) {
        this(retries, BUILT_IN.interval());
    }

    /**
     * The agent whose usage limit keeps a deputy's next start.
     *
     * @param before the agent of the deputy it replaces, or empty where Porelo names none
     * @return the agent the rules name, else that one
     */
    public String agentAfter(final String before) {
        return agent.isBlank() ? before : agent;
    }
}

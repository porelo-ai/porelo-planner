package org.fuin.porelo.planner.core.plan;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The bounds a new plan starts with: the work rules' {@code plan}, else the built-in defaults.
 *
 * @param hours how long a plan runs, 1 to 168 hours
 * @param tokens the usage bound in tokens, cache reads included, above 0
 * @param owners the agent responsible for each repository, by the repository's name
 */
public record PlanRules(int hours, long tokens, Map<String, String> owners) {

    /** The built-in end: 12 hours. */
    public static final int HOURS = 12;

    /** The built-in usage bound: 600 million tokens. */
    public static final long TOKENS = 600_000_000L;

    /** The most hours a plan runs. */
    public static final int MOST_HOURS = 168;

    /** The built-in defaults. */
    public static final PlanRules DEFAULT = new PlanRules(HOURS, TOKENS);

    /** Refuses hours outside 1 to 168 and tokens below 1. */
    public PlanRules {
        if (hours < 1 || hours > MOST_HOURS) {
            throw new IllegalArgumentException("A plan runs 1 to 168 hours");
        }
        if (tokens < 1) {
            throw new IllegalArgumentException("A plan's usage bound is above 0 tokens");
        }
        owners = Collections.unmodifiableMap(new LinkedHashMap<>(owners));
    }

    /**
     * Rules without owners: each repository is a lane of its own.
     *
     * @param hours how long a plan runs
     * @param tokens the usage bound in tokens
     */
    public PlanRules(final int hours, final long tokens) {
        this(hours, tokens, Map.of());
    }

    /**
     * The work rules' bounds, else the defaults.
     *
     * @param plan the work rules' {@code plan}, or null when they name none
     * @return the rules
     */
    public static PlanRules of(final org.fuin.porelo.planner.store.Work.@Nullable PlanBounds plan) {
        return plan == null ? DEFAULT : new PlanRules(plan.hours(), plan.tokens(), plan.owners());
    }

    /**
     * How long a plan runs.
     *
     * @return the duration
     */
    public Duration duration() {
        return Duration.ofHours(hours);
    }
}

package org.fuin.porelo.planner.core.work;

import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The keys a plan's own tasks are started under, its deputies and its assistants. A key alone says
 * of which kind its task is and of which plan, so one that was replaced or has ended is still known
 * by it, without a history of them in the work record.
 */
public enum PlanTaskKeys {
    /** The plan's assistants. */
    ASSISTANT("assistant."),
    /** The plan's deputies. */
    DEPUTY("deputy.");

    private final String prefix;

    PlanTaskKeys(final String prefix) {
        this.prefix = prefix;
    }

    /**
     * A new key.
     *
     * @param plan the plan's id
     * @return a key no task had before
     */
    public String next(final String plan) {
        return ofPlan(plan) + UUID.randomUUID();
    }

    /**
     * Whether a task was started as one of this kind.
     *
     * @param key the key Porelo lists or records it under, or null for none
     * @return whether it was, whatever became of it since
     */
    public boolean names(final @Nullable String key) {
        return key != null && key.startsWith(prefix);
    }

    /**
     * Whether a task was started as one of this kind for a plan.
     *
     * @param plan the plan's id
     * @param key the key Porelo lists or records it under, or null for none
     * @return whether it was, whatever became of it since
     */
    public boolean names(final String plan, final @Nullable String key) {
        return key != null && key.startsWith(ofPlan(plan));
    }

    /**
     * Whether a task was started as one of any kind for a plan.
     *
     * @param plan the plan's id
     * @param key the key Porelo lists or records it under, or null for none
     * @return whether it was, whatever became of it since
     */
    public static boolean anyNames(final String plan, final @Nullable String key) {
        return ASSISTANT.names(plan, key) || DEPUTY.names(plan, key);
    }

    /** A plan's id holds no dot, so none can end another's part of a key. */
    private String ofPlan(final String plan) {
        return prefix + plan + ".";
    }
}

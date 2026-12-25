package org.fuin.porelo.planner.core.work;

import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The keys the assistants of the plans are started under. A key alone says that its task is an
 * assistant and of which plan, so one that was replaced or has ended is still known by it, without
 * a history of them in the work record.
 */
public final class AssistantKeys {

    /** A plan's id holds no dot, so none can end another's part of a key. */
    private static final String PREFIX = "assistant.";

    private AssistantKeys() {}

    /**
     * A new key.
     *
     * @param plan the plan's id
     * @return a key no task had before
     */
    public static String next(final String plan) {
        return ofPlan(plan) + UUID.randomUUID();
    }

    /**
     * Whether a task was started as an assistant.
     *
     * @param key the key Porelo lists or records it under, or null for none
     * @return whether it was, whatever became of it since
     */
    public static boolean names(final @Nullable String key) {
        return key != null && key.startsWith(PREFIX);
    }

    /**
     * Whether a task was started as the assistant of a plan.
     *
     * @param plan the plan's id
     * @param key the key Porelo lists or records it under, or null for none
     * @return whether it was, whatever became of it since
     */
    public static boolean names(final String plan, final @Nullable String key) {
        return key != null && key.startsWith(ofPlan(plan));
    }

    private static String ofPlan(final String plan) {
        return PREFIX + plan + ".";
    }
}

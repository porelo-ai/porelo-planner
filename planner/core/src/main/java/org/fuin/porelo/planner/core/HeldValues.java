package org.fuin.porelo.planner.core;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Whether one value a held save would write is the board's already, or a state the item has passed
 * in the workflow's order, so the save leaves the person's attention without a resend.
 */
public final class HeldValues {

    /** How a held value stands beside the board. */
    public enum Verdict {
        /** The board holds the value. */
        SETTLED,
        /** The item stands in a state later in the workflow's order than the one saved. */
        PASSED,
        /** Anything else: the save still has something to write, or it is not known. */
        OPEN
    }

    private HeldValues() {}

    /**
     * Judges one held value.
     *
     * @param order the workflow's states in their order where the value is an issue's state, which
     *     alone can be passed; empty for every other field
     * @param saved the value the save would write; null or empty for one it empties
     * @param now the value at the board's last read; null for one read empty
     * @param read whether the item was read and the time of that read is known
     * @return the verdict
     */
    public static Verdict of(
            final List<String> order,
            final @Nullable String saved,
            final @Nullable String now,
            final boolean read) {
        if (!read) {
            return Verdict.OPEN;
        }
        final String written = saved == null || saved.isEmpty() ? null : saved;
        final String held = now == null || now.isEmpty() ? null : now;
        if (java.util.Objects.equals(written, held)) {
            return Verdict.SETTLED;
        }
        if (written == null || held == null) {
            return Verdict.OPEN;
        }
        final int from = order.indexOf(written);
        final int at = order.indexOf(held);
        // A state outside the workflow has no place in its order, so nothing is known passed.
        return from >= 0 && at > from ? Verdict.PASSED : Verdict.OPEN;
    }
}

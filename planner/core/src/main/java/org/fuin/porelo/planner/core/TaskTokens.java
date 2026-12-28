package org.fuin.porelo.planner.core;

import java.util.Collection;
import org.jspecify.annotations.Nullable;

/**
 * The tokens Porelo counted for one task, and how many of its requests it could not count whole, as
 * one that broke off before its answer named its usage.
 *
 * @param tokens the tokens counted: input, cache reads, cache writes and output
 * @param requests how many requests the task made
 * @param uncounted how many of them lack a count their agent's format reports
 */
public record TaskTokens(long tokens, long requests, long uncounted) {

    /** Refuses a figure below 0. */
    public TaskTokens {
        if (tokens < 0 || requests < 0 || uncounted < 0) {
            throw new IllegalArgumentException("A task's tokens or requests are below 0");
        }
    }

    /**
     * The tokens some tasks used, each request without a count taken as the average counted one of
     * them all, rounded up: a gap never closes, so an unknown sum would stop its plan for good.
     *
     * @param tasks each task's tokens, null for a task whose tokens are not known
     * @return the sum, 0 for none; null where a task's tokens are not known, where no counted
     *     request gives an average, or where the sum passes a whole number's bound
     */
    public static @Nullable Long sum(final Collection<? extends @Nullable TaskTokens> tasks) {
        long tokens = 0;
        long counted = 0;
        long uncounted = 0;
        try {
            for (final TaskTokens task : tasks) {
                if (task == null) {
                    return null;
                }
                tokens = Math.addExact(tokens, task.tokens);
                counted = Math.addExact(counted, Math.max(0, task.requests - task.uncounted));
                uncounted = Math.addExact(uncounted, task.uncounted);
            }
            if (uncounted == 0) {
                return tokens;
            }
            if (counted == 0 || tokens == 0) {
                return null;
            }
            final long average = Math.ceilDiv(tokens, counted);
            return Math.addExact(tokens, Math.multiplyExact(average, uncounted));
        } catch (final ArithmeticException tooMany) {
            return null;
        }
    }
}

package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.Map;
import java.util.function.LongSupplier;
import org.fuin.porelo.wire.LimitFactors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * The time a batch write may spend: once it is spent, the batch starts no further item and answers
 * each item not started as CallTimeSpent, so the call ends below the limit an agent's client waits
 * and no next call queues behind one its client gave up on. It is checked only before an item
 * starts, so an item is never left between two of its steps. It is measured on a monotonic clock,
 * so a change of the system's time neither spends it nor lengthens it.
 */
@Component
public final class CallBudget {

    /** The time a batch may spend at the services factor 1, below the MCP client's write limit. */
    static final Duration LIMIT = Duration.ofSeconds(90);

    /** The refusal's name. */
    static final String NAME = "CallTimeSpent";

    /** A budget at the default factors on the monotonic clock. */
    static final CallBudget DEFAULT = new CallBudget(LimitFactors.DEFAULT, System::nanoTime);

    /** The budget of the call this thread answers, which a save's wait for its turn counts in. */
    static final ScopedValue<Started> CALL = ScopedValue.newInstance();

    private final long budget;

    private final LongSupplier nanos;

    /**
     * Makes the budget from the planner's limit factors.
     *
     * @param limits the factors every time limit follows; the default ones when none are given
     */
    @Autowired
    public CallBudget(final ObjectProvider<LimitFactors> limits) {
        this(limits.getIfAvailable(() -> LimitFactors.DEFAULT), System::nanoTime);
    }

    /**
     * Makes the budget.
     *
     * @param limits the factors every time limit follows; its services factor scales the budget
     * @param nanos the monotonic clock the budget is measured on, in nanoseconds, as {@link
     *     System#nanoTime()} reads it
     */
    CallBudget(final LimitFactors limits, final LongSupplier nanos) {
        this.budget = limits.services(LIMIT).toNanos();
        this.nanos = nanos;
    }

    /**
     * Starts the budget of one call, as the call begins.
     *
     * @return the call's budget
     */
    Started start() {
        return new Started(nanos, nanos.getAsLong(), budget);
    }

    /**
     * The refusal of an item not started because its call's time was spent.
     *
     * @param item the item's id; empty for a new issue, which has none yet
     * @return the refusal
     */
    static Refusal spent(final String item) {
        return new Refusal(
                NAME,
                HttpStatus.SERVICE_UNAVAILABLE,
                "Not started: the call's time was spent; send it again.",
                Map.of("item", item));
    }

    /**
     * The budget of one call.
     *
     * @param nanos the monotonic clock it is measured on
     * @param begun when the call began, on that clock
     * @param budget how long the call may take, in nanoseconds
     */
    record Started(LongSupplier nanos, long begun, long budget) {

        /** A budget that is never spent, for a part of a call whose own caller holds the budget. */
        static final Started NEVER = new Started(() -> 0L, 0L, Long.MAX_VALUE);

        /**
         * Whether the call's time is spent, so no further item may start.
         *
         * @return true once the time since the call began reaches the budget
         */
        boolean spent() {
            // A difference of two readings, so a wrap of the counter does no harm.
            return nanos.getAsLong() - begun >= budget;
        }

        /**
         * How much of the call's time is left.
         *
         * @return the time in nanoseconds, none once it is spent
         */
        long left() {
            return Math.max(0, budget - (nanos.getAsLong() - begun));
        }
    }
}

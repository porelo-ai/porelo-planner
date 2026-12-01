package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Map;
import org.fuin.porelo.wire.LimitFactors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * The time a batch write may spend: once it is spent, the batch starts no further item and answers
 * each item not started as CallTimeSpent, so the call ends below the limit an agent's client waits
 * and no next call queues behind one its client gave up on. It is checked only before an item
 * starts, so an item is never left between two of its steps.
 */
@Component
public final class CallBudget {

    /** The time a batch may spend at the services factor 1, below the MCP client's write limit. */
    static final Duration LIMIT = Duration.ofSeconds(90);

    /** The refusal's name. */
    static final String NAME = "CallTimeSpent";

    /** A budget at the default factors on the system clock. */
    static final CallBudget DEFAULT = new CallBudget(LimitFactors.DEFAULT, Clock.systemUTC());

    private final Duration budget;

    private final InstantSource clock;

    /**
     * Makes the budget from the planner's limit factors.
     *
     * @param limits the factors every time limit follows; the default ones when none are given
     */
    @Autowired
    public CallBudget(final ObjectProvider<LimitFactors> limits) {
        this(limits.getIfAvailable(() -> LimitFactors.DEFAULT), Clock.systemUTC());
    }

    /**
     * Makes the budget.
     *
     * @param limits the factors every time limit follows; its services factor scales the budget
     * @param clock the clock the budget is measured on
     */
    CallBudget(final LimitFactors limits, final InstantSource clock) {
        this.budget = limits.services(LIMIT);
        this.clock = clock;
    }

    /**
     * Starts the budget of one call, as the call begins.
     *
     * @return the call's budget
     */
    Started start() {
        return new Started(clock, clock.instant().plus(budget));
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
     * @param clock the clock it is measured on
     * @param end when it is spent
     */
    record Started(InstantSource clock, Instant end) {

        /** A budget that is never spent, for a part of a call whose own caller holds the budget. */
        static final Started NEVER = new Started(Clock.systemUTC(), Instant.MAX);

        /**
         * Whether the call's time is spent, so no further item may start.
         *
         * @return true once the clock stands at or past the end
         */
        boolean spent() {
            return !clock.instant().isBefore(end);
        }
    }
}

package org.fuin.porelo.planner.core.porelo;

import java.time.Duration;

/**
 * How a start that waits for its agent's sign-in is tried again.
 *
 * @param looks what says how the agents are signed in
 * @param first the pause before a start is tried again where Porelo does not call its agent signed
 *     out and refused it all the same; it doubles with each refusal
 * @param most the longest such pause
 */
public record SignInAsks(SignInLooks looks, Duration first, Duration most) {

    /** The longest pause, before the factor of the retries. */
    public static final Duration MOST = Duration.ofMinutes(5);

    /** Asks nobody and pauses never, so each start that waits is tried again. */
    public static final SignInAsks NONE =
            new SignInAsks(SignInLooks.NONE, Duration.ZERO, Duration.ZERO);

    /** Refuses a longest pause below the first. */
    public SignInAsks {
        if (first.isNegative() || most.compareTo(first) < 0) {
            throw new IllegalArgumentException("The longest pause is at least the first");
        }
    }
}

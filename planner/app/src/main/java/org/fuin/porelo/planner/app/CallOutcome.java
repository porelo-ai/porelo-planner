package org.fuin.porelo.planner.app;

import org.jspecify.annotations.Nullable;

/**
 * The name a call was refused by, noted by whoever answers the refusal on the call's own thread and
 * read by whoever traces the call.
 */
final class CallOutcome {

    private static final ThreadLocal<@Nullable String> REFUSED = new ThreadLocal<>();

    private CallOutcome() {}

    /**
     * Notes that the call this thread serves is refused.
     *
     * @param name the refusal's name, which the code chose
     */
    static void refused(final String name) {
        REFUSED.set(name);
    }

    /**
     * Takes the name noted, so none is left for the thread's next call.
     *
     * @return the name, or null when none was noted
     */
    static @Nullable String taken() {
        final @Nullable String name = REFUSED.get();
        REFUSED.remove();
        return name;
    }
}

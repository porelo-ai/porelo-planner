package org.fuin.porelo.planner.app;

import java.util.Map;

/** An error porelod answered with, for tests in other packages. */
public final class Refusals {

    private Refusals() {}

    /**
     * A refusal as porelod answers it.
     *
     * @param method the method called
     * @param error the error's name
     * @return the refusal
     */
    public static PoreloCalls.Refusal of(final String method, final String error) {
        return new PoreloCalls.Refusal(method, error, Map.of(), new IllegalStateException(error));
    }
}

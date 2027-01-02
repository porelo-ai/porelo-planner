package org.fuin.porelo.planner.core.deputy;

import org.jspecify.annotations.Nullable;

/**
 * How a plan's deputy stands for the person.
 *
 * @param kind how it stands
 * @param why why it does not run, a sentence; null for every kind but {@link Kind#NOT_RUNNING}
 */
public record DeputyState(Kind kind, @Nullable String why) {

    /** How a deputy stands. */
    public enum Kind {
        /** The plan does not run, or its deputy is switched off; its last task may still end. */
        OFF,
        /** It is switched on and comes up by itself, once the task before it is gone. */
        STARTING,
        /** It is switched on and lives. */
        RUNNING,
        /** It is switched on, and something keeps it from running. */
        NOT_RUNNING
    }

    /** The state of a plan that has no deputy. */
    public static final DeputyState OFF = new DeputyState(Kind.OFF, null);

    /** Refuses a deputy that does not run without its reason, and a reason beside another kind. */
    public DeputyState {
        if ((kind == Kind.NOT_RUNNING) != (why != null)) {
            throw new IllegalArgumentException("Only a deputy that does not run says why");
        }
    }
}

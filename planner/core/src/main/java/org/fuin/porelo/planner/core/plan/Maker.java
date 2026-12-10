package org.fuin.porelo.planner.core.plan;

import org.jspecify.annotations.Nullable;

/**
 * Who made a change of the plan: a kind, and for a task its role and its offer; never a person's or
 * an account's name.
 *
 * @param kind the kind of maker
 * @param role the role of a task, null for any other maker
 * @param task the offer of a task, null for any other maker
 */
public record Maker(Kind kind, @Nullable String role, @Nullable String task) {

    /** The kinds of makers. */
    public enum Kind {
        /** The person, over the person's socket. */
        PERSON,
        /** Someone the person deputed. */
        DEPUTY,
        /** The person's assistant. */
        ASSISTANT,
        /** A task, by its role and offer, over its signed call. */
        TASK,
        /** The planner itself. */
        PLANNER,
        /** Something outside the planner, as the tracker. */
        OUTSIDE
    }

    /** The person. */
    public static final Maker PERSON = new Maker(Kind.PERSON, null, null);

    /** The planner. */
    public static final Maker PLANNER = new Maker(Kind.PLANNER, null, null);

    /** A task names its role and offer; no other maker names either. */
    public Maker {
        if ((kind == Kind.TASK) != (role != null && task != null)
                || kind != Kind.TASK && (role != null || task != null)) {
            throw new IllegalArgumentException("Only a task maker names its role and offer");
        }
        if (role != null && !org.fuin.porelo.planner.store.Role.sound(role)) {
            throw new IllegalArgumentException("A task maker's role is not a role's name");
        }
    }

    /** Something outside the planner, as a change found on the tracker. */
    public static final Maker OUTSIDE = new Maker(Kind.OUTSIDE, null, null);

    /**
     * Whether the maker names the reason of each write itself: a deputy and an assistant act for
     * the person, so their writes say why.
     *
     * @return true for a deputy or an assistant
     */
    public boolean needsReason() {
        return kind == Kind.DEPUTY || kind == Kind.ASSISTANT;
    }

    /**
     * A task by its role and offer.
     *
     * @param role the role's name
     * @param offer the offer's id
     * @return the maker
     */
    public static Maker task(final String role, final String offer) {
        return new Maker(Kind.TASK, role, offer);
    }
}

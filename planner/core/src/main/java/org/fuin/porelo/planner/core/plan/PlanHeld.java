package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One reason why the plan starts nothing now, by a fixed code with its words.
 *
 * @param code the reason's code
 * @param text the reason in words
 * @param holds for {@link Code#STARTS_HELD}, each hold of the account's starts, Porelo's restart
 *     hold among them; empty where Porelo did not say, and for every other code
 * @param agent for {@link Code#SIGN_IN_NEEDED}, the agent to sign in; null for every other code
 */
public record PlanHeld(Code code, String text, List<Hold> holds, @Nullable String agent) {

    /** Keeps the holds, and refuses a missing sign-in without its agent or an agent beside it. */
    public PlanHeld {
        holds = List.copyOf(holds);
        if ((agent == null) == (code == Code.SIGN_IN_NEEDED)) {
            throw new IllegalArgumentException(
                    "Only the agent of a missing sign-in is named, and always");
        }
    }

    /**
     * A reason that names no agent.
     *
     * @param code the code
     * @param text the reason in words
     * @param holds the holds
     */
    public PlanHeld(final Code code, final String text, final List<Hold> holds) {
        this(code, text, holds, null);
    }

    /**
     * A reason with its code's own words and no holds.
     *
     * @param code the code
     */
    public PlanHeld(final Code code) {
        this(code, code.text(), List.of());
    }

    /**
     * An agent without a sign-in for its model's provider, which keeps only such starts.
     *
     * @param agent the agent
     * @return the reason, naming it
     */
    public static PlanHeld signInNeeded(final String agent) {
        return new PlanHeld(
                Code.SIGN_IN_NEEDED,
                "The agent " + agent + " has no sign-in here for the provider of its model.",
                List.of(),
                agent);
    }

    /** The fixed reasons why a plan starts nothing. */
    public enum Code {
        /** The account's unattended starts are held in Porelo. */
        STARTS_HELD("The account's unattended starts are held."),
        /** The person's Porelo-Vault is locked. */
        VAULT_LOCKED("The Porelo-Vault is locked."),
        /** The agents' usage limit is reached. */
        USAGE_REACHED("The agents' usage limit is reached."),
        /** A usage bound of this plan is reached. */
        PLAN_USAGE_REACHED("The plan's usage bound is reached."),
        /** The plan's own deputy, which answers for the person, does not live. */
        NO_DEPUTY(
                "Its deputy is not running. The planner starts the deputy again by itself, and the"
                        + " plan goes on then."),
        /** Porelo's task records are not read yet. */
        RECORDS_UNREAD("Porelo's task records are not read yet."),
        /** The plan's chat cannot be reached, so its new tasks wait; the others start. */
        CONVERSATION_UNREACHABLE("The plan's chat cannot be reached."),
        /** This machine's Porelo does not offer a function the plan's starts need. */
        FUNCTION_NOT_OFFERED("This machine's Porelo does not offer what the work needs."),
        /** Too little of the person's memory is free for some starts; the others go on. */
        MEMORY_SHORT("Too little of the person's memory on the host is free."),
        /** An agent has no sign-in for its model's provider: such starts wait, all others go on. */
        SIGN_IN_NEEDED("An agent has no sign-in here for the provider of its model.");

        private final String text;

        Code(final String text) {
            this.text = text;
        }

        /**
         * @return the code's words
         */
        public String text() {
            return text;
        }
    }

    /**
     * One hold of the account's starts as the plan shows it.
     *
     * @param kind its kind by Porelo's word, also one the planner does not know
     * @param id names the hold, which its lift names
     * @param since when it began, or null where Porelo gave no readable time
     * @param by who set it as {@code <kind>:<id>}, or null where Porelo names nobody
     * @param reasons why the host holds, lock and down, for kind host; empty for the others
     * @param liftable whether the person can lift it; a host's hold only the host lifts
     */
    public record Hold(
            String kind,
            String id,
            @Nullable Instant since,
            @Nullable String by,
            List<String> reasons,
            boolean liftable) {
        /** Keeps the reasons. */
        public Hold {
            reasons = List.copyOf(reasons);
        }
    }
}

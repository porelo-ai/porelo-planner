package org.fuin.porelo.planner.core.porelo;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.jspecify.annotations.Nullable;

/**
 * Judges why a plan starts nothing now. Porelo's restart hold is named like every other hold, so
 * the person sees what keeps the plan and lifts it.
 */
public final class PlanHolds {

    private PlanHolds() {}

    /**
     * One agent's usage limit as Porelo names it.
     *
     * @param agent the agent whose starts the limit keeps, as an offer names it
     * @param provider the provider whose limit it is
     * @param until when the provider lifts it, or null where Porelo gives no time
     */
    public record Limit(String agent, String provider, @Nullable Instant until) {}

    /** What Porelo says of the agents' usage limits. */
    public sealed interface Usage {

        /** No agent's limit is reached. */
        Usage NONE = new Read(List.of());

        /**
         * Whether the limits keep the starts of an agent.
         *
         * @param agent the agent an offer starts, blank where it names none
         * @return whether they keep it
         */
        boolean keeps(String agent);

        /**
         * The limits Porelo named.
         *
         * @param limits each reached limit, in Porelo's order
         */
        record Read(List<Limit> limits) implements Usage {
            /** Keeps the limits. */
            public Read {
                limits = List.copyOf(limits);
            }

            @Override
            public boolean keeps(final String agent) {
                // An offer naming no agent cannot be told apart from the one limited.
                return !limits.isEmpty()
                        && (agent.isBlank()
                                || limits.stream().anyMatch(each -> each.agent().equals(agent)));
            }
        }

        /** Porelo's answer could not be read: every agent's limit is taken as reached. */
        record Unreadable() implements Usage {
            @Override
            public boolean keeps(final String agent) {
                return true;
            }
        }
    }

    /**
     * What the plan's starts depend on, as last read.
     *
     * @param starts what Porelo says of the account's starts holds
     * @param vaultLocked whether the Porelo-Vault is locked
     * @param usage the agents' usage limits Porelo names
     * @param recordsRead whether Porelo's task records were read
     * @param missing the functions the plans' starts need that Porelo does not offer
     */
    public record Inputs(
            StartsHolds.Held starts,
            boolean vaultLocked,
            Usage usage,
            boolean recordsRead,
            List<String> missing) {
        /** Keeps the functions. */
        public Inputs {
            missing = List.copyOf(missing);
        }

        /** Inputs of a machine that lacks no function. */
        public Inputs(
                final StartsHolds.Held starts,
                final boolean vaultLocked,
                final Usage usage,
                final boolean recordsRead) {
            this(starts, vaultLocked, usage, recordsRead, List.of());
        }
    }

    /**
     * Why the plan starts nothing, or nothing of an agent.
     *
     * @param shown the reasons the plan shows, in the codes' order
     * @param startsNothing whether the plan starts nothing of any agent: a reason other than a
     *     usage limit or a function only some starts need is shown
     * @param usage the usage limits, which keep only the starts of their agents
     */
    public record Reasons(List<PlanHeld> shown, boolean startsNothing, Usage usage) {
        /** Keeps the reasons. */
        public Reasons {
            shown = List.copyOf(shown);
        }

        /**
         * Reasons without a usage limit.
         *
         * @param shown the reasons the plan shows
         * @param startsNothing whether the plan starts nothing
         */
        public Reasons(final List<PlanHeld> shown, final boolean startsNothing) {
            this(shown, startsNothing, Usage.NONE);
        }

        /**
         * Whether the plan starts nothing of an agent now: nothing at all, or its usage limit is
         * reached.
         *
         * @param agent the agent an offer starts, blank where it names none
         * @return whether an offer starting it is kept
         */
        public boolean startsNothing(final String agent) {
            return startsNothing || usage.keeps(agent);
        }

        /**
         * Whether the plan keeps even the look for a task that a Start sent before may have made. A
         * missing function does not, as nothing is started. Nor does Porelo's restart hold alone:
         * the task may have been made before that restart, and looking for it starts nothing.
         *
         * @param agent the agent the offer starts, blank where it names none
         * @return whether the look waits
         */
        boolean keepsLookup(final String agent) {
            return usage.keeps(agent)
                    || shown.stream()
                            .filter(reason -> !restartAlone(reason))
                            .map(PlanHeld::code)
                            .anyMatch(
                                    code ->
                                            code != PlanHeld.Code.USAGE_REACHED
                                                    && code != PlanHeld.Code.NO_DEPUTY
                                                    && code != PlanHeld.Code.FUNCTION_NOT_OFFERED);
        }

        private static boolean restartAlone(final PlanHeld reason) {
            return reason.code() == PlanHeld.Code.STARTS_HELD
                    && !reason.holds().isEmpty()
                    && reason.holds().stream()
                            .allMatch(hold -> StartsHolds.RESTART.equals(hold.kind()));
        }

        /**
         * @return whether the Porelo-Vault is among the reasons, so the board is not read
         */
        public boolean vaultLocked() {
            return shown.stream().anyMatch(each -> each.code() == PlanHeld.Code.VAULT_LOCKED);
        }
    }

    /**
     * The reasons the inputs give, without an event.
     *
     * @param inputs the inputs
     * @return the reasons
     */
    public static Reasons of(final Inputs inputs) {
        final List<PlanHeld> shown = new ArrayList<>();
        switch (inputs.starts()) {
            case StartsHolds.Held.None none -> {}
            // An answer that cannot be read is never taken as no hold.
            case StartsHolds.Held.NotReadable unread ->
                    shown.add(
                            new PlanHeld(
                                    PlanHeld.Code.STARTS_HELD,
                                    "Porelo did not say whether the account's unattended starts"
                                            + " are held.",
                                    List.of()));
            case StartsHolds.Held.Standing standing ->
                    shown.add(
                            new PlanHeld(
                                    PlanHeld.Code.STARTS_HELD,
                                    PlanHeld.Code.STARTS_HELD.text(),
                                    standing.holds().stream()
                                            .map(
                                                    hold ->
                                                            new PlanHeld.Hold(
                                                                    hold.kind(),
                                                                    hold.id(),
                                                                    hold.since(),
                                                                    hold.by(),
                                                                    hold.reasons(),
                                                                    hold.liftable()))
                                            .toList()));
        }
        if (inputs.vaultLocked()) {
            shown.add(new PlanHeld(PlanHeld.Code.VAULT_LOCKED));
        }
        final @Nullable PlanHeld usage = usage(inputs.usage());
        if (usage != null) {
            shown.add(usage);
        }
        if (!inputs.recordsRead()) {
            shown.add(new PlanHeld(PlanHeld.Code.RECORDS_UNREAD));
        }
        // A usage limit keeps its agents' starts alone, so it does not stop the plan as a whole.
        final boolean planWide =
                shown.stream().anyMatch(each -> each.code() != PlanHeld.Code.USAGE_REACHED)
                        || NeededFunctions.stopEveryStart(inputs.missing());
        if (!inputs.missing().isEmpty()) {
            shown.add(
                    new PlanHeld(
                            PlanHeld.Code.FUNCTION_NOT_OFFERED,
                            NeededFunctions.words(inputs.missing()),
                            List.of()));
        }
        return new Reasons(shown, planWide, inputs.usage());
    }

    /** The usage reason the plan shows, naming each agent, or null where no limit is reached. */
    private static @Nullable PlanHeld usage(final Usage usage) {
        return switch (usage) {
            case Usage.Unreadable unread ->
                    new PlanHeld(
                            PlanHeld.Code.USAGE_REACHED,
                            "Porelo did not say whether the agents' usage limits are reached.",
                            List.of());
            case Usage.Read read when read.limits().isEmpty() -> null;
            case Usage.Read read ->
                    new PlanHeld(
                            PlanHeld.Code.USAGE_REACHED,
                            "The usage limit is reached for "
                                    + read.limits().stream()
                                            .map(PlanHolds::named)
                                            .collect(Collectors.joining("; "))
                                    + ".",
                            List.of());
        };
    }

    private static String named(final Limit limit) {
        return limit.agent()
                + " at "
                + limit.provider()
                + (limit.until() == null ? "" : " until " + limit.until());
    }
}

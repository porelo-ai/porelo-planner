package org.fuin.porelo.planner.core.porelo;

import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.plan.PlanHeld;

/**
 * Judges why a plan starts nothing now. Porelo's restart hold keeps the starts back too, but it is
 * the host's and no reason of the plan: it is neither shown nor written as an event.
 */
public final class PlanHolds {

    private PlanHolds() {}

    /**
     * What the plan's starts depend on, as last read.
     *
     * @param starts what Porelo says of the account's starts holds
     * @param vaultLocked whether the Porelo-Vault is locked
     * @param usageReached whether the agents' usage limit is reached
     * @param deputyLive whether the deputy that answers for the person is live
     * @param recordsRead whether Porelo's task records were read
     */
    public record Inputs(
            StartsHolds.Held starts,
            boolean vaultLocked,
            boolean usageReached,
            boolean deputyLive,
            boolean recordsRead) {}

    /**
     * Why the plan starts nothing.
     *
     * @param shown the reasons the plan shows, in the codes' order
     * @param startsNothing whether the plan starts nothing: a reason is shown, or Porelo's restart
     *     holds the starts
     */
    public record Reasons(List<PlanHeld> shown, boolean startsNothing) {
        /** Keeps the reasons. */
        public Reasons {
            shown = List.copyOf(shown);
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
        boolean restart = false;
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
            case StartsHolds.Held.Standing standing -> {
                final List<PlanHeld.Hold> holds = new ArrayList<>();
                for (final StartsHolds.Hold hold : standing.holds()) {
                    if (hold.restart()) {
                        restart = true;
                    } else {
                        holds.add(
                                new PlanHeld.Hold(
                                        hold.kind(),
                                        hold.id(),
                                        hold.since(),
                                        hold.by(),
                                        hold.reasons(),
                                        hold.liftable()));
                    }
                }
                if (!holds.isEmpty()) {
                    shown.add(
                            new PlanHeld(
                                    PlanHeld.Code.STARTS_HELD,
                                    PlanHeld.Code.STARTS_HELD.text(),
                                    holds));
                }
            }
        }
        if (inputs.vaultLocked()) {
            shown.add(new PlanHeld(PlanHeld.Code.VAULT_LOCKED));
        }
        if (inputs.usageReached()) {
            shown.add(new PlanHeld(PlanHeld.Code.USAGE_REACHED));
        }
        if (!inputs.deputyLive()) {
            shown.add(new PlanHeld(PlanHeld.Code.NO_DEPUTY));
        }
        if (!inputs.recordsRead()) {
            shown.add(new PlanHeld(PlanHeld.Code.RECORDS_UNREAD));
        }
        return new Reasons(shown, restart || !shown.isEmpty());
    }
}

package org.fuin.porelo.planner.core.porelo;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.jspecify.annotations.Nullable;

/**
 * Decides at each pass of a project's offers what its running plan starts now: why the plan starts
 * nothing, and which offers its placements hand to Start. With no running plan it decides nothing,
 * so every offer starts as it waits. The reasons a pass found are written by {@link #write} once
 * the pass is over, outside every lock a pass holds.
 */
public final class PlanStarts implements OfferStarts.Placing {

    /**
     * What the plan's starts depend on beside Porelo's starts holds, as read at a pass.
     *
     * @param vaultLocked whether the Porelo-Vault is locked
     * @param usage the agents' usage limits Porelo names
     * @param deputyLive whether the deputy that answers for the person is live
     * @param recordsRead whether Porelo's task records were read
     */
    public record Conditions(
            boolean vaultLocked, PlanHolds.Usage usage, boolean deputyLive, boolean recordsRead) {

        /** Nothing beside the starts holds keeps the plan. */
        public static final Conditions FREE =
                new Conditions(false, PlanHolds.Usage.NONE, true, true);
    }

    private final PlanGroups groups;
    private final PlacedOffers placed;
    private final Supplier<Conditions> conditions;
    private final Consumer<List<PlanHeld>> held;
    private @Nullable List<PlanHeld> found;

    /**
     * @param groups the running plan's placements and the group of each offer
     * @param conditions what the plan's starts depend on beside Porelo's starts holds
     * @param held writes the reasons that stand now to the running plan, which keeps only what
     *     differs from those it holds
     * @param clock tells when the placements were read
     */
    public PlanStarts(
            final PlanGroups groups,
            final Supplier<Conditions> conditions,
            final Consumer<List<PlanHeld>> held,
            final Clock clock) {
        this.groups = groups;
        this.conditions = conditions;
        this.held = held;
        this.placed = new PlacedOffers(groups, groups::group, clock);
    }

    @Override
    public synchronized PlacedOffers.@Nullable Decision decide(
            final List<OfferStarts.Candidate> candidates,
            final Set<String> inFlight,
            final StartsHolds.Held starts) {
        if (!groups.running()) {
            found = null;
            return null;
        }
        final Conditions now = conditions.get();
        final PlanHolds.Reasons reasons =
                PlanHolds.of(
                        new PlanHolds.Inputs(
                                starts,
                                now.vaultLocked(),
                                now.usage(),
                                now.deputyLive(),
                                now.recordsRead()));
        found = reasons.shown();
        return placed.decide(candidates, inFlight, reasons);
    }

    /**
     * Writes the reasons the last pass found to the running plan, after every pass that found a
     * running plan, so a reason a restart left in the plan ends and a new plan takes those that
     * stand. A failed write is told and leaves the starts alone.
     *
     * @param told takes the line about a write that failed
     */
    public void write(final Consumer<String> told) {
        final @Nullable List<PlanHeld> reasons;
        synchronized (this) {
            reasons = found;
            found = null;
        }
        if (reasons == null) {
            return;
        }
        try {
            held.accept(reasons);
        } catch (final RuntimeException failed) {
            told.accept("why the plan starts nothing was not written: " + failed);
        }
    }
}

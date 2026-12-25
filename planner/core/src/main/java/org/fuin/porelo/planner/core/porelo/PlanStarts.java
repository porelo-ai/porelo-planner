package org.fuin.porelo.planner.core.porelo;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.plan.PlanUsage;
import org.jspecify.annotations.Nullable;

/**
 * Decides at each pass of a project's offers what its running plan starts now: why the plan starts
 * nothing, and which offers its placements hand to Start. With no running plan it decides nothing,
 * so every offer starts as it waits. A plan whose own usage bound is reached starts nothing more,
 * or nothing more of a model, and a plan that cannot be read starts nothing while that lasts; the
 * project's other plans go on. The reasons a pass found are written by {@link #write} once the pass
 * is over, outside every lock a pass holds.
 */
public final class PlanStarts implements OfferStarts.Placing {

    /**
     * What the plan's starts depend on beside Porelo's starts holds, as read at a pass.
     *
     * @param vaultLocked whether the Porelo-Vault is locked
     * @param usage the agents' usage limits Porelo names
     * @param recordsRead whether Porelo's task records were read
     * @param ordersLack the missing functions for which orders of a released plan are not made yet
     */
    public record Conditions(
            boolean vaultLocked,
            PlanHolds.Usage usage,
            boolean recordsRead,
            List<String> ordersLack) {

        /** Conditions under which no order of a released plan waits. */
        public Conditions(
                final boolean vaultLocked, final PlanHolds.Usage usage, final boolean recordsRead) {
            this(vaultLocked, usage, recordsRead, List.of());
        }

        /** Nothing beside the starts holds keeps the plan. */
        public static final Conditions FREE = new Conditions(false, PlanHolds.Usage.NONE, true);
    }

    /** The deputies of the project's plans, as the starts depend on them. */
    public interface Deputies {

        /** The deputies of a project whose work rules name no deputy role. */
        Deputies NONE =
                new Deputies() {
                    @Override
                    public Map<String, PlanHeld> missing(final Collection<String> plans) {
                        return Map.of();
                    }

                    @Override
                    public boolean wanted() {
                        return false;
                    }
                };

        /**
         * Finds the plans no group of which may start, as their deputy does not live.
         *
         * @param plans the ids of running plans
         * @return why, by the plan's id; a plan whose deputy lives is not named
         */
        Map<String, PlanHeld> missing(Collection<String> plans);

        /**
         * @return whether the project's plans have deputies, for each of which one certified key is
         *     kept
         */
        boolean wanted();
    }

    private final PlanGroups groups;
    private final Deputies deputies;
    private final PlacedOffers placed;
    private final Supplier<Conditions> conditions;
    private final Function<List<Plan>, List<PlanUsage>> usage;
    private final Consumer<Function<String, List<PlanHeld>>> held;
    private @Nullable List<PlanHeld> found;

    /** The running plans that reached a bound of their own at the last measure, by their id. */
    private Map<String, PlanUsage> overBound = Map.of();

    /** Why no group of a plan starts for want of its deputy, by its id, at the last pass. */
    private Map<String, PlanHeld> noDeputy = Map.of();

    /** The running plans the last measure judged. */
    private Set<String> measured = Set.of();

    /**
     * @param groups the running plan's placements and the group of each offer
     * @param conditions what the plan's starts depend on beside Porelo's starts holds
     * @param usage sums what each of the given running plans used against its own bounds, all from
     *     one read of the task records; a plan it does not name has used nothing
     * @param held writes the reasons that stand now, given by a plan's id, to each running plan,
     *     which keeps only what differs from those it holds
     * @param deputies the deputies of the project's plans
     * @param clock tells when the placements were read
     */
    public PlanStarts(
            final PlanGroups groups,
            final Supplier<Conditions> conditions,
            final Function<List<Plan>, List<PlanUsage>> usage,
            final Consumer<Function<String, List<PlanHeld>>> held,
            final Deputies deputies,
            final Clock clock) {
        this.deputies = deputies;
        this.groups = groups;
        this.conditions = conditions;
        this.usage = usage;
        this.held = held;
        this.placed = new PlacedOffers(groups, groups::group, clock);
    }

    /**
     * Reads what each running plan used, for the pass that follows; outside the pass, since the
     * read of the task records may take its time and a pass holds its project's starts.
     */
    public void measure() {
        final List<Plan> running = groups.runningNow();
        final Map<String, PlanUsage> over = new LinkedHashMap<>();
        if (!running.isEmpty()) {
            for (final PlanUsage each : usage.apply(running)) {
                if (!each.reached().isEmpty()) {
                    over.put(each.plan(), each);
                }
            }
        }
        synchronized (this) {
            overBound = Map.copyOf(over);
            measured = running.stream().map(Plan::id).collect(Collectors.toUnmodifiableSet());
        }
    }

    @Override
    public synchronized PlacedOffers.@Nullable Decision decide(
            final List<OfferStarts.Candidate> candidates,
            final Set<String> inFlight,
            final StartsHolds.Held starts,
            final List<String> missing) {
        final boolean runs = groups.running();
        // A plan read only after the measure may be past its bound: it waits for the next pass.
        final Set<String> unread = new HashSet<>(groups.runningIds());
        unread.removeAll(measured);
        unread.addAll(groups.unread());
        if (!runs
                && candidates.stream()
                        .map(OfferStarts.Candidate::plan)
                        .noneMatch(plan -> plan != null && unread.contains(plan))) {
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
                                now.recordsRead(),
                                NeededFunctions.together(missing, now.ordersLack())));
        found = runs ? reasons.shown() : null;
        noDeputy = deputies.missing(groups.runningIds());
        final PlacedOffers.Decision decision =
                placed.decide(candidates, inFlight, reasons, overBound, unread, noDeputy)
                        .measuring(measured);
        // Shown for the project only where it is true of every plan that runs.
        return runs && noDeputy.keySet().containsAll(groups.runningIds())
                ? decision.showing(noDeputy.values().iterator().next())
                : decision;
    }

    @Override
    public boolean later(final String plan) {
        return !deputies.missing(List.of(plan)).isEmpty();
    }

    @Override
    public boolean keepsKey() {
        return deputies.wanted();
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
        final Map<String, PlanUsage> over;
        final Map<String, PlanHeld> alone;
        synchronized (this) {
            reasons = found;
            over = overBound;
            alone = noDeputy;
            found = null;
        }
        if (reasons == null) {
            return;
        }
        try {
            held.accept(plan -> standing(reasons, alone.get(plan), over.get(plan)));
        } catch (final RuntimeException failed) {
            told.accept("why the plan starts nothing was not written: " + failed);
        }
    }

    /**
     * The reasons of one plan: those every plan of the project has, its deputy's, its own bound's.
     */
    private static List<PlanHeld> standing(
            final List<PlanHeld> every,
            final @Nullable PlanHeld noDeputy,
            final @Nullable PlanUsage usage) {
        final List<PlanHeld> standing = new ArrayList<>(every);
        if (noDeputy != null) {
            standing.add(noDeputy);
        }
        final @Nullable PlanHeld own = usage == null ? null : usage.held();
        if (own != null) {
            standing.add(own);
        }
        return standing;
    }
}

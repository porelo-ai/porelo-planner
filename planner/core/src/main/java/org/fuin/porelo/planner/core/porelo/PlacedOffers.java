package org.fuin.porelo.planner.core.porelo;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.plan.PlanUsage;
import org.jspecify.annotations.Nullable;

/**
 * Takes the offers of ordered runs from the plan's placements: an offer is handed to Start only
 * while the plan places its group to start now, and is held back with its placement's reason until
 * then. The offer stays in its run as the person ordered it, so a group taken back keeps its
 * settings; an offer whose Start is in flight stays, and a started task is never a candidate, so no
 * placement stops one. The placements are read and the offers decided in one step under one lock.
 */
public final class PlacedOffers {

    /** The reason of an offer its plan's own usage bound keeps. */
    public static final String PLAN_USAGE_REACHED = PlanHeld.Code.PLAN_USAGE_REACHED.name();

    /** The reason of a group the plan does not place yet. */
    public static final String NOT_PLACED = "NOT_PLACED";

    private final java.util.function.Supplier<List<Placement>> placements;
    private final Function<OfferStarts.Candidate, @Nullable String> groupOf;
    private final Clock clock;
    private List<Placement> last = List.of();
    private @Nullable Instant readAt;
    private final Set<String> offered = new HashSet<>();

    /**
     * @param placements the plan's placements
     * @param groupOf the group of the plan an offer belongs to, or null for an offer of no group
     *     the plan places, which is handed to Start as without a plan
     * @param clock tells when the placements were read
     */
    public PlacedOffers(
            final java.util.function.Supplier<List<Placement>> placements,
            final Function<OfferStarts.Candidate, @Nullable String> groupOf,
            final Clock clock) {
        this.placements = placements;
        this.groupOf = groupOf;
        this.clock = clock;
    }

    /**
     * One group held back.
     *
     * @param offer the id of its offer, kept as the person ordered it
     * @param group the group, or the repository for a reading or a rework, which is of no group
     * @param lane its lane, blank where the plan does not place it
     * @param reasonCode why it waits, or null where it is placed to start and only the plan's
     *     reasons, or Porelo's restart, keep it
     * @param reasonText the reason in words, or null with no code
     */
    public record HeldGroup(
            String offer,
            String group,
            String lane,
            @Nullable String reasonCode,
            @Nullable String reasonText) {}

    /**
     * What one decision found.
     *
     * @param offered the candidates handed to Start, in their order
     * @param held each group held back, with its reason
     * @param takenBack the ids of the offers handed to Start before that are held back now
     * @param plan why the plan starts nothing, as given
     * @param placedAt when the placements decided on were read, or null where they never were
     * @param stale whether the placements are those of an earlier read, as the Porelo-Vault is
     *     locked and the board is not read
     * @param grouped the ids of the offers that belong to a group of the plan, handed or held; the
     *     others, of no such group, go on as without a plan
     * @param overBound the usage of each running plan that reached a bound of its own, by its id
     * @param lookedUp the ids of the offers whose Start was sent and not answered, of a plan that
     *     starts nothing of theirs now: Start is not called again, only their task is looked for
     * @param measured the ids of the running plans whose usage was read, those under their bound
     *     too
     */
    public record Decision(
            List<OfferStarts.Candidate> offered,
            List<HeldGroup> held,
            List<String> takenBack,
            PlanHolds.Reasons plan,
            @Nullable Instant placedAt,
            boolean stale,
            Set<String> grouped,
            Map<String, PlanUsage> overBound,
            Set<String> lookedUp,
            Set<String> measured) {
        /** Keeps the lists. */
        public Decision {
            offered = List.copyOf(offered);
            held = List.copyOf(held);
            takenBack = List.copyOf(takenBack);
            grouped = Set.copyOf(grouped);
            overBound = Map.copyOf(overBound);
            lookedUp = Set.copyOf(lookedUp);
            measured = Set.copyOf(measured);
        }

        /** A decision before any plan's usage was read. */
        public Decision(
                final List<OfferStarts.Candidate> offered,
                final List<HeldGroup> held,
                final List<String> takenBack,
                final PlanHolds.Reasons plan,
                final @Nullable Instant placedAt,
                final boolean stale,
                final Set<String> grouped,
                final Map<String, PlanUsage> overBound,
                final Set<String> lookedUp) {
            this(
                    offered, held, takenBack, plan, placedAt, stale, grouped, overBound, lookedUp,
                    Set.of());
        }

        /**
         * This decision with the plans whose usage was read for it.
         *
         * @param plans the plans' ids
         * @return the decision
         */
        public Decision measuring(final Set<String> plans) {
            return new Decision(
                    offered, held, takenBack, plan, placedAt, stale, grouped, overBound, lookedUp,
                    plans);
        }

        /**
         * This decision with a reason shown beside its own, which keeps no group of it.
         *
         * @param more the reason shown too
         * @return the decision
         */
        Decision showing(final PlanHeld more) {
            final List<PlanHeld> shown = new ArrayList<>(plan.shown());
            shown.add(more);
            return new Decision(
                    offered,
                    held,
                    takenBack,
                    new PlanHolds.Reasons(shown, plan.startsNothing(), plan.usage()),
                    placedAt,
                    stale,
                    grouped,
                    overBound,
                    lookedUp,
                    measured);
        }
    }

    /**
     * Reads the placements and decides which candidates are handed to Start now. While the
     * Porelo-Vault is locked the placements rest on the last read, which the decision names with
     * its time.
     *
     * @param candidates the offers that wait to be started, in the order the runs hold them
     * @param inFlight the ids of the offers whose Start was called and not answered
     * @param plan why the plan starts nothing now
     * @param overBound the usage of each running plan that reached a bound of its own, by its id,
     *     which keeps every offer of that plan the bound is for, a reading, a rework or one the
     *     person pressed for too
     * @param unread the ids of the plans that cannot be read now, which keep every offer of theirs
     * @param noDeputy why no group of a plan starts for want of its deputy, by the plan's id
     * @return the decision
     */
    public synchronized Decision decide(
            final List<OfferStarts.Candidate> candidates,
            final Set<String> inFlight,
            final PlanHolds.Reasons plan,
            final Map<String, PlanUsage> overBound,
            final Set<String> unread,
            final Map<String, PlanHeld> noDeputy) {
        final boolean stale = plan.vaultLocked() && readAt != null;
        if (!stale) {
            last = List.copyOf(placements.get());
            readAt = clock.instant();
        }
        final Map<String, Placement> byGroup = new LinkedHashMap<>();
        last.forEach(placement -> byGroup.putIfAbsent(placement.group(), placement));
        final List<OfferStarts.Candidate> handed = new ArrayList<>();
        final List<HeldGroup> held = new ArrayList<>();
        final List<String> takenBack = new ArrayList<>();
        final Set<String> nowOffered = new HashSet<>();
        final Set<String> grouped = new HashSet<>();
        final Set<String> lookedUp = new HashSet<>();
        for (final OfferStarts.Candidate candidate : candidates) {
            final String offer = candidate.offered().offer();
            // A pressed offer is the person's own start, which no placement holds back.
            final @Nullable String group = candidate.pressed() ? null : groupOf.apply(candidate);
            if (group != null) {
                grouped.add(offer);
            }
            final @Nullable PlanHeld alone =
                    group == null || candidate.plan() == null
                            ? null
                            : noDeputy.get(candidate.plan());
            final @Nullable PlanHeld bound = bound(candidate, overBound);
            final boolean blind = candidate.plan() != null && unread.contains(candidate.plan());
            final String repository = candidate.offered().task().repository();
            // A Start in flight may create its task any moment, so it is never taken back.
            final @Nullable HeldGroup waits;
            if (inFlight.contains(offer)) {
                waits = null;
                if (blind || bound != null || alone != null) {
                    lookedUp.add(offer);
                }
            } else if (blind) {
                waits =
                        new HeldGroup(
                                offer,
                                repository,
                                "",
                                NOT_PLACED,
                                "The plan cannot be read now, so nothing of it starts.");
            } else if (group != null) {
                waits =
                        waits(
                                offer,
                                group,
                                byGroup.get(group),
                                plan,
                                alone == null ? bound : alone,
                                candidate.offered().task().agent());
            } else {
                waits =
                        bound == null
                                ? null
                                : new HeldGroup(
                                        offer, repository, "", PLAN_USAGE_REACHED, bound.text());
            }
            if (waits == null) {
                handed.add(candidate);
                nowOffered.add(offer);
                continue;
            }
            held.add(waits);
            if (offered.contains(offer)) {
                takenBack.add(offer);
            }
        }
        offered.clear();
        offered.addAll(nowOffered);
        return new Decision(
                handed, held, takenBack, plan, readAt, stale, grouped, overBound, lookedUp);
    }

    /**
     * Decides as {@link #decide(List, Set, PlanHolds.Reasons, Map, Set, Map)} for plans that want
     * no deputy.
     *
     * @param candidates the offers that wait to be started
     * @param inFlight the ids of the offers whose Start was called and not answered
     * @param plan why the plan starts nothing now
     * @param overBound the usage of each running plan that reached a bound of its own
     * @param unread the ids of the plans that cannot be read now
     * @return the decision
     */
    public Decision decide(
            final List<OfferStarts.Candidate> candidates,
            final Set<String> inFlight,
            final PlanHolds.Reasons plan,
            final Map<String, PlanUsage> overBound,
            final Set<String> unread) {
        return decide(candidates, inFlight, plan, overBound, unread, Map.of());
    }

    /** Why a bound of its own plan keeps an offer, or null where none does. */
    private static @Nullable PlanHeld bound(
            final OfferStarts.Candidate candidate, final Map<String, PlanUsage> overBound) {
        final @Nullable PlanUsage usage =
                candidate.plan() == null ? null : overBound.get(candidate.plan());
        return usage != null && usage.keeps(candidate.offered().task().model())
                ? usage.held()
                : null;
    }

    /** Why a group is held back now, or null where it is handed to Start. */
    private static @Nullable HeldGroup waits(
            final String offer,
            final String group,
            final @Nullable Placement placement,
            final PlanHolds.Reasons plan,
            final @Nullable PlanHeld bound,
            final String agent) {
        if (placement == null) {
            return new HeldGroup(
                    offer, group, "", NOT_PLACED, "The plan does not place the group yet.");
        }
        if (!placement.startsNow()) {
            return new HeldGroup(
                    offer,
                    group,
                    placement.lane(),
                    placement.reason().code(),
                    placement.reason().text());
        }
        if (bound != null) {
            return new HeldGroup(offer, group, placement.lane(), bound.code().name(), bound.text());
        }
        // The plan's own reasons are shown once for the plan, and the restart's not at all; a
        // usage limit keeps only the offers that start its agents.
        return plan.startsNothing(agent)
                ? new HeldGroup(offer, group, placement.lane(), null, null)
                : null;
    }
}

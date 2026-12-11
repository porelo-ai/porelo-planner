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
import org.jspecify.annotations.Nullable;

/**
 * Takes the offers of ordered runs from the plan's placements: an offer is handed to Start only
 * while the plan places its group to start now, and is held back with its placement's reason until
 * then. The offer stays in its run as the person ordered it, so a group taken back keeps its
 * settings; an offer whose Start is in flight stays, and a started task is never a candidate, so no
 * placement stops one. The placements are read and the offers decided in one step under one lock.
 */
public final class PlacedOffers {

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
     * @param group the group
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
     */
    public record Decision(
            List<OfferStarts.Candidate> offered,
            List<HeldGroup> held,
            List<String> takenBack,
            PlanHolds.Reasons plan,
            @Nullable Instant placedAt,
            boolean stale,
            Set<String> grouped) {
        /** Keeps the lists. */
        public Decision {
            offered = List.copyOf(offered);
            held = List.copyOf(held);
            takenBack = List.copyOf(takenBack);
            grouped = Set.copyOf(grouped);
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
     * @return the decision
     */
    public synchronized Decision decide(
            final List<OfferStarts.Candidate> candidates,
            final Set<String> inFlight,
            final PlanHolds.Reasons plan) {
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
        for (final OfferStarts.Candidate candidate : candidates) {
            final String offer = candidate.offered().offer();
            final @Nullable String group = groupOf.apply(candidate);
            if (group != null) {
                grouped.add(offer);
            }
            // A Start in flight may create its task any moment, so it is never taken back.
            if (inFlight.contains(offer) || group == null) {
                handed.add(candidate);
                nowOffered.add(offer);
                continue;
            }
            final HeldGroup waits =
                    waits(
                            offer,
                            group,
                            byGroup.get(group),
                            plan,
                            candidate.offered().task().agent());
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
        return new Decision(handed, held, takenBack, plan, readAt, stale, grouped);
    }

    /** Why a group is held back now, or null where it is handed to Start. */
    private static @Nullable HeldGroup waits(
            final String offer,
            final String group,
            final @Nullable Placement placement,
            final PlanHolds.Reasons plan,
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
        // The plan's own reasons are shown once for the plan, and the restart's not at all; a
        // usage limit keeps only the offers that start its agents.
        return plan.startsNothing(agent)
                ? new HeldGroup(offer, group, placement.lane(), null, null)
                : null;
    }
}

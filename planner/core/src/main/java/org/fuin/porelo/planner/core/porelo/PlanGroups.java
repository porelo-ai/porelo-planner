package org.fuin.porelo.planner.core.porelo;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * Names the group of the running plan an offer belongs to, and the plan's placements, from one read
 * of the plan: the read of the placements fixes the plan the groups are named by, so both rest on
 * the same plan. An offer is a group's of the plan only while its run's story is in the plan's
 * scope and the plan places the group; an offer of work at its gate, a reading or a rework, goes on
 * as the gate's person ordered it, so it is no group the placements hold back.
 */
public final class PlanGroups implements Supplier<List<Placement>> {

    private final Supplier<@Nullable Plan> plan;
    private final Function<String, @Nullable String> storyOf;
    private @Nullable Plan read;

    /**
     * @param plan the project's plan as last computed, or null where it never had one
     * @param storyOf the story of a run by the run's id, or null for a run the record does not hold
     */
    public PlanGroups(
            final Supplier<@Nullable Plan> plan, final Function<String, @Nullable String> storyOf) {
        this.plan = plan;
        this.storyOf = storyOf;
    }

    /**
     * The story of a run in a work record.
     *
     * @param work the work record
     * @param run the run's id
     * @return its story, or null where the record holds no such run
     */
    public static @Nullable String storyOf(final Snapshot work, final String run) {
        for (final Run each : work.runs().values()) {
            if (each.id().equals(run)) {
                return each.story();
            }
        }
        return null;
    }

    /**
     * Reads the plan and whether it runs; the placements and groups named until the next read rest
     * on it.
     *
     * @return whether a plan runs
     */
    public synchronized boolean running() {
        read = plan.get();
        final @Nullable Plan now = read;
        return now != null && now.running();
    }

    /**
     * The placements of the plan last read, empty where none runs.
     *
     * @return the placements, in order
     */
    @Override
    public synchronized List<Placement> get() {
        final @Nullable Plan now = read;
        return now == null || !now.running() ? List.of() : now.placements();
    }

    /**
     * The group an offer belongs to under the plan last read.
     *
     * @param candidate the offer
     * @return the group, {@code <story>:<repository>} with its rank where a later group, or null
     *     where no running plan places it: no plan runs, the story is not in its scope, or the
     *     group is done or waits at its gate
     */
    public synchronized @Nullable String group(final OfferStarts.Candidate candidate) {
        final @Nullable Plan now = read;
        if (now == null || !now.running()) {
            return null;
        }
        final @Nullable String story = storyOf.apply(candidate.run());
        if (story == null || !now.scope().holds(story)) {
            return null;
        }
        final String base = story + ":" + candidate.offered().task().repository();
        // A later group of the same story and repository is named with its rank; the earliest
        // group placed is the one whose work is next.
        @Nullable Placement first = null;
        int firstRank = Integer.MAX_VALUE;
        for (final Placement placement : now.placements()) {
            final int rank = rank(base, placement.group());
            if (rank > 0 && rank < firstRank) {
                first = placement;
                firstRank = rank;
            }
        }
        if (first != null) {
            // The work at its gate is the gate's person's; what it asks for goes on.
            return first.reason().code().equals(PlanReasons.WAITS_AT_GATE.code())
                    ? null
                    : first.group();
        }
        // The plan counts the group's work done: what follows it, a reading or a rework, goes on.
        return null;
    }

    /**
     * The rank of a group of the story and repository: 1 for the base itself, its number for a
     * later group, 0 for a group of another story or repository or of work at its gate.
     */
    private static int rank(final String base, final String group) {
        if (!group.startsWith(base)) {
            return 0;
        }
        String rest = group.substring(base.length());
        if (rest.endsWith(":work")) {
            rest = rest.substring(0, rest.length() - ":work".length());
        }
        if (rest.isEmpty()) {
            return 1;
        }
        if (rest.length() > 1
                && rest.charAt(0) == ':'
                && rest.substring(1).chars().allMatch(Character::isDigit)) {
            try {
                return Integer.parseInt(rest.substring(1));
            } catch (final NumberFormatException tooLong) {
                return 0;
            }
        }
        return 0;
    }
}

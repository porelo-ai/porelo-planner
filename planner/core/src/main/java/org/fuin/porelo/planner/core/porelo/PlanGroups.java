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
     * The group an offer belongs to under the plan last read: of its task's issues, the one the
     * plan places to start now on its agent's own row, else the first placed. A task's offer starts
     * as soon as the agent itself takes up one of its issues; its sub-agents follow inside the
     * task.
     *
     * @param candidate the offer
     * @return the group, or null where no running plan places it: no plan runs, the story is not in
     *     its scope, or each issue of its task is done or waits at its gate
     */
    public synchronized @Nullable String group(final OfferStarts.Candidate candidate) {
        final @Nullable Plan now = read;
        if (now == null || !now.running()) {
            return null;
        }
        final @Nullable String story = storyOf.apply(candidate.run());
        if (story == null || !now.scope().runs().contains(story)) {
            return null;
        }
        final String repository = candidate.offered().task().repository();
        @Nullable Placement first = null;
        for (final Placement placement : now.placements()) {
            if (!ofTask(placement, story, repository)
                    // The work at its gate is the gate's person's; what it asks for goes on.
                    || placement.reason().code().equals(PlanReasons.WAITS_AT_GATE.code())) {
                continue;
            }
            if (placement.startsNow() && placement.subLane() == null) {
                return placement.group();
            }
            if (first == null || placement.order() < first.order()) {
                first = placement;
            }
        }
        // Without one, the plan counts the task's work done: a reading or a rework goes on.
        return first == null ? null : first.group();
    }

    /**
     * Whether a placement is of a task's issues: one of its story in its repository, or, in a plan
     * written before it named a repository, the group {@code <story>:<repository>} or a later one.
     */
    private static boolean ofTask(
            final Placement placement, final String story, final String repository) {
        final String group = placement.group();
        if (!group.startsWith(story + ":")) {
            return false;
        }
        final @Nullable String named = placement.repository();
        if (named != null) {
            return named.equals(repository);
        }
        final String base = story + ":" + repository;
        return group.equals(base) || group.startsWith(base + ":");
    }
}

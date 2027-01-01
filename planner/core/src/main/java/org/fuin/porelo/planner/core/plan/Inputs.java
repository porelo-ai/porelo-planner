package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * What a plan's placements are computed from, beside its scope: the order of its issues, each
 * issue's estimate with its source, blockers, sub-agents per lane, the WIP limit and waits.
 *
 * @param order the plan's issues in the order the person set, empty while none is set
 * @param estimates each issue's estimate, by the issue's id
 * @param blockers each issue's blockers, by the issue's id
 * @param subAgents the sub-agents per lane in force, by the lane's name
 * @param wip the most tasks at work at once in force, or null for no limit
 * @param waits the wait the person named for each issue, as its words, by the issue's id
 * @param person what the person set, which bounds what the assistant puts in force
 * @param remaining what was said to be left of an issue in this plan, by the issue's id
 * @param planBlockers the blockers the assistant added in this plan alone, by the issue's id
 * @param subAgentsMost the most sub-agents each lane's agent found sensible in the plan's analysis,
 *     by the lane's name; a lane it does not name has no such figure
 */
public record Inputs(
        List<String> order,
        Map<String, Estimate> estimates,
        Map<String, List<String>> blockers,
        Map<String, Integer> subAgents,
        @Nullable Integer wip,
        Map<String, String> waits,
        Person person,
        Map<String, Remaining> remaining,
        Map<String, List<String>> planBlockers,
        Map<String, Integer> subAgentsMost) {

    /** No input set. */
    public static final Inputs EMPTY =
            new Inputs(List.of(), Map.of(), Map.of(), Map.of(), null, Map.of());

    /**
     * An issue's estimate and what is left of it, in minutes, with their source.
     *
     * @param estimate the estimate, or null when none is known
     * @param remaining what is left, or null when none is known
     * @param source where they come from
     */
    public record Estimate(
            @Nullable Integer estimate, @Nullable Integer remaining, String source) {}

    /**
     * The limits the person set.
     *
     * @param subAgents the sub-agents per lane, by the lane's name
     * @param wip the most tasks at work at once, or null while none was set
     */
    public record Person(Map<String, Integer> subAgents, @Nullable Integer wip) {

        /** Keeps the lanes in their order. */
        public Person {
            subAgents = Collections.unmodifiableMap(new LinkedHashMap<>(subAgents));
        }
    }

    /**
     * What was said to be left of an issue.
     *
     * @param minutes the minutes left at that time
     * @param at when it was said
     */
    public record Remaining(int minutes, Instant at) {}

    /**
     * Inputs the assistant changed nothing of: what is in force is what the person set.
     *
     * @param order the plan's issues in the order the person set
     * @param estimates each issue's estimate, by the issue's id
     * @param blockers each issue's blockers, by the issue's id
     * @param subAgents the sub-agents per lane, by the lane's name
     * @param wip the most tasks at work at once, or null for no limit
     * @param waits the wait the person named for each issue, by the issue's id
     */
    public Inputs(
            final List<String> order,
            final Map<String, Estimate> estimates,
            final Map<String, List<String>> blockers,
            final Map<String, Integer> subAgents,
            final @Nullable Integer wip,
            final Map<String, String> waits) {
        this(
                order,
                estimates,
                blockers,
                subAgents,
                wip,
                waits,
                new Person(subAgents, wip),
                Map.of(),
                Map.of(),
                Map.of());
    }

    /**
     * The most sub-agents a lane may be given: what its agent found sensible, else the scheduler's
     * most.
     *
     * @param lane the lane's name
     * @return the most
     */
    public int mostOf(final String lane) {
        return Math.min(
                PlanSchedule.MOST_SUB_AGENTS,
                subAgentsMost.getOrDefault(lane, PlanSchedule.MOST_SUB_AGENTS));
    }

    /**
     * The blockers an issue has by the plan alone: those the draft's analysis set and those the
     * assistant added.
     *
     * @param issue the issue's id
     * @return the blockers' ids
     */
    public Set<String> blockersOf(final String issue) {
        final Set<String> all = new LinkedHashSet<>(blockers.getOrDefault(issue, List.of()));
        all.addAll(planBlockers.getOrDefault(issue, List.of()));
        return all;
    }

    /** Keeps every list and map in its order. */
    public Inputs {
        order = List.copyOf(order);
        estimates = Collections.unmodifiableMap(new LinkedHashMap<>(estimates));
        blockers = copied(blockers);
        subAgents = Collections.unmodifiableMap(new LinkedHashMap<>(subAgents));
        waits = Collections.unmodifiableMap(new LinkedHashMap<>(waits));
        remaining = Collections.unmodifiableMap(new LinkedHashMap<>(remaining));
        planBlockers = copied(planBlockers);
        subAgentsMost = Collections.unmodifiableMap(new LinkedHashMap<>(subAgentsMost));
    }

    private static Map<String, List<String>> copied(final Map<String, List<String>> blockers) {
        final Map<String, List<String>> kept = new LinkedHashMap<>();
        blockers.forEach((issue, by) -> kept.put(issue, List.copyOf(by)));
        return Collections.unmodifiableMap(kept);
    }
}

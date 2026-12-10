package org.fuin.porelo.planner.core.plan;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What a plan's placements are computed from, beside its scope: the order of the stories, each
 * issue's estimate with its source, blockers, sub-agents per lane, the WIP limit and fixed waits.
 *
 * @param order the stories in the order the person set, empty for the order they joined
 * @param estimates each issue's estimate, by the issue's id
 * @param blockers each issue's blockers, by the issue's id
 * @param subAgents the sub-agents per lane, by the lane's repository
 * @param wip the most groups at work at once, or null for no limit
 * @param waits each issue's fixed wait, as its words, by the issue's id
 */
public record Inputs(
        List<String> order,
        Map<String, Estimate> estimates,
        Map<String, List<String>> blockers,
        Map<String, Integer> subAgents,
        @Nullable Integer wip,
        Map<String, String> waits) {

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

    /** Keeps every list and map in its order. */
    public Inputs {
        order = List.copyOf(order);
        estimates = Collections.unmodifiableMap(new LinkedHashMap<>(estimates));
        final Map<String, List<String>> kept = new LinkedHashMap<>();
        blockers.forEach((issue, by) -> kept.put(issue, List.copyOf(by)));
        blockers = Collections.unmodifiableMap(kept);
        subAgents = Collections.unmodifiableMap(new LinkedHashMap<>(subAgents));
        waits = Collections.unmodifiableMap(new LinkedHashMap<>(waits));
    }
}

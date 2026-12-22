package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Inputs of a plan kept under a name, with what they gave when they were kept; it is no plan, so
 * nothing of it is placed or started.
 *
 * @param name the name the person gave it, unique within its plan
 * @param at when it was kept
 * @param revision the plan's revision it was computed at
 * @param inputs every input it stands for, a member null only where the plan has none
 * @param estimates each issue's estimate it was computed with, by the issue's id
 * @param ends each story's two ends, by the id of the story or the issue of no story
 * @param calibration the throughput it was computed under
 */
public record PlanVariant(
        String name,
        Instant at,
        long revision,
        InputsChange inputs,
        Map<String, Inputs.Estimate> estimates,
        Map<String, Ends> ends,
        Calibration calibration) {

    /**
     * A story's two ends.
     *
     * @param byEstimates the end its estimates give
     * @param withEveryIssueAtP80 the end with every issue at its 80th percentile, or null where
     *     that is not measured
     * @param alone whether they are those of an issue of no story, which its id does not tell
     */
    public record Ends(Instant byEstimates, @Nullable Instant withEveryIssueAtP80, boolean alone) {}

    /** Keeps the maps in their order. */
    public PlanVariant {
        estimates = Collections.unmodifiableMap(new LinkedHashMap<>(estimates));
        ends = Collections.unmodifiableMap(new LinkedHashMap<>(ends));
    }

    /**
     * The variants of a list without the one of a name.
     *
     * @param variants the variants
     * @param name the name
     * @return the others, in their order
     */
    public static List<PlanVariant> without(final List<PlanVariant> variants, final String name) {
        return variants.stream().filter(each -> !each.name().equals(name)).toList();
    }
}

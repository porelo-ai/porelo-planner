package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A project's plan as last computed from its events: it names no person and no account.
 *
 * @param id the plan's id, {@code [a-z0-9-]{1,64}}
 * @param state its state
 * @param revision the revision of its last event
 * @param started when it started
 * @param scope its stories and their issues
 * @param bounds its end and usage bounds
 * @param inputs what its placements are computed from
 * @param placements its groups' placements, in order
 * @param baselines each story's baseline, by the story's id
 * @param forecasts each story's forecast, by the story's id
 * @param held why it is held, empty while it is not
 * @param ended why it ended, or null while it has not
 * @param name the name the person gave it, or null while it has none
 */
public record Plan(
        String id,
        PlanState state,
        long revision,
        Instant started,
        Scope scope,
        Bounds bounds,
        Inputs inputs,
        List<Placement> placements,
        Map<String, Baseline> baselines,
        Map<String, Forecast> forecasts,
        List<Reason> held,
        @Nullable Reason ended,
        @Nullable String name) {

    private static final Pattern ID = Pattern.compile("[a-z0-9-]{1,64}");

    /** Refuses an id that is not one and keeps every list and map in its order. */
    public Plan {
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("A plan's id is 1 to 64 of a-z, 0-9 and -");
        }
        placements = List.copyOf(placements);
        baselines = Collections.unmodifiableMap(new LinkedHashMap<>(baselines));
        forecasts = Collections.unmodifiableMap(new LinkedHashMap<>(forecasts));
        held = List.copyOf(held);
    }

    /**
     * A plan the person has not named.
     *
     * @param id the plan's id, {@code [a-z0-9-]{1,64}}
     * @param state its state
     * @param revision the revision of its last event
     * @param started when it started
     * @param scope its stories and their issues
     * @param bounds its end and usage bounds
     * @param inputs what its placements are computed from
     * @param placements its groups' placements, in order
     * @param baselines each story's baseline, by the story's id
     * @param forecasts each story's forecast, by the story's id
     * @param held why it is held, empty while it is not
     * @param ended why it ended, or null while it has not
     */
    public Plan(
            final String id,
            final PlanState state,
            final long revision,
            final Instant started,
            final Scope scope,
            final Bounds bounds,
            final Inputs inputs,
            final List<Placement> placements,
            final Map<String, Baseline> baselines,
            final Map<String, Forecast> forecasts,
            final List<Reason> held,
            final @Nullable Reason ended) {
        this(
                id,
                state,
                revision,
                started,
                scope,
                bounds,
                inputs,
                placements,
                baselines,
                forecasts,
                held,
                ended,
                null);
    }

    /**
     * Whether the plan runs.
     *
     * @return true for a running plan
     */
    public boolean running() {
        return state == PlanState.RUNNING;
    }
}

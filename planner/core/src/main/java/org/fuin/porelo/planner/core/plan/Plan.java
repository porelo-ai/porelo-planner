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
 * @param saves how far it read the project's ended saves, or null for a plan started before they
 *     were numbered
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
        @Nullable String name,
        @Nullable SavesRead saves) {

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
     * How far a plan read the project's ended saves, told by its own log: the newest save named by
     * its start or by a move, so a move and that it was read are one write.
     *
     * @param number the save's number
     * @param items the items whose move by that save the log holds; a save's moves are written one
     *     by one, so a stop may leave some of them to be written
     */
    public record SavesRead(long number, List<String> items) {

        /** Copies the items. */
        public SavesRead {
            items = List.copyOf(items);
        }
    }

    /**
     * A plan that names no save it read.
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
            final @Nullable Reason ended,
            final @Nullable String name) {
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
                name,
                null);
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
     * This plan having read the ended saves as far as given.
     *
     * @param read how far, or null for a plan that names no save
     * @return the plan
     */
    public Plan read(final @Nullable SavesRead read) {
        return new Plan(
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
                name,
                read);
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

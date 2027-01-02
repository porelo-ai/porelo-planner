package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * @param calibration the throughput frozen at start
 * @param analysisOf the analyzed plan or story, or null for ordinary work
 * @param endedAt when the plan ended, or null while it has not
 * @param modes the work mode the person chose for each story and issue of no story, by the story's
 *     or the issue's id; one not named is ordered in the mode a plan takes by default
 * @param saves how far it read the project's ended saves, or null for a plan started before they
 *     were numbered
 * @param done the work of its tasks that landed, in the order it landed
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
        @Nullable SavesRead saves,
        Calibration calibration,
        @Nullable String analysisOf,
        @Nullable Instant endedAt,
        Map<String, String> modes,
        List<Done> done) {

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
        modes = Collections.unmodifiableMap(new LinkedHashMap<>(modes));
        done = List.copyOf(done);
    }

    /**
     * A plan none of whose work landed.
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
     * @param saves how far it read the project's ended saves, or null
     * @param calibration the throughput frozen at start
     * @param analysisOf the analyzed plan or story, or null for ordinary work
     * @param endedAt when the plan ended, or null while it has not
     * @param modes the work mode chosen for each story and issue of no story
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
            final @Nullable String name,
            final @Nullable SavesRead saves,
            final Calibration calibration,
            final @Nullable String analysisOf,
            final @Nullable Instant endedAt,
            final Map<String, String> modes) {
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
                saves,
                calibration,
                analysisOf,
                endedAt,
                modes,
                List.of());
    }

    /**
     * The run keys as an answer names them: where an order of the issues is set, by the first place
     * it gives one of a run's issues, those it does not name last in the order they joined; without
     * one as {@link Scope#storiesThenAlone()}.
     *
     * @return the keys
     */
    public List<String> runsInOrder() {
        final List<String> order = inputs.order();
        if (order.isEmpty()) {
            return scope.storiesThenAlone();
        }
        final Map<String, List<String>> runs = scope.byRun();
        return runs.keySet().stream()
                .sorted(
                        java.util.Comparator.comparingInt(
                                run ->
                                        runs.getOrDefault(run, List.of()).stream()
                                                .mapToInt(order::indexOf)
                                                .filter(at -> at >= 0)
                                                .min()
                                                .orElse(order.size())))
                .toList();
    }

    /**
     * A plan saved before throughput, analysis and end times were retained: it reads as unmeasured
     * ordinary work whose end time is not known.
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
     * @param saves how far it read the project's ended saves, or null for a plan started before
     *     they were numbered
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
            final @Nullable String name,
            final @Nullable SavesRead saves) {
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
                saves,
                Calibration.NONE,
                null,
                null,
                Map.of());
    }

    /**
     * This plan with its retained measurement data.
     *
     * @param used the calibration frozen for this plan
     * @param analysis the analyzed plan or story, or null
     * @param end when the plan ended, or null
     * @return the plan
     */
    public Plan measured(
            final Calibration used, final @Nullable String analysis, final @Nullable Instant end) {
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
                saves,
                used,
                analysis,
                end,
                modes,
                done);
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
     * This plan with other bounds and inputs.
     *
     * @param set the bounds
     * @param given the inputs
     * @return the plan
     */
    Plan with(final Bounds set, final Inputs given) {
        return new Plan(
                id,
                state,
                revision,
                started,
                scope,
                set,
                given,
                placements,
                baselines,
                forecasts,
                held,
                ended,
                name,
                saves,
                calibration,
                analysisOf,
                endedAt,
                modes,
                done);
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
                read,
                calibration,
                analysisOf,
                endedAt,
                modes,
                done);
    }

    /**
     * This plan with the work modes the person chose.
     *
     * @param chosen the mode of each story and issue of no story chosen, by its id
     * @return the plan
     */
    public Plan withModes(final Map<String, String> chosen) {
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
                saves,
                calibration,
                analysisOf,
                endedAt,
                chosen,
                done);
    }

    /**
     * This plan with more work that landed; work of one task for one issue stands once.
     *
     * @param landed the work
     * @return the plan
     */
    Plan withDone(final List<Done> landed) {
        final List<Done> all = new java.util.ArrayList<>(done);
        for (final Done each : landed) {
            if (all.stream()
                    .noneMatch(
                            one ->
                                    one.offer().equals(each.offer())
                                            && one.issue().equals(each.issue()))) {
                all.add(each);
            }
        }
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
                saves,
                calibration,
                analysisOf,
                endedAt,
                modes,
                all);
    }

    /**
     * The most sub-agents of every lane of the plan, once one lane's agent gave a figure: a lane
     * left out would read as one that takes none.
     *
     * @param repositories the repositories of the plan's issues, as far as they are known; the
     *     lanes the plan places on are named besides
     * @return the most by the lane's name, empty while no lane has a figure or none is known
     */
    public Map<String, Integer> mostPerLane(final Collection<String> repositories) {
        if (inputs.subAgentsMost().isEmpty()) {
            return Map.of();
        }
        final Set<String> lanes = new LinkedHashSet<>();
        placements.forEach(placement -> lanes.add(placement.lane()));
        repositories.forEach(repository -> lanes.add(bounds.laneOf(repository)));
        final Map<String, Integer> most = new LinkedHashMap<>();
        lanes.forEach(lane -> most.put(lane, inputs.mostOf(lane)));
        return most;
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

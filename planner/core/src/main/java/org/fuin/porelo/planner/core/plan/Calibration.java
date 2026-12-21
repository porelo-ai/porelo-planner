package org.fuin.porelo.planner.core.plan;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Throughput of finished ordinary plans under the current duration model.
 *
 * @param factor the multiplier of whole estimates
 * @param stories the usable finished stories or issues of no story
 * @param plans the distinct plans that supplied them
 * @param source whether enough samples were measured
 */
public record Calibration(double factor, int stories, int plans, Source source) {

    /** The duration model whose results can be combined. */
    public static final int MODEL_VERSION = 1;

    /** The least number of finished stories for a measurement. */
    public static final int LEAST = 3;

    /** Estimates before a measurement exists. */
    public static final Calibration NONE = new Calibration(1, 0, 0, Source.NONE);

    /** Where a factor comes from. */
    public enum Source {
        /** Enough ordinary stories finished. */
        MEASURED,
        /** Too few ordinary stories finished. */
        NONE
    }

    /** Refuses a nonfinite, nonpositive or unbounded multiplier and invalid counts. */
    public Calibration {
        if (!Double.isFinite(factor) || factor < 0.1 || factor > 10 || stories < 0 || plans < 0) {
            throw new IllegalArgumentException("Invalid plan calibration");
        }
        if (source == Source.NONE && factor != 1) {
            throw new IllegalArgumentException("An unmeasured calibration has factor one");
        }
    }

    /**
     * The median of usable spans, corrected for the factor the measured plan already used.
     *
     * @param results the project's retained results
     * @return the bounded measurement, or an unchanged multiplier with fewer than three samples
     */
    public static Calibration from(final List<PlanResult> results) {
        final List<Double> ratios = new ArrayList<>();
        final Set<String> plans = new HashSet<>();
        final Set<String> seen = new HashSet<>();
        for (final PlanResult result : results) {
            if (!seen.add(result.id())
                    || result.modelVersion() != MODEL_VERSION
                    || result.kind() != PlanResult.Kind.ORDINARY) {
                continue;
            }
            for (final PlanResult.Item item : result.items()) {
                final java.time.Instant planned = item.planned();
                final java.time.Instant reached = item.reached();
                if (planned == null || reached == null) {
                    continue;
                }
                final double expected = seconds(Duration.between(item.joined(), planned));
                final double actual = seconds(Duration.between(item.joined(), reached));
                final double ratio = actual / expected * result.factor();
                if (expected > 0 && actual > 0 && Double.isFinite(ratio) && ratio > 0) {
                    ratios.add(ratio);
                    plans.add(result.id());
                }
            }
        }
        if (ratios.size() < LEAST) {
            return new Calibration(1, ratios.size(), plans.size(), Source.NONE);
        }
        ratios.sort(Double::compare);
        final int middle = ratios.size() / 2;
        final double median =
                ratios.size() % 2 == 0
                        ? ratios.get(middle - 1) / 2 + ratios.get(middle) / 2
                        : ratios.get(middle);
        return new Calibration(
                Math.clamp(median, 0.1, 10), ratios.size(), plans.size(), Source.MEASURED);
    }

    /**
     * Adds the frozen calibration to a plan's start event.
     *
     * @param change the event's change
     */
    public void write(final Map<String, String> change) {
        change.put("calibrationFactor", Double.toString(factor));
        change.put("calibrationSource", source.name());
        change.put("calibrationStories", Integer.toString(stories));
        change.put("calibrationPlans", Integer.toString(plans));
    }

    /**
     * Reads the calibration of a start, defaulting starts without it to unchanged estimates.
     *
     * @param change the start's change
     * @return the frozen calibration
     */
    public static Calibration read(final Map<String, String> change) {
        if (!change.containsKey("calibrationFactor")) {
            return NONE;
        }
        return new Calibration(
                Double.parseDouble(required(change, "calibrationFactor")),
                Integer.parseInt(required(change, "calibrationStories")),
                Integer.parseInt(required(change, "calibrationPlans")),
                Source.valueOf(required(change, "calibrationSource")));
    }

    private static double seconds(final Duration span) {
        return span.getSeconds() + span.getNano() / 1_000_000_000.0;
    }

    private static String required(final Map<String, String> change, final String name) {
        final String value = change.get(name);
        if (value == null) {
            throw new IllegalArgumentException("The calibration names no " + name);
        }
        return value;
    }
}

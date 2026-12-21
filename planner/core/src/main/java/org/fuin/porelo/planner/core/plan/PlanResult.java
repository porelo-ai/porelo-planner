package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A finished plan retained independently of its journal and directory.
 *
 * @param id the plan's id
 * @param start when it started
 * @param end when it ended
 * @param reason why it ended
 * @param modelVersion the duration model it used
 * @param factor the frozen factor it used
 * @param kind whether it was ordinary work or temporary analysis
 * @param items its stories and issues of no story
 */
public record PlanResult(
        String id,
        Instant start,
        Instant end,
        Reason reason,
        int modelVersion,
        double factor,
        Kind kind,
        List<Item> items) {

    /** Whether the plan measures ordinary work. */
    public enum Kind {
        /** Ordinary work contributes samples. */
        ORDINARY,
        /** Temporary analysis contributes no samples. */
        TEMPORARY_ANALYSIS
    }

    /** Copies the items and refuses invalid factors and duplicate item ids. */
    public PlanResult {
        items = List.copyOf(items);
        if (!Double.isFinite(factor)
                || factor <= 0
                || items.stream().map(Item::id).distinct().count() != items.size()) {
            throw new IllegalArgumentException("Invalid plan result");
        }
    }

    /**
     * One story or issue of no story, whether or not it reached review.
     *
     * @param id its id
     * @param joined when it joined
     * @param planned its first forecast end, or null when none was known
     * @param reached when every issue stood in review or closed, or null
     * @param estimatedMinutes its whole estimate at joining, or null when incomplete
     */
    public record Item(
            String id,
            Instant joined,
            @Nullable Instant planned,
            @Nullable Instant reached,
            @Nullable Double estimatedMinutes) {}

    /**
     * Takes a result once the plan ended, except a deleted draft.
     *
     * @param plan the folded plan
     * @return the result, or null while none is due
     */
    public static @Nullable PlanResult of(final Plan plan) {
        final Reason reason = plan.ended();
        final Instant end = plan.endedAt();
        if (plan.state() != PlanState.ENDED
                || reason == null
                || end == null
                || reason.code().equals(PlanReasons.DRAFT_DELETED.code())) {
            return null;
        }
        final List<Item> items =
                plan.baselines().entrySet().stream()
                        .map(
                                entry -> {
                                    final Baseline baseline = entry.getValue();
                                    final Forecast forecast = plan.forecasts().get(entry.getKey());
                                    return new Item(
                                            entry.getKey(),
                                            baseline.at(),
                                            baseline.planned(),
                                            forecast == null ? null : forecast.reached(),
                                            baseline.estimatedMinutes());
                                })
                        .toList();
        return new PlanResult(
                plan.id(),
                plan.started(),
                end,
                reason,
                Calibration.MODEL_VERSION,
                plan.calibration().factor(),
                plan.analysisOf() == null ? Kind.ORDINARY : Kind.TEMPORARY_ANALYSIS,
                items);
    }
}

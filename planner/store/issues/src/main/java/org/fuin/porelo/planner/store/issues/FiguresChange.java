package org.fuin.porelo.planner.store.issues;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.RunFigures;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * What a run's figures still change on an issue, worked out the same for every store from the
 * entries the issue keeps and its number fields. A store writes the three parts in their order, so
 * one that stops between any two of them is finished by the next write.
 *
 * @param settled the fields an earlier run's write left out, with the value it was to give them;
 *     written before the new entry, whose base they are
 * @param entry the new entry, or null when the run is kept already
 * @param sums the fields the run is added to, with their new value
 */
public record FiguresChange(
        Map<String, Double> settled, @Nullable FiguresEntry entry, Map<String, Double> sums) {

    /** The most decimals GitHub takes in a number field. */
    private static final int DECIMALS = 8;

    private static final FiguresChange NOTHING = new FiguresChange(Map.of(), null, Map.of());

    /**
     * Works out what is left to write of a run's figures.
     *
     * @param issue the issue's id, which a refusal names
     * @param earlier the entries the issue keeps, oldest first
     * @param fields the issue's number fields as text, one without a value left out
     * @param figures the run's figures
     * @return the change, with nothing in it when nothing is left
     * @throws StoreException.NotSavable when a field holds no number in range or would pass its
     *     bound
     */
    public static FiguresChange of(
            final String issue,
            final List<FiguresEntry> earlier,
            final Map<String, String> fields,
            final RunFigures figures) {
        final FiguresEntry newest = earlier.isEmpty() ? null : earlier.getLast();
        if (newest != null && newest.of(figures)) {
            // What the entry holds is written, whatever the figures say now.
            return new FiguresChange(Map.of(), null, left(issue, newest, fields));
        }
        if (earlier.stream().anyMatch(entry -> entry.of(figures))) {
            // Later runs stand on it, so nothing of it is written again.
            return NOTHING;
        }
        final Map<String, Double> standing = new LinkedHashMap<>();
        for (final String field : FiguresEntry.FIELDS) {
            final Double value = value(field, fields);
            if (value == null) {
                throw new StoreException.NotSavable(
                        issue, "its field " + field + " holds no number in range");
            }
            standing.put(field, value);
        }
        final Map<String, Double> settled = newest == null ? Map.of() : left(issue, newest, fields);
        standing.putAll(settled);
        final Long taskTokens = figures.taskTokens();
        final Double minutes = figures.minutes();
        final FiguresEntry entry =
                new FiguresEntry(
                        figures.task(),
                        figures.run(),
                        minutes == null ? null : rounded(minutes, 2),
                        taskTokens == null ? null : tokens(earlier, figures, taskTokens),
                        taskTokens,
                        new FiguresEntry.Base(
                                standing.getOrDefault(FieldNames.MINUTES, 0.0),
                                standing.getOrDefault(FieldNames.TOKENS, 0.0),
                                standing.getOrDefault(FieldNames.STAGES, 0.0)));
        final Map<String, Double> sums = new LinkedHashMap<>();
        for (final String field : FiguresEntry.FIELDS) {
            if (entry.figure(field) != 0) {
                sums.put(field, sum(issue, entry, field));
            }
        }
        return new FiguresChange(settled, entry, sums);
    }

    /** The issue's part of the task's tokens that are new since the last count it keeps. */
    private static long tokens(
            final List<FiguresEntry> earlier, final RunFigures figures, final long taskTokens) {
        long counted = 0;
        for (final FiguresEntry entry : earlier) {
            final Long then = entry.taskTokens();
            if (then != null && entry.task().equals(figures.task())) {
                // A run added late stands after a later one, whose count is the higher.
                counted = Math.max(counted, then);
            }
        }
        final long added = Math.max(0, taskTokens - counted);
        // Each bound is rounded, not the part, so the parts of a run's issues add up to the whole.
        return Math.round(figures.to() * added) - Math.round(figures.from() * added);
    }

    /** The fields an entry was not added to yet: those that stand as they did before it. */
    private static Map<String, Double> left(
            final String issue, final FiguresEntry entry, final Map<String, String> fields) {
        final Map<String, Double> left = new LinkedHashMap<>();
        for (final String field : FiguresEntry.FIELDS) {
            final Double value = value(field, fields);
            if (entry.figure(field) != 0
                    && value != null
                    && value.doubleValue() == entry.base().of(field)) {
                left.put(field, sum(issue, entry, field));
            }
        }
        return left;
    }

    private static double sum(final String issue, final FiguresEntry entry, final String field) {
        final double sum = rounded(entry.base().of(field) + entry.figure(field), DECIMALS);
        if (!IssueMapping.inBounds(field, sum)) {
            throw new StoreException.NotSavable(
                    issue, "its field " + field + " would pass its bound with this run");
        }
        return sum;
    }

    private static double rounded(final double value, final int decimals) {
        return BigDecimal.valueOf(value).setScale(decimals, RoundingMode.HALF_UP).doubleValue();
    }

    /** A field's number, 0 for one without a value, or null for one the board reads as none. */
    private static @Nullable Double value(final String field, final Map<String, String> fields) {
        final String given = fields.getOrDefault(field, "").strip();
        return given.isEmpty() ? Double.valueOf(0) : IssueMapping.bounded(field, given);
    }
}

package org.fuin.porelo.planner.core.views;

import static org.fuin.porelo.planner.core.views.Rows.column;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.Velocity;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.QueryRefusal;
import org.fuin.porelo.planner.core.query.Type;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.store.Fields;
import org.jspecify.annotations.Nullable;

/**
 * What a repository's finished issues of each size took, read from Porelo's records of its tasks.
 */
final class DurationRows {

    private static final List<Column> COLUMNS =
            List.of(
                    column(
                            "repository",
                            Type.STRING,
                            true,
                            "The repository, or null for the project's own row of the size."),
                    column("size", Type.STRING, false, "The size."),
                    column(
                            "samples",
                            Type.INTEGER,
                            false,
                            "How many of the repository's finished issues of the size have a record;"
                                    + " the project's on its own row."),
                    column(
                            "projectSamples",
                            Type.INTEGER,
                            false,
                            "How many of the project's finished issues of the size have a record."),
                    column(
                            "median",
                            Type.DECIMAL,
                            true,
                            "The median minutes, or null when the source is none."),
                    column(
                            "p80",
                            Type.DECIMAL,
                            true,
                            "The 80th percentile of the minutes, nearest rank, or null when the source"
                                    + " is none."),
                    column(
                            "source",
                            Type.STRING,
                            false,
                            "Where median and p80 come from: repository, from at least five of its own;"
                                    + " project, as it has fewer; none, as the project has fewer"
                                    + " than five."));

    private DurationRows() {}

    static View view(final RunLookup lookup, final Records records) {
        return new View(
                "durations",
                "The minutes a repository's finished issues of each size took, from Porelo's task records.",
                COLUMNS,
                () -> rows(lookup, records));
    }

    private static List<@Nullable Object[]> rows(final RunLookup lookup, final Records records) {
        final Map<String, Map<String, List<Double>>> samples;
        try {
            samples = Velocity.samples(records.read(), lookup.board());
        } catch (final TaskRecords.Unanswered unanswered) {
            throw QueryRefusal.viewUnavailable(
                    "durations", String.valueOf(unanswered.getMessage()));
        }
        final List<@Nullable Object[]> rows = Rows.list();
        final Comparator<String> bySize = Comparator.comparingInt(Fields.SIZES::indexOf);
        // Every size the project measured, so a repository with none of a size shows the fallback.
        final List<String> sizes =
                samples.values().stream()
                        .flatMap(each -> each.keySet().stream())
                        .distinct()
                        .sorted(bySize)
                        .toList();
        samples.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(
                        repository ->
                                sizes.forEach(
                                        size ->
                                                rows.add(
                                                        row(
                                                                repository.getKey(),
                                                                size,
                                                                Velocity.figures(
                                                                        samples,
                                                                        repository.getKey(),
                                                                        size)))));
        sizes.forEach(size -> rows.add(row(null, size, Velocity.figures(samples, null, size))));
        return rows;
    }

    private static @Nullable Object[] row(
            final @Nullable String repository, final String size, final Velocity.Figures figures) {
        return Rows.row(
                repository,
                size,
                (long) figures.own(),
                (long) figures.project(),
                figures.median(),
                figures.p80(),
                figures.source().name().toLowerCase(java.util.Locale.ROOT));
    }
}

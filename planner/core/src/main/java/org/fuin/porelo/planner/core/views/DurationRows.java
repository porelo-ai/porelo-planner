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
                    column("repository", Type.STRING, false, "The repository."),
                    column("size", Type.STRING, false, "The size."),
                    column(
                            "samples",
                            Type.INTEGER,
                            false,
                            "How many finished issues have a record."),
                    column("median", Type.DECIMAL, false, "The median minutes."),
                    column(
                            "p80",
                            Type.DECIMAL,
                            false,
                            "The 80th percentile of the minutes, nearest rank."));

    private DurationRows() {}

    static View view(final Lookup lookup, final Records records) {
        return new View(
                "durations",
                "The minutes a repository's finished issues of each size took, from Porelo's task records.",
                COLUMNS,
                () -> rows(lookup, records));
    }

    private static List<@Nullable Object[]> rows(final Lookup lookup, final Records records) {
        final Map<String, Map<String, List<Double>>> samples;
        try {
            samples = Velocity.samples(records.read(), lookup.board);
        } catch (final TaskRecords.Unanswered unanswered) {
            throw QueryRefusal.viewUnavailable(
                    "durations", String.valueOf(unanswered.getMessage()));
        }
        final List<@Nullable Object[]> rows = Rows.list();
        samples.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(
                        repository ->
                                repository.getValue().entrySet().stream()
                                        .sorted(
                                                Comparator.comparingInt(
                                                        e -> Fields.SIZES.indexOf(e.getKey())))
                                        .forEach(
                                                size ->
                                                        rows.add(
                                                                Rows.row(
                                                                        repository.getKey(),
                                                                        size.getKey(),
                                                                        (long)
                                                                                size.getValue()
                                                                                        .size(),
                                                                        Velocity.median(
                                                                                size.getValue()),
                                                                        Velocity.p80(
                                                                                size
                                                                                        .getValue())))));
        return rows;
    }
}

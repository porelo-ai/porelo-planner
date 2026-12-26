package org.fuin.porelo.planner.core.views;

import static org.fuin.porelo.planner.core.views.Rows.column;
import static org.fuin.porelo.planner.core.views.Rows.reference;

import java.util.Comparator;
import java.util.List;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Type;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.jspecify.annotations.Nullable;

/**
 * One row per run the caller sees; the owner's columns are null for a run the caller does not own.
 */
final class RunRows {

    private static final List<Column> COLUMNS =
            List.of(
                    column("id", Type.STRING, false, "The run's id."),
                    reference("story", false, "The story the run works."),
                    column("to", Type.STRING, false, "The state the run works toward."),
                    column("mode", Type.STRING, false, "The run's mode."),
                    column("coordinator", Type.STRING, false, "The run's coordinator."),
                    column("since", Type.TIME, true, "When the run started."),
                    column("stopped", Type.BOOLEAN, false, "Whether the run is stopped."),
                    column("halted", Type.BOOLEAN, false, "Whether the run is halted."),
                    column(
                            "saving",
                            Type.BOOLEAN,
                            false,
                            "Whether a save of the run is in flight."),
                    column("readingRounds", Type.INTEGER, false, "The reading rounds allowed."),
                    column("issues", Type.INTEGER, false, "How many issues the run follows."),
                    column("needYou", Type.INTEGER, false, "How many of them ask the person."),
                    column("offers", Type.INTEGER, false, "How many offers the run holds."),
                    column("started", Type.INTEGER, false, "How many offers are started."),
                    column("atWork", Type.BOOLEAN, false, "Whether a task of the run works now."),
                    column("comment", Type.STRING, true, "The person's words; the owner's only."),
                    column(
                            "held",
                            Type.INTEGER,
                            true,
                            "The items held for the run's started tasks; the owner's only."),
                    column(
                            "heldBack",
                            Type.LIST,
                            true,
                            "The issues the start held back; the owner's only."),
                    column(
                            "placeOffers",
                            Type.LIST,
                            true,
                            "The offers of a kept place; the owner's only."));

    private RunRows() {}

    static List<Run> seen(final RunLookup lookup) {
        return lookup.snapshot().runs().values().stream()
                .filter(lookup.visibility()::sees)
                .sorted(
                        Comparator.comparing(
                                        (Run run) -> Rows.time(run.since()),
                                        Comparator.nullsLast(
                                                Comparator.<java.time.Instant>naturalOrder()))
                                .thenComparing(Run::id))
                .toList();
    }

    static View view(final RunLookup lookup, final Held held) {
        return new View(
                "runs",
                "The runs of work you see.",
                COLUMNS,
                () -> rows(lookup, held),
                Lookup.sorted(lookup.board()));
    }

    private static List<@Nullable Object[]> rows(final RunLookup lookup, final Held held) {
        final List<@Nullable Object[]> rows = Rows.list();
        for (final Run run : seen(lookup)) {
            final boolean owned = lookup.visibility().owns(run);
            rows.add(
                    Rows.row(
                            run.id(),
                            run.story(),
                            run.to(),
                            run.mode(),
                            run.coordinator(),
                            Rows.time(run.since()),
                            run.stopped(),
                            run.halted(),
                            run.pending() != null,
                            (long) run.readingRounds(),
                            (long) run.issues().size(),
                            run.issues().values().stream()
                                    .filter(NextStep.Progress::needsYou)
                                    .count(),
                            (long) run.offers().size(),
                            run.offers().stream().filter(o -> o.status().equals("STARTED")).count(),
                            run.offers().stream().anyMatch(o -> WorkRun.atWork(run, o, null)),
                            owned ? run.comment() : null,
                            owned ? held(run, held) : null,
                            owned ? List.copyOf(run.heldBack()) : null,
                            owned ? List.copyOf(run.placeOffers()) : null));
        }
        return rows;
    }

    private static @Nullable Long held(final Run run, final Held held) {
        Long sum = null;
        for (final Offer offer : run.offers()) {
            final String task = offer.task();
            if (task != null && offer.status().equals("STARTED")) {
                final Integer count = held.of(task);
                if (count != null) {
                    sum = (sum == null ? 0L : sum) + count;
                }
            }
        }
        return sum;
    }
}

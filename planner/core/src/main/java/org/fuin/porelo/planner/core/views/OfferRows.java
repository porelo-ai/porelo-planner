package org.fuin.porelo.planner.core.views;

import static org.fuin.porelo.planner.core.views.Rows.column;
import static org.fuin.porelo.planner.core.views.Rows.reference;

import java.util.List;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Type;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.jspecify.annotations.Nullable;

/**
 * One row per offer of a run the caller sees, ended offers included, in the run's order and the
 * run's offers' order; the offer's id, whether a kept place made it, whether its task works now,
 * and its task, container and machine are filled only for the runs the caller owns and are null for
 * the others.
 */
final class OfferRows {

    private static final List<Column> COLUMNS =
            List.of(
                    column("run", Type.STRING, false, "The run's id."),
                    reference("story", false, "The run's story."),
                    column("offer", Type.STRING, true, "The offer's id; the owner's only."),
                    column("repository", Type.STRING, false, "The repository the task works in."),
                    column("role", Type.STRING, true, "The role's name; null for an idea."),
                    column("agent", Type.STRING, false, "The agent the offer names."),
                    column("model", Type.STRING, false, "The model the offer names."),
                    column("mode", Type.STRING, false, "The offer's mode."),
                    column("status", Type.STRING, false, "OFFERED, STARTED, ENDED or STOPPED."),
                    column("issues", Type.INTEGER, false, "How many issues the task works."),
                    column("lead", Type.BOOLEAN, false, "Whether the task leads the story."),
                    column("again", Type.BOOLEAN, false, "Whether the task works a place again."),
                    column("since", Type.TIME, true, "When the offer started; null before."),
                    column(
                            "atWork",
                            Type.BOOLEAN,
                            true,
                            "Whether the offer's task works now; the owner's only."),
                    column(
                            "fromPlace",
                            Type.BOOLEAN,
                            true,
                            "Whether a read of a kept place made the offer; the owner's only."),
                    column(
                            "task",
                            Type.STRING,
                            true,
                            "Porelo's task, once started; the owner's only."),
                    column(
                            "container",
                            Type.STRING,
                            true,
                            "The container the task runs in, once started; the owner's only."),
                    column(
                            "machine",
                            Type.STRING,
                            true,
                            "The machine the task runs on, once started; the owner's only."));

    private OfferRows() {}

    static View view(final RunLookup lookup) {
        return new View(
                "offers",
                "The offers of the runs you see.",
                COLUMNS,
                () -> rows(lookup),
                Lookup.sorted(lookup.board()));
    }

    private static List<@Nullable Object[]> rows(final RunLookup lookup) {
        final List<@Nullable Object[]> rows = Rows.list();
        for (final Run run : RunRows.seen(lookup)) {
            final boolean owned = lookup.visibility().owns(run);
            for (final Offer offer : run.offers()) {
                rows.add(
                        Rows.row(
                                run.id(),
                                run.story(),
                                owned ? offer.id() : null,
                                offer.arguments().repository(),
                                offer.arguments().role() == null
                                        ? null
                                        : offer.arguments().role().name(),
                                offer.arguments().agent(),
                                offer.arguments().model(),
                                offer.arguments().mode(),
                                offer.status(),
                                (long) offer.arguments().issues().size(),
                                offer.arguments().lead(),
                                offer.arguments().again(),
                                Rows.time(offer.since()),
                                owned ? WorkRun.atWork(run, offer, null) : null,
                                owned ? run.placeOffers().contains(offer.id()) : null,
                                owned ? offer.task() : null,
                                owned ? offer.containerId() : null,
                                owned ? offer.machine() : null));
            }
        }
        return rows;
    }
}
